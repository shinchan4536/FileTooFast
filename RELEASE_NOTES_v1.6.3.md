# FileTooFast v1.6.3

This test build focuses on browser media compatibility and subtitle support.

## Highlights

- Browser-based local-network file and folder browsing with 8-digit PIN access.
- Individual file downloads and folder downloads as ZIP archives.
- Browser media streaming with HTTP range/seek support.
- External SRT/VTT subtitle selection from the shared folder or the receiving device.
- Extraction of supported embedded text subtitle tracks to WebVTT.
- Browser-compatible playback conversion: audio-only media to MP3; video audio to AAC while copying the video stream where supported.
- Existing app identity, launcher icon and GitHub Actions build workflow retained.

## Known limitations

- This is a debug-signed test APK, not a Play Store or production-signed build.
- HTTP is not encrypted; use a trusted local network or phone hotspot.
- Sharing is read-only; remote upload/delete/rename is not supported.
- PGS/VobSub image-based subtitles are not rendered as browser text captions.
- Media playback depends on browser codec support. Compatibility conversion is not guaranteed for every codec/container combination.
- Debug signing keys can differ between CI builds; a later build may require uninstalling the previous copy before installation.
