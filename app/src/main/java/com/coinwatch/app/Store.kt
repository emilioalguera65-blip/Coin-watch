package com.coinwatch.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Settings and the up/dip history, saved on the phone. */
class Store(ctx: Context) {
    private val p = ctx.applicationContext.getSharedPreferences("coinwatch", Context.MODE_PRIVATE)

    var threshold: Double
        get() = p.getString("thr", "1")?.toDoubleOrNull() ?: 1.0
        set(v) { p.edit().putString("thr", v.toString()).apply() }

    var alertsOn: Boolean
        get() = p.getBoolean("alerts", true)
        set(v) { p.edit().putBoolean("alerts", v).apply() }

    fun pivot(id: String): Double? = p.getString("pv_$id", null)?.toDoubleOrNull()

    fun setPivot(id: String, v: Double) {
        p.edit().putString("pv_$id", v.toString()).apply()
    }

    fun historyJson(): String = synchronized(LOCK) { p.getString("hist", "[]") ?: "[]" }

    fun addEvent(e: JSONObject) = synchronized(LOCK) {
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

    fun clearHistory() = synchronized(LOCK) {
        p.edit().putString("hist", "[]").apply()
        Hub.historyVersion++
    }

    companion object {
        private val LOCK = Any()
        private const val MAX = 500
    }
}
