package cat.inslaferreria.tello.server

import cat.inslaferreria.tello.api.HttpApiServer
import cat.inslaferreria.tello.common.Log
import cat.inslaferreria.tello.security.TlsConfig
import cat.inslaferreria.tello.security.UserStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Servidor Central Broker: munta i coordina tots els components.
 *
 * ```
 *            TLS 9443                       UDP 8889 (ordres)
 * Clients <-----------> [ Broker ] ------------------------------> Dron / Simulador
 *                          |   ^-------------------------------------- UDP 8890 (telemetria)
 *                HTTP 8080 |
 *  Supervisio <------------+
 * ```
 */
class BrokerServer(private val config: ServerConfig) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val stopped = AtomicBoolean(false)

    lateinit var mode: DroneMode
        private set
    private var simulator: SimulatorProcess? = null
    private lateinit var telemetry: TelemetryReceiver
    private lateinit var drone: DroneLink
    private lateinit var turns: TurnManager
    private lateinit var history: CommandHistory
    private lateinit var watchdog: Watchdog
    private lateinit var keepAlive: DroneKeepAlive
    private lateinit var tcp: TcpBrokerServer
    private lateinit var http: HttpApiServer
    private lateinit var users: UserStore

    suspend fun start() {
        Log.info(TAG, "=== Tello Mission Control Hub - Servidor Central Broker ===")

        // RA5: usuaris i material criptografic
        users = UserStore(config.usersFile).load()
        TlsConfig.ensureKeyMaterial(config.tlsDir, config.keystorePassword, config.tlsExtraNames)

        // RA1: auto-deteccio del dron real o llansament del simulador
        mode = config.forcedMode ?: if (
            DeviceDetector(config.telloHost, config.telloCommandPort, config.detectTimeoutMs, config.localCommandPort)
                .isRealDronePresent()
        ) DroneMode.REAL else DroneMode.SIMULATION

        val droneHost = when (mode) {
            DroneMode.REAL -> {
                Log.info(TAG, "MODE REAL: les ordres s'encaminen al Tello fisic ${config.telloHost}")
                config.telloHost
            }
            DroneMode.SIMULATION -> {
                Log.info(TAG, "MODE SIMULACIO: s'arrenca el simulador UDP com a proces fill")
                simulator = SimulatorProcess(config.telloCommandPort, config.telloStatePort, scope).also { it.start() }
                "127.0.0.1"
            }
        }

        // RA3: canals UDP
        telemetry = TelemetryReceiver(config.telloStatePort, scope).also { it.start() }
        drone = DroneLink(droneHost, config.telloCommandPort, config.localCommandPort)
        enterSdkModeWithRetry()

        // RA2: torns, historial i watchdog
        history = CommandHistory()
        turns = TurnManager(scope, config.sessionTtlSeconds)
        watchdog = Watchdog(scope, drone, telemetry, turns, history, config.telemetryLossMs, config.noPilotLandMs)
            .also { it.start() }
        keepAlive = DroneKeepAlive(scope, drone).also { it.start() }

        // RA3 + RA5: servidor TCP xifrat
        val context = BrokerContext(mode, users, turns, drone, telemetry, history, config.sessionTtlSeconds)
        tcp = TcpBrokerServer(config.tlsPort, TlsConfig.serverContext(config.tlsDir, config.keystorePassword), context, scope)
            .also { it.start() }

        // RA4: API REST
        http = HttpApiServer(
            port = config.httpPort,
            mode = mode,
            queue = { turns.snapshot.value },
            telemetry = { telemetry.latest.value },
            history = history,
            connectedClients = { tcp.connectedClients },
        ).also { it.start() }

        history.record("broker", "system", "startup", CommandStatus.EXECUTED, "mode $mode")
        Log.info(TAG, "Broker en marxa. Escriu 'help' per veure les ordres de consola.")
    }

    private suspend fun enterSdkModeWithRetry() {
        repeat(3) { attempt ->
            try {
                drone.enterSdkMode()
                Log.info(TAG, "Mode SDK actiu al dron ${drone.target}")
                return
            } catch (e: DroneException) {
                Log.warn(TAG, "Intent ${attempt + 1}/3 d'entrar en mode SDK fallit: ${e.message}")
                delay(1_000)
            }
        }
        throw IllegalStateException(
            "No s'ha pogut establir comunicacio amb el dron a ${drone.target}. " +
                "Comprova que estigui ences, amb bateria, i que no hi hagi cap altre programa connectat al dron",
        )
    }

    /** Text per a l'ordre `status` de la consola del servidor. */
    fun statusText(): String {
        val q = turns.snapshot.value
        val t = telemetry.latest.value
        return buildString {
            append("Mode: $mode | Clients: ${tcp.connectedClients} | ")
            append("Pilot: ${q.pilot?.let { "${it.username} (${it.remainingSeconds()} s)" } ?: "-"} | ")
            append("Cua: ${q.waiting.joinToString { it.username }.ifEmpty { "buida" }} | ")
            append("Bateria: ${t?.battery?.let { "$it%" } ?: "?"} | Alsada: ${t?.height ?: "?"} cm | ")
            append("En vol: ${drone.flying.get()}")
        }
    }

    fun usernames(): List<String> = users.usernames()

    /**
     * Aturada controlada (la crida l'ordre `quit` o el shutdown hook de la JVM).
     * Es idempotent: nomes s'executa una vegada.
     */
    suspend fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        Log.info(TAG, "Aturant el broker...")

        if (::drone.isInitialized && drone.flying.get()) {
            Log.warn(TAG, "El dron esta en vol: aterratge de seguretat")
            withTimeoutOrNull(20_000) { runCatching { drone.send("land") } }
        }
        if (::turns.isInitialized) turns.shutdown()
        if (::watchdog.isInitialized) watchdog.stop()
        if (::keepAlive.isInitialized) keepAlive.stop()
        if (::tcp.isInitialized) tcp.close()
        if (::http.isInitialized) http.close()
        if (::telemetry.isInitialized) telemetry.close()
        if (::drone.isInitialized) drone.close()
        simulator?.stop()
        scope.cancel()
        Log.info(TAG, "Broker aturat correctament.")
    }

    private companion object {
        const val TAG = "BROKER"
    }
}
