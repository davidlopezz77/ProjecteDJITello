package cat.inslaferreria.tello.common

/**
 * Protocol de text (una ordre per linia, UTF-8) entre l'aplicacio client i el broker
 * sobre el canal TCP xifrat amb TLS.
 *
 * Client -> Servidor
 * ```
 * LOGIN <usuari> <contrasenya>
 * REQUEST                              demana el torn de vol (entra a la cua FIFO)
 * COMMAND:<ordre tello>;TOKEN:<uuid>   ordre de vol (nomes el pilot actiu)
 * RELEASE;TOKEN:<uuid>                 allibera el torn abans d'hora
 * STATUS                               estat de la cua
 * TELEMETRY ON|OFF                     activa/desactiva la difusio de telemetria
 * PING
 * QUIT
 * ```
 *
 * Servidor -> Client
 * ```
 * WELCOME <versio>;MODE:<REAL|SIMULATION>
 * AUTH_OK <usuari> | AUTH_FAIL <motiu>
 * QUEUED POSITION:<n>
 * GRANTED TOKEN:<uuid>;TTL:<segons>
 * RESULT:<ordre>;STATUS:OK;RESPONSE:<resposta del dron>
 * REJECTED:<ordre>;REASON:<motiu>
 * REVOKED REASON:<EXPIRED|RELEASED|DISCONNECTED|SHUTDOWN>
 * QUEUE PILOT:<usuari|->;WAITING:<u1,u2>;REMAINING:<s>
 * TELEMETRY bat=..;h=..;...
 * INFO <text> | ERROR <text> | PONG | BYE
 * ```
 */
object Protocol {
    const val VERSION = "TelloHub/1.0"

    // --- Ports per defecte ---------------------------------------------------
    const val TELLO_IP = "192.168.10.1"
    const val TELLO_COMMAND_PORT = 8889
    const val TELLO_STATE_PORT = 8890

    /**
     * Port local des d'on el broker envia les ordres al dron (el mateix que fa servir
     * l'exemple oficial Tello3.py). El Tello respon a l'adresa i port que li van enviar
     * `command` primer, per aixo la deteccio i les ordres han de sortir del mateix port.
     */
    const val LOCAL_COMMAND_PORT = 9000

    /** Bateria minima (%) per permetre l'enlairament. */
    const val MIN_TAKEOFF_BATTERY = 15
    const val DEFAULT_TLS_PORT = 9443
    const val DEFAULT_HTTP_PORT = 8080

    /** Temps maxim de sessio del pilot actiu (segons), segons l'enunciat. */
    const val SESSION_TTL_SECONDS = 60L

    // --- Paraules clau -------------------------------------------------------
    const val LOGIN = "LOGIN"
    const val REQUEST = "REQUEST"
    const val COMMAND = "COMMAND"
    const val RELEASE = "RELEASE"
    const val STATUS = "STATUS"
    const val TELEMETRY = "TELEMETRY"
    const val PING = "PING"
    const val QUIT = "QUIT"

    const val WELCOME = "WELCOME"
    const val AUTH_OK = "AUTH_OK"
    const val AUTH_FAIL = "AUTH_FAIL"
    const val QUEUED = "QUEUED"
    const val GRANTED = "GRANTED"
    const val RESULT = "RESULT"
    const val REJECTED = "REJECTED"
    const val REVOKED = "REVOKED"
    const val QUEUE = "QUEUE"
    const val INFO = "INFO"
    const val ERROR = "ERROR"
    const val PONG = "PONG"
    const val BYE = "BYE"

    /**
     * Ordres del SDK del Tello que un pilot pot enviar.
     * `command`, `wifi` i `ap` queden fora: nomes el broker pot canviar el mode SDK
     * o la configuracio de xarxa del dron.
     */
    val ALLOWED_FLIGHT_COMMANDS = setOf(
        "takeoff", "land", "emergency", "stop",
        "up", "down", "left", "right", "forward", "back",
        "cw", "ccw", "flip", "go", "curve", "speed", "rc",
        "streamon", "streamoff",
        "battery?", "speed?", "time?", "height?", "temp?", "attitude?", "baro?", "tof?", "wifi?", "sdk?", "sn?",
    )

    // --- Missatges de client -> servidor -------------------------------------

    fun login(user: String, password: String) = "$LOGIN $user $password"

    fun command(command: String, token: String?) = "$COMMAND:${command.trim()};TOKEN:${token ?: "-"}"

