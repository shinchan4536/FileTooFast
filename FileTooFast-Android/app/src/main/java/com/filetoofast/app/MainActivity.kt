package com.filetoofast.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.*
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView

    private val notifPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val legacyStorageLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        pushStateToJs()
    }

    private val folderPickerLauncher = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            val resolved = resolveTreeUriToPath(uri)
            if (resolved != null) {
                val err = ServerController.selectPath(this, resolved)
                if (err != null) pushToastToJs(err, true)
                else pushToastToJs("Selected: ${File(resolved).name}", false)
            } else {
                pushToastToJs("Could not resolve folder path — pick from Internal Storage", true)
            }
            pushStateToJs()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ServerController.init(this)

        webView = WebView(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            addJavascriptInterface(AndroidBridge(), "AndroidBridge")
            loadUrl("file:///android_asset/ui/index.html")
        }
        setContentView(webView)

        ServerController.onStateChanged = { pushStateToJs() }
    }

    override fun onResume() {
        super.onResume()
        pushStateToJs()
    }

    override fun onDestroy() {
        ServerController.onStateChanged = null
        super.onDestroy()
    }

    private fun hasStoragePermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            legacyStorageLauncher.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    private fun resolveTreeUriToPath(treeUri: Uri): String? {
        return try {
            val docId = DocumentsContract.getTreeDocumentId(treeUri)
            val split = docId.split(":")
            if (split.isEmpty()) return null
            val vol = split[0]
            val rel = if (split.size > 1) split[1] else ""
            if (vol.equals("primary", ignoreCase = true)) {
                val base = Environment.getExternalStorageDirectory().absolutePath
                if (rel.isEmpty()) base else "$base/$rel"
            } else {
                val candidate = File("/storage/$vol/$rel")
                if (candidate.exists()) candidate.absolutePath else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun pushStateToJs() {
        val json = ServerController.stateJson(hasStoragePermission())
        webView.post {
            webView.evaluateJavascript("window.onNativeState && window.onNativeState($json);", null)
        }
    }

    private fun pushToastToJs(msg: String, isErr: Boolean) {
        val safe = msg.replace("\\", "\\\\").replace("'", "\\'")
        webView.post {
            webView.evaluateJavascript("window.onNativeToast && window.onNativeToast('$safe', $isErr);", null)
        }
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun getState(): String = ServerController.stateJson(hasStoragePermission())

        @JavascriptInterface
        fun requestStoragePermission() {
            runOnUiThread { this@MainActivity.requestStoragePermission() }
        }

        @JavascriptInterface
        fun selectPath(path: String) {
            runOnUiThread {
                val err = ServerController.selectPath(this@MainActivity, path)
                if (err != null) pushToastToJs(err, true)
                else pushToastToJs("Selected: ${File(path).name}", false)
                pushStateToJs()
            }
        }

        @JavascriptInterface
        fun pickFolder() {
            runOnUiThread {
                if (!hasStoragePermission()) {
                    pushToastToJs("Grant All Files Access first", true)
                    this@MainActivity.requestStoragePermission()
                } else {
                    folderPickerLauncher.launch(null)
                }
            }
        }

        @JavascriptInterface
        fun startServer() {
            runOnUiThread {
                if (!hasStoragePermission()) {
                    pushToastToJs("Grant All Files Access to share folders", true)
                    this@MainActivity.requestStoragePermission()
                    return@runOnUiThread
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) {
                    notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
                val err = ServerController.startInternal(this@MainActivity)
                if (err != null) {
                    pushToastToJs(err, true)
                } else {
                    val svc = Intent(this@MainActivity, TransferService::class.java).apply {
                        action = TransferService.ACTION_START
                    }
                    ContextCompat.startForegroundService(this@MainActivity, svc)
                    pushToastToJs("Server online — choose Browser or FTP method", false)
                }
                pushStateToJs()
            }
        }

        @JavascriptInterface
        fun stopServer() {
            runOnUiThread {
                val svc = Intent(this@MainActivity, TransferService::class.java).apply {
                    action = TransferService.ACTION_STOP
                }
                startService(svc)
                ServerController.stopInternal()
                pushToastToJs("Server stopped", false)
                pushStateToJs()
            }
        }

        @JavascriptInterface
        fun switchIp() {
            runOnUiThread {
                ServerController.switchIp()
                pushToastToJs("Switched network adapter", false)
            }
        }

        @JavascriptInterface
        fun copyToClipboard(text: String) {
            runOnUiThread {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("FileTooFast", text))
            }
        }
    }
}
