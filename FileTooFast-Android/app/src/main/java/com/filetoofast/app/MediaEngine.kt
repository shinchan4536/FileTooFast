package com.filetoofast.app

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.FFprobeKit
import com.arthenica.ffmpegkit.ReturnCode
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class MediaEngine(context: Context) {
    companion object {
        private val TEXT_SUB_CODECS = setOf(
            "subrip", "srt", "ass", "ssa",
            "mov_text", "tx3g", "webvtt", "wvtt",
            "text", "utf8", "ttml", "sami",
            "microdvd", "jacosub", "mpl2", "pjs",
            "realtext", "stl", "subviewer", "subviewer1", "vplayer"
        )
        private val IMAGE_SUB_CODECS = setOf(
            "hdmv_pgs_subtitle", "pgssub",
            "dvd_subtitle", "dvdsub",
            "dvb_subtitle", "dvbsub",
            "xsub"
        )
        private val SRT_TIME_RE = Regex(
            """(?m)^([ \t]*\d{2}:\d{2}:\d{2}),(\d{3})([ \t]+-->[ \t]+)(\d{2}:\d{2}:\d{2}),(\d{3})"""
        )
    }

    private class HlsSession(
        val id: String,
        val dir: File,
        val kitSessionId: Long,
        @Volatile var lastUsed: Long,
        @Volatile var done: Boolean = false,
        @Volatile var cancelled: Boolean = false,
        @Volatile var exitErr: String = ""
    )

    private val subCacheDir: File
    private val hlsRootDir: File
    private val probeCache = ConcurrentHashMap<String, JSONObject>()
    private val hlsSessions = LinkedHashMap<String, HlsSession>()
    private val hlsLock = Any()

    @Volatile private var kitAvailable = false
    @Volatile private var kitVersion = ""

    init {
        val baseCache = File(context.cacheDir, "FileTooFastMedia")
        subCacheDir = File(baseCache, "subs").apply { mkdirs() }
        hlsRootDir = File(baseCache, "hls").apply {
            if (exists()) deleteRecursively()
            mkdirs()
        }

        try {
            val ver = FFmpegKitConfig.getFFmpegVersion()
            if (!ver.isNullOrBlank()) {
                kitVersion = ver.trim()
                kitAvailable = true
            }
        } catch (_: Throwable) {
            kitAvailable = false
        }
    }

    fun available(): Boolean = kitAvailable

    fun statusText(): String = when {
        kitAvailable -> "FFmpeg $kitVersion + FFprobe Ready (HLS · Multi-Audio · Subtitles)"
        else -> "Direct Play Ready"
    }

    fun closeAll() {
        synchronized(hlsLock) {
            for (s in hlsSessions.values) {
                s.cancelled = true
                try { FFmpegKit.cancel(s.kitSessionId) } catch (_: Throwable) {}
                try { s.dir.deleteRecursively() } catch (_: Throwable) {}
            }
            hlsSessions.clear()
        }
    }

    fun cleanupStale() {
        val cutoff = System.currentTimeMillis() - 15 * 60 * 1000L
        synchronized(hlsLock) {
            val it = hlsSessions.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                if (entry.value.lastUsed < cutoff) {
                    entry.value.cancelled = true
                    try { FFmpegKit.cancel(entry.value.kitSessionId) } catch (_: Throwable) {}
                    try { entry.value.dir.deleteRecursively() } catch (_: Throwable) {}
                    it.remove()
                }
            }
        }
    }

    private fun extractJsonObject(raw: String?): JSONObject? {
        if (raw.isNullOrBlank()) return null
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return try {
            JSONObject(raw.substring(start, end + 1))
        } catch (_: Throwable) {
            null
        }
    }

    fun probe(file: File): JSONObject {
        val key = "${file.absolutePath}|${file.length()}|${file.lastModified()}"
        probeCache[key]?.let { return it }

        val ext = file.extension.lowercase(Locale.US)
        if (!kitAvailable) {
            val fallback = probeFallbackAndroid(file, ext)
            probeCache[key] = fallback
            return fallback
        }

        // 1. Primary probe via FFprobeKit.executeWithArguments (larger probesize/analyzeduration catches all audio + SubRip tracks)
        var parsed: JSONObject? = null
        try {
            val session = FFprobeKit.executeWithArguments(
                arrayOf(
                    "-v", "quiet",
                    "-probesize", "10M",
                    "-analyzeduration", "5000000",
                    "-print_format", "json",
                    "-show_entries", "format=duration:stream=index,codec_type,codec_name,channels,width,height,pix_fmt,profile:stream_tags=language,title",
                    file.absolutePath
                )
            )
            if (ReturnCode.isSuccess(session.returnCode)) {
                parsed = extractJsonObject(session.output)
            }
        } catch (_: Throwable) {}

        // 2. Secondary native FFprobeKit fallback via getMediaInformation
        if (parsed == null) {
            try {
                val infoSession = FFprobeKit.getMediaInformation(file.absolutePath)
                parsed = infoSession.mediaInformation?.allProperties
            } catch (_: Throwable) {}
        }

        if (parsed == null) {
            val fallback = probeFallbackAndroid(file, ext)
            probeCache[key] = fallback
            return fallback
        }

        val dur = parsed.optJSONObject("format")?.optString("duration")?.toDoubleOrNull() ?: 0.0
        val streams = parsed.optJSONArray("streams") ?: JSONArray()

        var videoCodec = ""
        var videoWidth = 0
        var videoHeight = 0
        var videoPixFmt = ""
        var videoProfile = ""
        val audioArr = JSONArray()
        val subsArr = JSONArray()
        var audioCounter = 0

        for (i in 0 until streams.length()) {
            val st = streams.optJSONObject(i) ?: continue
            val idx = st.optInt("index", i)
            val cType = st.optString("codec_type", "").lowercase(Locale.US)
            val codec = st.optString("codec_name", "").lowercase(Locale.US)
            val tags = st.optJSONObject("tags")
            var lang = tagValue(tags, "language")
            if (lang.equals("und", ignoreCase = true)) lang = ""
            val title = tagValue(tags, "title")

            when (cType) {
                "video" -> {
                    if (videoCodec.isEmpty() && codec !in setOf("mjpeg", "png", "webp")) {
                        videoCodec = codec
                        videoWidth = st.optInt("width", 0)
                        videoHeight = st.optInt("height", 0)
                        videoPixFmt = st.optString("pix_fmt", "").lowercase(Locale.US)
                        videoProfile = st.optString("profile", "")
                    }
                }
                "audio" -> {
                    val label = buildTrackLabel(title, lang, codec, "Audio ${audioCounter + 1}")
                    audioArr.put(JSONObject().apply {
                        put("streamIndex", idx)
                        put("audioIndex", audioCounter)
                        put("codec", codec)
                        put("language", lang)
                        put("title", title)
                        put("channels", st.optInt("channels", 2))
                        put("label", label)
                    })
                    audioCounter++
                }
                "subtitle" -> {
                    val label = buildTrackLabel(title, lang, codec, "Subtitle ${subsArr.length() + 1}")
                    val isText = codec in TEXT_SUB_CODECS
                    val isImg = codec in IMAGE_SUB_CODECS
                    subsArr.put(JSONObject().apply {
                        put("streamIndex", idx)
                        put("codec", codec)
                        put("language", lang)
                        put("title", title)
                        put("label", label)
                        put("isText", isText)
                        put("isImage", isImg)
                    })
                }
            }
        }

        val is10Bit = videoPixFmt.contains("10") || videoPixFmt.contains("12") ||
            videoProfile.lowercase(Locale.US).contains("10")
        val needsTranscode = when (videoCodec) {
            "" -> false
            "h264", "hevc", "h265" -> is10Bit
            "vp9", "vp8", "av1" -> false
            else -> true
        }

        val videoOk = !needsTranscode && (videoCodec.isEmpty() || videoCodec in setOf("h264", "vp9", "vp8", "av1"))
        var audioOk = audioArr.length() <= 1
        if (audioArr.length() == 1) {
            val ac = audioArr.getJSONObject(0).optString("codec", "")
            audioOk = ac in setOf("aac", "mp3", "opus", "vorbis", "flac")
        }
        val containerOk = ext in setOf("mp4", "m4v", "webm", "mp3", "m4a", "wav", "ogg")
        val directPlay = containerOk && videoOk && audioOk

        val res = JSONObject().apply {
            put("duration", dur)
            put("videoCodec", videoCodec)
            put("videoWidth", videoWidth)
            put("videoHeight", videoHeight)
            put("videoPixFmt", videoPixFmt)
            put("videoProfile", videoProfile)
            put("container", ext)
            put("directPlay", directPlay)
            put("needsTranscode", needsTranscode)
            put("audio", audioArr)
            put("subtitles", subsArr)
        }
        probeCache[key] = res
        return res
    }

    private fun probeFallbackAndroid(file: File, ext: String): JSONObject {
        var dur = 0.0
        var videoCodec = ""
        val audioArr = JSONArray()
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(file.absolutePath)
            dur = (mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) / 1000.0
        } catch (_: Exception) {
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            var aIdx = 0
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME)?.lowercase(Locale.US) ?: continue
                if (mime.startsWith("video/") && videoCodec.isEmpty()) {
                    videoCodec = mime.substringAfter('/')
                } else if (mime.startsWith("audio/")) {
                    val lang = if (fmt.containsKey(MediaFormat.KEY_LANGUAGE)) fmt.getString(MediaFormat.KEY_LANGUAGE) ?: "" else ""
                    val c = mime.substringAfter('/')
                    audioArr.put(JSONObject().apply {
                        put("streamIndex", i)
                        put("audioIndex", aIdx)
                        put("codec", c)
                        put("language", lang)
                        put("title", "")
                        put("channels", 2)
                        put("label", buildTrackLabel("", if (lang == "und") "" else lang, c, "Audio ${aIdx + 1}"))
                    })
                    aIdx++
                }
            }
        } catch (_: Exception) {
        } finally {
            try { extractor.release() } catch (_: Exception) {}
        }
        return JSONObject().apply {
            put("duration", dur)
            put("videoCodec", videoCodec)
            put("videoWidth", 0)
            put("videoHeight", 0)
            put("videoPixFmt", "")
            put("videoProfile", "")
            put("container", ext)
            put("directPlay", ext in setOf("mp4", "m4v", "webm", "mp3", "m4a", "wav", "ogg"))
            put("needsTranscode", false)
            put("audio", audioArr)
            put("subtitles", JSONArray())
        }
    }

    private fun findNearestKeyframe(file: File, targetSec: Double): Double? {
        if (!kitAvailable || targetSec < 0.5) return null
        val winStart = (targetSec - 20.0).coerceAtLeast(0.0)
        val winEnd = targetSec + 0.5
        return try {
            val session = FFprobeKit.executeWithArguments(
                arrayOf(
                    "-v", "quiet",
                    "-read_intervals", String.format(Locale.US, "%.2f%%%.2f", winStart, winEnd),
                    "-select_streams", "v:0",
                    "-show_entries", "packet=pts_time,dts_time,flags",
                    "-of", "csv=p=0",
                    file.absolutePath
                )
            )
            val out = session.output ?: return null
            var best = -1.0
            for (rawLine in out.split('\n')) {
                val line = rawLine.trim()
                if (line.isEmpty()) continue
                val parts = line.split(',')
                if (parts.size < 3) continue
                if (!parts.last().contains('K')) continue
                var tStr = parts[0].trim()
                if (tStr.isEmpty() || tStr == "N/A") tStr = parts[1].trim()
                val t = tStr.toDoubleOrNull() ?: continue
                if (t >= 0.0 && t <= targetSec + 0.25 && t > best) {
                    best = t
                }
            }
            if (best >= 0.0) best else null
        } catch (_: Throwable) {
            null
        }
    }

    fun startHls(
        file: File,
        audioIdxIn: Int,
        startSecIn: Double,
        transcodeVideoIn: Boolean,
        burnSubStream: Int
    ): Pair<String, Double> {
        if (!kitAvailable) {
            throw IllegalStateException("FFmpeg is not available on this device")
        }
        val audioIdx = audioIdxIn.coerceAtLeast(0)
        val startSec = startSecIn.coerceAtLeast(0.0)
        var transcodeVideo = transcodeVideoIn

        val probeObj = try { probe(file) } catch (_: Throwable) { null }
        val videoCodec = probeObj?.optString("videoCodec", "") ?: ""
        val videoW = probeObj?.optInt("videoWidth", 0) ?: 0
        val videoH = probeObj?.optInt("videoHeight", 0) ?: 0
        if (probeObj?.optBoolean("needsTranscode", false) == true) {
            transcodeVideo = true
        }
        if (burnSubStream >= 0) {
            transcodeVideo = true
        }

        val useFmp4 = !transcodeVideo && (videoCodec in setOf("hevc", "h265", "vp9", "av1"))

        var actualStart = startSec
        var ffSeekSec = startSec
        if (!transcodeVideo && startSec > 0.5) {
            val kf = findNearestKeyframe(file, startSec)
            if (kf != null) {
                actualStart = kf
                ffSeekSec = kf + 0.05
            }
        }

        val idBytes = ByteArray(10)
        SecureRandom().nextBytes(idBytes)
        val id = idBytes.joinToString("") { "%02x".format(it) }
        val dir = File(hlsRootDir, id).apply { mkdirs() }

        synchronized(hlsLock) {
            while (hlsSessions.size >= 2) {
                val oldest = hlsSessions.entries.minByOrNull { it.value.lastUsed } ?: break
                oldest.value.cancelled = true
                try { FFmpegKit.cancel(oldest.value.kitSessionId) } catch (_: Throwable) {}
                try { oldest.value.dir.deleteRecursively() } catch (_: Throwable) {}
                hlsSessions.remove(oldest.key)
            }
        }

        val playlistFile = File(dir, "index.m3u8")
        val initFile = File(dir, "init.mp4")

        val args = mutableListOf(
            "-hide_banner", "-loglevel", "error", "-y",
            "-probesize", "10M",
            "-analyzeduration", "5000000",
            "-fflags", "+discardcorrupt",
            "-err_detect", "ignore_err"
        )
        if (startSec > 0.5) {
            if (!transcodeVideo) {
                args.add("-noaccurate_seek")
            }
            args.add("-ss")
            args.add(String.format(Locale.US, "%.3f", ffSeekSec))
        }
        args.add("-i")
        args.add(file.absolutePath)

        if (burnSubStream >= 0) {
            val fc = if (videoW > 0 && videoH > 0) {
                "[0:$burnSubStream]scale=w=$videoW:h=$videoH:force_original_aspect_ratio=decrease[sub];[0:v:0][sub]overlay=(W-w)/2:(H-h)/2:eof_action=pass:shortest=0,format=yuv420p[v]"
            } else {
                "[0:v:0][0:$burnSubStream]overlay=eof_action=pass:shortest=0,format=yuv420p[v]"
            }
            args.addAll(listOf("-filter_complex", fc, "-map", "[v]", "-map", "0:a:$audioIdx?"))
        } else {
            args.addAll(listOf("-map", "0:v:0?", "-map", "0:a:$audioIdx?"))
        }

        args.addAll(listOf("-max_muxing_queue_size", "4096", "-avoid_negative_ts", "make_zero"))

        if (transcodeVideo) {
            args.addAll(
                listOf(
                    "-c:v", "libx264",
                    "-preset", "ultrafast",
                    "-crf", "23",
                    "-profile:v", "high",
                    "-level", "4.1",
                    "-tune", "zerolatency",
                    "-pix_fmt", "yuv420p",
                    "-g", "48",
                    "-keyint_min", "48",
                    "-sc_threshold", "0",
                    "-force_key_frames", "expr:gte(t,n_forced*2)"
                )
            )
        } else {
            args.addAll(listOf("-c:v", "copy"))
            if (videoCodec == "h264" && !useFmp4) {
                args.addAll(listOf("-bsf:v", "h264_mp4toannexb"))
            } else if (videoCodec == "hevc" || videoCodec == "h265") {
                args.addAll(listOf("-tag:v", "hvc1"))
            }
        }

        args.addAll(
            listOf(
                "-c:a", "aac", "-b:a", "192k", "-ac", "2",
                "-af", "aresample=async=1:min_hard_comp=0.100000",
                "-sn", "-dn",
                "-f", "hls",
                "-hls_list_size", "0",
                "-hls_playlist_type", "event"
            )
        )

        if (useFmp4) {
            args.addAll(
                listOf(
                    "-hls_time", "4",
                    "-hls_segment_type", "fmp4",
                    "-hls_fmp4_init_filename", "init.mp4",
                    "-hls_flags", "independent_segments+temp_file",
                    "-hls_segment_filename", File(dir, "seg_%05d.m4s").absolutePath,
                    playlistFile.absolutePath
                )
            )
        } else {
            val segTime = if (transcodeVideo) "2" else "4"
            args.addAll(
                listOf(
                    "-hls_time", segTime,
                    "-hls_segment_type", "mpegts",
                    "-hls_flags", "independent_segments+temp_file",
                    "-hls_segment_filename", File(dir, "seg_%05d.ts").absolutePath,
                    playlistFile.absolutePath
                )
            )
        }

        lateinit var sess: HlsSession
        val kitSession = FFmpegKit.executeWithArgumentsAsync(args.toTypedArray()) { completed ->
            try {
                sess.done = true
                if (!ReturnCode.isSuccess(completed.returnCode) && !sess.cancelled) {
                    val logs = completed.allLogsAsString?.trim() ?: ""
                    sess.exitErr = if (logs.length > 600) logs.takeLast(600) else logs.ifEmpty {
                        "FFmpeg exited with code ${completed.returnCode}"
                    }
                }
                if (sess.cancelled) {
                    try { dir.deleteRecursively() } catch (_: Throwable) {}
                }
            } catch (_: Throwable) {}
        }

        sess = HlsSession(id, dir, kitSession.sessionId, System.currentTimeMillis())
        synchronized(hlsLock) {
            hlsSessions[id] = sess
        }

        val needle = if (useFmp4) ".m4s" else ".ts"
        fun isReady(): Boolean {
            if (useFmp4 && (!initFile.isFile || initFile.length() == 0L)) return false
            if (!playlistFile.isFile) return false
            return try {
                playlistFile.readText(Charsets.UTF_8).contains(needle)
            } catch (_: Throwable) {
                false
            }
        }

        val deadline = System.currentTimeMillis() + 25_000L
        while (System.currentTimeMillis() < deadline) {
            if (isReady()) return id to actualStart
            if (sess.done) {
                if (isReady()) return id to actualStart
                val errMsg = sess.exitErr.ifEmpty { "Unknown FFmpeg error" }
                stopHls(id)
                throw IllegalStateException("FFmpeg failed to start HLS: $errMsg")
            }
            Thread.sleep(120)
        }
        return id to actualStart
    }

    fun resolveHlsFile(sessionId: String, fileName: String): Triple<File?, Boolean, String> {
        if (fileName.contains('/') || fileName.contains('\\') || fileName.contains("..")) {
            return Triple(null, false, "")
        }
        synchronized(hlsLock) {
            val s = hlsSessions[sessionId] ?: return Triple(null, false, "")
            s.lastUsed = System.currentTimeMillis()
            return Triple(File(s.dir, fileName), true, s.exitErr)
        }
    }

    fun stopHls(sessionId: String) {
        synchronized(hlsLock) {
            val s = hlsSessions.remove(sessionId) ?: return
            s.cancelled = true
            try { FFmpegKit.cancel(s.kitSessionId) } catch (_: Throwable) {}
            try { s.dir.deleteRecursively() } catch (_: Throwable) {}
        }
    }

    fun extractSubtitleVtt(file: File, streamIdx: Int): File {
        if (!kitAvailable) {
            throw IllegalStateException("FFmpeg is required to extract embedded subtitles")
        }
        val sig = "${file.absolutePath}|${file.length()}|${file.lastModified()}|$streamIdx"
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(sig.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val outFile = File(subCacheDir, "$hash.vtt")
        if (outFile.isFile && outFile.length() > 8L) return outFile

        val tmpFile = File(subCacheDir, "$hash.vtt.tmp")
        val session = FFmpegKit.executeWithArguments(
            arrayOf(
                "-hide_banner", "-loglevel", "error", "-y",
                "-probesize", "10M", "-analyzeduration", "5000000",
                "-i", file.absolutePath,
                "-map", "0:$streamIdx",
                "-vn", "-an", "-dn",
                "-c:s", "webvtt", "-f", "webvtt",
                tmpFile.absolutePath
            )
        )
        if (!ReturnCode.isSuccess(session.returnCode) || !tmpFile.isFile || tmpFile.length() <= 6L) {
            tmpFile.delete()
            val err = session.allLogsAsString?.trim() ?: "Exit code ${session.returnCode}"
            throw IllegalStateException("Subtitle extraction failed: $err")
        }
        if (!tmpFile.renameTo(outFile)) {
            tmpFile.copyTo(outFile, overwrite = true)
            tmpFile.delete()
        }
        return outFile
    }

    fun externalSubtitleToVtt(file: File): ByteArray {
        val ext = file.extension.lowercase(Locale.US)
        if ((ext == "ass" || ext == "ssa") && kitAvailable) {
            val tmpFile = File(subCacheDir, "ext_${System.nanoTime()}.vtt")
            try {
                val session = FFmpegKit.executeWithArguments(
                    arrayOf(
                        "-hide_banner", "-loglevel", "error", "-y",
                        "-i", file.absolutePath,
                        "-c:s", "webvtt", "-f", "webvtt",
                        tmpFile.absolutePath
                    )
                )
                if (ReturnCode.isSuccess(session.returnCode) && tmpFile.isFile && tmpFile.length() > 6L) {
                    return tmpFile.readBytes()
                }
            } catch (_: Throwable) {
            } finally {
                try { tmpFile.delete() } catch (_: Throwable) {}
            }
        }

        val text = file.readText(Charsets.UTF_8)
            .removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace("\r", "\n")
            .trimStart('\n')

        val vtt = when {
            ext == "srt" -> "WEBVTT\n\n" + SRT_TIME_RE.replace(text, "$1.$2$3$4.$5")
            ext == "ass" || ext == "ssa" -> convertAssToVtt(text)
            text.startsWith("WEBVTT") -> text
            else -> "WEBVTT\n\n$text"
        }
        return vtt.toByteArray(Charsets.UTF_8)
    }

    private fun convertAssToVtt(txt: String): String {
        val out = StringBuilder("WEBVTT\n\n")
        for (line in txt.split('\n')) {
            if (!line.startsWith("Dialogue:")) continue
            val parts = line.removePrefix("Dialogue:").split(',', limit = 10)
            if (parts.size < 10) continue
            fun norm(t: String): String {
                val fixed = t.trim().replace(Regex("""\.(\d{2})$"""), ".$10")
                return if (fixed.length == 10) "0$fixed" else fixed
            }
            val body = parts[9].replace("\\N", "\n").replace("\\n", "\n").replace(Regex("""\{[^}]*\}"""), "").trim()
            if (body.isNotEmpty()) out.append("${norm(parts[1])} --> ${norm(parts[2])}\n$body\n\n")
        }
        return out.toString()
    }

    private fun tagValue(tags: JSONObject?, key: String): String {
        if (tags == null) return ""
        val it = tags.keys()
        while (it.hasNext()) {
            val k = it.next()
            if (k.equals(key, ignoreCase = true)) {
                return tags.optString(k, "").trim()
            }
        }
        return ""
    }

    private fun buildTrackLabel(title: String, lang: String, codec: String, fallback: String): String {
        val base = when {
            title.isNotEmpty() && lang.isNotEmpty() -> "$title (${lang.uppercase(Locale.US)})"
            title.isNotEmpty() -> title
            lang.isNotEmpty() -> lang.uppercase(Locale.US)
            else -> fallback
        }
        return if (codec.isNotEmpty()) "$base · ${codec.uppercase(Locale.US)}" else base
    }
}
