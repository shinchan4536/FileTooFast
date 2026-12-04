package main

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"math/big"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"

	"filetoofast/internal/ftpserver"
	"filetoofast/internal/media"
	"filetoofast/internal/netutil"
	"filetoofast/internal/server"

	qrcode "github.com/skip2/go-qrcode"
	"github.com/wailsapp/wails/v2/pkg/runtime"
)

type AppState struct {
	Running         bool               `json:"running"`
	SharedPath      string             `json:"sharedPath"`
	SharedName      string             `json:"sharedName"`
	HasRestricted   bool               `json:"hasRestricted"`
	RestrictedCount int                `json:"restrictedCount"`
	RestrictedExts  []string           `json:"restrictedExts"`
	ScanSkippedRoot bool               `json:"scanSkippedRoot"`
	Drives          []string           `json:"drives"`
	Endpoints       []netutil.Endpoint `json:"endpoints"`
	EndpointIdx     int                `json:"endpointIdx"`
	HTTPAddress     string             `json:"httpAddress"`
	FTPAddress      string             `json:"ftpAddress"`
	AdapterName     string             `json:"adapterName"`
	PIN             string             `json:"pin"`
	QRDataURI       string             `json:"qrDataUri"`
	FFmpegReady     bool               `json:"ffmpegReady"`
	FFmpegStatus    string             `json:"ffmpegStatus"`
}

type savedConfig struct {
	SharedPath string `json:"sharedPath"`
}

type App struct {
	ctx         context.Context
	mu          sync.Mutex
	mediaEngine *media.Engine
	httpServer  *server.Server
	ftpServer   *ftpserver.Server

	running         bool
	sharedPath      string
	hasRestricted   bool
	restrictedCount int
	restrictedExts  []string
	scanSkippedRoot bool
	endpoints       []netutil.Endpoint
	endpointIdx     int
	pin             string
}

func NewApp() *App {
	a := &App{
		mediaEngine: media.NewEngine(),
	}
	a.loadConfig()
	a.endpoints = netutil.DiscoverLocalEndpoints()
	return a
}

func (a *App) startup(ctx context.Context) {
	a.ctx = ctx
}

func (a *App) shutdown(ctx context.Context) {
	a.StopServer()
	if a.mediaEngine != nil {
		a.mediaEngine.Close()
	}
}

func configFilePath() string {
	dir, err := os.UserConfigDir()
	if err != nil {
		dir = os.TempDir()
	}
	return filepath.Join(dir, "FileTooFast", "config.json")
}

func (a *App) loadConfig() {
	data, err := os.ReadFile(configFilePath())
	if err != nil {
		return
	}
	var cfg savedConfig
	if json.Unmarshal(data, &cfg) == nil && cfg.SharedPath != "" {
		if info, err := os.Stat(cfg.SharedPath); err == nil && info.IsDir() {
			a.sharedPath = cfg.SharedPath
			a.scanSelectedFolderLocked()
		}
	}
}

func (a *App) saveConfig() {
	p := configFilePath()
	_ = os.MkdirAll(filepath.Dir(p), 0o755)
	b, _ := json.MarshalIndent(savedConfig{SharedPath: a.sharedPath}, "", "  ")
	_ = os.WriteFile(p, b, 0o644)
}

func listWindowsDrives() []string {
	var drives []string
	for ch := 'A'; ch <= 'Z'; ch++ {
		root := fmt.Sprintf("%c:\\", ch)
		if info, err := os.Stat(root); err == nil && info.IsDir() {
			drives = append(drives, root)
		}
	}
	return drives
}

func generatePIN() string {
	n, err := rand.Int(rand.Reader, big.NewInt(90000000))
	if err != nil {
		return "12345678"
	}
	return fmt.Sprintf("%08d", n.Int64()+10000000)
}

func (a *App) buildStateLocked() AppState {
	drives := listWindowsDrives()
	sharedName := "No drive or folder selected"
	if a.sharedPath != "" {
		base := filepath.Base(a.sharedPath)
		if base == "" || base == "." || base == string(filepath.Separator) {
			sharedName = a.sharedPath
		} else {
			sharedName = base
		}
	}

	httpAddr := ""
	ftpAddr := ""
	adapterName := ""
	qrURI := ""

	if len(a.endpoints) > 0 {
		if a.endpointIdx >= len(a.endpoints) {
			a.endpointIdx = 0
		}
		ep := a.endpoints[a.endpointIdx]
		adapterName = ep.Adapter
		if a.running {
			httpAddr = fmt.Sprintf("http://%s:%d", ep.IP, server.DefaultHTTPPort)
			ftpAddr = fmt.Sprintf("ftp://%s:%d", ep.IP, ftpserver.DefaultPort)
			if a.httpServer != nil {
				pairURL := fmt.Sprintf("%s/?pair=%s", httpAddr, a.httpServer.PairToken())
				if png, err := qrcode.Encode(pairURL, qrcode.Medium, 240); err == nil {
					qrURI = "data:image/png;base64," + base64.StdEncoding.EncodeToString(png)
				}
			}
		}
	}

	return AppState{
		Running:         a.running,
		SharedPath:      a.sharedPath,
		SharedName:      sharedName,
		HasRestricted:   a.hasRestricted,
		RestrictedCount: a.restrictedCount,
		RestrictedExts:  a.restrictedExts,
		ScanSkippedRoot: a.scanSkippedRoot,
		Drives:          drives,
		Endpoints:    a.endpoints,
		EndpointIdx:  a.endpointIdx,
		HTTPAddress:  httpAddr,
		FTPAddress:   ftpAddr,
		AdapterName:  adapterName,
		PIN:          a.pin,
		QRDataURI:    qrURI,
		FFmpegReady:  a.mediaEngine.Available(),
		FFmpegStatus: a.mediaEngine.StatusText(),
	}
}

