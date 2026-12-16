package cat.inslaferreria.tello.server

import cat.inslaferreria.tello.common.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/** Torn concedit a un client: el token UUID només és vàlid fins a [expiresAt]. */
data class Grant(
    val clientId: String,
    val username: String,
    val token: String,
    val grantedAt: Long,
    val expiresAt: Long,
) {
    fun remainingSeconds(now: Long = System.currentTimeMillis()): Long =
        ((expiresAt - now + 999) / 1000).coerceAtLeast(0)
}

enum class RevokeReason { EXPIRED, RELEASED, DISCONNECTED, SHUTDOWN }

sealed interface TurnEvent {
    data class Granted(val grant: Grant) : TurnEvent
    data class Revoked(val grant: Grant, val reason: RevokeReason) : TurnEvent
}

data class WaitingClient(val position: Int, val clientId: String, val username: String, val since: Long)

/** Fotografia immutable de la cua, publicada en un StateFlow (la llegeix l'API REST sense bloquejos). */
data class QueueSnapshot(val pilot: Grant?, val waiting: List<WaitingClient>) {
    fun positionOf(clientId: String): Int? = when {
        pilot?.clientId == clientId -> 0
        else -> waiting.firstOrNull { it.clientId == clientId }?.position
    }

    companion object {
        val EMPTY = QueueSnapshot(null, emptyList())
    }
}

/** Resultat de demanar el torn: posició actual (0 = ja és pilot) i la promesa del torn. */
class TurnRequest(val position: Int, val grant: CompletableDeferred<Grant>)

/**
 * RA2 + RA5 · Gestor de torns amb cua FIFO, exclusió mútua i token de sessió.
 *
 * - Tot l'estat (pilot actual + cua) està protegit per un únic [Mutex].
 * - Un client que demana el torn amb el dron ocupat rep un [CompletableDeferred]
 *   i queda en espera asíncrona (sense bloquejar cap fil) fins que li toca.
 * - En concedir el torn es genera un `UUID.randomUUID()` i s'arrenca un temporitzador
 *   de [ttlSeconds] segons; en exhaurir-se, el token es revoca i passa al següent.
 */
class TurnManager(
    private val scope: CoroutineScope,
    private val ttlSeconds: Long,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private class Waiter(
        val clientId: String,
        val username: String,
        val since: Long,
        val deferred: CompletableDeferred<Grant>,
    )

    private val mutex = Mutex()
    private var current: Grant? = null
    private var timer: Job? = null
    private val waiting = ArrayDeque<Waiter>()

    private val _events = MutableSharedFlow<TurnEvent>(
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val events: SharedFlow<TurnEvent> = _events.asSharedFlow()

    private val _snapshot = MutableStateFlow(QueueSnapshot.EMPTY)
    val snapshot: StateFlow<QueueSnapshot> = _snapshot.asStateFlow()

    /** Afegeix el client a la cua FIFO (o li concedeix el torn si el dron està lliure). */
    suspend fun requestControl(clientId: String, username: String): TurnRequest = mutex.withLock {
        current?.takeIf { it.clientId == clientId }?.let { return@withLock TurnRequest(0, CompletableDeferred(it)) }
        waiting.indexOfFirst { it.clientId == clientId }.takeIf { it >= 0 }?.let { idx ->
            return@withLock TurnRequest(idx + 1, waiting[idx].deferred)
        }

        val waiter = Waiter(clientId, username, clock(), CompletableDeferred())
        waiting.addLast(waiter)
        Log.info(TAG, "$username s'afegeix a la cua (posició ${waiting.size})")
        grantNextLocked()
        publishLocked()

        val position = if (current?.clientId == clientId) 0 else waiting.indexOf(waiter) + 1
        TurnRequest(position, waiter.deferred)
    }

    /** El pilot allibera el torn voluntàriament. Retorna `false` si el token no és el vigent. */
    suspend fun release(token: String): Boolean = mutex.withLock {
        revokeLocked(token, RevokeReason.RELEASED, cancelTimer = true)
    }

    /** El client s'ha desconnectat: surt de la cua i, si era pilot, perd el torn. */
    suspend fun leave(clientId: String) = mutex.withLock {
        val iterator = waiting.iterator()
        while (iterator.hasNext()) {
            val w = iterator.next()
            if (w.clientId == clientId) {
                w.deferred.cancel()
                iterator.remove()
            }
        }
        current?.takeIf { it.clientId == clientId }?.let {
            revokeLocked(it.token, RevokeReason.DISCONNECTED, cancelTimer = true)
        }
        publishLocked()
    }

    /**
     * Validació rigorosa del token: ha de pertànyer al client, coincidir amb la
     * sessió vigent i no haver expirat. Retorna el motiu del rebuig o `null` si és vàlid.
     */
    suspend fun checkToken(clientId: String, token: String?): String? = mutex.withLock {
        val grant = current
        when {
            token.isNullOrBlank() -> "cal un token de sessió (demana el torn amb REQUEST)"
            grant == null -> "cap pilot actiu: el token no és vàlid"
            grant.token != token -> "token no vàlid o caducat"
            grant.clientId != clientId -> "el token pertany a una altra sessió"
            clock() >= grant.expiresAt -> "token expirat"
            else -> null
        }
    }

    fun currentPilot(): Grant? = _snapshot.value.pilot

    /** En aturar el servidor: revoca el torn actiu i cancel·la totes les esperes. */
    suspend fun shutdown() = mutex.withLock {
        // Primer es buida la cua perquè la revocació no concedeixi el torn a ningú més.
        waiting.forEach { it.deferred.cancel() }
        waiting.clear()
        current?.let { revokeLocked(it.token, RevokeReason.SHUTDOWN, cancelTimer = true) }
        publishLocked()
    }

    // --- Mètodes que s'executen sempre amb el Mutex adquirit -------------------

    private fun grantNextLocked() {
        while (current == null && waiting.isNotEmpty()) {
            val next = waiting.removeFirst()
            if (next.deferred.isCancelled) continue

            val now = clock()
            val grant = Grant(
                clientId = next.clientId,
                username = next.username,
                token = UUID.randomUUID().toString(),
                grantedAt = now,
                expiresAt = now + ttlSeconds * 1000,
            )
            current = grant
            timer = scope.launch {
                delay(ttlSeconds * 1000)
                expire(grant.token)
            }
            next.deferred.complete(grant)
            _events.tryEmit(TurnEvent.Granted(grant))
            Log.info(TAG, "Torn concedit a ${grant.username} durant $ttlSeconds s (token ${grant.token.take(8)}...)")
        }
    }

    private suspend fun expire(token: String) = mutex.withLock {
        // No cancel·lem el temporitzador: és la mateixa corrutina que s'està executant.
        revokeLocked(token, RevokeReason.EXPIRED, cancelTimer = false)
    }

    private fun revokeLocked(token: String, reason: RevokeReason, cancelTimer: Boolean): Boolean {
        val grant = current ?: return false
        if (grant.token != token) return false

        if (cancelTimer) timer?.cancel()
        timer = null
        current = null
        _events.tryEmit(TurnEvent.Revoked(grant, reason))
        Log.info(TAG, "Torn de ${grant.username} revocat ($reason)")

        grantNextLocked()
        publishLocked()
        return true
    }

    private fun publishLocked() {
        _snapshot.value = QueueSnapshot(
            pilot = current,
            waiting = waiting.mapIndexed { i, w -> WaitingClient(i + 1, w.clientId, w.username, w.since) },
        )
    }

    private companion object {
        const val TAG = "TURNS"
    }
}
