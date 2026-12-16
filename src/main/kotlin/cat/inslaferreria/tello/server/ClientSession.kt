package cat.inslaferreria.tello.server

import cat.inslaferreria.tello.common.Log
import cat.inslaferreria.tello.common.Protocol
import cat.inslaferreria.tello.security.UserStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import javax.net.ssl.SSLSocket

/** Dependencies compartides que necessita cada sessio de client. */
class BrokerContext(
    val mode: DroneMode,
    val users: UserStore,
    val turns: TurnManager,
    val drone: DroneLink,
    val telemetry: TelemetryReceiver,
    val history: CommandHistory,
    val ttlSeconds: Long,
)

/**
 * Sessio d'un client connectat per TCP/TLS.
 *
 * Cada sessio es una corrutina que llegeix ordres linia a linia. Les escriptures
 * cap al client passen per un [Channel] i una unica corrutina escriptora, de manera
 * que la telemetria, els canvis de cua i les respostes no s'entrellacen mai.
 *
 * Rols:
 * - **Observador**: autenticat, rep telemetria i l'estat de la cua, pero no pot volar.
 * - **Pilot actiu**: ha rebut un token UUID i el pot fer servir fins que caduqui.
 */
class ClientSession(
    private val socket: SSLSocket,
    val id: String,
    private val ctx: BrokerContext,
) {
    @Volatile
    var username: String? = null
        private set

    private val outbound = Channel<String>(capacity = 256)

    @Volatile
    private var telemetryEnabled = true
    private var grantWaiter: Job? = null
    private lateinit var sessionScope: CoroutineScope

    val remote: String = socket.remoteSocketAddress.toString()

    suspend fun run() = coroutineScope {
        sessionScope = this
        val writerJob = launch(Dispatchers.IO) { writerLoop() }
        val background = mutableListOf<Job>()
        try {
            withContext(Dispatchers.IO) {
                socket.soTimeout = HANDSHAKE_TIMEOUT_MS
                socket.startHandshake()
            }
            Log.info(TAG, "[$id] Connexio TLS establerta amb $remote (${socket.session.protocol}, ${socket.session.cipherSuite})")
            val reader = BufferedReader(InputStreamReader(socket.inputStream, StandardCharsets.UTF_8))
            send(Protocol.welcome(ctx.mode.name))

            // El temps del handshake es curt; per escriure usuari i contrasenya se'n dona mes.
            socket.soTimeout = LOGIN_TIMEOUT_MS
            val user = authenticate(reader) ?: return@coroutineScope
            username = user

            background += launch { telemetryLoop() }
            background += launch { queueLoop() }
            background += launch { revocationLoop() }

            socket.soTimeout = IDLE_TIMEOUT_MS
            while (true) {
                val line = try {
                    withContext(Dispatchers.IO) { reader.readLine() }
                } catch (_: SocketTimeoutException) {
                    Log.warn(TAG, "[$id] $user inactiu mes de ${IDLE_TIMEOUT_MS / 1000} s: es tanca la connexio")
                    null
                } ?: break

                if (!handle(user, line.trim())) break
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.warn(TAG, "[$id] Connexio finalitzada: ${e::class.simpleName} ${e.message ?: ""}")
        } finally {
            background.forEach { it.cancel() }
            grantWaiter?.cancel()
            withContext(NonCancellable) {
                ctx.turns.leave(id)
                outbound.close()
                writerJob.join()
            }
            runCatching { socket.close() }
            Log.info(TAG, "[$id] Sessio de ${username ?: "(sense autenticar)"} tancada")
        }
    }

    // --- Autenticacio -----------------------------------------------------------

    private suspend fun authenticate(reader: BufferedReader): String? {
        repeat(MAX_LOGIN_ATTEMPTS) { attempt ->
            val line = try {
                withContext(Dispatchers.IO) { reader.readLine() }
            } catch (_: SocketTimeoutException) {
                Log.warn(TAG, "[$id] Temps d'inici de sessio exhaurit (${LOGIN_TIMEOUT_MS / 1000} s)")
                send("${Protocol.BYE} temps d'inici de sessio exhaurit")
                return null
            } ?: return null
            val parts = line.trim().split(Regex("\\s+"), limit = 3)
            if (parts.size != 3 || parts[0].uppercase() != Protocol.LOGIN) {
                send("${Protocol.AUTH_FAIL} cal identificar-se primer: LOGIN <usuari> <contrasenya>")
                return@repeat
            }
            val (_, user, password) = parts
            if (ctx.users.authenticate(user, password)) {
                Log.info(TAG, "[$id] $user autenticat correctament")
                send("${Protocol.AUTH_OK} $user")
                send("${Protocol.INFO} Rol observador. Envia REQUEST per demanar el torn de vol.")
                return user
            }
            Log.warn(TAG, "[$id] Autenticacio fallida per a '$user' (intent ${attempt + 1}/$MAX_LOGIN_ATTEMPTS)")
            send("${Protocol.AUTH_FAIL} usuari o contrasenya incorrectes")
        }
        send("${Protocol.BYE} massa intents fallits")
        return null
    }

    // --- Processament d'ordres --------------------------------------------------

    /** Retorna `false` quan el client vol tancar la sessio. */
    private suspend fun handle(user: String, line: String): Boolean {
        if (line.isEmpty()) return true
        val keyword = line.substringBefore(' ').substringBefore(':').substringBefore(';').uppercase()
        when (keyword) {
            Protocol.REQUEST -> requestControl(user)
            Protocol.COMMAND -> flightCommand(user, line)
            Protocol.RELEASE -> release(user, line)
            Protocol.STATUS -> sendQueue(ctx.turns.snapshot.value)
            Protocol.TELEMETRY -> {
                telemetryEnabled = !line.uppercase().endsWith("OFF")
                send("${Protocol.INFO} Telemetria ${if (telemetryEnabled) "activada" else "desactivada"}")
            }
            Protocol.PING -> send(Protocol.PONG)
            Protocol.QUIT -> {
                send("${Protocol.BYE} fins aviat")
                return false
            }
            else -> send("${Protocol.ERROR} ordre desconeguda: $keyword")
        }
        return true
    }

    private suspend fun requestControl(user: String) {
        val request = ctx.turns.requestControl(id, user)
        if (request.position == 0) {
            val grant = request.grant.await()
            send(Protocol.granted(grant.token, grant.remainingSeconds()))
            return
        }
        send(Protocol.queued(request.position))
        if (grantWaiter?.isActive == true) return

        // Espera asincrona del torn: la sessio continua atenent ordres mentrestant.
        grantWaiter = sessionScope.launch {
            try {
                val grant = request.grant.await()
                send(Protocol.granted(grant.token, grant.remainingSeconds()))
            } catch (_: CancellationException) {
                // El client ha sortit de la cua o el servidor s'esta aturant.
            }
        }
    }

    private suspend fun flightCommand(user: String, line: String) {
        val parsed = Protocol.parseFlightCommand(line)
        if (parsed == null) {
            send(Protocol.rejected("?", "format esperat COMMAND:<ordre>;TOKEN:<uuid>"))
            return
        }
        val command = parsed.command

        Protocol.validateFlightCommand(command)?.let { reason ->
            ctx.history.record(user, id, command, CommandStatus.REJECTED, reason)
            send(Protocol.rejected(command, reason))
            return
        }

        ctx.turns.checkToken(id, parsed.token)?.let { reason ->
            Log.warn(TAG, "[$id] Ordre '$command' de $user rebutjada: $reason")
            ctx.history.record(user, id, command, CommandStatus.REJECTED, reason)
            send(Protocol.rejected(command, reason))
            return
        }

        if (command.substringBefore(' ').lowercase() == "takeoff") {
            val battery = ctx.telemetry.latest.value?.battery
            if (battery != null && battery < Protocol.MIN_TAKEOFF_BATTERY) {
                val reason = "bateria massa baixa ($battery%), minim ${Protocol.MIN_TAKEOFF_BATTERY}%"
                ctx.history.record(user, id, command, CommandStatus.REJECTED, reason)
                send(Protocol.rejected(command, reason))
                return
            }
        }

        try {
            val response = ctx.drone.send(command)
            ctx.history.record(user, id, command, CommandStatus.EXECUTED, response)
            Log.info(TAG, "[$id] $user -> '$command' = $response")
            send(Protocol.result(command, response))
        } catch (e: DroneException) {
            ctx.history.record(user, id, command, CommandStatus.FAILED, e.message ?: "error")
            send(Protocol.rejected(command, "dron: ${e.message}"))
        }
    }

    private suspend fun release(user: String, line: String) {
        val token = Protocol.parseReleaseToken(line)
        val reason = ctx.turns.checkToken(id, token)
        if (reason != null || token == null) {
            send(Protocol.rejected("release", reason ?: "token absent"))
            return
        }
        ctx.turns.release(token)
        ctx.history.record(user, id, "release", CommandStatus.EXECUTED, "torn alliberat")
    }

    // --- Corrutines de difusio --------------------------------------------------

    /** Difon la telemetria del SharedFlow, com a maxim una captura per segon. */
    private suspend fun telemetryLoop() {
        ctx.telemetry.flow.conflate().collect { t ->
            if (telemetryEnabled) send("${Protocol.TELEMETRY} ${t.toProtocolLine()}")
            delay(TELEMETRY_PERIOD_MS)
        }
    }

    /** Envia l'estat de la cua cada cop que canvia (StateFlow). */
    private suspend fun queueLoop() {
        ctx.turns.snapshot.collect { sendQueue(it) }
    }

    /** Avisa el client quan perd el torn (caducitat, alliberament o apagada). */
    private suspend fun revocationLoop() {
        ctx.turns.events.filterIsInstance<TurnEvent.Revoked>().collect { event ->
            if (event.grant.clientId == id) send(Protocol.revoked(event.reason.name))
        }
    }

    private suspend fun sendQueue(snapshot: QueueSnapshot) {
        send(
            Protocol.queue(
                pilot = snapshot.pilot?.username,
                waiting = snapshot.waiting.map { it.username },
                remainingSeconds = snapshot.pilot?.remainingSeconds() ?: 0,
            ),
        )
    }

    // --- Escriptura -------------------------------------------------------------

    private suspend fun send(line: String) {
        runCatching { outbound.send(line) }
    }

    /** Intenta enviar un darrer missatge en aturar el servidor. */
    fun notifyShutdown() {
        outbound.trySend("${Protocol.BYE} servidor aturant-se")
    }

    /** Unica corrutina que escriu al socket (s'executa a Dispatchers.IO). */
    private suspend fun writerLoop() {
        val writer = BufferedWriter(OutputStreamWriter(socket.outputStream, StandardCharsets.UTF_8))
        try {
            for (line in outbound) {
                writer.write(line)
                writer.write("\n")
                writer.flush()
            }
            writer.flush()
        } catch (_: Exception) {
            // El socket s'ha tancat: la sessio acabara pel seu compte.
        }
    }

    fun close() {
        runCatching { socket.close() }
    }

    private companion object {
        const val TAG = "SESSION"
        const val MAX_LOGIN_ATTEMPTS = 3
        const val HANDSHAKE_TIMEOUT_MS = 15_000
        /** Temps maxim per enviar LOGIN un cop establert el canal TLS. */
        const val LOGIN_TIMEOUT_MS = 120_000
        /** El client envia PING cada 15 s; sense transit en 45 s es considera connexio perduda. */
        const val IDLE_TIMEOUT_MS = 45_000
        const val TELEMETRY_PERIOD_MS = 1_000L
    }
}
