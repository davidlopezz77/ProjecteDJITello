package cat.inslaferreria.tello.server

import cat.inslaferreria.tello.common.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.InetAddress
import java.nio.charset.StandardCharsets

/**
 * RA1 - Auto-deteccio de maquinari.
 *
 * Envia l'ordre `command` a la IP fixa del Tello (192.168.10.1:8889) amb un
 * temps d'espera curt. Si respon `ok`, hi ha un dron real a la xarxa Wi-Fi.
 */
class DeviceDetector(
    private val host: String,
    private val port: Int,
    private val timeoutMs: Int,
    /** Port local: ha de ser el mateix que fara servir despres el DroneLink. */
    private val localPort: Int = 0,
) {
    suspend fun isRealDronePresent(): Boolean = withContext(Dispatchers.IO) {
        Log.info(TAG, "Comprovant si hi ha un Tello real a $host:$port (timeout $timeoutMs ms)...")
        try {
            DroneLink.bindSocket(localPort).use { socket ->
                socket.soTimeout = timeoutMs
                val payload = "command".toByteArray(StandardCharsets.US_ASCII)
                socket.send(DatagramPacket(payload, payload.size, InetAddress.getByName(host), port))

                // El Tello pot enviar primer paquets binaris interns abans del "ok".
                // Qualsevol resposta que vingui de la IP del dron vol dir que hi es.
                val target = InetAddress.getByName(host)
                val buffer = ByteArray(1024)
                while (true) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    if (packet.address != target) continue
                    val text = DroneLink.textOrNull(packet)
                    Log.info(TAG, "Resposta del dispositiu: ${text?.let { "'$it'" } ?: "(paquet binari del Tello)"}")
                    return@use true
                }
                @Suppress("UNREACHABLE_CODE")
                false
            }
        } catch (e: Exception) {
            // Timeout, xarxa inaccessible, etc.: no hi ha cap Tello disponible.
            Log.info(TAG, "Cap Tello real detectat (${e::class.simpleName}).")
            false
        }
    }

    private companion object {
        const val TAG = "DETECT"
    }
}
