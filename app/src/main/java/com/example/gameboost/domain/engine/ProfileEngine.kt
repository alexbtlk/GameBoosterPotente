package com.example.gameboost.domain.engine

import com.example.gameboost.core.shell.ShellExecutor
import com.example.gameboost.core.shizuku.PrivilegeGate
import com.example.gameboost.data.JournalRead
import com.example.gameboost.data.JournalStore
import com.example.gameboost.domain.model.Journal
import com.example.gameboost.domain.model.OnFailure
import com.example.gameboost.domain.model.Memento
import com.example.gameboost.domain.model.Phase
import com.example.gameboost.domain.model.Profile
import com.example.gameboost.domain.model.TweakConfig
import com.example.gameboost.domain.tweak.Capture
import com.example.gameboost.domain.tweak.Probe
import com.example.gameboost.domain.tweak.StepResult
import com.example.gameboost.domain.tweak.Tweak
import com.example.gameboost.domain.tweak.TweakContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

enum class Reason { GAME_EXITED, USER, ABORT, STALE_SESSION, RECOVERY, SAFE_MODE, SERVICE_STOPPED }

sealed interface EngineState {
    data object Idle : EngineState
    data class Activating(val gamePackage: String) : EngineState
    data class Active(val sessionId: String, val profileId: String, val gamePackage: String, val sinceMs: Long) : EngineState
    data object Restoring : EngineState
    data class NeedsRecovery(val journal: Journal?) : EngineState
}

sealed interface ActivationReport {
    data class Active(val applied: List<String>, val skipped: List<String>) : ActivationReport
    data class Aborted(val reason: String, val rollback: RestoreReport) : ActivationReport
    data class Rejected(val reason: String) : ActivationReport
}

sealed interface RestoreReport {
    data object NothingToDo : RestoreReport
    data object Clean : RestoreReport
    data class Partial(val failures: List<String>) : RestoreReport
}

