package com.coinwatch.app

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class Coin(val id: String, val sym: String, val name: String, val dp: Int)

class CoinState {
    var price: Double? = null
    var open: Double? = null
    var high: Double? = null
    var low: Double? = null
    var closes: List<Double> = emptyList()   // hourly closes, oldest first
    var highs: List<Double> = emptyList()    // hourly highs, oldest first
    var lows: List<Double> = emptyList()     // hourly lows, oldest first
    var signal: Signal? = null
}

/** One shared HTTP client for the whole app. */
object Net {
    const val REST = "https://api.exchange.coinbase.com/"

    val client: OkHttpClient = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    fun get(url: String): String {
        val req = Request.Builder().url(url).header("User-Agent", "CoinWatch/1.0").build()
        client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IllegalStateException("HTTP ${r.code}")
            return r.body?.string() ?: ""
        }
    }
}

/** Shared live state between the background service and the screen. */
object Hub {
    val DEFAULT = listOf(
        Coin("XRP-USD", "XRP", "XRP", 4),
        Coin("SOL-USD", "SOL", "Solana", 2),
        Coin("ADA-USD", "ADA", "Cardano", 4),
    )
    const val MAX_COINS = 10

    @Volatile var coins: List<Coin> = DEFAULT
    private val state = ConcurrentHashMap<String, CoinState>()

    @Volatile var connected = false
    @Volatile var serviceRunning = false
    @Volatile var historyVersion = 0
    @Volatile var listener: (() -> Unit)? = null
    @Volatile var coinsListener: (() -> Unit)? = null
    @Volatile private var loaded = false

    fun load() {
        if (loaded) return
        loaded = true
        coins = Store.coins()
    }

    fun st(id: String): CoinState = state.getOrPut(id) { CoinState() }

    fun changed() {
        listener?.invoke()
    }

    fun coin(id: String): Coin? = coins.firstOrNull { it.id == id }

    fun addCoin(c: Coin) {
        synchronized(this) {
            if (coins.any { it.id == c.id }) return
            coins = coins + c
            Store.saveCoins(coins)
        }
        coinsListener?.invoke()
        changed()
    }

    fun removeCoin(id: String) {
        synchronized(this) {
            if (coins.size <= 1) return
            coins = coins.filter { it.id != id }
            Store.saveCoins(coins)
            state.remove(id)
        }
        coinsListener?.invoke()
        changed()
    }

    /** Value of everything the user owns at live prices, or null if nothing is entered. */
    fun portfolioTotal(): Double? {
        var total = 0.0
        var any = false
        for (c in coins) {
            val qty = Store.holding(c.id)?.first ?: continue
            val p = st(c.id).price ?: continue
            total += qty * p
            any = true
        }
        return if (any) total else null
    }

    fun stateJson(): String = synchronized(this) {
        val list = JSONArray()
        for (c in coins) {
            val s = st(c.id)
            val o = JSONObject()
            o.put("id", c.id)
            o.put("sym", c.sym)
            o.put("name", c.name)
            o.put("dp", c.dp)
            s.price?.let { o.put("price", it) }
            s.open?.let { o.put("open", it) }
            s.high?.let { o.put("high", it) }
            s.low?.let { o.put("low", it) }
            val spark = JSONArray()
            s.closes.takeLast(48).forEach { spark.put(it) }
            o.put("spark", spark)
            s.signal?.let { sig ->
                val so = JSONObject()
                so.put("kind", sig.kind)
                sig.rsi?.let { so.put("rsi", it) }
                so.put("reasons", JSONArray(sig.reasons))
                o.put("signal", so)
            }
            Store.holding(c.id)?.let { (qty, cost) ->
                val h = JSONObject().put("qty", qty)
                cost?.let { h.put("cost", it) }
                o.put("holding", h)
            }
            val (above, below) = Store.target(c.id)
            val t = JSONObject()
            above?.let { t.put("above", it) }
            below?.let { t.put("below", it) }
            o.put("target", t)
            list.put(o)
        }
        val root = JSONObject()
        root.put("coins", list)
        root.put("connected", connected)
        root.put("watching", serviceRunning)
        root.put("historyVersion", historyVersion)
        root.put("maxCoins", MAX_COINS)
        root.toString()
    }
}
