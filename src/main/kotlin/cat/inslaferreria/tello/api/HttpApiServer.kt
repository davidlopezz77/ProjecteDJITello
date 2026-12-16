package cat.inslaferreria.tello.api

import cat.inslaferreria.tello.common.Log
import cat.inslaferreria.tello.common.Telemetry
import cat.inslaferreria.tello.server.CommandHistory
import cat.inslaferreria.tello.server.DroneMode
import cat.inslaferreria.tello.server.HistoryEntry
import cat.inslaferreria.tello.server.QueueSnapshot
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * RA4 · Servei REST de supervisió (HTTP pla) amb `com.sun.net.httpserver.HttpServer`.
 *
 * Implementa el contracte definit prèviament a `api/openapi.yaml` (API-First):
 * - `GET /api/v1/queue`     pilot actual i cua FIFO
 * - `GET /api/v1/history`   historial d'ordres (paràmetre opcional `limit`)
 * - `GET /api/v1/telemetry` darrera telemetria del dron
 * - `GET /api/v1/status`    estat general del broker
 * - `GET /api/v1/openapi.yaml` el mateix contracte
 *
 * Les dades es llegeixen de StateFlow i estructures concurrents, de manera que
 * els fils del servidor HTTP mai bloquegen les corrutines del broker.
 */
