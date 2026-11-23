package com.coinwatch.app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.min

/**
 * Runs in the background: streams live prices from Coinbase, refreshes
 * hourly candles every 5 minutes, works out signals, logs ups and dips
 * and sends notifications even when the app is closed.
 */
class CoinService : Service() {

    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var store: Store
    private var ws: WebSocket? = null
    @Volatile private var running = false
    private var backoff = 1000L
    private var lastStatus = 0L
    private var nextId = 100

    private val refresh = object : Runnable {
        override fun run() {
            loadCandles()
            main.postDelayed(this, 5 * 60 * 1000L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        store = Store(this)
        createChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            ServiceCompat.startForeground(
                this, STATUS_ID, statusNotification("Watching XRP · SOL · ADA"),
                if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
            )
        } catch (e: Exception) {
            // Android refused to start in the background; the app restarts it when opened
            stopSelf()
            return START_NOT_STICKY
        }
        if (!running) {
            running = true
            Hub.serviceRunning = true
            connect()
            main.post(refresh)
            Hub.changed()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        Hub.serviceRunning = false
        Hub.connected = false
        main.removeCallbacksAndMessages(null)
        ws?.close(1000, null)
        ws = null
        Hub.changed()
        super.onDestroy()
    }

    // ---------- live prices ----------

    private fun connect() {
        val req = Request.Builder().url(WS_URL).build()
        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                backoff = 1000L
                Hub.connected = true
                val ids = JSONArray()
                Hub.coins.forEach { ids.put(it.id) }
                val sub = JSONObject()
                    .put("type", "subscribe")
                    .put("product_ids", ids)
                    .put("channels", JSONArray().put("ticker"))
                webSocket.send(sub.toString())
                Hub.changed()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleTick(text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                reconnect()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                reconnect()
            }
        })
    }

    private fun reconnect() {
        Hub.connected = false
        Hub.changed()
        if (!running) return
        val wait = backoff
        backoff = min(backoff * 2, 30_000L)
        main.postDelayed({ if (running) connect() }, wait)
    }

    private fun handleTick(text: String) {
        val m = try { JSONObject(text) } catch (e: Exception) { return }
        if (m.optString("type") != "ticker") return
        val id = m.optString("product_id")
        val st = Hub.state[id] ?: return
        val price = m.optString("price").toDoubleOrNull() ?: return
        synchronized(Hub) {
            st.price = price
            m.optString("open_24h").toDoubleOrNull()?.let { st.open = it }
            m.optString("high_24h").toDoubleOrNull()?.let { st.high = it }
            m.optString("low_24h").toDoubleOrNull()?.let { st.low = it }
        }
        checkMove(id, price)
        evaluate(id)
        updateStatus()
        Hub.changed()
    }

    // ---------- hourly candles ----------

    private fun loadCandles() {
        Thread {
            for (c in Hub.coins) {
                try {
                    val candles = JSONArray(get("$REST${c.id}/candles?granularity=3600"))
                    val closes = ArrayList<Double>()
                    // newest first: [time, low, high, open, close, volume]
                    for (i in candles.length() - 1 downTo 0) {
                        closes.add(candles.getJSONArray(i).getDouble(4))
                    }
                    val stats = JSONObject(get("$REST${c.id}/stats"))
                    val st = Hub.state.getValue(c.id)
                    synchronized(Hub) {
                        st.closes = closes
                        stats.optString("open").toDoubleOrNull()?.let { st.open = it }
                        stats.optString("high").toDoubleOrNull()?.let { st.high = it }
                        stats.optString("low").toDoubleOrNull()?.let { st.low = it }
                        if (st.price == null) st.price = stats.optString("last").toDoubleOrNull()
                    }
                    evaluate(c.id)
                } catch (e: Exception) {
                    // try again on the next refresh
                }
            }
            Hub.changed()
        }.start()
    }

