package cat.inslaferreria.tello.security

import cat.inslaferreria.tello.common.Log
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * RA5 - Magatzem d'usuaris en un fitxer local.
 *
 * Format de cada linia: `usuari:salBase64:hashBase64` (les linies que comencen per `#` son comentaris).
 * Si el fitxer no existeix, es crea amb uns usuaris de demostracio.
 */
class UserStore(private val file: Path) {

    private val users = ConcurrentHashMap<String, PasswordHash>()

    fun load(): UserStore {
        if (!Files.exists(file)) {
            Files.createDirectories(file.toAbsolutePath().parent)
            DEMO_USERS.forEach { (user, pass) -> users[user] = PasswordHasher.hash(pass) }
            save()
            Log.info(TAG, "Creat $file amb usuaris de demostracio: ${DEMO_USERS.keys.joinToString()} (contrasenya: ${DEMO_USERS.values.first()})")
        } else {
            Files.readAllLines(file, StandardCharsets.UTF_8)
                .filter { it.isNotBlank() && !it.startsWith("#") }
                .forEach { line ->
                    val parts = line.split(':')
                    if (parts.size == 3) users[parts[0]] = PasswordHash(parts[1], parts[2])
                }
            Log.info(TAG, "Carregats ${users.size} usuaris de $file")
        }
        return this
    }

    /** Afegeix o actualitza un usuari i desa el fitxer. */
    @Synchronized
    fun addUser(username: String, password: String) {
        require(USERNAME_REGEX.matches(username)) { "Nom d'usuari no valid (3-20 caracters: lletres, numeros, _ o -)" }
        require(password.length >= 6) { "La contrasenya ha de tenir com a minim 6 caracters" }
        users[username] = PasswordHasher.hash(password)
        save()
    }

    fun authenticate(username: String, password: String): Boolean {
        val stored = users[username]
        if (stored == null) {
            // Es calcula igualment un resum per no revelar per temps si l'usuari existeix.
            PasswordHasher.verify(password, DUMMY_HASH)
            return false
        }
        return PasswordHasher.verify(password, stored)
    }

    fun usernames(): List<String> = users.keys.sorted()

    @Synchronized
    private fun save() {
        val lines = listOf("# Tello Mission Control Hub - usuaris (usuari:sal:sha256) - NO editar a ma") +
            users.entries.sortedBy { it.key }.map { (user, h) -> "$user:${h.salt}:${h.hash}" }
        Files.write(file, lines, StandardCharsets.UTF_8)
    }

    companion object {
        private const val TAG = "USERS"
        private val USERNAME_REGEX = Regex("[A-Za-z0-9_-]{3,20}")
        private val DUMMY_HASH = PasswordHasher.hash("dummy-password")

        /** Usuaris inicials per a la demostracio (es poden canviar amb `--add-user`). */
        val DEMO_USERS = linkedMapOf(
            "pilot1" to "tello1234",
            "pilot2" to "tello1234",
            "pilot3" to "tello1234",
        )
    }
}
