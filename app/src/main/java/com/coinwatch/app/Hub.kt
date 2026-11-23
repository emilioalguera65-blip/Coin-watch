package com.coinwatch.app

import org.json.JSONArray
import org.json.JSONObject

data class Coin(val id: String, val sym: String, val name: String, val dp: Int)

class CoinState {
    var price: Double? = null
    var open: Double? = null
    var high: Double? = null
    var low: Double? = null
    var closes: List<Double> = emptyList()   // hourly closes, oldest first
    var signal: Signal? = null
}

/** Shared live state between the background service and the screen. */
object Hub {
    val coins = listOf(
        Coin("XRP-USD", "XRP", "XRP", 4),
        Coin("SOL-USD", "SOL", "Solana", 2),
        Coin("ADA-USD", "ADA", "Cardano", 4),
    )
    val state: Map<String, CoinState> = coins.associate { it.id to CoinState() }

    @Volatile var connected = false
    @Volatile var serviceRunning = false
    @Volatile var historyVersion = 0
    @Volatile var listener: (() -> Unit)? = null

    fun changed() {
        listener?.invoke()
    }

    fun coin(id: String): Coin? = coins.firstOrNull { it.id == id }

    fun stateJson(): String = synchronized(this) {
        val list = JSONArray()
        for (c in coins) {
            val s = state.getValue(c.id)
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
            list.put(o)
        }
        val root = JSONObject()
        root.put("coins", list)
        root.put("connected", connected)
        root.put("watching", serviceRunning)
        root.put("historyVersion", historyVersion)
        root.toString()
    }
}
