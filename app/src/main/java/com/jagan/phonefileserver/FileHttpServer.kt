package com.jagan.phonefileserver

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.StatFs
import android.util.Log
import android.webkit.MimeTypeMap
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFprobeKit
import com.arthenica.ffmpegkit.ReturnCode
import org.json.JSONObject
import fi.iki.elonen.NanoHTTPD
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedWriter
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.io.RandomAccessFile
import java.net.Socket
import java.net.URLConnection
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.Deflater
import java.util.zip.Inflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private const val PFS_DEFAULT_STREAM_BUFFER_SIZE = 1024 * 1024
private const val PFS_SOCKET_SEND_BUFFER_SIZE = 4 * 1024 * 1024
private const val PFS_ZIP_PIPE_BUFFER_SIZE = 4 * 1024 * 1024
private const val PFS_ZIP_OUTPUT_BUFFER_SIZE = 1024 * 1024
private const val PFS_RESPONSE_HEADER_BUFFER_SIZE = 16 * 1024
private const val MAX_SUBTITLE_SIZE_BYTES = 10L * 1024L * 1024L
private const val PFS_NETWORK_TAG = "PFS-Network"
private const val PFS_TRANSFER_TAG = "PFS-Transfer"
private const val PFS_MIB = 1024.0 * 1024.0

private data class EmbeddedSubtitleTrack(
    val streamIndex: Int,
    val label: String,
    val language: String,
    val codecName: String,
    val isTextBased: Boolean,
    val containerTrackNumber: Int = -1,
    val compressionAlgo: Int = -1,
    val compressionSettings: ByteArray? = null
)

private val PFS_TEXT_SUBTITLE_CODECS = setOf(
    "subrip", "srt", "ass", "ssa", "mov_text", "tx3g", "webvtt", "wvtt", "text", "utf8", "ttml", "subviewer", "subviewer1", "microdvd"
)
private val pfsTransferIds = AtomicLong(1L)

