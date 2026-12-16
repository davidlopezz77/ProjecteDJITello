package cat.inslaferreria.tello

import cat.inslaferreria.tello.common.Protocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ProtocolTest {

    @Test
    fun `analitza una ordre de vol amb token`() {
        val cmd = assertNotNull(Protocol.parseFlightCommand("COMMAND:takeoff;TOKEN:a1b2c3d4-0000-1111-2222-333344445555"))
        assertEquals("takeoff", cmd.command)
        assertEquals("a1b2c3d4-0000-1111-2222-333344445555", cmd.token)
    }

    @Test
    fun `una ordre sense token te el token null`() {
        assertNull(assertNotNull(Protocol.parseFlightCommand("COMMAND:land;TOKEN:-")).token)
        assertNull(assertNotNull(Protocol.parseFlightCommand("COMMAND:land")).token)
    }

    @Test
    fun `construeix i torna a analitzar la mateixa ordre`() {
        val line = Protocol.command("forward 100", "abc")
        assertEquals("COMMAND:forward 100;TOKEN:abc", line)
        assertEquals(Protocol.FlightCommand("forward 100", "abc"), Protocol.parseFlightCommand(line))
    }

    @Test
    fun `valida els rangs del SDK`() {
        assertNull(Protocol.validateFlightCommand("forward 100"))
        assertNull(Protocol.validateFlightCommand("cw 90"))
        assertNull(Protocol.validateFlightCommand("flip f"))
        assertNull(Protocol.validateFlightCommand("battery?"))
        assertNotNull(Protocol.validateFlightCommand("forward 10"))
        assertNotNull(Protocol.validateFlightCommand("cw 400"))
        assertNotNull(Protocol.validateFlightCommand("flip x"))
        assertNotNull(Protocol.validateFlightCommand("takeoff ara"))
    }

    @Test
    fun `no permet ordres reservades al broker`() {
        assertNotNull(Protocol.validateFlightCommand("command"))
        assertNotNull(Protocol.validateFlightCommand("wifi xarxa clau"))
    }

    @Test
    fun `llegeix els camps de GRANTED i QUEUE`() {
        val granted = Protocol.fields(Protocol.granted("tok-123", 60))
        assertEquals("tok-123", granted["TOKEN"])
        assertEquals("60", granted["TTL"])

        val queue = Protocol.fields(Protocol.queue("pilot1", listOf("pilot2", "pilot3"), 42))
        assertEquals("pilot1", queue["PILOT"])
        assertEquals("pilot2,pilot3", queue["WAITING"])
        assertEquals("42", queue["REMAINING"])
    }
}
