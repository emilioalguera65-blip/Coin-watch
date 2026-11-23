package com.coinwatch.app

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/** kind is "buy", "sell" or "hold". */
data class Signal(val kind: String, val reasons: List<String>, val rsi: Double?)

object Indicators {

    fun sma(a: List<Double>, n: Int): Double? {
        if (a.size < n) return null
        return a.subList(a.size - n, a.size).average()
    }

    fun stdDev(a: List<Double>, n: Int): Double? {
        val m = sma(a, n) ?: return null
        var s = 0.0
        for (v in a.subList(a.size - n, a.size)) s += (v - m) * (v - m)
        return sqrt(s / n)
    }

    /** Wilder's RSI. */
    fun rsi(a: List<Double>, n: Int = 14): Double? {
        if (a.size < n + 1) return null
        var gain = 0.0
        var loss = 0.0
        for (i in 1..n) {
            val d = a[i] - a[i - 1]
            if (d > 0) gain += d else loss -= d
        }
        gain /= n
        loss /= n
        for (i in n + 1 until a.size) {
            val d = a[i] - a[i - 1]
            gain = (gain * (n - 1) + max(d, 0.0)) / n
            loss = (loss * (n - 1) + max(-d, 0.0)) / n
        }
        if (loss == 0.0) return 100.0
        return 100.0 - 100.0 / (1.0 + gain / loss)
    }

    /**
     * Scores RSI, Bollinger Bands and the 20h/50h average trend.
     * The live price replaces the close of the current (unfinished) hour.
     *
     * Buffer zone (hysteresis): `prev` is the signal the coin has now.
     * Lines that would change the signal must be crossed clearly; lines that
     * keep the current signal are a little easier to stay past. A price
     * hovering on a line then stays put, with no time delay on real moves.
     */
    fun analyse(closes: List<Double>, price: Double, prev: String? = null): Signal? {
        if (closes.isEmpty()) return null
        val a = closes.dropLast(1) + price
        val r = rsi(a)
        val m20 = sma(a, 20)
        val m50 = sma(a, 50)
        val d = stdDev(a, 20)

        // +1 = harder to reach (would change the signal), -1 = easier (keeps it)
        val bb = if (prev == "buy") -1.0 else 1.0
        val bs = if (prev == "sell") -1.0 else 1.0

        var score = 0
        val why = mutableListOf<String>()
        if (r != null) {
            when {
                r < 30 - 2 * bb -> { score += 2; why.add("RSI oversold") }
                r < 40 - 2 * bb -> { score += 1; why.add("RSI low") }
                r > 70 + 2 * bs -> { score -= 2; why.add("RSI overbought") }
                r > 60 + 2 * bs -> { score -= 1; why.add("RSI high") }
            }
        }
        if (m20 != null && d != null && d > 0) {
            if (price < m20 - (2 + 0.25 * bb) * d) { score += 1; why.add("below lower band") }
            if (price > m20 + (2 + 0.25 * bs) * d) { score -= 1; why.add("above upper band") }
        }
        if (m20 != null && m50 != null && m50 > 0) {
            val gap = (m20 - m50) / m50 * 100   // % gap between the averages
            if (gap > 0.1 * bb) { score += 1; why.add("uptrend (20h > 50h avg)") }
            else if (gap < -0.1 * bs) { score -= 1; why.add("downtrend (20h < 50h avg)") }
        }
        val kind = when {
            score >= 2 -> "buy"
            score <= -2 -> "sell"
            else -> "hold"
        }
        return Signal(kind, why, r)
    }
}
