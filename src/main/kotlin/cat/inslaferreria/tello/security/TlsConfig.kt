package cat.inslaferreria.tello.security

import cat.inslaferreria.tello.common.Log
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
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
    private const val SAN_FILE = "certificate-names.txt"
    private val IPV4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")
    private val DNS_NAME = Regex("[A-Za-z0-9]([A-Za-z0-9.-]{0,252})")
    val PROTOCOLS = arrayOf("TLSv1.3", "TLSv1.2")

    /**
     * Garanteix que existeixen el magatzem del servidor i el de confiança del client.
     *
     * El certificat inclou `localhost`, `127.0.0.1` i totes les IP d'aquest ordinador,
     * perquè els clients es puguin connectar també des d'altres equips de la xarxa.
     * Si les IP han canviat (p. ex. en connectar-se a la Wi-Fi del Tello), el
     * certificat es torna a generar i cal copiar de nou el magatzem de confiança.
     */
    fun ensureKeyMaterial(dir: Path, password: String, extraNames: List<String> = emptyList()) {
        Files.createDirectories(dir)
        val keystore = dir.resolve(KEYSTORE_FILE)
        val truststore = dir.resolve(TRUSTSTORE_FILE)
        val sanFile = dir.resolve(SAN_FILE)

        val names = subjectAltNames(extraNames)
        val previous = if (Files.exists(sanFile)) Files.readString(sanFile).trim() else null
        val current = names.joinToString(",")

        if (Files.exists(keystore) && previous != current) {
            Log.info(TAG, "Les adreces de l'equip han canviat: es regenera el certificat")
            Files.deleteIfExists(keystore)
            Files.deleteIfExists(truststore)
        }
        if (!Files.exists(keystore)) {
            generateKeystore(keystore, password, current)
            Files.writeString(sanFile, current)
        }
        if (!Files.exists(truststore)) exportTruststore(keystore, truststore, password)

        Log.info(TAG, "Certificat vàlid per a: ${names.joinToString { it.substringAfter(':') }}")
    }

    /**
     * Noms alternatius (SAN) del certificat: `localhost`, `127.0.0.1`, el nom de l'equip
     * i totes les adreces IPv4 de les interfícies actives, més els noms de [extra].
     */
    fun subjectAltNames(extra: List<String> = emptyList()): List<String> {
        val names = linkedSetOf("dns:localhost", "ip:127.0.0.1")
        runCatching { InetAddress.getLocalHost().hostName }.getOrNull()
            ?.takeIf { DNS_NAME.matches(it) }
            ?.let { names += "dns:$it" }
        runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .map { it.hostAddress }
                .sorted()
                .forEach { names += "ip:$it" }
        }
        extra.map { it.trim() }.filter { it.isNotEmpty() }.forEach { name ->
            when {
                IPV4.matches(name) -> names += "ip:$name"
                DNS_NAME.matches(name) -> names += "dns:$name"
                else -> Log.warn(TAG, "Nom no vàlid per al certificat, s'ignora: $name")
            }
        }
        return names.toList()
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

    private fun generateKeystore(keystore: Path, password: String, sanList: String) {
        val keytool = File(System.getProperty("java.home"), "bin" + File.separator + keytoolExecutable()).path
        Log.info(TAG, "Generant certificat autosignat amb keytool a $keystore")
        val process = ProcessBuilder(
            keytool, "-genkeypair",
            "-alias", ALIAS,
            "-keyalg", "RSA", "-keysize", "2048",
            "-validity", "365",
            "-dname", "CN=localhost, OU=DAM, O=Tello Mission Control Hub, C=ES",
            "-ext", "SAN=$sanList",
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
