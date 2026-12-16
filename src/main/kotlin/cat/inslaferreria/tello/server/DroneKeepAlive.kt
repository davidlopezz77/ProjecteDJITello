package cat.inslaferreria.tello.server

import cat.inslaferreria.tello.common.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Mante el dron en l'aire mentre vola.
 *
 * El Tello aterra sol si passa 15 s sense rebre cap ordre. Mentre el dron vola i
 * fa mes de [intervalMs] que no s'ha enviat res, aquesta corrutina envia `command`,
 * que no mou el dron (ja es en mode SDK) pero reinicia el seu comptador de seguretat.
 * No es fa servir `battery?` perque, segons el SDK 3.0, no compta per a aquest comptador.
 *
 * La seguretat no es perd: si no hi ha cap pilot actiu, el [Watchdog] continua
 * aterrant el dron al cap de 10 s, i si es perd la comunicacio, tambe.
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
                    drone.send("command")
                    Log.debug(TAG, "Senyal de manteniment enviat")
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
