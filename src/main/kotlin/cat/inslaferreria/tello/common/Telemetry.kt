package cat.inslaferreria.tello.common

import java.time.Instant
import kotlin.math.sqrt

/**
 * Captura de l'estat del dron rebuda pel port UDP 8890.
 *
 * El Tello (SDK 2.0) envia cadenes del tipus:
 * `pitch:0;roll:0;yaw:0;vgx:0;vgy:0;vgz:0;templ:60;temph:62;tof:10;h:0;bat:87;baro:120.50;time:0;agx:0.00;agy:0.00;agz:-1000.00;`
 */
data class Telemetry(
    val pitch: Int = 0,
    val roll: Int = 0,
    val yaw: Int = 0,
    /** Velocitat a l'eix X (dm/s segons el SDK). */
    val vgx: Int = 0,
    val vgy: Int = 0,
    val vgz: Int = 0,
    /** Temperatura mínima en °C. */
    val templ: Int = 0,
    /** Temperatura màxima en °C. */
    val temph: Int = 0,
    /** Distància ToF al terra en cm. */
    val tof: Int = 0,
    /** Alçada en cm. */
    val height: Int = 0,
    /** Bateria en %. */
    val battery: Int = 0,
    /** Baròmetre en cm. */
    val baro: Double = 0.0,
    /** Temps de motors en s. */
    val flightTime: Int = 0,
    val agx: Double = 0.0,
    val agy: Double = 0.0,
    val agz: Double = 0.0,
    val receivedAt: Instant = Instant.now(),
) {
    /** Mòdul de la velocitat a partir dels tres eixos. */
    val speed: Double
        get() = sqrt((vgx * vgx + vgy * vgy + vgz * vgz).toDouble())

    /** Línia compacta per enviar als clients pel canal TCP. */
    fun toProtocolLine(): String =
        "bat=$battery;h=$height;tof=$tof;templ=$templ;temph=$temph;" +
            "speed=${"%.1f".format(java.util.Locale.ROOT, speed)};yaw=$yaw;pitch=$pitch;roll=$roll;time=$flightTime"

    /** Representació en el format original del Tello (la fa servir el simulador). */
    fun toTelloString(): String =
        "pitch:$pitch;roll:$roll;yaw:$yaw;vgx:$vgx;vgy:$vgy;vgz:$vgz;templ:$templ;temph:$temph;" +
            "tof:$tof;h:$height;bat:$battery;baro:${"%.2f".format(java.util.Locale.ROOT, baro)};time:$flightTime;" +
            "agx:${"%.2f".format(java.util.Locale.ROOT, agx)};agy:${"%.2f".format(java.util.Locale.ROOT, agy)};" +
            "agz:${"%.2f".format(java.util.Locale.ROOT, agz)};\r\n"

    companion object {
        /**
         * Converteix el text rebut del dron en un objecte [Telemetry].
         * Retorna `null` si la cadena no conté cap camp reconegut.
         * Els camps desconeguts (p. ex. els del Mission Pad) s'ignoren.
         */
        fun parse(raw: String, receivedAt: Instant = Instant.now()): Telemetry? {
            val fields = raw.trim()
                .split(';')
                .mapNotNull { part ->
                    val idx = part.indexOf(':')
                    if (idx <= 0) null else part.substring(0, idx).trim() to part.substring(idx + 1).trim()
                }
                .toMap()

            if (fields.isEmpty() || !fields.containsKey("bat")) return null

            fun int(key: String) = fields[key]?.toDoubleOrNull()?.toInt() ?: 0
            fun dbl(key: String) = fields[key]?.toDoubleOrNull() ?: 0.0

            return Telemetry(
                pitch = int("pitch"),
                roll = int("roll"),
                yaw = int("yaw"),
                vgx = int("vgx"),
                vgy = int("vgy"),
                vgz = int("vgz"),
                templ = int("templ"),
                temph = int("temph"),
                tof = int("tof"),
                height = int("h"),
                battery = int("bat"),
                baro = dbl("baro"),
                flightTime = int("time"),
                agx = dbl("agx"),
                agy = dbl("agy"),
                agz = dbl("agz"),
                receivedAt = receivedAt,
            )
        }
    }
}
