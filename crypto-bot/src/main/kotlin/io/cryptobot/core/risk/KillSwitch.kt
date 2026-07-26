package io.cryptobot.core.risk

import java.time.Instant
import java.util.concurrent.atomic.AtomicReference

/**
 * Global safety interlock. While armed, the RiskManager rejects every order that would *take* risk.
 * Reduce-only orders still pass: an armed switch must not trap an open position with no way to
 * close it, take profit, or honour a stop — see RiskManager.evaluate.
 *
 * Arm it manually from the dashboard, or let the engine arm it automatically on a stale market feed,
 * repeated execution errors, or a breached loss limit.
 */
class KillSwitch {
    data class State(val armed: Boolean, val reason: String?, val since: Instant?)

    private val state = AtomicReference(State(armed = false, reason = null, since = null))

    fun arm(reason: String) {
        state.set(State(armed = true, reason = reason, since = Instant.now()))
    }

    fun disarm() {
        state.set(State(armed = false, reason = null, since = null))
    }

    fun isArmed(): Boolean = state.get().armed

    fun snapshot(): State = state.get()
}
