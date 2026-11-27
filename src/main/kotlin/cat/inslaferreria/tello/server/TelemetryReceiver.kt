package cat.inslaferreria.tello.server

import cat.inslaferreria.tello.common.Log
import cat.inslaferreria.tello.common.Telemetry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicLong

/**
 * RA2 + RA3 · Recepció contínua de telemetria pel port UDP 8890 i difusió amb SharedFlow.
 *
 * Una única corrutina llegeix els datagrames; cada captura s'emet en un
 * [MutableSharedFlow] que poden recollir tants clients com calgui sense
 * bloquejar el receptor (si un client és lent, es descarten les captures més antigues).
 */
class TelemetryReceiver(
    private val port: Int,
    private val scope: CoroutineScope,
) : AutoCloseable {

    private val socket = DatagramSocket(null).apply {
        reuseAddress = true
        bind(InetSocketAddress(this@TelemetryReceiver.port)) // dins d'apply, `port` seria el del socket
    }

    /** Port realment enllaçat (útil als tests, on es fa servir el port 0). */
    val localPort: Int get() = socket.localPort

    private val _flow = MutableSharedFlow<Telemetry>(
        replay = 1,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Flux calent de telemetria per a tots els clients connectats. */
    val flow: SharedFlow<Telemetry> = _flow.asSharedFlow()

    private val _latest = MutableStateFlow<Telemetry?>(null)

    /** Darrera captura (la fa servir l'API REST i el watchdog). */
    val latest: StateFlow<Telemetry?> = _latest.asStateFlow()

    /** Instant (ms) de la darrera telemetria rebuda; 0 si encara no n'ha arribat cap. */
    val lastReceivedAt = AtomicLong(0)

    private var job: Job? = null

    fun start() {
        job = scope.launch(Dispatchers.IO) {
            Log.info(TAG, "Escoltant telemetria a 0.0.0.0:$localPort")
            val buffer = ByteArray(2048)
            var received = 0L
            while (isActive) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (_: SocketException) {
                    break // socket tancat en aturar el servidor
                }
                val raw = String(packet.data, packet.offset, packet.length, StandardCharsets.UTF_8)
                val telemetry = Telemetry.parse(raw) ?: continue
                lastReceivedAt.set(System.currentTimeMillis())
                _latest.value = telemetry
                _flow.tryEmit(telemetry) // mai bloqueja gràcies a DROP_OLDEST
                if (++received == 1L) Log.info(TAG, "Primera telemetria rebuda: bat=${telemetry.battery}%")
            }
            Log.info(TAG, "Receptor de telemetria aturat")
        }
    }

    override fun close() {
        socket.close()
        job?.cancel()
    }

    private companion object {
        const val TAG = "UDP-8890"
    }
}
