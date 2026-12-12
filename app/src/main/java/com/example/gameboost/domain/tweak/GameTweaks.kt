package com.example.gameboost.domain.tweak

import com.example.gameboost.core.guard.CommandGuard
import com.example.gameboost.core.shell.ShellCmd
import com.example.gameboost.core.shell.ShellExecutor
import com.example.gameboost.core.shell.ShellOutcome
import com.example.gameboost.core.shell.describe
import com.example.gameboost.domain.model.Memento
import com.example.gameboost.domain.model.Risk

/** Game Mode de AOSP vía `cmd game`. HyperOS puede ignorarlo: verifica con `dumpsys game`. */
class GameModeTweak : Tweak {
    override val id = "game_mode"
    override val title = "Game Mode del sistema"
    override val risk = Risk.LOW

    override suspend fun probe(sh: ShellExecutor): Probe {
        val r = sh.exec(ShellCmd(listOf("cmd", "game", "help")))
        return if (r is ShellOutcome.Success && r.stdout.contains("set", ignoreCase = true))
            Probe.Unverified("Sintaxis AOSP presente; HyperOS puede no respetar el modo (Game Turbo).")
        else Probe.Unsupported("cmd game no disponible: ${r.describe()}")
    }

    override suspend fun capture(sh: ShellExecutor, ctx: TweakContext): Capture {
        val mode = ctx.params["mode"] ?: return Capture.Failed("falta 'mode'")
        // El formato de list-modes NO está garantizado: si no se puede parsear, restauramos con `reset`.
        val r = sh.exec(ShellCmd(listOf("cmd", "game", "list-modes", ctx.gamePackage)))
        val prev = (r as? ShellOutcome.Success)?.stdout?.let { parseCurrentMode(it) }.orEmpty()
        return Capture.Saved(Memento(id, mapOf("pkg" to ctx.gamePackage, "prev" to prev, "applied" to mode)))
    }

    override suspend fun apply(sh: ShellExecutor, ctx: TweakContext): StepResult {
        val r = sh.exec(ShellCmd(set(ctx.gamePackage, ctx.params.getValue("mode"))))
        return if (r is ShellOutcome.Success) StepResult.Ok("aplicado; verifica efecto con `dumpsys game`")
        else StepResult.Failed(r.describe())
    }

    override suspend fun restore(sh: ShellExecutor, m: Memento): StepResult {
        val r = sh.exec(ShellCmd(inverse(m).single()))
        return if (r is ShellOutcome.Success) StepResult.Ok() else StepResult.Failed(r.describe())
    }

    override fun inverse(m: Memento): List<List<String>> {
        val pkg = m.data.getValue("pkg")
        val prev = m.data["prev"].orEmpty()
        return listOf(if (prev.isNotEmpty()) set(pkg, prev) else listOf("cmd", "game", "reset", pkg))
    }

    private fun set(pkg: String, mode: String) = listOf("cmd", "game", "set", "--mode", mode, "--user", "0", pkg)

    private fun parseCurrentMode(text: String): String? {
        val raw = Regex("(?i)(?:current|active)[^\\n]*?\\b(standard|performance|battery|[123])\\b")
            .find(text)?.groupValues?.get(1)?.lowercase() ?: return null
        return when (raw) { "1" -> "standard"; "2" -> "performance"; "3" -> "battery"; else -> raw }
    }
}

/** Acción de una sola vía (no restaurable): libera procesos en caché. HyperOS relanzará algunos. */
class TrimBackgroundTweak : Tweak {
    override val id = "trim_background"
    override val title = "Liberar procesos en segundo plano"
    override val risk = Risk.MEDIUM

    override suspend fun probe(sh: ShellExecutor): Probe = Probe.Supported
    override suspend fun capture(sh: ShellExecutor, ctx: TweakContext): Capture = Capture.NoState
    override suspend fun restore(sh: ShellExecutor, m: Memento): StepResult = StepResult.Ok()
    override fun inverse(m: Memento): List<List<String>> = emptyList()

    override suspend fun apply(sh: ShellExecutor, ctx: TweakContext): StepResult {
        val cmds = when (ctx.params["scope"]) {
            "cached" -> listOf(listOf("am", "kill-all"))                 // solo procesos en caché/background
            "list" -> ctx.params["packages"].orEmpty().split(',').map(String::trim)
                .filter { CommandGuard.pkgOk(it) }.filter { it != ctx.gamePackage }
                .map { listOf("am", "kill", it) }
            else -> return StepResult.Failed("scope inválido")
        }
        val failures = cmds.map { sh.exec(ShellCmd(it)) }.filter { it !is ShellOutcome.Success }
        return if (failures.isEmpty()) StepResult.Ok() else StepResult.Failed(failures.first().describe())
    }
}
