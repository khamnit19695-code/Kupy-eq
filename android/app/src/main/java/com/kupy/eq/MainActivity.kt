package com.kupy.eq

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private val REQ_RECORD_AUDIO = 2001
    private lateinit var webView: WebView
    private var dspService: EqDspService? = null
    private var bound = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as EqDspService.LocalBinder
            dspService = binder.getService()
            bound = true
            dspService?.setMeterListener { json ->
                runOnUiThread {
                    if (::webView.isInitialized) {
                        webView.evaluateJavascript("window.__kupyNativeMeters && window.__kupyNativeMeters($json);", null)
                    }
                }
            }
            if (hasAudioPermission()) {
                dspService?.startVisualizerIfPermitted()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            dspService?.setMeterListener(null)
            dspService = null
            bound = false
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Request RECORD_AUDIO only for Android Visualizer(0) FFT LED VU meters (no screen sharing)
        if (!hasAudioPermission()) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQ_RECORD_AUDIO)
        }

        val serviceIntent = Intent(this, EqDspService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent)
        } else {
            startService(serviceIntent)
        }
        bindService(serviceIntent, connection, Context.BIND_AUTO_CREATE)

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            webViewClient = WebViewClient()
            addJavascriptInterface(KupyNativeBridge(), "KupyNative")
            loadUrl("file:///android_asset/www/index.html")
        }

        setContentView(webView)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_RECORD_AUDIO && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            dspService?.startVisualizerIfPermitted()
        }
    }

    private fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override fun onDestroy() {
        if (bound) {
            dspService?.setMeterListener(null)
            unbindService(connection)
            bound = false
        }
        super.onDestroy()
    }

    inner class KupyNativeBridge {
        @JavascriptInterface
        fun getPlatform(): String {
            val isTv = packageManager.hasSystemFeature("android.software.leanback")
            val kind = if (isTv) "Android TV" else "Android"
            val backend = dspService?.activeBackendName ?: "Global DSP"
            return "$kind ($backend)"
        }

        @JavascriptInterface
        fun applyState(json: String) {
            dspService?.applyStateJson(json)
        }
    }
}
