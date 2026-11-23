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
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min

/**
 * Runs in the background: streams live prices from Coinbase, refreshes
 * hourly candles every 5 minutes, works out signals, logs ups and dips,
 * checks price alerts and sends notifications even when the app is closed.
 */
class CoinService : Service() {

    private val main = Handler(Looper.getMainLooper())
    private var ws: WebSocket? = null
    @Volatile private var running = false
    @Volatile private var subscribed: Set<String> = emptySet()
    private var backoff = 1000L
    private var lastStatus = 0L
    private var nextId = 100

    private val windows = HashMap<String, ArrayDeque<Pair<Long, Double>>>()
    private val lastBig = HashMap<String, Long>()

    /** Once a minute: daily checks and the weekly summary. */
    private val clock = object : Runnable {
        override fun run() {
            try { scheduleChecks() } catch (e: Exception) { }
            main.postDelayed(this, 60_000L)
        }
    }

    private val refresh = object : Runnable {
        override fun run() {
            loadCandles(Hub.coins)
            main.postDelayed(this, 5 * 60 * 1000L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Store.init(this)
        createChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            ServiceCompat.startForeground(
                this, STATUS_ID, statusNotification("Watching your coins"),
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
            Hub.coinsListener = { onCoinsChanged() }
            connect()
            main.post(refresh)
            main.postDelayed(clock, 30_000L)
            Hub.changed()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        Hub.serviceRunning = false
        Hub.connected = false
        Hub.coinsListener = null
        main.removeCallbacksAndMessages(null)
        ws?.close(1000, null)
        ws = null
        Hub.changed()
        super.onDestroy()
    }

    // ---------- live prices ----------

    private fun subMessage(type: String, ids: Collection<String>): String {
        val arr = JSONArray()
        ids.forEach { arr.put(it) }
        return JSONObject()
            .put("type", type)
            .put("product_ids", arr)
            .put("channels", JSONArray().put("ticker"))
            .toString()
    }

    private fun connect() {
        val req = Request.Builder().url(WS_URL).build()
        ws = Net.client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                backoff = 1000L
                Hub.connected = true
                val ids = Hub.coins.map { it.id }.toSet()
                webSocket.send(subMessage("subscribe", ids))
                subscribed = ids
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

    /** A coin was added or removed on the screen. */
    private fun onCoinsChanged() {
        val want = Hub.coins.map { it.id }.toSet()
        val added = want - subscribed
        val removed = subscribed - want
        val socket = ws
        if (socket != null && Hub.connected) {
            if (added.isNotEmpty()) socket.send(subMessage("subscribe", added))
            if (removed.isNotEmpty()) socket.send(subMessage("unsubscribe", removed))
            subscribed = want
        }
        val newCoins = Hub.coins.filter { it.id in added }
        if (newCoins.isNotEmpty()) loadCandles(newCoins)
    }

    private fun handleTick(text: String) {
        val m = try { JSONObject(text) } catch (e: Exception) { return }
        if (m.optString("type") != "ticker") return
        val id = m.optString("product_id")
        if (Hub.coin(id) == null) return
        val price = m.optString("price").toDoubleOrNull() ?: return
        val st = Hub.st(id)
        synchronized(Hub) {
            st.price = price
            m.optString("open_24h").toDoubleOrNull()?.let { st.open = it }
            m.optString("high_24h").toDoubleOrNull()?.let { st.high = it }
            m.optString("low_24h").toDoubleOrNull()?.let { st.low = it }
        }
        checkTargets(id, price)
        checkMove(id, price)
        checkBigMove(id, price)
        evaluate(id)
        updateStatus()
        Hub.changed()
    }

    // ---------- hourly candles ----------

    private fun loadCandles(list: List<Coin>) {
        Thread {
            for (c in list) {
                try {
                    val candles = JSONArray(Net.get("${Net.REST}products/${c.id}/candles?granularity=3600"))
                    val closes = ArrayList<Double>()
                    val highs = ArrayList<Double>()
                    val lows = ArrayList<Double>()
                    // newest first: [time, low, high, open, close, volume]
                    for (i in candles.length() - 1 downTo 0) {
                        val row = candles.getJSONArray(i)
                        lows.add(row.getDouble(1))
                        highs.add(row.getDouble(2))
                        closes.add(row.getDouble(4))
                    }
                    val stats = JSONObject(Net.get("${Net.REST}products/${c.id}/stats"))
                    val st = Hub.st(c.id)
                    synchronized(Hub) {
                        st.closes = closes
                        st.highs = highs
                        st.lows = lows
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

    // ---------- price alerts, signals and moves ----------

    private fun checkTargets(id: String, price: Double) {
        val c = Hub.coin(id) ?: return
        val (above, below) = Store.target(id)
        if (above != null && price >= above) {
            Store.clearTarget(id, "above")
            logEvent(id, "tg", price, "${c.sym} hit your ${money(above, c.dp)} alert (went above)")
            alert("${c.sym} is above ${money(above, c.dp)}", "Now ${money(price, c.dp)} — your price alert", ignoreQuiet = true)
        }
        if (below != null && price <= below) {
            Store.clearTarget(id, "below")
            logEvent(id, "tg", price, "${c.sym} hit your ${money(below, c.dp)} alert (went below)")
            alert("${c.sym} is below ${money(below, c.dp)}", "Now ${money(price, c.dp)} — your price alert", ignoreQuiet = true)
        }
    }

    private fun evaluate(id: String) {
        val c = Hub.coin(id) ?: return
        val st = Hub.st(id)
        var changedTo: Signal? = null
        synchronized(Hub) {
            val price = st.price ?: return
            val prev = st.signal?.kind
            val sig = Indicators.analyse(st.closes, price, prev) ?: return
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
        if (Store.alertsOn) alert("${c.sym} $label", "${money(price, c.dp)} — ${sig.reasons.joinToString(", ")}")
    }

    private fun checkMove(id: String, price: Double) {
        val c = Hub.coin(id) ?: return
        val pivot = Store.pivot(id)
        if (pivot == null || pivot <= 0.0) {
            Store.setPivot(id, price)
            return
        }
        val ch = (price - pivot) / pivot * 100.0
        if (abs(ch) >= Store.threshold) {
            val up = ch > 0
            val pct = String.format(Locale.US, "%.2f", abs(ch))
            logEvent(id, if (up) "up" else "dn", price,
                "${c.sym} ${if (up) "up" else "dipped"} $pct% from ${money(pivot, c.dp)}")
            if (Store.alertsOn) alert("${c.sym} ${if (up) "▲ up" else "▼ dip"} $pct%", "Now ${money(price, c.dp)}")
            Store.setPivot(id, price)
        }
    }

    /** Warns when a coin moves the set % or more within one hour. */
    private fun checkBigMove(id: String, price: Double) {
        if (!Store.on("bigOn")) return
        val c = Hub.coin(id) ?: return
        val now = System.currentTimeMillis()
        val w = windows.getOrPut(id) { ArrayDeque() }
        if (w.isEmpty() || now - w.last().first >= 20_000L) w.addLast(Pair(now, price))
        while (w.isNotEmpty() && now - w.first().first > 3_600_000L) w.removeFirst()
        if (now - (lastBig[id] ?: 0L) < 3_600_000L) return
        val lo = w.minOf { it.second }
        val hi = w.maxOf { it.second }
        val limit = Store.cfg("bigPct").toDoubleOrNull() ?: 5.0
        val upPct = (price - lo) / lo * 100
        val dnPct = (hi - price) / hi * 100
        val up = upPct >= limit
        if (!up && dnPct < limit) return
        val p = String.format(Locale.US, "%.1f", if (up) upPct else dnPct)
        val text = "${c.sym} ${if (up) "jumped" else "dropped"} $p% in under an hour"
        lastBig[id] = now
        w.clear()
        w.addLast(Pair(now, price))
        logEvent(id, "bg", price, text)
        alert("⚡ $text", "Now ${money(price, c.dp)} (from ${money(if (up) lo else hi, c.dp)})")
    }

    // ---------- scheduled messages ----------

    private fun scheduleChecks() {
        val cal = java.util.Calendar.getInstance()
        val today = String.format(Locale.US, "%04d-%02d-%02d",
            cal.get(java.util.Calendar.YEAR), cal.get(java.util.Calendar.MONTH) + 1, cal.get(java.util.Calendar.DAY_OF_MONTH))
        val nowMin = Store.nowMin()

        if (Store.on("dailyOn") && Summary.ready()) {
            for ((key, label) in listOf("morning" to "Morning check", "evening" to "Evening check")) {
                val at = Store.toMin(Store.cfg(key))
                if (nowMin >= at && nowMin - at < 120 && Store.mark(key) != today) {
                    Store.setMark(key, today)
                    val (title, body) = Summary.dailyText(label)
                    digest(title, body)
                }
            }
        }

        if (Store.on("weeklyOn") && Summary.ready() && !Store.inQuiet()) {
            // most recent Sunday 7 PM
            val now = System.currentTimeMillis()
            val sun = java.util.Calendar.getInstance()
            sun.set(java.util.Calendar.HOUR_OF_DAY, 19)
            sun.set(java.util.Calendar.MINUTE, 0)
            sun.set(java.util.Calendar.SECOND, 0)
            sun.set(java.util.Calendar.MILLISECOND, 0)
            var guard = 0
            while ((sun.get(java.util.Calendar.DAY_OF_WEEK) != java.util.Calendar.SUNDAY || sun.timeInMillis > now) && guard < 10) {
                sun.add(java.util.Calendar.DAY_OF_MONTH, -1)
                guard++
            }
            val key = String.format(Locale.US, "%04d-%02d-%02d",
                sun.get(java.util.Calendar.YEAR), sun.get(java.util.Calendar.MONTH) + 1, sun.get(java.util.Calendar.DAY_OF_MONTH))
            if (Store.mark("weekly") != key && now - sun.timeInMillis < 3L * 24 * 3600 * 1000) {
                Store.setMark("weekly", key)
                val (title, body) = Summary.weeklyText(Summary.weekly())
                digest(title, body)
            }
        }
    }

    private fun digest(title: String, body: String) {
        if (!canNotify()) return
        val n = NotificationCompat.Builder(this, CH_DIGEST)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentText(body.lineSequence().firstOrNull() ?: "")
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(openAppIntent())
            .build()
        try {
            NotificationManagerCompat.from(this).notify(nextId++, n)
        } catch (e: SecurityException) { }
    }

    private fun logEvent(id: String, type: String, price: Double, text: String) {
        val e = JSONObject()
            .put("t", System.currentTimeMillis())
            .put("coin", id)
            .put("type", type)
            .put("price", price)
            .put("text", text)
        Store.addEvent(e)
    }

    // ---------- notifications ----------

    private fun createChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        val status = NotificationChannel(CH_STATUS, "Live price watch", NotificationManager.IMPORTANCE_LOW)
        status.setShowBadge(false)
        val alerts = NotificationChannel(CH_ALERTS, "Price alerts", NotificationManager.IMPORTANCE_HIGH)
        alerts.enableVibration(true)
        alerts.vibrationPattern = longArrayOf(0, 120, 60, 120)
        val digests = NotificationChannel(CH_DIGEST, "Daily checks & weekly summary", NotificationManager.IMPORTANCE_DEFAULT)
        nm.createNotificationChannel(status)
        nm.createNotificationChannel(alerts)
        nm.createNotificationChannel(digests)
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
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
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
        val prices = synchronized(Hub) {
            Hub.coins.joinToString("  ·  ") { c ->
                val p = Hub.st(c.id).price
                "${c.sym} ${if (p == null) "—" else money(p, c.dp)}"
            }
        }
        val total = Hub.portfolioTotal()
        val text = if (total != null) "Portfolio ${money(total, 2)}  ·  $prices" else prices
        try {
            NotificationManagerCompat.from(this).notify(STATUS_ID, statusNotification(text))
        } catch (e: SecurityException) { }
    }

    /** Quiet hours mute everything except the price alerts the user set. */
    private fun alert(title: String, body: String, ignoreQuiet: Boolean = false) {
        if ((!ignoreQuiet && Store.inQuiet()) || !canNotify()) return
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
        private const val CH_STATUS = "status"
        private const val CH_ALERTS = "alerts"
        private const val CH_DIGEST = "digest"
        private const val STATUS_ID = 1

        fun money(v: Double, dp: Int): String =
            "$" + String.format(Locale.US, "%,.${dp}f", v)
    }
}
