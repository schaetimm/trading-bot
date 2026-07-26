package io.cryptobot.app

import jakarta.annotation.PostConstruct
import jakarta.annotation.PreDestroy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

/**
 * Keeps every instrument's engine alive for the life of the process, each in its
 * own coroutine. If one engine throws, only that instrument restarts after a
 * short delay — the others keep running. Combined with `restart: always` on the
 * container, this is the 24/7 backbone.
 */
@Component
class BotRunner(private val runtimes: List<InstrumentRuntime>) {

    private val log = LoggerFactory.getLogger(javaClass)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @PostConstruct
    fun start() {
        runtimes.forEach { rt ->
            scope.launch {
                while (isActive) {
                    try {
                        rt.engine.run()
                    } catch (c: CancellationException) {
                        throw c
                    } catch (e: Exception) {
                        log.error("Engine [{}] crashed, restarting in 5s", rt.name, e)
                        delay(5_000)
                    }
                }
            }
        }
        log.info("Trading engines started: {}", runtimes.map { it.name })
    }

    @PreDestroy
    fun stop() {
        scope.cancel()
        log.info("Trading engines stopped")
    }
}
