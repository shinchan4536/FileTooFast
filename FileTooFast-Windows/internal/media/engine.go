package media

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"
)

type AudioTrack struct {
	StreamIndex int    `json:"streamIndex"`
	AudioIndex  int    `json:"audioIndex"`
	Codec       string `json:"codec"`
	Language    string `json:"language"`
	Title       string `json:"title"`
	Channels    int    `json:"channels"`
	Label       string `json:"label"`
}

type SubtitleTrack struct {
	StreamIndex int    `json:"streamIndex"`
	Codec       string `json:"codec"`
	Language    string `json:"language"`
	Title       string `json:"title"`
	Label       string `json:"label"`
	IsText      bool   `json:"isText"`
	IsImage     bool   `json:"isImage"`
}

type ProbeResult struct {
	Duration       float64         `json:"duration"`
	VideoCodec     string          `json:"videoCodec"`
	VideoWidth     int             `json:"videoWidth"`
	VideoHeight    int             `json:"videoHeight"`
	VideoPixFmt    string          `json:"videoPixFmt"`
	VideoProfile   string          `json:"videoProfile"`
	Container      string          `json:"container"`
	DirectPlay     bool            `json:"directPlay"`
	NeedsTranscode bool            `json:"needsTranscode"`
	Audio          []AudioTrack    `json:"audio"`
	Subtitles      []SubtitleTrack `json:"subtitles"`
}

type tailBuffer struct {
	mu  sync.Mutex
	buf []byte
	max int
}

func (t *tailBuffer) Write(p []byte) (int, error) {
	t.mu.Lock()
	defer t.mu.Unlock()
	t.buf = append(t.buf, p...)
	if len(t.buf) > t.max {
		t.buf = append([]byte(nil), t.buf[len(t.buf)-t.max:]...)
	}
	return len(p), nil
}

func (t *tailBuffer) String() string {
	t.mu.Lock()
	defer t.mu.Unlock()
	return strings.TrimSpace(string(t.buf))
}

type hlsSession struct {
	id            string
	dir           string
	cancel        context.CancelFunc
	lastUsed      time.Time
	filePath      string
	audioIdx      int
	startSec      float64
	transcode     bool
	burnSubStream int
	useFmp4       bool
	done          bool
	exitErr       string
}

type Engine struct {
	ffmpegPath  string
	ffprobePath string
	cacheDir    string
	hlsDir      string

	probeMu    sync.RWMutex
	probeCache map[string]*ProbeResult

	hlsMu       sync.Mutex
	hlsSessions map[string]*hlsSession

	hwOnce    sync.Once
	hwEncoder string
}

var textSubCodecs = map[string]bool{
	"subrip": true, "srt": true, "ass": true, "ssa": true,
	"mov_text": true, "tx3g": true, "webvtt": true, "wvtt": true,
	"text": true, "utf8": true, "ttml": true,
}

var imageSubCodecs = map[string]bool{
	"hdmv_pgs_subtitle": true, "pgssub": true,
	"dvd_subtitle": true, "dvdsub": true,
	"dvb_subtitle": true, "dvbsub": true,
	"xsub": true,
}

func NewEngine() *Engine {
	baseCache := filepath.Join(os.TempDir(), "FileTooFastMedia")
	subCache := filepath.Join(baseCache, "subs")
	hlsDir := filepath.Join(baseCache, "hls")
	_ = os.MkdirAll(subCache, 0o755)
	_ = os.MkdirAll(hlsDir, 0o755)

	if entries, err := os.ReadDir(hlsDir); err == nil {
		for _, de := range entries {
			if de.IsDir() {
				_ = os.RemoveAll(filepath.Join(hlsDir, de.Name()))
			}
		}
	}

	e := &Engine{
		ffmpegPath:  locateBinary("ffmpeg"),
		ffprobePath: locateBinary("ffprobe"),
		cacheDir:    subCache,
		hlsDir:      hlsDir,
		probeCache:  make(map[string]*ProbeResult),
		hlsSessions: make(map[string]*hlsSession),
	}
	go e.cleanupLoop()
	go func() { _ = e.detectVideoEncoder() }()
	return e
}

