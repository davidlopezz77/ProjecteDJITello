package cat.inslaferreria.tello.security

import cat.inslaferreria.tello.common.Log
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory

/**
 * RA5 · Xifratge del canal TCP amb TLS.
 *
 * - El servidor fa servir un magatzem PKCS12 amb un certificat autosignat.
 *   Si no existeix, es genera amb l'eina `keytool` del JDK (llançada amb ProcessBuilder).
 * - A partir del certificat es crea el magatzem de confiança del client
 *   (`client-truststore.p12`), que només conté el certificat públic.
 * - Només s'accepten TLS 1.3 i TLS 1.2.
 */
object TlsConfig {
    private const val TAG = "TLS"
    private const val ALIAS = "tello-hub"
    const val KEYSTORE_FILE = "server-keystore.p12"
    const val TRUSTSTORE_FILE = "client-truststore.p12"
    val PROTOCOLS = arrayOf("TLSv1.3", "TLSv1.2")

    /** Garanteix que existeixen el magatzem del servidor i el de confiança del client. */
    fun ensureKeyMaterial(dir: Path, password: String) {
        Files.createDirectories(dir)
        val keystore = dir.resolve(KEYSTORE_FILE)
        if (!Files.exists(keystore)) generateKeystore(keystore, password)

        val truststore = dir.resolve(TRUSTSTORE_FILE)
        if (!Files.exists(truststore)) exportTruststore(keystore, truststore, password)
    }

    fun serverContext(dir: Path, password: String): SSLContext {
        val keyStore = load(dir.resolve(KEYSTORE_FILE), password)
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(keyStore, password.toCharArray())
        return SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
    }

    fun clientContext(truststore: Path, password: String): SSLContext {
        val trustStore = load(truststore, password)
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(trustStore)
        return SSLContext.getInstance("TLS").apply { init(null, tmf.trustManagers, null) }
    }

    fun harden(socket: SSLServerSocket) {
        socket.enabledProtocols = PROTOCOLS.filter { it in socket.supportedProtocols }.toTypedArray()
    }

    /** Configura el socket del client i activa la verificació del nom del servidor. */
    fun harden(socket: SSLSocket) {
        socket.enabledProtocols = PROTOCOLS.filter { it in socket.supportedProtocols }.toTypedArray()
        socket.sslParameters = socket.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
    }

    private fun load(path: Path, password: String): KeyStore =
        KeyStore.getInstance("PKCS12").apply {
            Files.newInputStream(path).use { load(it, password.toCharArray()) }
        }

    private fun generateKeystore(keystore: Path, password: String) {
        val keytool = File(System.getProperty("java.home"), "bin" + File.separator + keytoolExecutable()).path
        Log.info(TAG, "Generant certificat autosignat amb keytool a $keystore")
        val process = ProcessBuilder(
            keytool, "-genkeypair",
            "-alias", ALIAS,
            "-keyalg", "RSA", "-keysize", "2048",
            "-validity", "365",
            "-dname", "CN=localhost, OU=DAM, O=Tello Mission Control Hub, C=ES",
            "-ext", "SAN=dns:localhost,ip:127.0.0.1",
            "-storetype", "PKCS12",
            "-keystore", keystore.toString(),
            "-storepass", password,
            "-keypass", password,
        ).redirectErrorStream(true).start()
        process.outputStream.close()
        val output = process.inputStream.bufferedReader().readText()
        if (!process.waitFor(60, TimeUnit.SECONDS) || process.exitValue() != 0) {
            process.destroyForcibly()
            throw IllegalStateException("keytool ha fallat: $output")
        }
    }

    private fun exportTruststore(keystore: Path, truststore: Path, password: String) {
        val certificate = load(keystore, password).getCertificate(ALIAS)
            ?: throw IllegalStateException("No s'ha trobat el certificat '$ALIAS' a $keystore")
        val trust = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setCertificateEntry(ALIAS, certificate)
        }
        Files.newOutputStream(truststore).use { trust.store(it, password.toCharArray()) }
        Log.info(TAG, "Magatzem de confiança del client creat a $truststore")
    }

    private fun keytoolExecutable(): String =
        if (System.getProperty("os.name").lowercase().contains("win")) "keytool.exe" else "keytool"
}
