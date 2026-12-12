package com.example.gameboost.domain.engine

import com.example.gameboost.core.shell.ShellCmd
import com.example.gameboost.core.shell.ShellExecutor
import com.example.gameboost.core.shell.ShellOutcome
import com.example.gameboost.core.shizuku.ShizukuManager
import com.example.gameboost.core.shizuku.ShizukuState
import com.example.gameboost.data.BindingRepository
import com.example.gameboost.data.ProfileRepository
import com.example.gameboost.di.ApplicationScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

interface ForegroundDetector {
    suspend fun current(): String?
    fun foreground(intervalMs: () -> Long): Flow<String>
}

/**
 * Usa dumpsys filtrado en el lado privilegiado.
 * Verifica el formato en HyperOS 3:
 * `adb shell dumpsys activity activities | grep -E "topResumedActivity|ResumedActivity"`
 */
@Singleton
class ShellForegroundDetector @Inject constructor(private val sh: ShellExecutor) : ForegroundDetector {
    private val record = Regex("ActivityRecord\\{[0-9a-f]+ u(\\d+) ([A-Za-z0-9_.]+)/")

    override suspend fun current(): String? {
        val out = sh.exec(
            ShellCmd(listOf("dumpsys", "activity", "activities"), 4_000, 8_000, listOf("topResumedActivity", "ResumedActivity")),
        )
        val text = (out as? ShellOutcome.Success)?.stdout ?: return null
        return text.lineSequence().firstNotNullOfOrNull { record.find(it)?.groupValues?.get(2) }
    }

    override fun foreground(intervalMs: () -> Long): Flow<String> = flow {
        while (true) {
            current()?.let { emit(it) }
            delay(intervalMs())
        }
    }.distinctUntilChanged()
}

@Singleton
class GameSessionOrchestrator @Inject constructor(
    private val detector: ForegroundDetector,
    private val engine: ProfileEngine,
    private val bindings: BindingRepository,
    private val profiles: ProfileRepository,
    private val shizuku: ShizukuManager,
    @ApplicationScope private val scope: CoroutineScope,
) {
    private var job: Job? = null
    private var grace: Job? = null
    private var lastPkg: String? = null

    /** Paquetes que no cuentan como "salí del juego" (notificaciones, overlay de Game Turbo). Ajustar con el Lab. */
    private val transient = setOf("com.android.systemui", "com.miui.securitycenter", "com.example.gameboost")

    fun start() {
        if (job?.isActive == true) return
        job = scope.launch {
            // Sin Shizuku listo no se puede restaurar nada: se espera antes de recuperar un journal viejo.
            shizuku.state.first { it is ShizukuState.Ready }
            engine.recoverIfNeeded(detector.current())
            detector.foreground { if (engine.state.value is EngineState.Active) 5_000 else 1_500 }
                .collect { onForeground(it) }
        }
    }

    fun stop() {
        job?.cancel(); grace?.cancel(); grace = null
        scope.launch { engine.deactivate(Reason.SERVICE_STOPPED) }
    }

    private suspend fun onForeground(pkg: String) {
        lastPkg = pkg
        val active = engine.state.value as? EngineState.Active
        if (active != null) {
            if (pkg == active.gamePackage || pkg in transient) {
                grace?.cancel(); grace = null
            } else if (grace == null) {
                grace = scope.launch {
                    delay(GRACE_MS)
                    engine.deactivate(Reason.GAME_EXITED)
                    grace = null
                    lastPkg?.let { onForeground(it) }          // por si saltó directo a otro juego con binding
                }
            }
            return
        }
        val binding = bindings.find(pkg)?.takeIf { it.autoActivate } ?: return
        val profile = profiles.get(binding.profileId) ?: return
        engine.activate(profile, pkg)
    }

    private companion object { const val GRACE_MS = 8_000L }
}
