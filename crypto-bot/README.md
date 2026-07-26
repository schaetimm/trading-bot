# crypto-bot

A 24/7 crypto trading bot skeleton in Kotlin / Spring Boot, built on a
hexagonal (ports & adapters) core. Ships with a paper-trading adapter so it runs
end-to-end with **no real exchange**, plus a cockpit dashboard.

> Educational scaffold. Automated leveraged trading can lose money fast — keep
> the kill switch and risk gate in place and test in demo mode first.

## Run it

```bash
gradle wrapper --gradle-version 8.10   # once, if you don't have the wrapper
./gradlew bootRun
```

Then open **http://localhost:8080** for the dashboard. In demo mode the bot
trades a simulated random-walk price feed, so positions and fills appear within
a minute.

### Local run with the OKX account view

Started as above, the "OKX wallet" panel stays on *"Not connected"* even with a
filled-in `.env`: **`bootRun` does not read `.env`**. Nothing in the project
does — there's no dotenv dependency — so `OKX_API_KEY` and friends fall back to
empty, `okxRestClient()` returns null, and `/api/okx/account` reports
`connected: false`. Load the file into the environment yourself:

```bash
set -a && source .env && set +a && ./gradlew bootRun --no-daemon
```

`--no-daemon` is the part that's easy to miss. `bootRun` launches its JVM from
the Gradle **daemon** and inherits *that* process's environment, not your
shell's. A daemon started earlier without the variables keeps them missing no
matter how often you re-source `.env` — the fix looks broken when it isn't. If
you'd rather not pass the flag every time, kill the stale daemon once with
`./gradlew --stop` and start normally; the next daemon picks up the variables.

This only turns on the **read-only** account view — balances, equity and open
positions. `bot.mode` stays `demo`, execution still goes to the paper adapter,
and `OkxAccountReporter` never places or cancels an order. Watch the startup log
to confirm: it prints which credentials are missing when they are, and you
should **never** see `bot.mode=live` / `REAL ORDERS` unless you meant to.

## Architecture

The packages are the future module boundaries — `core` has **zero** Spring or
exchange imports, so you can split it into Gradle modules later without changes.

```
core/domain    value types: Tick, Order, Position, Signal, AccountState
core/port      MarketDataPort · ExecutionPort · StateStore  (the seams)
core/strategy  Strategy interface + sample SMA crossover
core/risk      RiskManager (the mandatory gate) + KillSwitch
core/engine    TradingEngine pipeline + PositionSizer
adapter/paper  simulated market + execution + in-memory store
app            Spring wiring, REST API, BotRunner, dashboard
```

Pipeline: `tick → strategy → signal → sizing → RISK GATE → execution → fill`.

Key safety patterns baked in: startup **reconciliation** (exchange is the source
of truth), **idempotent** orders via `clientOid`, a **risk gate** every order
must pass, a **watchdog** that arms the kill switch on a stale feed, and an
**auto-restarting** engine runner.

## Going live

Implement `ExecutionPort` and `MarketDataPort` for your exchange — e.g.
`BitgetExecutionPort` / `KrakenExecutionPort` — and swap the `@Bean`s in
`app/config/BotConfig.kt`. The core and dashboard don't change. The
[XChange](https://github.com/knowm/XChange) library covers both exchanges behind
one interface if you'd rather not hand-roll the REST/WS clients.

Inject API keys via environment variables (see `docker-compose.yml`), grant the
key **trade + read only — never withdrawal**, and set an IP allow-list.

## Deploy

```bash
./gradlew bootJar
docker compose up -d --build
```

`restart: always` plus the actuator health check keeps it up around the clock.

## Endpoints

- `GET  /api/status` — full state for the dashboard
- `POST /api/control/kill-switch` — `{ "armed": true }` to stop, `false` to resume
- `GET  /actuator/health` — container health probe
