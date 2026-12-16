package cat.inslaferreria.tello.client

import cat.inslaferreria.tello.common.Protocol

enum class TelemetryMode { OFF, SUMMARY, ALL }

/** Presentacio per consola dels missatges del broker. */
class ConsoleUi(private val state: ClientState) {

    @Volatile
    var telemetryMode = TelemetryMode.SUMMARY

    private var telemetryCount = 0
    private val lock = Any()

    fun banner(host: String, port: Int, tls: String) = print(
        """
        |==============================================
        |   TELLO MISSION CONTROL HUB - Client
        |   Connectat a $host:$port
        |   Canal xifrat: $tls
        |==============================================
        |""".trimMargin() + "\n",
    )

    fun help() = print(
        """
        |Ordres del client:
        |  demanar | request        demana el torn de vol (cua FIFO)
        |  alliberar | release      allibera el torn
        |  estat | status           estat de la cua
        |  tel on|off|resum         telemetria: totes / cap / una de cada 5
        |  raw <text>               envia una linia de protocol tal qual (proves)
        |  sortir | quit
        |Ordres de vol (cal tenir el torn): takeoff, land, up 50, down 50, left 50,
        |  right 50, forward 100, back 100, cw 90, ccw 90, flip f, speed 50,
        |  battery?, height?, emergency ...
        |""".trimMargin() + "\n",
    )

    fun showServerLine(line: String) {
        val text = when {
            line.startsWith(Protocol.TELEMETRY) -> formatTelemetry(line) ?: return
            line.startsWith(Protocol.GRANTED) ->
                ">>> TENS EL CONTROL DEL DRON durant ${state.remainingSeconds} s. Token: ${state.token}"
            line.startsWith(Protocol.REVOKED) ->
                ">>> Has perdut el control (${line.substringAfter("REASON:")}). Tornes a ser observador."
            line.startsWith(Protocol.QUEUED) ->
                "En cua: posicio ${line.substringAfter("POSITION:")}. Esperant el torn..."
            line.startsWith(Protocol.QUEUE) -> formatQueue(line)
            line.startsWith(Protocol.RESULT) -> {
                val f = Protocol.fields(line)
                "OK  ${line.substringAfter("RESULT:").substringBefore(";")} -> ${f["RESPONSE"]}"
            }
            line.startsWith(Protocol.REJECTED) ->
                "ERR ${line.substringAfter("REJECTED:").substringBefore(";")} rebutjada: ${line.substringAfter("REASON:")}"
            line.startsWith(Protocol.PONG) -> return
            else -> line
        }
        synchronized(lock) { println("${prefix()} $text") }
    }

    fun info(message: String) = synchronized(lock) { println("${prefix()} $message") }

    fun ask(prompt: String): String? {
        print(prompt)
        return readlnOrNull()?.trim()
    }

    /** Llegeix la contrasenya sense mostrar-la si hi ha consola interactiva. */
    fun askPassword(prompt: String): String? {
        val console = System.console()
        return if (console != null) console.readPassword(prompt)?.let { String(it) } else ask(prompt)
    }

    private fun prefix(): String =
        if (state.isPilot) "[PILOT ${state.remainingSeconds}s]" else "[OBSERVADOR]"

    private fun formatQueue(line: String): String {
        val f = Protocol.fields(line)
        return "Cua -> pilot: ${f["PILOT"]} | esperant: ${f["WAITING"]} | temps restant pilot: ${f["REMAINING"]} s"
    }

    private fun formatTelemetry(line: String): String? {
        when (telemetryMode) {
            TelemetryMode.OFF -> return null
            TelemetryMode.SUMMARY -> if (telemetryCount++ % 5 != 0) return null
            TelemetryMode.ALL -> Unit
        }
        val values = line.removePrefix(Protocol.TELEMETRY).trim().split(';')
            .associate { it.substringBefore('=') to it.substringAfter('=') }
        return "Telemetria - bateria ${values["bat"]}% - alsada ${values["h"]} cm - " +
            "temp ${values["templ"]}-${values["temph"]}C - velocitat ${values["speed"]} - yaw ${values["yaw"]} graus"
    }
}
