"""Order execution. PaperBroker = fake money. LiveBroker = real Coinbase orders."""
import math
import os
import time
import uuid


class PaperBroker:
    """Simulates fills at the current price and charges the same fee Coinbase would."""
    live = False

    def __init__(self, fee_pct):
        self.fee = fee_pct / 100

    def buy(self, product_id, usd, price):
        fee = usd * self.fee
        qty = (usd - fee) / price
        return {"qty": qty, "price": price, "cost_usd": usd, "fee_usd": fee}

    def sell(self, product_id, qty, price):
        gross = qty * price
        fee = gross * self.fee
        return {"qty": qty, "price": price, "proceeds_usd": gross - fee, "fee_usd": fee}


def _d(resp):
    return resp.to_dict() if hasattr(resp, "to_dict") else resp


class LiveBroker:
    """Places real market orders via the official coinbase-advanced-py SDK."""
    live = True

    def __init__(self):
        from coinbase.rest import RESTClient  # pip install coinbase-advanced-py
        key, secret = os.getenv("COINBASE_API_KEY"), os.getenv("COINBASE_API_SECRET")
        if not key or not secret:
            raise SystemExit("Set COINBASE_API_KEY and COINBASE_API_SECRET first (see README).")
        self.client = RESTClient(api_key=key, api_secret=secret.replace("\\n", "\n"))
        self._increments = {}

    def usd_balance(self):
        total = 0.0
        for a in _d(self.client.get_accounts(limit=250)).get("accounts", []):
            if a.get("currency") == "USD":
                total += float(a["available_balance"]["value"])
        return total

    def _base_increment(self, product_id):
        if product_id not in self._increments:
            p = _d(self.client.get_product(product_id))
            self._increments[product_id] = float(p["base_increment"])
        return self._increments[product_id]

    def _wait_fill(self, order_id):
        for _ in range(20):
            o = _d(self.client.get_order(order_id))["order"]
            if o["status"] in ("FILLED", "CANCELLED", "EXPIRED", "FAILED"):
                return o
            time.sleep(1)
        return o

    def _place(self, fn, **kw):
        resp = _d(fn(client_order_id=str(uuid.uuid4()), **kw))
        if not resp.get("success"):
            raise RuntimeError(f"Order rejected: {resp.get('error_response') or resp}")
        order_id = resp.get("success_response", {}).get("order_id") or resp.get("order_id")
        o = self._wait_fill(order_id)
        if o["status"] != "FILLED":
            raise RuntimeError(f"Order {order_id} not filled: {o['status']}")
        return o

    def buy(self, product_id, usd, price):
        o = self._place(self.client.market_order_buy, product_id=product_id,
                        quote_size=f"{usd:.2f}")
        qty = float(o["filled_size"])
        fee = float(o.get("total_fees") or 0)
        return {"qty": qty, "price": float(o["average_filled_price"]),
                "cost_usd": usd, "fee_usd": fee}

    def sell(self, product_id, qty, price):
        inc = self._base_increment(product_id)
        decimals = max(0, -int(math.floor(math.log10(inc))))
        size = math.floor(qty / inc) * inc
        o = self._place(self.client.market_order_sell, product_id=product_id,
                        base_size=f"{size:.{decimals}f}")
        filled = float(o["filled_size"])
        avg = float(o["average_filled_price"])
        fee = float(o.get("total_fees") or 0)
        return {"qty": filled, "price": avg, "proceeds_usd": filled * avg - fee, "fee_usd": fee}