class HttpApiServer(
    private val port: Int,
    private val mode: DroneMode,
    private val queue: () -> QueueSnapshot,
    private val telemetry: () -> Telemetry?,
    private val history: CommandHistory,
    private val connectedClients: () -> Int,
) : AutoCloseable {

    private lateinit var server: HttpServer
    private lateinit var executor: ExecutorService
    private val startedAt = Instant.now()

    fun start() {
        executor = Executors.newFixedThreadPool(4) { r -> Thread(r, "http-api").apply { isDaemon = true } }
        server = HttpServer.create(InetSocketAddress(port), 0).apply {
            createContext("/api/v1/queue") { handle(it) { queueJson() } }
            createContext("/api/v1/history") { handle(it) { historyJson(it) } }
            createContext("/api/v1/telemetry") { handle(it) { telemetryJson() } }
            createContext("/api/v1/status") { handle(it) { statusJson() } }
            createContext("/api/v1/openapi.yaml") { serveOpenApi(it) }
            createContext("/") { sendJson(it, 404, errorBody(404, "Recurs no trobat: ${it.requestURI.path}")) }
            setExecutor(executor)
            start()
        }
        Log.info(TAG, "API REST disponible a http://localhost:$port/api/v1 (queue, history, telemetry, status)")
    }

    // --- Cossos JSON segons l'especificació OpenAPI --------------------------

    private fun queueJson(): Pair<Int, Any?> {
        val snapshot = queue()
        val pilot = snapshot.pilot?.let {
            mapOf(
                "username" to it.username,
                "clientId" to it.clientId,
                "grantedAt" to Instant.ofEpochMilli(it.grantedAt).toString(),
                "expiresAt" to Instant.ofEpochMilli(it.expiresAt).toString(),
                "remainingSeconds" to it.remainingSeconds(),
            )
        }
        val waiting = snapshot.waiting.map {
            mapOf(
                "position" to it.position,
                "username" to it.username,
                "clientId" to it.clientId,
                "waitingSince" to Instant.ofEpochMilli(it.since).toString(),
            )
        }
        return 200 to mapOf("pilot" to pilot, "waiting" to waiting, "size" to waiting.size)
    }

    private fun historyJson(exchange: HttpExchange): Pair<Int, Any?> {
        val limitParam = query(exchange)["limit"]
        val limit = limitParam?.toIntOrNull()
        if (limitParam != null && (limit == null || limit !in 1..1000)) {
            return 400 to errorBody(400, "El paràmetre 'limit' ha de ser un enter entre 1 i 1000")
        }
        val entries = history.snapshot(limit).map(::entryJson)
        return 200 to mapOf("total" to entries.size, "entries" to entries)
    }

    private fun telemetryJson(): Pair<Int, Any?> {
        val t = telemetry() ?: return 404 to errorBody(404, "Encara no s'ha rebut cap telemetria del dron")
        return 200 to mapOf(
            "timestamp" to t.receivedAt.toString(),
            "battery" to t.battery,
            "height" to t.height,
            "tof" to t.tof,
            "temperature" to mapOf("low" to t.templ, "high" to t.temph),
            "speed" to mapOf("x" to t.vgx, "y" to t.vgy, "z" to t.vgz, "total" to Math.round(t.speed * 10) / 10.0),
            "attitude" to mapOf("pitch" to t.pitch, "roll" to t.roll, "yaw" to t.yaw),
            "barometer" to t.baro,
            "flightTime" to t.flightTime,
            "acceleration" to mapOf("x" to t.agx, "y" to t.agy, "z" to t.agz),
        )
    }

    private fun statusJson(): Pair<Int, Any?> = 200 to mapOf(
        "service" to "Tello Mission Control Hub",
        "mode" to mode.name,
        "startedAt" to startedAt.toString(),
        "connectedClients" to connectedClients(),
        "pilot" to queue().pilot?.username,
        "waiting" to queue().waiting.size,
        "telemetryAvailable" to (telemetry() != null),
    )

    private fun entryJson(e: HistoryEntry) = mapOf(
        "id" to e.id,
        "timestamp" to e.timestamp.toString(),
        "username" to e.username,
        "clientId" to e.clientId,
        "command" to e.command,
        "status" to e.status.name,
        "detail" to e.detail,
    )

    // --- Utilitats HTTP --------------------------------------------------------

    private fun handle(exchange: HttpExchange, body: () -> Pair<Int, Any?>) {
        try {
            if (exchange.requestMethod != "GET") {
                exchange.responseHeaders.add("Allow", "GET")
                sendJson(exchange, 405, errorBody(405, "Mètode no permès: només GET"))
                return
            }
            val (status, value) = body()
            sendJson(exchange, status, value)
        } catch (e: Exception) {
            Log.error(TAG, "Error atenent ${exchange.requestURI}", e)
            sendJson(exchange, 500, errorBody(500, "Error intern del servidor"))
        }
    }

    private fun sendJson(exchange: HttpExchange, status: Int, value: Any?) {
        val bytes = Json.encode(value).toByteArray(StandardCharsets.UTF_8)
        exchange.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
        exchange.responseHeaders.set("Access-Control-Allow-Origin", "*")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
        Log.debug(TAG, "${exchange.requestMethod} ${exchange.requestURI} -> $status")
    }

    private fun serveOpenApi(exchange: HttpExchange) {
        val bytes = javaClass.getResourceAsStream("/openapi/openapi.yaml")?.use { it.readBytes() }
        if (bytes == null) {
            sendJson(exchange, 404, errorBody(404, "Especificació no disponible"))
            return
        }
        exchange.responseHeaders.set("Content-Type", "application/yaml; charset=utf-8")
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun errorBody(status: Int, message: String) = mapOf("status" to status, "error" to message)

    private fun query(exchange: HttpExchange): Map<String, String> =
        exchange.requestURI.rawQuery.orEmpty().split('&').filter { it.contains('=') }.associate {
            val (k, v) = it.split('=', limit = 2)
            java.net.URLDecoder.decode(k, StandardCharsets.UTF_8) to java.net.URLDecoder.decode(v, StandardCharsets.UTF_8)
        }

    override fun close() {
        if (::server.isInitialized) server.stop(0)
        if (::executor.isInitialized) {
            executor.shutdown()
            executor.awaitTermination(2, TimeUnit.SECONDS)
        }
        Log.info(TAG, "API REST aturada")
    }

    private companion object {
        const val TAG = "HTTP-API"
    }
}
