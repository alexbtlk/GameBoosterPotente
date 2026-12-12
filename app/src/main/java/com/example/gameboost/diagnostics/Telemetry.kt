package com.example.gameboost.diagnostics

import com.example.gameboost.core.shell.ShellCmd
import com.example.gameboost.core.shell.ShellExecutor
import com.example.gameboost.core.shell.ShellOutcome
import com.example.gameboost.core.shell.describe
import com.example.gameboost.core.guard.SettingsCatalog
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.Serializable
import javax.inject.Inject

data class ThermalSample(val status: Int?, val skinC: Float?, val maxC: Float?, val batteryC: Float?)
data class FrameStats(val fps: Double, val avgMs: Double, val p95Ms: Double, val p99Ms: Double, val janks: Int, val samples: Int)

object ThermalParser {
    private val temp = Regex("mValue=(-?\\d+(?:\\.\\d+)?), mType=(\\d+), mName=([^,}]+)")
    private val status = Regex("Thermal Status:\\s*(\\d+)")
    private val batt = Regex("temperature:\\s*(-?\\d+)")

    fun parse(thermalDump: String, batteryDump: String): ThermalSample {
        val temps = temp.findAll(thermalDump).map { it.groupValues[3].trim().lowercase() to it.groupValues[1].toFloat() }.toList()
        return ThermalSample(
            status = status.find(thermalDump)?.groupValues?.get(1)?.toInt(),
            skinC = temps.firstOrNull { it.first.contains("skin") }?.second,
            maxC = temps.maxOfOrNull { it.second },
            batteryC = batt.find(batteryDump)?.groupValues?.get(1)?.toFloat()?.div(10f),
        )
    }
}

object FrameParser {
    /** Salida de `dumpsys SurfaceFlinger --latency <layer>`: 1ª línea = periodo de refresco (ns); luego filas de 3 timestamps. */
    fun parse(latency: String): FrameStats? {
        val lines = latency.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
        if (lines.size < 12) return null
        val presents = lines.drop(1).mapNotNull { l ->
            l.split(Regex("\\s+")).takeIf { it.size == 3 }?.get(1)?.toLongOrNull()
        }.filter { it > 0 && it != Long.MAX_VALUE }
        if (presents.size < 10) return null
        val deltas = presents.zipWithNext { a, b -> (b - a) / 1e6 }.filter { it > 0 }
        if (deltas.isEmpty()) return null
        val sorted = deltas.sorted()
        fun pct(p: Double) = sorted[((sorted.size - 1) * p).toInt()]
        val median = pct(0.5)
        val avg = deltas.average()
        return FrameStats(
            fps = 1000.0 / avg, avgMs = avg, p95Ms = pct(0.95), p99Ms = pct(0.99),
            janks = deltas.count { it > median * 1.5 }, samples = deltas.size,
        )
    }
}

class FrameTelemetry @Inject constructor(private val sh: ShellExecutor) {
    suspend fun sample(pkg: String): FrameStats? {
        val list = sh.exec(ShellCmd(listOf("dumpsys", "SurfaceFlinger", "--list"), 3_000, 60_000, listOf(pkg)))
            as? ShellOutcome.Success ?: return null
        val layers = list.stdout.lines().map(String::trim).filter(String::isNotEmpty)
        val layer = layers.firstOrNull { it.startsWith("SurfaceView[$pkg") && it.contains("BLAST") }
            ?: layers.firstOrNull { it.startsWith("SurfaceView[$pkg") }
            ?: layers.firstOrNull()
            ?: return null
        val out = sh.exec(ShellCmd(listOf("dumpsys", "SurfaceFlinger", "--latency", layer), 3_000, 60_000))
            as? ShellOutcome.Success ?: return null
        return FrameParser.parse(out.stdout)
    }
}

// ---------------- Lab ----------------

@Serializable
data class ProbeEntry(val label: String, val argv: List<String>, val exit: Int?, val head: String, val verdict: String)

/** Huella del firmware y matriz de capacidades de ESTE equipo. */
class DeviceProbe @Inject constructor(private val sh: ShellExecutor) {
    private val props = listOf(
        "ro.mi.os.version.name", "ro.mi.os.version.code", "ro.miui.ui.version.name",
        "ro.build.version.release", "ro.build.version.sdk", "ro.build.version.incremental",
        "ro.miui.region", "ro.product.model", "ro.product.mod_device",
    )
    private val probes = listOf(
        "cmd game help" to listOf("cmd", "game", "help"),
        "dumpsys game" to listOf("dumpsys", "game"),
        "dumpsys thermalservice" to listOf("dumpsys", "thermalservice"),
        "dumpsys display" to listOf("dumpsys", "display"),
        "SurfaceFlinger layers" to listOf("dumpsys", "SurfaceFlinger", "--list"),
        "PSI memoria" to listOf("cat", "/proc/pressure/memory"),
        "wm size" to listOf("wm", "size"),
        "wm density" to listOf("wm", "density"),
        "peak_refresh_rate" to listOf("settings", "get", "system", "peak_refresh_rate"),
        "min_refresh_rate" to listOf("settings", "get", "system", "min_refresh_rate"),
        "zen_mode" to listOf("settings", "get", "global", "zen_mode"),
        "low_power" to listOf("settings", "get", "global", "low_power"),
    )

    suspend fun run(): List<ProbeEntry> =
        (props.map { "getprop $it" to listOf("getprop", it) } + probes).map { (label, argv) ->
            when (val r = sh.exec(ShellCmd(argv, 4_000, 20_000))) {
                is ShellOutcome.Success -> ProbeEntry(label, argv, 0, r.stdout.lineSequence().take(6).joinToString("\n"), "OK")
                is ShellOutcome.Failure -> ProbeEntry(label, argv, r.exitCode, r.stderr.take(200), "FALLA")
                else -> ProbeEntry(label, argv, null, r.describe(), "NO EJECUTADO")
            }
        }
}

/** Descubre qué claves de settings toca Game Turbo / el modo rendimiento de HyperOS. */
class SettingsDiffLab @Inject constructor(private val sh: ShellExecutor) {
    data class Change(val key: String, val before: String?, val after: String?)

    suspend fun snapshot(): Map<String, String> = coroutineScope {
        SettingsCatalog.Ns.entries.map { ns -> async { list(ns) } }.awaitAll().fold(emptyMap()) { a, b -> a + b }
    }

    private suspend fun list(ns: SettingsCatalog.Ns): Map<String, String> {
        val r = sh.exec(ShellCmd(listOf("settings", "list", ns.arg), 8_000, 280_000)) as? ShellOutcome.Success
            ?: return emptyMap()
        return r.stdout.lineSequence().mapNotNull { l ->
            val i = l.indexOf('=')
            if (i > 0) "${ns.arg}/${l.substring(0, i)}" to l.substring(i + 1) else null
        }.toMap()
    }

    fun diff(a: Map<String, String>, b: Map<String, String>): List<Change> =
        (a.keys + b.keys).sorted().mapNotNull { k -> if (a[k] != b[k]) Change(k, a[k], b[k]) else null }
}
