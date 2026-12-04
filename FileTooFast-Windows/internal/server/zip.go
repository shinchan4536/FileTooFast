package server

import (
	"archive/zip"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
)

// streamUncompressedZIP64 streams an entire directory directly to the HTTP response
// using ZIP_STORED (zero compression, zero temp disk space, full ZIP64 support).
func streamUncompressedZIP64(w http.ResponseWriter, dirPath, downloadName string) {
	w.Header().Set("Content-Type", "application/zip")
	w.Header().Set("Content-Disposition", contentDisposition("attachment", downloadName+".zip"))
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.Header().Set("Cache-Control", "no-store")

	zw := zip.NewWriter(w)
	defer zw.Close()

	buf := make([]byte, 2*1024*1024) // 2 MiB streaming buffer
	_ = filepath.WalkDir(dirPath, func(p string, d os.DirEntry, err error) error {
		if err != nil || p == dirPath {
			return nil
		}
		rel, err := filepath.Rel(dirPath, p)
		if err != nil || strings.HasPrefix(rel, "..") {
			return nil
		}
		zipName := filepath.ToSlash(rel)
		if d.IsDir() {
			_, _ = zw.CreateHeader(&zip.FileHeader{
				Name:   zipName + "/",
				Method: zip.Store,
			})
			return nil
		}
		info, err := d.Info()
		if err != nil || !info.Mode().IsRegular() {
			return nil
		}
		fh, err := zip.FileInfoHeader(info)
		if err != nil {
			return nil
		}
		fh.Name = zipName
		fh.Method = zip.Store // No compression — full LAN speed!

		entryWriter, err := zw.CreateHeader(fh)
		if err != nil {
			return err
		}
		f, err := os.Open(p)
		if err != nil {
			return nil
		}
		_, copyErr := io.CopyBuffer(entryWriter, f, buf)
		_ = f.Close()
		if copyErr != nil {
			return fmt.Errorf("client disconnected: %w", copyErr)
		}
		return nil
	})
}
