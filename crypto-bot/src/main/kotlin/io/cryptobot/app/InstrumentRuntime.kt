package io.cryptobot.app

import io.cryptobot.core.engine.TradingEngine
import io.cryptobot.core.port.StateStore
import io.cryptobot.core.risk.KillSwitch

/** One independent trading pipeline (own engine, kill switch, fill history) for a single instrument. */
data class InstrumentRuntime(
    val name: String,
    val engine: TradingEngine,
    val killSwitch: KillSwitch,
    val stateStore: StateStore,
)
