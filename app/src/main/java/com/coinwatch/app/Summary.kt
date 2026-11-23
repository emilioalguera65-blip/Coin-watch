package com.coinwatch.app

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs

/** Builds the weekly summary and the morning / evening price checks. */
object Summary {
    private const val WEEK_HOURS = 168
    private const val WEEK_MS = 7L * 24 * 3600 * 1000

    /** True once every coin has its hourly history loaded. */
    fun ready(): Boolean = Hub.coins.all { Hub.st(it.id).closes.size >= 2 && Hub.st(it.id).price != null }

    fun weekly(): JSONObject {
        val out = JSONObject()
        val coins = JSONArray()
        var portNow = 0.0
        var portStart = 0.0
        var hasPort = false
        var best: Pair<Coin, Double>? = null
        var worst: Pair<Coin, Double>? = null

        synchronized(Hub) {
            for (c in Hub.coins) {
                val st = Hub.st(c.id)
                val price = st.price ?: continue
                if (st.closes.size < 2) continue
                val start = st.closes.takeLast(WEEK_HOURS + 1).first()
                val hi = (st.highs.takeLast(WEEK_HOURS) + price).maxOrNull() ?: price
                val lo = (st.lows.takeLast(WEEK_HOURS) + price).minOrNull() ?: price
                val pct = (price / start - 1) * 100
                val o = JSONObject()
                    .put("id", c.id).put("sym", c.sym).put("dp", c.dp)
                    .put("start", start).put("price", price)
                    .put("high", hi).put("low", lo).put("pct", pct)
                    .put("signal", st.signal?.kind ?: "hold")
                Store.holding(c.id)?.let { (qty, _) ->
                    o.put("valueChange", qty * (price - start))
                    portNow += qty * price
                    portStart += qty * start
                    hasPort = true
                }
                coins.put(o)
                if (best == null || pct > best!!.second) best = Pair(c, pct)
                if (worst == null || pct < worst!!.second) worst = Pair(c, pct)
            }
        }
        out.put("coins", coins)
        best?.let { out.put("best", it.first.sym).put("bestPct", it.second) }
        worst?.let { out.put("worst", it.first.sym).put("worstPct", it.second) }
        if (hasPort) out.put("portfolio", portNow).put("portfolioChange", portNow - portStart)

        // what happened this week, from the history log
        val since = System.currentTimeMillis() - WEEK_MS
        val counts = mutableMapOf("up" to 0, "dn" to 0, "sg" to 0, "tg" to 0, "bg" to 0)
        val hits = JSONArray()
        try {
            val h = JSONArray(Store.historyJson())
            for (i in 0 until h.length()) {
                val e = h.getJSONObject(i)
                if (e.optLong("t") < since) continue
                val type = e.optString("type")
                counts[type] = (counts[type] ?: 0) + 1
                if (type == "tg") hits.put(e.optString("text"))
            }
        } catch (e: Exception) { }
        val co = JSONObject()
        counts.forEach { (k, v) -> co.put(k, v) }
        out.put("counts", co)
        out.put("alertsHit", hits)
        return out
    }

    private fun pct(v: Double) = (if (v >= 0) "+" else "−") + String.format(Locale.US, "%.1f%%", abs(v))
    private fun usd(v: Double) = (if (v >= 0) "+" else "−") + CoinService.money(abs(v), 2)

    fun weeklyText(o: JSONObject): Pair<String, String> {
        val lines = ArrayList<String>()
        val title = if (o.has("portfolio"))
            "Your week: portfolio ${CoinService.money(o.getDouble("portfolio"), 2)} (${usd(o.getDouble("portfolioChange"))})"
        else "Your crypto week"
        val coins = o.getJSONArray("coins")
        for (i in 0 until coins.length()) {
            val c = coins.getJSONObject(i)
            lines.add("${c.getString("sym")} ${pct(c.getDouble("pct"))} · now ${CoinService.money(c.getDouble("price"), c.getInt("dp"))} · ${signalWord(c.getString("signal"))}")
        }
        if (o.has("best") && coins.length() > 1) {
            lines.add("Best: ${o.getString("best")} ${pct(o.getDouble("bestPct"))} · Worst: ${o.getString("worst")} ${pct(o.getDouble("worstPct"))}")
        }
        val k = o.getJSONObject("counts")
        lines.add("${k.optInt("up")} ups · ${k.optInt("dn")} dips · ${k.optInt("sg")} signal changes · ${k.optInt("bg")} big moves · ${k.optInt("tg")} price alerts hit")
        return Pair(title, lines.joinToString("\n"))
    }

    fun dailyText(label: String): Pair<String, String> {
        val lines = ArrayList<String>()
        var total = 0.0
        var any = false
        synchronized(Hub) {
            for (c in Hub.coins) {
                val st = Hub.st(c.id)
                val p = st.price ?: continue
                val o = st.open
                val ch = if (o != null && o > 0) " (${pct((p / o - 1) * 100)} 24h)" else ""
                lines.add("${c.sym} ${CoinService.money(p, c.dp)}$ch · ${signalWord(st.signal?.kind ?: "hold")}")
                Store.holding(c.id)?.let { (qty, _) -> total += qty * p; any = true }
            }
        }
        val title = if (any) "$label: portfolio ${CoinService.money(total, 2)}" else label
        return Pair(title, lines.joinToString("\n"))
    }

    private fun signalWord(k: String) = when (k) {
        "buy" -> "Buy zone"
        "sell" -> "Sell zone"
        else -> "Hold"
    }
}
