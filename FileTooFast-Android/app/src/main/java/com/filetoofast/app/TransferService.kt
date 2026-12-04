package com.filetoofast.app

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.util.Base64
import androidx.core.app.NotificationCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom

data class Endpoint(val ip: String, val adapter: String, val priority: Int)

object ServerController {
    const val HTTP_PORT = 8000
    const val FTP_PORT = 2121
    private const val PREFS = "filetoofast_prefs"

    @Volatile var running = false
    @Volatile var sharedPath = ""
    @Volatile var pin = ""
    @Volatile var endpoints: List<Endpoint> = emptyList()
    @Volatile var endpointIdx = 0
    @Volatile var hasRestricted = false
    @Volatile var restrictedCount = 0
    @Volatile var restrictedExts: List<String> = emptyList()
    @Volatile var scanSkippedRoot = false

    private var mediaEngine: MediaEngine? = null
    private var httpServer: HttpServer? = null
    private var ftpServer: FtpServer? = null
    var onStateChanged: (() -> Unit)? = null

    fun init(ctx: Context) {
        if (mediaEngine == null) {
            mediaEngine = MediaEngine(ctx.applicationContext)
        }
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val saved = sp.getString("shared_path", "") ?: ""
        val defaultRoot = Environment.getExternalStorageDirectory().absolutePath
        sharedPath = if (saved.isNotEmpty() && File(saved).isDirectory) saved else defaultRoot
        endpoints = discoverEndpoints()
        scanFolder()
    }

    fun selectPath(ctx: Context, path: String): String? {
        if (running) return "Stop the server before changing the shared folder"
        val dir = File(path)
        if (!dir.exists() || !dir.isDirectory) return "Selected folder is not accessible"
        sharedPath = dir.absolutePath
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString("shared_path", sharedPath).apply()
        scanFolder()
        onStateChanged?.invoke()
        return null
    }

    @Synchronized
    fun startInternal(ctx: Context): String? {
        if (running) return null
        if (mediaEngine == null) {
            mediaEngine = MediaEngine(ctx.applicationContext)
        }
        val dir = File(sharedPath)
        if (!dir.exists() || !dir.isDirectory) return "Selected folder is unavailable"

        endpoints = discoverEndpoints()
        endpointIdx = 0
        val activeIp = endpoints.firstOrNull()?.ip ?: "127.0.0.1"
        val newPin = (10000000 + SecureRandom().nextInt(90000000)).toString()

        val http = HttpServer(ctx.applicationContext, dir, newPin, mediaEngine!!)
        try {
            http.start(HTTP_PORT)
        } catch (e: Exception) {
            return "Could not start HTTP server on port $HTTP_PORT: ${e.message}"
        }

        val ftp = FtpServer(dir, newPin, activeIp)
        try {
            ftp.start(FTP_PORT)
        } catch (_: Exception) {}

        httpServer = http
        ftpServer = ftp
        pin = newPin
        running = true
        onStateChanged?.invoke()
        return null
    }

    @Synchronized
    fun stopInternal() {
        httpServer?.stop()
        httpServer = null
        ftpServer?.stop()
        ftpServer = null
        mediaEngine?.closeAll()
        running = false
        pin = ""
        onStateChanged?.invoke()
    }

    fun switchIp() {
        endpoints = discoverEndpoints()
        if (endpoints.size > 1) {
            endpointIdx = (endpointIdx + 1) % endpoints.size
            ftpServer?.setPublicIp(endpoints[endpointIdx].ip)
        }
        onStateChanged?.invoke()
    }

    fun quickFolders(): List<Pair<String, String>> {
        val ext = Environment.getExternalStorageDirectory()
        val list = mutableListOf("Internal Storage" to ext.absolutePath)
        listOf("Download" to "Downloads", "DCIM" to "DCIM", "Movies" to "Movies", "Documents" to "Documents").forEach { (dirName, label) ->
            val f = File(ext, dirName)
            if (f.exists() && f.isDirectory) list.add(label to f.absolutePath)
        }
        return list
    }

    private fun scanFolder() {
        hasRestricted = false
        restrictedCount = 0
        restrictedExts = emptyList()
        val rootPath = Environment.getExternalStorageDirectory().absolutePath
        if (sharedPath == rootPath || sharedPath.isEmpty()) {
            scanSkippedRoot = true
            return
        }
        scanSkippedRoot = false
        val extSet = sortedSetOf<String>()
        var count = 0
        var visited = 0
        val queue = ArrayDeque<File>()
        queue.add(File(sharedPath))
        while (queue.isNotEmpty() && visited < 12000) {
            val cur = queue.removeFirst()
            val children = cur.listFiles() ?: continue
            for (c in children) {
                visited++
                if (visited > 12000) break
                if (c.isDirectory) {
                    queue.add(c)
                } else if (HttpServer.isRestrictedFileName(c.name)) {
                    count++
                    val ext = c.extension.lowercase().let { if (it.isEmpty()) c.name else ".$it" }
                    extSet.add(ext)
                }
            }
        }
        hasRestricted = count > 0
        restrictedCount = count
        restrictedExts = extSet.toList()
    }