class FileHttpServer(
    private val context: Context,
    private val sharedRoot: File,
    private val accessPin: String
) : NanoHTTPD("0.0.0.0", PORT) {

    private val canonicalRoot = sharedRoot.canonicalFile
    private val embeddedSubtitleTrackCache = ConcurrentHashMap<String, List<EmbeddedSubtitleTrack>>()
    private val embeddedSubtitleLocks = ConcurrentHashMap<String, Any>()
    private val compatibilityPlaybackLocks = ConcurrentHashMap<String, Any>()

    init { validSessions.clear() }

    /**
     * Tune each accepted client socket for sustained local-network downloads.
     * Android/the Wi-Fi driver may clamp SO_SNDBUF; the actual accepted value is logged.
     */
    override fun createClientHandler(finalAccept: Socket, inputStream: InputStream): NanoHTTPD.ClientHandler {
        try {
            finalAccept.tcpNoDelay = true
        } catch (e: Exception) {
            Log.w(PFS_NETWORK_TAG, "Could not enable TCP_NODELAY", e)
        }

        try {
            finalAccept.sendBufferSize = PFS_SOCKET_SEND_BUFFER_SIZE
            Log.i(
                PFS_NETWORK_TAG,
                "Client socket remote=${finalAccept.inetAddress?.hostAddress}:${finalAccept.port} " +
                    "tcpNoDelay=${finalAccept.tcpNoDelay} " +
                    "sendBufferRequested=${PFS_SOCKET_SEND_BUFFER_SIZE} " +
                    "sendBufferActual=${finalAccept.sendBufferSize} " +
                    "receiveBufferActual=${finalAccept.receiveBufferSize}"
            )
        } catch (e: Exception) {
            Log.w(PFS_NETWORK_TAG, "Could not configure/log client socket buffers", e)
        }

        return super.createClientHandler(finalAccept, inputStream)
    }

    override fun serve(session: IHTTPSession): Response {
        if (session.method == Method.POST && session.uri == "/login") return handleLogin(session)
        if (session.method == Method.GET && session.uri == "/logout") {
            sessionCookie(session)?.let { validSessions.remove(it) }
            return newFixedLengthResponse(Response.Status.REDIRECT, "text/plain", "Signed out").apply {
                addHeader("Location", "/")
                addHeader("Set-Cookie", "$SESSION_COOKIE=; Path=/; Max-Age=0; HttpOnly; SameSite=Strict")
            }
        }
        if (session.method != Method.GET && session.method != Method.HEAD) {
            return errorResponse(Response.Status.METHOD_NOT_ALLOWED, "Method Not Allowed", "Only GET and HEAD requests are supported.")
        }
        if (!isAuthorized(session)) return loginPage()

        val segments = try { decodePathSegments(session.uri) }
        catch (_: IllegalArgumentException) { return errorResponse(Response.Status.BAD_REQUEST, "Invalid Path", "The requested path is not valid.") }
        val target = try {
            var current = canonicalRoot
            for (segment in segments) current = File(current, segment)
            val canonical = current.canonicalFile
            val rootPrefix = canonicalRoot.path.trimEnd(File.separatorChar) + File.separator
            if (canonical.path != canonicalRoot.path && !canonical.path.startsWith(rootPrefix)) {
                return errorResponse(Response.Status.FORBIDDEN, "Access Denied", "This path is outside the shared folder.")
            }
            canonical
        } catch (_: Exception) { return errorResponse(Response.Status.BAD_REQUEST, "Invalid Path", "The requested path could not be resolved.") }

        if (!target.exists() || !target.canRead()) {
            return errorResponse(Response.Status.NOT_FOUND, "Not Found", "The requested file or folder could not be found.")
        }
        val wantsZip = session.parameters["download_zip"]?.firstOrNull() == "1"
        val wantsPlaybackPage = session.parameters["play"]?.firstOrNull() == "1"
        val wantsStream = session.parameters["stream"]?.firstOrNull() == "1"
        val wantsCompatibilityPlayback = session.parameters["compat_play"]?.firstOrNull() == "1"
        val wantsSubtitle = session.parameters["subtitle"]?.firstOrNull() == "1"
        if (wantsSubtitle) {
            if (!target.isFile || !isSubtitleFile(target)) {
                return errorResponse(Response.Status.BAD_REQUEST, "Invalid Subtitle", "Only SRT and VTT subtitle files can be served as captions.")
            }
            return subtitleResponse(target)
        }
        if (session.parameters.containsKey("embedded_subtitle")) {
            val streamIndex = session.parameters["embedded_subtitle"]?.firstOrNull()?.toIntOrNull()
                ?: return errorResponse(Response.Status.BAD_REQUEST, "Invalid Subtitle Track", "The embedded subtitle track number is invalid.")
            if (!target.isFile || !isStreamableMedia(target) || !isWithinSharedRoot(target)) {
                return errorResponse(Response.Status.BAD_REQUEST, "Invalid Media", "Embedded subtitles can only be extracted from a shared media file.")
            }
            return embeddedSubtitleResponse(target, streamIndex)
        }
        if (wantsCompatibilityPlayback) {
            if (!target.isFile || !isStreamableMedia(target) || !isWithinSharedRoot(target)) {
                return errorResponse(Response.Status.BAD_REQUEST, "Invalid Media", "Compatibility playback requires a media file inside the shared folder.")
            }
            return compatibilityPlaybackResponse(target, resolveStreamBufferSize(session), session)
        }
        if (wantsPlaybackPage) {
            if (!target.isFile || !isStreamableMedia(target)) return errorResponse(Response.Status.BAD_REQUEST, "Unsupported Media", "This file type cannot be played in the browser.")
            return mediaPlayerPage(target, segments)
        }
        if (wantsZip) {
            if (!target.isDirectory) return errorResponse(Response.Status.BAD_REQUEST, "Invalid Request", "ZIP downloads require a folder.")
            return zipResponse(target, resolveStreamBufferSize(session))
        }
        return when {
            target.isDirectory -> directoryResponse(target, segments)
            target.isFile -> fileResponse(target, resolveStreamBufferSize(session), session, wantsStream)
            else -> errorResponse(Response.Status.NOT_FOUND, "Unsupported Item", "This item cannot be served.")
        }
    }

    private fun handleLogin(session: IHTTPSession): Response {
        val files = HashMap<String, String>()
        return try {
            session.parseBody(files)
            val submittedPin = session.parameters["pin"]?.firstOrNull().orEmpty()
            val validPin = MessageDigest.isEqual(submittedPin.toByteArray(StandardCharsets.UTF_8), accessPin.toByteArray(StandardCharsets.UTF_8))
            if (!validPin) loginPage("That PIN is incorrect. Check your phone and try again.")
            else {
                val token = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also { secureRandom.nextBytes(it) })
                validSessions.add(token)
                newFixedLengthResponse(Response.Status.REDIRECT, "text/plain", "Connected").apply {
                    addHeader("Location", "/")
                    addHeader("Set-Cookie", "$SESSION_COOKIE=$token; Path=/; HttpOnly; SameSite=Strict")
                    addHeader("Cache-Control", "no-store")
                }
            }
        } catch (_: Exception) { loginPage("Unable to verify the PIN. Please try again.") }
    }

    private fun sessionCookie(session: IHTTPSession): String? {
        val header = session.headers.entries.firstOrNull { it.key.equals("cookie", true) }?.value ?: return null
        return header.split(';').map { it.trim() }.firstOrNull { it.startsWith("$SESSION_COOKIE=") }?.substringAfter('=')
    }
    private fun isAuthorized(session: IHTTPSession): Boolean = sessionCookie(session)?.let { it.isNotBlank() && validSessions.contains(it) } ?: false

    private fun loginPage(error: String? = null): Response {
        val errorHtml = if (error.isNullOrBlank()) "" else "<p class=\"error\">${escapeHtml(error)}</p>"
        val html = """
            <!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1"><meta name="color-scheme" content="dark"><title>FileTooFast · Connect</title>
            <style>*{box-sizing:border-box}body{margin:0;min-height:100vh;display:grid;place-items:center;padding:24px;background:#000;color:#f4f8f5;font-family:system-ui,-apple-system,Segoe UI,sans-serif}main{width:min(100%,420px);padding:30px;background:#101210;border:1px solid #29312c;border-radius:22px}.eyebrow{color:#00e676;font-size:12px;font-weight:800;letter-spacing:.14em}h1{font-size:27px;margin:12px 0 8px}p{color:#aeb9b1;line-height:1.5}label{display:block;margin:24px 0 8px;color:#9ba79f;font-size:12px;font-weight:700;letter-spacing:.08em}input{width:100%;padding:17px 16px;border-radius:13px;border:1px solid #344139;background:#080a08;color:#fff;font-size:24px;letter-spacing:.22em;outline:none}input:focus{border-color:#00e676;box-shadow:0 0 0 3px #00e67622}button{width:100%;margin-top:16px;padding:17px;border:0;border-radius:13px;background:#00e676;color:#001b0c;font-size:15px;font-weight:800;letter-spacing:.06em;cursor:pointer}button:hover{background:#1aff8c}.error{margin:14px 0 0;color:#ff7777;font-size:13px}.foot{margin-top:22px;font-size:12px;color:#77827a}</style></head><body>
            <main><div class="eyebrow">FILETOOFAST</div><h1>Connect to your phone</h1><p>Enter the access PIN shown in the FileTooFast app.</p><form method="post" action="/login"><label for="pin">ACCESS PIN</label><input id="pin" name="pin" type="password" inputmode="numeric" pattern="[0-9]{8}" maxlength="8" autocomplete="one-time-code" required autofocus><button type="submit">CONNECT</button></form>$errorHtml<div class="foot">Local network access · Read-only file sharing</div></main></body></html>
        """.trimIndent()
        return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html).apply {
            addHeader("Cache-Control", "no-store"); addHeader("X-Content-Type-Options", "nosniff"); addHeader("Referrer-Policy", "no-referrer")
        }
    }

    private fun decodePathSegments(path: String): List<String> {
        if (path.isBlank() || path == "/") return emptyList()
        return path.split('/').filter { it.isNotEmpty() }.map { raw ->
            val decoded = android.net.Uri.decode(raw)
            if (decoded == "." || decoded == ".." || decoded.contains('/') || decoded.contains('\\')) throw IllegalArgumentException("Unsafe path")
            decoded
        }
    }

    private fun directoryResponse(directory: File, pathSegments: List<String>): Response {
        val rootTitle = canonicalRoot.name.ifBlank { "Shared folder" }
        val title = if (pathSegments.isEmpty()) rootTitle else pathSegments.last()
        val children = directory.listFiles()?.filter { child -> child.canRead() && isWithinSharedRoot(child) }
            ?.sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() }) ?: emptyList()

        val folderCount = children.count { it.isDirectory }
        val fileCount = children.size - folderCount
        val summaryParts = mutableListOf<String>()
        if (folderCount > 0) summaryParts.add("$folderCount ${if (folderCount == 1) "folder" else "folders"}")
        if (fileCount > 0) summaryParts.add("$fileCount ${if (fileCount == 1) "file" else "files"}")
        val summaryText = if (summaryParts.isEmpty()) "Empty folder" else summaryParts.joinToString(" · ")

        val breadcrumbHtml = StringBuilder()
        if (pathSegments.isEmpty()) {
            breadcrumbHtml.append("<span class=\"crumb current\">${escapeHtml(rootTitle)}</span>")
        } else {
            breadcrumbHtml.append("<a class=\"crumb\" href=\"/\">${escapeHtml(rootTitle)}</a>")
            for (i in pathSegments.indices) {
                breadcrumbHtml.append("<span class=\"sep\">/</span>")
                val seg = pathSegments[i]
                if (i == pathSegments.lastIndex) {
                    breadcrumbHtml.append("<span class=\"crumb current\">${escapeHtml(seg)}</span>")
                } else {
                    val href = buildPathUrl(pathSegments.subList(0, i + 1), true)
                    breadcrumbHtml.append("<a class=\"crumb\" href=\"$href\">${escapeHtml(seg)}</a>")
                }
            }
        }

        val folderSvg = """<svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V7z"/></svg>"""
        val fileSvg = """<svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"/><polyline points="14 2 14 8 20 8"/></svg>"""
        val upSvg = """<svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><polyline points="9 14 4 9 9 4"/><path d="M20 20v-7a4 4 0 0 0-4-4H4"/></svg>"""
        val downloadSvg = """<svg viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round"><path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/><polyline points="7 10 12 15 17 10"/><line x1="12" y1="15" x2="12" y2="3"/></svg>"""

        val rowsHtml = StringBuilder()
        if (pathSegments.isNotEmpty()) {
            val parentHref = buildPathUrl(pathSegments.dropLast(1), true)
            rowsHtml.append(
                """<a class="row parent-row" href="$parentHref">""" +
                """<span class="icon-box parent-icon">$upSvg</span>""" +
                """<span class="item-main"><span class="item-name">.. Parent folder</span><span class="item-sub">Go up one level</span></span>""" +
                """<span class="item-right"><span class="action-pill">BACK</span></span></a>"""
            )
        }
        for (child in children) {
            val childPath = pathSegments + child.name
            val isDir = child.isDirectory
            val href = buildPathUrl(childPath, isDir)
            val iconClass = if (isDir) "folder-icon" else "file-icon"
            val icon = if (isDir) folderSvg else fileSvg
            val subText = if (isDir) "Folder" else formatBytes(child.length())
            val actionLabel = if (isDir) "OPEN" else "DOWNLOAD"
            val mediaPlayUrl = if (!isDir && isStreamableMedia(child)) buildPathUrl(childPath, false) + "?play=1" else ""
            val safeName = escapeHtml(child.name)
            val dataName = escapeHtml(child.name.lowercase())
            rowsHtml.append(
                """<div class="row file-row" data-name="$dataName">""" +
                """<a class="row-main" href="$href"><span class="icon-box $iconClass">$icon</span>""" +
                """<span class="item-main"><span class="item-name">$safeName</span><span class="item-sub">$subText</span></span>""" +
                """<span class="item-right"><span class="action-pill ${if (isDir) "dir-pill" else "dl-pill"}">$actionLabel</span></span></a>""" +
                (if (mediaPlayUrl.isNotEmpty()) """<a class="play-pill" href="$mediaPlayUrl">PLAY</a>""" else "") + "</div>"
            )
        }

        val emptyBanner = if (children.isEmpty()) {
            """<div class="empty-state">This folder doesn't contain any readable files or subfolders.</div>"""
        } else {
            """<div class="empty-state" id="noMatch" style="display:none">No files or folders match your search.</div>"""
        }

        val html = """
            <!doctype html>
            <html lang="en">
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width, initial-scale=1">
              <meta name="color-scheme" content="dark">
              <title>${escapeHtml(title)} · FileTooFast</title>
              <style>
                *{box-sizing:border-box}
                body{margin:0;min-height:100vh;background:#000;color:#f4f8f5;font-family:system-ui,-apple-system,Segoe UI,sans-serif;-webkit-font-smoothing:antialiased}
                .wrap{max-width:920px;margin:0 auto;padding:28px 20px 44px}
                .topbar{display:flex;align-items:flex-start;justify-content:space-between;gap:16px;flex-wrap:wrap;margin-bottom:22px}
                .eyebrow{color:#00e676;font-size:11px;font-weight:800;letter-spacing:.15em;margin-bottom:8px}
                h1{margin:0;font-size:28px;line-height:1.2;letter-spacing:-.01em;overflow-wrap:anywhere}
                .top-actions{display:flex;align-items:center;gap:10px;flex-wrap:wrap}
                .status-pill{display:inline-flex;align-items:center;gap:8px;padding:9px 14px;border-radius:999px;background:#0a301e;border:1px solid #272f2a;color:#00e676;font-size:11px;font-weight:800;letter-spacing:.08em}
                .dot{width:8px;height:8px;border-radius:50%;background:#00e676;display:inline-block}
                .logout-btn{display:inline-flex;align-items:center;padding:9px 14px;border-radius:999px;background:#181c19;border:1px solid #272f2a;color:#b1bcb4;font-size:12px;font-weight:700;text-decoration:none;transition:border-color .15s,color .15s,background .15s}
                .logout-btn:hover{border-color:#ff5252;color:#ff7777;background:#221515}
                .card{background:#0f1110;border:1px solid #272f2a;border-radius:22px;padding:20px;margin-bottom:18px}
                .crumbs{display:flex;align-items:center;flex-wrap:wrap;gap:6px;margin-bottom:16px;font-size:13px}
                .crumb{color:#b1bcb4;text-decoration:none;padding:5px 10px;border-radius:10px;background:#181c19;border:1px solid #272f2a;transition:border-color .15s,color .15s}
                .crumb:hover{border-color:#00e676;color:#f4f8f5}
                .crumb.current{color:#00e676;background:#0a301e;border-color:#1e4a33;font-weight:700}
                .sep{color:#5b6960;font-weight:700}
                .toolbar{display:flex;align-items:center;gap:12px;flex-wrap:wrap}
                .search-box{flex:1 1 220px;position:relative}
                .search-input{width:100%;padding:13px 15px;border-radius:13px;border:1px solid #2d3831;background:#080a08;color:#f4f8f5;font-size:14px;outline:none;transition:border-color .15s,box-shadow .15s}
                .search-input::placeholder{color:#6f7d74}
                .search-input:focus{border-color:#00e676;box-shadow:0 0 0 3px #00e67622}
                .zip-btn{display:inline-flex;align-items:center;justify-content:center;gap:9px;padding:13px 18px;border-radius:13px;background:#00e676;color:#001b0c;font-size:13px;font-weight:800;letter-spacing:.04em;text-decoration:none;white-space:nowrap;transition:background .15s,transform .1s}
                .zip-btn:hover{background:#1aff8c}
                .zip-btn:active{transform:scale(.99)}
                .list-header{display:flex;align-items:center;justify-content:space-between;gap:12px;margin-bottom:14px;padding:0 4px}
                .section-label{color:#829187;font-size:11px;font-weight:800;letter-spacing:.12em}
                .summary-badge{color:#b1bcb4;font-size:12px;font-weight:600}
                .file-list{display:flex;flex-direction:column;gap:8px}
                .row{display:flex;align-items:center;gap:14px;padding:12px 14px;border-radius:16px;background:#141816;border:1px solid #222a25;color:#f4f8f5;text-decoration:none;transition:background .15s,border-color .15s}
                .row:hover{background:#1a201d;border-color:#2d523d}.row-main{display:flex;align-items:center;gap:13px;flex:1;min-width:0;color:inherit;text-decoration:none;padding:12px 14px}.play-pill{margin:0 12px 0 0;padding:7px 11px;border-radius:10px;font-size:11px;font-weight:800;background:#0a301e;border:1px solid #1e4a33;color:#00e676;text-decoration:none}
                .icon-box{width:42px;height:42px;flex:0 0 42px;border-radius:12px;display:grid;place-items:center}
                .folder-icon{background:#0a301e;color:#00e676}
                .file-icon{background:#1d2320;color:#b1bcb4}
                .parent-icon{background:#1d2320;color:#00e676}
                .item-main{flex:1 1 auto;min-width:0;display:flex;flex-direction:column;gap:3px}
                .item-name{font-size:15px;font-weight:600;color:#f4f8f5;overflow-wrap:anywhere;line-height:1.35}
                .item-sub{font-size:12px;color:#829187;font-variant-numeric:tabular-nums}
                .item-right{flex:0 0 auto;display:flex;align-items:center}
                .action-pill{padding:7px 11px;border-radius:10px;font-size:11px;font-weight:800;letter-spacing:.05em;background:#181c19;border:1px solid #272f2a;color:#b1bcb4}
                .row:hover .dl-pill{background:#0a301e;border-color:#1e4a33;color:#00e676}
                .row:hover .dir-pill{background:#0a301e;border-color:#1e4a33;color:#00e676}
                .empty-state{padding:28px 16px;text-align:center;color:#829187;font-size:14px;border-radius:14px;background:#141816;border:1px dashed #272f2a}
                .foot{margin-top:20px;text-align:center;color:#5b6960;font-size:11px;font-weight:700;letter-spacing:.08em}
                @media (max-width:600px){
                  .wrap{padding:20px 14px 36px}
                  h1{font-size:23px}
                  .zip-btn{width:100%}
                  .action-pill{display:none}
                }
              </style>
            </head>
            <body>
              <div class="wrap">
                <header class="topbar">
                  <div>
                    <div class="eyebrow">FILETOOFAST</div>
                    <h1>${escapeHtml(title)}</h1>
                  </div>
                  <div class="top-actions">
                    <span class="status-pill"><span class="dot"></span>LOCAL · READ-ONLY</span>
                    <a class="logout-btn" href="/logout">Sign out</a>
                  </div>
                </header>

                <section class="card">
                  <nav class="crumbs" aria-label="Folder path">$breadcrumbHtml</nav>
                  <div class="toolbar">
                    <div class="search-box">
                      <input id="filterInput" class="search-input" type="search" placeholder="Filter files and folders..." autocomplete="off">
                    </div>
                    <a class="zip-btn" href="?download_zip=1&amp;pfs_buffer_kb=1024">$downloadSvg<span>DOWNLOAD FOLDER (ZIP)</span></a>
                  </div>
                </section>

                <section class="card">
                  <div class="list-header">
                    <span class="section-label">CONTENTS</span>
                    <span class="summary-badge">$summaryText</span>
                  </div>
                  <div class="file-list" id="fileList">
                    $rowsHtml
                  </div>
                  $emptyBanner
                </section>

                <div class="foot">FILETOOFAST · LOCAL TRANSFERS ONLY · READ-ONLY</div>
              </div>
              <script>
                (function() {
                  var input = document.getElementById('filterInput');
                  var rows = document.querySelectorAll('.file-row');
                  var noMatch = document.getElementById('noMatch');
                  if (!input || !rows.length) return;
                  input.addEventListener('input', function() {
                    var q = input.value.trim().toLowerCase();
                    var visible = 0;
                    for (var i = 0; i < rows.length; i++) {
                      var name = rows[i].getAttribute('data-name') || '';
                      var match = !q || name.indexOf(q) !== -1;
                      rows[i].style.display = match ? '' : 'none';
                      if (match) visible++;
                    }
                    if (noMatch) noMatch.style.display = visible === 0 ? '' : 'none';
                  });
                })();
              </script>
            </body>
            </html>
        """.trimIndent()
        return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html).apply {
            addHeader("Cache-Control", "no-store")
            addHeader("X-Content-Type-Options", "nosniff")
        }
    }

    private fun errorResponse(status: Response.Status, title: String, message: String): Response {
        val html = """
            <!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1"><meta name="color-scheme" content="dark"><title>${escapeHtml(title)} · FileTooFast</title>
            <style>*{box-sizing:border-box}body{margin:0;min-height:100vh;display:grid;place-items:center;padding:24px;background:#000;color:#f4f8f5;font-family:system-ui,-apple-system,Segoe UI,sans-serif}main{width:min(100%,420px);padding:30px;background:#101210;border:1px solid #29312c;border-radius:22px}.eyebrow{color:#ff5252;font-size:12px;font-weight:800;letter-spacing:.14em}h1{font-size:25px;margin:12px 0 8px}p{color:#aeb9b1;line-height:1.5;margin:0 0 22px}a{display:block;text-align:center;width:100%;padding:15px;border-radius:13px;background:#0a301e;border:1px solid #272f2a;color:#00e676;font-size:14px;font-weight:800;letter-spacing:.05em;text-decoration:none}a:hover{background:#10442b}</style></head><body>
            <main><div class="eyebrow">ERROR ${status.requestStatus}</div><h1>${escapeHtml(title)}</h1><p>${escapeHtml(message)}</p><a href="/">BACK TO SHARED FOLDER</a></main></body></html>
        """.trimIndent()
        return newFixedLengthResponse(status, "text/html; charset=utf-8", html).apply {
            addHeader("Cache-Control", "no-store")
            addHeader("X-Content-Type-Options", "nosniff")
        }
    }

    /**
     * Per-request diagnostic knob. It is intentionally restricted to a small allow-list
     * so a browser request cannot allocate arbitrary amounts of memory per connection.
     * Examples: ?pfs_buffer_kb=1024 for files, or ?download_zip=1&pfs_buffer_kb=1024 for ZIPs.
     */
    private fun resolveStreamBufferSize(session: IHTTPSession): Int {
        return when (session.parameters["pfs_buffer_kb"]?.firstOrNull()?.toIntOrNull()) {
            512 -> 512 * 1024
            1024 -> 1024 * 1024
            2048 -> 2 * 1024 * 1024
            4096 -> 4 * 1024 * 1024
            8192 -> 8 * 1024 * 1024
            null -> PFS_DEFAULT_STREAM_BUFFER_SIZE
            else -> PFS_DEFAULT_STREAM_BUFFER_SIZE
        }
    }

    private fun fileResponse(
        file: File,
        streamBufferSize: Int,
        session: IHTTPSession,
        inline: Boolean,
        mimeOverride: String? = null
    ): Response {
        val length = file.length()
        val rangeHeader = session.headers.entries.firstOrNull { it.key.equals("range", true) }?.value
        var start = 0L
        var end = length - 1L
        var partial = false
        if (inline && !rangeHeader.isNullOrBlank()) {
            val match = Regex("bytes=(\\d*)-(\\d*)").matchEntire(rangeHeader.trim())
                ?: return errorResponse(Response.Status.RANGE_NOT_SATISFIABLE, "Invalid Range", "The requested media range is invalid.")
            val first = match.groupValues[1]
            val last = match.groupValues[2]
            if (first.isBlank()) {
                val suffix = last.toLongOrNull() ?: 0L
                if (suffix <= 0L) return errorResponse(Response.Status.RANGE_NOT_SATISFIABLE, "Invalid Range", "The requested media range is invalid.")
                start = (length - suffix).coerceAtLeast(0L)
            } else {
                start = first.toLongOrNull() ?: length
                if (last.isNotBlank()) end = last.toLongOrNull() ?: -1L
            }
            if (start >= length || end < start) return errorResponse(Response.Status.RANGE_NOT_SATISFIABLE, "Range Not Satisfiable", "The requested media range is outside this file.")
            end = end.coerceAtMost(length - 1L)
            partial = true
        }
        val responseLength = if (length == 0L) 0L else end - start + 1L
        val input = try { FileInputStream(file).apply { if (start > 0) channel.position(start) } }
            catch (_: Exception) { return errorResponse(Response.Status.INTERNAL_ERROR, "File Error", "Could not open this file.") }
        val mime = mimeOverride ?: mediaMimeType(file)
        val response = FastStreamingResponse(
            status = if (partial) Response.Status.PARTIAL_CONTENT else Response.Status.OK,
            mimeType = mime, data = input, contentLength = responseLength, chunked = false,
            transferKind = if (inline) "MEDIA" else "FILE", streamBufferSize = streamBufferSize, context = context
        ).apply {
            addHeader("Content-Disposition", if (inline) inlineContentDisposition(file.name) else contentDisposition(file.name))
            addHeader("X-Content-Type-Options", "nosniff")
            if (inline) {
                addHeader("Accept-Ranges", "bytes")
                addHeader("Cache-Control", "no-store")
                if (partial) addHeader("Content-Range", "bytes $start-$end/$length")
            }
        }
        return response
    }

    /**
     * Use explicit MIME mappings for common media extensions. Android's MIME database
     * differs across OS versions; a wrong type can make Chrome reject an otherwise
     * playable file before it even tries the decoder.
     */
    private fun mediaMimeType(file: File): String {
        return when (file.extension.lowercase(Locale.US)) {
            "mp3" -> "audio/mpeg"
            "m4a", "m4b", "m4p" -> "audio/mp4"
            "aac" -> "audio/aac"
            "flac" -> "audio/flac"
            "wav", "wave" -> "audio/wav"
            "ogg", "oga", "opus" -> "audio/ogg"
            "wma" -> "audio/x-ms-wma"
            "mka" -> "audio/x-matroska"
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "ogv" -> "video/ogg"
            "mov" -> "video/quicktime"
            "avi" -> "video/x-msvideo"
            "3gp" -> "video/3gpp"
            "ts", "m2ts" -> "video/mp2t"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase(Locale.US))
                ?: URLConnection.guessContentTypeFromName(file.name)
                ?: "application/octet-stream"
        }
    }

    private fun isStreamableMedia(file: File): Boolean {
        val extension = file.extension.lowercase(Locale.US)
        val knownMediaExtensions = setOf(
            "mp3", "m4a", "m4b", "m4p", "aac", "flac", "wav", "wave", "ogg", "oga", "opus", "wma", "mka",
            "mp4", "m4v", "mkv", "webm", "ogv", "mov", "avi", "3gp", "ts", "m2ts"
        )
        val mime = mediaMimeType(file)
        return extension in knownMediaExtensions || mime.startsWith("video/") || mime.startsWith("audio/")
    }

    /**
     * Build a cached, browser-friendly rendition only when the viewer asks for it.
     * Audio-only files become MP3. Videos keep their original video stream and get
     * an AAC audio track in an MP4 container. This avoids re-encoding large videos.
     */
    private fun compatibilityPlaybackResponse(
        mediaFile: File,
        streamBufferSize: Int,
        session: IHTTPSession
    ): Response {
        val isVideo = mediaMimeType(mediaFile).startsWith("video/")
        val outputExtension = if (isVideo) "mp4" else "mp3"
        val outputMime = if (isVideo) "video/mp4" else "audio/mpeg"
        val identity = try {
            "${mediaFile.canonicalPath}|${mediaFile.length()}|${mediaFile.lastModified()}|$outputExtension"
        } catch (_: Exception) {
            return errorResponse(Response.Status.INTERNAL_ERROR, "Media Error", "Could not identify this media file.")
        }
        val cacheName = MessageDigest.getInstance("SHA-256")
            .digest(identity.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val cacheDirectory = File(context.cacheDir, "filetoofast_compatible_media")
        if (!cacheDirectory.exists() && !cacheDirectory.mkdirs()) {
            return errorResponse(Response.Status.INTERNAL_ERROR, "Media Cache Error", "Could not prepare temporary storage for browser-compatible playback.")
        }
        val cachedFile = File(cacheDirectory, "$cacheName.$outputExtension")
        val lock = compatibilityPlaybackLocks.computeIfAbsent(identity) { Any() }
        val compatibleFile = synchronized(lock) {
            if (cachedFile.isFile && cachedFile.length() > 0L) {
                cachedFile
            } else {
                cachedFile.delete()
                val temporaryFile = File(cacheDirectory, "$cacheName.partial.$outputExtension")
                temporaryFile.delete()
                val requiredSpace = if (isVideo) mediaFile.length() + (32L * 1024L * 1024L) else 16L * 1024L * 1024L
                val availableSpace = try { StatFs(cacheDirectory.absolutePath).availableBytes } catch (_: Exception) { Long.MAX_VALUE }
                if (availableSpace < requiredSpace) {
                    Log.w(PFS_NETWORK_TAG, "Insufficient cache storage for compatible playback: required=$requiredSpace available=$availableSpace")
                    return@synchronized null
                }
                try {
                    val arguments = if (isVideo) {
                        arrayOf(
                            "-hide_banner", "-loglevel", "error", "-y",
                            "-i", mediaFile.absolutePath,
                            "-map", "0:v:0", "-map", "0:a:0?",
                            "-c:v", "copy", "-c:a", "aac", "-b:a", "192k",
                            "-movflags", "+faststart", "-sn", "-dn", "-f", "mp4",
                            temporaryFile.absolutePath
                        )
                    } else {
                        arrayOf(
                            "-hide_banner", "-loglevel", "error", "-y",
                            "-i", mediaFile.absolutePath,
                            "-map", "0:a:0", "-vn", "-c:a", "libmp3lame", "-b:a", "192k",
                            "-f", "mp3", temporaryFile.absolutePath
                        )
                    }
                    val ffmpegSession = FFmpegKit.executeWithArguments(arguments)
                    val validOutput = ReturnCode.isSuccess(ffmpegSession.returnCode) &&
                        temporaryFile.isFile && temporaryFile.length() > 0L
                    if (validOutput && temporaryFile.renameTo(cachedFile)) {
                        cachedFile
                    } else {
                        Log.w(PFS_NETWORK_TAG, "Browser-compatible media conversion failed for ${mediaFile.name}: ${ffmpegSession.output}")
                        temporaryFile.delete()
                        null
                    }
                } catch (e: LinkageError) {
                    Log.e(PFS_NETWORK_TAG, "FFmpeg audio/video compatibility libraries are unavailable", e)
                    temporaryFile.delete()
                    null
                } catch (e: Exception) {
                    Log.e(PFS_NETWORK_TAG, "Could not create browser-compatible media for ${mediaFile.name}", e)
                    temporaryFile.delete()
                    null
                }
            }
        }
        if (compatibleFile == null) {
            return errorResponse(
                Response.Status.INTERNAL_ERROR,
                "Compatibility Conversion Failed",
                "Could not create a browser-compatible copy. Check available phone storage and try a supported media file. The original file was not changed."
            )
        }
        return fileResponse(compatibleFile, streamBufferSize, session, inline = true, mimeOverride = outputMime)
    }

    private fun inlineContentDisposition(name: String): String {
        val fallback = name.map { if (it.code in 32..126 && it != '"' && it != '\\') it else '_' }.joinToString("")
        return "inline; filename=\"$fallback\"; filename*=UTF-8''${android.net.Uri.encode(name)}"
    }

    private fun isSubtitleFile(file: File): Boolean {
        return file.extension.equals("srt", ignoreCase = true) || file.extension.equals("vtt", ignoreCase = true)
    }

    /**
     * Serve external captions as WebVTT because HTML5 browser text tracks require VTT.
     * SRT files are converted in memory; the original subtitle file is never modified.
     */
    private fun subtitleResponse(file: File): Response {
        if (file.length() > MAX_SUBTITLE_SIZE_BYTES) {
            return errorResponse(Response.Status.BAD_REQUEST, "Subtitle Too Large", "Subtitle files larger than 10 MB are not supported.")
        }
        return try {
            val bytes = file.readBytes()
            val text = when {
                bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() ->
                    String(bytes, 2, bytes.size - 2, java.nio.charset.StandardCharsets.UTF_16LE)
                bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() ->
                    String(bytes, 2, bytes.size - 2, java.nio.charset.StandardCharsets.UTF_16BE)
                bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte() ->
                    String(bytes, 3, bytes.size - 3, StandardCharsets.UTF_8)
                else -> String(bytes, StandardCharsets.UTF_8)
            }
            val normalized = text.replace("\r\n", "\n").replace('\r', '\n').trimStart('\n')
            val webVtt = if (file.extension.equals("srt", ignoreCase = true)) {
                val timestampPattern = Regex("""(?m)^([ \t]*\d{2}:\d{2}:\d{2}),(\d{3})([ \t]+-->[ \t]+)(\d{2}:\d{2}:\d{2}),(\d{3})""")
                "WEBVTT\n\n" + timestampPattern.replace(normalized) { match ->
                    "${match.groupValues[1]}.${match.groupValues[2]}${match.groupValues[3]}${match.groupValues[4]}.${match.groupValues[5]}"
                }
            } else if (normalized.startsWith("WEBVTT")) {
                normalized
            } else {
                "WEBVTT\n\n$normalized"
            }
            newFixedLengthResponse(Response.Status.OK, "text/vtt; charset=utf-8", webVtt).apply {
                addHeader("Content-Disposition", inlineContentDisposition(file.name.substringBeforeLast('.') + ".vtt"))
                addHeader("Cache-Control", "no-store")
                addHeader("X-Content-Type-Options", "nosniff")
            }
        } catch (e: Exception) {
            Log.w(PFS_NETWORK_TAG, "Could not read subtitle file (${file.name})", e)
            errorResponse(Response.Status.INTERNAL_ERROR, "Subtitle Error", "Could not read this subtitle file.")
        }
    }

    /**
     * Return every readable external subtitle in the video's folder.
     * Matching names are sorted first for convenience, but are no longer required.
     */
    private fun findAvailableSubtitleFiles(mediaFile: File): List<File> {
        val parent = mediaFile.parentFile ?: return emptyList()
        val mediaBase = mediaFile.name.substringBeforeLast('.', mediaFile.name)
        return parent.listFiles()
            ?.filter { candidate ->
                candidate.isFile && candidate.canRead() && candidate.length() <= MAX_SUBTITLE_SIZE_BYTES &&
                    isWithinSharedRoot(candidate) && isSubtitleFile(candidate)
            }
            ?.sortedWith(
                compareBy<File> {
                    val subtitleBase = it.name.substringBeforeLast('.', it.name)
                    if (subtitleBase.equals(mediaBase, ignoreCase = true) ||
                        subtitleBase.startsWith("$mediaBase.", ignoreCase = true)) 0 else 1
                }.thenBy { it.name.lowercase(Locale.US) }
            ) ?: emptyList()
    }

    private fun subtitleFileLabel(subtitleFile: File): String =
        subtitleFile.name.substringBeforeLast('.', subtitleFile.name).ifBlank { subtitleFile.name }

    /**
     * Browsers do not reliably expose subtitle streams embedded in MP4/MKV containers.
     * Probe the file on the Android host and expose supported text tracks as separate WebVTT tracks.
     */
    private fun findEmbeddedSubtitleTracks(mediaFile: File): List<EmbeddedSubtitleTrack> {
        val cacheKey = try {
            "${mediaFile.canonicalPath}|${mediaFile.length()}|${mediaFile.lastModified()}"
        } catch (_: Exception) {
            return emptyList()
        }
        embeddedSubtitleTrackCache[cacheKey]?.let { return it }

        val fromFfprobe = findEmbeddedSubtitleTracksWithFfprobe(mediaFile)
        val result = if (fromFfprobe.isNotEmpty()) {
            fromFfprobe
        } else {
            findEmbeddedSubtitleTracksNative(mediaFile)
        }
        if (result.isNotEmpty()) {
            embeddedSubtitleTrackCache[cacheKey] = result
        }
        return result
    }

    private fun findEmbeddedSubtitleTracksWithFfprobe(mediaFile: File): List<EmbeddedSubtitleTrack> {
        try {
            val infoSession = FFprobeKit.getMediaInformation(mediaFile.absolutePath)
            val infoStreams = infoSession.mediaInformation?.streams
            if (!infoStreams.isNullOrEmpty()) {
                val discovered = ArrayList<EmbeddedSubtitleTrack>()
                for (stream in infoStreams) {
                    if (!stream.type.equals("subtitle", ignoreCase = true)) continue
                    val streamIndex = stream.index?.toInt() ?: continue
                    if (streamIndex < 0) continue
                    val codec = (stream.codec ?: "unknown").lowercase(Locale.US)
                    val tags = stream.tags
                    val language = tags?.optString("language")?.takeIf { !it.isNullOrBlank() && it != "und" }.orEmpty()
                    val title = tags?.optString("title")?.takeIf { !it.isNullOrBlank() }.orEmpty()
                    discovered.add(buildEmbeddedSubtitleTrack(streamIndex, codec, language, title))
                }
                if (discovered.isNotEmpty()) return discovered
            }
        } catch (e: LinkageError) {
            Log.w(PFS_NETWORK_TAG, "FFprobe media info library is unavailable on this device", e)
            return emptyList()
        } catch (e: Exception) {
            Log.w(PFS_NETWORK_TAG, "FFprobe getMediaInformation failed for ${mediaFile.name}", e)
        }

        return try {
            val session = FFprobeKit.executeWithArguments(
                arrayOf(
                    "-v", "quiet",
                    "-show_entries", "stream=index,codec_type,codec_name:stream_tags=language,title",
                    "-of", "json",
                    mediaFile.absolutePath
                )
            )
            if (!ReturnCode.isSuccess(session.returnCode)) {
                Log.w(PFS_NETWORK_TAG, "FFprobe could not inspect embedded subtitles in ${mediaFile.name}: ${session.output}")
                return emptyList()
            }
            val rawOutput = session.output?.takeIf { it.isNotBlank() } ?: session.allLogsAsString.orEmpty()
            val jsonStart = rawOutput.indexOf('{')
            val jsonEnd = rawOutput.lastIndexOf('}')
            if (jsonStart < 0 || jsonEnd <= jsonStart) return emptyList()
            val streams = JSONObject(rawOutput.substring(jsonStart, jsonEnd + 1)).optJSONArray("streams") ?: return emptyList()
            val discovered = ArrayList<EmbeddedSubtitleTrack>()
            for (i in 0 until streams.length()) {
                val stream = streams.optJSONObject(i) ?: continue
                if (!stream.optString("codec_type").equals("subtitle", ignoreCase = true)) continue
                val streamIndex = stream.optInt("index", -1)
                if (streamIndex < 0) continue
                val codec = stream.optString("codec_name", "unknown").lowercase(Locale.US)
                val tags = stream.optJSONObject("tags")
                val language = tags?.optString("language")?.takeIf { !it.isNullOrBlank() && it != "und" }.orEmpty()
                val title = tags?.optString("title")?.takeIf { !it.isNullOrBlank() }.orEmpty()
                discovered.add(buildEmbeddedSubtitleTrack(streamIndex, codec, language, title))
            }
            discovered
        } catch (e: LinkageError) {
            Log.w(PFS_NETWORK_TAG, "Embedded subtitle extraction library is unavailable on this device", e)
            emptyList()
        } catch (e: Exception) {
            Log.w(PFS_NETWORK_TAG, "Could not inspect embedded subtitles in ${mediaFile.name}", e)
            emptyList()
        }
    }

    private fun buildEmbeddedSubtitleTrack(
        streamIndex: Int,
        codec: String,
        language: String,
        title: String,
        containerTrackNumber: Int = -1,
        compressionAlgo: Int = -1,
        compressionSettings: ByteArray? = null
    ): EmbeddedSubtitleTrack {
        val baseLabel = when {
            title.isNotBlank() && language.isNotBlank() -> "$title ($language)"
            title.isNotBlank() -> title
            language.isNotBlank() -> language.uppercase(Locale.US)
            else -> codec.uppercase(Locale.US)
        }
        return EmbeddedSubtitleTrack(
            streamIndex = streamIndex,
            label = "$baseLabel · ${codec.uppercase(Locale.US)}",
            language = language,
            codecName = codec,
            isTextBased = codec in PFS_TEXT_SUBTITLE_CODECS,
            containerTrackNumber = containerTrackNumber,
            compressionAlgo = compressionAlgo,
            compressionSettings = compressionSettings
        )
    }

    private fun findEmbeddedSubtitleTracksNative(mediaFile: File): List<EmbeddedSubtitleTrack> {
        return try {
            val ext = mediaFile.extension.lowercase(Locale.US)
            when {
                ext == "mkv" || ext == "webm" || ext == "mks" -> parseMkvSubtitleTracks(mediaFile)
                ext == "mp4" || ext == "m4v" || ext == "mov" -> parseMp4SubtitleTracks(mediaFile)
                else -> {
                    val mkv = parseMkvSubtitleTracks(mediaFile)
                    if (mkv.isNotEmpty()) mkv else parseMp4SubtitleTracks(mediaFile)
                }
            }
        } catch (e: Exception) {
            Log.w(PFS_NETWORK_TAG, "Native subtitle container scan failed for ${mediaFile.name}", e)
            emptyList()
        }
    }

    private fun embeddedSubtitleResponse(mediaFile: File, streamIndex: Int): Response {
        val track = findEmbeddedSubtitleTracks(mediaFile).firstOrNull { it.streamIndex == streamIndex }
            ?: return errorResponse(Response.Status.NOT_FOUND, "Subtitle Track Not Found", "This embedded subtitle track could not be found in the video.")
        if (!track.isTextBased) {
            return errorResponse(
                Response.Status.BAD_REQUEST,
                "Unsupported Embedded Subtitle",
                "This track uses ${track.codecName.uppercase(Locale.US)} image subtitles. FileTooFast currently supports embedded text subtitle tracks; choose an external SRT/VTT file for this video."
            )
        }
        val identity = try {
            "${mediaFile.canonicalPath}|${mediaFile.length()}|${mediaFile.lastModified()}|$streamIndex"
        } catch (_: Exception) {
            return errorResponse(Response.Status.INTERNAL_ERROR, "Media Error", "Could not identify this media file.")
        }
        val cacheName = MessageDigest.getInstance("SHA-256")
            .digest(identity.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val cacheDirectory = File(context.cacheDir, "filetoofast_embedded_subtitles")
        if (!cacheDirectory.exists() && !cacheDirectory.mkdirs()) {
            return errorResponse(Response.Status.INTERNAL_ERROR, "Subtitle Cache Error", "Could not prepare temporary storage for the subtitle track.")
        }
        val cachedFile = File(cacheDirectory, "$cacheName.vtt")
        val lock = embeddedSubtitleLocks.computeIfAbsent(identity) { Any() }
        val extracted = synchronized(lock) {
            if (cachedFile.isFile && cachedFile.length() in 1..MAX_SUBTITLE_SIZE_BYTES) {
                cachedFile
            } else {
                cachedFile.delete()
                val temporaryFile = File(cacheDirectory, "$cacheName.partial.vtt")
                temporaryFile.delete()
                var success = false
                if (track.containerTrackNumber < 0) {
                    success = extractEmbeddedSubtitleWithFfmpeg(mediaFile, track, temporaryFile)
                    if (!success) {
                        temporaryFile.delete()
                        val nativeTrack = findEmbeddedSubtitleTracksNative(mediaFile).firstOrNull {
                            it.isTextBased && (it.streamIndex == track.streamIndex || (it.language == track.language && it.codecName == track.codecName))
                        } ?: findEmbeddedSubtitleTracksNative(mediaFile).firstOrNull { it.isTextBased }
                        if (nativeTrack != null) {
                            success = extractEmbeddedSubtitleNative(mediaFile, nativeTrack, temporaryFile)
                        }
                    }
                } else {
                    success = extractEmbeddedSubtitleNative(mediaFile, track, temporaryFile)
                    if (!success) {
                        temporaryFile.delete()
                        success = extractEmbeddedSubtitleWithFfmpeg(mediaFile, track, temporaryFile)
                    }
                }
                if (success && temporaryFile.isFile && temporaryFile.length() in 1..MAX_SUBTITLE_SIZE_BYTES && temporaryFile.renameTo(cachedFile)) {
                    cachedFile
                } else {
                    temporaryFile.delete()
                    null
                }
            }
        }
        if (extracted == null) {
            return errorResponse(Response.Status.INTERNAL_ERROR, "Subtitle Extraction Failed", "FileTooFast could not convert this embedded text track. Try selecting an external SRT/VTT subtitle file instead.")
        }
        return try {
            newFixedLengthResponse(Response.Status.OK, "text/vtt; charset=utf-8", FileInputStream(extracted), extracted.length()).apply {
                addHeader("Content-Disposition", inlineContentDisposition(mediaFile.name.substringBeforeLast('.') + "-embedded.vtt"))
                addHeader("Cache-Control", "private, max-age=3600")
                addHeader("X-Content-Type-Options", "nosniff")
            }
        } catch (e: Exception) {
            Log.w(PFS_NETWORK_TAG, "Could not serve extracted subtitles for ${mediaFile.name}", e)
            errorResponse(Response.Status.INTERNAL_ERROR, "Subtitle Error", "Could not open the extracted subtitle track.")
        }
    }

    private fun extractEmbeddedSubtitleWithFfmpeg(
        mediaFile: File,
        track: EmbeddedSubtitleTrack,
        outputFile: File
    ): Boolean {
        return try {
            val ffmpegSession = FFmpegKit.executeWithArguments(
                arrayOf(
                    "-hide_banner", "-loglevel", "error", "-y",
                    "-i", mediaFile.absolutePath,
                    "-map", "0:${track.streamIndex}",
                    "-vn", "-an", "-dn",
                    "-c:s", "webvtt", "-f", "webvtt",
                    outputFile.absolutePath
                )
            )
            val validOutput = ReturnCode.isSuccess(ffmpegSession.returnCode) &&
                outputFile.isFile && outputFile.length() in 1..MAX_SUBTITLE_SIZE_BYTES
            if (!validOutput) {
                Log.w(PFS_NETWORK_TAG, "Could not convert embedded ${track.codecName} subtitles in ${mediaFile.name}: ${ffmpegSession.output}")
            }
            validOutput
        } catch (e: LinkageError) {
            Log.w(PFS_NETWORK_TAG, "FFmpeg is unavailable on this device", e)
            false
        } catch (e: Exception) {
            Log.w(PFS_NETWORK_TAG, "Could not extract embedded subtitles from ${mediaFile.name}", e)
            false
        }
    }

    private fun extractEmbeddedSubtitleNative(
        mediaFile: File,
        track: EmbeddedSubtitleTrack,
        outputFile: File
    ): Boolean {
        return try {
            val ext = mediaFile.extension.lowercase(Locale.US)
            val isMkv = ext == "mkv" || ext == "webm" || ext == "mks" || isEbmlFile(mediaFile)
            val cues = if (isMkv) {
                extractMkvSubtitleCues(mediaFile, track)
            } else {
                extractMp4SubtitleCues(mediaFile, track)
            }
            if (cues.isEmpty()) return false
            val sorted = cues.sortedWith(compareBy<Triple<Long, Long, String>> { it.first }.thenBy { it.second })
            BufferedWriter(OutputStreamWriter(outputFile.outputStream(), StandardCharsets.UTF_8)).use { writer ->
                writer.write("WEBVTT\n\n")
                for ((startMs, endMs, text) in sorted) {
                    val safeEnd = if (endMs > startMs) endMs else startMs + 2500L
                    writer.write("${formatVttTimestamp(startMs)} --> ${formatVttTimestamp(safeEnd)}\n")
                    writer.write(text)
                    writer.write("\n\n")
                }
            }
            outputFile.isFile && outputFile.length() > 8L
        } catch (e: Exception) {
            Log.w(PFS_NETWORK_TAG, "Native subtitle extraction failed for ${mediaFile.name}", e)
            false
        }
    }

    private fun isEbmlFile(file: File): Boolean {
        return try {
            FileInputStream(file).use { input ->
                val header = ByteArray(4)
                input.read(header) == 4 &&
                    (header[0].toInt() and 0xFF) == 0x1A &&
                    (header[1].toInt() and 0xFF) == 0x45 &&
                    (header[2].toInt() and 0xFF) == 0xDF &&
                    (header[3].toInt() and 0xFF) == 0xA3
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun readEbmlIdRaf(raf: RandomAccessFile): Long {
        val b0 = raf.read()
        if (b0 < 0) return -1L
        var mask = 0x80
        var len = 1
        while (len <= 4 && (b0 and mask) == 0) {
            mask = mask shr 1
            len++
        }
        if (len > 4) return -1L
        var value = b0.toLong()
        for (i in 1 until len) {
            val next = raf.read()
            if (next < 0) return -1L
            value = (value shl 8) or next.toLong()
        }
        return value
    }

    private fun readEbmlSizeRaf(raf: RandomAccessFile): Long {
        val b0 = raf.read()
        if (b0 < 0) return -2L
        var mask = 0x80
        var len = 1
        while (len <= 8 && (b0 and mask) == 0) {
            mask = mask shr 1
            len++
        }
        if (len > 8) return -2L
        var value = (b0 and (mask - 1)).toLong()
        var allOnes = (b0 and (mask - 1)) == (mask - 1)
        for (i in 1 until len) {
            val next = raf.read()
            if (next < 0) return -2L
            if (next != 0xFF) allOnes = false
            value = (value shl 8) or next.toLong()
        }
        return if (allOnes) -1L else value
    }

    private fun readEbmlUintRaf(raf: RandomAccessFile, size: Long): Long {
        var value = 0L
        val count = size.coerceAtMost(8L).toInt()
        for (i in 0 until count) {
            val b = raf.read()
            if (b < 0) break
            value = (value shl 8) or b.toLong()
        }
        if (size > count) raf.seek(raf.filePointer + (size - count))
        return value
    }

    private fun readEbmlStringRaf(raf: RandomAccessFile, size: Long): String {
        val count = size.coerceAtMost(4096L).toInt().coerceAtLeast(0)
        val buf = ByteArray(count)
        raf.readFully(buf)
        if (size > count) raf.seek(raf.filePointer + (size - count))
        return String(buf, StandardCharsets.UTF_8).trimEnd('\u0000')
    }

    private fun parseMkvSubtitleTracks(file: File): List<EmbeddedSubtitleTrack> {
        if (!isEbmlFile(file)) return emptyList()
        RandomAccessFile(file, "r").use { raf ->
            val fileLen = raf.length()
            var segmentDataStart = -1L
            var segmentEnd = fileLen
            while (raf.filePointer < fileLen) {
                val id = readEbmlIdRaf(raf)
                if (id < 0) break
                val size = readEbmlSizeRaf(raf)
                if (size == -2L) break
                val dataStart = raf.filePointer
                if (id == 0x18538067L) {
                    segmentDataStart = dataStart
                    segmentEnd = if (size >= 0) minOf(fileLen, dataStart + size) else fileLen
                    break
                }
                if (size < 0) break
                raf.seek(minOf(fileLen, dataStart + size))
            }
            if (segmentDataStart < 0) return emptyList()

            var tracksOffset = -1L
            raf.seek(segmentDataStart)
            while (raf.filePointer < segmentEnd) {
                val id = readEbmlIdRaf(raf)
                if (id < 0) break
                val size = readEbmlSizeRaf(raf)
                if (size == -2L) break
                val dataStart = raf.filePointer
                when (id) {
                    0x1654AE6BL -> {
                        val tracksEnd = if (size >= 0) minOf(segmentEnd, dataStart + size) else segmentEnd
                        return parseMkvTracksElement(raf, tracksEnd)
                    }
                    0x114D9B74L -> {
                        if (size > 0) {
                            val seekHeadEnd = minOf(segmentEnd, dataStart + size)
                            val found = parseMkvSeekHeadForTracks(raf, seekHeadEnd)
                            if (found >= 0) tracksOffset = segmentDataStart + found
                            raf.seek(seekHeadEnd)
                        }
                    }
                    0x1F43B675L -> {
                        if (tracksOffset >= 0 && tracksOffset < fileLen) {
                            raf.seek(tracksOffset)
                            val tid = readEbmlIdRaf(raf)
                            val tsize = readEbmlSizeRaf(raf)
                            if (tid == 0x1654AE6BL && tsize > 0) {
                                return parseMkvTracksElement(raf, minOf(fileLen, raf.filePointer + tsize))
                            }
                        }
                        break
                    }
                    else -> {
                        if (size < 0) break
                        raf.seek(minOf(segmentEnd, dataStart + size))
                    }
                }
            }
        }
        return emptyList()
    }

    private fun parseMkvSeekHeadForTracks(raf: RandomAccessFile, endPos: Long): Long {
        while (raf.filePointer < endPos) {
            val id = readEbmlIdRaf(raf)
            if (id < 0) break
            val size = readEbmlSizeRaf(raf)
            if (size < 0) break
            val dataStart = raf.filePointer
            val elemEnd = minOf(endPos, dataStart + size)
            if (id == 0x4DBBL) {
                var seekId = -1L
                var seekPos = -1L
                while (raf.filePointer < elemEnd) {
                    val cid = readEbmlIdRaf(raf)
                    if (cid < 0) break
                    val csize = readEbmlSizeRaf(raf)
                    if (csize < 0) break
                    val cStart = raf.filePointer
                    when (cid) {
                        0x53ABL -> seekId = readEbmlUintRaf(raf, csize)
                        0x53ACL -> seekPos = readEbmlUintRaf(raf, csize)
                        else -> raf.seek(minOf(elemEnd, cStart + csize))
                    }
                }
                if (seekId == 0x1654AE6BL && seekPos >= 0) return seekPos
            }
            raf.seek(elemEnd)
        }
        return -1L
    }

    private fun parseMkvTracksElement(raf: RandomAccessFile, tracksEnd: Long): List<EmbeddedSubtitleTrack> {
        val result = ArrayList<EmbeddedSubtitleTrack>()
        while (raf.filePointer < tracksEnd) {
            val id = readEbmlIdRaf(raf)
            if (id < 0) break
            val size = readEbmlSizeRaf(raf)
            if (size < 0) break
            val dataStart = raf.filePointer
            val elemEnd = minOf(tracksEnd, dataStart + size)
            if (id == 0xAEL) {
                var trackNumber = -1
                var trackType = -1
                var codecId = ""
                var language = ""
                var name = ""
                var compAlgo = -1
                var compSettings: ByteArray? = null
                while (raf.filePointer < elemEnd) {
                    val cid = readEbmlIdRaf(raf)
                    if (cid < 0) break
                    val csize = readEbmlSizeRaf(raf)
                    if (csize < 0) break
                    val cStart = raf.filePointer
                    val cEnd = minOf(elemEnd, cStart + csize)
                    when (cid) {
                        0xD7L -> trackNumber = readEbmlUintRaf(raf, csize).toInt()
                        0x83L -> trackType = readEbmlUintRaf(raf, csize).toInt()
                        0x86L -> codecId = readEbmlStringRaf(raf, csize)
                        0x22B59CL -> if (language.isBlank()) {
                            val lang = readEbmlStringRaf(raf, csize)
                            if (lang != "und") language = lang
                        } else raf.seek(cEnd)
                        0x22B59DL -> {
                            val lang = readEbmlStringRaf(raf, csize)
                            if (lang.isNotBlank() && lang != "und") language = lang
                        }
                        0x536EL -> name = readEbmlStringRaf(raf, csize)
                        0x6D80L -> {
                            val comp = parseMkvContentEncodings(raf, cEnd)
                            compAlgo = comp.first
                            compSettings = comp.second
                        }
                        else -> raf.seek(cEnd)
                    }
                    raf.seek(cEnd)
                }
                if (trackType == 17 && trackNumber > 0) {
                    val mappedCodec = mapMkvSubtitleCodec(codecId)
                    result.add(
                        buildEmbeddedSubtitleTrack(
                            streamIndex = trackNumber,
                            codec = mappedCodec,
                            language = language,
                            title = name,
                            containerTrackNumber = trackNumber,
                            compressionAlgo = compAlgo,
                            compressionSettings = compSettings
                        )
                    )
                }
            }
            raf.seek(elemEnd)
        }
        return result
    }

    private fun parseMkvContentEncodings(raf: RandomAccessFile, endPos: Long): Pair<Int, ByteArray?> {
        var algo = -1
        var settings: ByteArray? = null
        while (raf.filePointer < endPos) {
            val id = readEbmlIdRaf(raf)
            if (id < 0) break
            val size = readEbmlSizeRaf(raf)
            if (size < 0) break
            val elemEnd = minOf(endPos, raf.filePointer + size)
            if (id == 0x6240L) {
                while (raf.filePointer < elemEnd) {
                    val cid = readEbmlIdRaf(raf)
                    if (cid < 0) break
                    val csize = readEbmlSizeRaf(raf)
                    if (csize < 0) break
                    val cEnd = minOf(elemEnd, raf.filePointer + csize)
                    if (cid == 0x5034L) {
                        algo = 0
                        while (raf.filePointer < cEnd) {
                            val pid = readEbmlIdRaf(raf)
                            if (pid < 0) break
                            val psize = readEbmlSizeRaf(raf)
                            if (psize < 0) break
                            val pEnd = minOf(cEnd, raf.filePointer + psize)
                            when (pid) {
                                0x4254L -> algo = readEbmlUintRaf(raf, psize).toInt()
                                0x4255L -> {
                                    val len = psize.coerceAtMost(4096L).toInt().coerceAtLeast(0)
                                    val buf = ByteArray(len)
                                    raf.readFully(buf)
                                    settings = buf
                                }
                            }
                            raf.seek(pEnd)
                        }
                    }
                    raf.seek(cEnd)
                }
            }
            raf.seek(elemEnd)
        }
        return Pair(algo, settings)
    }

    private fun mapMkvSubtitleCodec(codecId: String): String {
        val upper = codecId.uppercase(Locale.US)
        return when {
            upper.contains("S_TEXT/UTF8") || upper.contains("S_TEXT/ASCII") -> "subrip"
            upper.contains("S_TEXT/ASS") -> "ass"
            upper.contains("S_TEXT/SSA") -> "ssa"
            upper.contains("S_TEXT/WEBVTT") || upper.contains("D_WEBVTT") -> "webvtt"
            upper.contains("PGS") -> "hdmv_pgs_subtitle"
            upper.contains("VOBSUB") -> "dvd_subtitle"
            else -> codecId.lowercase(Locale.US).ifBlank { "unknown" }
        }
    }

    private fun readEbmlIdStream(input: BufferedInputStream): Long {
        val b0 = input.read()
        if (b0 < 0) return -1L
        var mask = 0x80
        var len = 1
        while (len <= 4 && (b0 and mask) == 0) {
            mask = mask shr 1
            len++
        }
        if (len > 4) return -1L
        var value = b0.toLong()
        for (i in 1 until len) {
            val next = input.read()
            if (next < 0) return -1L
            value = (value shl 8) or next.toLong()
        }
        return value
    }

    private fun readEbmlSizeStream(input: BufferedInputStream): Long {
        val b0 = input.read()
        if (b0 < 0) return -2L
        var mask = 0x80
        var len = 1
        while (len <= 8 && (b0 and mask) == 0) {
            mask = mask shr 1
            len++
        }
        if (len > 8) return -2L
        var value = (b0 and (mask - 1)).toLong()
        var allOnes = (b0 and (mask - 1)) == (mask - 1)
        for (i in 1 until len) {
            val next = input.read()
            if (next < 0) return -2L
            if (next != 0xFF) allOnes = false
            value = (value shl 8) or next.toLong()
        }
        return if (allOnes) -1L else value
    }

    private fun skipFullyStream(input: BufferedInputStream, bytesToSkip: Long) {
        var remaining = bytesToSkip
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                if (input.read() < 0) break
                remaining--
            }
        }
    }

    private fun readFullyStream(input: BufferedInputStream, length: Int): ByteArray {
        val buf = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val n = input.read(buf, offset, length - offset)
            if (n < 0) break
            offset += n
        }
        return if (offset == length) buf else buf.copyOf(offset)
    }

    private fun readUintStream(input: BufferedInputStream, size: Long): Long {
        val buf = readFullyStream(input, size.coerceAtMost(8L).toInt().coerceAtLeast(0))
        if (size > 8L) skipFullyStream(input, size - 8L)
        var value = 0L
        for (b in buf) value = (value shl 8) or (b.toInt() and 0xFF).toLong()
        return value
    }

    private fun extractMkvSubtitleCues(file: File, track: EmbeddedSubtitleTrack): List<Triple<Long, Long, String>> {
        val targetTrack = track.containerTrackNumber
        if (targetTrack <= 0) return emptyList()
        val cues = ArrayList<Triple<Long, Long, String>>()
        var timestampScaleNs = 1_000_000L
        var currentClusterTs = 0L

        BufferedInputStream(FileInputStream(file), 512 * 1024).use { input ->
            // Skip EBML header and enter Segment
            while (true) {
                val id = readEbmlIdStream(input)
                if (id < 0) return cues
                val size = readEbmlSizeStream(input)
                if (size == -2L) return cues
                if (id == 0x18538067L) break
                if (size < 0) return cues
                skipFullyStream(input, size)
            }

            while (true) {
                val id = readEbmlIdStream(input)
                if (id < 0) break
                val size = readEbmlSizeStream(input)
                if (size == -2L) break
                when (id) {
                    0x1549A966L -> {
                        if (size > 0) {
                            val infoBytes = readFullyStream(input, size.coerceAtMost(262_144L).toInt())
                            if (size > infoBytes.size) skipFullyStream(input, size - infoBytes.size)
                            timestampScaleNs = parseMkvTimestampScale(infoBytes)
                        }
                    }
                    0x1F43B675L -> {
                        currentClusterTs = 0L
                        if (size < 0) {
                            // Unknown-size cluster: elements follow at same stream level
                            continue
                        }
                        parseMkvClusterStream(input, size, targetTrack, track, timestampScaleNs, cues)
                    }
                    0xE7L -> if (size > 0) currentClusterTs = readUintStream(input, size)
                    0xA0L -> if (size > 0) {
                        val groupBytes = readFullyStream(input, size.coerceAtMost(512 * 1024).toInt())
                        if (size > groupBytes.size) skipFullyStream(input, size - groupBytes.size)
                        parseMkvBlockGroupBytes(groupBytes, currentClusterTs, targetTrack, track, timestampScaleNs, cues)
                    }
                    0xA3L -> if (size > 0) {
                        if (size <= 256 * 1024L) {
                            val blockBytes = readFullyStream(input, size.toInt())
                            parseMkvBlockBytes(blockBytes, -1L, currentClusterTs, targetTrack, track, timestampScaleNs, cues)
                        } else {
                            skipFullyStream(input, size)
                        }
                    }
                    else -> {
                        if (size < 0) continue
                        skipFullyStream(input, size)
                    }
                }
            }
        }
        return cues
    }

    private fun parseMkvClusterStream(
        input: BufferedInputStream,
        clusterSize: Long,
        targetTrack: Int,
        track: EmbeddedSubtitleTrack,
        timestampScaleNs: Long,
        cues: MutableList<Triple<Long, Long, String>>
    ) {
        var remaining = clusterSize
        var clusterTs = 0L
        while (remaining > 0L) {
            val idStart = readEbmlIdWithCount(input)
            if (idStart.first < 0) break
            remaining -= idStart.second
            val sizeStart = readEbmlSizeWithCount(input)
            if (sizeStart.first == -2L) break
            remaining -= sizeStart.second
            val elemSize = sizeStart.first
            if (elemSize < 0) break
            when (idStart.first) {
                0xE7L -> clusterTs = readUintStream(input, elemSize)
                0xA0L -> {
                    if (elemSize <= 512 * 1024L) {
                        val groupBytes = readFullyStream(input, elemSize.toInt())
                        parseMkvBlockGroupBytes(groupBytes, clusterTs, targetTrack, track, timestampScaleNs, cues)
                    } else {
                        skipFullyStream(input, elemSize)
                    }
                }
                0xA3L -> {
                    if (elemSize <= 256 * 1024L) {
                        val blockBytes = readFullyStream(input, elemSize.toInt())
                        parseMkvBlockBytes(blockBytes, -1L, clusterTs, targetTrack, track, timestampScaleNs, cues)
                    } else {
                        skipFullyStream(input, elemSize)
                    }
                }
                else -> skipFullyStream(input, elemSize)
            }
            remaining -= elemSize
        }
    }

    private fun readEbmlIdWithCount(input: BufferedInputStream): Pair<Long, Long> {
        val b0 = input.read()
        if (b0 < 0) return Pair(-1L, 0L)
        var mask = 0x80
        var len = 1
        while (len <= 4 && (b0 and mask) == 0) {
            mask = mask shr 1
            len++
        }
        if (len > 4) return Pair(-1L, 1L)
        var value = b0.toLong()
        for (i in 1 until len) {
            val next = input.read()
            if (next < 0) return Pair(-1L, i.toLong())
            value = (value shl 8) or next.toLong()
        }
        return Pair(value, len.toLong())
    }

    private fun readEbmlSizeWithCount(input: BufferedInputStream): Pair<Long, Long> {
        val b0 = input.read()
        if (b0 < 0) return Pair(-2L, 0L)
        var mask = 0x80
        var len = 1
        while (len <= 8 && (b0 and mask) == 0) {
            mask = mask shr 1
            len++
        }
        if (len > 8) return Pair(-2L, 1L)
        var value = (b0 and (mask - 1)).toLong()
        var allOnes = (b0 and (mask - 1)) == (mask - 1)
        for (i in 1 until len) {
            val next = input.read()
            if (next < 0) return Pair(-2L, i.toLong())
            if (next != 0xFF) allOnes = false
            value = (value shl 8) or next.toLong()
        }
        return Pair(if (allOnes) -1L else value, len.toLong())
    }

    private fun parseMkvTimestampScale(bytes: ByteArray): Long {
        var pos = 0
        while (pos < bytes.size) {
            val (id, idLen) = readVintFromBytes(bytes, pos, keepMarker = true)
            if (id < 0) break
            pos += idLen
            val (size, sizeLen) = readVintFromBytes(bytes, pos, keepMarker = false)
            if (size < 0) break
            pos += sizeLen
            if (pos + size > bytes.size) break
            if (id == 0x2AD7B1L) {
                var v = 0L
                for (i in 0 until size.toInt()) v = (v shl 8) or (bytes[pos + i].toInt() and 0xFF).toLong()
                if (v > 0L) return v
            }
            pos += size.toInt()
        }
        return 1_000_000L
    }

    private fun parseMkvBlockGroupBytes(
        bytes: ByteArray,
        clusterTs: Long,
        targetTrack: Int,
        track: EmbeddedSubtitleTrack,
        timestampScaleNs: Long,
        cues: MutableList<Triple<Long, Long, String>>
    ) {
        var pos = 0
        var blockData: ByteArray? = null
        var duration = -1L
        while (pos < bytes.size) {
            val (id, idLen) = readVintFromBytes(bytes, pos, keepMarker = true)
            if (id < 0) break
            pos += idLen
            val (size, sizeLen) = readVintFromBytes(bytes, pos, keepMarker = false)
            if (size < 0) break
            pos += sizeLen
            val s = size.toInt()
            if (pos + s > bytes.size) break
            when (id) {
                0xA1L -> blockData = bytes.copyOfRange(pos, pos + s)
                0x9BL -> {
                    var v = 0L
                    for (i in 0 until s) v = (v shl 8) or (bytes[pos + i].toInt() and 0xFF).toLong()
                    duration = v
                }
            }
            pos += s
        }
        if (blockData != null) {
            parseMkvBlockBytes(blockData, duration, clusterTs, targetTrack, track, timestampScaleNs, cues)
        }
    }

    private fun parseMkvBlockBytes(
        block: ByteArray,
        durationUnits: Long,
        clusterTs: Long,
        targetTrack: Int,
        track: EmbeddedSubtitleTrack,
        timestampScaleNs: Long,
        cues: MutableList<Triple<Long, Long, String>>
    ) {
        if (block.size < 4) return
        val (trackNum, trackLen) = readVintFromBytes(block, 0, keepMarker = false)
        if (trackNum.toInt() != targetTrack) return
        val headerEnd = trackLen + 3
        if (headerEnd >= block.size) return
        val relTs = (((block[trackLen].toInt() and 0xFF) shl 8) or (block[trackLen + 1].toInt() and 0xFF)).toShort().toLong()
        val rawPayload = block.copyOfRange(headerEnd, block.size)
        val payload = decodeMkvPayload(rawPayload, track.compressionAlgo, track.compressionSettings) ?: return
        val rawText = String(payload, StandardCharsets.UTF_8).trim()
        if (rawText.isEmpty()) return
        val cleaned = cleanSubtitleCueText(rawText, track.codecName)
        if (cleaned.isEmpty()) return
        val startMs = ((clusterTs + relTs) * timestampScaleNs) / 1_000_000L
        val durMs = if (durationUnits > 0L) (durationUnits * timestampScaleNs) / 1_000_000L else 3000L
        if (startMs >= 0L) {
            cues.add(Triple(startMs, startMs + durMs.coerceAtLeast(250L), cleaned))
        }
    }

    private fun decodeMkvPayload(payload: ByteArray, algo: Int, settings: ByteArray?): ByteArray? {
        return when (algo) {
            0 -> try {
                val inflater = Inflater()
                inflater.setInput(payload)
                val out = ByteArrayOutputStream()
                val buf = ByteArray(4096)
                while (!inflater.finished()) {
                    val n = inflater.inflate(buf)
                    if (n == 0) {
                        if (inflater.needsInput() || inflater.needsDictionary()) break
                    } else {
                        out.write(buf, 0, n)
                    }
                }
                inflater.end()
                out.toByteArray()
            } catch (_: Exception) {
                payload
            }
            3 -> if (settings != null && settings.isNotEmpty()) settings + payload else payload
            else -> payload
        }
    }

    private fun readVintFromBytes(bytes: ByteArray, offset: Int, keepMarker: Boolean): Pair<Long, Int> {
        if (offset >= bytes.size) return Pair(-1L, 0)
        val b0 = bytes[offset].toInt() and 0xFF
        var mask = 0x80
        var len = 1
        while (len <= 8 && (b0 and mask) == 0) {
            mask = mask shr 1
            len++
        }
        if (len > 8 || offset + len > bytes.size) return Pair(-1L, 0)
        var value = (if (keepMarker) b0 else (b0 and (mask - 1))).toLong()
        for (i in 1 until len) {
            value = (value shl 8) or (bytes[offset + i].toInt() and 0xFF).toLong()
        }
        return Pair(value, len)
    }

    private fun parseMp4SubtitleTracks(file: File): List<EmbeddedSubtitleTrack> {
        val result = ArrayList<EmbeddedSubtitleTrack>()
        RandomAccessFile(file, "r").use { raf ->
            val moov = findMp4Box(raf, 0L, raf.length(), "moov") ?: return emptyList()
            var pos = moov.first
            val moovEnd = moov.second
            while (pos + 8L <= moovEnd) {
                val box = readMp4BoxHeader(raf, pos, moovEnd) ?: break
                if (box.type == "trak") {
                    parseMp4TrakForSubtitle(raf, box.dataStart, box.end)?.let { result.add(it) }
                }
                pos = box.end
            }
        }
        return result
    }

    private data class Mp4Box(val type: String, val dataStart: Long, val end: Long)

    private fun readMp4BoxHeader(raf: RandomAccessFile, pos: Long, limit: Long): Mp4Box? {
        if (pos + 8L > limit) return null
        raf.seek(pos)
        val size32 = raf.readInt().toLong() and 0xFFFFFFFFL
        val typeBytes = ByteArray(4)
        raf.readFully(typeBytes)
        val type = String(typeBytes, StandardCharsets.ISO_8859_1)
        val headerSize: Long
        val boxSize: Long
        when (size32) {
            0L -> {
                headerSize = 8L
                boxSize = limit - pos
            }
            1L -> {
                if (pos + 16L > limit) return null
                headerSize = 16L
                boxSize = raf.readLong()
            }
            else -> {
                headerSize = 8L
                boxSize = size32
            }
        }
        if (boxSize < headerSize || pos + boxSize > limit) return null
        return Mp4Box(type, pos + headerSize, pos + boxSize)
    }

    private fun findMp4Box(raf: RandomAccessFile, start: Long, end: Long, targetType: String): Pair<Long, Long>? {
        var pos = start
        while (pos + 8L <= end) {
            val box = readMp4BoxHeader(raf, pos, end) ?: break
            if (box.type == targetType) return Pair(box.dataStart, box.end)
            pos = box.end
        }
        return null
    }

    private fun parseMp4TrakForSubtitle(raf: RandomAccessFile, trakStart: Long, trakEnd: Long): EmbeddedSubtitleTrack? {
        val tkhd = findMp4Box(raf, trakStart, trakEnd, "tkhd") ?: return null
        raf.seek(tkhd.first)
        val tkhdVersion = raf.read()
        raf.skipBytes(3)
        if (tkhdVersion == 1) raf.skipBytes(16) else raf.skipBytes(8)
        val trackId = raf.readInt()
        if (trackId <= 0) return null

        val mdia = findMp4Box(raf, trakStart, trakEnd, "mdia") ?: return null
        val hdlr = findMp4Box(raf, mdia.first, mdia.second, "hdlr") ?: return null
        raf.seek(hdlr.first + 8L)
        val hTypeBytes = ByteArray(4)
        raf.readFully(hTypeBytes)
        val handlerType = String(hTypeBytes, StandardCharsets.ISO_8859_1)
        if (handlerType != "sbtl" && handlerType != "text" && handlerType != "subt") return null

        var title = ""
        val namePos = hdlr.first + 24L
        if (namePos < hdlr.second) {
            raf.seek(namePos)
            val nameLen = (hdlr.second - namePos).coerceAtMost(256L).toInt()
            val nameBuf = ByteArray(nameLen)
            raf.readFully(nameBuf)
            val rawName = String(nameBuf, StandardCharsets.UTF_8).trimEnd('\u0000').trim()
            if (rawName.isNotBlank() && !rawName.equals("SubtitleHandler", ignoreCase = true) && !rawName.equals("GPAC Streaming Text Handler", ignoreCase = true)) {
                title = rawName
            }
        }

        var language = ""
        val mdhd = findMp4Box(raf, mdia.first, mdia.second, "mdhd")
        if (mdhd != null) {
            raf.seek(mdhd.first)
            val v = raf.read()
            raf.skipBytes(3)
            if (v == 1) raf.skipBytes(28) else raf.skipBytes(16)
            val langBits = raf.readUnsignedShort()
            val c1 = ((langBits shr 10) and 0x1F) + 0x60
            val c2 = ((langBits shr 5) and 0x1F) + 0x60
            val c3 = (langBits and 0x1F) + 0x60
            if (c1 in 'a'.code..'z'.code && c2 in 'a'.code..'z'.code && c3 in 'a'.code..'z'.code) {
                val decoded = "${c1.toChar()}${c2.toChar()}${c3.toChar()}"
                if (decoded != "und") language = decoded
            }
        }

        var codec = "mov_text"
        val minf = findMp4Box(raf, mdia.first, mdia.second, "minf")
        val stbl = minf?.let { findMp4Box(raf, it.first, it.second, "stbl") }
        val stsd = stbl?.let { findMp4Box(raf, it.first, it.second, "stsd") }
        if (stsd != null && stsd.second - stsd.first >= 16L) {
            raf.seek(stsd.first + 12L)
            val fmtBytes = ByteArray(4)
            raf.readFully(fmtBytes)
            val fmt = String(fmtBytes, StandardCharsets.ISO_8859_1).lowercase(Locale.US)
            codec = when (fmt) {
                "tx3g", "text" -> "mov_text"
                "wvtt" -> "webvtt"
                "stpp" -> "ttml"
                "c608" -> "eia_608"
                else -> fmt
            }
        }

        return buildEmbeddedSubtitleTrack(
            streamIndex = trackId,
            codec = codec,
            language = language,
            title = title,
            containerTrackNumber = trackId
        )
    }

    private fun extractMp4SubtitleCues(file: File, track: EmbeddedSubtitleTrack): List<Triple<Long, Long, String>> {
        val targetId = track.containerTrackNumber
        if (targetId <= 0) return emptyList()
        val cues = ArrayList<Triple<Long, Long, String>>()
        RandomAccessFile(file, "r").use { raf ->
            val moov = findMp4Box(raf, 0L, raf.length(), "moov") ?: return cues
            var pos = moov.first
            while (pos + 8L <= moov.second) {
                val box = readMp4BoxHeader(raf, pos, moov.second) ?: break
                if (box.type == "trak") {
                    val tkhd = findMp4Box(raf, box.dataStart, box.end, "tkhd")
                    if (tkhd != null) {
                        raf.seek(tkhd.first)
                        val v = raf.read()
                        raf.skipBytes(3)
                        if (v == 1) raf.skipBytes(16) else raf.skipBytes(8)
                        if (raf.readInt() == targetId) {
                            extractMp4TrakSamples(raf, box.dataStart, box.end, track.codecName, cues)
                            break
                        }
                    }
                }
                pos = box.end
            }
        }
        return cues
    }

    private fun extractMp4TrakSamples(
        raf: RandomAccessFile,
        trakStart: Long,
        trakEnd: Long,
        codecName: String,
        cues: MutableList<Triple<Long, Long, String>>
    ) {
        val mdia = findMp4Box(raf, trakStart, trakEnd, "mdia") ?: return
        val mdhd = findMp4Box(raf, mdia.first, mdia.second, "mdhd") ?: return
        raf.seek(mdhd.first)
        val mdhdV = raf.read()
        raf.skipBytes(3)
        if (mdhdV == 1) raf.skipBytes(16) else raf.skipBytes(8)
        val timescale = (raf.readInt().toLong() and 0xFFFFFFFFL).coerceAtLeast(1L)

        val minf = findMp4Box(raf, mdia.first, mdia.second, "minf") ?: return
        val stbl = findMp4Box(raf, minf.first, minf.second, "stbl") ?: return

        val stts = findMp4Box(raf, stbl.first, stbl.second, "stts") ?: return
        val stsc = findMp4Box(raf, stbl.first, stbl.second, "stsc") ?: return
        val stsz = findMp4Box(raf, stbl.first, stbl.second, "stsz") ?: return
        val stco = findMp4Box(raf, stbl.first, stbl.second, "stco")
        val co64 = if (stco == null) findMp4Box(raf, stbl.first, stbl.second, "co64") else null
        if (stco == null && co64 == null) return

        // Parse stts (sample durations)
        raf.seek(stts.first + 4L)
        val sttsCount = raf.readInt()
        val durations = ArrayList<Long>()
        for (i in 0 until sttsCount) {
            val count = raf.readInt()
            val delta = raf.readInt().toLong() and 0xFFFFFFFFL
            for (k in 0 until count) durations.add(delta)
        }

        // Parse stsz (sample sizes)
        raf.seek(stsz.first + 4L)
        val defaultSampleSize = raf.readInt()
        val sampleCount = raf.readInt()
        val sampleSizes = IntArray(sampleCount)
        if (defaultSampleSize > 0) {
            sampleSizes.fill(defaultSampleSize)
        } else {
            for (i in 0 until sampleCount) sampleSizes[i] = raf.readInt()
        }

        // Parse stco / co64 (chunk offsets)
        val chunkOffsets: LongArray
        if (stco != null) {
            raf.seek(stco.first + 4L)
            val count = raf.readInt()
            chunkOffsets = LongArray(count) { raf.readInt().toLong() and 0xFFFFFFFFL }
        } else {
            raf.seek(co64!!.first + 4L)
            val count = raf.readInt()
            chunkOffsets = LongArray(count) { raf.readLong() }
        }

        // Parse stsc (sample-to-chunk)
        raf.seek(stsc.first + 4L)
        val stscCount = raf.readInt()
        val firstChunk = IntArray(stscCount)
        val samplesPerChunk = IntArray(stscCount)
        for (i in 0 until stscCount) {
            firstChunk[i] = raf.readInt()
            samplesPerChunk[i] = raf.readInt()
            raf.skipBytes(4) // sample_description_index
        }

        var sampleIdx = 0
        var timeUnits = 0L
        for (c in chunkOffsets.indices) {
            val chunkNum1Based = c + 1
            var spc = 1
            for (k in firstChunk.indices) {
                if (firstChunk[k] <= chunkNum1Based) spc = samplesPerChunk[k] else break
            }
            var offset = chunkOffsets[c]
            for (s in 0 until spc) {
                if (sampleIdx >= sampleCount) return
                val sz = sampleSizes[sampleIdx]
                val dur = if (sampleIdx < durations.size) durations[sampleIdx] else timescale * 2L
                if (sz in 2..262_144 && offset >= 0L && offset + sz <= raf.length()) {
                    raf.seek(offset)
                    val data = ByteArray(sz)
                    raf.readFully(data)
                    val text = decodeMp4SubtitleSample(data, codecName)
                    if (text.isNotEmpty()) {
                        val startMs = (timeUnits * 1000L) / timescale
                        val endMs = ((timeUnits + dur) * 1000L) / timescale
                        cues.add(Triple(startMs, endMs.coerceAtLeast(startMs + 250L), text))
                    }
                }
                offset += sz.toLong()
                timeUnits += dur
                sampleIdx++
            }
        }
    }

    private fun decodeMp4SubtitleSample(data: ByteArray, codecName: String): String {
        if (codecName == "webvtt" || codecName == "wvtt") {
            var pos = 0
            while (pos + 8 <= data.size) {
                val sz = ((data[pos].toInt() and 0xFF) shl 24) or
                    ((data[pos + 1].toInt() and 0xFF) shl 16) or
                    ((data[pos + 2].toInt() and 0xFF) shl 8) or
                    (data[pos + 3].toInt() and 0xFF)
                val boxType = String(data, pos + 4, 4, StandardCharsets.ISO_8859_1)
                if (sz < 8 || pos + sz > data.size) break
                if (boxType == "payl") {
                    return cleanSubtitleCueText(String(data, pos + 8, sz - 8, StandardCharsets.UTF_8), "webvtt")
                }
                pos += sz
            }
            return ""
        }
        val textLen = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
        if (textLen <= 0 || 2 + textLen > data.size) return ""
        return cleanSubtitleCueText(String(data, 2, textLen, StandardCharsets.UTF_8), codecName)
    }

    private fun cleanSubtitleCueText(rawText: String, codecName: String): String {
        var text = rawText.replace("\r\n", "\n").replace("\r", "\n")
        if (codecName == "ass" || codecName == "ssa") {
            var commaCount = 0
            var cutIdx = -1
            for (i in text.indices) {
                if (text[i] == ',') {
                    commaCount++
                    if (commaCount == 8) {
                        cutIdx = i + 1
                        break
                    }
                }
            }
            if (cutIdx in 1..text.length) text = text.substring(cutIdx)
            text = text
                .replace("\\N", "\n")
                .replace("\\n", "\n")
                .replace("\\h", " ")
                .replace(Regex("\\{[^}]*\\}"), "")
        }
        return text.trim()
    }

    private fun formatVttTimestamp(ms: Long): String {
        val total = ms.coerceAtLeast(0L)
        val hours = total / 3_600_000L
        val minutes = (total % 3_600_000L) / 60_000L
        val seconds = (total % 60_000L) / 1000L
        val millis = total % 1000L
        return String.format(Locale.US, "%02d:%02d:%02d.%03d", hours, minutes, seconds, millis)
    }

    private fun mediaPlayerPage(file: File, segments: List<String>): Response {
        val streamUrl = buildPathUrl(segments, false) + "?stream=1"
        val compatibilityUrl = buildPathUrl(segments, false) + "?compat_play=1"
        val mime = mediaMimeType(file)
        val isVideo = mime.startsWith("video/")
        val mediaTag = if (isVideo) "video" else "audio"
        val subtitleFiles = if (isVideo) findAvailableSubtitleFiles(file) else emptyList()
        val embeddedTracks = if (isVideo) findEmbeddedSubtitleTracks(file) else emptyList()
        val externalTrackHtml = subtitleFiles.map { subtitleFile ->
            val subtitleUrl = buildPathUrl(segments.dropLast(1) + subtitleFile.name, false) + "?subtitle=1"
            """<track data-track-kind="external" kind="subtitles" srclang="und" label="${escapeHtml(subtitleFileLabel(subtitleFile))}" src="${escapeHtml(subtitleUrl)}">"""
        }.joinToString("\n")
        val embeddedTrackHtml = embeddedTracks.filter { it.isTextBased }.map { track ->
            val subtitleUrl = buildPathUrl(segments, false) + "?embedded_subtitle=${track.streamIndex}"
            val language = track.language.takeIf { it.matches(Regex("[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8})*")) } ?: "und"
            """<track data-track-kind="embedded" kind="subtitles" srclang="$language" label="${escapeHtml(track.label)}" src="${escapeHtml(subtitleUrl)}">"""
        }.joinToString("\n")
        val allTrackHtml = listOf(externalTrackHtml, embeddedTrackHtml).filter { it.isNotBlank() }.joinToString("\n")
        val externalOptions = subtitleFiles.mapIndexed { index, subtitleFile ->
            """<option value="external:$index">${escapeHtml(subtitleFileLabel(subtitleFile))}</option>"""
        }.joinToString("\n")
        val supportedEmbeddedOptions = embeddedTracks.filter { it.isTextBased }.map { track ->
            """<option value="embedded:${track.streamIndex}">${escapeHtml(track.label)}</option>"""
        }.joinToString("\n")
        val unsupportedEmbeddedOptions = embeddedTracks.filterNot { it.isTextBased }.map { track ->
            """<option disabled> ${escapeHtml(track.label)} · image track not supported</option>"""
        }.joinToString("\n")
        val subtitleOptions = buildString {
            if (externalOptions.isNotBlank()) append("<optgroup label=\"External subtitle files\">$externalOptions</optgroup>")
            if (supportedEmbeddedOptions.isNotBlank() || unsupportedEmbeddedOptions.isNotBlank()) {
                append("<optgroup label=\"Embedded in video\">$supportedEmbeddedOptions$unsupportedEmbeddedOptions</optgroup>")
            }
        }
        val subtitleHelp = when {
            embeddedTracks.any { !it.isTextBased } && embeddedTracks.any { it.isTextBased } -> "Embedded text tracks can be extracted when selected. Image-based subtitle tracks are listed but cannot be displayed in the browser."
            embeddedTracks.any { !it.isTextBased } -> "This video contains image-based embedded subtitles. They cannot be converted to browser text captions; choose an external SRT/VTT file instead."
            embeddedTracks.any { it.isTextBased } -> "Embedded text subtitles are extracted by your phone when selected. External SRT/VTT files can also be selected."
            else -> "Choose an external SRT/VTT file, or use the file picker below. Supported embedded text tracks will appear here."
        }
        val subtitleControlHtml = if (isVideo) {
            """<section class="subtitle-panel"><div class="subtitle-control"><label for="subtitleChoice">SUBTITLES</label><select id="subtitleChoice" aria-label="Choose subtitles"><option value="off" selected>Off</option>$subtitleOptions</select></div><div class="subtitle-file-control"><label for="localSubtitleFile">OR CHOOSE A SUBTITLE FILE FROM THIS DEVICE</label><input id="localSubtitleFile" type="file" accept=".srt,.vtt,text/vtt,application/x-subrip"><p class="subtitle-help">You can choose any SRT or VTT file. Its filename does not need to match the video.</p></div><p class="subtitle-help">${escapeHtml(subtitleHelp)}</p><p class="subtitle-help" id="subtitleStatus" aria-live="polite"></p></section>"""
        } else {
            ""
        }
        val compatibilityPanelHtml = """<section class="compat-panel"><button id="compatPlaybackButton" type="button">TRY BROWSER-COMPATIBLE PLAYBACK</button><p class="subtitle-help" id="compatPlaybackStatus" aria-live="polite">If Chrome has no sound or cannot decode this file, use this option. Audio will be converted to MP3; video keeps its video stream and converts audio to AAC. The first conversion may take time and uses temporary phone storage.</p></section>"""
        val compatibilityScript = """<script>
(function(){
  var media=document.getElementById('mediaPlayer');
  var button=document.getElementById('compatPlaybackButton');
  var status=document.getElementById('compatPlaybackStatus');
  if(!media||!button)return;
  var started=false;
  function convertAndPlay(){
    if(started)return;
    started=true;
    var resumeAt=Number(media.currentTime||0);
    var wasPlaying=!media.paused;
    button.disabled=true;
    button.textContent='PREPARING COMPATIBLE MEDIA…';
    if(status)status.textContent='Converting on your Android phone. Keep FileTooFast running until the conversion finishes.';
    media.pause();
    media.src='$compatibilityUrl';
    media.load();
    media.addEventListener('loadedmetadata',function(){
      if(resumeAt>0&&Number.isFinite(media.duration)&&resumeAt<media.duration){try{media.currentTime=resumeAt;}catch(e){}}
      button.textContent='BROWSER-COMPATIBLE COPY READY';
      if(status)status.textContent='Ready. Press Play on the player to start the compatible copy.';
      if(wasPlaying){media.play().then(function(){if(status)status.textContent='Playing the browser-compatible copy.';}).catch(function(){if(status)status.textContent='Converted successfully. Press Play to begin.';});}
    },{once:true});
    media.addEventListener('error',function(){
      button.disabled=false;
      button.textContent='RETRY BROWSER-COMPATIBLE PLAYBACK';
      if(status)status.textContent='The browser-compatible copy could not be played. This video codec or file may need a full video conversion.';
      started=false;
    },{once:true});
  }
  button.addEventListener('click',convertAndPlay);
  media.addEventListener('error',function(){
    if(status)status.textContent='This browser could not decode the original media. Try the browser-compatible playback option below.';
  });
})();
</script>"""

        val subtitleScript = if (isVideo) {
            """<script>
(function(){
  var media=document.getElementById('mediaPlayer');
  var select=document.getElementById('subtitleChoice');
  var fileInput=document.getElementById('localSubtitleFile');
  var status=document.getElementById('subtitleStatus');
  if(!media||!select)return;
  var externalElements=Array.prototype.slice.call(media.querySelectorAll('track[data-track-kind="external"]'));
  var embeddedElements=Array.prototype.slice.call(media.querySelectorAll('track[data-track-kind="embedded"]'));
  var externalTracks=externalElements.map(function(element){return element.track;});
  var embeddedTracks=embeddedElements.map(function(element){return element.track;});
  var customTrack=null;
  var customUrl=null;
  embeddedElements.forEach(function(element){
    element.addEventListener('load',function(){if(status)status.textContent='Embedded subtitle track loaded.';});
    element.addEventListener('error',function(){if(status)status.textContent='Could not extract this embedded subtitle. This format may not be supported.';});
  });
  function disableAll(){
    externalTracks.forEach(function(track){try{track.mode='disabled';}catch(e){}});
    embeddedTracks.forEach(function(track){try{track.mode='disabled';}catch(e){}});
    if(customTrack){try{customTrack.track.mode='disabled';}catch(e){}}
  }
  function activate(value){
    disableAll();
    if(value.indexOf('external:')===0){var i=Number(value.split(':')[1]);if(externalTracks[i])externalTracks[i].mode='showing';}
    else if(value.indexOf('embedded:')===0){
      var targetId=value.split(':')[1];
      var j=embeddedElements.findIndex(function(element){var s=element.getAttribute('src')||'';return s.split('embedded_subtitle=')[1]===targetId;});
      if(status)status.textContent='Extracting the embedded subtitle on your phone. The first extraction may take a little time.';
      if(embeddedTracks[j])embeddedTracks[j].mode='showing';
    }
    else if(value==='custom'&&customTrack){customTrack.track.mode='showing';}
  }
  select.addEventListener('change',function(){activate(select.value);});
  if(fileInput){fileInput.addEventListener('change',function(){
    var file=fileInput.files&&fileInput.files[0];if(!file)return;
    var lower=file.name.toLowerCase();
    if(!lower.endsWith('.srt')&&!lower.endsWith('.vtt')){alert('Please choose an .srt or .vtt subtitle file.');fileInput.value='';return;}
    var reader=new FileReader();
    reader.onload=function(){
      try{
        var text=String(reader.result||'').replace(String.fromCharCode(65279),'').replace(/\r\n?/g,'\n');
        if(lower.endsWith('.srt')){
          text=text.replace(/(^|\n)(\s*\d{2}:\d{2}:\d{2}),(\d{3})(\s+-->\s+)(\d{2}:\d{2}:\d{2}),(\d{3})/g,function(all,prefix,h1,m1,arrow,h2,m2){return prefix+h1+'.'+m1+arrow+h2+'.'+m2;});
          text='WEBVTT\n\n'+text;
        }else if(!/^WEBVTT/m.test(text.trimStart())){text='WEBVTT\n\n'+text;}
        var blob=new Blob([text],{type:'text/vtt;charset=utf-8'});
        var newUrl=URL.createObjectURL(blob);
        if(customTrack){customTrack.remove();customTrack=null;}
        var track=document.createElement('track');track.kind='subtitles';track.label=file.name;track.srclang='und';track.src=newUrl;customTrack=track;
        track.addEventListener('load',function(){
          if(customUrl)URL.revokeObjectURL(customUrl);
          customUrl=newUrl;customTrack=track;
          var previous=select.querySelector('option[value="custom"]');if(previous)previous.remove();
          var option=document.createElement('option');option.value='custom';option.textContent='This device: '+file.name;select.appendChild(option);
          select.value='custom';activate('custom');
        },{once:true});
        track.addEventListener('error',function(){URL.revokeObjectURL(newUrl);alert('The selected subtitle could not be loaded.');},{once:true});
        media.appendChild(track);
      }catch(e){alert('Could not load this subtitle file.');}
    };
    reader.onerror=function(){alert('Could not read this subtitle file.');};
    reader.readAsText(file);
  });}
  media.addEventListener('loadedmetadata',function(){if(select.value&&select.value!=='off'){activate(select.value);}});
  if(externalTracks.length){select.value='external:0';activate('external:0');}
  else if(embeddedTracks.length){select.value='embedded:'+embeddedElements[0].getAttribute('src').split('embedded_subtitle=')[1];activate(select.value);}
  else{activate('off');}
})();
</script>"""
        } else {
            ""
        }
        val html = """<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><meta name="color-scheme" content="dark"><title>${escapeHtml(file.name)} · FileTooFast</title><style>*{box-sizing:border-box}body{margin:0;min-height:100vh;background:#000;color:#f4f8f5;font-family:system-ui,-apple-system,Segoe UI,sans-serif;padding:24px;display:grid;place-items:center}main{width:min(100%,900px);background:#101210;border:1px solid #29312c;border-radius:20px;padding:20px}a{color:#00e676;text-decoration:none;font-weight:700}.name{overflow-wrap:anywhere;margin:16px 0;color:#dce5df}video,audio{width:100%;max-height:75vh;border-radius:12px;background:#050605}audio{margin:22px 0}video::cue{background:rgba(0,0,0,.78);color:#fff;font-size:1.05em}.compat-panel{margin-top:16px;padding:14px;border:1px solid #26332b;border-radius:14px;background:#0a0d0b}.compat-panel button{border:1px solid #00e676;background:#07150d;color:#00e676;border-radius:10px;padding:11px 14px;font-weight:800;letter-spacing:.04em;cursor:pointer}.compat-panel button:disabled{opacity:.65;cursor:wait}.subtitle-panel{margin-top:16px;padding:16px;border:1px solid #26332b;border-radius:14px;background:#0a0d0b}.subtitle-control{display:flex;align-items:center;gap:12px;flex-wrap:wrap;margin-bottom:16px}.subtitle-control label,.subtitle-file-control label{color:#91a096;font-size:11px;font-weight:800;letter-spacing:.1em}.subtitle-control select{min-width:220px;max-width:100%;padding:10px 12px;border-radius:10px;border:1px solid #344139;background:#080a08;color:#f4f8f5;font-size:14px}.subtitle-file-control input{display:block;width:100%;margin-top:9px;color:#cbd5ce;font-size:13px}.subtitle-help{color:#77827a;font-size:12px;line-height:1.5;margin:8px 0 0}p{color:#91a096;font-size:13px}</style></head><body><main><a href="javascript:history.back()">← BACK TO FILES</a><div class="name">${escapeHtml(file.name)}</div><$mediaTag id="mediaPlayer" controls playsinline preload="metadata"><source src="$streamUrl" type="$mime">$allTrackHtml Your browser cannot play this media format.</$mediaTag>$subtitleControlHtml$compatibilityPanelHtml<p>Streaming over your local network · FileTooFast</p>$compatibilityScript$subtitleScript</main></body></html>"""
        return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html).apply {
            addHeader("Cache-Control", "no-store"); addHeader("X-Content-Type-Options", "nosniff")
        }
    }

    private fun zipResponse(directory: File, streamBufferSize: Int): Response = try {
        // The pipe stays at 4 MiB while the producer/consumer block size can be tested per request.
        val input = PipedInputStream(PFS_ZIP_PIPE_BUFFER_SIZE)
        val output = PipedOutputStream(input)
        Thread({
            val producerDiagnostics = ZipProducerDiagnostics(streamBufferSize)
            try {
                val producerBuffer = ByteArray(streamBufferSize)
                ZipOutputStream(BufferedOutputStream(output, PFS_ZIP_OUTPUT_BUFFER_SIZE)).use { zip ->
                    // Store without compression: this avoids CPU-heavy compression for already-compressed media.
                    zip.setLevel(Deflater.NO_COMPRESSION)
                    addDirectoryContentsToZip(directory, "", zip, producerBuffer, producerDiagnostics)
                }
                producerDiagnostics.finish("complete")
            } catch (e: Exception) {
                producerDiagnostics.finish("error:${e.javaClass.simpleName}")
                Log.w(PFS_NETWORK_TAG, "ZIP producer stopped", e)
                try { output.close() } catch (_: Exception) { }
            }
        }, "PhoneFileServer-ZIP").apply {
            isDaemon = true
            start()
        }
        FastStreamingResponse(
            status = Response.Status.OK,
            mimeType = "application/zip",
            data = input,
            contentLength = -1L,
            chunked = true,
            transferKind = "ZIP-HTTP",
            streamBufferSize = streamBufferSize,
            context = context
        ).apply {
            addHeader("Content-Disposition", contentDisposition((directory.name.ifBlank { "shared-files" }) + ".zip"))
            addHeader("X-Content-Type-Options", "nosniff")
        }
    } catch (e: Exception) {
        errorResponse(Response.Status.INTERNAL_ERROR, "ZIP Error", "Could not create ZIP: ${e.message ?: "unknown error"}")
    }

    private fun addDirectoryContentsToZip(
        directory: File,
        prefix: String,
        zip: ZipOutputStream,
        buffer: ByteArray,
        diagnostics: ZipProducerDiagnostics
    ) {
        val children = directory.listFiles()?.filter { child -> child.canRead() && isWithinSharedRoot(child) }
            ?.sortedBy { it.name.lowercase() } ?: return
        for (child in children) {
            val safeName = child.name.replace('\\', '_').replace('/', '_')
            val entryName = if (prefix.isBlank()) safeName else "$prefix/$safeName"
            if (child.isDirectory) {
                zip.putNextEntry(ZipEntry("$entryName/"))
                zip.closeEntry()
                addDirectoryContentsToZip(child, entryName, zip, buffer, diagnostics)
            } else if (child.isFile) {
                zip.putNextEntry(ZipEntry(entryName))
                try {
                    FileInputStream(child).use { input ->
                        while (true) {
                            val readStart = System.nanoTime()
                            val read = input.read(buffer)
                            val readNanos = System.nanoTime() - readStart
                            if (read < 0) break
                            if (read == 0) continue

                            val writeStart = System.nanoTime()
                            zip.write(buffer, 0, read)
                            val writeNanos = System.nanoTime() - writeStart
                            diagnostics.record(read, readNanos, writeNanos)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(PFS_NETWORK_TAG, "Could not add a file to ZIP (${child.name})", e)
                }
                zip.closeEntry()
            }
        }
    }

    private fun isWithinSharedRoot(file: File): Boolean {
        return try {
            val path = file.canonicalPath
            path == canonicalRoot.path || path.startsWith(canonicalRoot.path.trimEnd(File.separatorChar) + File.separator)
        } catch (_: Exception) { false }
    }

    private fun buildPathUrl(segments: List<String>, directory: Boolean): String {
        val encoded = segments.joinToString("/") { android.net.Uri.encode(it) }
        val path = if (encoded.isBlank()) "/" else "/$encoded"
        return if (directory && !path.endsWith('/')) "$path/" else path
    }
    private fun contentDisposition(name: String): String {
        val fallback = name.map { if (it.code in 32..126 && it != '"' && it != '\\') it else '_' }.joinToString("")
        return "attachment; filename=\"$fallback\"; filename*=UTF-8''${android.net.Uri.encode(name)}"
    }
    private fun formatBytes(bytes: Long): String {
        if (bytes < 0) return ""
        if (bytes < 1024) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var value = bytes.toDouble(); var unit = -1
        do { value /= 1024.0; unit++ } while (value >= 1024 && unit < units.lastIndex)
        return String.format(java.util.Locale.US, "%.1f %s", value, units[unit])
    }
    private fun escapeHtml(value: String): String = value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")

    companion object {
        const val PORT = 8000
        const val READ_TIMEOUT_MS = 30_000
        private const val SESSION_COOKIE = "PFS_SESSION"
        private val secureRandom = SecureRandom()
        private val validSessions: MutableSet<String> = ConcurrentHashMap.newKeySet()
    }
}

/**
 * NanoHTTPD 2.3.1's default response writer copies bodies in 16 KB blocks.
 * This response keeps NanoHTTPD's routing/session layer, but writes file and ZIP
 * bodies in larger blocks so the transfer path does not inherit that small loop.
 *
 * Only download responses use this class. Login pages, directory pages, cookies,
 * and the rest of the app continue to use NanoHTTPD's standard response handling.
 */
private class FastStreamingResponse(
    status: NanoHTTPD.Response.IStatus,
    mimeType: String,
    data: InputStream,
    private val contentLength: Long,
    private val chunked: Boolean,
    private val transferKind: String,
    private val streamBufferSize: Int,
    private val context: Context
) : NanoHTTPD.Response(status, mimeType, data, contentLength) {

    private val extraHeaders = LinkedHashMap<String, String>()

    override fun addHeader(name: String, value: String) {
        super.addHeader(name, value)
        extraHeaders[name] = value
    }

    override fun send(outputStream: OutputStream) {
        val status = getStatus()
        val data = getData()
        if (status == null || data == null) {
            Log.e(PFS_NETWORK_TAG, "Cannot send streaming response: missing status or body")
            return
        }

        val diagnostics = TransferDiagnostics(
            transferKind = transferKind,
            bufferSize = streamBufferSize,
            expectedBytes = if (chunked) -1L else contentLength,
            context = context
        )
        var transferOutcome = "complete"
        try {
            val headerWriter = BufferedWriter(
                OutputStreamWriter(outputStream, StandardCharsets.UTF_8),
                PFS_RESPONSE_HEADER_BUFFER_SIZE
            )
            headerWriter.write("HTTP/1.1 ${status.getDescription()}\r\n")

            val mimeType = getMimeType()
            if (!mimeType.isNullOrBlank()) {
                headerWriter.write("Content-Type: $mimeType\r\n")
            }

            if (extraHeaders.keys.none { it.equals("Date", ignoreCase = true) }) {
                val date = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("GMT")
                }.format(Date())
                headerWriter.write("Date: $date\r\n")
            }

            for ((name, value) in extraHeaders) {
                headerWriter.write("$name: $value\r\n")
            }

            if (extraHeaders.keys.none { it.equals("Connection", ignoreCase = true) }) {
                // Honor the keep-alive/close decision made by NanoHTTPD for this request.
                val connectionValue = if (isCloseConnection()) "close" else "keep-alive"
                headerWriter.write("Connection: $connectionValue\r\n")
            }

            if (chunked) {
                headerWriter.write("Transfer-Encoding: chunked\r\n")
            } else if (extraHeaders.keys.none { it.equals("Content-Length", ignoreCase = true) }) {
                headerWriter.write("Content-Length: $contentLength\r\n")
            }

            headerWriter.write("\r\n")
            headerWriter.flush()

            if (getRequestMethod() != NanoHTTPD.Method.HEAD) {
                if (chunked) {
                    writeChunkedBody(data, outputStream, diagnostics)
                } else {
                    writeFixedLengthBody(data, outputStream, contentLength, diagnostics)
                }
            }

            outputStream.flush()
        } catch (e: IOException) {
            transferOutcome = "io_error"
            // A browser cancel or Wi-Fi disconnect commonly reaches this path.
            Log.w(PFS_NETWORK_TAG, "Client disconnected during file transfer", e)
        } catch (e: Exception) {
            transferOutcome = "error:${e.javaClass.simpleName}"
            Log.e(PFS_NETWORK_TAG, "Unexpected streaming response error", e)
        } finally {
            diagnostics.finish(transferOutcome)
            try { data.close() } catch (_: IOException) { }
        }
    }

    private fun writeFixedLengthBody(
        data: InputStream,
        outputStream: OutputStream,
        expectedLength: Long,
        diagnostics: TransferDiagnostics
    ) {
        val buffer = ByteArray(streamBufferSize)
        var remaining = expectedLength

        while (remaining > 0L) {
            val requestSize = minOf(buffer.size.toLong(), remaining).toInt()
            val readStart = System.nanoTime()
            val read = data.read(buffer, 0, requestSize)
            val readNanos = System.nanoTime() - readStart
            if (read < 0) {
                if (remaining > 0L) throw IOException("Unexpected end of file; remainingBytes=$remaining")
                break
            }
            if (read == 0) continue

            val writeStart = System.nanoTime()
            outputStream.write(buffer, 0, read)
            val writeNanos = System.nanoTime() - writeStart
            diagnostics.record(read, readNanos, writeNanos)
            remaining -= read.toLong()
        }
        if (remaining > 0L) {
            Log.e(PFS_TRANSFER_TAG, "Fixed-length transfer ended early; remainingBytes=$remaining")
        }
    }

    private fun writeChunkedBody(
        data: InputStream,
        outputStream: OutputStream,
        diagnostics: TransferDiagnostics
    ) {
        val buffer = ByteArray(streamBufferSize)
        val crlf = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte())
        val chunkEnd = "0\r\n\r\n".toByteArray(StandardCharsets.US_ASCII)

        while (true) {
            val readStart = System.nanoTime()
            val read = data.read(buffer)
            val readNanos = System.nanoTime() - readStart
            if (read < 0) break
            if (read == 0) continue

            val writeStart = System.nanoTime()
            outputStream.write(Integer.toHexString(read).toByteArray(StandardCharsets.US_ASCII))
            outputStream.write(crlf)
            outputStream.write(buffer, 0, read)
            outputStream.write(crlf)
            val writeNanos = System.nanoTime() - writeStart
            diagnostics.record(read, readNanos, writeNanos)
        }

        outputStream.write(chunkEnd)
    }
}



