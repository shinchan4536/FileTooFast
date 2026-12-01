package com.jagan.phonefileserver

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import java.io.File
import android.os.Build
import android.os.IBinder
import android.util.Log
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

object FileServerState {
    @Volatile var running: Boolean = false
    @Volatile var ip: String = "Not running"
    @Volatile var pin: String = "--------"
}

class FileServerService : Service() {

    private var fileServer: FileHttpServer? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val rootPath = intent.getStringExtra(EXTRA_ROOT_PATH)
                val pin = intent.getStringExtra(EXTRA_PIN) ?: ""
                if (rootPath.isNullOrBlank() || pin.isBlank()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                startServer(rootPath, pin)
            }
        }
        return START_NOT_STICKY
    }

    private fun startServer(rootPath: String, pin: String) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    buildNotification("Starting server…"),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } else {
                startForeground(NOTIFICATION_ID, buildNotification("Starting server…"))
            }

            fileServer?.stop()
            fileServer = null

            val root = File(rootPath).canonicalFile
            if (!root.exists() || !root.isDirectory || !root.canRead()) {
                throw IllegalStateException("The selected folder is unavailable or cannot be read")
            }
            val server = FileHttpServer(this, root, pin)
            server.start(FileHttpServer.READ_TIMEOUT_MS, false)
            fileServer = server

            val ip = findLocalIpv4()
            FileServerState.running = true
            FileServerState.ip = ip
            FileServerState.pin = pin
            updateNotification("Running at http://$ip:${FileHttpServer.PORT}")
            broadcastStatus()
        } catch (e: Exception) {
            Log.e(TAG, "Could not start file server", e)
            FileServerState.running = false
            FileServerState.ip = "Not available"
            FileServerState.pin = "--------"
            broadcastStatus(e.message ?: "Unknown server error")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun findLocalIpv4(): String {
        return try {
            val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
                .filter { it.isUp && !it.isLoopback }
                .sortedBy { networkInterface ->
                    val name = networkInterface.name.lowercase()
                    when {
                        name.startsWith("wlan") -> 0
                        name.startsWith("ap") || name.contains("wifi") -> 1
                        else -> 2
                    }
                }

            for (networkInterface in interfaces) {
                val addresses = Collections.list(networkInterface.inetAddresses)
                for (address in addresses) {
                    if (address is Inet4Address && !address.isLoopbackAddress && address.isSiteLocalAddress) {
                        return address.hostAddress ?: continue
                    }
                }
            }
            "127.0.0.1"
        } catch (e: Exception) {
            Log.w(TAG, "Could not detect local IP", e)
            "127.0.0.1"
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "File server",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows when FileTooFast is running"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(message: String): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java)
        val openAppPendingIntent = PendingIntent.getActivity(
            this,
            100,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, FileServerService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            101,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        return builder
            .setContentTitle("FileTooFast")
            .setContentText(message)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentIntent(openAppPendingIntent)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopPendingIntent)
            .build()
    }

    private fun updateNotification(message: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(message))
    }

    private fun broadcastStatus(error: String? = null) {
        val intent = Intent(ACTION_STATUS).apply {
            setPackage(packageName)
            putExtra(EXTRA_RUNNING, FileServerState.running)
            putExtra(EXTRA_IP, FileServerState.ip)
            putExtra(EXTRA_PIN, FileServerState.pin)
            if (error != null) putExtra(EXTRA_ERROR, error)
        }
        sendBroadcast(intent)
    }

    override fun onDestroy() {
        try {
            fileServer?.stop()
        } catch (e: Exception) {
            Log.w(TAG, "Error while stopping HTTP server", e)
        }
        fileServer = null
        FileServerState.running = false
        FileServerState.ip = "Not running"
        FileServerState.pin = "--------"
        broadcastStatus()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "com.jagan.phonefileserver.START"
        const val ACTION_STOP = "com.jagan.phonefileserver.STOP"
        const val ACTION_STATUS = "com.jagan.phonefileserver.STATUS"
        const val EXTRA_ROOT_PATH = "root_path"
        const val EXTRA_PIN = "access_pin"
        const val EXTRA_RUNNING = "running"
        const val EXTRA_IP = "ip_address"
        const val EXTRA_ERROR = "error"

        private const val TAG = "PhoneFileServer"
        private const val CHANNEL_ID = "phone_file_server_channel"
        private const val NOTIFICATION_ID = 410
    }
}