func locateBinary(name string) string {
	exeName := name
	if filepath.Separator == '\\' {
		exeName = name + ".exe"
	}

	candidates := []string{}
	if exe, err := os.Executable(); err == nil {
		exeDir := filepath.Dir(exe)
		candidates = append(candidates,
			filepath.Join(exeDir, "bin", exeName),
			filepath.Join(exeDir, exeName),
		)
	}
	candidates = append(candidates,
		filepath.Join("bin", exeName),
		exeName,
	)

	for _, c := range candidates {
		if info, err := os.Stat(c); err == nil && !info.IsDir() {
			abs, err := filepath.Abs(c)
			if err == nil {
				return abs
			}
			return c
		}
	}
	if found, err := exec.LookPath(name); err == nil {
		return found
	}
	return ""
}

func (e *Engine) Available() bool {
	return e.ffmpegPath != "" && e.ffprobePath != ""
}

func (e *Engine) StatusText() string {
	if e.Available() {
		return "FFmpeg + FFprobe Ready"
	}
	if e.ffmpegPath == "" && e.ffprobePath == "" {
		return "FFmpeg not found (place ffmpeg.exe & ffprobe.exe in bin\\)"
	}
	return "Partial FFmpeg install (missing ffmpeg or ffprobe)"
}

func (e *Engine) Close() {
	e.hlsMu.Lock()
	for id, s := range e.hlsSessions {
		s.cancel()
		_ = os.RemoveAll(s.dir)
		delete(e.hlsSessions, id)
	}
	e.hlsMu.Unlock()
}

func (e *Engine) cleanupLoop() {
	ticker := time.NewTicker(2 * time.Minute)
	defer ticker.Stop()
	for range ticker.C {
		cutoff := time.Now().Add(-15 * time.Minute)
		e.hlsMu.Lock()
		for id, s := range e.hlsSessions {
			if s.lastUsed.Before(cutoff) {
				s.cancel()
				_ = os.RemoveAll(s.dir)
				delete(e.hlsSessions, id)
			}
		}
		e.hlsMu.Unlock()
	}
}

