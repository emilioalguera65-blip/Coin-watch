package com.coinwatch.app

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** Settings, coins, holdings, price alerts and history, saved on the phone. */
object Store {
    private lateinit var p: SharedPreferences
    private val LOCK = Any()
    private const val MAX = 500

    // cached so the price feed can read them on every tick
    @Volatile private var holdings = JSONObject()
    @Volatile private var targets = JSONObject()

    fun init(ctx: Context) {
        synchronized(LOCK) {
            if (::p.isInitialized) return
            p = ctx.applicationContext.getSharedPreferences("coinwatch", Context.MODE_PRIVATE)
            holdings = parseObj(p.getString("hold", null))
            targets = parseObj(p.getString("targets", null))
        }
        Hub.load()
    }

    private fun parseObj(s: String?): JSONObject =
        try { if (s == null) JSONObject() else JSONObject(s) } catch (e: Exception) { JSONObject() }

    // ---------- settings ----------

    var threshold: Double
        get() = p.getString("thr", "1")?.toDoubleOrNull() ?: 1.0
        set(v) { p.edit().putString("thr", v.toString()).apply() }

    var alertsOn: Boolean
        get() = p.getBoolean("alerts", true)
        set(v) { p.edit().putBoolean("alerts", v).apply() }

    // ---------- trading bot connection (PC on the same Wi-Fi) ----------

    var botUrl: String
        get() = p.getString("botUrl", "") ?: ""
        set(v) { p.edit().putString("botUrl", v).apply() }

    var botToken: String
        get() = p.getString("botToken", "") ?: ""
        set(v) { p.edit().putString("botToken", v).apply() }

    // ---------- schedule settings (big moves, daily checks, quiet hours, weekly summary) ----------

    private val DEFAULTS = linkedMapOf(
        "bigOn" to "1", "bigPct" to "5",
        "dailyOn" to "0", "morning" to "08:00", "evening" to "21:00",
        "quietOn" to "1", "quietStart" to "23:00", "quietEnd" to "07:00",
        "weeklyOn" to "1",
    )

    fun cfg(key: String): String = p.getString("cfg_$key", DEFAULTS[key] ?: "") ?: (DEFAULTS[key] ?: "")

    /** Only known settings can be changed from the screen. */
    fun setCfg(key: String, value: String): Boolean {
        if (!DEFAULTS.containsKey(key)) return false
        val v = value.trim()
        val ok = when (key) {
            "morning", "evening", "quietStart", "quietEnd" -> Regex("^([01]\\d|2[0-3]):[0-5]\\d$").matches(v)
            "bigPct" -> (v.toDoubleOrNull() ?: 0.0) > 0
            else -> v == "1" || v == "0"
        }
        if (ok) p.edit().putString("cfg_$key", v).apply()
        return ok
    }

    fun cfgJson(): String {
        val o = JSONObject()
        for (k in DEFAULTS.keys) o.put(k, cfg(k))
        return o.toString()
    }

    fun on(key: String): Boolean = cfg(key) == "1"

    fun toMin(hhmm: String): Int {
        val parts = hhmm.split(":")
        return (parts.getOrNull(0)?.toIntOrNull() ?: 0) * 60 + (parts.getOrNull(1)?.toIntOrNull() ?: 0)
    }

    fun nowMin(): Int {
        val c = java.util.Calendar.getInstance()
        return c.get(java.util.Calendar.HOUR_OF_DAY) * 60 + c.get(java.util.Calendar.MINUTE)
    }

    fun inQuiet(): Boolean {
        if (!on("quietOn")) return false
        val s = toMin(cfg("quietStart"))
        val e = toMin(cfg("quietEnd"))
        val m = nowMin()
        return if (s <= e) m in s until e else (m >= s || m < e)
    }

    /** Remembers when a scheduled message was last sent, so it goes out once. */
    fun mark(key: String): String = p.getString("mark_$key", "") ?: ""
    fun setMark(key: String, v: String) { p.edit().putString("mark_$key", v).apply() }

    fun pivot(id: String): Double?= p.getString("pv_$id", null)?.toDoubleOrNull()

    fun setPivot(id: String, v: Double) {
        p.edit().putString("pv_$id", v.toString()).apply()
    }

    // ---------- coins ----------

    fun coins(): List<Coin> {
        val raw = p.getString("coins", null) ?: return Hub.DEFAULT
        return try {
            val a = JSONArray(raw)
            val out = ArrayList<Coin>()
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                out.add(Coin(o.getString("id"), o.getString("sym"), o.getString("name"), o.getInt("dp")))
            }
            if (out.isEmpty()) Hub.DEFAULT else out
        } catch (e: Exception) {
            Hub.DEFAULT
        }
    }

    fun saveCoins(list: List<Coin>) {
        val a = JSONArray()
        for (c in list) {
            a.put(JSONObject().put("id", c.id).put("sym", c.sym).put("name", c.name).put("dp", c.dp))
        }
        p.edit().putString("coins", a.toString()).apply()
    }

    // ---------- holdings: amount owned and average buy price ----------

    fun holding(id: String): Pair<Double, Double?>? {
        val o = holdings.optJSONObject(id) ?: return null
        val qty = o.optDouble("qty", Double.NaN)
        if (qty.isNaN() || qty <= 0) return null
        val cost = o.optDouble("cost", Double.NaN)
        return Pair(qty, if (cost.isNaN() || cost <= 0) null else cost)
    }

    fun setHolding(id: String, qty: Double?, cost: Double?) = synchronized(LOCK) {
        val all = JSONObject(holdings.toString())
        if (qty == null || qty <= 0) {
            all.remove(id)
        } else {
            val o = JSONObject().put("qty", qty)
            if (cost != null && cost > 0) o.put("cost", cost)
            all.put(id, o)
        }
        holdings = all
        p.edit().putString("hold", all.toString()).apply()
    }

    // ---------- price alerts: notify once when price goes above / below ----------

    fun target(id: String): Pair<Double?, Double?> {
        val o = targets.optJSONObject(id) ?: return Pair(null, null)
        val a = o.optDouble("above", Double.NaN)
        val b = o.optDouble("below", Double.NaN)
        return Pair(if (a.isNaN()) null else a, if (b.isNaN()) null else b)
    }

    fun setTarget(id: String, above: Double?, below: Double?) = synchronized(LOCK) {
        val all = JSONObject(targets.toString())
        val o = JSONObject()
        if (above != null && above > 0) o.put("above", above)
        if (below != null && below > 0) o.put("below", below)
        if (o.length() == 0) all.remove(id) else all.put(id, o)
        targets = all
        p.edit().putString("targets", all.toString()).apply()
    }

    fun clearTarget(id: String, which: String) {
        val (a, b) = target(id)
        if (which == "above") setTarget(id, null, b) else setTarget(id, a, null)
    }

    // ---------- history ----------

    fun historyJson(): String = synchronized(LOCK) { p.getString("hist", "[]") ?: "[]" }

    fun addEvent(e: JSONObject) {
        synchronized(LOCK) {
            val old = try { JSONArray(p.getString("hist", "[]")) } catch (x: Exception) { JSONArray() }
            val out = JSONArray()
            out.put(e)
            var i = 0
            while (i < old.length() && out.length() < MAX) {
                out.put(old.get(i))
                i++
            }
            p.edit().putString("hist", out.toString()).apply()
            Hub.historyVersion++
        }
    }

    fun clearHistory() {
        synchronized(LOCK) {
            p.edit().putString("hist", "[]").apply()
            Hub.historyVersion++
        }
    }
}
