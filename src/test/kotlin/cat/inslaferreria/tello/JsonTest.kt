package cat.inslaferreria.tello

import cat.inslaferreria.tello.api.Json
import kotlin.test.Test
import kotlin.test.assertEquals

class JsonTest {

    @Test
    fun `serialitza objectes, llistes i valors simples`() {
        val json = Json.encode(
            mapOf(
                "pilot" to null,
                "size" to 2,
                "ok" to true,
                "waiting" to listOf("anna", "bernat"),
                "battery" to 87.5,
            ),
        )
        assertEquals("""{"pilot":null,"size":2,"ok":true,"waiting":["anna","bernat"],"battery":87.5}""", json)
    }

    @Test
    fun `escapa els caracters especials`() {
        assertEquals("\"diu \\\"hola\\\"\\n\\\\\"", Json.encode("diu \"hola\"\n\\"))
    }
}
