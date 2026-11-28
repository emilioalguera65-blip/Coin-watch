"""Coinbase public market data (no API key needed)."""
import json
import time
import urllib.request

BASE = "https://api.coinbase.com/api/v3/brokerage/market/products"
GRANULARITY = {"ONE_HOUR": 3600}


def _get(url):
    req = urllib.request.Request(url, headers={"User-Agent": "coinwatch-bot/1.0"})
    with urllib.request.urlopen(req, timeout=20) as r:
        return json.loads(r.read().decode())


def fetch_candles(product_id, hours, end_ts=None):
    """Hourly candles, oldest -> newest. Pages automatically (Coinbase max 350 per call)."""
    end_ts = int(end_ts or time.time())
    start_ts = end_ts - hours * 3600
    out = {}
    chunk = 300 * 3600
    cur_end = end_ts
    while cur_end > start_ts:
        cur_start = max(start_ts, cur_end - chunk)
        url = (f"{BASE}/{product_id}/candles?start={cur_start}&end={cur_end}"
               f"&granularity=ONE_HOUR")
        data = _get(url)
        for c in data.get("candles", []):
            ts = int(c["start"])
            out[ts] = {
                "start": ts,
                "open": float(c["open"]),
                "high": float(c["high"]),
                "low": float(c["low"]),
                "close": float(c["close"]),
                "volume": float(c["volume"]),
            }
        cur_end = cur_start
        time.sleep(0.25)  # be polite to the API
    return [out[k] for k in sorted(out)]
