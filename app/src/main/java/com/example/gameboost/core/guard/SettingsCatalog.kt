package com.example.gameboost.core.guard

/** Únicas claves de `settings` que la app puede escribir. Cada una con validador estricto. */
object SettingsCatalog {
    enum class Ns(val arg: String) { SYSTEM("system"), SECURE("secure"), GLOBAL("global") }
    enum class Status { STABLE_AOSP, VERIFY_ON_HYPEROS }

    class Spec(
        val ns: Ns,
        val key: String,
        val validator: (String) -> Boolean,
        val status: Status,
        val note: String,
    )

    private val scale = { v: String -> v.toFloatOrNull()?.let { it in 0f..2f } == true }
    private val bool01 = { v: String -> v == "0" || v == "1" }
    private val hz = { v: String -> v.toFloatOrNull()?.let { it == 0f || it in 30f..240f } == true }
    private val zen = { v: String -> v in setOf("0", "1", "2", "3") }

    val all: List<Spec> = listOf(
        Spec(Ns.GLOBAL, "window_animation_scale", scale, Status.STABLE_AOSP, "Animaciones de ventana"),
        Spec(Ns.GLOBAL, "transition_animation_scale", scale, Status.STABLE_AOSP, "Animaciones de transición"),
        Spec(Ns.GLOBAL, "animator_duration_scale", scale, Status.STABLE_AOSP, "Duración de animadores"),
        Spec(Ns.SYSTEM, "peak_refresh_rate", hz, Status.VERIFY_ON_HYPEROS,
            "Clave AOSP; HyperOS puede gobernar la tasa con sus propias claves/Game Turbo."),
        Spec(Ns.SYSTEM, "min_refresh_rate", hz, Status.VERIFY_ON_HYPEROS,
            "Clave AOSP; verificar con dumpsys display que el modo cambia realmente."),
        Spec(Ns.GLOBAL, "low_power", bool01, Status.VERIFY_ON_HYPEROS,
            "Ahorro de batería AOSP; HyperOS puede tener su propio modo."),
        Spec(Ns.GLOBAL, "zen_mode", zen, Status.VERIFY_ON_HYPEROS,
            "No molestar; alternativa: cmd notification set_dnd."),
    )

    fun find(ns: String, key: String) = all.firstOrNull { it.ns.arg == ns && it.key == key }
}
