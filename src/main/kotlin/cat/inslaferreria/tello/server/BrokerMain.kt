package cat.inslaferreria.tello.server

import cat.inslaferreria.tello.common.Log
import cat.inslaferreria.tello.security.UserStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlin.system.exitProcess

/**
 * Punt d'entrada del Servidor Central Broker.
 *
 * Exemples:
 * ```
 * ./gradlew run                                   (auto-detecció)
 * ./gradlew run --args="--mode sim"               (força el simulador)
 * ./gradlew run --args="--add-user maria secret1" (afegeix un usuari i surt)
 * ```
 */
fun main(args: Array<String>) {
    val config = ServerConfig.fromArgs(args)

    // Gestió d'usuaris des de la línia d'ordres.
    val addIdx = args.indexOf("--add-user")
    if (addIdx >= 0) {
        val user = args.getOrNull(addIdx + 1)
        val pass = args.getOrNull(addIdx + 2)
        if (user == null || pass == null) {
            println("Ús: --add-user <usuari> <contrasenya>")
            exitProcess(2)
        }
        UserStore(config.usersFile).load().addUser(user, pass)
        println("Usuari '$user' desat a ${config.usersFile} (SHA-256 + sal)")
        return
    }

    val broker = BrokerServer(config)

    // RA1: el shutdown hook garanteix un tancament net (aterratge, sockets i processos fills)
    // encara que el servidor s'aturi amb Ctrl+C.
    Runtime.getRuntime().addShutdownHook(Thread({
        Log.info("SHUTDOWN", "Shutdown hook de la JVM activat")
        runBlocking { broker.stop() }
    }, "broker-shutdown-hook"))

    runBlocking {
        try {
            broker.start()
        } catch (e: Exception) {
            Log.error("BROKER", "No s'ha pogut arrencar el broker", e)
            broker.stop()
            exitProcess(1)
        }
        consoleLoop(broker)
        broker.stop()
    }
    exitProcess(0)
}

/** Consola d'administració del servidor (llegeix stdin sense bloquejar les corrutines). */
private suspend fun consoleLoop(broker: BrokerServer) {
    while (true) {
        val line = withContext(Dispatchers.IO) { readlnOrNull() } ?: run {
            // Sense stdin (p. ex. executat com a servei): el broker continua fins que l'aturin.
            kotlinx.coroutines.awaitCancellation()
        }
        when (line.trim().lowercase()) {
            "" -> Unit
            "status", "estat" -> println(broker.statusText())
            "users", "usuaris" -> println("Usuaris: ${broker.usernames().joinToString()}")
            "quit", "exit", "sortir" -> return
            "help", "ajuda" -> println("Ordres: status | users | quit")
            else -> println("Ordre desconeguda. Escriu 'help'.")
        }
    }
}
