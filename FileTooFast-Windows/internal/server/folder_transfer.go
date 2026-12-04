package server

import (
	"archive/zip"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"sort"
	"strings"
)

// RestrictedExtensions lists file extensions that Chromium's File System Access API
// (showDirectoryPicker -> getFileHandle) blocks with "TypeError: Name is not allowed".
var RestrictedExtensions = map[string]bool{
	".dll": true, ".ini": true, ".cfg": true,
	".scf": true, ".local": true, ".manifest": true,
}

func IsRestrictedFileName(name string) bool {
	ext := strings.ToLower(filepath.Ext(name))
	if ext != "" && RestrictedExtensions[ext] {
		return true
	}
	base := strings.ToUpper(strings.TrimSuffix(name, filepath.Ext(name)))
	switch base {
	case "CON", "PRN", "AUX", "NUL",
		"COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
		"LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9":
		return true
	}
	return false
}

type ManifestFile struct {
	Path       string `json:"path"`
	URL        string `json:"url"`
	Size       int64  `json:"size"`
	Restricted bool   `json:"restricted"`
}

type FolderManifest struct {
	Name            string         `json:"name"`
	BasePath        string         `json:"basePath"`
	TotalFiles      int            `json:"totalFiles"`
	TotalBytes      int64          `json:"totalBytes"`
	HasRestricted   bool           `json:"hasRestricted"`
	RestrictedCount int            `json:"restrictedCount"`
	RestrictedBytes int64          `json:"restrictedBytes"`
	RestrictedExts  []string       `json:"restrictedExts"`
	Dirs            []string       `json:"dirs"`
	Files           []ManifestFile `json:"files"`
}

func (s *Server) serveFolderManifest(w http.ResponseWriter, dirPath string, segs []string) {
	folderName := filepath.Base(dirPath)
	if len(segs) == 0 {
		trimmed := strings.TrimRight(s.root, `\/:`)
		if trimmed == "" {
			folderName = "SharedFolder"
		} else {
			folderName = filepath.Base(trimmed)
		}
	}

	m := FolderManifest{
		Name:           folderName,
		BasePath:       buildRawPath(segs),
		Dirs:           []string{},
		Files:          []ManifestFile{},
		RestrictedExts: []string{},
	}
	extSeen := make(map[string]bool)

	_ = filepath.WalkDir(dirPath, func(p string, d os.DirEntry, err error) error {
		if err != nil || p == dirPath {
			return nil
		}
		rel, err := filepath.Rel(dirPath, p)
		if err != nil || strings.HasPrefix(rel, "..") {
			return nil
		}
		relSlash := filepath.ToSlash(rel)
		if d.IsDir() {
			m.Dirs = append(m.Dirs, relSlash)
			return nil
		}
		info, err := d.Info()
		if err != nil || !info.Mode().IsRegular() {
			return nil
		}
		relSegs := strings.Split(relSlash, "/")
		fullSegs := make([]string, 0, len(segs)+len(relSegs))
		fullSegs = append(fullSegs, segs...)
		fullSegs = append(fullSegs, relSegs...)

		restricted := IsRestrictedFileName(d.Name())
		if restricted {
			m.HasRestricted = true
			m.RestrictedCount++
			m.RestrictedBytes += info.Size()
			ext := strings.ToLower(filepath.Ext(d.Name()))
			if ext == "" {
				ext = d.Name()
			}
			if !extSeen[ext] {
				extSeen[ext] = true
				m.RestrictedExts = append(m.RestrictedExts, ext)
			}
		}

		m.TotalFiles++
		m.TotalBytes += info.Size()
		m.Files = append(m.Files, ManifestFile{
			Path:       relSlash,
			URL:        buildURLPath(fullSegs, false),
			Size:       info.Size(),
			Restricted: restricted,
		})
		return nil
	})

	sort.Strings(m.Dirs)
	sort.Strings(m.RestrictedExts)

	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	_ = json.NewEncoder(w).Encode(m)
}

