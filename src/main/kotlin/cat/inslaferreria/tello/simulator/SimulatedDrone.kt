package cat.inslaferreria.tello.simulator

import cat.inslaferreria.tello.common.Telemetry
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Model d'estat del dron simulat. Interpreta les ordres del SDK 2.0 del Tello
 * i retorna la mateixa resposta que donaria el dron real (`ok`, `error ...` o un valor).
 *
 * No fa cap operació de xarxa: així es pot provar amb tests unitaris.
 * Totes les operacions són `@Synchronized` perquè el fil de telemetria i el
 * d'ordres hi accedeixen alhora.
 */
class SimulatedDrone(
    private val clock: () -> Long = System::currentTimeMillis,
) {
    var sdkMode = false
        private set
    var flying = false
        private set

    // Posició relativa al punt d'enlairament (cm) i orientació (graus).
    private var x = 0.0
    private var y = 0.0
    private var z = 0
    private var yaw = 0
    private var speedCmS = 50
    private var batteryMilli = 87_000 // bateria en mil·lèsimes de %
    private var motorSeconds = 0
    private var lastCommandAt = clock()
    private var lastTickAt = clock()
    private var vx = 0
    private var vy = 0
    private var vz = 0

    val battery: Int @Synchronized get() = batteryMilli / 1000
    val height: Int @Synchronized get() = z

    /** Resultat d'una ordre: la resposta i el temps que trigaria el dron real a executar-la. */
    data class Outcome(val response: String, val durationMs: Long = 0)

    @Synchronized
    fun handle(rawCommand: String): Outcome {
        val parts = rawCommand.trim().split(Regex("\\s+"))
        val name = parts.first().lowercase()
        val args = parts.drop(1)
        lastCommandAt = clock()

        if (name == "command") {
            sdkMode = true
            return Outcome("ok")
        }
        if (!sdkMode) return Outcome("error Not in SDK mode")

        // Ordres de lectura (xxx?)
        when (name) {
            "battery?" -> return Outcome(battery.toString())
            "speed?" -> return Outcome(speedCmS.toString())
            "time?" -> return Outcome("${motorSeconds}s")
            "height?" -> return Outcome("${z / 10}dm")
            "temp?" -> return Outcome("${templ()}~${templ() + 2}C")
            "attitude?" -> return Outcome("pitch:0;roll:0;yaw:$yaw;")
            "baro?" -> return Outcome("%.2f".format(java.util.Locale.ROOT, baro()))
            "tof?" -> return Outcome("${tof()}mm")
            "wifi?" -> return Outcome("90")
            "sdk?" -> return Outcome("20")
            "sn?" -> return Outcome("0TQZSIMULATOR01")
        }

        fun intArg(i: Int) = args.getOrNull(i)?.toIntOrNull()

        return when (name) {
            "takeoff" -> {
                if (flying) Outcome("error Already flying")
                else if (battery < 10) Outcome("error No valid imu / low battery")
                else {
                    flying = true
                    z = 80
                    Outcome("ok", 2_500)
                }
            }
            "land" -> {
                if (!flying) Outcome("error Not flying") else {
                    flying = false
                    z = 0
                    Outcome("ok", 2_500)
                }
            }
            "emergency" -> {
                flying = false
                z = 0
                Outcome("ok")
            }
            "stop" -> Outcome("ok")
            "streamon", "streamoff" -> Outcome("ok")
            "speed" -> {
                val v = intArg(0)
                if (v == null || v !in 10..100) Outcome("error") else {
                    speedCmS = v
                    Outcome("ok")
                }
            }
            "up", "down", "left", "right", "forward", "back" -> {
                val d = intArg(0)
                when {
                    !flying -> Outcome("error Not flying")
                    d == null || d !in 20..500 -> Outcome("error Out of range")
                    else -> {
                        move(name, d)
                        Outcome("ok", travelTime(d))
                    }
                }
            }
            "cw", "ccw" -> {
                val deg = intArg(0)
                when {
                    !flying -> Outcome("error Not flying")
                    deg == null || deg !in 1..360 -> Outcome("error Out of range")
                    else -> {
                        yaw = normalizeYaw(if (name == "cw") yaw + deg else yaw - deg)
                        Outcome("ok", (deg * 10L).coerceAtMost(3_000))
                    }
                }
            }
            "flip" -> when {
                !flying -> Outcome("error Not flying")
                args.firstOrNull() !in setOf("l", "r", "f", "b") -> Outcome("error")
                battery < 50 -> Outcome("error Low battery for flip")
                else -> Outcome("ok", 1_500)
            }
            "go" -> {
                val v = args.mapNotNull { it.toIntOrNull() }
                if (!flying) Outcome("error Not flying")
                else if (v.size != 4) Outcome("error")
                else {
                    x += v[0]; y += v[1]; z = (z + v[2]).coerceIn(20, 1000)
                    Outcome("ok", 2_000)
                }
            }
            "curve" -> if (!flying) Outcome("error Not flying") else Outcome("ok", 3_000)
            "rc" -> {
                val v = args.mapNotNull { it.toIntOrNull() }
                if (v.size != 4) Outcome("error") else {
                    vx = v[0] / 10; vy = v[1] / 10; vz = v[2] / 10
                    Outcome("ok")
                }
            }
            else -> Outcome("error Unknown command '$name'")
        }
    }

    /**
     * Avança el rellotge intern: descarrega la bateria i aplica la seguretat del
     * Tello real (aterra sol si no rep cap ordre en 15 segons).
     * Retorna `true` si s'ha produït un aterratge automàtic.
     */
    @Synchronized
    fun tick(): Boolean {
        val now = clock()
        val elapsed = now - lastTickAt
        lastTickAt = now
        if (flying) {
            motorSeconds += (elapsed / 1000).toInt()
            batteryMilli = (batteryMilli - (elapsed * 50 / 1000).toInt()).coerceAtLeast(0) // ~1 % cada 20 s
        } else {
            batteryMilli = (batteryMilli - (elapsed * 8 / 1000).toInt()).coerceAtLeast(0) // ~1 % cada 2 min
        }
        if (flying && (now - lastCommandAt > AUTO_LAND_MS || battery <= 5)) {
            flying = false
            z = 0
            return true
        }
        return false
    }

    @Synchronized
    fun telemetry(): Telemetry = Telemetry(
        pitch = 0,
        roll = 0,
        yaw = yaw,
        vgx = if (flying) vx else 0,
        vgy = if (flying) vy else 0,
        vgz = if (flying) vz else 0,
        templ = templ(),
        temph = templ() + 2,
        tof = tof() / 10,
        height = z,
        battery = battery,
        baro = baro(),
        flightTime = motorSeconds,
        agx = 0.0,
        agy = 0.0,
        agz = -1000.0,
    )

    private fun move(direction: String, distance: Int) {
        val rad = Math.toRadians(yaw.toDouble())
        when (direction) {
            "up" -> z = (z + distance).coerceAtMost(1000)
            "down" -> z = (z - distance).coerceAtLeast(20)
            "forward" -> { x += distance * cos(rad); y += distance * sin(rad) }
            "back" -> { x -= distance * cos(rad); y -= distance * sin(rad) }
            "right" -> { x -= distance * sin(rad); y += distance * cos(rad) }
            "left" -> { x += distance * sin(rad); y -= distance * cos(rad) }
        }
    }

    private fun travelTime(distanceCm: Int): Long = (distanceCm * 1000L / speedCmS).coerceIn(500, 4_000)

    private fun templ() = 55 + (motorSeconds / 30).coerceAtMost(20)

    private fun tof() = if (flying) z * 10 else 100

    private fun baro() = 120.0 + z / 100.0

    private fun normalizeYaw(value: Int): Int {
        var v = value % 360
        if (v > 180) v -= 360
        if (v <= -180) v += 360
        return v
    }

    /** Posició aproximada, útil per als logs del simulador. */
    @Synchronized
    fun positionDescription(): String = "x=${x.roundToInt()} y=${y.roundToInt()} z=$z yaw=$yaw"

    companion object {
        const val AUTO_LAND_MS = 15_000L
    }
}
