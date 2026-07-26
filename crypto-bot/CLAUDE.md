# CLAUDE.md

Project memory for Claude Code. Read this before making changes.

## What this is

A 24/7 crypto trading bot in Kotlin / Spring Boot on a hexagonal (ports &
adapters) core. Ships with a paper-trading adapter so it runs end-to-end with no
real exchange. A self-contained dashboard at `/` monitors it and exposes a kill
switch.

## Commands

- `./gradlew bootRun` — run locally; dashboard at http://localhost:8080
- `./gradlew test` — run tests
- `./gradlew bootJar` — build the runnable jar (`build/libs/crypto-bot-0.1.0.jar`)
- `docker compose up -d --build` — run as an always-on container
- If there is no `gradlew`, generate it once: `gradle wrapper --gradle-version 8.10`

## Architecture

The package layout is the module boundary. `core` must stay framework-free.

```
core/domain    value types: Tick, Order, Position, Signal, AccountState
core/port      MarketDataPort · ExecutionPort · StateStore  (the seams)
core/strategy  Strategy interface + sample SmaCrossoverStrategy
core/risk      RiskManager (mandatory gate) + KillSwitch
core/engine    TradingEngine pipeline + PositionSizer
adapter/paper  simulated market + execution + in-memory store
app            Spring wiring (BotConfig), REST API, BotRunner, dashboard
```

Pipeline: `tick → strategy → signal → sizing → RISK GATE → execution → fill`.
The engine runs as a coroutine started by `BotRunner` and auto-restarts on crash.

## Invariants — do not break these

1. **Every order passes through `RiskManager.evaluate` before execution.** Never
   call `ExecutionPort.place` directly from a strategy or controller.
2. **`core/` imports nothing from Spring or any exchange SDK.** Dependencies
   point inward only. Adapters depend on core, never the reverse.
3. **The kill switch is honored everywhere.** `RiskManager` checks it first; do
   not add code paths that trade while it is armed.
4. **Orders are idempotent** via `clientOid`. Preserve that on any retry logic.
5. **The exchange is the source of truth.** On startup, reconcile from
   `fetchAccount`/`fetchPositions`; never trust local state over the exchange.
6. **Never log, print, commit, or hardcode API keys/secrets.** Secrets come from
   environment variables only. Default mode stays `demo`.

## Adding a live exchange (the main extension point)

Implement `ExecutionPort` and `MarketDataPort` for the exchange (e.g.
`BitgetExecutionPort`, `KrakenExecutionPort` under `adapter/`), then swap the
`@Bean`s in `app/config/BotConfig.kt`. Core, risk, and dashboard stay unchanged.
The XChange library (`xchange-kraken`, `xchange-stream-bitget`) can back these if
you don't want to hand-roll REST/WS clients. Grant API keys **trade + read
only — never withdrawal** and set an IP allow-list.

## Conventions

- Kotlin official style; prefer immutable `val` and data classes.
- Money/quantities are `BigDecimal`, never `Double`, outside the paper sim.
- New config goes in `BotProperties` + `application.yml` (relaxed binding).
- Keep strategies pure: no I/O, no exchange calls inside `Strategy.onTick`.
- This is a learning scaffold; flag (don't silently add) anything that increases
  real-money risk, e.g. raising leverage or loosening risk limits.
