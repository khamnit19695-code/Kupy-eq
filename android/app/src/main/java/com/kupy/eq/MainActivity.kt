package com.kupy.eq

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var dspService: EqDspService? = null
    private var bound = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as EqDspService.LocalBinder
            dspService = binder.getService()
            bound = true
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            dspService = null
            bound = false
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Start system-wide DSP foreground service (no screen sharing)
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

    override fun onDestroy() {
        if (bound) {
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
