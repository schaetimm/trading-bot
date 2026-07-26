package io.cryptobot.core.engine

import io.cryptobot.core.domain.AccountState
import java.math.BigDecimal
import java.math.RoundingMode

/** Turns available balance into an order quantity for a given price. */
class PositionSizer(private val riskFractionPerTrade: BigDecimal) {

    /**
     * [biasMultiplier] scales the notional for a *fresh* entry — the slow
     * macro-liquidity bias (see [LiquidityBiasCalculator]). It defaults to 1.0
     * (no effect) and only ever shrinks or grows an order the strategy and risk
     * gate already approved; the notional still passes the risk cap afterwards.
     * A non-positive multiplier is treated as 1.0, so a misconfigured bias can
     * never silently zero out or invert sizing.
     */
    fun quantityFor(
        account: AccountState,
        price: BigDecimal,
        biasMultiplier: BigDecimal = BigDecimal.ONE,
    ): BigDecimal {
        if (price.signum() <= 0) return BigDecimal.ZERO
        val bias = if (biasMultiplier.signum() > 0) biasMultiplier else BigDecimal.ONE
        val notional = account.availableBalance * riskFractionPerTrade * bias
        return notional.divide(price, 6, RoundingMode.DOWN)
    }
}
