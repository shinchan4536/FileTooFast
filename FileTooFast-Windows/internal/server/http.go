package server

import (
	"context"
	"crypto/rand"
	"crypto/subtle"
	_ "embed"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"html"
	"net"
	"net/http"
	"net/url"
	"os"
	"path"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	"filetoofast/internal/media"
)

//go:embed assets/hls.min.js
var embeddedHlsJS []byte

const (
	DefaultHTTPPort = 8000
	sessionCookie   = "FTF_SESSION"
)

type Server struct {
	root        string
	pin         string
	pairToken   string
	mediaEngine *media.Engine

	mu         sync.RWMutex
	sessions   map[string]bool
	httpServer *http.Server
	listener   net.Listener
}

func New(rootDir, pin string, mediaEngine *media.Engine) (*Server, error) {
	abs, err := filepath.Abs(rootDir)
	if err != nil {
		return nil, err
	}
	return &Server{
		root:        abs,
		pin:         pin,
		pairToken:   randomToken(24),
		mediaEngine: mediaEngine,
		sessions:    make(map[string]bool),
	}, nil
}

func (s *Server) PairToken() string {
	return s.pairToken
}

func (s *Server) Start(port int) error {
	ln, err := net.Listen("tcp4", fmt.Sprintf("0.0.0.0:%d", port))
	if err != nil {
		return err
	}

	mux := http.NewServeMux()
	mux.HandleFunc("/assets/hls.min.js", s.handleHlsJS)
	mux.HandleFunc("/login", s.handleLogin)
	mux.HandleFunc("/logout", s.handleLogout)
	mux.HandleFunc("/api/media/probe", s.requireAuth(s.handleMediaProbe))
	mux.HandleFunc("/api/media/hls/start", s.requireAuth(s.handleHLSStart))
	mux.HandleFunc("/api/media/hls/stop", s.requireAuth(s.handleHLSStop))
	mux.HandleFunc("/api/hls/", s.requireAuth(s.handleHLSAsset))
	mux.HandleFunc("/api/media/sub", s.requireAuth(s.handleEmbeddedSubtitle))
	mux.HandleFunc("/api/media/extsub", s.requireAuth(s.handleExternalSubtitle))
	mux.HandleFunc("/api/restricted_zip", s.requireAuth(s.handleRestrictedZip))
	mux.HandleFunc("/", s.handleBrowseOrDownload)

	srv := &http.Server{
		Handler:           mux,
		ReadHeaderTimeout: 15 * time.Second,
		IdleTimeout:       120 * time.Second,
	}

	s.mu.Lock()
	s.listener = ln
	s.httpServer = srv
	s.mu.Unlock()

	go func() {
		_ = srv.Serve(ln)
	}()
	return nil
}

func (s *Server) Stop() {
	s.mu.Lock()
	srv := s.httpServer
	ln := s.listener
	s.httpServer = nil
	s.listener = nil
	s.sessions = make(map[string]bool)
	s.mu.Unlock()

	if srv != nil {
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		_ = srv.Shutdown(ctx)
		cancel()
	}
	if ln != nil {
		_ = ln.Close()
	}
}

func (s *Server) handleHlsJS(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "application/javascript; charset=utf-8")
	w.Header().Set("Cache-Control", "public, max-age=86400")
	_, _ = w.Write(embeddedHlsJS)
}

func (s *Server) isAuthorized(r *http.Request) bool {
	if hdr := strings.TrimSpace(r.Header.Get("X-FTF-Token")); hdr != "" {
		s.mu.RLock()
		ok := s.sessions[hdr]
		s.mu.RUnlock()
		if ok {
			return true
		}
	}
	c, err := r.Cookie(sessionCookie)
	if err != nil || c.Value == "" {
		return false
	}
	s.mu.RLock()
	ok := s.sessions[c.Value]
	s.mu.RUnlock()
	return ok
}

func (s *Server) issueHeaderToken() string {
	tok := randomToken(32)
	s.mu.Lock()
	s.sessions[tok] = true
	s.mu.Unlock()
	return tok
}

