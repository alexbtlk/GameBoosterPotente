package com.example.gameboost.core.guard

import com.example.gameboost.BuildConfig

sealed interface Verdict {
    data object Allowed : Verdict
    data class Denied(val reason: String) : Verdict
}

/** Allowlist de comandos. Se valida en el cliente Y en el proceso privilegiado. */
object CommandGuard {
    private val OWN_PACKAGE = BuildConfig.APPLICATION_ID

    private val TOKEN = Regex("^[A-Za-z0-9._:/=+,@-]{1,128}$")
    private val LAYER = Regex("^[A-Za-z0-9_.$#\\[\\]()/:-]{1,200}$")
    private val PACKAGE = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$")
    private val SIZE = Regex("^(\\d{3,4})x(\\d{3,4})$")
    private val NS = setOf("system", "secure", "global")

    /** Nunca se matan/modifican. Amplía con lo que encuentres en tu build. */
    val PROTECTED_PACKAGES: Set<String> = setOf(
        "android", "com.android.systemui", "com.android.phone", "com.android.settings",
        "com.android.providers.settings", "com.google.android.gms", "moe.shizuku.privileged.api",
        "com.miui.home", "com.mi.android.globallauncher", "com.miui.securitycenter",
        "com.xiaomi.xmsf", OWN_PACKAGE,
    )

    private val DUMPSYS = setOf(
        "meminfo", "thermalservice", "battery", "SurfaceFlinger", "activity", "window",
        "cpuinfo", "power", "game", "display", "gfxinfo", "deviceidle",
    )
    private val PROP_PREFIXES = listOf("ro.build.", "ro.product.", "ro.mi.", "ro.miui.", "ro.soc.", "ro.board.")
    private val CAT_PATHS = setOf(
        "/proc/meminfo", "/proc/loadavg", "/proc/pressure/memory", "/proc/pressure/cpu", "/proc/pressure/io",
    )
    private val BUCKETS = setOf("active", "working_set", "frequent", "rare", "restricted")
    private val GAME_MODES = setOf("standard", "performance", "battery")

    fun check(argv: List<String>): Verdict {
        if (argv.isEmpty() || argv.size > 12) return deny("argv vacío o demasiado largo")
        val bin = argv[0]
        val args = argv.drop(1)
        if (bin != "dumpsys" && !args.all { TOKEN.matches(it) }) return deny("argumento con caracteres no permitidos")
        return when (bin) {
            "settings" -> settings(args)
            "cmd" -> cmd(args)
            "am" -> am(args)
            "wm" -> wm(args)
            "dumpsys" -> dumpsys(args)
            "getprop" -> ok(args.size == 1 && PROP_PREFIXES.any { args[0].startsWith(it) }, "propiedad no permitida")
            "cat" -> ok(args.size == 1 && args[0] in CAT_PATHS, "ruta no permitida")
            "appops" -> ok(args == listOf("set", OWN_PACKAGE, "GET_USAGE_STATS", "allow"), "appops no permitido")
            else -> deny("binario no permitido: $bin")
        }
    }

    private fun settings(a: List<String>): Verdict = when (a.firstOrNull()) {
        "get" -> ok(a.size == 3 && a[1] in NS, "settings get inválido")
        "list" -> ok(a.size == 2 && a[1] in NS, "settings list inválido")
        "put" -> ok(
            a.size == 4 && SettingsCatalog.find(a[1], a[2])?.validator?.invoke(a[3]) == true,
            "settings put fuera del catálogo o valor inválido",
        )
        "delete" -> ok(a.size == 3 && SettingsCatalog.find(a[1], a[2]) != null, "settings delete fuera del catálogo")
        else -> deny("subcomando settings no permitido")
    }

    private fun cmd(a: List<String>): Verdict = when (a.firstOrNull()) {
        "game" -> when (a.getOrNull(1)) {
            "help" -> ok(a.size == 2, "cmd game help inválido")
            "list-modes", "reset" -> ok(a.size == 3 && pkgOk(a[2]), "cmd game: paquete inválido/protegido")
            "set" -> ok(
                a.size == 7 && a[2] == "--mode" && a[3] in GAME_MODES && a[4] == "--user" && a[5] == "0" && pkgOk(a[6]),
                "cmd game set inválido",
            )
            else -> deny("cmd game: subcomando no permitido")
        }
        "deviceidle" -> ok(
            a == listOf("deviceidle", "whitelist") ||
                (a.size == 3 && a[1] == "whitelist" && a[2].length > 1 && a[2][0] in "+-" && pkgOk(a[2].drop(1))),
            "cmd deviceidle inválido",
        )
        "notification" -> ok(
            a.size == 3 && a[1] == "set_dnd" && a[2] in setOf("on", "off", "priority", "alarms", "none", "all"),
            "dnd inválido",
        )
        "package" -> ok(
            (a.size == 5 && a[1] == "compile" && a[2] == "-m" && a[3] == "speed-profile" && pkgOk(a[4])) ||
                (a.size == 4 && a[1] == "compile" && a[2] == "--reset" && pkgOk(a[3])),
            "cmd package inválido",
        )
        "power" -> ok(
            a.size == 3 && a[1] == "set-fixed-performance-mode-enabled" && a[2] in setOf("true", "false"),
            "cmd power inválido",
        )
        else -> deny("cmd: servicio no permitido")
    }

    private fun am(a: List<String>): Verdict = when (a.firstOrNull()) {
        "kill-all" -> ok(a.size == 1, "am kill-all inválido")
        "kill", "force-stop", "get-standby-bucket" -> ok(a.size == 2 && pkgOk(a[1]), "am: paquete inválido/protegido")
        "set-standby-bucket" -> ok(a.size == 3 && pkgOk(a[1]) && a[2] in BUCKETS, "am set-standby-bucket inválido")
        else -> deny("am: subcomando no permitido")
    }

    private fun wm(a: List<String>): Verdict {
        if (a == listOf("size") || a == listOf("density") || a == listOf("size", "reset") || a == listOf("density", "reset")) {
            return Verdict.Allowed
        }
        if (a.size == 2 && a[0] == "size") {
            val m = SIZE.matchEntire(a[1]) ?: return deny("wm size inválido")
            val (w, h) = m.destructured
            return ok(w.toInt() in 540..4000 && h.toInt() in 960..4000, "wm size fuera de rango")
        }
        if (a.size == 2 && a[0] == "density") return ok(a[1].toIntOrNull() in 240..800, "wm density fuera de rango")
        return deny("wm no permitido")
    }

    private fun dumpsys(a: List<String>): Verdict {
        if (a.isEmpty() || a[0] !in DUMPSYS || a.size > 3) return deny("dumpsys no permitido")
        if (a[0] == "SurfaceFlinger") {
            return when {
                a == listOf("SurfaceFlinger", "--list") -> Verdict.Allowed
                a.size == 3 && a[1] == "--latency" -> ok(LAYER.matches(a[2]), "nombre de layer inválido")
                else -> deny("SurfaceFlinger: opción no permitida")
            }
        }
        return ok(a.drop(1).all { TOKEN.matches(it) }, "argumento dumpsys inválido")
    }

    fun pkgOk(p: String) = PACKAGE.matches(p) && p !in PROTECTED_PACKAGES
    private fun ok(cond: Boolean, reason: String) = if (cond) Verdict.Allowed else deny(reason)
    private fun deny(reason: String): Verdict = Verdict.Denied(reason)
}
