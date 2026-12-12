package com.example.gameboost.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.example.gameboost.data.JournalRead
import com.example.gameboost.data.JournalStore
import com.example.gameboost.domain.engine.RestoreReport
import com.example.gameboost.recovery.SafeModeController
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class SafeModeViewModel @Inject constructor(
    private val controller: SafeModeController,
    private val store: JournalStore,
) : ViewModel() {
    private val _journal = MutableStateFlow("Leyendo…")
    val journal: StateFlow<String> = _journal.asStateFlow()
    private val _result = MutableStateFlow("")
    val result: StateFlow<String> = _result.asStateFlow()

    fun refresh() = viewModelScope.launch {
        _journal.value = when (val r = store.read()) {
            JournalRead.None -> "Sin journal: no hay nada pendiente de restaurar."
            JournalRead.Corrupt -> "Journal CORRUPTO. Usa el reset de pánico."
            is JournalRead.Ok -> r.journal.let {
                "Fase: ${it.phase}\nJuego: ${it.gamePackage}\nPerfil: ${it.profileId}\n" +
                    "Mementos: ${it.mementos.joinToString { m -> m.tweakId }}\n" +
                    "Fallos: ${it.restoreFailures.ifEmpty { listOf("ninguno") }.joinToString("; ")}"
            }
        }
    }

    fun restore() = viewModelScope.launch {
        _result.value = when (val r = controller.restoreFromJournal()) {
            RestoreReport.Clean -> "Restaurado correctamente."
            RestoreReport.NothingToDo -> "Nada que restaurar."
            is RestoreReport.Partial -> "Restauración parcial:\n" + r.failures.joinToString("\n")
        }
        refresh()
    }

    fun panic() = viewModelScope.launch {
        _result.value = controller.panicReset().joinToString("\n")
        refresh()
    }
}

@Composable
fun SafeModeScreen(vm: SafeModeViewModel = hiltViewModel()) {
    val journal by vm.journal.collectAsStateWithLifecycle()
    val result by vm.result.collectAsStateWithLifecycle()
    val clip = LocalClipboardManager.current
    var confirm by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { vm.refresh() }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Section("Journal") {
            Mono(journal)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = vm::restore) { Text("Restaurar desde journal") }
                OutlinedButton(onClick = { confirm = true }) { Text("Reset de pánico") }
            }
            if (result.isNotBlank()) Mono(result)
        }
        Section("Cheat-sheet ADB") {
            Text("Si todo falla, desde un PC con ADB:")
            Mono(SafeModeController.CHEAT_SHEET)
            OutlinedButton(onClick = { clip.setText(AnnotatedString(SafeModeController.CHEAT_SHEET)) }) { Text("Copiar") }
        }
    }

    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Reset de pánico") },
            text = { Text("NO restaura tus valores previos: fuerza los valores por defecto de AOSP en las claves que gestiona esta app.") },
            confirmButton = { TextButton(onClick = { confirm = false; vm.panic() }) { Text("Continuar") } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancelar") } },
        )
    }
}
