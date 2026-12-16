package cat.inslaferreria.tello.server

import cat.inslaferreria.tello.common.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Manté el dron en l'aire mentre vola.
 *
 * El Tello aterra sol si passa 15 s sense rebre cap ordre. Mentre el dron vola i
 * fa més de [intervalMs] que no s'ha enviat res, aquesta corrutina envia `battery?`,
 * una ordre de lectura que no mou el dron però reinicia el seu comptador de seguretat.
 *
 * La seguretat no es perd: si no hi ha cap pilot actiu, el [Watchdog] continua
 * aterrant el dron al cap de 10 s, i si es perd la comunicació, també.
 */
class DroneKeepAlive(
    private val scope: CoroutineScope,
    private val drone: DroneLink,
    private val intervalMs: Long = 10_000,
    private val checkIntervalMs: Long = 1_000,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private var job: Job? = null

    fun start() {
        job = scope.launch {
            Log.info(TAG, "Manteniment actiu: senyal al dron cada ${intervalMs / 1000} s mentre vola")
            while (isActive) {
                delay(checkIntervalMs)
                if (!drone.flying.get()) continue
                if (clock() - drone.lastCommandAt.get() < intervalMs) continue
                try {
                    val battery = drone.send("battery?")
                    Log.debug(TAG, "Senyal de manteniment enviat (bateria $battery%)")
                } catch (e: Exception) {
                    Log.warn(TAG, "El dron no ha respost al senyal de manteniment: ${e.message}")
                }
            }
        }
    }

    fun stop() {
        job?.cancel()
    }

    private companion object {
        const val TAG = "KEEPALIVE"
    }
}
