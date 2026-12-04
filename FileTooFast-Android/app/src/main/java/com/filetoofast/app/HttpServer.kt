package com.filetoofast.app

import android.content.Context
import android.os.Environment
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.*
import java.net.*
import java.security.SecureRandom
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class HttpServer(
    private val appContext: Context,
    private val rootDir: File,
    private val pin: String,
    private val mediaEngine: MediaEngine
) {
    companion object {
        private const val SESSION_COOKIE = "FTF_SESSION"
        private val RESTRICTED_EXTS = setOf(".dll", ".ini", ".cfg", ".scf", ".local", ".manifest")
        private val RESERVED_NAMES = setOf(
            "CON", "PRN", "AUX", "NUL",
            "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
            "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9"
        )

        fun isRestrictedFileName(name: String): Boolean {
            val dot = name.lastIndexOf('.')
            val ext = if (dot >= 0) name.substring(dot).lowercase(Locale.US) else ""
            if (ext in RESTRICTED_EXTS) return true
            val base = (if (dot >= 0) name.substring(0, dot) else name).uppercase(Locale.US)
            return base in RESERVED_NAMES
        }
    }

    val pairToken: String = randomToken(24)
    private val sessions = ConcurrentHashMap.newKeySet<String>()
    private val pool = Executors.newCachedThreadPool()
    private var serverSocket: ServerSocket? = null
    @Volatile private var closed = false

    private val dirTemplate: String by lazy {
        appContext.assets.open("web/dir_tpl.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
    }
    private val playerTemplate: String by lazy {
        appContext.assets.open("web/player_tpl.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    fun start(port: Int) {
        val ss = ServerSocket(port, 64, InetAddress.getByName("0.0.0.0"))
        serverSocket = ss
        closed = false
        pool.execute {
            while (!closed) {
                try {
                    val sock = ss.accept()
                    pool.execute { try { handleClient(sock) } catch (_: Throwable) {} }
                } catch (_: Throwable) {
                    if (closed) break
                }
            }
        }
    }

    fun stop() {
        closed = true
        sessions.clear()
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        pool.shutdownNow()
    }

    private fun randomToken(nBytes: Int): String {
        val b = ByteArray(nBytes)
        SecureRandom().nextBytes(b)
        return Base64.encodeToString(b, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private fun handleClient(sock: Socket) {
        try {
        sock.use { s ->
            s.tcpNoDelay = true
            s.soTimeout = 30000
            val rawIn = BufferedInputStream(s.getInputStream(), 16 * 1024)
            val rawOut = BufferedOutputStream(s.getOutputStream(), 64 * 1024)

            val reqLine = readAsciiLine(rawIn) ?: return
            val parts = reqLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase(Locale.US)
            val fullTarget = parts[1]

            val headers = HashMap<String, String>()
            while (true) {
                val h = readAsciiLine(rawIn) ?: break
                if (h.isEmpty()) break
                val idx = h.indexOf(':')
                if (idx > 0) {
                    headers[h.substring(0, idx).trim().lowercase(Locale.US)] = h.substring(idx + 1).trim()
                }
            }

            val qIdx = fullTarget.indexOf('?')
            val rawPath = if (qIdx >= 0) fullTarget.substring(0, qIdx) else fullTarget
            val queryStr = if (qIdx >= 0) fullTarget.substring(qIdx + 1) else ""
            val query = parseQuery(queryStr)
            val decodedPath = urlDecodePath(rawPath)

            if (decodedPath == "/assets/hls.min.js") {
                serveHlsJsAsset(rawOut)
                return
            }

            // 1-Scan QR pairing
            val pair = query["pair"]
            if (!pair.isNullOrEmpty() && pair == pairToken) {
                val tok = randomToken(32)
                sessions.add(tok)
                sendRedirect(rawOut, rawPath.ifEmpty { "/" }, "$SESSION_COOKIE=$tok; Path=/; HttpOnly; SameSite=Lax")
                return
            }

            if (decodedPath == "/login") {
                if (method != "POST") {
                    sendRedirect(rawOut, "/")
                    return
                }
                val body = readBody(rawIn, headers["content-length"]?.toIntOrNull() ?: 0)
                val form = parseQuery(String(body, Charsets.UTF_8))
                val submitted = form["pin"]?.trim() ?: ""
                if (submitted != pin) {
                    sendHtml(rawOut, 200, renderLoginPage("Incorrect PIN. Check FileTooFast on your phone and try again."))
                    return
                }
                val tok = randomToken(32)
                sessions.add(tok)
                sendRedirect(rawOut, "/", "$SESSION_COOKIE=$tok; Path=/; HttpOnly; SameSite=Lax")
                return
            }

            if (decodedPath == "/logout") {
                val cookieTok = getSessionCookie(headers["cookie"])
                if (cookieTok != null) sessions.remove(cookieTok)
                sendRedirect(rawOut, "/", "$SESSION_COOKIE=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax")
                return
            }

            if (!isAuthorized(headers)) {
                if (decodedPath.startsWith("/api/")) {
                    sendText(rawOut, 401, "Unauthorized")
                } else {
                    sendHtml(rawOut, 200, renderLoginPage(""))
                }
                return
            }

            when {
                decodedPath == "/api/restricted_zip" -> {
                    val body = readBody(rawIn, headers["content-length"]?.toIntOrNull() ?: 0)
                    handleRestrictedZip(rawOut, String(body, Charsets.UTF_8))
                    return
                }
                decodedPath == "/api/media/probe" -> {
                    handleMediaProbe(rawOut, query["path"] ?: "")
                    return
                }
                decodedPath == "/api/media/hls/start" -> {
                    handleHlsStart(rawOut, query)
                    return
                }
                decodedPath == "/api/media/hls/stop" -> {
                    val id = query["id"] ?: ""
                    if (id.isNotEmpty()) mediaEngine.stopHls(id)
                    rawOut.write("HTTP/1.1 204 No Content\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    rawOut.flush()
                    return
                }
                decodedPath.startsWith("/api/hls/") -> {
                    handleHlsAsset(rawOut, decodedPath, headers["range"])
                    return
                }
                decodedPath == "/api/media/sub" -> {
                    handleEmbeddedSub(rawOut, query["path"] ?: "", query["stream"]?.toIntOrNull() ?: -1)
                    return
                }
                decodedPath == "/api/media/extsub" -> {
                    handleExternalSub(rawOut, query["path"] ?: "")
                    return
                }
            }

            val (target, segs) = resolveTarget(decodedPath) ?: run {
                sendText(rawOut, 400, "Invalid path")
                return
            }
            if (!target.exists()) {
                sendText(rawOut, 404, "File or folder not found")
                return
            }

            if (target.isDirectory) {
                when {
                    query["manifest"] == "1" -> serveManifest(rawOut, target, segs)
                    query["fast_cmd"] == "1" -> serveFastSyncCmd(rawOut, headers["host"] ?: "127.0.0.1:${ServerController.HTTP_PORT}", target, segs)
                    query["download_zip"] == "1" -> {
                        val name = if (segs.isEmpty()) "SharedFolder" else target.name
                        streamUncompressedZip(rawOut, target, name)
                    }
                    else -> sendHtml(rawOut, 200, renderDirectoryPage(target, segs))
                }
                return
            }

            if (query["play"] == "1" && isMediaFile(target.name)) {
                sendHtml(rawOut, 200, renderPlayerPage(target, segs))
                return
            }

            val inline = query["stream"] == "1"
            serveFileRange(rawOut, target, headers["range"], inline, method == "HEAD", null)
        }
        } catch (_: Throwable) {
            // Client closed connection early (normal for browser <video> range probes & seeks)
        }
    }

    private fun serveHlsJsAsset(out: OutputStream) {
        val bytes = try {
            appContext.assets.open("web/hls.min.js").use { it.readBytes() }
        } catch (_: Exception) {
            ByteArray(0)
        }
        val hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/javascript; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nCache-Control: public, max-age=86400\r\nConnection: close\r\n\r\n"
        out.write(hdr.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun isAuthorized(headers: Map<String, String>): Boolean {
        val hdrTok = headers["x-ftf-token"]?.trim()
        if (!hdrTok.isNullOrEmpty() && sessions.contains(hdrTok)) return true
        val cookieTok = getSessionCookie(headers["cookie"])
        return cookieTok != null && sessions.contains(cookieTok)
    }

    private fun getSessionCookie(cookieHeader: String?): String? {
        if (cookieHeader.isNullOrEmpty()) return null
        for (part in cookieHeader.split(';')) {
            val kv = part.trim().split('=', limit = 2)
            if (kv.size == 2 && kv[0] == SESSION_COOKIE) return kv[1]
        }
        return null
    }

    private fun resolveTarget(urlPath: String): Pair<File, List<String>>? {
        val segs = urlPath.trim('/').split('/').filter { it.isNotEmpty() }
        for (seg in segs) {
            if (seg == "." || seg == ".." || seg.contains('/') || seg.contains('\\')) return null
        }
        var cur = rootDir
        for (seg in segs) cur = File(cur, seg)
        val rootCanon = rootDir.canonicalPath
        val candCanon = cur.canonicalPath
        if (candCanon != rootCanon && !candCanon.startsWith(rootCanon + File.separator)) return null
        return cur to segs
    }

    private fun serveFileRange(
        out: OutputStream,
        file: File,
        rangeHdr: String?,
        inline: Boolean,
        headOnly: Boolean,
        overrideMime: String?
    ) {
        val size = file.length()
        val mime = overrideMime ?: mediaMimeType(file.name)
        val dispType = if (inline) "inline" else "attachment"
        val disp = contentDisposition(dispType, file.name)

        var start = 0L
        var end = size - 1
        var status = "200 OK"
        var hasRange = false

        if (!rangeHdr.isNullOrEmpty() && rangeHdr.startsWith("bytes=") && size > 0) {
            val spec = rangeHdr.removePrefix("bytes=").substringBefore(',').trim()
            val dash = spec.indexOf('-')
            if (dash >= 0) {
                val sPart = spec.substring(0, dash).trim()
                val ePart = spec.substring(dash + 1).trim()
                if (sPart.isEmpty() && ePart.isNotEmpty()) {
                    val suffix = ePart.toLongOrNull() ?: 0L
                    start = (size - suffix).coerceAtLeast(0L)
                    end = size - 1
                    hasRange = true
                } else if (sPart.isNotEmpty()) {
                    start = sPart.toLongOrNull() ?: 0L
                    end = if (ePart.isNotEmpty()) (ePart.toLongOrNull() ?: (size - 1)) else (size - 1)
                    if (end >= size) end = size - 1
                    hasRange = start in 0..end
                }
            }
        }

        val length = if (size == 0L) 0L else (end - start + 1)
        if (hasRange) status = "206 Partial Content"

        val sb = StringBuilder()
        sb.append("HTTP/1.1 $status\r\n")
        sb.append("Content-Type: $mime\r\n")
        sb.append("Content-Length: $length\r\n")
        sb.append("Accept-Ranges: bytes\r\n")
        sb.append("Content-Disposition: $disp\r\n")
        sb.append("X-Content-Type-Options: nosniff\r\n")
        if (hasRange) sb.append("Content-Range: bytes $start-$end/$size\r\n")
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.UTF_8))
        out.flush()

        if (headOnly || length == 0L) return

        try {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(start)
                val buf = ByteArray(256 * 1024)
                var rem = length
                while (rem > 0) {
                    val toRead = minOf(buf.size.toLong(), rem).toInt()
                    val n = raf.read(buf, 0, toRead)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    rem -= n
                }
                out.flush()
            }
        } catch (_: IOException) {
            // Normal when browser cancels a range request mid-stream during video header probing or seeking
        }
    }

    private fun serveManifest(out: OutputStream, dir: File, segs: List<String>) {
        val folderName = if (segs.isEmpty()) "SharedFolder" else dir.name
        val dirs = mutableListOf<String>()
        val filesArr = JSONArray()
        val extSet = sortedSetOf<String>()
        var totalFiles = 0
        var totalBytes = 0L
        var restrictedCount = 0
        var restrictedBytes = 0L

        fun walk(cur: File, relPrefix: String) {
            val entries = cur.listFiles() ?: return
            for (f in entries) {
                val rel = if (relPrefix.isEmpty()) f.name else "$relPrefix/${f.name}"
                if (f.isDirectory) {
                    dirs.add(rel)
                    walk(f, rel)
                } else if (f.isFile) {
                    val restricted = isRestrictedFileName(f.name)
                    if (restricted) {
                        restrictedCount++
                        restrictedBytes += f.length()
                        val ext = f.extension.lowercase(Locale.US).let { if (it.isEmpty()) f.name else ".$it" }
                        extSet.add(ext)
                    }
                    totalFiles++
                    totalBytes += f.length()
                    val fullSegs = segs + rel.split('/')
                    filesArr.put(JSONObject().apply {
                        put("path", rel)
                        put("url", buildUrlPath(fullSegs, false))
                        put("size", f.length())
                        put("restricted", restricted)
                    })
                }
            }
        }
        walk(dir, "")
        dirs.sort()

        val resp = JSONObject().apply {
            put("name", folderName)
            put("basePath", buildRawPath(segs))
            put("totalFiles", totalFiles)
            put("totalBytes", totalBytes)
            put("hasRestricted", restrictedCount > 0)
            put("restrictedCount", restrictedCount)
            put("restrictedBytes", restrictedBytes)
            put("restrictedExts", JSONArray(extSet.toList()))
            put("dirs", JSONArray(dirs))
            put("files", filesArr)
        }
        sendJson(out, resp.toString())
    }

    private fun streamUncompressedZip(out: OutputStream, dir: File, downloadName: String) {
        val hdr = StringBuilder()
        hdr.append("HTTP/1.1 200 OK\r\n")
        hdr.append("Content-Type: application/zip\r\n")
        hdr.append("Content-Disposition: ${contentDisposition("attachment", "$downloadName.zip")}\r\n")
        hdr.append("X-Content-Type-Options: nosniff\r\n")
        hdr.append("Cache-Control: no-store\r\n")
        hdr.append("Connection: close\r\n\r\n")
        out.write(hdr.toString().toByteArray(Charsets.UTF_8))
        out.flush()

        val zos = ZipOutputStream(BufferedOutputStream(out, 512 * 1024))
        zos.setLevel(Deflater.NO_COMPRESSION)
        val buf = ByteArray(512 * 1024)

        fun walk(cur: File, relPrefix: String) {
            val entries = cur.listFiles() ?: return
            for (f in entries) {
                val rel = if (relPrefix.isEmpty()) f.name else "$relPrefix/${f.name}"
                if (f.isDirectory) {
                    zos.putNextEntry(ZipEntry("$rel/"))
                    zos.closeEntry()
                    walk(f, rel)
                } else if (f.isFile) {
                    zos.putNextEntry(ZipEntry(rel).apply { time = f.lastModified() })
                    FileInputStream(f).use { fis ->
                        while (true) {
                            val n = fis.read(buf)
                            if (n <= 0) break
                            zos.write(buf, 0, n)
                        }
                    }
                    zos.closeEntry()
                }
            }
        }
        try {
            walk(dir, "")
            zos.finish()
            zos.flush()
        } catch (_: Exception) {}
    }

    private fun handleRestrictedZip(out: OutputStream, bodyJson: String) {
        val obj = try { JSONObject(bodyJson) } catch (_: Exception) {
            sendText(out, 400, "Invalid JSON"); return
        }
        val basePath = obj.optString("basePath", "/")
        val name = obj.optString("name", "folder").ifBlank { "restricted-files" }
        val filesArr = obj.optJSONArray("files") ?: JSONArray()
        val (baseDir, _) = resolveTarget(basePath) ?: run {
            sendText(out, 400, "Invalid base path"); return
        }
        if (!baseDir.isDirectory) {
            sendText(out, 404, "Folder not found"); return
        }

        val hdr = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: application/zip\r\n" +
            "Content-Disposition: ${contentDisposition("attachment", "$name-restricted-files.zip")}\r\n" +
            "Cache-Control: no-store\r\nConnection: close\r\n\r\n"
        out.write(hdr.toByteArray(Charsets.UTF_8))
        out.flush()

        val zos = ZipOutputStream(BufferedOutputStream(out, 256 * 1024))
        zos.setLevel(Deflater.NO_COMPRESSION)
        val buf = ByteArray(256 * 1024)
        val baseCanon = baseDir.canonicalPath
        try {
            for (i in 0 until filesArr.length()) {
                val rel = filesArr.optString(i, "").trimStart('/')
                if (rel.isEmpty()) continue
                val f = File(baseDir, rel)
                val fCanon = f.canonicalPath
                if (!fCanon.startsWith(baseCanon + File.separator) || !f.isFile) continue
                zos.putNextEntry(ZipEntry(rel.replace('\\', '/')))
                FileInputStream(f).use { fis ->
                    while (true) {
                        val n = fis.read(buf)
                        if (n <= 0) break
                        zos.write(buf, 0, n)
                    }
                }
                zos.closeEntry()
            }
            zos.finish()
            zos.flush()
        } catch (_: Exception) {}
    }

    private fun serveFastSyncCmd(out: OutputStream, host: String, dir: File, segs: List<String>) {
        val tok = randomToken(32)
        sessions.add(tok)
        val baseUrl = "http://$host"
        val folderUrl = buildUrlPath(segs, true)
        val folderName = (if (segs.isEmpty()) "SharedFolder" else dir.name)
            .replace(Regex("""["'&|<>]"""), "_")

        val template = """
@echo off
setlocal
title FileTooFast Raw Folder Sync - __TITLE__
echo ============================================================
echo   FileTooFast Raw Folder Sync (Zero ZIP, All Files Allowed)
echo   Folder: __TITLE__
echo ============================================================
powershell -NoProfile -ExecutionPolicy Bypass -Command ^
  "@@ErrorActionPreference='Stop'; ^
   Add-Type -AssemblyName System.Windows.Forms; ^
   @@dlg = New-Object System.Windows.Forms.FolderBrowserDialog; ^
   @@dlg.Description = 'Choose destination folder for __TITLE__'; ^
   if (@@dlg.ShowDialog() -ne [System.Windows.Forms.DialogResult]::OK) { Write-Host 'Cancelled.'; exit 0 }; ^
   @@destRoot = Join-Path @@dlg.SelectedPath '__TITLE__'; ^
   New-Item -ItemType Directory -Force -Path @@destRoot | Out-Null; ^
   @@base = '__BASE__'; ^
   @@tok = '__TOK__'; ^
   Write-Host 'Scanning folder manifest...'; ^
   @@m = Invoke-RestMethod -Uri (@@base + '__FURL__?manifest=1') -Headers @{ 'X-FTF-Token' = @@tok }; ^
   foreach (@@d in @@m.dirs) { New-Item -ItemType Directory -Force -Path (Join-Path @@destRoot (@@d -replace '/','\')) | Out-Null }; ^
   @@total = @@m.files.Count; @@i = 0; ^
   Write-Host ('Downloading ' + @@total + ' files directly to: ' + @@destRoot); ^
   foreach (@@f in @@m.files) { ^
     @@i++; ^
     @@out = Join-Path @@destRoot (@@f.path -replace '/','\'); ^
     @@dir = Split-Path -Parent @@out; ^
     if (-not (Test-Path @@dir)) { New-Item -ItemType Directory -Force -Path @@dir | Out-Null }; ^
     Write-Host ('[' + @@i + '/' + @@total + '] ' + @@f.path); ^
     & curl.exe -f -s -S -L -C - -H ('X-FTF-Token: ' + @@tok) -o @@out (@@base + @@f.url); ^
   }; ^
   Write-Host ''; ^
   Write-Host ('DONE! Saved ' + @@total + ' files to: ' + @@destRoot) -ForegroundColor Green"
echo.
pause
""".trimIndent()
            .replace("@@", "$")
            .replace("__TITLE__", folderName)
            .replace("__BASE__", baseUrl)
            .replace("__TOK__", tok)
            .replace("__FURL__", folderUrl)
            .replace("\n", "\r\n")

        val bytes = template.toByteArray(Charsets.UTF_8)
        val hdr = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: application/octet-stream\r\n" +
            "Content-Disposition: ${contentDisposition("attachment", "FileTooFast-Sync-$folderName.cmd")}\r\n" +
            "Content-Length: ${bytes.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
        out.write(hdr.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun handleMediaProbe(out: OutputStream, relPath: String) {
        val (target, segs) = resolveTarget(relPath) ?: run {
            sendText(out, 400, "Invalid path"); return
        }
        if (!target.isFile) {
            sendText(out, 404, "Media not found"); return
        }

        val probeObj = try {
            mediaEngine.probe(target)
        } catch (e: Exception) {
            sendText(out, 500, e.message ?: "Probe failed"); return
        }

        val extSubs = JSONArray()
        val parentDir = target.parentFile
        val baseSegs = segs.dropLast(1)
        val videoStem = target.nameWithoutExtension.lowercase(Locale.US)
        parentDir?.listFiles()?.filter { f ->
            f.isFile && f.extension.lowercase(Locale.US) in setOf("srt", "vtt", "ass", "ssa")
        }?.sortedBy { it.name.lowercase(Locale.US) }?.forEach { sf ->
            val subStem = sf.nameWithoutExtension.lowercase(Locale.US)
            val matches = subStem == videoStem || subStem.startsWith("$videoStem.") || subStem.startsWith("${videoStem}_") || subStem.startsWith("$videoStem-")
            extSubs.put(JSONObject().apply {
                put("name", sf.name)
                put("path", buildRawPath(baseSegs + sf.name))
                put("matchesVideo", matches)
            })
        }

        val resp = JSONObject().apply {
            put("probe", probeObj)
            put("external", extSubs)
            put("ffmpegReady", mediaEngine.available())
        }
        sendJson(out, resp.toString())
    }

    private fun handleHlsStart(out: OutputStream, query: Map<String, String>) {
        val relPath = query["path"] ?: ""
        val (target, _) = resolveTarget(relPath) ?: run {
            sendText(out, 400, "Invalid path"); return
        }
        if (!target.isFile) {
            sendText(out, 404, "Media file not found"); return
        }
        val prev = query["prev"] ?: ""
        if (prev.isNotEmpty()) mediaEngine.stopHls(prev)

        val audioIdx = query["audio"]?.toIntOrNull() ?: 0
        val startSec = query["start"]?.toDoubleOrNull() ?: 0.0
        val transcode = query["transcode"] == "1"
        val burnSub = query["sub"]?.toIntOrNull()?.let { if (it >= 0) it else -1 } ?: -1

        try {
            val (id, actualStart) = mediaEngine.startHls(target, audioIdx, startSec, transcode, burnSub)
            val resp = JSONObject().apply {
                put("sessionId", id)
                put("playlistUrl", "/api/hls/$id/index.m3u8")
                put("actualStart", actualStart)
            }
            sendJson(out, resp.toString())
        } catch (e: Exception) {
            sendText(out, 500, e.message ?: "HLS start failed")
        }
    }

    private fun handleHlsAsset(out: OutputStream, decodedPath: String, rangeHdr: String?) {
        val trimmed = decodedPath.removePrefix("/api/hls/")
        val slash = trimmed.indexOf('/')
        if (slash <= 0 || slash == trimmed.lastIndex) {
            sendText(out, 404, "Not found"); return
        }
        val sessionId = trimmed.substring(0, slash)
        val fileName = trimmed.substring(slash + 1)
        val (fullFile, ok, exitErr) = mediaEngine.resolveHlsFile(sessionId, fileName)
        if (!ok || fullFile == null) {
            sendText(out, 404, "Session not found"); return
        }

        val ext = fullFile.extension.lowercase(Locale.US)
        if (ext == "m3u8") {
            var data: ByteArray? = null
            for (i in 0 until 30) {
                if (fullFile.isFile && fullFile.length() > 0L) {
                    data = try { fullFile.readBytes() } catch (_: Exception) { null }
                    if (data != null && data.isNotEmpty()) break
                }
                Thread.sleep(150)
            }
            if (data == null || data.isEmpty()) {
                if (exitErr.isNotEmpty()) sendText(out, 500, "FFmpeg stopped: $exitErr")
                else sendText(out, 404, "Playlist not ready")
                return
            }
            val parentPrefix = (fullFile.parentFile?.absolutePath ?: "") + "/"
            val cleanedBytes = if (parentPrefix.length > 1) {
                String(data, Charsets.UTF_8).replace(parentPrefix, "").toByteArray(Charsets.UTF_8)
            } else data
            val hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nCache-Control: no-store\r\nContent-Length: ${cleanedBytes.size}\r\nConnection: close\r\n\r\n"
            out.write(hdr.toByteArray(Charsets.UTF_8))
            out.write(cleanedBytes)
            out.flush()
            return
        }

        var readyFile: File? = null
        for (i in 0 until 35) {
            if (fullFile.isFile && fullFile.length() > 0L) {
                readyFile = fullFile
                break
            }
            Thread.sleep(150)
        }
        if (readyFile == null) {
            if (exitErr.isNotEmpty()) sendText(out, 500, "FFmpeg stopped: $exitErr")
            else sendText(out, 404, "Segment not ready")
            return
        }

        val mime = when (ext) {
            "ts" -> "video/mp2t"
            "m4s" -> "video/iso.segment"
            "mp4" -> "video/mp4"
            else -> "application/octet-stream"
        }
        serveFileRange(out, readyFile, rangeHdr, true, false, mime)
    }

    private fun handleEmbeddedSub(out: OutputStream, relPath: String, streamIdx: Int) {
        val (target, _) = resolveTarget(relPath) ?: run {
            sendText(out, 400, "Invalid path"); return
        }
        if (streamIdx < 0) {
            sendText(out, 400, "Invalid stream index"); return
        }
        try {
            val vttFile = mediaEngine.extractSubtitleVtt(target, streamIdx)
            val bytes = vttFile.readBytes()
            val hdr = "HTTP/1.1 200 OK\r\nContent-Type: text/vtt; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nCache-Control: private, max-age=3600\r\nConnection: close\r\n\r\n"
            out.write(hdr.toByteArray(Charsets.UTF_8))
            out.write(bytes)
            out.flush()
        } catch (e: Exception) {
            sendText(out, 500, e.message ?: "Subtitle extraction failed")
        }
    }

    private fun handleExternalSub(out: OutputStream, relPath: String) {
        val (target, _) = resolveTarget(relPath) ?: run {
            sendText(out, 400, "Invalid path"); return
        }
        if (!target.isFile) {
            sendText(out, 404, "Subtitle not found"); return
        }
        try {
            val bytes = mediaEngine.externalSubtitleToVtt(target)
            val hdr = "HTTP/1.1 200 OK\r\nContent-Type: text/vtt; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
            out.write(hdr.toByteArray(Charsets.UTF_8))
            out.write(bytes)
            out.flush()
        } catch (e: Exception) {
            sendText(out, 500, e.message ?: "Subtitle read failed")
        }
    }

    private fun renderLoginPage(errMsg: String): String {
        val errHtml = if (errMsg.isNotEmpty()) "<p class=\"error\">${esc(errMsg)}</p>" else ""
        return """<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><meta name="color-scheme" content="dark"><title>FileTooFast · Connect</title>
<style>*{box-sizing:border-box}body{margin:0;min-height:100vh;display:grid;place-items:center;padding:24px;background:#000;color:#f4f8f5;font-family:system-ui,-apple-system,Segoe UI,sans-serif}main{width:min(100%,420px);padding:30px;background:#0f1110;border:1px solid #272f2a;border-radius:22px}.eyebrow{color:#00e676;font-size:12px;font-weight:800;letter-spacing:.14em}h1{font-size:26px;margin:10px 0 8px}p{color:#aeb9b1;line-height:1.5;margin:0}label{display:block;margin:22px 0 8px;color:#9ba79f;font-size:11px;font-weight:800;letter-spacing:.1em}input{width:100%;padding:16px;border-radius:13px;border:1px solid #344139;background:#080a08;color:#fff;font-size:24px;letter-spacing:.22em;outline:none}input:focus{border-color:#00e676}button{width:100%;margin-top:16px;padding:16px;border:0;border-radius:13px;background:#00e676;color:#001b0c;font-size:14px;font-weight:800;letter-spacing:.06em;cursor:pointer}.error{margin-top:14px;color:#ff6b6b;font-size:13px}.foot{margin-top:20px;font-size:11px;color:#6f7d74;letter-spacing:.06em}</style></head>
<body><main><div class="eyebrow">FILETOOFAST</div><h1>Connect to Android</h1><p>Enter the 8-digit PIN shown in FileTooFast on your phone, or scan the QR code.</p><form method="post" action="/login"><label for="pin">ACCESS PIN</label><input id="pin" name="pin" type="password" inputmode="numeric" pattern="[0-9]{8}" maxlength="8" required autofocus><button type="submit">CONNECT</button></form>$errHtml<div class="foot">LOCAL WI-FI HTTP · READ-ONLY SHARING</div></main></body></html>"""
    }

    private fun renderDirectoryPage(dir: File, segs: List<String>): String {
        val extRoot = Environment.getExternalStorageDirectory().absolutePath
        val rootTitle = if (rootDir.absolutePath == extRoot) "Internal Storage" else rootDir.name
        val title = if (segs.isEmpty()) rootTitle else segs.last()
        val entries = (dir.listFiles()?.toList() ?: emptyList()).sortedWith(
            compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase(Locale.US) }
        )

        val crumbs = StringBuilder()
        if (segs.isEmpty()) {
            crumbs.append("<span class=\"crumb current\">${esc(rootTitle)}</span>")
        } else {
            crumbs.append("<a class=\"crumb\" href=\"/\">${esc(rootTitle)}</a>")
            segs.forEachIndexed { idx, seg ->
                crumbs.append("<span class=\"sep\">/</span>")
                if (idx == segs.lastIndex) crumbs.append("<span class=\"crumb current\">${esc(seg)}</span>")
                else crumbs.append("<a class=\"crumb\" href=\"${buildUrlPath(segs.take(idx + 1), true)}\">${esc(seg)}</a>")
            }
        }

        val folderSvg = """<svg viewBox="0 0 24 24" width="19" height="19" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V7z"/></svg>"""
        val fileSvg = """<svg viewBox="0 0 24 24" width="19" height="19" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"/><polyline points="14 2 14 8 20 8"/></svg>"""
        val upSvg = """<svg viewBox="0 0 24 24" width="19" height="19" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><polyline points="9 14 4 9 9 4"/><path d="M20 20v-7a4 4 0 0 0-4-4H4"/></svg>"""

        val rows = StringBuilder()
        if (segs.isNotEmpty()) {
            val parentHref = buildUrlPath(segs.dropLast(1), true)
            rows.append("""<a class="row" href="$parentHref"><span class="icon-box parent-icon">$upSvg</span><span class="item-main"><span class="item-name">.. Parent folder</span><span class="item-sub">Go up one level</span></span><span class="action-pill">BACK</span></a>""")
        }

        var dirCount = 0
        var fileCount = 0
        for (f in entries) {
            val href = buildUrlPath(segs + f.name, f.isDirectory)
            val icon = if (f.isDirectory) folderSvg else fileSvg
            val cls = if (f.isDirectory) "folder-icon" else "file-icon"
            val sub = if (f.isDirectory) { dirCount++; "Folder" } else { fileCount++; formatBytes(f.length()) }
            val action = if (f.isDirectory) "OPEN" else "DOWNLOAD"
            val playHtml = if (!f.isDirectory && isMediaFile(f.name)) """<a class="play-pill" href="$href?play=1">PLAY</a>""" else ""
            rows.append("""<div class="row file-row" data-name="${esc(f.name.lowercase(Locale.US))}"><a class="row-main" href="$href"><span class="icon-box $cls">$icon</span><span class="item-main"><span class="item-name">${esc(f.name)}</span><span class="item-sub">${esc(sub)}</span></span><span class="action-pill">$action</span></a>$playHtml</div>""")
        }
        val summary = if (dirCount == 0 && fileCount == 0) "Empty folder" else "$dirCount folders · $fileCount files"

        return dirTemplate
            .replace("__TITLE__", esc(title))
            .replace("__CRUMBS__", crumbs.toString())
            .replace("__SUMMARY__", esc(summary))
            .replace("__ROWS__", rows.toString())
    }

    private fun renderPlayerPage(file: File, segs: List<String>): String {
        val urlPath = buildUrlPath(segs, false)
        val rawRelPath = buildRawPath(segs)
        val encodedPath = URLEncoder.encode(rawRelPath, "UTF-8").replace("+", "%20")
        return playerTemplate
            .replace("__NAME__", esc(file.name))
            .replace("__URL__", esc(urlPath))
            .replace("__STREAM__", esc("$urlPath?stream=1"))
            .replace("__ENC__", encodedPath)
    }

    // ---- HTTP Helpers ----
    private fun readAsciiLine(inS: InputStream): String? {
        val sb = StringBuilder()
        var prev = -1
        while (true) {
            val b = inS.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                if (prev == '\r'.code && sb.isNotEmpty()) sb.setLength(sb.length - 1)
                return sb.toString()
            }
            sb.append(b.toChar())
            prev = b
        }
    }

    private fun readBody(inS: InputStream, len: Int): ByteArray {
        val safeLen = len.coerceIn(0, 4 * 1024 * 1024)
        val buf = ByteArray(safeLen)
        var off = 0
        while (off < safeLen) {
            val n = inS.read(buf, off, safeLen - off)
            if (n <= 0) break
            off += n
        }
        return if (off == safeLen) buf else buf.copyOf(off)
    }

    private fun sendRedirect(out: OutputStream, location: String, setCookie: String? = null) {
        val sb = StringBuilder("HTTP/1.1 302 Found\r\nLocation: $location\r\n")
        if (setCookie != null) sb.append("Set-Cookie: $setCookie\r\n")
        sb.append("Content-Length: 0\r\nConnection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.UTF_8))
        out.flush()
    }

    private fun sendHtml(out: OutputStream, code: Int, html: String) {
        val b = html.toByteArray(Charsets.UTF_8)
        out.write("HTTP/1.1 $code OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${b.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n".toByteArray())
        out.write(b); out.flush()
    }

    private fun sendJson(out: OutputStream, json: String) {
        val b = json.toByteArray(Charsets.UTF_8)
        out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${b.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n".toByteArray())
        out.write(b); out.flush()
    }

    private fun sendText(out: OutputStream, code: Int, text: String) {
        val b = text.toByteArray(Charsets.UTF_8)
        out.write("HTTP/1.1 $code Error\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${b.size}\r\nConnection: close\r\n\r\n".toByteArray())
        out.write(b); out.flush()
    }

    private fun parseQuery(q: String): Map<String, String> {
        val map = HashMap<String, String>()
        if (q.isEmpty()) return map
        for (pair in q.split('&')) {
            val idx = pair.indexOf('=')
            if (idx > 0) {
                map[URLDecoder.decode(pair.substring(0, idx), "UTF-8")] = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
            }
        }
        return map
    }

    private fun urlDecodePath(p: String): String =
        p.split('/').joinToString("/") { URLDecoder.decode(it.replace("+", "%2B"), "UTF-8") }

    private fun buildRawPath(segs: List<String>): String = if (segs.isEmpty()) "/" else "/" + segs.joinToString("/")

    private fun buildUrlPath(segs: List<String>, isDir: Boolean): String {
        if (segs.isEmpty()) return "/"
        val enc = segs.joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
        return if (isDir) "/$enc/" else "/$enc"
    }

    private fun contentDisposition(type: String, name: String): String {
        val ascii = name.map { if (it.code in 32..126 && it != '"' && it != '\\') it else '_' }.joinToString("")
        val utf8 = URLEncoder.encode(name, "UTF-8").replace("+", "%20")
        return "$type; filename=\"$ascii\"; filename*=UTF-8''$utf8"
    }

    private fun isMediaFile(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase(Locale.US) in setOf(
            "mp4", "m4v", "mkv", "webm", "mov", "avi", "ts", "m2ts", "ogv", "3gp",
            "mp3", "m4a", "aac", "flac", "wav", "ogg", "opus", "mka"
        )

    private fun mediaMimeType(name: String): String = when (name.substringAfterLast('.', "").lowercase(Locale.US)) {
        "mp4", "m4v" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "mov" -> "video/quicktime"
        "avi" -> "video/x-msvideo"
        "ts", "m2ts" -> "video/mp2t"
        "mp3" -> "audio/mpeg"
        "m4a" -> "audio/mp4"
        "aac" -> "audio/aac"
        "flac" -> "audio/flac"
        "wav" -> "audio/wav"
        "ogg", "opus" -> "audio/ogg"
        else -> "application/octet-stream"
    }

    private fun formatBytes(b: Long): String {
        if (b < 1024) return "$b B"
        val u = arrayOf("KB", "MB", "GB", "TB")
        var v = b.toDouble(); var i = -1
        while (v >= 1024 && i < u.lastIndex) { v /= 1024; i++ }
        return String.format(Locale.US, "%.1f %s", v, u[i])
    }

    private fun esc(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
}
