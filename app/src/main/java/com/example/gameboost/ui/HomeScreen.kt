package com.example.gameboost.ui

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.example.gameboost.core.shizuku.ShizukuManager
import com.example.gameboost.core.shizuku.ShizukuState
import com.example.gameboost.di.ApplicationScope
import com.example.gameboost.domain.engine.EngineState
import com.example.gameboost.domain.engine.ProfileEngine
import com.example.gameboost.domain.engine.Reason
import com.example.gameboost.session.GameSessionService
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class HomeViewModel @Inject constructor(
    private val manager: ShizukuManager,
    private val engine: ProfileEngine,
    @ApplicationScope private val appScope: CoroutineScope,
    @ApplicationContext private val ctx: Context,
) : ViewModel() {
    val shizuku = manager.state.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ShizukuState.NotRunning)
    val engineState = engine.state
    val monitoring = GameSessionService.running

    fun onResume() = manager.refresh()
    fun request() = manager.requestPermission()
    fun openShizuku() = manager.openShizukuApp()
    fun startMonitoring() { ctx.startForegroundService(Intent(ctx, GameSessionService::class.java)) }
    fun stopMonitoring() { ctx.stopService(Intent(ctx, GameSessionService::class.java)) }
    fun restoreNow() { appScope.launch { engine.deactivate(Reason.USER) } }
}

@Composable
fun HomeScreen(vm: HomeViewModel = hiltViewModel()) {
    val state by vm.shizuku.collectAsStateWithLifecycle()
    val engineState by vm.engineState.collectAsStateWithLifecycle()
    val monitoring by vm.monitoring.collectAsStateWithLifecycle()
    LifecycleResumeEffect(Unit) { vm.onResume(); onPauseOrDispose { } }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Section("Shizuku") {
            val (title, action) = when (val s = state) {
                ShizukuState.NotInstalled -> "Shizuku no está instalado" to null
                ShizukuState.NotRunning ->
                    "Shizuku no está en ejecución. Inícialo con Depuración inalámbrica." to ("Abrir Shizuku" to vm::openShizuku)
                ShizukuState.PermissionNeeded -> "Falta conceder permiso" to ("Conceder" to vm::request)
                ShizukuState.PermissionDeniedForever ->
                    "Permiso denegado. Actívalo desde la app Shizuku." to ("Abrir Shizuku" to vm::openShizuku)
                ShizukuState.Connecting -> "Conectando…" to null
                is ShizukuState.Ready -> "Listo · UID ${s.shellUid} · API ${s.apiVersion}" to null
                is ShizukuState.Error -> s.message to ("Reintentar" to vm::onResume)
            }
            Text(title)
            action?.let { (label, onClick) -> Button(onClick = onClick) { Text(label) } }
        }

        Section("Sesión") {
            Text(
                when (val e = engineState) {
                    EngineState.Idle -> "Sin perfil activo"
                    is EngineState.Activating -> "Activando para ${e.gamePackage}…"
                    is EngineState.Active -> "Activo: ${e.profileId} → ${e.gamePackage}"
                    EngineState.Restoring -> "Restaurando…"
                    is EngineState.NeedsRecovery -> "⚠ Restauración incompleta: abre la pestaña Seguro"
                },
            )
            OutlinedButton(onClick = vm::restoreNow) { Text("Restaurar ya") }
        }

        Section("Vigilancia automática") {
            Text(if (monitoring) "Vigilando los juegos configurados." else "Detenida. Se activa perfil al abrir un juego vinculado.")
            if (monitoring) OutlinedButton(onClick = vm::stopMonitoring) { Text("Detener") }
            else Button(onClick = vm::startMonitoring) { Text("Iniciar") }
        }

        Section("Para que HyperOS no mate la app") {
            Text(
                "• Inicio automático: ON (esta app y Shizuku)\n" +
                    "• Ahorro de batería: Sin restricciones (ambas)\n" +
                    "• Bloquear ambas en Recientes\n" +
                    "• Shizuku (modo ADB) NO sobrevive al reinicio: vuelve a iniciarlo con Depuración inalámbrica.",
            )
        }
    }
}