func (s *Server) handleRestrictedZip(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "Method not allowed", http.StatusMethodNotAllowed)
		return
	}
	var req struct {
		BasePath string   `json:"basePath"`
		Name     string   `json:"name"`
		Files    []string `json:"files"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 4*1024*1024)).Decode(&req); err != nil {
		http.Error(w, "Invalid JSON payload", http.StatusBadRequest)
		return
	}
	baseDir, _, ok := s.resolveTarget(req.BasePath)
	if !ok {
		http.Error(w, "Invalid base path", http.StatusBadRequest)
		return
	}
	info, err := os.Stat(baseDir)
	if err != nil || !info.IsDir() {
		http.Error(w, "Folder not found", http.StatusNotFound)
		return
	}

	dlName := strings.TrimSpace(req.Name)
	if dlName == "" {
		dlName = "restricted-files"
	} else {
		dlName = dlName + "-restricted-files"
	}

	w.Header().Set("Content-Type", "application/zip")
	w.Header().Set("Content-Disposition", contentDisposition("attachment", dlName+".zip"))
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.Header().Set("Cache-Control", "no-store")

	zw := zip.NewWriter(w)
	defer zw.Close()

	buf := make([]byte, 1024*1024)
	for _, relSlash := range req.Files {
		cleanRel := filepath.FromSlash(strings.TrimPrefix(relSlash, "/"))
		candidate := filepath.Join(baseDir, cleanRel)
		abs, err := filepath.Abs(candidate)
		if err != nil {
			continue
		}
		check, err := filepath.Rel(baseDir, abs)
		if err != nil || strings.HasPrefix(check, "..") {
			continue
		}
		fi, err := os.Stat(abs)
		if err != nil || !fi.Mode().IsRegular() {
			continue
		}
		fh, err := zip.FileInfoHeader(fi)
		if err != nil {
			continue
		}
		fh.Name = filepath.ToSlash(check)
		fh.Method = zip.Store // Zero compression
		ew, err := zw.CreateHeader(fh)
		if err != nil {
			return
		}
		f, err := os.Open(abs)
		if err != nil {
			continue
		}
		_, copyErr := io.CopyBuffer(ew, f, buf)
		_ = f.Close()
		if copyErr != nil {
			return
		}
	}
}

func (s *Server) serveFastSyncCmd(w http.ResponseWriter, r *http.Request, dirPath string, segs []string) {
	tok := s.issueHeaderToken()
	host := r.Host
	if host == "" {
		host = fmt.Sprintf("127.0.0.1:%d", DefaultHTTPPort)
	}
	baseURL := "http://" + host
	folderURLPath := buildURLPath(segs, true)
	folderName := filepath.Base(dirPath)
	if len(segs) == 0 {
		trimmed := strings.TrimRight(s.root, `\/:`)
		if trimmed == "" {
			folderName = "SharedFolder"
		} else {
			folderName = filepath.Base(trimmed)
		}
	}

	safeTitle := strings.NewReplacer(`"`, "", `'`, "", `&`, "_", `|`, "_", `<`, "_", `>`, "_").Replace(folderName)

	script := fmt.Sprintf(`@echo off
setlocal
title FileTooFast Raw Folder Sync - %s
echo ============================================================
echo   FileTooFast Raw Folder Sync (Zero ZIP, All Files Allowed)
echo   Folder: %s
echo ============================================================
powershell -NoProfile -ExecutionPolicy Bypass -Command ^
  "$ErrorActionPreference='Stop'; ^
   Add-Type -AssemblyName System.Windows.Forms; ^
   $dlg = New-Object System.Windows.Forms.FolderBrowserDialog; ^
   $dlg.Description = 'Choose destination folder for %s'; ^
   if ($dlg.ShowDialog() -ne [System.Windows.Forms.DialogResult]::OK) { Write-Host 'Cancelled.'; exit 0 }; ^
   $destRoot = Join-Path $dlg.SelectedPath '%s'; ^
   New-Item -ItemType Directory -Force -Path $destRoot | Out-Null; ^
   $base = '%s'; ^
   $tok = '%s'; ^
   Write-Host 'Scanning folder manifest...'; ^
   $m = Invoke-RestMethod -Uri ($base + '%s?manifest=1') -Headers @{ 'X-FTF-Token' = $tok }; ^
   foreach ($d in $m.dirs) { New-Item -ItemType Directory -Force -Path (Join-Path $destRoot ($d -replace '/','\')) | Out-Null }; ^
   $total = $m.files.Count; $i = 0; ^
   Write-Host ('Downloading ' + $total + ' files directly to: ' + $destRoot); ^
   foreach ($f in $m.files) { ^
     $i++; ^
     $out = Join-Path $destRoot ($f.path -replace '/','\'); ^
     $dir = Split-Path -Parent $out; ^
     if (-not (Test-Path $dir)) { New-Item -ItemType Directory -Force -Path $dir | Out-Null }; ^
     Write-Host ('[' + $i + '/' + $total + '] ' + $f.path); ^
     & curl.exe -f -s -S -L -C - -H ('X-FTF-Token: ' + $tok) -o $out ($base + $f.url); ^
   }; ^
   Write-Host ''; ^
   Write-Host ('DONE! Saved ' + $total + ' files (including all .exe/.dll/.ini) to: ' + $destRoot) -ForegroundColor Green"
echo.
pause
`, safeTitle, safeTitle, safeTitle, safeTitle, baseURL, tok, folderURLPath)

	w.Header().Set("Content-Type", "application/octet-stream")
	w.Header().Set("Content-Disposition", contentDisposition("attachment", "FileTooFast-Sync-"+safeTitle+".cmd"))
	w.Header().Set("Cache-Control", "no-store")
	_, _ = w.Write([]byte(strings.ReplaceAll(script, "\n", "\r\n")))
}
