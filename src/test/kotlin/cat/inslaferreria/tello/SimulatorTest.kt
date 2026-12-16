package cat.inslaferreria.tello

import cat.inslaferreria.tello.simulator.SimulatedDrone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SimulatorTest {

    @Test
    fun `el dron simulat exigeix el mode SDK i estar en vol`() {
        val drone = SimulatedDrone()
        assertTrue(drone.handle("takeoff").response.startsWith("error"))
        assertEquals("ok", drone.handle("command").response)
        assertTrue(drone.handle("forward 100").response.startsWith("error")) // encara no vola
        assertEquals("ok", drone.handle("takeoff").response)
        assertEquals("ok", drone.handle("up 50").response)
        assertEquals(130, drone.height)
        assertEquals("ok", drone.handle("land").response)
        assertEquals(0, drone.height)
    }

    @Test
    fun `el dron simulat aterra sol als 15 segons sense ordres`() {
        var now = 0L
        val drone = SimulatedDrone(clock = { now })
        drone.handle("command")
        drone.handle("takeoff")
        now += 10_000
        assertFalse(drone.tick())
        now += 6_000
        assertTrue(drone.tick())
        assertFalse(drone.flying)
    }
}
