package cat.inslaferreria.tello.server

import cat.inslaferreria.tello.common.Protocol
import java.nio.file.Path
import java.nio.file.Paths

/** Mode de funcionament decidit per l'auto-deteccio a l'arrencada. */
enum class DroneMode { REAL, SIMULATION }

/**
 * Configuracio del broker. Es pot canviar amb arguments `--clau valor`
 * o amb propietats del sistema `-Dtello.clau=valor`.
 */
data class ServerConfig(
    val telloHost: String = Protocol.TELLO_IP,
    val telloCommandPort: Int = Protocol.TELLO_COMMAND_PORT,
    val telloStatePort: Int = Protocol.TELLO_STATE_PORT,
    /** Port local des d'on s'envien les ordres al dron. */
    val localCommandPort: Int = Protocol.LOCAL_COMMAND_PORT,
    val tlsPort: Int = Protocol.DEFAULT_TLS_PORT,
    val httpPort: Int = Protocol.DEFAULT_HTTP_PORT,
    /** Temps d'espera de la prova d'auto-deteccio del dron real. */
    val detectTimeoutMs: Int = 1_500,
    /** Forsa un mode concret (`real` o `sim`) i se salta l'auto-deteccio. */
    val forcedMode: DroneMode? = null,
    val sessionTtlSeconds: Long = Protocol.SESSION_TTL_SECONDS,
    /** Si no arriba telemetria en aquest temps mentre vola, el watchdog aterra el dron. */
    val telemetryLossMs: Long = 5_000,
    /** Si el dron vola sense pilot durant aquest temps, el watchdog l'aterra. */
    val noPilotLandMs: Long = 10_000,
    val dataDir: Path = Paths.get("data"),
    val keystorePassword: String = System.getenv("TELLO_KEYSTORE_PASSWORD") ?: "tello-hub-dev",
    /** Noms o IP addicionals per al certificat TLS (`--tls-names nom1,192.168.1.50`). */
    val tlsExtraNames: List<String> = emptyList(),
) {
    val usersFile: Path get() = dataDir.resolve("users.db")
    val tlsDir: Path get() = dataDir.resolve("tls")

    companion object {
        fun fromArgs(args: Array<String>): ServerConfig {
            val options = mutableMapOf<String, String>()
            var i = 0
            while (i < args.size) {
                val key = args[i]
                if (key.startsWith("--") && i + 1 < args.size && !args[i + 1].startsWith("--")) {
                    options[key.removePrefix("--")] = args[i + 1]
                    i += 2
                } else {
                    i++
                }
            }
            fun opt(name: String): String? = options[name] ?: System.getProperty("tello.$name")

            val defaults = ServerConfig()
            return ServerConfig(
                telloHost = opt("tello-host") ?: defaults.telloHost,
                telloCommandPort = opt("tello-port")?.toIntOrNull() ?: defaults.telloCommandPort,
                telloStatePort = opt("state-port")?.toIntOrNull() ?: defaults.telloStatePort,
                localCommandPort = opt("local-port")?.toIntOrNull() ?: defaults.localCommandPort,
                tlsPort = opt("tls-port")?.toIntOrNull() ?: defaults.tlsPort,
                httpPort = opt("http-port")?.toIntOrNull() ?: defaults.httpPort,
                detectTimeoutMs = opt("detect-timeout")?.toIntOrNull() ?: defaults.detectTimeoutMs,
                forcedMode = when (opt("mode")?.lowercase()) {
                    "real" -> DroneMode.REAL
                    "sim", "simulation" -> DroneMode.SIMULATION
                    else -> null
                },
                sessionTtlSeconds = opt("ttl")?.toLongOrNull() ?: defaults.sessionTtlSeconds,
                dataDir = opt("data-dir")?.let { Paths.get(it) } ?: defaults.dataDir,
                tlsExtraNames = opt("tls-names")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
                    ?: defaults.tlsExtraNames,
            )
        }
    }
}
