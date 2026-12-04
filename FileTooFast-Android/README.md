# FileTooFast (Android APK — Full Feature Parity)

Native Android sender & media streaming server with full parity with the Windows desktop edition:

- **3-Stage Transfer Hub UI:** Start Screen -> 2-Option Method Chooser (**Browser Method** vs. **FTP Method**) -> Device-specific Laptop & Mobile setup guides with 1-click copy buttons.
- **HTTP Server (`:8000`):** 1-scan QR pairing, 8-digit PIN authentication, Direct Folder Save (largest-first, 16 MiB write batching, background close pool, one-time `chrome://flags` helper), uncompressed ZIP64 folder downloads, and 1-click Windows `.cmd` sync.
- **FFmpeg + FFprobe Media Streaming Engine:** Direct Play (`206 Partial Content`), on-the-fly HLS (`-c:v copy` and `libx264` transcoding), embedded multi-audio track switching, embedded text subtitle extraction, PGS/VobSub image subtitle burn-in, sibling/local `.srt`/`.vtt`/`.ass` subtitles with `-0.5s`/`+0.5s` delay sync, and Force Video Transcode mode.
- **Read-Only Passive FTP Server (`:2121`):** Zero-ZIP, 0-second finalizing folder transfers for CX File Explorer, Windows File Explorer, and macOS Finder.

## Build from the FileTooFast monorepo

This project lives in `FileTooFast-Android/` in the main FileTooFast repository. Its workflow is stored at the repository root in `.github/workflows/build-android.yml`.

- Push a change under `FileTooFast-Android/` to trigger the Android build, or run **Build FileTooFast Android APK** manually from GitHub Actions.
- The workflow builds this directory and publishes the `FileTooFast-Android-APK` artifact.
