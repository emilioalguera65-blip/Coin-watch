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
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.math.BigDecimal
import java.net.URLEncoder

class MainActivity : Activity() {

    private lateinit var web: WebView
    @Volatile private var pending = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.init(this)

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

    private fun num(s: String): Double? = s.trim().replace(",", "").replace("$", "").toDoubleOrNull()

    /** Functions the page can call as Native.something(). */
    inner class Bridge {
        @JavascriptInterface fun state(): String = Hub.stateJson()
        @JavascriptInterface fun history(): String = Store.historyJson()
        @JavascriptInterface fun clearHistory() { Store.clearHistory() }
        @JavascriptInterface fun threshold(): Double = Store.threshold
        @JavascriptInterface fun setThreshold(v: Double) { Store.threshold = v }
        @JavascriptInterface fun alertsOn(): Boolean = Store.alertsOn
        @JavascriptInterface fun setAlerts(on: Boolean) { Store.alertsOn = on }
        @JavascriptInterface fun startWatching() { runOnUiThread { startWatch() } }
        @JavascriptInterface fun stopWatching() {
            runOnUiThread { stopService(Intent(this@MainActivity, CoinService::class.java)) }
        }

        @JavascriptInterface fun settings(): String = Store.cfgJson()
        @JavascriptInterface fun setSetting(key: String, value: String): Boolean = Store.setCfg(key, value)
        @JavascriptInterface fun summary(): String = try { Summary.weekly().toString() } catch (e: Exception) { "{}" }

        @JavascriptInterface fun setHolding(id: String, qty: String, cost: String) {
            Store.setHolding(id, num(qty), num(cost))
            Hub.changed()
        }

        @JavascriptInterface fun setTarget(id: String, above: String, below: String) {
            Store.setTarget(id, num(above), num(below))
            Hub.changed()
        }

        @JavascriptInterface fun removeCoin(id: String) {
            Store.setHolding(id, null, null)
            Store.setTarget(id, null, null)
            Hub.removeCoin(id)
        }

        // ---------- trading bot on the PC ----------

        @JavascriptInterface fun botConfig(): String =
            JSONObject().put("url", Store.botUrl).put("token", Store.botToken).toString()

        /** Saves the PC address, e.g. "192.168.1.20" or "192.168.1.20:8787". */
        @JavascriptInterface fun setBot(addr: String, token: String) {
            var a = addr.trim().removeSuffix("/")
            if (a.isNotEmpty() && !a.startsWith("http")) a = "http://$a"
            if (a.isNotEmpty() && !Regex(":\\d+$").containsMatchIn(a)) a += ":8787"
            Store.botUrl = a
            Store.botToken = token.trim()
        }

        /** Calls the bot. path: status | trades | pause | resume. Returns JSON, or {"error": "..."}. */
        @JavascriptInterface fun botCall(path: String): String {
            if (path !in setOf("status", "trades", "pause", "resume")) return err("unknown action")
            if (Store.botUrl.isEmpty()) return err("Enter your PC's address first.")
            val url = "${Store.botUrl}/$path?token=" + URLEncoder.encode(Store.botToken, "UTF-8")
            val b = Request.Builder().url(url).header("User-Agent", "CoinWatch/1.0")
            if (path == "pause" || path == "resume") b.post("".toRequestBody("text/plain".toMediaType()))
            return try {
                botClient.newCall(b.build()).execute().use { r ->
                    when {
                        r.code == 403 -> err("Wrong token. Copy it from the bot window on your PC.")
                        !r.isSuccessful -> err("Bot answered with error ${r.code}.")
                        else -> r.body?.string() ?: err("Empty answer from bot.")
                    }
                }
            } catch (e: Exception) {
                err("Can't reach the bot. Is it running, and is your phone on the same Wi-Fi?")
            }
        }

        private val botClient by lazy {
            Net.client.newBuilder()
                .connectTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
                .pingInterval(0, java.util.concurrent.TimeUnit.SECONDS)
                .build()
        }

        private fun err(m: String) = JSONObject().put("error", m).toString()

        /** Checks Coinbase lists the coin in US dollars. Returns "" when added, otherwise a message. */
        @JavascriptInterface fun addCoin(raw: String): String {
            val sym = raw.trim().uppercase().removeSuffix("-USD").filter { it.isLetterOrDigit() }
            if (sym.isEmpty()) return "Type a coin symbol, like BTC."
            val id = "$sym-USD"
            if (Hub.coins.any { it.id == id }) return "$sym is already on your list."
            if (Hub.coins.size >= Hub.MAX_COINS) return "You can track up to ${Hub.MAX_COINS} coins."
            val product = try {
                JSONObject(Net.get("${Net.REST}products/$id"))
            } catch (e: Exception) {
                return "Coinbase doesn't trade $sym in US dollars. Check the symbol."
            }
            if (product.optBoolean("trading_disabled", false) || product.optString("status") == "delisted") {
                return "$sym trading is paused on Coinbase right now."
            }
            val dp = try {
                BigDecimal(product.optString("quote_increment", "0.01")).stripTrailingZeros().scale().coerceIn(2, 8)
            } catch (e: Exception) { 4 }
            val name = try {
                JSONObject(Net.get("${Net.REST}currencies/$sym")).optString("name", sym).ifBlank { sym }
            } catch (e: Exception) { sym }
            Hub.addCoin(Coin(id, sym, name, dp))
            return ""
        }
    }
}
