package cat.inslaferreria.tello.security

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** Contrasenya emmagatzemada: sal aleatòria + resum SHA-256, tots dos en Base64. */
data class PasswordHash(val salt: String, val hash: String)

/**
 * RA5 · Credencials en repòs.
 *
 * Les contrasenyes mai es guarden en clar: per a cada usuari es genera una sal
 * aleatòria de 16 bytes amb [SecureRandom], es concatena **abans** de la contrasenya
 * i se'n calcula el resum SHA-256: `hash = SHA-256(sal || contrasenya)`.
 */
object PasswordHasher {
    private const val SALT_BYTES = 16
    private val random = SecureRandom()
    private val encoder = Base64.getEncoder()
    private val decoder = Base64.getDecoder()

    fun hash(password: String): PasswordHash {
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        return PasswordHash(encoder.encodeToString(salt), encoder.encodeToString(digest(salt, password)))
    }

    /** Recalcula el resum amb la sal guardada i el compara en temps constant. */
    fun verify(password: String, stored: PasswordHash): Boolean {
        val salt = runCatching { decoder.decode(stored.salt) }.getOrNull() ?: return false
        val expected = runCatching { decoder.decode(stored.hash) }.getOrNull() ?: return false
        return MessageDigest.isEqual(digest(salt, password), expected)
    }

    private fun digest(salt: ByteArray, password: String): ByteArray {
        val sha256 = MessageDigest.getInstance("SHA-256")
        sha256.update(salt)
        sha256.update(password.toByteArray(StandardCharsets.UTF_8))
        return sha256.digest()
    }
}
