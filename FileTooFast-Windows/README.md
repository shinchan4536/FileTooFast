# FileTooFast (Windows Desktop App — Go + Wails v2)

Native Windows sender application that delivers maximum LAN transfer speed, 1-scan QR pairing, raw zero-ZIP folder transfers, and on-the-fly multi-audio/subtitle video streaming to any modern browser.

## Features
- **1-Page Windows Sender Hub:** Quick-select drive pills (`C:\`, `D:\`, etc.), native folder picker, Start/Stop Server, QR code, 8-digit PIN, and network adapter switcher.
- **Kernel Zero-Copy HTTP Server (`:8000`):** Uses Go `http.ServeContent` (Windows `TransmitFile`) without pinning `SO_SNDBUF`, allowing Winsock Dynamic Send Buffering to saturate gigabit / Wi-Fi 6 LANs.
- **Zero-Double-Storage Raw Folder Transfers (`:2121`):** Built-in read-only FTP server using the same shared folder and 8-digit PIN. Open `ftp://<ip>:2121` in Windows File Explorer or macOS Finder (username `filetoofast`, password = 8-digit PIN) to drag-and-drop full folders including `.exe`, `.dll`, and `.ini` files with zero ZIP extraction.
- **Browser Video Player (FFprobe + FFmpeg):**
  - Direct Play (0% CPU) for compatible MP4/WebM files.
  - On-the-fly fMP4 HLS (`-c:v copy` — zero video re-encoding) for MKV and multi-audio files, with embedded audio track switching, embedded text subtitle extraction, PC sibling subtitles, and local external `.srt`/`.vtt`/`.ass` loading.
  - Automatic GPU hardware transcode fallback (`h264_nvenc` -> `h264_qsv` -> `h264_amf` -> `libx264`).

## Build from the FileTooFast monorepo

This project lives in `FileTooFast-Windows/` in the main FileTooFast repository. Its workflow is stored at the repository root in `.github/workflows/build-windows.yml`.

- Push a change under `FileTooFast-Windows/` to trigger the Windows build, or run **Build FileTooFast Windows Desktop App** manually from GitHub Actions.
- The workflow builds this directory and publishes the `FileTooFast-Windows-App` artifact.

## Local Build (Optional)
```powershell
go install github.com/wailsapp/wails/v2/cmd/wails@v2.17.1
go mod tidy
wails build -clean -platform windows/amd64
```
