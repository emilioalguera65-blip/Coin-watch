"""Coin Watch auto-trader. Run:  python bot.py
Practice (paper) mode by default. See README.md before switching to live."""
import csv
import json
import secrets
import sys
import threading
import time
from datetime import datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

from ai_filter import ai_approves
from broker import LiveBroker, PaperBroker
from market import fetch_candles
from strategy import should_buy, should_sell

HERE = Path(__file__).parent
LIVE_PHRASE = "I understand I can lose this money"
LOCK = threading.Lock()


def log(msg):
    line = f"{datetime.now():%Y-%m-%d %H:%M:%S}  {msg}"
    print(line, flush=True)
    with open(HERE / "bot.log", "a", encoding="utf-8") as f:
        f.write(line + "\n")


def load_config():
    cfg = json.loads((HERE / "config.json").read_text())
    if not cfg.get("status_server", {}).get("token"):
        cfg.setdefault("status_server", {})["token"] = secrets.token_urlsafe(12)
        (HERE / "config.json").write_text(json.dumps(cfg, indent=2))
    return cfg


class Bot:
    def __init__(self, cfg):
        self.cfg = cfg
        self.live = cfg["mode"] == "live"
        if self.live and cfg.get("live_confirm") != LIVE_PHRASE:
            raise SystemExit(f'Live mode is locked. In config.json set "live_confirm" to exactly:\n'
                             f'  "{LIVE_PHRASE}"')
        self.broker = LiveBroker() if self.live else PaperBroker(cfg["fee_pct"])
        self.state_file = HERE / ("state_live.json" if self.live else "state_paper.json")
        self.trades_file = HERE / ("trades_live.csv" if self.live else "trades_paper.csv")
        self.state = self._load_state()
        self.last_prices = {}
        self.last_notes = {}

    # ---------- state ----------
    def _load_state(self):
        if self.state_file.exists():
            return json.loads(self.state_file.read_text())
        return {"cash": self.cfg["paper_starting_cash"], "positions": {}, "paused": False,
                "realized_total": 0.0, "fees_total": 0.0, "wins": 0, "losses": 0,
                "day": "", "realized_today": 0.0, "halted_today": False}

    def save(self):
        tmp = self.state_file.with_suffix(".tmp")
        tmp.write_text(json.dumps(self.state, indent=2))
        tmp.replace(self.state_file)

    def _roll_day(self):
        today = datetime.now().strftime("%Y-%m-%d")
        if self.state["day"] != today:
            self.state.update(day=today, realized_today=0.0, halted_today=False)

    def _record(self, row):
        new = not self.trades_file.exists()
        with open(self.trades_file, "a", newline="", encoding="utf-8") as f:
            w = csv.DictWriter(f, fieldnames=["time", "product", "side", "qty", "price",
                                              "usd", "fee", "pnl", "reason"])
            if new:
                w.writeheader()
            w.writerow(row)

    # ---------- safety ----------
    def can_open(self):
        r = self.cfg["risk"]
        if self.state["paused"] or (HERE / "PAUSE").exists():
            return False, "paused"
        if self.state["halted_today"]:
            return False, "daily loss limit hit — resumes tomorrow"
        if len(self.state["positions"]) >= r["max_open_positions"]:
            return False, "max open positions"
        return True, ""

    def trade_size(self):
        r = self.cfg["risk"]
        usd = min(r["trade_usd"], r["max_trade_usd"])
        cash = self.broker.usd_balance() if self.live else self.state["cash"]
        if cash < usd:
            return 0.0
        return usd

    # ---------- trading ----------
    def open_position(self, pid, price, reason):
        usd = self.trade_size()
        if usd <= 0:
            self.last_notes[pid] = "not enough cash for a trade"
            return
        fill = self.broker.buy(pid, usd, price)
        self.state["cash"] -= usd if not self.live else 0
        self.state["fees_total"] += fill["fee_usd"]
        self.state["positions"][pid] = {
            "qty": fill["qty"], "entry_price": fill["price"], "cost_usd": usd,
            "peak_price": fill["price"], "opened_at": time.time()}
        self._record({"time": datetime.now().isoformat(timespec="seconds"), "product": pid,
                      "side": "BUY", "qty": f"{fill['qty']:.8f}", "price": fill["price"],
                      "usd": f"{usd:.2f}", "fee": f"{fill['fee_usd']:.4f}", "pnl": "",
                      "reason": reason})
        log(f"BUY  {pid} ${usd:.2f} @ {fill['price']:.6f}  ({reason})")

    def close_position(self, pid, price, reason):
        pos = self.state["positions"][pid]
        fill = self.broker.sell(pid, pos["qty"], price)
        pnl = fill["proceeds_usd"] - pos["cost_usd"]
        if not self.live:
            self.state["cash"] += fill["proceeds_usd"]
        self.state["fees_total"] += fill["fee_usd"]
        self.state["realized_total"] += pnl
        self.state["realized_today"] += pnl
        self.state["wins" if pnl > 0 else "losses"] += 1
        del self.state["positions"][pid]
        self._record({"time": datetime.now().isoformat(timespec="seconds"), "product": pid,
                      "side": "SELL", "qty": f"{fill['qty']:.8f}", "price": fill["price"],
                      "usd": f"{fill['proceeds_usd']:.2f}", "fee": f"{fill['fee_usd']:.4f}",
                      "pnl": f"{pnl:.2f}", "reason": reason})
        log(f"SELL {pid} @ {fill['price']:.6f}  P/L ${pnl:+.2f}  ({reason})")
        if self.state["realized_today"] <= -abs(self.cfg["risk"]["daily_loss_limit_usd"]):
            self.state["halted_today"] = True
            log("Daily loss limit hit. No new buys until tomorrow.")

    def tick(self):
        self._roll_day()
        s = self.cfg["strategy"]
        for pid in self.cfg["products"]:
            try:
                candles = fetch_candles(pid, s["lookback_hours"] + s["rsi_period"] + 40)
                if not candles:
                    continue
                price = candles[-1]["close"]
                self.last_prices[pid] = price
                with LOCK:
                    pos = self.state["positions"].get(pid)
                    if pos:
                        pos["peak_price"] = max(pos.get("peak_price", price), price)
                        sell, why = should_sell(pos, price, time.time(), self.cfg)
                        if sell:
                            self.close_position(pid, price, why)
                        else:
                            chg = (price - pos["entry_price"]) / pos["entry_price"] * 100
                            self.last_notes[pid] = f"holding ({chg:+.1f}%)"
                        continue
                    ok, why = self.can_open()
                    if not ok:
                        self.last_notes[pid] = why
                        continue
                    buy, why, stats = should_buy(candles, self.cfg)
                    self.last_notes[pid] = why
                    if buy:
                        approved, ai_why = ai_approves(pid, stats, self.cfg)
                        if approved:
                            self.open_position(pid, price, why if ai_why == "AI filter off" else f"{why}; {ai_why}")
                        else:
                            self.last_notes[pid] = f"skipped: {ai_why}"
                            log(f"SKIP {pid}: {ai_why}")
            except Exception as e:  # noqa: BLE001 — keep running on any one-coin error
                log(f"Error on {pid}: {e}")
        with LOCK:
            self.save()

    def status(self):
        with LOCK:
            st = self.state
            open_value = sum(p["qty"] * self.last_prices.get(k, p["entry_price"])
                             for k, p in st["positions"].items())
            return {
                "mode": "LIVE" if self.live else "PRACTICE",
                "paused": st["paused"] or (HERE / "PAUSE").exists(),
                "halted_today": st["halted_today"],
                "cash": round(st["cash"], 2) if not self.live else None,
                "open_positions_value": round(open_value, 2),
                "starting_cash": self.cfg["paper_starting_cash"],
                "realized_total": round(st["realized_total"], 2),
                "realized_today": round(st["realized_today"], 2),
                "fees_total": round(st["fees_total"], 2),
                "wins": st["wins"], "losses": st["losses"],
                "positions": st["positions"],
                "prices": self.last_prices, "notes": self.last_notes,
                "updated": datetime.now().isoformat(timespec="seconds"),
            }

    def recent_trades(self, n=30):
        if not self.trades_file.exists():
            return []
        with open(self.trades_file, newline="", encoding="utf-8") as f:
            rows = list(csv.DictReader(f))
        return rows[-n:][::-1]

    def run(self):
        log(f"Started in {'LIVE' if self.live else 'PRACTICE'} mode: {', '.join(self.cfg['products'])}")
        while True:
            self.tick()
            time.sleep(self.cfg["check_every_seconds"])