func (a *App) GetState() AppState {
	a.mu.Lock()
	defer a.mu.Unlock()
	if !a.running {
		a.endpoints = netutil.DiscoverLocalEndpoints()
	}
	return a.buildStateLocked()
}

func (a *App) SelectPath(pathStr string) (AppState, error) {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.running {
		return a.buildStateLocked(), fmt.Errorf("stop the server before changing the shared folder")
	}
	info, err := os.Stat(pathStr)
	if err != nil || !info.IsDir() {
		return a.buildStateLocked(), fmt.Errorf("selected path is not an accessible folder")
	}
	abs, err := filepath.Abs(pathStr)
	if err == nil {
		pathStr = abs
	}
	a.sharedPath = pathStr
	a.scanSelectedFolderLocked()
	a.saveConfig()
	return a.buildStateLocked(), nil
}

func (a *App) PickFolder() (AppState, error) {
	a.mu.Lock()
	if a.running {
		st := a.buildStateLocked()
		a.mu.Unlock()
		return st, fmt.Errorf("stop the server before changing the shared folder")
	}
	defaultDir := a.sharedPath
	a.mu.Unlock()

	chosen, err := runtime.OpenDirectoryDialog(a.ctx, runtime.OpenDialogOptions{
		Title:            "Choose Shared Drive or Folder",
		DefaultDirectory: defaultDir,
	})
	if err != nil {
		return a.GetState(), err
	}
	if chosen == "" {
		return a.GetState(), nil
	}
	return a.SelectPath(chosen)
}

func (a *App) StartServer() (AppState, error) {
	a.mu.Lock()
	defer a.mu.Unlock()

	if a.running {
		return a.buildStateLocked(), nil
	}
	if a.sharedPath == "" {
		return a.buildStateLocked(), fmt.Errorf("select a drive or folder first")
	}
	if info, err := os.Stat(a.sharedPath); err != nil || !info.IsDir() {
		return a.buildStateLocked(), fmt.Errorf("selected folder is unavailable")
	}

	a.endpoints = netutil.DiscoverLocalEndpoints()
	a.endpointIdx = 0
	activeIP := "127.0.0.1"
	if len(a.endpoints) > 0 {
		activeIP = a.endpoints[0].IP
	}

	pin := generatePIN()
	httpSrv, err := server.New(a.sharedPath, pin, a.mediaEngine)
	if err != nil {
		return a.buildStateLocked(), err
	}
	if err := httpSrv.Start(server.DefaultHTTPPort); err != nil {
		return a.buildStateLocked(), fmt.Errorf("could not start HTTP server on port %d: %w", server.DefaultHTTPPort, err)
	}

	ftpSrv, err := ftpserver.New(a.sharedPath, pin, activeIP)
	if err == nil {
		if ftpErr := ftpSrv.Start(ftpserver.DefaultPort); ftpErr != nil {
			ftpSrv = nil
		}
	}

	a.httpServer = httpSrv
	a.ftpServer = ftpSrv
	a.pin = pin
	a.running = true
	return a.buildStateLocked(), nil
}

func (a *App) StopServer() AppState {
	a.mu.Lock()
	defer a.mu.Unlock()

	if a.httpServer != nil {
		a.httpServer.Stop()
		a.httpServer = nil
	}
	if a.ftpServer != nil {
		a.ftpServer.Stop()
		a.ftpServer = nil
	}
	a.running = false
	a.pin = ""
	return a.buildStateLocked()
}

func (a *App) SwitchIP() AppState {
	a.mu.Lock()
	defer a.mu.Unlock()
	a.endpoints = netutil.DiscoverLocalEndpoints()
	if len(a.endpoints) > 1 {
		a.endpointIdx = (a.endpointIdx + 1) % len(a.endpoints)
		if a.ftpServer != nil {
			a.ftpServer.SetPublicIP(a.endpoints[a.endpointIdx].IP)
		}
	}
	return a.buildStateLocked()
}


func (a *App) scanSelectedFolderLocked() {
	a.hasRestricted = false
	a.restrictedCount = 0
	a.restrictedExts = nil
	a.scanSkippedRoot = false

	if a.sharedPath == "" {
		return
	}
	// Skip scanning an entire drive root (e.g. C:\) to keep UI selection instant;
	// the receiver browser still scans the exact subfolder on demand via ?manifest=1.
	cleaned := strings.TrimRight(a.sharedPath, `\/`)
	if len(cleaned) <= 2 && strings.HasSuffix(cleaned, ":") {
		a.scanSkippedRoot = true
		return
	}

	extSeen := make(map[string]bool)
	visited := 0
	const maxEntries = 15000
	_ = filepath.WalkDir(a.sharedPath, func(p string, d os.DirEntry, err error) error {
		if err != nil {
			return nil
		}
		visited++
		if visited > maxEntries {
			return filepath.SkipAll
		}
		if d.IsDir() {
			return nil
		}
		if server.IsRestrictedFileName(d.Name()) {
			a.hasRestricted = true
			a.restrictedCount++
			ext := strings.ToLower(filepath.Ext(d.Name()))
			if ext == "" {
				ext = d.Name()
			}
			if !extSeen[ext] {
				extSeen[ext] = true
				a.restrictedExts = append(a.restrictedExts, ext)
			}
		}
		return nil
	})
	sort.Strings(a.restrictedExts)
}