func (e *Engine) Probe(filePath string) (*ProbeResult, error) {
	info, err := os.Stat(filePath)
	if err != nil {
		return nil, err
	}
	key := fmt.Sprintf("%s|%d|%d", filePath, info.Size(), info.ModTime().UnixNano())

	e.probeMu.RLock()
	if cached, ok := e.probeCache[key]; ok {
		e.probeMu.RUnlock()
		return cached, nil
	}
	e.probeMu.RUnlock()

	ext := strings.ToLower(strings.TrimPrefix(filepath.Ext(filePath), "."))
	if e.ffprobePath == "" {
		res := &ProbeResult{
			Container:  ext,
			DirectPlay: ext == "mp4" || ext == "webm" || ext == "m4v" || ext == "mp3" || ext == "m4a" || ext == "wav" || ext == "ogg",
		}
		return res, nil
	}

	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()

	cmd := exec.CommandContext(ctx, e.ffprobePath,
		"-v", "quiet",
		"-probesize", "5M",
		"-analyzeduration", "2000000",
		"-print_format", "json",
		"-show_entries", "format=duration:stream=index,codec_type,codec_name,channels,width,height,pix_fmt,profile:stream_tags=language,title",
		filePath,
	)
	hideWindow(cmd)
	out, err := cmd.Output()
	if err != nil {
		return nil, fmt.Errorf("ffprobe failed: %w", err)
	}

	var parsed struct {
		Format struct {
			Duration string `json:"duration"`
		} `json:"format"`
		Streams []struct {
			Index     int               `json:"index"`
			CodecType string            `json:"codec_type"`
			CodecName string            `json:"codec_name"`
			Channels  int               `json:"channels"`
			Width     int               `json:"width"`
			Height    int               `json:"height"`
			PixFmt    string            `json:"pix_fmt"`
			Profile   string            `json:"profile"`
			Tags      map[string]string `json:"tags"`
		} `json:"streams"`
	}
	if err := json.Unmarshal(out, &parsed); err != nil {
		return nil, err
	}

	dur, _ := strconv.ParseFloat(parsed.Format.Duration, 64)
	res := &ProbeResult{
		Duration:  dur,
		Container: ext,
	}

	audioCounter := 0
	for _, st := range parsed.Streams {
		codec := strings.ToLower(st.CodecName)
		lang := tagValue(st.Tags, "language")
		if strings.EqualFold(lang, "und") {
			lang = ""
		}
		title := tagValue(st.Tags, "title")

		switch strings.ToLower(st.CodecType) {
		case "video":
			if res.VideoCodec == "" && codec != "mjpeg" && codec != "png" && codec != "webp" {
				res.VideoCodec = codec
				res.VideoWidth = st.Width
				res.VideoHeight = st.Height
				res.VideoPixFmt = strings.ToLower(st.PixFmt)
				res.VideoProfile = st.Profile
			}
		case "audio":
			label := buildTrackLabel(title, lang, codec, fmt.Sprintf("Audio %d", audioCounter+1))
			res.Audio = append(res.Audio, AudioTrack{
				StreamIndex: st.Index,
				AudioIndex:  audioCounter,
				Codec:       codec,
				Language:    lang,
				Title:       title,
				Channels:    st.Channels,
				Label:       label,
			})
			audioCounter++
		case "subtitle":
			label := buildTrackLabel(title, lang, codec, fmt.Sprintf("Subtitle %d", st.Index))
			isText := textSubCodecs[codec]
			isImg := imageSubCodecs[codec]
			res.Subtitles = append(res.Subtitles, SubtitleTrack{
				StreamIndex: st.Index,
				Codec:       codec,
				Language:    lang,
				Title:       title,
				Label:       label,
				IsText:      isText,
				IsImage:     isImg,
			})
		}
	}

	// Detect video codecs/pixel formats that stall or fail in browser MSE (10-bit H.264/HEVC, MPEG-4/Xvid, VC-1, MPEG-2)
	is10Bit := strings.Contains(res.VideoPixFmt, "10") || strings.Contains(res.VideoPixFmt, "12") ||
		strings.Contains(strings.ToLower(res.VideoProfile), "10")
	switch res.VideoCodec {
	case "":
		res.NeedsTranscode = false
	case "h264":
		res.NeedsTranscode = is10Bit
	case "hevc", "h265":
		// 10-bit HEVC (Main 10) frequently freezes video while audio plays in Chrome/Android fMP4 MSE
		res.NeedsTranscode = is10Bit
	case "vp9", "vp8", "av1":
		res.NeedsTranscode = false
	default:
		res.NeedsTranscode = true
	}

	// Direct play is safe when container is mp4/webm, video is browser-native 8-bit h264/vp9/vp8/av1, and <= 1 browser-safe audio track.
	videoOK := !res.NeedsTranscode && (res.VideoCodec == "" || res.VideoCodec == "h264" || res.VideoCodec == "vp9" || res.VideoCodec == "vp8" || res.VideoCodec == "av1")
	audioOK := len(res.Audio) <= 1
	if len(res.Audio) == 1 {
		ac := res.Audio[0].Codec
		audioOK = ac == "aac" || ac == "mp3" || ac == "opus" || ac == "vorbis" || ac == "flac"
	}
	containerOK := ext == "mp4" || ext == "m4v" || ext == "webm" || ext == "mp3" || ext == "m4a" || ext == "wav" || ext == "ogg"
	res.DirectPlay = containerOK && videoOK && audioOK

	e.probeMu.Lock()
	e.probeCache[key] = res
	e.probeMu.Unlock()
	return res, nil
}

