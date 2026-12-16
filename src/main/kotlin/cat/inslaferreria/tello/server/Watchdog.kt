package cat.inslaferreria.tello.server

import cat.inslaferreria.tello.common.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * RA2 - Corrutina de vigilancia (watchdog).
 *
 * Cada [checkIntervalMs] comprova:
 * 1. **Perdua de comunicacio amb el dron**: si el dron vola i fa mes de
 *    [telemetryLossMs] que no arriba telemetria pel port 8890, intenta aterrar-lo.
 * 2. **Aterratge propi del dron**: si la telemetria diu que es a terra, s'actualitza l'estat.
 * 3. **Dron sense pilot**: si el dron vola i ningu te el torn durant
 *    [noPilotLandMs] (p. ex. el pilot s'ha desconnectat o el token ha caducat
 *    sense que hi hagi ningu a la cua), l'aterra automaticament.
 *
 * La revocacio del token als 60 s la fa el temporitzador del [TurnManager].
 */
class Watchdog(
    private val scope: CoroutineScope,
    private val drone: DroneLink,
    private val telemetry: TelemetryReceiver,
    private val turns: TurnManager,
    private val history: CommandHistory,
    private val telemetryLossMs: Long,
    private val noPilotLandMs: Long,
    private val checkIntervalMs: Long = 1_000,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private var job: Job? = null
    private var noPilotSince: Long? = null
    private var telemetryAlarm = false
    private var groundedChecks = 0

    fun start() {
        job = scope.launch {
            Log.info(TAG, "Watchdog actiu (perdua telemetria ${telemetryLossMs} ms, sense pilot ${noPilotLandMs} ms)")
            while (isActive) {
                delay(checkIntervalMs)
                runCatching { check() }.onFailure { Log.error(TAG, "Error al watchdog", it) }
            }
        }
    }

    private suspend fun check() {
        val now = clock()
        val flying = drone.flying.get()

        // 1) Comunicacio amb el dron
        val last = telemetry.lastReceivedAt.get()
        val silentFor = if (last == 0L) 0 else now - last
        if (silentFor > telemetryLossMs) {
            if (!telemetryAlarm) {
                telemetryAlarm = true
                Log.warn(TAG, "Sense telemetria del dron des de fa ${silentFor / 1000} s: comunicacio perduda")
            }
            if (flying) emergencyLand("perdua de comunicacio amb el dron")
        } else if (telemetryAlarm) {
            telemetryAlarm = false
            Log.info(TAG, "Telemetria recuperada")
        }

        // 2) El dron ha aterrat pel seu compte (seguretat de 15 s del Tello, bateria...)
        val latest = telemetry.latest.value
        if (flying && latest != null && now - latest.receivedAt.toEpochMilli() < 2_000 && latest.height <= 0) {
            if (++groundedChecks >= 3) {
                Log.warn(TAG, "La telemetria indica que el dron ja es a terra: s'actualitza l'estat de vol")
                drone.flying.set(false)
                groundedChecks = 0
            }
        } else {
            groundedChecks = 0
        }

        // 3) Dron en vol sense pilot
        if (drone.flying.get() && turns.currentPilot() == null) {
            val since = noPilotSince ?: now.also { noPilotSince = it }
            if (now - since >= noPilotLandMs) {
                emergencyLand("dron en vol sense cap pilot actiu durant ${noPilotLandMs / 1000} s")
                noPilotSince = null
            }
        } else {
            noPilotSince = null
        }
    }

    private suspend fun emergencyLand(reason: String) {
        Log.warn(TAG, "Aterratge automatic: $reason")
        try {
            val response = drone.send("land")
            history.record("watchdog", "system", "land", CommandStatus.EXECUTED, "auto: $reason -> $response")
        } catch (e: Exception) {
            history.record("watchdog", "system", "land", CommandStatus.FAILED, "auto: $reason -> ${e.message}")
            Log.error(TAG, "No s'ha pogut aterrar automaticament", e)
            // Si el dron no respon, el considerem a terra: el Tello aterra sol als 15 s sense ordres.
            drone.flying.set(false)
        }
    }

    fun stop() {
        job?.cancel()
    }

    private companion object {
        const val TAG = "WATCHDOG"
    }
}