# ---------- tiny remote control for Coin Watch (same Wi-Fi) ----------
def start_status_server(bot):
    sc = bot.cfg["status_server"]
    if not sc.get("enabled"):
        return

    class H(BaseHTTPRequestHandler):
        def _ok(self):
            q = parse_qs(urlparse(self.path).query)
            return q.get("token", [""])[0] == sc["token"]

        def _send(self, code, obj):
            body = json.dumps(obj).encode()
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def do_GET(self):
            if not self._ok():
                return self._send(403, {"error": "bad token"})
            path = urlparse(self.path).path
            if path == "/status":
                return self._send(200, bot.status())
            if path == "/trades":
                return self._send(200, bot.recent_trades())
            self._send(404, {"error": "not found"})

        def do_POST(self):
            if not self._ok():
                return self._send(403, {"error": "bad token"})
            path = urlparse(self.path).path
            if path in ("/pause", "/resume"):
                with LOCK:
                    bot.state["paused"] = path == "/pause"
                    bot.save()
                log(f"{'Paused' if path == '/pause' else 'Resumed'} from remote")
                return self._send(200, {"paused": bot.state["paused"]})
            self._send(404, {"error": "not found"})

        def log_message(self, *a):
            pass

    srv = ThreadingHTTPServer(("0.0.0.0", sc["port"]), H)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    log(f"Remote control on port {sc['port']}  (token: {sc['token']})")


if __name__ == "__main__":
    bot = Bot(load_config())
    start_status_server(bot)
    try:
        if "--once" in sys.argv:
            bot.tick()
            print(json.dumps(bot.status(), indent=2))
        else:
            bot.run()
    except KeyboardInterrupt:
        bot.save()
        log("Stopped.")
