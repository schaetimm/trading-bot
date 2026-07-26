package io.cryptobot.core.risk

import io.cryptobot.core.domain.AccountState
import io.cryptobot.core.domain.OrderRequest
import io.cryptobot.core.domain.PositionSide
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Clock
import java.time.LocalDate

data class RiskLimits(
    /** Max notional value (quantity * price) allowed for a single opening order. */
    val maxPositionValue: BigDecimal,
    val maxOpenPositions: Int,
    /** e.g. 0.05 = arm the kill switch once equity drops 5% below start-of-day. */
    val maxDailyLossPct: BigDecimal,
    /**
     * e.g. 0.10 = stop trading for the day once equity is 10% above start-of-day.
     * Zero disables the target entirely (the default), so an unset value never stops the bot.
     */
    val maxDailyProfitPct: BigDecimal = BigDecimal.ZERO,
)

sealed interface RiskDecision {
    data class Approved(val order: OrderRequest) : RiskDecision
    data class Rejected(val reason: String) : RiskDecision
}

/**
 * Outcome of the once-per-tick day check. Separate from [RiskDecision] because it is not about a
 * single order: the daily limits have to be evaluated even on ticks where the strategy holds, or a
 * profit target would only ever be noticed on the next signal — which might never come.
 */
sealed interface DayCheck {
    data object Continue : DayCheck

    /** Equity reached the daily profit target. The caller is expected to flatten and stand down. */
    data class ProfitTargetReached(val equity: BigDecimal, val changePct: BigDecimal) : DayCheck

    /** Equity fell through the daily loss limit. Trading stops; positions are left alone. */
    data class LossLimitHit(val equity: BigDecimal, val changePct: BigDecimal) : DayCheck
}

/**
 * The mandatory gate. Every order passes through here before it can reach the
 * exchange. The kill switch is checked first, then hard limits.
 */
class RiskManager(
    private val limits: RiskLimits,
    private val killSwitch: KillSwitch,
    /** UTC by default; injectable so the day rollover can be tested without waiting for midnight. */
    private val clock: Clock = Clock.systemUTC(),
) {
    @Volatile
    private var startOfDayEquity: BigDecimal? = null

    @Volatile
    private var currentDay: LocalDate? = null

    /**
     * Whether *this* class armed the kill switch for a daily limit. The rollover may only ever
     * disarm its own doing — a switch armed by the watchdog for a stale feed, or by hand from the
     * dashboard, must survive midnight untouched.
     */
    @Volatile
    private var armedByDayLimit = false

    /**
     * Rolls the trading day over and enforces the daily limits. Call once per tick.
     *
     * Two things were broken before this existed. `resetDay()` was never called by anything, so
     * "start of day" equity was really "equity at the first order after process start" — the daily
     * loss limit neither reset at midnight nor survived a restart meaningfully. And the limits were
     * only evaluated inside [evaluate], which the engine skips whenever the strategy holds, so a
     * threshold could be crossed and sit unnoticed indefinitely.
     *
     * At a UTC date change the reference equity is re-baselined and a kill switch armed by a
     * previous day's limit is released, so the bot resumes on its own the next day.
     */
    fun checkDay(account: AccountState): DayCheck {
        val today = LocalDate.now(clock)
        if (today != currentDay) {
            currentDay = today
            startOfDayEquity = account.equity
            if (armedByDayLimit) {
                killSwitch.disarm()
                armedByDayLimit = false
            }
            return DayCheck.Continue
        }

        val sod = startOfDayEquity ?: account.equity.also { startOfDayEquity = it }
        if (sod.signum() <= 0) return DayCheck.Continue
        val change = (account.equity - sod).divide(sod, 6, RoundingMode.HALF_UP)

        if (limits.maxDailyProfitPct.signum() > 0 && change >= limits.maxDailyProfitPct) {
            armForDay("daily profit target reached (+${change.movePointRight(2)}%)")
            return DayCheck.ProfitTargetReached(account.equity, change)
        }
        if (change.negate() >= limits.maxDailyLossPct) {
            armForDay("daily loss limit hit (${change.movePointRight(2)}%)")
            return DayCheck.LossLimitHit(account.equity, change)
        }
        return DayCheck.Continue
    }

    /**
     * Arms once per day-limit breach. Re-arming on every subsequent tick would override a manual
     * disarm — if the operator deliberately re-enables the bot after the target, that decision
     * stands until the next rollover.
     */
    private fun armForDay(reason: String) {
        if (armedByDayLimit) return
        killSwitch.arm(reason)
        armedByDayLimit = true
    }

    fun evaluate(order: OrderRequest, account: AccountState, lastPrice: BigDecimal): RiskDecision {
        // The kill switch stops the bot *taking* risk; it must never stop it *shedding* risk.
        // Blocking reduce-only orders here meant an armed switch — which the watchdog arms by
        // itself after 30s of stale feed — locked an open position in place with no way for the
        // bot to close it, take profit, or honour a stop. Reduce-only orders can only ever shrink
        // exposure, so they stay allowed; everything else stops dead as before.
        // Keep the daily bookkeeping current even when an order arrives before the tick check —
        // checkDay is idempotent within a day and arms at most once per breach.
        val day = checkDay(account)

        if (killSwitch.isArmed() && !order.reduceOnly) {
            return RiskDecision.Rejected("kill switch armed: ${killSwitch.snapshot().reason}")
        }
        // Reduce-only stays allowed past both daily limits: the moment a loss limit trips is
        // exactly when closing has to remain possible, and the profit target *wants* the close.
        if (day !is DayCheck.Continue && !order.reduceOnly) {
            return RiskDecision.Rejected(
                when (day) {
                    is DayCheck.ProfitTargetReached -> "daily profit target reached"
                    is DayCheck.LossLimitHit -> "daily loss limit hit"
                    DayCheck.Continue -> ""
                }
            )
        }

        // Reduce-only orders shrink risk, so they bypass exposure caps.
        if (!order.reduceOnly) {
            val notional = order.quantity * lastPrice
            if (notional > limits.maxPositionValue) {
                return RiskDecision.Rejected("notional $notional exceeds cap ${limits.maxPositionValue}")
            }
            // maxOpenPositions caps how many *different* symbols can be open at once —
            // adding to a position you already hold (a scale-in) isn't a new one, so it
            // must not be blocked by this gate. How many times a single position may be
            // scaled is the strategy's own responsibility, not this gate's.
            val alreadyHoldsSymbol = account.positions.any { it.symbol == order.symbol && it.side != PositionSide.FLAT }
            if (!alreadyHoldsSymbol) {
                val openCount = account.positions.count { it.side != PositionSide.FLAT }
                if (openCount >= limits.maxOpenPositions) {
                    return RiskDecision.Rejected("max open positions ($openCount) reached")
                }
            }
        }

        return RiskDecision.Approved(order)
    }

    /** Forces a fresh baseline on the next check — [checkDay] handles the normal midnight rollover. */
    fun resetDay() {
        startOfDayEquity = null
        currentDay = null
    }
}