func (s *Server) issueSession(w http.ResponseWriter) {
	tok := randomToken(32)
	s.mu.Lock()
	s.sessions[tok] = true
	s.mu.Unlock()

	http.SetCookie(w, &http.Cookie{
		Name:     sessionCookie,
		Value:    tok,
		Path:     "/",
		HttpOnly: true,
		SameSite: http.SameSiteLaxMode,
	})
}

func (s *Server) requireAuth(next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if !s.isAuthorized(r) {
			http.Error(w, "Unauthorized", http.StatusUnauthorized)
			return
		}
		next(w, r)
	}
}

func (s *Server) handleLogin(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Redirect(w, r, "/", http.StatusFound)
		return
	}
	_ = r.ParseForm()
	submitted := strings.TrimSpace(r.FormValue("pin"))
	if subtle.ConstantTimeCompare([]byte(submitted), []byte(s.pin)) != 1 {
		renderLoginPage(w, "Incorrect PIN. Check FileTooFast on your Windows PC and try again.")
		return
	}
	s.issueSession(w)
	http.Redirect(w, r, "/", http.StatusFound)
}

func (s *Server) handleLogout(w http.ResponseWriter, r *http.Request) {
	if c, err := r.Cookie(sessionCookie); err == nil && c.Value != "" {
		s.mu.Lock()
		delete(s.sessions, c.Value)
		s.mu.Unlock()
	}
	http.SetCookie(w, &http.Cookie{
		Name:     sessionCookie,
		Value:    "",
		Path:     "/",
		MaxAge:   -1,
		HttpOnly: true,
		SameSite: http.SameSiteLaxMode,
	})
	http.Redirect(w, r, "/", http.StatusFound)
}

