package com.example.gameboost.core.shell

import com.example.gameboost.core.guard.SettingsCatalog

data class ShellCmd(
    val argv: List<String>,
    val timeoutMs: Long = 5_000,
    val maxChars: Int = 100_000,
    val lineContains: List<String> = emptyList(),
)

sealed interface ShellOutcome {
    data class Success(val stdout: String, val truncated: Boolean = false) : ShellOutcome
    data class Failure(val exitCode: Int, val stdout: String, val stderr: String) : ShellOutcome
    data class Rejected(val reason: String) : ShellOutcome
    data object TimedOut : ShellOutcome
    data class Unavailable(val cause: String) : ShellOutcome
}

fun ShellOutcome.describe(): String = when (this) {
    is ShellOutcome.Success -> "ok"
    is ShellOutcome.Failure -> "exit=$exitCode ${stderr.take(160).ifBlank { stdout.take(160) }}".trim()
    is ShellOutcome.Rejected -> "rechazado: $reason"
    ShellOutcome.TimedOut -> "timeout"
    is ShellOutcome.Unavailable -> "no disponible: $cause"
}

interface ShellExecutor {
    suspend fun exec(cmd: ShellCmd): ShellOutcome
    suspend fun armDeadman(inverse: List<List<String>>)
    suspend fun clearDeadman()
}

/** Distinguir "no existe" de "no pude leer" es crítico: confundirlos haría borrar valores reales al restaurar. */
sealed interface SettingRead {
    data class Value(val v: String) : SettingRead
    data object Unset : SettingRead
    data class Error(val why: String) : SettingRead
}

suspend fun ShellExecutor.readSetting(ns: SettingsCatalog.Ns, key: String): SettingRead =
    when (val r = exec(ShellCmd(listOf("settings", "get", ns.arg, key)))) {
        is ShellOutcome.Success -> r.stdout.trim().let {
            if (it.isEmpty() || it == "null") SettingRead.Unset else SettingRead.Value(it)
        }
        else -> SettingRead.Error(r.describe())
    }
