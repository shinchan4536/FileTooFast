package com.jagan.phonefileserver

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import java.io.File

class MainActivity : Activity() {
    private val prefs by lazy { getSharedPreferences("phone_file_server", Context.MODE_PRIVATE) }

    private lateinit var statusView: TextView
    private lateinit var statusDot: View
    private lateinit var folderView: TextView
    private lateinit var addressView: TextView
    private lateinit var pinView: TextView
    private lateinit var serverButton: TextView
    private lateinit var serverButtonHint: TextView
    private lateinit var pinToggle: TextView

    private var selectedRootPath: String? = null
    private var serverRunning = false
    private var serverIp = "Not running"
    private var accessPin = "--------"
    private var pinVisible = false
    private var waitingForStoragePermission = false

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != FileServerService.ACTION_STATUS) return
            serverRunning = intent.getBooleanExtra(FileServerService.EXTRA_RUNNING, false)
            serverIp = intent.getStringExtra(FileServerService.EXTRA_IP) ?: "Not available"
            accessPin = intent.getStringExtra(FileServerService.EXTRA_PIN) ?: "--------"
            updateUi()
            intent.getStringExtra(FileServerService.EXTRA_ERROR)?.let {
                Toast.makeText(this@MainActivity, "Server error: $it", Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
            window.isStatusBarContrastEnforced = false
        }
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)

        selectedRootPath = prefs.getString(KEY_ROOT_PATH, null)
        serverRunning = FileServerState.running
        serverIp = FileServerState.ip
        accessPin = FileServerState.pin
        buildUi()
        updateUi()

        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
        }
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(FileServerService.ACTION_STATUS)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(statusReceiver, filter)
        }
        updateUi()
    }

    override fun onResume() {
        super.onResume()
        if (waitingForStoragePermission) {
            waitingForStoragePermission = false
            if (hasAllFilesAccess()) {
                Toast.makeText(this, "All-files access granted", Toast.LENGTH_SHORT).show()
                showFolderPicker(selectedRootPath?.let(::File) ?: Environment.getExternalStorageDirectory())
            } else {
                Toast.makeText(this, "Storage access was not granted", Toast.LENGTH_LONG).show()
            }
            updateUi()
        }
    }

    override fun onStop() {
        try { unregisterReceiver(statusReceiver) } catch (_: IllegalArgumentException) { }
        super.onStop()
    }

    private fun buildUi() {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(28), dp(24), dp(30))
            setBackgroundColor(C.BACKGROUND)
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setBackgroundColor(C.BACKGROUND)
            addView(page)
        }
        setContentView(scroll)
        // Android 15 enforces edge-to-edge for targetSdk 35. Apply real system-bar
        // insets instead of guessing a fixed top margin, so the header never sits
        // underneath the clock, camera cutout, or navigation gesture area.
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            page.setPadding(dp(24), dp(28) + bars.top, dp(24), dp(30) + bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(scroll)

        // Header A: minimal professional brand header with generous breathing room.
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val brand = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        brand.addView(text("FILETOOFAST", 11f, C.GREEN, true).apply { letterSpacing = 0.15f })
        brand.addView(text("Transfer Hub", 29f, C.TEXT, true), marginParams(top = 8))
        header.addView(brand, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(text("LOCAL  •  PRIVATE", 10f, C.GREEN, true).apply {
            setPadding(dp(13), dp(10), dp(13), dp(10))
            background = rounded(C.GREEN_DARK, dp(30), C.BORDER, dp(1))
            letterSpacing = 0.04f
        })
        page.addView(header, marginParams(bottom = 12))
        page.addView(text("Share files between phones, or between your phone and a laptop, over your local network.", 15f, C.SECONDARY, false), marginParams(bottom = 28))

        // Main server card.
        val statusCard = card(C.SURFACE, 22).apply { setPadding(dp(22), dp(22), dp(22), dp(22)) }
        val statusTop = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        statusTop.addView(sectionLabel("SERVER CONTROL"), LinearLayout.LayoutParams(0, -2, 1f))
        val livePill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(9), dp(12), dp(9)); background = rounded(C.SURFACE_2, dp(30))
        }
        statusDot = View(this).apply { background = rounded(C.RED, dp(20)) }
        livePill.addView(statusDot, LinearLayout.LayoutParams(dp(8), dp(8)))
        statusView = text("OFFLINE", 11f, C.RED, true).apply { letterSpacing = 0.06f }
        livePill.addView(statusView, marginParams(left = 8))
        statusTop.addView(livePill)
        statusCard.addView(statusTop)
        statusCard.addView(text("Your server is", 14f, C.SECONDARY, false), marginParams(top = 24))
        statusCard.addView(text("ready when you are.", 24f, C.TEXT, true), marginParams(top = 5))
        serverButton = actionButton("START SERVER", C.GREEN, C.BLACK) {
            if (serverRunning) stopServer() else startServer()
        }
        statusCard.addView(serverButton, marginParams(top = 24, height = 58))
        serverButtonHint = text("Starts a private, read-only file-sharing session.", 12f, C.MUTED, false).apply { gravity = Gravity.CENTER }
        statusCard.addView(serverButtonHint, marginParams(top = 13))
        page.addView(statusCard, marginParams(bottom = 18))

        // Connection card: address and copy action are always visibly labelled.
        val connectionCard = card(C.SURFACE, 22).apply { setPadding(dp(22), dp(22), dp(22), dp(22)) }
        connectionCard.addView(sectionLabel("CONNECTION ADDRESS"))
        addressView = text("Start the server to generate an address", 17f, C.TEXT, true).apply {
            setTextIsSelectable(true); maxLines = 2
        }
        connectionCard.addView(addressView, marginParams(top = 18, bottom = 18))
        connectionCard.addView(actionButton("COPY ADDRESS", C.GREEN_DARK, C.GREEN) {
            val address = if (serverRunning && serverIp != "Not available") "http://$serverIp:${FileHttpServer.PORT}" else ""
            if (address.isNotBlank()) copyToClipboard("Server address", address, "Address copied")
            else Toast.makeText(this, "Start the server first", Toast.LENGTH_SHORT).show()
        }, marginParams(height = 56))
        page.addView(connectionCard, marginParams(bottom = 18))

        // Shared folder card.
        val folderCard = card(C.SURFACE, 22).apply { setPadding(dp(22), dp(22), dp(22), dp(22)) }
        folderCard.addView(sectionLabel("SHARED FOLDER"))
        val folderRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        folderRow.addView(text("▣", 27f, C.GREEN, true).apply {
            gravity = Gravity.CENTER; background = rounded(C.GREEN_DARK, dp(15))
        }, LinearLayout.LayoutParams(dp(58), dp(58)))
        folderView = text("No folder selected", 16f, C.TEXT, true).apply {
            maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
        }
        folderRow.addView(folderView, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(16) })
        folderCard.addView(folderRow, marginParams(top = 20, bottom = 20))
        folderCard.addView(actionButton("CHOOSE FOLDER", C.GREEN_DARK, C.GREEN) { requestStorageThenPick() }, marginParams(height = 56))
        page.addView(folderCard, marginParams(bottom = 18))

        // PIN card. Wider controls prevent SHOW/HIDE from wrapping on narrow phones.
        val securityCard = card(C.SURFACE, 22).apply { setPadding(dp(22), dp(22), dp(22), dp(22)) }
        val securityHeader = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        securityHeader.addView(sectionLabel("BROWSER LOGIN"), LinearLayout.LayoutParams(0, -2, 1f))
        securityHeader.addView(text("● PROTECTED", 11f, C.GREEN, true).apply { letterSpacing = 0.03f })
        securityCard.addView(securityHeader)
        securityCard.addView(text("Access PIN", 13f, C.SECONDARY, false), marginParams(top = 20))
        val pinRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        pinView = text("••••••••", 20f, C.TEXT, true).apply {
            letterSpacing = 0.06f
            maxLines = 1
        }
        pinRow.addView(pinView, LinearLayout.LayoutParams(0, -2, 1f))
        pinToggle = compactButton("SHOW", C.SURFACE_2, C.GREEN) { pinVisible = !pinVisible; updatePinDisplay() }
        pinRow.addView(pinToggle, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(8) })
        pinRow.addView(compactButton("COPY", C.SURFACE_2, C.GREEN) {
            if (serverRunning && accessPin != "--------") copyToClipboard("Browser PIN", accessPin, "PIN copied")
            else Toast.makeText(this, "Start the server first", Toast.LENGTH_SHORT).show()
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(8) })
        securityCard.addView(pinRow, marginParams(top = 12))
        securityCard.addView(text("On your computer, open the address above and enter this PIN. No username is required. A new PIN is generated each time the server starts.", 13f, C.MUTED, false), marginParams(top = 18))
        page.addView(securityCard, marginParams(bottom = 18))

        val note = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.TOP
            setPadding(dp(16), dp(16), dp(16), dp(16)); background = rounded(C.SURFACE_2, dp(16))
        }
        note.addView(text("ⓘ", 18f, C.GREEN, true), LinearLayout.LayoutParams(dp(28), -2))
        note.addView(text("The web server only exposes the folder you select and is read-only. Use a trusted Wi-Fi or phone hotspot; HTTP traffic is not encrypted.", 12f, C.SECONDARY, false), LinearLayout.LayoutParams(0, -2, 1f))
        page.addView(note, marginParams(bottom = 16))
        page.addView(text("FILETOOFAST  •  LOCAL TRANSFERS ONLY", 10f, C.DIM, true).apply {
            gravity = Gravity.CENTER; letterSpacing = 0.08f
        }, marginParams(top = 10))
    }

    private fun hasAllFilesAccess(): Boolean = Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager()

    private fun requestStorageThenPick() {
        if (serverRunning) {
            Toast.makeText(this, "Stop the server before changing the shared folder", Toast.LENGTH_LONG).show()
            return
        }
        if (Build.VERSION.SDK_INT < 30) {
            val needed = arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                .filter { checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED }
            if (needed.isNotEmpty()) {
                requestPermissions(needed.toTypedArray(), REQUEST_LEGACY_STORAGE)
                return
            }
            showFolderPicker(selectedRootPath?.let(::File) ?: Environment.getExternalStorageDirectory())
            return
        }
        if (!Environment.isExternalStorageManager()) {
            AlertDialog.Builder(this)
                .setTitle("Allow all-files access")
                .setMessage("Android requires a special permission to let you choose folders such as Downloads. FileTooFast will only serve the folder you select, and the web interface remains read-only.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Open settings") { _, _ ->
                    waitingForStoragePermission = true
                    val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply { data = Uri.parse("package:$packageName") }
                    try { startActivity(intent) } catch (_: Exception) {
                        startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                    }
                }.show()
        } else {
            showFolderPicker(selectedRootPath?.let(::File) ?: Environment.getExternalStorageDirectory())
        }
    }

    @Deprecated("Legacy storage permission callback")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_LEGACY_STORAGE) {
            if (grantResults.isNotEmpty() && grantResults.all { it == android.content.pm.PackageManager.PERMISSION_GRANTED }) {
                showFolderPicker(selectedRootPath?.let(::File) ?: Environment.getExternalStorageDirectory())
            } else {
                Toast.makeText(this, "Storage permission is required to share folders", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showFolderPicker(initial: File) {
        val current = try { initial.canonicalFile } catch (_: Exception) { Environment.getExternalStorageDirectory() }
        if (!current.exists() || !current.isDirectory || !current.canRead()) {
            Toast.makeText(this, "This folder cannot be accessed", Toast.LENGTH_LONG).show()
            return
        }
        val directories = current.listFiles()?.filter { it.isDirectory && it.canRead() && !it.isHidden }
            ?.sortedBy { it.name.lowercase() } ?: emptyList()
        val labels = mutableListOf<String>()
        val targets = mutableListOf<File>()
        val parent = current.parentFile
        if (parent != null && current.path != Environment.getExternalStorageDirectory().canonicalPath) {
            labels.add("⬆  ..  Parent folder")
            targets.add(parent)
        }
        directories.forEach { labels.add("📁  ${it.name}"); targets.add(it) }
        AlertDialog.Builder(this)
            .setTitle("Choose shared folder\n${current.absolutePath}")
            .setItems(labels.toTypedArray()) { _, which -> showFolderPicker(targets[which]) }
            .setNegativeButton("Cancel", null)
            .setNeutralButton("Share this folder", null)
            .create().also { dialog ->
                dialog.setOnShowListener {
                    dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                        selectFolder(current)
                        dialog.dismiss()
                    }
                }
                dialog.show()
            }
    }

    private fun selectFolder(folder: File) {
        val canonical = try { folder.canonicalPath } catch (_: Exception) { folder.absolutePath }
        selectedRootPath = canonical
        prefs.edit().putString(KEY_ROOT_PATH, canonical).apply()
        updateUi()
        Toast.makeText(this, "Shared folder selected: ${folder.name.ifBlank { "Internal storage" }}", Toast.LENGTH_SHORT).show()
    }

    private fun startServer() {
        val rootPath = selectedRootPath
        if (rootPath.isNullOrBlank()) {
            Toast.makeText(this, "Choose a folder first", Toast.LENGTH_LONG).show()
            requestStorageThenPick()
            return
        }
        if (!hasAllFilesAccess()) {
            Toast.makeText(this, "Grant all-files access first", Toast.LENGTH_LONG).show()
            requestStorageThenPick()
            return
        }
        val pin = (10000000..99999999).random().toString()
        val intent = Intent(this, FileServerService::class.java).apply {
            action = FileServerService.ACTION_START
            putExtra(FileServerService.EXTRA_ROOT_PATH, rootPath)
            putExtra(FileServerService.EXTRA_PIN, pin)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
            Toast.makeText(this, "Starting file server...", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Could not start server: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopServer() {
        stopService(Intent(this, FileServerService::class.java))
        serverRunning = false
        serverIp = "Not running"
        accessPin = "--------"
        updateUi()
    }

    private fun updateUi() {
        if (!::statusView.isInitialized) return
        statusView.text = if (serverRunning) "ONLINE" else "OFFLINE"
        statusView.setTextColor(if (serverRunning) C.GREEN else C.RED)
        statusDot.background = rounded(if (serverRunning) C.GREEN else C.RED, dp(20))
        addressView.text = if (serverRunning && serverIp != "Not available") "http://$serverIp:${FileHttpServer.PORT}" else "Start the server to generate an address"
        serverButton.text = if (serverRunning) "■   STOP SERVER" else "▶   START SERVER"
        serverButton.setTextColor(if (serverRunning) Color.WHITE else C.BLACK)
        serverButton.background = rounded(if (serverRunning) C.RED else C.GREEN, dp(16))
        serverButtonHint.text = if (serverRunning) "Server is active. Keep this app running in the background." else "Starts a private, read-only file-sharing session."
        val folder = selectedRootPath?.let(::File)
        folderView.text = if (folder != null && folder.exists()) folder.name.ifBlank { "Internal storage" } else "No folder selected"
        updatePinDisplay()
    }

    private fun updatePinDisplay() {
        if (!::pinView.isInitialized) return
        pinView.text = if (!serverRunning || accessPin == "--------") "••••••••" else if (pinVisible) accessPin else "••••••••"
        pinToggle.text = if (pinVisible) "HIDE" else "SHOW"
    }

    private fun copyToClipboard(label: String, value: String, message: String) {
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, value))
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun card(color: Int, radius: Int): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(20), dp(20), dp(20))
        background = rounded(color, dp(radius), C.BORDER, dp(1))
    }
    private fun sectionLabel(value: String): TextView = text(value, 11f, C.MUTED, true).apply { letterSpacing = 0.10f }
    private fun text(value: String, size: Float, color: Int, bold: Boolean): TextView = TextView(this).apply {
        text = value; textSize = size; setTextColor(color); if (bold) setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        gravity = Gravity.CENTER_VERTICAL; includeFontPadding = false
    }
    private fun actionButton(label: String, backgroundColor: Int, textColor: Int, action: () -> Unit): TextView = TextView(this).apply {
        text = label
        setTextColor(textColor)
        textSize = 14f
        setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        gravity = Gravity.CENTER
        textAlignment = View.TEXT_ALIGNMENT_CENTER
        includeFontPadding = false
        maxLines = 1
        isSingleLine = true
        letterSpacing = 0.03f
        setPadding(dp(16), dp(12), dp(16), dp(12))
        minHeight = dp(54)
        background = rounded(backgroundColor, dp(16), C.BORDER, dp(1))
        isClickable = true
        isFocusable = true
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        contentDescription = label
        setOnClickListener { action() }
    }
    private fun compactButton(label: String, backgroundColor: Int, textColor: Int, action: () -> Unit): TextView = TextView(this).apply {
        text = label
        setTextColor(textColor)
        textSize = 13f
        setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        gravity = Gravity.CENTER
        textAlignment = View.TEXT_ALIGNMENT_CENTER
        includeFontPadding = false
        maxLines = 1
        isSingleLine = true
        letterSpacing = 0.04f
        setPadding(dp(14), dp(11), dp(14), dp(11))
        minWidth = dp(72)
        minHeight = dp(44)
        background = rounded(backgroundColor, dp(14), C.BORDER, dp(1))
        isClickable = true
        isFocusable = true
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        contentDescription = label
        setOnClickListener { action() }
    }
    private fun rounded(color: Int, radius: Int, strokeColor: Int? = null, strokeWidth: Int = 0): GradientDrawable = GradientDrawable().apply {
        setColor(color); cornerRadius = radius.toFloat()
        if (strokeColor != null && strokeWidth > 0) setStroke(strokeWidth, strokeColor)
    }
    private fun marginParams(top: Int = 0, bottom: Int = 0, height: Int = LinearLayout.LayoutParams.WRAP_CONTENT, left: Int = 0): LinearLayout.LayoutParams {
        val resolvedHeight = if (height > 0) dp(height) else height
        return LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, resolvedHeight).apply {
            topMargin = dp(top); bottomMargin = dp(bottom); leftMargin = dp(left)
        }
    }
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private object C {
        val BACKGROUND = Color.BLACK
        val SURFACE = Color.rgb(15, 17, 16)
        val SURFACE_2 = Color.rgb(24, 28, 25)
        val BORDER = Color.rgb(39, 47, 42)
        val TEXT = Color.rgb(244, 248, 245)
        val SECONDARY = Color.rgb(177, 188, 180)
        val MUTED = Color.rgb(130, 145, 135)
        val DIM = Color.rgb(91, 105, 96)
        val GREEN = Color.rgb(0, 230, 118)
        val GREEN_DARK = Color.rgb(10, 48, 30)
        val RED = Color.rgb(255, 82, 82)
        val BLACK = Color.BLACK
    }

    companion object {
        private const val REQUEST_NOTIFICATIONS = 4102
        private const val REQUEST_LEGACY_STORAGE = 4103
        private const val KEY_ROOT_PATH = "shared_root_path"
    }
}
