package com.example.gameboost

import com.example.gameboost.core.shell.ShellCmd
import com.example.gameboost.core.shell.ShellExecutor
import com.example.gameboost.core.shell.ShellOutcome
import com.example.gameboost.core.shizuku.PrivilegeGate
import com.example.gameboost.data.JournalRead
import com.example.gameboost.data.JournalStore
import com.example.gameboost.di.TweakModule
import com.example.gameboost.domain.engine.ActivationReport
import com.example.gameboost.domain.engine.ProfileEngine
import com.example.gameboost.domain.engine.Reason
import com.example.gameboost.domain.engine.RestoreReport
import com.example.gameboost.domain.model.Journal
import com.example.gameboost.domain.model.OnFailure
import com.example.gameboost.domain.model.Profile
import com.example.gameboost.domain.model.ProfileKind
import com.example.gameboost.domain.model.TweakConfig
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class FakeShell : ShellExecutor {
    val settings = mutableMapOf<String, String>()          // "global/window_animation_scale" -> "1.0"
    val failPut = mutableSetOf<String>()
    var armed: List<List<String>> = emptyList()

    override suspend fun exec(cmd: ShellCmd): ShellOutcome {
        val a = cmd.argv
        if (a[0] != "settings") return ShellOutcome.Failure(1, "", "no soportado en fake")
        val k = "${a[2]}/${a[3]}"
        return when (a[1]) {
            "get" -> ShellOutcome.Success((settings[k] ?: "null") + "\n")
            "put" -> if (k in failPut) ShellOutcome.Failure(255, "", "boom")
            else { settings[k] = a[4]; ShellOutcome.Success("") }
            "delete" -> { settings.remove(k); ShellOutcome.Success("") }
            else -> ShellOutcome.Failure(1, "", "?")
        }
    }
    override suspend fun armDeadman(inverse: List<List<String>>) { armed = inverse }
    override suspend fun clearDeadman() { armed = emptyList() }
}

class InMemoryJournalStore : JournalStore {
    var current: Journal? = null
    override suspend fun read(): JournalRead = current?.let { JournalRead.Ok(it) } ?: JournalRead.None
    override suspend fun write(j: Journal) { current = j }
    override suspend fun clear() { current = null }
}

class ProfileEngineTest {
    private fun tweaks() = TweakModule.tweaks()
    private val on = PrivilegeGate { true }

    private fun profile(vararg t: TweakConfig) = Profile("p", "p", ProfileKind.CUSTOM, t.toList(), builtIn = false)

    @Test fun `restaura valores previos y borra claves que no existian`() = runTest {
        val sh = FakeShell().apply { settings["global/window_animation_scale"] = "1.0" }   // transition sin definir
        val store = InMemoryJournalStore()
        val engine = ProfileEngine(on, sh, store, tweaks())
        val p = profile(
            TweakConfig("anim_window", mapOf("value" to "0")),
            TweakConfig("anim_transition", mapOf("value" to "0")),
        )

        assertIs<ActivationReport.Active>(engine.activate(p, "com.fake.game"))
        assertEquals("0", sh.settings["global/window_animation_scale"])

        assertEquals(RestoreReport.Clean, engine.deactivate(Reason.GAME_EXITED))
        assertEquals("1.0", sh.settings["global/window_animation_scale"])
        assertNull(sh.settings["global/transition_animation_scale"])
        assertNull(store.current)
    }

    @Test fun `ABORT revierte todo lo aplicado`() = runTest {
        val sh = FakeShell().apply {
            settings["global/window_animation_scale"] = "1.0"
            failPut += "global/transition_animation_scale"
        }
        val engine = ProfileEngine(on, sh, InMemoryJournalStore(), tweaks())
        val p = profile(
            TweakConfig("anim_window", mapOf("value" to "0")),
            TweakConfig("anim_transition", mapOf("value" to "0"), OnFailure.ABORT),
        )

        assertIs<ActivationReport.Aborted>(engine.activate(p, "com.fake.game"))
        assertEquals("1.0", sh.settings["global/window_animation_scale"])
    }

    @Test fun `un proceso nuevo recupera la sesion desde el journal`() = runTest {
        val sh = FakeShell().apply { settings["global/animator_duration_scale"] = "1.0" }
        val store = InMemoryJournalStore()
        val p = profile(TweakConfig("anim_animator", mapOf("value" to "0")))

        ProfileEngine(on, sh, store, tweaks()).activate(p, "com.fake.game")        // "proceso A" muere aquí
        val recovered = ProfileEngine(on, sh, store, tweaks()).recoverIfNeeded(foregroundPkg = null)  // "proceso B"

        assertEquals(RestoreReport.Clean, recovered)
        assertEquals("1.0", sh.settings["global/animator_duration_scale"])
    }

    @Test fun `no pisa un valor cambiado externamente durante la sesion`() = runTest {
        val sh = FakeShell().apply { settings["global/animator_duration_scale"] = "1.0" }
        val engine = ProfileEngine(on, sh, InMemoryJournalStore(), tweaks())
        engine.activate(profile(TweakConfig("anim_animator", mapOf("value" to "0"))), "com.fake.game")

        sh.settings["global/animator_duration_scale"] = "2.0"        // el usuario lo cambió a mano
        engine.deactivate(Reason.USER)

        assertEquals("2.0", sh.settings["global/animator_duration_scale"])
    }
}
