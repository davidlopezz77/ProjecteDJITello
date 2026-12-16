package cat.inslaferreria.tello.client

import cat.inslaferreria.tello.common.Protocol
import cat.inslaferreria.tello.security.TlsConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.system.exitProcess

/**
 * Aplicacio client (consola) del Tello Mission Control Hub.
 *
 * ```
 * ./gradlew runClient --console=plain
 * ./gradlew runClient --console=plain --args="--host 192.168.1.20 --port 9443"
 * ```
 */
fun main(args: Array<String>): Unit = runBlocking<Unit> {
    val options = args.toList().windowed(2, 2, partialWindows = false).associate { it[0] to it[1] }
    val host = options["--host"] ?: "localhost"
    val port = options["--port"]?.toIntOrNull() ?: Protocol.DEFAULT_TLS_PORT
    val truststore = Paths.get(options["--truststore"] ?: "data/tls/${TlsConfig.TRUSTSTORE_FILE}")
    val storePassword = System.getenv("TELLO_KEYSTORE_PASSWORD") ?: "tello-hub-dev"

    if (!Files.exists(truststore)) {
        println("No es troba el magatzem de confiansa $truststore.")
        println("Arrenca primer el servidor (el genera automaticament) o indica'l amb --truststore.")
        exitProcess(1)
    }

    val connection = BrokerConnection(host, port, TlsConfig.clientContext(truststore, storePassword))
    try {
        connection.connect()
    } catch (e: javax.net.ssl.SSLHandshakeException) {
        println("El certificat del servidor no es valid per a '$host': ${e.message}")
        println("Copia el fitxer data/tls/${TlsConfig.TRUSTSTORE_FILE} de l'ordinador del servidor")
        println("a la mateixa carpeta d'aquest ordinador, i connecta't amb una IP que mostri el servidor")
        println("a la linia 'Certificat valid per a: ...'.")
        exitProcess(1)
    } catch (e: Exception) {
        println("No s'ha pogut connectar amb el broker a $host:$port: ${e.message}")
        exitProcess(1)
    }

    val state = ClientState()
    val ui = ConsoleUi(state)
    ui.banner(host, port, connection.sessionInfo)
    connection.readLine()?.let { ui.showServerLine(it) } // WELCOME

    // --- Autenticacio ----------------------------------------------------------
    var authenticated = false
    for (attempt in 1..3) {
        val user = ui.ask("Usuari: ") ?: break
        val password = ui.askPassword("Contrasenya: ") ?: break
        connection.send(Protocol.login(user, password))
        val reply = connection.readLine()
        if (reply == null) {
            println("El servidor ha tancat la connexio abans de respondre.")
            break
        }
        ui.showServerLine(reply)
        if (reply.startsWith(Protocol.AUTH_OK)) {
            state.username = user
            authenticated = true
            break
        }
    }
    if (!authenticated) {
        println("No s'ha pogut iniciar sessio.")
        connection.close()
        exitProcess(1)
    }

    val background = CoroutineScope(Dispatchers.Default)

    // Corrutina lectora: tot el que arriba del servidor (telemetria, cua, torns...).
    background.launch {
        while (isActive) {
            val line = connection.readLine() ?: break
            state.apply(line)
            ui.showServerLine(line)
        }
        ui.info("Connexio amb el servidor tancada.")
        state.connected = false
    }

    // Batec periodic perque el servidor sapiga que el client segueix viu.
    background.launch {
        while (isActive) {
            delay(15_000)
            runCatching { connection.send(Protocol.PING) }
        }
    }

    ui.help()
    // --- Bucle d'ordres de l'usuari ---------------------------------------------
    while (state.connected) {
        val input = withContext(Dispatchers.IO) { readlnOrNull() }?.trim() ?: break
        if (!state.connected) break
        if (input.isEmpty()) continue
        val word = input.substringBefore(' ').lowercase()
        when (word) {
            "help", "ajuda", "?" -> ui.help()
            "request", "demanar" -> connection.send(Protocol.REQUEST)
            "release", "alliberar" -> connection.send(Protocol.release(state.token))
            "status", "estat" -> connection.send(Protocol.STATUS)
            "tel", "telemetria" -> {
                val arg = input.substringAfter(' ', "").lowercase()
                ui.telemetryMode = when (arg) {
                    "on" -> TelemetryMode.ALL
                    "off" -> TelemetryMode.OFF
                    else -> TelemetryMode.SUMMARY
                }
                ui.info("Mostra de telemetria: ${ui.telemetryMode}")
            }
            "raw" -> connection.send(input.substringAfter(' ', ""))
            "quit", "sortir", "exit" -> {
                connection.send(Protocol.QUIT)
                delay(300)
                break
            }
            else -> {
                if (state.token == null) ui.info("Encara no tens el torn: el servidor rebutjara l'ordre (prova 'demanar').")
                connection.send(Protocol.command(input, state.token))
            }
        }
    }

    background.cancel()
    connection.close()
    println("Fins aviat!")
    exitProcess(0)
}
