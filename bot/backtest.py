"""Test the strategy on past prices in seconds instead of waiting weeks.
Run:  python backtest.py            (last 90 days)
      python backtest.py 180        (last 180 days)
"""
import json
import sys
from pathlib import Path

from market import fetch_candles
from strategy import should_buy, should_sell

HERE = Path(__file__).parent


def backtest(candles, cfg):
    s, fee = cfg["strategy"], cfg["fee_pct"] / 100
    usd = min(cfg["risk"]["trade_usd"], cfg["risk"]["max_trade_usd"])
    warmup = s["lookback_hours"] + s["rsi_period"] + 1
    pos, trades = None, []
    for i in range(warmup, len(candles)):
        c = candles[i]
        price, now = c["close"], c["start"] + 3600
        if pos:
            pos["peak_price"] = max(pos["peak_price"], price)
            sell, why = should_sell(pos, price, now, cfg)
            if sell:
                proceeds = pos["qty"] * price * (1 - fee)
                trades.append({"pnl": proceeds - usd, "why": why})
                pos = None
            continue
        buy, _, _ = should_buy(candles[max(0, i - warmup - 40):i + 1], cfg)
        if buy:
            pos = {"qty": usd * (1 - fee) / price, "entry_price": price,
                   "peak_price": price, "opened_at": now}
    if pos:  # close anything still open at the end
        proceeds = pos["qty"] * candles[-1]["close"] * (1 - fee)
        trades.append({"pnl": proceeds - usd, "why": "end of test"})
    return trades


def report(pid, candles, trades, cfg):
    usd = min(cfg["risk"]["trade_usd"], cfg["risk"]["max_trade_usd"])
    total = sum(t["pnl"] for t in trades)
    wins = sum(1 for t in trades if t["pnl"] > 0)
    hold = (candles[-1]["close"] / candles[0]["close"] - 1) * usd
    print(f"\n{pid}  ({len(candles)//24} days)")
    print(f"  trades: {len(trades)}   wins: {wins}   losses: {len(trades) - wins}")
    print(f"  bot P/L after fees:        ${total:+.2f}")
    print(f"  just buying & holding ${usd:.0f}: ${hold:+.2f}")
    return total, hold


if __name__ == "__main__":
    days = int(sys.argv[1]) if len(sys.argv) > 1 else 90
    cfg = json.loads((HERE / "config.json").read_text())
    grand_bot = grand_hold = 0.0
    for pid in cfg["products"]:
        candles = fetch_candles(pid, days * 24)
        b, h = report(pid, candles, backtest(candles, cfg), cfg)
        grand_bot += b
        grand_hold += h
    print(f"\nTOTAL  bot: ${grand_bot:+.2f}   buy & hold: ${grand_hold:+.2f}")
    print("Past results don't guarantee future results.")
