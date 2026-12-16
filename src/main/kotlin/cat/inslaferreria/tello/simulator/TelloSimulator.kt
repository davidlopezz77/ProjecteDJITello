package cat.inslaferreria.tello.simulator

import cat.inslaferreria.tello.common.Protocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.nio.charset.StandardCharsets

/**
 * Simulador UDP del DJI Tello.
 *
 * - Escolta ordres al port [commandPort] (8889) i respon a l'adresa d'origen.
 * - Un cop rebut `command`, envia la telemetria a l'adresa del controlador pel port
 *   [statePort] (8890) cada [telemetryIntervalMs] ms, com el dron real.
 *
 * El broker el llansa com a proces fill amb ProcessBuilder i en llegeix la sortida
 * estandard. La linia [READY_MARKER] indica que ja accepta ordres.
 */
class TelloSimulator(
    private val commandPort: Int = Protocol.TELLO_COMMAND_PORT,
    private val statePort: Int = Protocol.TELLO_STATE_PORT,
    private val telemetryIntervalMs: Long = 100,
    private val bindAddress: String = "127.0.0.1",
    private val drone: SimulatedDrone = SimulatedDrone(),
) : AutoCloseable {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var socket: DatagramSocket

    @Volatile
    private var controller: InetAddress? = null

    val localPort: Int get() = socket.localPort

    fun start(): TelloSimulator {
        socket = DatagramSocket(InetSocketAddress(InetAddress.getByName(bindAddress), commandPort))
        scope.launch { commandLoop() }
        scope.launch { telemetryLoop() }
        println("$READY_MARKER port=${socket.localPort}")
        return this
    }

    private suspend fun commandLoop() {
        val buffer = ByteArray(1024)
        while (scope.isActive) {
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                socket.receive(packet)
            } catch (_: SocketException) {
                break // el socket s'ha tancat
            }
            val command = String(packet.data, packet.offset, packet.length, StandardCharsets.UTF_8).trim()
            controller = packet.address

            val outcome = drone.handle(command)
            println("ordre '$command' -> ${outcome.response} (${drone.positionDescription()}, bat=${drone.battery}%)")

            // El Tello real respon quan ha acabat el moviment.
            if (outcome.durationMs > 0) delay(outcome.durationMs)
            reply(outcome.response, packet.address, packet.port)
        }
    }

    private suspend fun telemetryLoop() {
        while (scope.isActive) {
            delay(telemetryIntervalMs)
            if (drone.tick()) {
                println("Seguretat: 15 s sense ordres o bateria critica -> aterratge automatic")
            }
            val target = controller ?: continue
            if (!drone.sdkMode) continue
            val payload = drone.telemetry().toTelloString().toByteArray(StandardCharsets.UTF_8)
            try {
                socket.send(DatagramPacket(payload, payload.size, target, statePort))
            } catch (_: SocketException) {
                break
            }
        }
    }

    private fun reply(text: String, address: InetAddress, port: Int) {
        val payload = text.toByteArray(StandardCharsets.UTF_8)
        runCatching { socket.send(DatagramPacket(payload, payload.size, address, port)) }
    }

    override fun close() {
        scope.cancel()
        if (::socket.isInitialized) socket.close()
    }

    companion object {
        const val READY_MARKER = "SIMULATOR_READY"
    }
}

/**
 * Punt d'entrada del proces simulador.
 * Arguments opcionals: `--port <ordres>` i `--state-port <telemetria>`.
 */
fun main(args: Array<String>) = runBlocking {
    val options = args.toList().windowed(2, 2, partialWindows = false).associate { it[0] to it[1] }
    val commandPort = options["--port"]?.toIntOrNull() ?: Protocol.TELLO_COMMAND_PORT
    val statePort = options["--state-port"]?.toIntOrNull() ?: Protocol.TELLO_STATE_PORT

    val simulator = TelloSimulator(commandPort = commandPort, statePort = statePort)
    Runtime.getRuntime().addShutdownHook(Thread({
        println("Simulador aturant-se...")
        simulator.close()
    }, "simulator-shutdown"))

    simulator.start()
    println("Simulador Tello escoltant a 127.0.0.1:$commandPort, telemetria cap al port $statePort")

    // Mante el proces viu fins que el pare l'aturi.
    val keepAlive: Job = launch { while (isActive) delay(1_000) }
    keepAlive.join()
}
