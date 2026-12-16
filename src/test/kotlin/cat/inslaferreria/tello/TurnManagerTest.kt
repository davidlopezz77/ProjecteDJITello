package cat.inslaferreria.tello

import cat.inslaferreria.tello.server.RevokeReason
import cat.inslaferreria.tello.server.TurnEvent
import cat.inslaferreria.tello.server.TurnManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TurnManagerTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun tearDown() = scope.cancel()

    @Test
    fun `el primer client rep el torn i els altres esperen en ordre FIFO`() = runBlocking<Unit> {
        val turns = TurnManager(scope, ttlSeconds = 60)
        val a = turns.requestControl("A", "anna")
        val b = turns.requestControl("B", "bernat")
        val c = turns.requestControl("C", "carla")

        assertEquals(0, a.position)
        assertEquals(1, b.position)
        assertEquals(2, c.position)
        assertTrue(a.grant.isCompleted)
        assertFalse(b.grant.isCompleted)

        val snapshot = turns.snapshot.value
        assertEquals("anna", snapshot.pilot?.username)
        assertEquals(listOf("bernat", "carla"), snapshot.waiting.map { it.username })
    }

    @Test
    fun `en alliberar el torn passa al seguent amb un token nou`() = runBlocking<Unit> {
        val turns = TurnManager(scope, ttlSeconds = 60)
        val first = turns.requestControl("A", "anna").grant.await()
        val second = turns.requestControl("B", "bernat")

        assertTrue(turns.release(first.token))
        val grantB = withTimeout(1_000) { second.grant.await() }
        assertEquals("B", grantB.clientId)
        assertNotEquals(first.token, grantB.token)

        // El token antic ja no serveix.
        assertNotNull(turns.checkToken("A", first.token))
        assertNull(turns.checkToken("B", grantB.token))
    }

    @Test
    fun `rebutja tokens absents, falsos o d'una altra sessio`() = runBlocking<Unit> {
        val turns = TurnManager(scope, ttlSeconds = 60)
        val grant = turns.requestControl("A", "anna").grant.await()

        assertNull(turns.checkToken("A", grant.token))
        assertNotNull(turns.checkToken("A", null))
        assertNotNull(turns.checkToken("A", "00000000-0000-0000-0000-000000000000"))
        assertNotNull(turns.checkToken("B", grant.token))
    }

    @Test
    fun `el token caduca sol i el torn passa al seguent`() = runBlocking<Unit> {
        val turns = TurnManager(scope, ttlSeconds = 1)
        val first = turns.requestControl("A", "anna").grant.await()
        val second = turns.requestControl("B", "bernat")

        val revoked = async { turns.events.filterIsInstance<TurnEvent.Revoked>().first() }
        val grantB = withTimeout(3_000) { second.grant.await() }

        assertEquals("B", grantB.clientId)
        assertEquals(RevokeReason.EXPIRED, revoked.await().reason)
        assertNotNull(turns.checkToken("A", first.token))
    }

    @Test
    fun `si el pilot es desconnecta el torn passa al seguent`() = runBlocking<Unit> {
        val turns = TurnManager(scope, ttlSeconds = 60)
        turns.requestControl("A", "anna")
        val second = turns.requestControl("B", "bernat")

        turns.leave("A")
        assertEquals("B", withTimeout(1_000) { second.grant.await() }.clientId)
    }

    @Test
    fun `peticions concurrents no trenquen l'exclusio mutua`() = runBlocking<Unit> {
        val turns = TurnManager(scope, ttlSeconds = 60)
        val requests = (1..50).map { i ->
            async(Dispatchers.Default) { turns.requestControl("C$i", "user$i") }
        }.awaitAll()

        // Exactament un pilot i 49 clients en cua, cadascun amb una posició única.
        assertEquals(1, requests.count { it.position == 0 })
        assertEquals((1..49).toList(), requests.map { it.position }.filter { it > 0 }.sorted())
        assertEquals(49, turns.snapshot.value.waiting.size)
    }
}