    fun release(token: String?) = "$RELEASE;TOKEN:${token ?: "-"}"

    // --- Missatges de servidor -> client -------------------------------------

    fun welcome(mode: String) = "$WELCOME $VERSION;MODE:$mode"

    fun granted(token: String, ttlSeconds: Long) = "$GRANTED TOKEN:$token;TTL:$ttlSeconds"

    fun queued(position: Int) = "$QUEUED POSITION:$position"

    fun result(command: String, response: String) = "$RESULT:$command;STATUS:OK;RESPONSE:$response"

    fun rejected(command: String, reason: String) = "$REJECTED:$command;REASON:$reason"

    fun revoked(reason: String) = "$REVOKED REASON:$reason"

    fun queue(pilot: String?, waiting: List<String>, remainingSeconds: Long) =
        "$QUEUE PILOT:${pilot ?: "-"};WAITING:${waiting.joinToString(",").ifEmpty { "-" }};REMAINING:$remainingSeconds"

    // --- Analisi -------------------------------------------------------------

    /** Ordre de vol ja descomposta: `COMMAND:takeoff;TOKEN:a1b2...`. */
    data class FlightCommand(val command: String, val token: String?)

    /**
     * Analitza una linia `COMMAND:<ordre>;TOKEN:<uuid>`.
     * Retorna `null` si la linia no segueix el format.
     */
    fun parseFlightCommand(line: String): FlightCommand? {
        if (!line.startsWith("$COMMAND:")) return null
        val body = line.removePrefix("$COMMAND:")
        val tokenIdx = body.lastIndexOf(";TOKEN:")
        val command = (if (tokenIdx >= 0) body.substring(0, tokenIdx) else body).trim()
        val token = if (tokenIdx >= 0) body.substring(tokenIdx + ";TOKEN:".length).trim() else null
        if (command.isEmpty()) return null
        return FlightCommand(command, token?.takeIf { it.isNotEmpty() && it != "-" })
    }

    /** Extreu el token d'una linia `RELEASE;TOKEN:<uuid>`. */
    fun parseReleaseToken(line: String): String? =
        line.substringAfter(";TOKEN:", "").trim().takeIf { it.isNotEmpty() && it != "-" }

    /** Llegeix els parells `CLAU:valor` separats per `;` (p. ex. de GRANTED o QUEUE). */
    fun fields(text: String): Map<String, String> =
        text.split(';').mapNotNull { part ->
            val idx = part.indexOf(':')
            if (idx <= 0) null else part.substring(0, idx).trim().substringAfterLast(' ') to part.substring(idx + 1).trim()
        }.toMap()

    /**
     * Valida que l'ordre de vol sigui una de les permeses i que els seus arguments
     * tinguin un format raonable. Retorna un missatge d'error o `null` si es valida.
     */
    fun validateFlightCommand(command: String): String? {
        val parts = command.trim().split(Regex("\\s+"))
        val name = parts.first().lowercase()
        if (name !in ALLOWED_FLIGHT_COMMANDS) return "ordre desconeguda o no permesa '$name'"

        val args = parts.drop(1)
        fun intArg(i: Int) = args.getOrNull(i)?.toIntOrNull()
        return when (name) {
            "up", "down", "left", "right", "forward", "back" ->
                if (intArg(0) in 20..500 && args.size == 1) null else "$name necessita una distancia entre 20 i 500 cm"
            "cw", "ccw" ->
                if (intArg(0) in 1..360 && args.size == 1) null else "$name necessita uns graus entre 1 i 360"
            "flip" ->
                if (args.size == 1 && args[0] in setOf("l", "r", "f", "b")) null else "flip necessita l, r, f o b"
            "speed" ->
                if (intArg(0) in 10..100 && args.size == 1) null else "speed necessita un valor entre 10 i 100 cm/s"
            "go" ->
                if (args.size == 4 && args.all { it.toIntOrNull() != null }) null else "go necessita x y z velocitat"
            "curve" ->
                if (args.size == 7 && args.all { it.toIntOrNull() != null }) null else "curve necessita x1 y1 z1 x2 y2 z2 velocitat"
            "rc" ->
                if (args.size == 4 && args.all { it.toIntOrNull() in -100..100 }) null else "rc necessita quatre valors entre -100 i 100"
            else -> if (args.isEmpty()) null else "$name no admet arguments"
        }
    }
}
