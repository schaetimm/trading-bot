package io.cryptobot.app.api

import io.cryptobot.app.InstrumentRuntime
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api/control")
class ControlController(private val runtimes: List<InstrumentRuntime>) {

    data class KillSwitchRequest(val armed: Boolean, val reason: String? = null)

    @PostMapping("/kill-switch/{instrument}")
    fun setKillSwitch(@PathVariable instrument: String, @RequestBody body: KillSwitchRequest): ResponseEntity<Map<String, Any?>> {
        val rt = runtimes.firstOrNull { it.name == instrument }
            ?: return ResponseEntity.status(HttpStatus.NOT_FOUND).body(mapOf("error" to "unknown instrument: $instrument"))
        apply(rt, body)
        val s = rt.killSwitch.snapshot()
        return ResponseEntity.ok(mapOf("armed" to s.armed, "reason" to s.reason, "since" to s.since?.toString()))
    }

    /** Master stop/resume across every instrument at once. */
    @PostMapping("/kill-switch")
    fun setAllKillSwitches(@RequestBody body: KillSwitchRequest): Map<String, Any?> {
        runtimes.forEach { apply(it, body) }
        return mapOf("armed" to body.armed, "instruments" to runtimes.map { it.name })
    }

    private fun apply(rt: InstrumentRuntime, body: KillSwitchRequest) {
        if (body.armed) rt.killSwitch.arm(body.reason ?: "manual stop from dashboard") else rt.killSwitch.disarm()
    }

    /**
     * Closes the instrument's open position at market, now.
     *
     * The kill switch only stops the bot *opening* trades — it never closed anything, so there was
     * no way to get out from here at all; the only recourse was OKX's own UI. Reduce-only orders
     * pass the risk gate even while armed, so this works precisely when it is most needed.
     */
    @PostMapping("/flatten/{instrument}")
    suspend fun flatten(@PathVariable instrument: String): ResponseEntity<Map<String, Any?>> {
        val rt = runtimes.firstOrNull { it.name == instrument }
            ?: return ResponseEntity.status(HttpStatus.NOT_FOUND).body(mapOf("error" to "unknown instrument: $instrument"))
        return ResponseEntity.ok(mapOf("instrument" to instrument, "results" to rt.engine.flatten()))
    }
}
