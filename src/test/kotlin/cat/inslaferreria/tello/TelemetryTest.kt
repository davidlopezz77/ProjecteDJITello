package cat.inslaferreria.tello

import cat.inslaferreria.tello.common.Telemetry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class TelemetryTest {

    private val sample =
        "pitch:1;roll:-2;yaw:90;vgx:3;vgy:4;vgz:0;templ:60;temph:62;tof:85;h:80;bat:87;baro:120.50;" +
            "time:12;agx:0.00;agy:1.50;agz:-1000.00;\r\n"

    @Test
    fun `analitza la cadena d'estat del Tello`() {
        val t = assertNotNull(Telemetry.parse(sample))
        assertEquals(87, t.battery)
        assertEquals(80, t.height)
        assertEquals(90, t.yaw)
        assertEquals(60, t.templ)
        assertEquals(62, t.temph)
        assertEquals(85, t.tof)
        assertEquals(120.5, t.baro)
        assertEquals(5.0, t.speed) // sqrt(3^2 + 4^2)
    }

    @Test
    fun `ignora els camps del Mission Pad`() {
        val t = assertNotNull(Telemetry.parse("mid:-1;x:0;y:0;z:0;mpry:0,0,0;$sample"))
        assertEquals(87, t.battery)
    }

    @Test
    fun `retorna null si no es telemetria`() {
        assertNull(Telemetry.parse("ok"))
        assertNull(Telemetry.parse(""))
    }

    @Test
    fun `el format generat es pot tornar a analitzar`() {
        val original = Telemetry(yaw = -45, height = 120, battery = 55, templ = 70, temph = 72, baro = 99.25)
        val parsed = assertNotNull(Telemetry.parse(original.toTelloString()))
        assertEquals(original.copy(receivedAt = parsed.receivedAt), parsed)
    }
}
