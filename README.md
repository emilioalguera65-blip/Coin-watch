# Coin Watch (Android)

Live XRP, Solana and Cardano prices from Coinbase, with buy/sell signals,
a history of ups and dips, and notifications that keep working when the app is closed.

## Get the app on your phone
1. Push this folder to a GitHub repo (branch `main`).
2. GitHub Actions builds the APK automatically (Actions tab, about 5 minutes).
3. On your Android phone open the repo's **Releases** page and tap `CoinWatch.apk`.
4. Allow "Install unknown apps" for your browser when asked, then install.
5. Open Coin Watch and allow notifications.

Each new push makes a new release that installs over the old one.

## How it works
- `CoinService.kt` – background service: Coinbase WebSocket for live prices, hourly candles every 5 min, move/signal detection, notifications.
- `Indicators.kt` – RSI(14), Bollinger Bands(20, 2), 20h vs 50h moving average → Buy zone / Sell zone / Hold.
- `Store.kt` – settings and the last 500 history events, saved on the phone.
- `MainActivity.kt` + `assets/index.html` – the screen (a WebView drawing what the service sends).

Signals are rules of thumb, not financial advice.

## Auto-trading bot (`bot/` folder)
A Coinbase trading bot that runs on a PC and shows up in the app's **Bot** tab.
It starts in practice mode (fake money, real prices). See `bot/README.md` to set it up.
Trading crypto can lose money. The bot's rules are not financial advice.