/**
 * Low-overhead per-transfer measurements. readMs approximates time waiting on the source
 * (file storage for FILE, ZIP pipe for ZIP-HTTP); writeMs approximates time blocked writing
 * to the client socket. Rates are logged once per second and as a final average.
 */
private class TransferDiagnostics(
    private val transferKind: String,
    private val bufferSize: Int,
    private val expectedBytes: Long,
    private val context: Context
) {
    private val id = pfsTransferIds.getAndIncrement()
    private val startNanos = System.nanoTime()
    private val startCpuTimeMs = Process.getElapsedCpuTime()
    private var lastCpuSampleMs = startCpuTimeMs
    private var lastCpuSampleNanos = startNanos
    private var intervalStartNanos = startNanos
    private var intervalBytes = 0L
    private var intervalReadNanos = 0L
    private var intervalWriteNanos = 0L
    private var totalBytes = 0L
    private var totalReadNanos = 0L
    private var totalWriteNanos = 0L
    private var finished = false

    init {
        Log.i(
            PFS_TRANSFER_TAG,
            "START id=$id kind=$transferKind bufferKB=${bufferSize / 1024} expectedBytes=$expectedBytes thermal=${thermalStatus()}"
        )
    }

    @Synchronized
    fun record(bytes: Int, readNanos: Long, writeNanos: Long) {
        if (finished || bytes <= 0) return
        intervalBytes += bytes.toLong()
        intervalReadNanos += readNanos
        intervalWriteNanos += writeNanos
        totalBytes += bytes.toLong()
        totalReadNanos += readNanos
        totalWriteNanos += writeNanos
        val now = System.nanoTime()
        val elapsed = now - intervalStartNanos
        if (elapsed >= 1_000_000_000L) {
            logInterval(elapsed, now)
        }
    }

    @Synchronized
    fun finish(outcome: String) {
        if (finished) return
        finished = true
        val now = System.nanoTime()
        val elapsed = now - intervalStartNanos
        if (intervalBytes > 0L) logInterval(elapsed.coerceAtLeast(1L), now)
        val totalElapsed = (now - startNanos).coerceAtLeast(1L)
        val averageMiBps = (totalBytes / PFS_MIB) / (totalElapsed / 1_000_000_000.0)
        val totalCpuMs = (Process.getElapsedCpuTime() - startCpuTimeMs).coerceAtLeast(0L)
        val totalCpuPct = totalCpuMs * 1_000_000.0 / totalElapsed * 100.0
        Log.i(
            PFS_TRANSFER_TAG,
            "SUMMARY id=$id kind=$transferKind outcome=$outcome bytes=$totalBytes " +
                "elapsedMs=${totalElapsed / 1_000_000.0} averageMiBps=${"%.2f".format(Locale.US, averageMiBps)} " +
                "readMs=${totalReadNanos / 1_000_000.0} writeMs=${totalWriteNanos / 1_000_000.0} " +
                "processCpuPctOfOneCore=${"%.1f".format(Locale.US, totalCpuPct)} " +
                "bufferKB=${bufferSize / 1024} thermal=${thermalStatus()}"
        )
    }

    private fun logInterval(elapsedNanos: Long, now: Long) {
        val seconds = elapsedNanos / 1_000_000_000.0
        val cpuNowMs = Process.getElapsedCpuTime()
        val cpuWallNanos = (now - lastCpuSampleNanos).coerceAtLeast(1L)
        val cpuDeltaMs = (cpuNowMs - lastCpuSampleMs).coerceAtLeast(0L)
        val processCpuPctOfOneCore = cpuDeltaMs * 1_000_000.0 / cpuWallNanos * 100.0
        val mib = intervalBytes / PFS_MIB
        val mibPerSecond = mib / seconds
        val readMsPerMiB = if (mib > 0.0) intervalReadNanos / 1_000_000.0 / mib else 0.0
        val writeMsPerMiB = if (mib > 0.0) intervalWriteNanos / 1_000_000.0 / mib else 0.0
        Log.i(
            PFS_TRANSFER_TAG,
            "INTERVAL id=$id kind=$transferKind elapsedMs=${elapsedNanos / 1_000_000.0} " +
                "bytes=$intervalBytes MiBps=${"%.2f".format(Locale.US, mibPerSecond)} " +
                "readMsPerMiB=${"%.1f".format(Locale.US, readMsPerMiB)} " +
                "socketWriteMsPerMiB=${"%.1f".format(Locale.US, writeMsPerMiB)} " +
                "processCpuPctOfOneCore=${"%.1f".format(Locale.US, processCpuPctOfOneCore)} " +
                "bufferKB=${bufferSize / 1024} thermal=${thermalStatus()}"
        )
        intervalBytes = 0L
        intervalReadNanos = 0L
        intervalWriteNanos = 0L
        intervalStartNanos = now
        lastCpuSampleMs = cpuNowMs
        lastCpuSampleNanos = now
    }

    private fun thermalStatus(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return "unavailable"
        return try {
            val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                ?: return "unavailable"
            when (powerManager.currentThermalStatus) {
                0 -> "none"
                1 -> "light"
                2 -> "moderate"
                3 -> "severe"
                4 -> "critical"
                5 -> "emergency"
                6 -> "shutdown"
                else -> "unknown"
            }
        } catch (_: Exception) {
            "unavailable"
        }
    }
}

