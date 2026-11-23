package com.coinwatch.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.core.content.ContextCompat

class MainActivity : Activity() {

    private lateinit var web: WebView
    private lateinit var store: Store
    @Volatile private var pending = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Store(this)

        web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#0F1115"))
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.addJavascriptInterface(Bridge(), "Native")
        setContentView(web)
        web.loadUrl("file:///android_asset/index.html")

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        startWatch()
    }

    override fun onResume() {
        super.onResume()
        Hub.listener = { schedulePush() }
        push()
    }

    override fun onPause() {
        Hub.listener = null
        super.onPause()
    }

    private fun startWatch() {
        ContextCompat.startForegroundService(this, Intent(this, CoinService::class.java))
    }

    /** Sends fresh state to the page at most twice a second. */
    private fun schedulePush() {
        if (pending) return
        pending = true
        web.postDelayed({
            pending = false
            push()
        }, 500)
    }

    private fun push() {
        web.evaluateJavascript("window.cwUpdate && window.cwUpdate(" + Hub.stateJson() + ")", null)
    }

    /** Functions the page can call as Native.something(). */
    inner class Bridge {
        @JavascriptInterface fun state(): String = Hub.stateJson()
        @JavascriptInterface fun history(): String = store.historyJson()
        @JavascriptInterface fun clearHistory() { store.clearHistory() }
        @JavascriptInterface fun threshold(): Double = store.threshold
        @JavascriptInterface fun setThreshold(v: Double) { store.threshold = v }
        @JavascriptInterface fun alertsOn(): Boolean = store.alertsOn
        @JavascriptInterface fun setAlerts(on: Boolean) { store.alertsOn = on }
        @JavascriptInterface fun startWatching() { runOnUiThread { startWatch() } }
        @JavascriptInterface fun stopWatching() {
            runOnUiThread { stopService(Intent(this@MainActivity, CoinService::class.java)) }
        }
    }
}