// findNearestKeyframe inspects packet headers (zero frame decoding) near targetSec
// so -noaccurate_seek lands on an exact known keyframe and subtitles stay perfectly synced.
func (e *Engine) findNearestKeyframe(filePath string, targetSec float64) (float64, bool) {
	if e.ffprobePath == "" || targetSec < 0.5 {
		return targetSec, false
	}
	winStart := targetSec - 20.0
	if winStart < 0 {
		winStart = 0
	}
	winEnd := targetSec + 0.5

	ctx, cancel := context.WithTimeout(context.Background(), 2500*time.Millisecond)
	defer cancel()

	cmd := exec.CommandContext(ctx, e.ffprobePath,
		"-v", "quiet",
		"-read_intervals", fmt.Sprintf("%.2f%%%.2f", winStart, winEnd),
		"-select_streams", "v:0",
		"-show_entries", "packet=pts_time,dts_time,flags",
		"-of", "csv=p=0",
		filePath,
	)
	hideWindow(cmd)
	out, err := cmd.Output()
	if err != nil || len(out) == 0 {
		return targetSec, false
	}

	best := -1.0
	lines := strings.Split(string(out), "\n")
	for _, line := range lines {
		line = strings.TrimSpace(line)
		if line == "" {
			continue
		}
		parts := strings.Split(line, ",")
		if len(parts) < 3 {
			continue
		}
		flags := strings.TrimSpace(parts[len(parts)-1])
		if !strings.Contains(flags, "K") {
			continue
		}
		tStr := strings.TrimSpace(parts[0])
		if tStr == "" || tStr == "N/A" {
			tStr = strings.TrimSpace(parts[1])
		}
		t, err := strconv.ParseFloat(tStr, 64)
		if err != nil || t < 0 {
			continue
		}
		if t <= targetSec+0.25 && t > best {
			best = t
		}
	}
	if best >= 0 {
		return best, true
	}
	return targetSec, false
}

func tagValue(tags map[string]string, key string) string {
	for k, v := range tags {
		if strings.EqualFold(k, key) {
			return strings.TrimSpace(v)
		}
	}
	return ""
}

func buildTrackLabel(title, lang, codec, fallback string) string {
	base := fallback
	switch {
	case title != "" && lang != "":
		base = fmt.Sprintf("%s (%s)", title, strings.ToUpper(lang))
	case title != "":
		base = title
	case lang != "":
		base = strings.ToUpper(lang)
	}
	if codec != "" {
		return fmt.Sprintf("%s · %s", base, strings.ToUpper(codec))
	}
	return base
}

func (e *Engine) detectVideoEncoder() string {
	e.hwOnce.Do(func() {
		e.hwEncoder = "libx264"
		if e.ffmpegPath == "" {
			return
		}
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		cmd := exec.CommandContext(ctx, e.ffmpegPath, "-hide_banner", "-encoders")
		hideWindow(cmd)
		out, err := cmd.Output()
		if err != nil {
			return
		}
		text := string(out)
		for _, enc := range []string{"h264_nvenc", "h264_qsv", "h264_amf"} {
			if strings.Contains(text, enc) {
				testCtx, testCancel := context.WithTimeout(context.Background(), 4*time.Second)
				testCmd := exec.CommandContext(testCtx, e.ffmpegPath,
					"-hide_banner", "-loglevel", "error",
					"-f", "lavfi", "-i", "color=c=black:s=160x90:d=0.1",
					"-frames:v", "1", "-pix_fmt", "yuv420p", "-c:v", enc, "-f", "null", "-",
				)
				hideWindow(testCmd)
				err := testCmd.Run()
				testCancel()
				if err == nil {
					e.hwEncoder = enc
					return
				}
			}
		}
	})
	return e.hwEncoder
}

