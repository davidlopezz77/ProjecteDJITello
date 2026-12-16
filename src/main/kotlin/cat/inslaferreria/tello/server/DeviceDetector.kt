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

                val buffer = ByteArray(256)
                val packet = DatagramPacket(buffer, buffer.size)
                socket.receive(packet)
                val response = String(packet.data, 0, packet.length, StandardCharsets.US_ASCII).trim()
                Log.info(TAG, "Resposta del dispositiu: '$response'")
                response.equals("ok", ignoreCase = true)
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
