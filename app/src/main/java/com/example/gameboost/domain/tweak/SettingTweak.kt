package com.example.gameboost.domain.tweak

import com.example.gameboost.core.guard.SettingsCatalog
import com.example.gameboost.core.shell.SettingRead
import com.example.gameboost.core.shell.ShellCmd
import com.example.gameboost.core.shell.ShellExecutor
import com.example.gameboost.core.shell.ShellOutcome
import com.example.gameboost.core.shell.describe
import com.example.gameboost.core.shell.readSetting
import com.example.gameboost.domain.model.Memento
import com.example.gameboost.domain.model.Risk

/** Tweak genérico para cualquier clave del catálogo. */
class SettingTweak(
    override val id: String,
    override val title: String,
    private val spec: SettingsCatalog.Spec,
    override val risk: Risk = Risk.LOW,
) : Tweak {

    override suspend fun probe(sh: ShellExecutor): Probe = when (val r = sh.readSetting(spec.ns, spec.key)) {
        is SettingRead.Error -> Probe.Unsupported("lectura falló: ${r.why}")
        else -> if (spec.status == SettingsCatalog.Status.VERIFY_ON_HYPEROS) Probe.Unverified(spec.note) else Probe.Supported
    }

    override suspend fun capture(sh: ShellExecutor, ctx: TweakContext): Capture {
        val target = ctx.params["value"] ?: return Capture.Failed("falta parámetro 'value'")
        if (!spec.validator(target)) return Capture.Failed("valor inválido: $target")
        return when (val cur = sh.readSetting(spec.ns, spec.key)) {
            is SettingRead.Error -> Capture.Failed(cur.why)
            is SettingRead.Value -> Capture.Saved(Memento(id, mapOf("prev" to cur.v, "applied" to target)))
            SettingRead.Unset -> Capture.Saved(Memento(id, mapOf("applied" to target)))   // sin "prev" ⇒ estaba sin definir
        }
    }

    override suspend fun apply(sh: ShellExecutor, ctx: TweakContext): StepResult {
        val v = ctx.params.getValue("value")
        val put = sh.exec(ShellCmd(listOf("settings", "put", spec.ns.arg, spec.key, v)))
        if (put !is ShellOutcome.Success) return StepResult.Failed(put.describe())
        return when (val back = sh.readSetting(spec.ns, spec.key)) {
            is SettingRead.Value ->
                if (same(back.v, v)) StepResult.Ok() else StepResult.Failed("read-back=${back.v}, esperado=$v")
            else -> StepResult.Failed("read-back falló")
        }
    }

    override suspend fun restore(sh: ShellExecutor, m: Memento): StepResult {
        val applied = m.data.getValue("applied")
        val prev = m.data["prev"]
        when (val cur = sh.readSetting(spec.ns, spec.key)) {
            is SettingRead.Error -> return StepResult.Failed(cur.why)
            SettingRead.Unset -> return StepResult.Ok("omitido: la clave ya no existe")
            is SettingRead.Value ->
                if (!same(cur.v, applied)) return StepResult.Ok("omitido: cambiada externamente (${cur.v})")
        }
        val r = sh.exec(ShellCmd(inverse(m).single()))
        if (r !is ShellOutcome.Success) return StepResult.Failed(r.describe())
        val back = sh.readSetting(spec.ns, spec.key)
        val okState = if (prev == null) back == SettingRead.Unset else (back is SettingRead.Value && same(back.v, prev))
        return if (okState) StepResult.Ok() else StepResult.Failed("verificación de restauración falló: $back")
    }

    override fun inverse(m: Memento): List<List<String>> {
        val prev = m.data["prev"]
        return listOf(
            if (prev == null) listOf("settings", "delete", spec.ns.arg, spec.key)
            else listOf("settings", "put", spec.ns.arg, spec.key, prev),
        )
    }

    private fun same(a: String, b: String) =
        a == b || (a.toFloatOrNull() != null && a.toFloatOrNull() == b.toFloatOrNull())
}