    fun discoverEndpoints(): List<Endpoint> {
        val seen = HashSet<String>()
        val list = mutableListOf<Endpoint>()
        val virtualKw = listOf("tun", "tap", "rmnet", "ccmni", "pdp", "dummy", "v4-", "vpn", "lo")
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return listOf(Endpoint("127.0.0.1", "Localhost", 9))
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback) continue
                val n = iface.name.lowercase()
                if (virtualKw.any { n.contains(it) }) continue
                for (addr in iface.inetAddresses) {
                    val v4 = addr as? Inet4Address ?: continue
                    if (v4.isLoopbackAddress || !v4.isSiteLocalAddress) continue
                    val ip = v4.hostAddress ?: continue
                    if (!seen.add(ip)) continue
                    val prio = when {
                        n.startsWith("ap") || n.startsWith("swlan") || n.contains("wlan1") || ip.startsWith("192.168.43.") || ip.startsWith("192.168.137.") -> 0
                        n.startsWith("eth") || n.startsWith("usb") || n.startsWith("rndis") -> 1
                        n.startsWith("wlan") || n.contains("wifi") -> 2
                        else -> 3
                    }
                    val label = when (prio) {
                        0 -> "Mobile Hotspot ($n)"
                        1 -> "Ethernet / USB ($n)"
                        2 -> "Wi-Fi ($n)"
                        else -> n
                    }
                    list.add(Endpoint(ip, label, prio))
                }
            }
        } catch (_: Exception) {}
        if (list.isEmpty()) return listOf(Endpoint("127.0.0.1", "Localhost", 9))
        return list.sortedWith(compareBy<Endpoint> { it.priority }.thenBy { it.ip })
    }

    private fun makeQrDataUri(content: String): String {
        return try {
            val size = 240
            val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size)
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
            for (x in 0 until size) {
                for (y in 0 until size) {
                    bmp.setPixel(x, y, if (matrix.get(x, y)) Color.BLACK else Color.WHITE)
                }
            }
            val bos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 100, bos)
            bmp.recycle()
            "data:image/png;base64," + Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
        } catch (_: Exception) {
            ""
        }
    }

    fun stateJson(hasStoragePerm: Boolean): String {
        if (!running) endpoints = discoverEndpoints()
        val ep = endpoints.getOrNull(endpointIdx) ?: endpoints.firstOrNull()
        val ip = ep?.ip ?: "127.0.0.1"
        val httpAddr = if (running) "http://$ip:$HTTP_PORT" else ""
        val ftpAddr = if (running) "ftp://$ip:$FTP_PORT" else ""
        val qrUri = if (running && httpServer != null) {
            makeQrDataUri("$httpAddr/?pair=${httpServer!!.pairToken}")
        } else ""

        val sharedFile = File(sharedPath)
        val extRoot = Environment.getExternalStorageDirectory().absolutePath
        val sharedName = if (sharedPath == extRoot) "Internal Storage" else sharedFile.name.ifEmpty { sharedPath }

        val obj = JSONObject()
        obj.put("running", running)
        obj.put("hasStoragePerm", hasStoragePerm)
        obj.put("sharedPath", sharedPath)
        obj.put("sharedName", sharedName)
        obj.put("hasRestricted", hasRestricted)
        obj.put("restrictedCount", restrictedCount)
        obj.put("restrictedExts", JSONArray(restrictedExts))
        obj.put("scanSkippedRoot", scanSkippedRoot)
        obj.put("endpointIdx", endpointIdx)
        obj.put("httpAddress", httpAddr)
        obj.put("ftpAddress", ftpAddr)
        obj.put("adapterName", ep?.adapter ?: "")
        obj.put("pin", if (running) pin else "")
        obj.put("qrDataUri", qrUri)
        obj.put("ffmpegReady", mediaEngine?.available() ?: false)
        obj.put("ffmpegStatus", mediaEngine?.statusText() ?: "Checking FFmpeg...")

        val epArr = JSONArray()
        endpoints.forEach { e ->
            epArr.put(JSONObject().put("ip", e.ip).put("adapter", e.adapter))
        }
        obj.put("endpoints", epArr)

        val quickArr = JSONArray()
        quickFolders().forEach { (label, p) ->
            quickArr.put(JSONObject().put("label", label).put("path", p))
        }
        obj.put("quickFolders", quickArr)
        return obj.toString()
    }
}

class TransferService : Service() {
    companion object {
        const val ACTION_START = "com.filetoofast.START"
        const val ACTION_STOP = "com.filetoofast.STOP"
        private const val CHANNEL_ID = "filetoofast_server"
        private const val NOTIF_ID = 1001
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            ServerController.stopInternal()
            releaseLocks()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        createNotificationChannel()
        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        acquireLocks()
        return START_STICKY
    }

    private fun acquireLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FileTooFast::ServerLock").apply {
                acquire(6 * 60 * 60 * 1000L)
            }
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION") WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "FileTooFast::WifiLock").apply { acquire() }
        } catch (_: Exception) {}
    }

    private fun releaseLocks() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) {}
        wakeLock = null
        wifiLock = null
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(CHANNEL_ID, "FileTooFast Transfer Server", NotificationManager.IMPORTANCE_LOW)
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, TransferService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val ip = ServerController.endpoints.getOrNull(ServerController.endpointIdx)?.ip ?: "LAN"
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("FileTooFast Server Online")
            .setContentText("http://$ip:${ServerController.HTTP_PORT}  ·  ftp://$ip:${ServerController.FTP_PORT}")
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_media_pause, "Stop Server", stopIntent)
            .build()
    }

    override fun onDestroy() {
        ServerController.stopInternal()
        releaseLocks()
        super.onDestroy()
    }
}
