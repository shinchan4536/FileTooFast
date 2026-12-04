package com.filetoofast.app

import java.io.*
import java.net.*
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Executors

class FtpServer(
    private val rootDir: File,
    private val pin: String,
    @Volatile private var publicIp: String
) {
    private val pool = Executors.newCachedThreadPool()
    private var serverSocket: ServerSocket? = null
    @Volatile private var closed = false

    fun setPublicIp(ip: String) {
        publicIp = ip
    }

    fun start(port: Int) {
        val ss = ServerSocket(port, 50, InetAddress.getByName("0.0.0.0"))
        serverSocket = ss
        closed = false
        pool.execute {
            while (!closed) {
                try {
                    val conn = ss.accept()
                    pool.execute { try { handleConn(conn) } catch (_: Throwable) {} }
                } catch (_: Exception) {
                    if (closed) break
                }
            }
        }
    }

    fun stop() {
        closed = true
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        pool.shutdownNow()
    }

    private fun handleConn(conn: Socket) {
        var pasvServer: ServerSocket? = null
        try {
            conn.tcpNoDelay = true
            val reader = BufferedReader(InputStreamReader(conn.getInputStream(), Charsets.UTF_8))
            val writer = BufferedWriter(OutputStreamWriter(conn.getOutputStream(), Charsets.UTF_8))
            var authed = false
            var cwd = "/"
            var restOff = 0L

            fun writeRaw(s: String) {
                writer.write(s)
                writer.flush()
            }
            fun reply(code: Int, msg: String) = writeRaw("$code $msg\r\n")

            fun closePasv() {
                try { pasvServer?.close() } catch (_: Exception) {}
                pasvServer = null
            }

            fun resolveVirtual(arg: String): String {
                if (arg.isEmpty()) return cwd
                val clean = arg.replace('\\', '/')
                val combined = if (clean.startsWith("/")) clean else "$cwd/$clean"
                val stack = ArrayDeque<String>()
                for (part in combined.split('/')) {
                    when (part) {
                        "", "." -> {}
                        ".." -> if (stack.isNotEmpty()) stack.removeLast()
                        else -> stack.addLast(part)
                    }
                }
                return "/" + stack.joinToString("/")
            }

            fun toRealFile(virt: String): File? {
                val rel = virt.trimStart('/')
                val candidate = if (rel.isEmpty()) rootDir else File(rootDir, rel)
                val rootCanon = rootDir.canonicalPath
                val candCanon = candidate.canonicalPath
                if (candCanon != rootCanon && !candCanon.startsWith(rootCanon + File.separator)) return null
                return candidate
            }

            fun acceptData(): Socket? {
                val ps = pasvServer ?: return null
                ps.soTimeout = 20000
                return try {
                    ps.accept().apply { tcpNoDelay = true }
                } finally {
                    closePasv()
                }
            }

            reply(220, "FileTooFast Read-Only FTP Server Ready")

            while (true) {
                val line = reader.readLine()?.trim() ?: break
                if (line.isEmpty()) continue
                val sp = line.indexOf(' ')
                val cmd = (if (sp >= 0) line.substring(0, sp) else line).uppercase(Locale.US)
                val arg = if (sp >= 0) line.substring(sp + 1).trim() else ""

                when (cmd) {
                    "USER" -> {
                        authed = false
                        reply(331, "Enter the 8-digit FileTooFast PIN as password")
                    }
                    "PASS" -> {
                        if (arg == pin) {
                            authed = true
                            reply(230, "Login successful")
                        } else {
                            authed = false
                            reply(530, "Invalid PIN")
                        }
                    }
                    "QUIT" -> { reply(221, "Goodbye"); break }
                    "SYST" -> reply(215, "UNIX Type: L8")
                    "FEAT" -> writeRaw("211-Features:\r\n UTF8\r\n SIZE\r\n MDTM\r\n REST STREAM\r\n PASV\r\n EPSV\r\n MLST type*;size*;modify*;\r\n MLSD\r\n211 End\r\n")
                    "OPTS" -> reply(200, "OK")
                    "NOOP" -> reply(200, "OK")
                    "TYPE" -> reply(200, "Type set to $arg")
                    else -> {
                        if (!authed) {
                            reply(530, "Please log in with USER and PASS (PIN)")
                            continue
                        }
                        when (cmd) {
                            "PWD", "XPWD" -> reply(257, "\"$cwd\" is current directory")
                            "CWD" -> {
                                val tv = resolveVirtual(arg)
                                val rf = toRealFile(tv)
                                if (rf == null || !rf.exists() || !rf.isDirectory) {
                                    reply(550, "Directory not found")
                                } else {
                                    cwd = tv
                                    reply(250, "Directory changed to $cwd")
                                }
                            }
                            "CDUP" -> {
                                cwd = resolveVirtual("..")
                                reply(250, "Directory changed to $cwd")
                            }
                            "PASV", "EPSV" -> {
                                closePasv()
                                val ps = ServerSocket(0, 5, InetAddress.getByName("0.0.0.0"))
                                pasvServer = ps
                                val p = ps.localPort
                                if (cmd == "EPSV") {
                                    reply(229, "Entering Extended Passive Mode (|||$p|)")
                                } else {
                                    val ip = if (publicIp.isNotEmpty() && publicIp != "127.0.0.1") publicIp
                                    else conn.localAddress.hostAddress ?: "127.0.0.1"
                                    val parts = ip.split('.')
                                    if (parts.size == 4) {
                                        reply(227, "Entering Passive Mode (${parts[0]},${parts[1]},${parts[2]},${parts[3]},${p / 256},${p % 256})")
                                    } else {
                                        reply(227, "Entering Passive Mode (127,0,0,1,${p / 256},${p % 256})")
                                    }
                                }
                            }
                            "REST" -> {
                                val off = arg.toLongOrNull()
                                if (off == null || off < 0) reply(501, "Invalid restart offset")
                                else {
                                    restOff = off
                                    reply(350, "Restarting at $off")
                                }
                            }
                            "SIZE" -> {
                                val rf = toRealFile(resolveVirtual(arg))
                                if (rf == null || !rf.isFile) reply(550, "File not found")
                                else reply(213, rf.length().toString())
                            }
                            "MDTM" -> {
                                val rf = toRealFile(resolveVirtual(arg))
                                if (rf == null || !rf.exists()) reply(550, "Not found")
                                else reply(213, formatMlsdTime(rf.lastModified()))
                            }
                            "LIST", "NLST", "MLSD" -> {
                                val cleanArg = if (cmd == "LIST" && arg.startsWith("-")) {
                                    arg.substringAfter(' ', "").trim()
                                } else arg
                                val rf = toRealFile(resolveVirtual(cleanArg))
                                if (rf == null || !rf.exists()) {
                                    reply(550, "Path not found")
                                } else {
                                    val items = if (rf.isDirectory) {
                                        (rf.listFiles()?.toList() ?: emptyList()).sortedWith(
                                            compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase(Locale.US) }
                                        )
                                    } else listOf(rf)

                                    reply(150, "Opening data connection for directory listing")
                                    val data = acceptData()
                                    if (data == null) {
                                        reply(425, "Could not open data connection")
                                    } else {
                                        data.use { ds ->
                                            val bw = BufferedWriter(OutputStreamWriter(ds.getOutputStream(), Charsets.UTF_8))
                                            for (f in items) {
                                                when (cmd) {
                                                    "MLSD" -> bw.write(formatMlsdLine(f))
                                                    "NLST" -> bw.write("${f.name}\r\n")
                                                    else -> bw.write(formatUnixLine(f))
                                                }
                                            }
                                            bw.flush()
                                        }
                                        reply(226, "Directory transfer complete")
                                    }
                                }
                            }
                            "MLST" -> {
                                val virt = resolveVirtual(arg)
                                val rf = toRealFile(virt)
                                if (rf == null || !rf.exists()) reply(550, "Not found")
                                else writeRaw("250-Listing $virt\r\n ${formatMlsdLine(rf)}250 End\r\n")
                            }
                            "RETR" -> {
                                val rf = toRealFile(resolveVirtual(arg))
                                if (rf == null || !rf.isFile) {
                                    reply(550, "File not found")
                                } else {
                                    reply(150, "Opening binary mode data connection (${rf.length()} bytes)")
                                    val data = acceptData()
                                    if (data == null) {
                                        restOff = 0
                                        reply(425, "Could not open data connection")
                                    } else {
                                        try {
                                            data.use { ds ->
                                                RandomAccessFile(rf, "r").use { raf ->
                                                    if (restOff > 0) raf.seek(restOff)
                                                    restOff = 0
                                                    val out = ds.getOutputStream()
                                                    val buf = ByteArray(256 * 1024)
                                                    while (true) {
                                                        val n = raf.read(buf)
                                                        if (n <= 0) break
                                                        out.write(buf, 0, n)
                                                    }
                                                    out.flush()
                                                }
                                            }
                                            reply(226, "Transfer complete")
                                        } catch (_: Exception) {
                                            reply(426, "Connection closed; transfer aborted")
                                        }
                                    }
                                }
                            }
                            "STOR", "APPE", "STOU", "DELE", "RMD", "XRMD", "MKD", "XMKD", "RNFR", "RNTO" ->
                                reply(550, "Read-only server")
                            else -> reply(502, "Command not implemented")
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        } finally {
            try { pasvServer?.close() } catch (_: Exception) {}
            try { conn.close() } catch (_: Exception) {}
        }
    }

    private fun formatMlsdTime(ms: Long): String {
        val sdf = SimpleDateFormat("yyyyMMddHHmmss", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date(ms))
    }

    private fun formatMlsdLine(f: File): String {
        val kind = if (f.isDirectory) "dir" else "file"
        return "type=$kind;size=${f.length()};modify=${formatMlsdTime(f.lastModified())}; ${f.name}\r\n"
    }

    private fun formatUnixLine(f: File): String {
        val perms = if (f.isDirectory) "dr-xr-xr-x" else "-r--r--r--"
        val sdf = SimpleDateFormat("MMM dd HH:mm", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return String.format(Locale.US, "%s 1 owner group %13d %s %s\r\n", perms, f.length(), sdf.format(Date(f.lastModified())), f.name)
    }
}
