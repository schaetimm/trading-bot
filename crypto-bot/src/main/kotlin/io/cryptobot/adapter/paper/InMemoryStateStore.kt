package io.cryptobot.adapter.paper

import io.cryptobot.core.domain.Fill
import io.cryptobot.core.port.StateStore
import java.util.concurrent.ConcurrentLinkedDeque

/** Keeps the most recent fills in memory. Swap for a Postgres-backed store in production. */
class InMemoryStateStore : StateStore {

    private val fills = ConcurrentLinkedDeque<Fill>()

    override suspend fun recordFill(fill: Fill) {
        fills.addFirst(fill)
        while (fills.size > MAX_FILLS) fills.removeLast()
    }

    override suspend fun recentFills(limit: Int): List<Fill> = fills.take(limit)

    private companion object {
        const val MAX_FILLS = 500
    }
}
