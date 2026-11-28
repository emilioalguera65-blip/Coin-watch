"""Trading rules. Shared by the live bot and the backtester so both behave the same.

Entry: buy when a coin has dropped `dip_pct`% from its recent high AND RSI says it's oversold.
Exit:  sell at take-profit, stop-loss, trailing stop, or after max hold time.
"""


def rsi(closes, period=14):
    """Relative Strength Index (0-100). Below ~30-35 = oversold."""
    if len(closes) < period + 1:
        return 50.0
    gains, losses = 0.0, 0.0
    for i in range(1, period + 1):
        change = closes[i] - closes[i - 1]
        if change > 0:
            gains += change
        else:
            losses -= change
    avg_gain, avg_loss = gains / period, losses / period
    for i in range(period + 1, len(closes)):
        change = closes[i] - closes[i - 1]
        avg_gain = (avg_gain * (period - 1) + max(change, 0)) / period
        avg_loss = (avg_loss * (period - 1) + max(-change, 0)) / period
    if avg_loss == 0:
        return 100.0
    rs = avg_gain / avg_loss
    return 100 - 100 / (1 + rs)


def market_stats(candles, cfg):
    """Numbers the strategy (and the AI filter) look at. Candles are oldest -> newest."""
    s = cfg["strategy"]
    window = candles[-s["lookback_hours"]:]
    price = candles[-1]["close"]
    recent_high = max(c["high"] for c in window)
    closes = [c["close"] for c in candles]
    day_ago = candles[-25]["close"] if len(candles) >= 25 else candles[0]["close"]
    return {
        "price": price,
        "recent_high": recent_high,
        "dip_pct": (recent_high - price) / recent_high * 100 if recent_high else 0.0,
        "rsi": rsi(closes, s["rsi_period"]),
        "change_24h_pct": (price - day_ago) / day_ago * 100 if day_ago else 0.0,
    }


def should_buy(candles, cfg):
    s = cfg["strategy"]
    if len(candles) < max(s["lookback_hours"], s["rsi_period"] + 1):
        return False, "not enough price history yet", None
    st = market_stats(candles, cfg)
    if st["dip_pct"] < s["dip_pct"]:
        return False, f"dip {st['dip_pct']:.1f}% < {s['dip_pct']}%", st
    if st["rsi"] > s["rsi_max"]:
        return False, f"RSI {st['rsi']:.0f} > {s['rsi_max']}", st
    return True, f"dip {st['dip_pct']:.1f}% from high, RSI {st['rsi']:.0f}", st


def should_sell(position, price, now_ts, cfg):
    """position: {entry_price, peak_price, opened_at}. Returns (sell?, reason)."""
    s = cfg["strategy"]
    entry = position["entry_price"]
    change = (price - entry) / entry * 100
    if change >= s["take_profit_pct"]:
        return True, f"take profit +{change:.1f}%"
    if change <= -s["stop_loss_pct"]:
        return True, f"stop loss {change:.1f}%"
    peak = max(position.get("peak_price", entry), price)
    if s.get("trailing_stop_pct") and peak > entry * (1 + s["trailing_arm_pct"] / 100):
        drop_from_peak = (peak - price) / peak * 100
        if drop_from_peak >= s["trailing_stop_pct"]:
            return True, f"trailing stop ({change:+.1f}%)"
    held_hours = (now_ts - position["opened_at"]) / 3600
    if held_hours >= s["max_hold_hours"]:
        return True, f"max hold time ({change:+.1f}%)"
    return False, ""
