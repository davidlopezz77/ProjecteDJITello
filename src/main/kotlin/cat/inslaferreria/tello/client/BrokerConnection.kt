package cat.inslaferreria.tello.client

import cat.inslaferreria.tello.security.TlsConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

/**
 * Connexio TLS del client amb el broker (SSLSocket).
 * Verifica el certificat del servidor amb el magatzem de confiansa i el nom de l'amfitrio.
 */
class BrokerConnection(
    private val host: String,
    private val port: Int,
    private val sslContext: SSLContext,
) : AutoCloseable {

    private lateinit var socket: SSLSocket
    private lateinit var reader: BufferedReader
    private lateinit var writer: BufferedWriter
    private val writeMutex = Mutex()

    val sessionInfo: String get() = "${socket.session.protocol} / ${socket.session.cipherSuite}"

    suspend fun connect(timeoutMs: Int = 5_000) = withContext(Dispatchers.IO) {
        socket = (sslContext.socketFactory.createSocket() as SSLSocket).also {
            TlsConfig.harden(it)
            it.connect(InetSocketAddress(host, port), timeoutMs)
            it.startHandshake()
        }
        reader = BufferedReader(InputStreamReader(socket.inputStream, StandardCharsets.UTF_8))
        writer = BufferedWriter(OutputStreamWriter(socket.outputStream, StandardCharsets.UTF_8))
    }

    /** Llegeix la seguent linia del servidor (`null` si la connexio s'ha tancat). */
    suspend fun readLine(): String? = withContext(Dispatchers.IO) {
        try {
            reader.readLine()
        } catch (_: Exception) {
            null
        }
    }

    suspend fun send(line: String) = writeMutex.withLock {
        withContext(Dispatchers.IO) {
            writer.write(line)
            writer.write("\n")
            writer.flush()
        }
    }

    override fun close() {
        if (::socket.isInitialized) runCatching { socket.close() }
    }
}