/** Measures source reads and ZIP-writer blocking separately from HTTP socket output. */
private class ZipProducerDiagnostics(private val bufferSize: Int) {
    private val id = pfsTransferIds.getAndIncrement()
    private var startNanos = System.nanoTime()
    private var intervalStartNanos = startNanos
    private var intervalBytes = 0L
    private var intervalReadNanos = 0L
    private var intervalWriteNanos = 0L
    private var totalBytes = 0L
    private var totalReadNanos = 0L
    private var totalWriteNanos = 0L
    private var finished = false

    init {
        Log.i(PFS_TRANSFER_TAG, "ZIP_PRODUCER_START id=$id bufferKB=${bufferSize / 1024}")
    }

    @Synchronized
    fun record(bytes: Int, readNanos: Long, writeNanos: Long) {
        if (finished || bytes <= 0) return
        intervalBytes += bytes.toLong()
        intervalReadNanos += readNanos
        intervalWriteNanos += writeNanos
        totalBytes += bytes.toLong()
        totalReadNanos += readNanos
        totalWriteNanos += writeNanos
        val now = System.nanoTime()
        val elapsed = now - intervalStartNanos
        if (elapsed >= 1_000_000_000L) logInterval(elapsed, now)
    }

    @Synchronized
    fun finish(outcome: String) {
        if (finished) return
        finished = true
        val now = System.nanoTime()
        val tail = now - intervalStartNanos
        if (intervalBytes > 0L) logInterval(tail.coerceAtLeast(1L), now)
        val elapsed = (now - startNanos).coerceAtLeast(1L)
        val avg = (totalBytes / PFS_MIB) / (elapsed / 1_000_000_000.0)
        Log.i(
            PFS_TRANSFER_TAG,
            "ZIP_PRODUCER_SUMMARY id=$id outcome=$outcome bytes=$totalBytes " +
                "elapsedMs=${elapsed / 1_000_000.0} averageMiBps=${"%.2f".format(Locale.US, avg)} " +
                "sourceReadMs=${totalReadNanos / 1_000_000.0} zipWriteMs=${totalWriteNanos / 1_000_000.0} " +
                "bufferKB=${bufferSize / 1024}"
        )
    }

    private fun logInterval(elapsedNanos: Long, now: Long) {
        val seconds = elapsedNanos / 1_000_000_000.0
        val mib = intervalBytes / PFS_MIB
        val rate = mib / seconds
        val readMsPerMiB = if (mib > 0.0) intervalReadNanos / 1_000_000.0 / mib else 0.0
        val writeMsPerMiB = if (mib > 0.0) intervalWriteNanos / 1_000_000.0 / mib else 0.0
        Log.i(
            PFS_TRANSFER_TAG,
            "ZIP_PRODUCER_INTERVAL id=$id elapsedMs=${elapsedNanos / 1_000_000.0} bytes=$intervalBytes " +
                "MiBps=${"%.2f".format(Locale.US, rate)} sourceReadMsPerMiB=${"%.1f".format(Locale.US, readMsPerMiB)} " +
                "zipWriteMsPerMiB=${"%.1f".format(Locale.US, writeMsPerMiB)} bufferKB=${bufferSize / 1024}"
        )
        intervalBytes = 0L
        intervalReadNanos = 0L
        intervalWriteNanos = 0L
        intervalStartNanos = now
    }
}
