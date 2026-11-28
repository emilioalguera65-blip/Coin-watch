# Coin Watch Auto-Trader

Trades XRP, SOL and ADA on Coinbase. **Starts in PRACTICE mode (fake money, real prices).**

## How it trades
- **Buys** when a coin drops 5%+ from its 48-hour high AND RSI is under 35 (oversold).
- **Sells** at +6% profit, −4% loss, a 2% trailing stop once it's up 3%, or after 72 hours.
- **Safety:** $100 practice money, $20 per trade (hard cap $25), max 3 open trades, stops buying for the day after $10 in losses.
- **Optional AI check:** Claude can veto a buy that looks like a crash still in progress. It can never start a trade.

All of these numbers are in `config.json`.

## Setup on the Gateway PC
1. Install Python 3.10+ from python.org (on Windows, tick "Add Python to PATH").
2. Put this folder somewhere, e.g. `C:\coinwatch-bot`.
3. Open a terminal in the folder and run:
   ```
   python backtest.py 90
   ```
   This tests the rules on the last 90 days of real prices. **If the bot loses to "buy & hold", don't go live.** Change the settings and test again.
4. Start practice mode:
   ```
   python bot.py
   ```
   Or double-click `start.bat` on Windows. Leave it running for 2–4 weeks. Trades go to `trades_paper.csv` and the log to `bot.log`.

## Pause / stop
- Create an empty file named `PAUSE` in the folder: no new buys (it still sells open trades).
- Ctrl+C stops the bot entirely.
- Remote control from your phone on the same Wi-Fi (for Coin Watch):
  - `GET  http://<PC-IP>:8787/status?token=<token>` — balances, trades, prices
  - `GET  http://<PC-IP>:8787/trades?token=<token>` — last 30 trades
  - `POST http://<PC-IP>:8787/pause?token=<token>` and `/resume`
  - In Coin Watch, open the **Bot** tab and enter the PC address and token.
  - The token prints when the bot starts and is saved in `config.json`.

## Going live (only after practice looks good)
1. On Coinbase, go to **Settings → API** (Coinbase Developer Platform) and create an API key with **View + Trade permission only. Do NOT enable Transfer/Withdraw.**
2. Install the SDK: `pip install coinbase-advanced-py`
3. Set your keys as environment variables (never put them in a file you share):
   - Windows: `setx COINBASE_API_KEY "organizations/.../apiKeys/..."` and
     `setx COINBASE_API_SECRET "-----BEGIN EC PRIVATE KEY-----\n...\n-----END EC PRIVATE KEY-----\n"`, then open a new terminal.
4. In `config.json` set `"mode": "live"` and `"live_confirm": "I understand I can lose this money"`.
5. Keep the USD in Coinbase at only what you're OK losing. The bot only trades the cash in the account.

## AI filter (optional)
Get an API key at console.anthropic.com, set `ANTHROPIC_API_KEY`, and set `"ai_filter": {"enabled": true}`. It costs fractions of a cent per check, and it only runs when the rules want to buy.

## Fees matter
Coinbase charges about **1.2% per market order** at the lowest volume tier, so about 2.4% for a round trip (check your tier and update `fee_pct`). That's why take-profit is 6%: smaller wins get eaten by fees.