func (e *Engine) StartHLS(filePath string, audioIdx int, startSec float64, transcodeVideo bool, burnSubStream int) (string, float64, error) {
	if e.ffmpegPath == "" {
		return "", startSec, fmt.Errorf("ffmpeg.exe is not installed in the bin folder")
	}
	if _, err := os.Stat(filePath); err != nil {
		return "", startSec, fmt.Errorf("source video not found: %w", err)
	}
	if audioIdx < 0 {
		audioIdx = 0
	}
	if startSec < 0 {
		startSec = 0
	}

	probe, _ := e.Probe(filePath)
	videoCodec := ""
	videoW, videoH := 0, 0
	if probe != nil {
		videoCodec = probe.VideoCodec
		videoW = probe.VideoWidth
		videoH = probe.VideoHeight
		if probe.NeedsTranscode {
			transcodeVideo = true
		}
	}

	// Burning in image-based subtitles (HDMV_PGS_SUBTITLE / VobSub) requires video re-encoding
	if burnSubStream >= 0 {
		transcodeVideo = true
	}

	// Use MPEG-TS (.ts) for H.264 (both copy and transcoded): far more resilient against Chrome MSE freezes
	// than fMP4 when remuxing MKVs. Use fMP4 (.m4s) only when copying HEVC/VP9/AV1.
	useFmp4 := !transcodeVideo && (videoCodec == "hevc" || videoCodec == "h265" || videoCodec == "vp9" || videoCodec == "av1")

	// Determine exact starting timestamp so A/V and subtitles stay tightly synced after any seek.
	actualStart := startSec
	ffSeekSec := startSec
	if !transcodeVideo && startSec > 0.5 {
		if kf, ok := e.findNearestKeyframe(filePath, startSec); ok {
			actualStart = kf
			// Small +0.05s nudge ensures -noaccurate_seek lands squarely on keyframe kf instead of the prior one
			ffSeekSec = kf + 0.05
		}
	}

	rawID := make([]byte, 10)
	_, _ = rand.Read(rawID)
	id := hex.EncodeToString(rawID)
	dir := filepath.Join(e.hlsDir, id)
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return "", actualStart, err
	}

	e.hlsMu.Lock()
	for len(e.hlsSessions) >= 2 {
		var oldestID string
		var oldestTime time.Time
		for k, s := range e.hlsSessions {
			if oldestID == "" || s.lastUsed.Before(oldestTime) {
				oldestID = k
				oldestTime = s.lastUsed
			}
		}
		if oldestID == "" {
			break
		}
		e.hlsSessions[oldestID].cancel()
		_ = os.RemoveAll(e.hlsSessions[oldestID].dir)
		delete(e.hlsSessions, oldestID)
	}
	e.hlsMu.Unlock()

	ctx, cancel := context.WithCancel(context.Background())
	// Do NOT pass +genpts: overwriting PTS from DTS breaks B-frame ordering in MKVs and freezes Chrome video!
	args := []string{
		"-hide_banner", "-loglevel", "error", "-y",
		"-probesize", "5M",
		"-analyzeduration", "2000000",
		"-fflags", "+discardcorrupt",
		"-err_detect", "ignore_err",
	}
	if startSec > 0.5 {
		if !transcodeVideo {
			// -noaccurate_seek keeps video & audio locked on the same keyframe instead of creating multi-second A/V skew
			args = append(args, "-noaccurate_seek")
		}
		args = append(args, "-ss", fmt.Sprintf("%.3f", ffSeekSec))
	}
	args = append(args, "-i", filePath)

	if burnSubStream >= 0 {
		var fc string
		if videoW > 0 && videoH > 0 {
			fc = fmt.Sprintf("[0:%d]scale=w=%d:h=%d:force_original_aspect_ratio=decrease[sub];[0:v:0][sub]overlay=(W-w)/2:(H-h)/2:eof_action=pass:shortest=0,format=yuv420p[v]", burnSubStream, videoW, videoH)
		} else {
			fc = fmt.Sprintf("[0:v:0][0:%d]overlay=eof_action=pass:shortest=0,format=yuv420p[v]", burnSubStream)
		}
		args = append(args,
			"-filter_complex", fc,
			"-map", "[v]",
			"-map", fmt.Sprintf("0:a:%d?", audioIdx),
		)
	} else {
		args = append(args,
			"-map", "0:v:0?",
			"-map", fmt.Sprintf("0:a:%d?", audioIdx),
		)
	}

	args = append(args,
		"-max_muxing_queue_size", "4096",
		"-avoid_negative_ts", "make_zero",
	)

	if transcodeVideo {
		enc := e.detectVideoEncoder()
		args = append(args, "-c:v", enc)
		if enc == "libx264" {
			args = append(args, "-preset", "veryfast", "-crf", "22", "-profile:v", "high", "-level", "4.1", "-tune", "zerolatency")
		} else {
			args = append(args, "-b:v", "8M", "-maxrate", "10M", "-bufsize", "16M")
		}
		if burnSubStream < 0 {
			args = append(args, "-pix_fmt", "yuv420p")
		}
		args = append(args,
			"-g", "48", "-keyint_min", "48", "-sc_threshold", "0",
			"-force_key_frames", "expr:gte(t,n_forced*2)",
		)
	} else {
		args = append(args, "-c:v", "copy")
		if videoCodec == "h264" && !useFmp4 {
			// Ensure SPS/PPS headers precede every IDR frame in MPEG-TS segments
			args = append(args, "-bsf:v", "h264_mp4toannexb")
		} else if videoCodec == "hevc" || videoCodec == "h265" {
			args = append(args, "-tag:v", "hvc1")
		}
	}

	// Always output clean stereo AAC with async resampling to prevent A/V drift on dual-audio MKVs (<2% CPU)
	args = append(args,
		"-c:a", "aac", "-b:a", "192k", "-ac", "2",
		"-af", "aresample=async=1:min_hard_comp=0.100000",
		"-sn", "-dn",
		"-f", "hls",
		"-hls_list_size", "0",
		"-hls_playlist_type", "event",
	)

	if useFmp4 {
		args = append(args,
			"-hls_time", "4",
			"-hls_segment_type", "fmp4",
			"-hls_fmp4_init_filename", "init.mp4",
			"-hls_flags", "independent_segments+temp_file",
			"-hls_segment_filename", "seg_%05d.m4s",
			"index.m3u8",
		)
	} else {
		segTime := "4"
		if transcodeVideo {
			segTime = "2"
		}
		args = append(args,
			"-hls_time", segTime,
			"-hls_segment_type", "mpegts",
			"-hls_flags", "independent_segments+temp_file",
			"-hls_segment_filename", "seg_%05d.ts",
			"index.m3u8",
		)
	}

	cmd := exec.CommandContext(ctx, e.ffmpegPath, args...)
	cmd.Dir = dir
	hideWindow(cmd)
	stderr := &tailBuffer{max: 8192}
	cmd.Stderr = stderr
	if err := cmd.Start(); err != nil {
		cancel()
		_ = os.RemoveAll(dir)
		return "", actualStart, err
	}

	sess := &hlsSession{
		id:            id,
		dir:           dir,
		cancel:        cancel,
		lastUsed:      time.Now(),
		filePath:      filePath,
		audioIdx:      audioIdx,
		startSec:      actualStart,
		transcode:     transcodeVideo,
		burnSubStream: burnSubStream,
		useFmp4:       useFmp4,
	}

	e.hlsMu.Lock()
	e.hlsSessions[id] = sess
	e.hlsMu.Unlock()

	doneCh := make(chan error, 1)
	go func() {
		err := cmd.Wait()
		e.hlsMu.Lock()
		sess.done = true
		if err != nil {
			msg := stderr.String()
			if msg == "" {
				msg = err.Error()
			}
			sess.exitErr = msg
		}
		e.hlsMu.Unlock()
		doneCh <- err
	}()

	playlistPath := filepath.Join(dir, "index.m3u8")
	initPath := filepath.Join(dir, "init.mp4")
	segNeedle := []byte(".ts")
	if useFmp4 {
		segNeedle = []byte(".m4s")
	}

	ready := func() bool {
		if useFmp4 {
			if initInfo, err1 := os.Stat(initPath); err1 != nil || initInfo.Size() == 0 {
				return false
			}
		}
		raw, err2 := os.ReadFile(playlistPath)
		return err2 == nil && bytes.Contains(raw, segNeedle)
	}

	deadline := time.Now().Add(25 * time.Second)
	for time.Now().Before(deadline) {
		if ready() {
			return id, actualStart, nil
		}
		select {
		case err := <-doneCh:
			if ready() {
				return id, actualStart, nil
			}
			cancel()
			_ = os.RemoveAll(dir)
			e.hlsMu.Lock()
			delete(e.hlsSessions, id)
			e.hlsMu.Unlock()
			msg := stderr.String()
			if msg == "" && err != nil {
				msg = err.Error()
			}
			return "", actualStart, fmt.Errorf("ffmpeg failed to start HLS: %s", msg)
		case <-time.After(120 * time.Millisecond):
		}
	}

	return id, actualStart, nil
}