func (s *Server) resolveTarget(urlPath string) (string, []string, bool) {
	clean := path.Clean("/" + urlPath)
	rawSegs := strings.Split(strings.Trim(clean, "/"), "/")
	var segs []string
	for _, seg := range rawSegs {
		if seg == "" {
			continue
		}
		if seg == "." || seg == ".." || strings.ContainsAny(seg, `/\`) {
			return "", nil, false
		}
		segs = append(segs, seg)
	}

	candidate := s.root
	for _, seg := range segs {
		candidate = filepath.Join(candidate, seg)
	}
	abs, err := filepath.Abs(candidate)
	if err != nil {
		return "", nil, false
	}
	rel, err := filepath.Rel(s.root, abs)
	if err != nil || strings.HasPrefix(rel, "..") {
		return "", nil, false
	}
	return abs, segs, true
}

func (s *Server) handleBrowseOrDownload(w http.ResponseWriter, r *http.Request) {
	// 1-Scan QR pairing: /?pair=<token>
	if pair := r.URL.Query().Get("pair"); pair != "" {
		if subtle.ConstantTimeCompare([]byte(pair), []byte(s.pairToken)) == 1 {
			s.issueSession(w)
			http.Redirect(w, r, r.URL.Path, http.StatusFound)
			return
		}
	}

	if !s.isAuthorized(r) {
		renderLoginPage(w, "")
		return
	}

	target, segs, ok := s.resolveTarget(r.URL.Path)
	if !ok {
		http.Error(w, "Invalid path", http.StatusBadRequest)
		return
	}

	info, err := os.Stat(target)
	if err != nil {
		http.Error(w, "File or folder not found", http.StatusNotFound)
		return
	}

	q := r.URL.Query()
	if info.IsDir() {
		if q.Get("manifest") == "1" {
			s.serveFolderManifest(w, target, segs)
			return
		}
		if q.Get("fast_cmd") == "1" {
			s.serveFastSyncCmd(w, r, target, segs)
			return
		}
		if q.Get("download_zip") == "1" {
			name := filepath.Base(target)
			if len(segs) == 0 {
				name = strings.TrimRight(s.root, `\/:`)
				if name == "" {
					name = "SharedFolder"
				} else {
					name = filepath.Base(name)
				}
			}
			streamUncompressedZIP64(w, target, name)
			return
		}
		s.renderDirectoryPage(w, target, segs)
		return
	}

	// File request
	if q.Get("play") == "1" && isMediaFile(target) {
		s.renderPlayerPage(w, target, segs)
		return
	}

	inline := q.Get("stream") == "1"
	s.serveFileZeroCopy(w, r, target, info, inline)
}

func (s *Server) serveFileZeroCopy(w http.ResponseWriter, r *http.Request, filePath string, info os.FileInfo, inline bool) {
	f, err := os.Open(filePath)
	if err != nil {
		http.Error(w, "Could not open file", http.StatusInternalServerError)
		return
	}
	defer f.Close()

	mime := mediaMimeType(filePath)
	w.Header().Set("Content-Type", mime)
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.Header().Set("Accept-Ranges", "bytes")
	etag := fmt.Sprintf("\"%x-%x\"", info.Size(), info.ModTime().UnixNano())
	w.Header().Set("ETag", etag)

	if inline {
		w.Header().Set("Content-Disposition", contentDisposition("inline", info.Name()))
	} else {
		w.Header().Set("Content-Disposition", contentDisposition("attachment", info.Name()))
	}

	// http.ServeContent uses Windows kernel TransmitFile for *os.File and handles Range / 206 Partial Content natively.
	http.ServeContent(w, r, info.Name(), info.ModTime(), f)
}

func (s *Server) handleMediaProbe(w http.ResponseWriter, r *http.Request) {
	relPath := r.URL.Query().Get("path")
	target, segs, ok := s.resolveTarget(relPath)
	if !ok {
		http.Error(w, "Invalid path", http.StatusBadRequest)
		return
	}
	info, err := os.Stat(target)
	if err != nil || info.IsDir() {
		http.Error(w, "Media not found", http.StatusNotFound)
		return
	}

	probe, err := s.mediaEngine.Probe(target)
	if err != nil {
		http.Error(w, err.Error(), http.StatusInternalServerError)
		return
	}

	type extSub struct {
		Name string `json:"name"`
		Path string `json:"path"`
	}
	var siblingSubs []extSub
	parentDir := filepath.Dir(target)
	baseDirSegs := segs[:len(segs)-1]
	if entries, err := os.ReadDir(parentDir); err == nil {
		for _, de := range entries {
			if de.IsDir() {
				continue
			}
			ext := strings.ToLower(filepath.Ext(de.Name()))
			if ext == ".srt" || ext == ".vtt" || ext == ".ass" || ext == ".ssa" {
				subPath := buildRawPath(append(append([]string{}, baseDirSegs...), de.Name()))
				siblingSubs = append(siblingSubs, extSub{
					Name: de.Name(),
					Path: subPath,
				})
			}
		}
		sort.Slice(siblingSubs, func(i, j int) bool {
			return strings.ToLower(siblingSubs[i].Name) < strings.ToLower(siblingSubs[j].Name)
		})
	}

	resp := map[string]interface{}{
		"probe":       probe,
		"external":    siblingSubs,
		"ffmpegReady": s.mediaEngine.Available(),
	}
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	_ = json.NewEncoder(w).Encode(resp)
}

func (s *Server) handleHLSStart(w http.ResponseWriter, r *http.Request) {
	relPath := r.URL.Query().Get("path")
	target, _, ok := s.resolveTarget(relPath)
	if !ok {
		http.Error(w, "Invalid path", http.StatusBadRequest)
		return
	}
	if info, err := os.Stat(target); err != nil || info.IsDir() {
		http.Error(w, "Media file not found on PC", http.StatusNotFound)
		return
	}
	if prev := r.URL.Query().Get("prev"); prev != "" {
		s.mediaEngine.StopHLS(prev)
	}
	audioIdx, _ := strconv.Atoi(r.URL.Query().Get("audio"))
	startSec, _ := strconv.ParseFloat(r.URL.Query().Get("start"), 64)
	transcode := r.URL.Query().Get("transcode") == "1"
	burnSub := -1
	if subParam := r.URL.Query().Get("sub"); subParam != "" {
		if parsedSub, err := strconv.Atoi(subParam); err == nil && parsedSub >= 0 {
			burnSub = parsedSub
		}
	}

	id, actualStart, err := s.mediaEngine.StartHLS(target, audioIdx, startSec, transcode, burnSub)
	if err != nil {
		http.Error(w, err.Error(), http.StatusInternalServerError)
		return
	}
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	_ = json.NewEncoder(w).Encode(map[string]interface{}{
		"sessionId":   id,
		"playlistUrl": "/api/hls/" + id + "/index.m3u8",
		"actualStart": actualStart,
	})
}

func (s *Server) handleHLSStop(w http.ResponseWriter, r *http.Request) {
	if id := r.URL.Query().Get("id"); id != "" {
		s.mediaEngine.StopHLS(id)
	}
	w.WriteHeader(http.StatusNoContent)
}

func (s *Server) handleHLSAsset(w http.ResponseWriter, r *http.Request) {
	trimmed := strings.TrimPrefix(r.URL.Path, "/api/hls/")
	parts := strings.SplitN(trimmed, "/", 2)
	if len(parts) != 2 || parts[0] == "" || parts[1] == "" {
		http.NotFound(w, r)
		return
	}
	fullPath, ok, exitErr := s.mediaEngine.ResolveHLSFile(parts[0], parts[1])
	if !ok {
		http.NotFound(w, r)
		return
	}

	ext := strings.ToLower(filepath.Ext(fullPath))

	// For playlists (.m3u8), read into memory with retry to ride through atomic Windows renames
	if ext == ".m3u8" {
		var data []byte
		var readErr error
		for i := 0; i < 30; i++ {
			data, readErr = os.ReadFile(fullPath)
			if readErr == nil && len(data) > 0 {
				break
			}
			time.Sleep(150 * time.Millisecond)
		}
		if readErr != nil || len(data) == 0 {
			if exitErr != "" {
				http.Error(w, "FFmpeg stopped: "+exitErr, http.StatusInternalServerError)
			} else {
				http.NotFound(w, r)
			}
			return
		}
		w.Header().Set("Content-Type", "application/vnd.apple.mpegurl")
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("Content-Length", strconv.Itoa(len(data)))
		_, _ = w.Write(data)
		return
	}

	// For immutable segments (.m4s / init.mp4), retry os.Open to ride through Windows Defender / rename locks
	var f *os.File
	var fi os.FileInfo
	var openErr error
	for i := 0; i < 35; i++ {
		f, openErr = os.Open(fullPath)
		if openErr == nil {
			fi, openErr = f.Stat()
			if openErr == nil && fi.Size() > 0 {
				break
			}
			_ = f.Close()
			f = nil
		}
		time.Sleep(150 * time.Millisecond)
	}
	if f == nil || fi == nil {
		if exitErr != "" {
			http.Error(w, "FFmpeg stopped: "+exitErr, http.StatusInternalServerError)
		} else {
			http.NotFound(w, r)
		}
		return
	}
	defer f.Close()

	switch ext {
	case ".ts":
		w.Header().Set("Content-Type", "video/mp2t")
		w.Header().Set("Cache-Control", "private, max-age=3600")
	case ".m4s":
		w.Header().Set("Content-Type", "video/iso.segment")
		w.Header().Set("Cache-Control", "private, max-age=3600")
	case ".mp4":
		w.Header().Set("Content-Type", "video/mp4")
		w.Header().Set("Cache-Control", "private, max-age=3600")
	}
	http.ServeContent(w, r, fi.Name(), fi.ModTime(), f)
}

func (s *Server) handleEmbeddedSubtitle(w http.ResponseWriter, r *http.Request) {
	relPath := r.URL.Query().Get("path")
	target, _, ok := s.resolveTarget(relPath)
	if !ok {
		http.Error(w, "Invalid path", http.StatusBadRequest)
		return
	}
	streamIdx, err := strconv.Atoi(r.URL.Query().Get("stream"))
	if err != nil {
		http.Error(w, "Invalid stream index", http.StatusBadRequest)
		return
	}
	vttPath, err := s.mediaEngine.ExtractSubtitleVTT(target, streamIdx)
	if err != nil {
		http.Error(w, err.Error(), http.StatusInternalServerError)
		return
	}
	w.Header().Set("Content-Type", "text/vtt; charset=utf-8")
	w.Header().Set("Cache-Control", "private, max-age=3600")
	http.ServeFile(w, r, vttPath)
}

func (s *Server) handleExternalSubtitle(w http.ResponseWriter, r *http.Request) {
	relPath := r.URL.Query().Get("path")
	target, _, ok := s.resolveTarget(relPath)
	if !ok {
		http.Error(w, "Invalid path", http.StatusBadRequest)
		return
	}
	vtt, err := s.mediaEngine.ExternalSubtitleToVTT(target)
	if err != nil {
		http.Error(w, err.Error(), http.StatusInternalServerError)
		return
	}
	w.Header().Set("Content-Type", "text/vtt; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	_, _ = w.Write(vtt)
}

func randomToken(nBytes int) string {
	b := make([]byte, nBytes)
	_, _ = rand.Read(b)
	return base64.RawURLEncoding.EncodeToString(b)
}

func buildRawPath(segs []string) string {
	if len(segs) == 0 {
		return "/"
	}
	return "/" + strings.Join(segs, "/")
}

func buildURLPath(segs []string, isDir bool) string {
	if len(segs) == 0 {
		return "/"
	}
	enc := make([]string, len(segs))
	for i, s := range segs {
		enc[i] = url.PathEscape(s)
	}
	res := "/" + strings.Join(enc, "/")
	if isDir {
		res += "/"
	}
	return res
}

func contentDisposition(dispType, name string) string {
	var fb strings.Builder
	for _, r := range name {
		if r >= 32 && r <= 126 && r != '"' && r != '\\' {
			fb.WriteRune(r)
		} else {
			fb.WriteByte('_')
		}
	}
	return fmt.Sprintf("%s; filename=\"%s\"; filename*=UTF-8''%s", dispType, fb.String(), url.PathEscape(name))
}

func isMediaFile(p string) bool {
	ext := strings.ToLower(strings.TrimPrefix(filepath.Ext(p), "."))
	switch ext {
	case "mp4", "m4v", "mkv", "webm", "mov", "avi", "ts", "m2ts", "ogv", "3gp",
		"mp3", "m4a", "aac", "flac", "wav", "ogg", "opus", "mka":
		return true
	}
	return false
}

func mediaMimeType(p string) string {
	switch strings.ToLower(strings.TrimPrefix(filepath.Ext(p), ".")) {
	case "mp4", "m4v":
		return "video/mp4"
	case "mkv":
		return "video/x-matroska"
	case "webm":
		return "video/webm"
	case "mov":
		return "video/quicktime"
	case "avi":
		return "video/x-msvideo"
	case "ts", "m2ts":
		return "video/mp2t"
	case "mp3":
		return "audio/mpeg"
	case "m4a":
		return "audio/mp4"
	case "aac":
		return "audio/aac"
	case "flac":
		return "audio/flac"
	case "wav":
		return "audio/wav"
	case "ogg", "opus":
		return "audio/ogg"
	default:
		return "application/octet-stream"
	}
}

func formatBytes(b int64) string {
	if b < 1024 {
		return fmt.Sprintf("%d B", b)
	}
	units := []string{"KB", "MB", "GB", "TB"}
	v := float64(b)
	idx := -1
	for v >= 1024 && idx < len(units)-1 {
		v /= 1024
		idx++
	}
	return fmt.Sprintf("%.1f %s", v, units[idx])
}

func esc(s string) string {
	return html.EscapeString(s)
}
