package cat.inslaferreria.tello.server

import java.time.Instant
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

enum class CommandStatus { EXECUTED, REJECTED, FAILED }

/** Entrada de l'historial de vols i ordres. */
data class HistoryEntry(
    val id: Long,
    val timestamp: Instant,
    val username: String,
    val clientId: String,
    val command: String,
    val status: CommandStatus,
    val detail: String,
)

/**
 * Registre cronologic de totes les ordres (executades, rebutjades o fallides).
 * Estructura sense bloquejos ([ConcurrentLinkedDeque]) perque hi escriuen moltes
 * corrutines alhora i el servidor HTTP la llegeix des dels seus propis fils.
 */
class CommandHistory(private val capacity: Int = 1_000) {
    private val entries = ConcurrentLinkedDeque<HistoryEntry>()
    private val size = AtomicInteger(0)
    private val nextId = AtomicLong(1)

    fun record(username: String, clientId: String, command: String, status: CommandStatus, detail: String): HistoryEntry {
        val entry = HistoryEntry(nextId.getAndIncrement(), Instant.now(), username, clientId, command, status, detail)
        entries.addLast(entry)
        if (size.incrementAndGet() > capacity) {
            entries.pollFirst()
            size.decrementAndGet()
        }
        return entry
    }

    /** Copia ordenada de la mes antiga a la mes recent (opcionalment nomes les darreres [limit]). */
    fun snapshot(limit: Int? = null): List<HistoryEntry> {
        val all = entries.toList()
        return if (limit != null && limit < all.size) all.takeLast(limit) else all
    }
}
