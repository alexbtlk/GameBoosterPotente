package com.example.gameboost

import com.example.gameboost.core.guard.CommandGuard
import com.example.gameboost.core.guard.Verdict
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class CommandGuardTest {
    private fun ok(vararg a: String) = assertEquals(Verdict.Allowed, CommandGuard.check(a.toList()), a.joinToString(" "))
    private fun no(vararg a: String) = assertIs<Verdict.Denied>(CommandGuard.check(a.toList()), a.joinToString(" "))

    @Test fun `settings dentro del catalogo`() {
        ok("settings", "put", "global", "window_animation_scale", "0.5")
        ok("settings", "get", "system", "peak_refresh_rate")
        ok("settings", "delete", "system", "min_refresh_rate")
        ok("settings", "list", "global")
    }

    @Test fun `settings fuera del catalogo o con valor invalido`() {
        no("settings", "put", "secure", "adb_enabled", "0")
        no("settings", "put", "global", "window_animation_scale", "50")
        no("settings", "put", "global", "zen_mode", "9")
        no("settings", "get", "foo", "bar")
    }

    @Test fun `inyeccion de tokens`() {
        no("settings", "get", "global", "x; reboot")
        no("am", "kill", "com.foo.bar && reboot")
        no("cat", "/proc/meminfo", "/etc/passwd")
        no("cat", "/data/local.prop")
    }

    @Test fun `paquetes protegidos`() {
        no("am", "kill", "com.android.systemui")
        no("am", "force-stop", "moe.shizuku.privileged.api")
        no("cmd", "game", "reset", "com.miui.home")
        ok("am", "kill", "com.some.app")
    }

    @Test fun `binarios no permitidos`() {
        no("reboot")
        no("sh", "-c", "id")
        no("pm", "uninstall", "com.foo.bar")
        no()
    }

    @Test fun `wm y cmd game`() {
        ok("wm", "size", "reset")
        ok("wm", "size", "1080x2400")
        no("wm", "size", "10x10")
        ok("cmd", "game", "set", "--mode", "performance", "--user", "0", "com.some.game")
        no("cmd", "game", "set", "--mode", "turbo", "--user", "0", "com.some.game")
        no("cmd", "thermalservice", "override-status", "0")
    }

    @Test fun `dumpsys y getprop`() {
        ok("dumpsys", "thermalservice")
        ok("dumpsys", "SurfaceFlinger", "--list")
        no("dumpsys", "package")
        ok("getprop", "ro.build.version.sdk")
        no("getprop", "persist.sys.foo")
    }
}
