package cat.inslaferreria.tello.client

import cat.inslaferreria.tello.common.Protocol

/**
 * Estat local del client, actualitzat a partir dels missatges del servidor.
 * El rol canvia d'Observador a Pilot quan arriba `GRANTED` i torna a Observador amb `REVOKED`.
 */
class ClientState {
    @Volatile
    var username: String? = null

    @Volatile
    var token: String? = null
        private set

    @Volatile
    var tokenExpiresAt: Long = 0
        private set

    @Volatile
    var connected: Boolean = true

    @Volatile
    var lastQueue: String = ""
        private set

    val isPilot: Boolean get() = token != null && System.currentTimeMillis() < tokenExpiresAt

    val remainingSeconds: Long
        get() = ((tokenExpiresAt - System.currentTimeMillis()) / 1000).coerceAtLeast(0)

    fun apply(line: String) {
        when {
            line.startsWith(Protocol.GRANTED) -> {
                val fields = Protocol.fields(line)
                token = fields["TOKEN"]
                val ttl = fields["TTL"]?.toLongOrNull() ?: Protocol.SESSION_TTL_SECONDS
                tokenExpiresAt = System.currentTimeMillis() + ttl * 1000
            }
            line.startsWith(Protocol.REVOKED) -> {
                token = null
                tokenExpiresAt = 0
            }
            line.startsWith(Protocol.QUEUE) -> lastQueue = line
            line.startsWith(Protocol.BYE) -> connected = false
        }
    }
}
