package cat.inslaferreria.tello.common

import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * Registre senzill i segur entre fils.
 *
 * Totes les corrutines i fils del broker escriuen per la mateixa sortida estandard;
 * el bloqueig garanteix que les linies no es barregin entre si.
 */
object Log {
    private val formatter: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
    private val lock = Any()

    @Volatile
    var debugEnabled: Boolean = System.getProperty("tello.debug") == "true"

    fun info(tag: String, message: String) = write("INFO ", tag, message)

    fun warn(tag: String, message: String) = write("WARN ", tag, message)

    fun error(tag: String, message: String, error: Throwable? = null) {
        val detail = error?.let { " (${it::class.simpleName}: ${it.message})" } ?: ""
        write("ERROR", tag, message + detail)
    }

    fun debug(tag: String, message: String) {
        if (debugEnabled) write("DEBUG", tag, message)
    }

    private fun write(level: String, tag: String, message: String) {
        val line = "[${LocalTime.now().format(formatter)}] $level [${tag.padEnd(9)}] $message"
        synchronized(lock) {
            println(line)
        }
    }
}
