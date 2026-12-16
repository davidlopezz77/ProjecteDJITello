package cat.inslaferreria.tello

import cat.inslaferreria.tello.server.DroneException
import cat.inslaferreria.tello.server.DroneLink
import cat.inslaferreria.tello.server.TelemetryReceiver
import cat.inslaferreria.tello.simulator.SimulatedDrone
import cat.inslaferreria.tello.simulator.TelloSimulator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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

    @Test
    fun `DroneLink i TelemetryReceiver funcionen contra el simulador UDP`() = runBlocking<Unit> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        // Port 0: el sistema operatiu tria ports lliures per no xocar amb un broker en marxa.
        val receiver = TelemetryReceiver(0, scope).also { it.start() }
        val simulator = TelloSimulator(commandPort = 0, statePort = receiver.localPort, telemetryIntervalMs = 50).start()
        val link = DroneLink("127.0.0.1", simulator.localPort)

        try {
            link.enterSdkMode()
            assertTrue(link.send("battery?").toInt() in 0..100)

            link.send("takeoff")
            assertTrue(link.flying.get())

            val telemetry = withTimeout(3_000) { receiver.flow.first { it.height > 0 } }
            assertEquals(80, telemetry.height)

            assertFailsWith<DroneException> { link.send("forward 5000") }

            link.send("land")
            assertFalse(link.flying.get())
        } finally {
            link.close()
            receiver.close()
            simulator.close()
            scope.cancel()
        }
    }
}
