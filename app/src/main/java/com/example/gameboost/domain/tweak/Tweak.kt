package com.example.gameboost.domain.tweak

import com.example.gameboost.core.shell.ShellExecutor
import com.example.gameboost.domain.model.Memento
import com.example.gameboost.domain.model.Risk

data class TweakContext(val gamePackage: String, val params: Map<String, String>)

sealed interface Probe {
    data object Supported : Probe
    data class Unverified(val note: String) : Probe      // funciona en AOSP, no confirmado en HyperOS
    data class Unsupported(val why: String) : Probe
}

sealed interface Capture {
    data object NoState : Capture                        // acción sin estado que restaurar
    data class Saved(val memento: Memento) : Capture
    data class Failed(val why: String) : Capture         // sin captura confiable ⇒ NO se aplica
}

sealed interface StepResult {
    data class Ok(val note: String? = null) : StepResult
    data class Failed(val detail: String) : StepResult
}

interface Tweak {
    val id: String
    val title: String
    val risk: Risk

    suspend fun probe(sh: ShellExecutor): Probe                          // solo lectura
    suspend fun capture(sh: ShellExecutor, ctx: TweakContext): Capture   // solo lectura
    suspend fun apply(sh: ShellExecutor, ctx: TweakContext): StepResult  // con read-back
    suspend fun restore(sh: ShellExecutor, m: Memento): StepResult       // condicional + verificado
    fun inverse(m: Memento): List<List<String>>                          // incondicional, para el dead-man
}
