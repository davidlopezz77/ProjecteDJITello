package cat.inslaferreria.tello.server

import cat.inslaferreria.tello.common.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class DroneException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * RA3 - Canal UDP Servidor -> Dron (port 8889).
 *
 * Es l'unic punt del broker que parla amb el dron. Un [Mutex] serialitza les
 * ordres: el Tello nomes processa una ordre alhora i aixi les respostes UDP
 * no es poden barrejar entre corrutines (pilot, watchdog, apagada...).
 */
class DroneLink(
    host: String,
    private val port: Int,
    /** Port local fix (0 = qualsevol). Amb el dron real ha de coincidir amb el de la deteccio. */
    localPort: Int = 0,
) : Closeable {

    private val address: InetAddress = InetAddress.getByName(host)
    private val socket = bindSocket(localPort)
    private val mutex = Mutex()

    /** Estat de vol segons les ordres acceptades pel dron. */
    val flying = AtomicBoolean(false)

    /** Instant (ms) de la darrera ordre enviada; el fa servir el manteniment de vol. */
    val lastCommandAt = AtomicLong(System.currentTimeMillis())

    val target = "$host:$port"

    /** Entra en mode SDK. Cal fer-ho abans de qualsevol altra ordre. */
    suspend fun enterSdkMode() {
        val response = send("command")
        if (!response.equals("ok", ignoreCase = true)) {
            throw DroneException("El dron no ha acceptat el mode SDK: '$response'")
        }
    }

    /**
     * Envia una ordre i retorna la resposta del dron.
     * Llensa [DroneException] si no hi ha resposta o el dron retorna un error.
     */
    suspend fun send(command: String): String = mutex.withLock {
        val response = withContext(Dispatchers.IO) {
            drainStaleResponses()
            val payload = command.toByteArray(StandardCharsets.UTF_8)
            socket.soTimeout = timeoutFor(command)
            socket.send(DatagramPacket(payload, payload.size, address, port))
            lastCommandAt.set(System.currentTimeMillis())
            Log.debug(TAG, "-> $command")

            val buffer = ByteArray(1024)
            var text: String? = null
            while (text == null) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (e: SocketTimeoutException) {
                    throw DroneException("Sense resposta del dron a '$command' (${socket.soTimeout} ms)", e)
                }
                // Els paquets binaris interns del Tello s'ignoren: esperem la resposta de text.
                text = textOrNull(packet)
            }
            text
        }
        Log.debug(TAG, "<- $response")

        if (response.startsWith("error", ignoreCase = true)) {
            throw DroneException("El dron ha respost '$response' a '$command'")
        }
        updateFlightState(command)
        response
    }

    /** Descarta respostes endarrerides d'ordres anteriors que van exhaurir el temps. */
    private fun drainStaleResponses() {
        socket.soTimeout = 1
        val buffer = ByteArray(1024)
        while (true) {
            try {
                socket.receive(DatagramPacket(buffer, buffer.size))
            } catch (_: SocketTimeoutException) {
                return
            }
        }
    }

    private fun updateFlightState(command: String) {
        when (command.substringBefore(' ').lowercase()) {
            "takeoff" -> flying.set(true)
            "land", "emergency" -> flying.set(false)
        }
    }

    private fun timeoutFor(command: String): Int = when (command.substringBefore(' ').lowercase()) {
        "takeoff", "land" -> 20_000
        "up", "down", "left", "right", "forward", "back", "cw", "ccw", "flip", "go", "curve" -> 15_000
        else -> 5_000
    }

    override fun close() {
        socket.close()
    }

    companion object {
        private const val TAG = "UDP-8889"

        /**
         * Retorna el contingut del paquet si es text llegible (resposta del SDK: "ok",
         * "error", un numero...). Retorna `null` si es un paquet binari intern del Tello.
         */
        fun textOrNull(packet: DatagramPacket): String? {
            if (packet.length == 0) return null
            for (i in packet.offset until packet.offset + packet.length) {
                val b = packet.data[i].toInt() and 0xFF
                if (b != 9 && b != 10 && b != 13 && (b < 32 || b > 126)) return null
            }
            return String(packet.data, packet.offset, packet.length, StandardCharsets.US_ASCII).trim()
        }

        /** Crea un socket UDP enllacat al port local indicat (es pot reutilitzar tot seguit). */
        fun bindSocket(localPort: Int): DatagramSocket =
            DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(localPort))
            }
    }
}
