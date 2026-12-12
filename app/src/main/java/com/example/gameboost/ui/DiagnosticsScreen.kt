package com.example.gameboost.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.example.gameboost.core.shell.ShellCmd
import com.example.gameboost.core.shell.ShellExecutor
import com.example.gameboost.core.shell.ShellOutcome
import com.example.gameboost.core.shell.describe
import com.example.gameboost.diagnostics.FrameTelemetry
import com.example.gameboost.diagnostics.ThermalParser
import com.example.gameboost.domain.engine.ForegroundDetector
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale
import javax.inject.Inject

@HiltViewModel
class DiagnosticsViewModel @Inject constructor(
    private val sh: ShellExecutor,
    private val frames: FrameTelemetry,
    private val detector: ForegroundDetector,
) : ViewModel() {
    private val _out = MutableStateFlow("")
    val out: StateFlow<String> = _out.asStateFlow()

    fun system() = viewModelScope.launch {
        val thermal = (sh.exec(ShellCmd(listOf("dumpsys", "thermalservice"), 4_000, 60_000, listOf("Thermal Status", "mValue"))) as? ShellOutcome.Success)?.stdout.orEmpty()
        val battery = (sh.exec(ShellCmd(listOf("dumpsys", "battery"), 4_000, 20_000, listOf("temperature"))) as? ShellOutcome.Success)?.stdout.orEmpty()
        val mem = sh.exec(ShellCmd(listOf("cat", "/proc/meminfo"), 3_000, 20_000, listOf("MemTotal", "MemAvailable", "SwapFree")))
        val t = ThermalParser.parse(thermal, battery)
        _out.value = buildString {
            appendLine("Térmica: status=${t.status ?: "?"} · skin=${t.skinC ?: "?"}°C · max=${t.maxC ?: "?"}°C · batería=${t.batteryC ?: "?"}°C")
            appendLine("Memoria:")
            append(if (mem is ShellOutcome.Success) mem.stdout else mem.describe())
        }
    }

    fun frames(pkgInput: String) = viewModelScope.launch {
        val pkg = pkgInput.ifBlank { detector.current().orEmpty() }
        if (pkg.isBlank()) { _out.value = "Indica un paquete o abre el juego primero."; return@launch }
        val s = frames.sample(pkg)
        _out.value = if (s == null) "Sin datos de frames para $pkg (el juego debe estar en primer plano; el nombre de layer puede variar)." else
            String.format(
                Locale.US,
                "%s\nFPS≈%.1f · medio=%.2f ms · p95=%.2f ms · p99=%.2f ms · janks=%d · muestras=%d",
                pkg, s.fps, s.avgMs, s.p95Ms, s.p99Ms, s.janks, s.samples,
            )
    }
}

@Composable
fun DiagnosticsScreen(vm: DiagnosticsViewModel = hiltViewModel()) {
    val out by vm.out.collectAsStateWithLifecycle()
    var pkg by remember { mutableStateOf("") }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Section("Sistema") {
            Button(onClick = vm::system) { Text("Leer térmica y memoria") }
        }
        Section("FPS / frame-time") {
            Text("Mide con y sin perfil, mismo escenario, ≥2 min. Sin diferencia medible ⇒ el tweak no sirve en tu build.")
            OutlinedTextField(pkg, { pkg = it }, label = { Text("Paquete (vacío = app en primer plano)") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
            Button(onClick = { vm.frames(pkg) }) { Text("Muestrear") }
        }
        if (out.isNotBlank()) Section("Resultado") { Mono(out) }
    }
}