    private fun get(url: String): String {
        val req = Request.Builder().url(url).header("User-Agent", "CoinWatch/1.0").build()
        client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IllegalStateException("HTTP ${r.code}")
            return r.body?.string() ?: ""
        }
    }

    // ---------- signals and moves ----------

    private fun evaluate(id: String) {
        val c = Hub.coin(id) ?: return
        val st = Hub.state[id] ?: return
        var changedTo: Signal? = null
        synchronized(Hub) {
            val price = st.price ?: return
            val sig = Indicators.analyse(st.closes, price) ?: return
            val prev = st.signal?.kind
            st.signal = sig
            if (prev != null && prev != sig.kind) changedTo = sig
        }
        val sig = changedTo ?: return
        val price = st.price ?: return
        val label = when (sig.kind) {
            "buy" -> "entered Buy zone"
            "sell" -> "entered Sell zone"
            else -> "back to Hold"
        }
        logEvent(id, "sg", price, "${c.sym} $label")
        alert("${c.sym} $label", "${money(price, c.dp)} — ${sig.reasons.joinToString(", ")}")
    }

    private fun checkMove(id: String, price: Double) {
        val c = Hub.coin(id) ?: return
        val pivot = store.pivot(id)
        if (pivot == null || pivot <= 0.0) {
            store.setPivot(id, price)
            return
        }
        val ch = (price - pivot) / pivot * 100.0
        if (abs(ch) >= store.threshold) {
            val up = ch > 0
            val pct = String.format(Locale.US, "%.2f", abs(ch))
            logEvent(id, if (up) "up" else "dn", price,
                "${c.sym} ${if (up) "up" else "dipped"} $pct% from ${money(pivot, c.dp)}")
            alert("${c.sym} ${if (up) "▲ up" else "▼ dip"} $pct%", "Now ${money(price, c.dp)}")
            store.setPivot(id, price)
        }
    }

    private fun logEvent(id: String, type: String, price: Double, text: String) {
        val e = JSONObject()
            .put("t", System.currentTimeMillis())
            .put("coin", id)
            .put("type", type)
            .put("price", price)
            .put("text", text)
        store.addEvent(e)
    }

    // ---------- notifications ----------

    private fun createChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        val status = NotificationChannel(CH_STATUS, "Live price watch", NotificationManager.IMPORTANCE_LOW)
        status.setShowBadge(false)
        val alerts = NotificationChannel(CH_ALERTS, "Price alerts", NotificationManager.IMPORTANCE_HIGH)
        alerts.enableVibration(true)
        alerts.vibrationPattern = longArrayOf(0, 120, 60, 120)
        nm.createNotificationChannel(status)
        nm.createNotificationChannel(alerts)
    }

    private fun openAppIntent(): PendingIntent {
        val i = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun statusNotification(text: String) =
        NotificationCompat.Builder(this, CH_STATUS)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Coin Watch")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent())
            .addAction(0, "Stop watching", PendingIntent.getService(
                this, 1, Intent(this, CoinService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .build()

    private fun canNotify(): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun updateStatus() {
        val now = System.currentTimeMillis()
        if (now - lastStatus < 10_000L || !canNotify()) return
        lastStatus = now
        val text = synchronized(Hub) {
            Hub.coins.joinToString("  ·  ") { c ->
                val p = Hub.state.getValue(c.id).price
                "${c.sym} ${if (p == null) "—" else money(p, c.dp)}"
            }
        }
        try {
            NotificationManagerCompat.from(this).notify(STATUS_ID, statusNotification(text))
        } catch (e: SecurityException) { }
    }

    private fun alert(title: String, body: String) {
        if (!store.alertsOn || !canNotify()) return
        val n = NotificationCompat.Builder(this, CH_ALERTS)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent())
            .build()
        try {
            NotificationManagerCompat.from(this).notify(nextId++, n)
        } catch (e: SecurityException) { }
    }

    companion object {
        const val ACTION_STOP = "com.coinwatch.app.STOP"
        private const val WS_URL = "wss://ws-feed.exchange.coinbase.com"
        private const val REST = "https://api.exchange.coinbase.com/products/"
        private const val CH_STATUS = "status"
        private const val CH_ALERTS = "alerts"
        private const val STATUS_ID = 1

        fun money(v: Double, dp: Int): String =
            "$" + String.format(Locale.US, "%,.${dp}f", v)
    }
}
