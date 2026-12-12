package com.example.gameboost.core.shizuku

import android.system.Os
import com.example.gameboost.core.guard.CommandGuard
import com.example.gameboost.core.guard.Verdict
import org.json.JSONArray
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/** Corre dentro del proceso UserService de Shizuku (UID 2000 en modo ADB). */
class ShellService : IShellService.Stub() {

    @Volatile private var deadman: List<List<String>> = emptyList()

    override fun destroy() {
        runDeadman()          // mejor esfuerzo: Shizuku llama destroy() al cerrar el servicio
        exitProcess(0)
    }

    override fun getUid(): Int = Os.getuid()

    override fun exec(argv: Array<String>, timeoutMs: Long, maxChars: Int, lineContains: Array<String>): ShellResult {
        val cmd = argv.toList()
        val v = CommandGuard.check(cmd)
        if (v is Verdict.Denied) return ShellResult(126, "", "DENIED: ${v.reason}", false, false)
        return ProcessRunner.run(
            cmd,
            timeoutMs.coerceIn(100, 60_000),
            maxChars.coerceIn(1_000, 300_000),
            lineContains.toList(),
        )
    }

    override fun setDeadman(restoreCommandsJson: String) {
        val parsed = runCatching {
            val arr = JSONArray(restoreCommandsJson)
            (0 until arr.length()).map { i ->
                val c = arr.getJSONArray(i)
                (0 until c.length()).map { c.getString(it) }
            }
        }.getOrDefault(emptyList())
        // Solo se acepta lo que el guard permite: el dead-man no puede ser un vector de ataque.
        deadman = parsed.filter { CommandGuard.check(it) is Verdict.Allowed }
    }

    override fun clearDeadman() { deadman = emptyList() }

    private fun runDeadman() {
        val cmds = deadman
        deadman = emptyList()
        cmds.forEach { ProcessRunner.run(it, 5_000, 10_000, emptyList()) }
    }
}

internal object ProcessRunner {
    fun run(argv: List<String>, timeoutMs: Long, maxChars: Int, filters: List<String>): ShellResult {
        val process = try {
            ProcessBuilder(argv).start()          // argv directo: sin shell, sin interpolación
        } catch (e: IOException) {
            return ShellResult(127, "", e.message.orEmpty(), false, false)
        }
        runCatching { process.outputStream.close() }
        val out = StreamCollector(process.inputStream, maxChars, filters).also { it.start() }
        val err = StreamCollector(process.errorStream, 20_000, emptyList()).also { it.start() }

        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            process.waitFor(1, TimeUnit.SECONDS)
        }
        out.join(500); err.join(500)
        return ShellResult(
            exitCode = if (finished) process.exitValue() else -1,
            stdout = out.text(), stderr = err.text(),
            timedOut = !finished, truncated = out.truncated,
        )
    }
}

private class StreamCollector(
    private val stream: InputStream,
    private val maxChars: Int,
    private val filters: List<String>,
) : Thread("gb-stream") {
    private val sb = StringBuilder()
    @Volatile var truncated = false
        private set

    init { isDaemon = true }

    override fun run() {
        try {
            stream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (filters.isNotEmpty() && filters.none { line.contains(it) }) continue
                    synchronized(sb) {
                        if (sb.length + line.length + 1 > maxChars) truncated = true   // sigue drenando el pipe
                        else sb.append(line).append('\n')
                    }
                }
            }
        } catch (_: IOException) { /* proceso terminado/destruido */ }
    }

    fun text(): String = synchronized(sb) { sb.toString() }
}
