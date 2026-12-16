package cat.inslaferreria.tello.server

import cat.inslaferreria.tello.common.Log
import cat.inslaferreria.tello.security.TlsConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.SocketException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

/**
 * RA3 + RA5 · Servidor TCP segur (SSLServerSocket) per als clients.
 *
 * Una corrutina accepta connexions i, per a cada client, n'arrenca una altra
 * amb la seva [ClientSession]. Totes pengen del mateix `scope` (SupervisorJob),
 * de manera que la fallada d'un client no afecta la resta.
 */
class TcpBrokerServer(
    private val port: Int,
    private val sslContext: SSLContext,
    private val ctx: BrokerContext,
    private val scope: CoroutineScope,
) : AutoCloseable {

    private lateinit var serverSocket: SSLServerSocket
    private val sessions = ConcurrentHashMap<String, ClientSession>()
    private val counter = AtomicInteger(0)
    private var acceptJob: Job? = null

    val connectedClients: Int get() = sessions.size

    fun start() {
        serverSocket = (sslContext.serverSocketFactory.createServerSocket(port) as SSLServerSocket).also {
            TlsConfig.harden(it)
        }
        Log.info(TAG, "Servidor TLS escoltant al port $port (${serverSocket.enabledProtocols.joinToString()})")

        acceptJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val socket = try {
                    serverSocket.accept() as SSLSocket
                } catch (_: SocketException) {
                    break // servidor tancat
                }
                val id = "C%03d".format(counter.incrementAndGet())
                val session = ClientSession(socket, id, ctx)
                sessions[id] = session
                Log.info(TAG, "[$id] Nova connexió des de ${session.remote}")
                scope.launch {
                    try {
                        session.run()
                    } finally {
                        sessions.remove(id)
                    }
                }
            }
        }
    }

    override fun close() {
        sessions.values.forEach { it.notifyShutdown() }
        runCatching { serverSocket.close() }
        acceptJob?.cancel()
        // Donem un instant perquè el BYE surti abans de tancar els sockets.
        Thread.sleep(200)
        sessions.values.forEach { it.close() }
        Log.info(TAG, "Servidor TLS aturat")
    }

    private companion object {
        const val TAG = "TCP-TLS"
    }
}