func (e *Engine) ResolveHLSFile(sessionID, fileName string) (string, bool, string) {
	if strings.Contains(fileName, "/") || strings.Contains(fileName, "\\") || strings.Contains(fileName, "..") {
		return "", false, ""
	}
	e.hlsMu.Lock()
	sess, ok := e.hlsSessions[sessionID]
	exitErr := ""
	if ok {
		sess.lastUsed = time.Now()
		exitErr = sess.exitErr
	}
	e.hlsMu.Unlock()
	if !ok {
		return "", false, ""
	}
	return filepath.Join(sess.dir, fileName), true, exitErr
}

func (e *Engine) StopHLS(sessionID string) {
	e.hlsMu.Lock()
	sess, ok := e.hlsSessions[sessionID]
	if ok {
		sess.cancel()
		_ = os.RemoveAll(sess.dir)
		delete(e.hlsSessions, sessionID)
	}
	e.hlsMu.Unlock()
}

func (e *Engine) ExtractSubtitleVTT(filePath string, streamIdx int) (string, error) {
	if e.ffmpegPath == "" {
		return "", fmt.Errorf("ffmpeg.exe is required to extract embedded subtitles")
	}
	info, err := os.Stat(filePath)
	if err != nil {
		return "", err
	}
	sum := sha256.Sum256([]byte(fmt.Sprintf("%s|%d|%d|%d", filePath, info.Size(), info.ModTime().UnixNano(), streamIdx)))
	outPath := filepath.Join(e.cacheDir, hex.EncodeToString(sum[:])+".vtt")
	if fi, err := os.Stat(outPath); err == nil && fi.Size() > 8 {
		return outPath, nil
	}

	tmpPath := outPath + ".tmp"
	ctx, cancel := context.WithTimeout(context.Background(), 120*time.Second)
	defer cancel()

	cmd := exec.CommandContext(ctx, e.ffmpegPath,
		"-hide_banner", "-loglevel", "error", "-y",
		"-probesize", "5M", "-analyzeduration", "2000000",
		"-i", filePath,
		"-map", fmt.Sprintf("0:%d", streamIdx),
		"-vn", "-an", "-dn",
		"-c:s", "webvtt", "-f", "webvtt",
		tmpPath,
	)
	hideWindow(cmd)
	if out, err := cmd.CombinedOutput(); err != nil {
		_ = os.Remove(tmpPath)
		return "", fmt.Errorf("subtitle extraction failed: %s", strings.TrimSpace(string(out)))
	}
	if err := os.Rename(tmpPath, outPath); err != nil {
		_ = os.Remove(tmpPath)
		return "", err
	}
	return outPath, nil
}