@Singleton
class ProfileEngine @Inject constructor(
    private val gate: PrivilegeGate,
    private val shell: ShellExecutor,
    private val store: JournalStore,
    tweaks: @JvmSuppressWildcards Set<Tweak>,
) {
    private val byId = tweaks.associateBy { it.id }
    private val mutex = Mutex()
    private val _state = MutableStateFlow<EngineState>(EngineState.Idle)
    val state: StateFlow<EngineState> = _state.asStateFlow()

    private class Step(val tweak: Tweak, val cfg: TweakConfig, val ctx: TweakContext, val memento: Memento?)

    suspend fun activate(profile: Profile, gamePackage: String): ActivationReport =
        mutex.withLock { activateLocked(profile, gamePackage) }

    suspend fun deactivate(reason: Reason): RestoreReport = mutex.withLock {
        when (val r = store.read()) {
            is JournalRead.Ok -> restoreLocked(r.journal, reason)
            JournalRead.Corrupt -> {
                _state.value = EngineState.NeedsRecovery(null)
                RestoreReport.Partial(listOf("journal corrupto"))
            }
            JournalRead.None -> {
                _state.value = EngineState.Idle
                RestoreReport.NothingToDo
            }
        }
    }

    /** Llamar al arrancar el servicio y cada vez que Shizuku pase a Ready. */
    suspend fun recoverIfNeeded(foregroundPkg: String?): RestoreReport = mutex.withLock {
        when (val r = store.read()) {
            JournalRead.None -> RestoreReport.NothingToDo
            JournalRead.Corrupt -> {
                _state.value = EngineState.NeedsRecovery(null)
                RestoreReport.Partial(listOf("journal corrupto"))
            }
            is JournalRead.Ok -> {
                val j = r.journal
                if (j.phase == Phase.ACTIVE && j.gamePackage == foregroundPkg) {
                    adoptLocked(j); RestoreReport.NothingToDo        // la app murió pero el juego sigue: se adopta la sesión
                } else restoreLocked(j, Reason.RECOVERY)
            }
        }
    }

    // ---------------- internos ----------------

    private suspend fun activateLocked(profile: Profile, game: String): ActivationReport {
        if (!gate.isReady()) return ActivationReport.Rejected("Shizuku no está listo")

        when (val prev = store.read()) {
            is JournalRead.Ok -> {
                val r = restoreLocked(prev.journal, Reason.STALE_SESSION)
                if (r is RestoreReport.Partial) {
                    return ActivationReport.Rejected("Sesión previa sin restaurar por completo → Modo Seguro")
                }
            }
            JournalRead.Corrupt -> return ActivationReport.Rejected("Journal corrupto → Modo Seguro")
            JournalRead.None -> Unit
        }

        _state.value = EngineState.Activating(game)
        val skipped = mutableListOf<String>()
        val steps = mutableListOf<Step>()

        // Fase 1: solo lectura (probe + capture)
        for (cfg in profile.tweaks) {
            val t = byId[cfg.tweakId]
            if (t == null) { skipped += "${cfg.tweakId}: desconocido"; continue }
            if (t.probe(shell) is Probe.Unsupported) { skipped += "${t.id}: no soportado"; continue }
            val ctx = TweakContext(game, cfg.params)
            when (val c = t.capture(shell, ctx)) {
                is Capture.Failed -> { skipped += "${t.id}: sin captura confiable (${c.why})" }
                Capture.NoState -> { steps += Step(t, cfg, ctx, null) }
                is Capture.Saved -> { steps += Step(t, cfg, ctx, c.memento) }
            }
        }

        // Fase 2: journal ANTES de tocar nada + dead-man
        var j = Journal(
            sessionId = UUID.randomUUID().toString(), profileId = profile.id, gamePackage = game,
            startedAtMs = System.currentTimeMillis(), phase = Phase.CAPTURED,
            mementos = steps.mapNotNull { it.memento },
        )
        store.write(j)
        shell.armDeadman(j.mementos.asReversed().flatMap { byId.getValue(it.tweakId).inverse(it) })

        // Fase 3: aplicar
        j = j.copy(phase = Phase.APPLYING); store.write(j)
        val applied = mutableListOf<String>()
        for (s in steps) {
            when (val r = s.tweak.apply(shell, s.ctx)) {
                is StepResult.Ok -> {
                    applied += s.tweak.id
                    j = j.copy(applied = applied.toList()); store.write(j)
                }
                is StepResult.Failed -> {
                    if (s.cfg.onFailure == OnFailure.ABORT) {
                        val rb = restoreLocked(j, Reason.ABORT)
                        return ActivationReport.Aborted("${s.tweak.id}: ${r.detail}", rb)
                    } else {
                        skipped += "${s.tweak.id}: ${r.detail}"
                    }
                }
            }
        }
        store.write(j.copy(phase = Phase.ACTIVE))
        _state.value = EngineState.Active(j.sessionId, profile.id, game, j.startedAtMs)
        return ActivationReport.Active(applied, skipped)
    }

    private suspend fun adoptLocked(j: Journal) {
        shell.armDeadman(j.mementos.asReversed().flatMap { m -> byId[m.tweakId]?.inverse(m).orEmpty() })
        _state.value = EngineState.Active(j.sessionId, j.profileId, j.gamePackage, j.startedAtMs)
    }

    private suspend fun restoreLocked(j: Journal, @Suppress("UNUSED_PARAMETER") reason: Reason): RestoreReport {
        _state.value = EngineState.Restoring
        store.write(j.copy(phase = Phase.RESTORING))
        val failures = mutableListOf<String>()

        // Se restauran TODOS los mementos (idempotente): un tweak "a medias" por un crash también se revierte.
        for (m in j.mementos.asReversed()) {
            val t = byId[m.tweakId]
            if (t == null) { failures += "${m.tweakId}: tweak desconocido en esta versión"; continue }
            var result: StepResult = StepResult.Failed("sin intentar")
            for (attempt in 0 until 3) {
                if (result is StepResult.Failed) {
                    result = t.restore(shell, m)
                    if (result is StepResult.Failed) delay(300L * (attempt + 1))
                }
            }
            (result as? StepResult.Failed)?.let { failures += "${t.id}: ${it.detail}" }
        }

        return if (failures.isEmpty()) {
            shell.clearDeadman(); store.clear()
            _state.value = EngineState.Idle
            RestoreReport.Clean
        } else {
            val pj = j.copy(phase = Phase.PARTIAL_RESTORE, restoreFailures = failures)
            store.write(pj)
            _state.value = EngineState.NeedsRecovery(pj)
            RestoreReport.Partial(failures)
        }
    }
}
