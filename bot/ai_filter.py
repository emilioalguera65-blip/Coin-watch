"""Optional AI second opinion. It can only VETO a buy, never start one.
If anything goes wrong (no key, network error, odd answer) the buy is skipped — fail safe."""
import json
import os
import urllib.request


def ai_approves(product_id, stats, cfg):
    ai = cfg.get("ai_filter", {})
    if not ai.get("enabled"):
        return True, "AI filter off"
    key = os.getenv("ANTHROPIC_API_KEY")
    if not key:
        return False, "AI filter on but ANTHROPIC_API_KEY not set — skipping buy"

    prompt = (
        "You are a cautious risk checker for a small crypto trading bot. The bot's rules "
        f"want to BUY {product_id}. Current data:\n"
        f"- price: {stats['price']:.6f}\n- recent high: {stats['recent_high']:.6f}\n"
        f"- drop from high: {stats['dip_pct']:.1f}%\n- RSI(14): {stats['rsi']:.0f}\n"
        f"- 24h change: {stats['change_24h_pct']:+.1f}%\n\n"
        "Say SKIP if this looks like a crash still in progress (falling knife) or the data "
        "looks abnormal; otherwise BUY. Reply with JSON only: "
        '{"decision": "BUY" or "SKIP", "reason": "<short reason>"}'
    )
    body = json.dumps({
        "model": ai.get("model", "claude-haiku-5-5"),
        "max_tokens": 150,
        "messages": [{"role": "user", "content": prompt}],
    }).encode()
    req = urllib.request.Request(
        "https://api.anthropic.com/v1/messages", data=body, method="POST",
        headers={"x-api-key": key, "anthropic-version": "2023-06-01",
                 "content-type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            text = json.loads(r.read().decode())["content"][0]["text"]
        start, end = text.find("{"), text.rfind("}")
        answer = json.loads(text[start:end + 1])
        ok = str(answer.get("decision", "")).upper() == "BUY"
        return ok, f"AI: {answer.get('reason', '')}"
    except Exception as e:  # noqa: BLE001
        return False, f"AI check failed ({e}) — skipping buy"
