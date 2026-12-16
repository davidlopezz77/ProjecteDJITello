package cat.inslaferreria.tello

import cat.inslaferreria.tello.security.PasswordHasher
import cat.inslaferreria.tello.security.TlsConfig
import cat.inslaferreria.tello.security.UserStore
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class SecurityTest {

    @Test
    fun `verifica la contrasenya correcta i rebutja la incorrecta`() {
        val stored = PasswordHasher.hash("tello1234")
        assertTrue(PasswordHasher.verify("tello1234", stored))
        assertFalse(PasswordHasher.verify("tello12345", stored))
    }

    @Test
    fun `la mateixa contrasenya genera resums diferents gracies a la sal`() {
        val a = PasswordHasher.hash("secret")
        val b = PasswordHasher.hash("secret")
        assertNotEquals(a.salt, b.salt)
        assertNotEquals(a.hash, b.hash)
    }

    @Test
    fun `el certificat inclou localhost i els noms addicionals`() {
        val names = TlsConfig.subjectAltNames(listOf("192.168.1.50", "tello-hub", "nom no valid!"))
        assertTrue("dns:localhost" in names)
        assertTrue("ip:127.0.0.1" in names)
        assertTrue("ip:192.168.1.50" in names)
        assertTrue("dns:tello-hub" in names)
        assertFalse(names.any { it.contains("no valid") })
    }

    @Test
    fun `el fitxer d'usuaris no conte contrasenyes en clar`() {
        val dir = Files.createTempDirectory("tello-users")
        val file = dir.resolve("users.db")
        val store = UserStore(file).load()
        store.addUser("maria", "contrasenya-secreta")

        val content = Files.readString(file)
        assertFalse(content.contains("contrasenya-secreta"))
        assertFalse(content.contains("tello1234"))

        val reloaded = UserStore(file).load()
        assertTrue(reloaded.authenticate("maria", "contrasenya-secreta"))
        assertTrue(reloaded.authenticate("pilot1", "tello1234"))
        assertFalse(reloaded.authenticate("maria", "dolenta"))
        assertFalse(reloaded.authenticate("inexistent", "tello1234"))
    }
}
