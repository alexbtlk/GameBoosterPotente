package com.example.gameboost.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.example.gameboost.diagnostics.DeviceProbe
import com.example.gameboost.diagnostics.SettingsDiffLab
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject

@HiltViewModel
class LabViewModel @Inject constructor(
    private val probe: DeviceProbe,
    private val diffLab: SettingsDiffLab,
) : ViewModel() {
    private val json = Json { prettyPrint = true }
    private val _probe = MutableStateFlow("")
    val probeJson: StateFlow<String> = _probe.asStateFlow()
    private val _diff = MutableStateFlow("")
    val diffText: StateFlow<String> = _diff.asStateFlow()
    private val _snapA = MutableStateFlow<Map<String, String>?>(null)
    val hasSnapshot: StateFlow<Map<String, String>?> = _snapA.asStateFlow()

    fun runProbe() = viewModelScope.launch {
        _probe.value = "Ejecutando…"
        _probe.value = json.encodeToString(probe.run())
    }

    fun snapshotA() = viewModelScope.launch {
        _diff.value = "Capturando A…"
        _snapA.value = diffLab.snapshot()
        _diff.value = "Snapshot A listo (${_snapA.value?.size} claves). Cambia UNA opción en HyperOS y pulsa B."
    }

    fun snapshotB() = viewModelScope.launch {
        val a = _snapA.value ?: run { _diff.value = "Primero captura A."; return@launch }
        _diff.value = "Capturando B…"
        val changes = diffLab.diff(a, diffLab.snapshot())
        _diff.value = if (changes.isEmpty()) "Sin cambios." else
            changes.joinToString("\n") { "${it.key}: ${it.before ?: "∅"} → ${it.after ?: "∅"}" }
    }
}

@Composable
fun LabScreen(vm: LabViewModel = hiltViewModel()) {
    val probeJson by vm.probeJson.collectAsStateWithLifecycle()
    val diff by vm.diffText.collectAsStateWithLifecycle()
    val clip = LocalClipboardManager.current

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Section("DeviceProbe") {
            Text("Huella del firmware y matriz de capacidades. Su resultado decide qué ⚠️ pasan a ✅ en tu build.")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = vm::runProbe) { Text("Ejecutar") }
                if (probeJson.isNotBlank()) OutlinedButton(onClick = { clip.setText(AnnotatedString(probeJson)) }) { Text("Copiar JSON") }
            }
            if (probeJson.isNotBlank()) Mono(probeJson)
        }
        Section("Diff de settings (Game Turbo)") {
            Text("A → cambia UNA cosa en la UI de HyperOS → B. Descarta claves ruidosas (timestamps, contadores).")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = vm::snapshotA) { Text("Snapshot A") }
                Button(onClick = vm::snapshotB) { Text("Snapshot B + diff") }
                if (diff.isNotBlank()) OutlinedButton(onClick = { clip.setText(AnnotatedString(diff)) }) { Text("Copiar") }
            }
            if (diff.isNotBlank()) Mono(diff)
        }
    }
}