var srtTimeRe = regexp.MustCompile(`(?m)^([ \t]*\d{2}:\d{2}:\d{2}),(\d{3})([ \t]+-->[ \t]+)(\d{2}:\d{2}:\d{2}),(\d{3})`)

func (e *Engine) ExternalSubtitleToVTT(filePath string) ([]byte, error) {
	ext := strings.ToLower(filepath.Ext(filePath))
	if (ext == ".ass" || ext == ".ssa") && e.ffmpegPath != "" {
		ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
		defer cancel()
		cmd := exec.CommandContext(ctx, e.ffmpegPath,
			"-hide_banner", "-loglevel", "error",
			"-i", filePath,
			"-f", "webvtt", "pipe:1",
		)
		hideWindow(cmd)
		if out, err := cmd.Output(); err == nil && len(out) > 6 {
			return out, nil
		}
	}

	raw, err := os.ReadFile(filePath)
	if err != nil {
		return nil, err
	}
	raw = bytes.TrimPrefix(raw, []byte{0xEF, 0xBB, 0xBF})
	text := strings.ReplaceAll(string(raw), "\r\n", "\n")
	text = strings.ReplaceAll(text, "\r", "\n")
	text = strings.TrimLeft(text, "\n")

	if ext == ".srt" {
		converted := srtTimeRe.ReplaceAllString(text, "$1.$2$3$4.$5")
		return []byte("WEBVTT\n\n" + converted), nil
	}
	if strings.HasPrefix(text, "WEBVTT") {
		return []byte(text), nil
	}
	return []byte("WEBVTT\n\n" + text), nil
}
