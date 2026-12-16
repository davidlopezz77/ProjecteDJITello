package cat.inslaferreria.tello.server

import cat.inslaferreria.tello.common.Log
import cat.inslaferreria.tello.simulator.TelloSimulator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * RA1 - Programacio multiproces.
 *
 * Llansa el simulador UDP del Tello com a proces fill amb [ProcessBuilder]:
 * - Fa servir el mateix executable `java` i el mateix classpath que el broker.
 * - Uneix stderr amb stdout i el llegeix continuament en una corrutina
 *   (aixi el buffer de la canonada no s'omple mai i el fill no es bloqueja).
 * - Tanca l'stdin del fill, que no el necessita.
 * - [stop] atura el proces i els seus descendents sense deixar zombis.
 */
class SimulatorProcess(
    private val commandPort: Int,
    private val statePort: Int,
    private val scope: CoroutineScope,
) : AutoCloseable {

    private var process: Process? = null
    private var outputReader: Job? = null
    private val ready = CompletableDeferred<Unit>()

    val pid: Long? get() = process?.pid()
    val isAlive: Boolean get() = process?.isAlive == true

    /** Arrenca el proces i espera fins que el simulador anuncia que esta llest. */
    suspend fun start(readyTimeoutMs: Long = 15_000) {
        val javaBin = File(System.getProperty("java.home"), "bin" + File.separator + javaExecutable()).path
        val classpath = System.getProperty("java.class.path")
        val command = listOf(
            javaBin,
            "-Dstdout.encoding=UTF-8", // el pare llegeix la sortida en UTF-8
            "-cp", classpath,
            SIMULATOR_MAIN,
            "--port", commandPort.toString(),
            "--state-port", statePort.toString(),
        )

        val builder = ProcessBuilder(command)
            .redirectErrorStream(true) // stderr + stdout en un unic flux
        Log.info(TAG, "Llansant simulador: java -cp <classpath> $SIMULATOR_MAIN --port $commandPort")

        val child = builder.start()
        process = child
        child.outputStream.close() // el simulador no llegeix stdin
        Log.info(TAG, "Proces simulador iniciat (PID ${child.pid()})")

        // Consumidor de la sortida estandard del fill.
        outputReader = scope.launch(Dispatchers.IO) {
            try {
                child.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    lines.forEach { line ->
                        if (line.startsWith(TelloSimulator.READY_MARKER)) ready.complete(Unit)
                        Log.info("SIM:${child.pid()}", line)
                    }
                }
            } catch (_: IOException) {
                // La canonada s'ha tancat en aturar el proces fill: final normal de la lectura.
            }
        }

        child.onExit().thenAccept { p ->
            Log.info(TAG, "Proces simulador (PID ${p.pid()}) finalitzat amb codi ${p.exitValue()}")
            ready.completeExceptionally(IllegalStateException("El simulador s'ha aturat abans d'estar llest"))
        }

        withTimeoutOrNull(readyTimeoutMs) { ready.await() }
            ?: throw IllegalStateException("El simulador no ha respost en $readyTimeoutMs ms")
        Log.info(TAG, "Simulador llest per rebre ordres a 127.0.0.1:$commandPort")
    }

    /** Atura el simulador de manera ordenada; si no respon, el forsa. */
    fun stop() {
        val child = process ?: return
        if (!child.isAlive) return
        Log.info(TAG, "Aturant el simulador (PID ${child.pid()})...")
        child.descendants().forEach { it.destroy() }
        child.destroy()
        val exited = child.waitFor(3, TimeUnit.SECONDS)
        if (!exited) {
            Log.warn(TAG, "El simulador no s'ha aturat a temps: destroyForcibly()")
            child.descendants().forEach { it.destroyForcibly() }
            child.destroyForcibly().waitFor(2, TimeUnit.SECONDS)
        }
        outputReader?.cancel()
        Log.info(TAG, "Simulador aturat. Cap proces fill pendent.")
    }

    override fun close() = stop()

    private fun javaExecutable(): String =
        if (System.getProperty("os.name").lowercase().contains("win")) "java.exe" else "java"

    private companion object {
        const val TAG = "PROCESS"
        const val SIMULATOR_MAIN = "cat.inslaferreria.tello.simulator.TelloSimulatorKt"
    }
}
