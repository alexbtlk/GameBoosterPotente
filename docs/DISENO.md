# Game Booster para HyperOS 3 con Shizuku — Diseño y base de código

> Estado del código: escrito a mano, **no compilado ni probado en dispositivo**. Todo lo marcado con ⚠️ debe verificarse en tu equipo real (POCO X6 Pro, HyperOS 3 = Android 16 / SDK 36) con el "Lab" de la sección 4 antes de entrar al catálogo de producción.

---

## 0. Premisas técnicas (lo que es real y lo que no)

**Shizuku en modo ADB = UID 2000 (`shell`), dominio SELinux `shell`. No es root.**

Lo que sí puedes hacer desde `shell`:
- `settings put/get/delete` en `system`, `secure` y `global` (shell tiene `WRITE_SECURE_SETTINGS`).
- `cmd game …` (Game Mode de AOSP), `cmd deviceidle`, `cmd notification`, `cmd package compile`.
- `am kill / kill-all / force-stop / set-standby-bucket`, `wm size/density`, `appops set`.
- `dumpsys <servicio>` (shell tiene `DUMP`) para telemetría.

Lo que **no** puedes hacer (no lo prometas en la UI):
- Cambiar governors de CPU/GPU, frecuencias, `/sys/devices/system/cpu/*`, I/O scheduler, `drop_caches`.
- Desactivar el throttling térmico. `cmd thermalservice override-status` solo *simula* un estado para pruebas: no baja temperaturas ni quita el limitador, así que **no se usa**.
- Garantizar que HyperOS respete `cmd game set`: el sistema usa su propio Game Turbo/Joyose y puede ignorarlo o sobrescribirlo.

**Qué es un "boost" honesto sin root:**
1. Game Mode del sistema (si HyperOS lo respeta ⚠️).
2. Liberar RAM / procesos en caché antes y durante la sesión (HyperOS los relanza; el beneficio es real pero acotado).
3. Tasa de refresco fija, animaciones del sistema mínimas, DND, perfil de batería.
4. **Medición A/B dentro de la app** (FPS/frame-time/temperatura con y sin perfil). Sin medir, el "boost" es placebo.

**Hechos de HyperOS 3 que afectan el diseño:**
- Los `settings` **persisten tras reiniciar**; Shizuku (modo ADB) **no**. Si el equipo se reinicia con un perfil activo, los ajustes quedan cambiados y no hay quién los revierta → necesitas journal persistente + aviso al arrancar (sección 3/5).
- Gestión agresiva de procesos: tu servicio en primer plano y Shizuku pueden ser matados. Requiere "Inicio automático" activado, "Ahorro de batería → Sin restricciones" para ambas apps y bloquear en recientes.
- Hay diferencias por región/build (China, Global, EEA): `ro.miui.region`, `ro.mi.os.version.code`, `ro.build.version.incremental`. Cada clave de Xiaomi debe pasar por el Lab.

---

## 1. Arquitectura

### 1.1 Capas y módulos

```
┌────────────────────────────── UI (Compose) ──────────────────────────────┐
│ ShizukuStatusScreen · ProfilesScreen · GamesScreen · DiagnosticsScreen   │
│ LabScreen (DeviceProbe + SettingsDiffLab) · SafeModeScreen               │
└──────────────▲────────────────────────────────────────────▲──────────────┘
               │ StateFlow                                  │ eventos
┌──────────────┴───────────── ViewModels (Hilt) ────────────┴──────────────┐
└──────────────▲────────────────────────────────────────────▲──────────────┘
┌──────────────┴──────────────── Dominio ──────────────────┴───────────────┐
│ ProfileEngine (snapshot → apply → verify → restore)                      │
│ GameSessionOrchestrator (detecta juego, gracia, activa/desactiva)        │
│ Tweak (SettingTweak, GameModeTweak, TrimBackgroundTweak, …)              │
│ Profile / GameBinding / Journal / Memento (modelos serializables)        │
└──────────────▲────────────────────────────────────────────▲──────────────┘
┌──────────────┴─────────────── Plataforma ────────────────┴───────────────┐
│ ShellExecutor (guard cliente) → ShizukuManager (estado + bind)           │
│ JournalStore (AtomicFile) · Repositorios (DataStore) · Telemetría        │
│ GameSessionService (FGS) · BootReceiver · SafeModeController             │
└──────────────▲───────────────────────────────────────────────────────────┘
               │ Binder (AIDL)
┌──────────────┴──────── Proceso Shizuku UserService (UID 2000) ───────────┐
│ ShellService: CommandGuard (guard servidor) → ProcessRunner (argv, sin sh)│
│ Dead-man switch en destroy()                                             │
└──────────────────────────────────────────────────────────────────────────┘
```

Árbol de paquetes (un solo módulo Gradle al inicio; separar en `:core-*`, `:domain`, `:feature-*` cuando estabilice):

```
com.example.gameboost
├─ core.guard        CommandGuard, SettingsCatalog
├─ core.shizuku      IShellService.aidl, ShellResult, ShellService, ProcessRunner,
│                    ShizukuManager, ShizukuState, PrivilegeGate
├─ core.shell        ShellCmd, ShellOutcome, ShellExecutor, ShizukuShellExecutor, readSetting
├─ domain.model      Profile, TweakConfig, GameBinding, Journal, Memento, Phase
├─ domain.tweak      Tweak, SettingTweak, GameModeTweak, TrimBackgroundTweak, TweakModule
├─ domain.engine     ProfileEngine, GameSessionOrchestrator, ForegroundDetector
├─ data              JournalStore(+File impl), ProfileRepository, BindingRepository
├─ diagnostics       ThermalParser, FrameParser, DeviceProbe, SettingsDiffLab
├─ recovery          SafeModeController, BootGuard, BootReceiver
├─ session           GameSessionService
└─ ui                Compose screens + ViewModels
```

### 1.2 Principios de diseño
1. **Nunca se ejecuta texto libre.** Se pasa `argv` (lista) directo a `ProcessBuilder`, sin `sh -c` → no hay inyección. Además un **allowlist** (`CommandGuard`) valida en el cliente *y* en el proceso privilegiado.
2. **Captura antes de tocar.** Se lee el estado previo (solo lectura); si no se puede leer con certeza, ese tweak **no se aplica**.
3. **Write-ahead journal.** El journal se escribe en disco *antes* de aplicar y después de cada tweak. Es la fuente de verdad del rollback.
4. **Restauración idempotente y respetuosa:** si el usuario/sistema cambió un valor mientras jugabas, no se pisa.
5. **Defensa en profundidad del rollback (5 capas):**

| Capa | Cuándo actúa | Mecanismo |
|---|---|---|
| L1 | Salir del juego | `deactivate()` con gracia de 8 s |
| L2 | App muere / reinicia con Shizuku vivo | `recoverIfNeeded()` al arrancar |
| L3 | App muere mientras juegas | Dead-man switch en `ShellService.destroy()` (mejor esfuerzo) |
| L4 | Reinicio del equipo | `BootReceiver` avisa; Safe Mode al abrir |
| L5 | Todo falla | Reset de pánico + cheat-sheet ADB copiable |

### 1.3 Flujo de activación
1. `GameSessionService` (FGS) detecta paquete en primer plano (`ForegroundDetector`).
2. Si hay `GameBinding` con `autoActivate` → `ProfileEngine.activate(profile, pkg)`.
3. Engine: ¿hay journal viejo? → restaurarlo primero. Si queda parcial → rechazar y mandar a Safe Mode.
4. Por cada `TweakConfig`: `probe()` (¿soportado?) → `capture()` (estado previo).
5. **Escribe journal (`CAPTURED`)** + arma dead-man con los comandos inversos.
6. Fase `APPLYING`: `apply()` + read-back; tras cada éxito persiste `applied`.
7. Fallo con `onFailure=ABORT` → rollback inmediato; con `SKIP` → continúa y lo reporta.
8. Fase `ACTIVE`; notificación persistente con botón "Restaurar ya".

### 1.4 Flujo de desactivación
1. El juego sale de primer plano > 8 s (ignorando SystemUI) o el usuario pulsa "Restaurar".
2. Fase `RESTORING` persistida. Se restauran los mementos **en orden inverso**, con 3 reintentos.
3. Todo OK → `clearDeadman()` + borrar journal → `Idle`.
4. Algún fallo → journal `PARTIAL_RESTORE` + estado `NeedsRecovery` → aviso y Safe Mode.

---

## 2. Integración base de Shizuku

### 2.1 Gradle (`app/build.gradle.kts`)

```kotlin
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("org.jetbrains.kotlin.plugin.parcelize")
    id("com.google.devtools.ksp")
    id("com.google.dagger.hilt.android")
}

android {
    namespace = "com.example.gameboost"
    compileSdk = 36
    defaultConfig { applicationId = "com.example.gameboost"; minSdk = 30; targetSdk = 36 }
    buildFeatures { aidl = true; buildConfig = true; compose = true }
}

dependencies {
    implementation("dev.rikka.shizuku:api:13.1.5")        // ⚠️ verifica la última versión
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.google.dagger:hilt-android:2.52")
    ksp("com.google.dagger:hilt-compiler:2.52")
    implementation("androidx.datastore:datastore-preferences:1.1.1")
    // Compose BOM, lifecycle-runtime-compose, hilt-navigation-compose…
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}
```

### 2.2 `AndroidManifest.xml` (fragmentos clave)

```xml
<queries><package android:name="moe.shizuku.privileged.api" /></queries>

<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_SPECIAL_USE" />
<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
<uses-permission android:name="android.permission.RECEIVE_BOOT_COMPLETED" />

<application android:name=".App" ...>
    <provider
        android:name="rikka.shizuku.ShizukuProvider"
        android:authorities="${applicationId}.shizuku"
        android:enabled="true"
        android:exported="true"
        android:multiprocess="false"
        android:permission="android.permission.INTERACT_ACROSS_USERS_FULL" />

    <service
        android:name=".session.GameSessionService"
        android:exported="false"
        android:foregroundServiceType="specialUse">
        <property
            android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"
            android:value="Detecta el juego en primer plano para aplicar y revertir perfiles de rendimiento" />
    </service>

    <receiver android:name=".recovery.BootReceiver" android:exported="false">
        <intent-filter><action android:name="android.intent.action.BOOT_COMPLETED" /></intent-filter>
    </receiver>
</application>
```

### 2.3 AIDL

`src/main/aidl/com/example/gameboost/core/shizuku/ShellResult.aidl`
```aidl
package com.example.gameboost.core.shizuku;
parcelable ShellResult;
```

`src/main/aidl/com/example/gameboost/core/shizuku/IShellService.aidl`
```aidl
package com.example.gameboost.core.shizuku;
import com.example.gameboost.core.shizuku.ShellResult;

interface IShellService {
    void destroy() = 16777114;                 // código reservado por Shizuku
    int getUid() = 1;
    // lineContains: si no está vacío, solo se devuelven las líneas que contengan alguna de esas subcadenas
    ShellResult exec(in String[] argv, long timeoutMs, int maxChars, in String[] lineContains) = 2;
    // JSON: [["settings","put","global","k","v"], ...] — se ejecuta si el servicio muere (dead-man)
    void setDeadman(String restoreCommandsJson) = 3;
    void clearDeadman() = 4;
}
```

```kotlin
package com.example.gameboost.core.shizuku

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

@Parcelize
data class ShellResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean,
    val truncated: Boolean,
) : Parcelable
```

> Límite de Binder ≈ 1 MB por transacción y los `String` se serializan a 2 bytes/char: por eso `maxChars` está acotado a 300 000 y existe `lineContains` (filtrado en el lado privilegiado) para dumpsys grandes.

### 2.4 Guard de comandos (compartido por cliente y servicio)

```kotlin
package com.example.gameboost.core.guard

sealed interface Verdict {
    data object Allowed : Verdict
    data class Denied(val reason: String) : Verdict
}

object CommandGuard {
    private const val OWN_PACKAGE = "com.example.gameboost"

    private val TOKEN = Regex("^[A-Za-z0-9._:/=+,@-]{1,128}$")
    private val LAYER = Regex("^[A-Za-z0-9_.$#\\[\\]()/:-]{1,200}$")
    private val PACKAGE = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$")
    private val SIZE = Regex("^(\\d{3,4})x(\\d{3,4})$")
    private val NS = setOf("system", "secure", "global")

    /** Nunca se matan/modifican. Amplía con lo que encuentres en tu build. ⚠️ */
    val PROTECTED_PACKAGES = setOf(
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
        if (bin != "dumpsys" && !args.all(TOKEN::matches)) return deny("argumento con caracteres no permitidos")
        return when (bin) {
            "settings" -> settings(args)
            "cmd" -> cmd(args)
            "am" -> am(args)
            "wm" -> wm(args)
            "dumpsys" -> dumpsys(args)
            "getprop" -> ok(args.size == 1 && PROP_PREFIXES.any(args[0]::startsWith), "propiedad no permitida")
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
        "notification" -> ok(a.size == 3 && a[1] == "set_dnd" && a[2] in setOf("on", "off", "priority", "alarms", "none", "all"), "dnd inválido")
        "package" -> ok(
            (a.size == 5 && a[1] == "compile" && a[2] == "-m" && a[3] == "speed-profile" && pkgOk(a[4])) ||
                (a.size == 4 && a[1] == "compile" && a[2] == "--reset" && pkgOk(a[3])),
            "cmd package inválido",
        )
        "power" -> ok(a.size == 3 && a[1] == "set-fixed-performance-mode-enabled" && a[2] in setOf("true", "false"), "cmd power inválido")
        else -> deny("cmd: servicio no permitido")
    }

    private fun am(a: List<String>): Verdict = when (a.firstOrNull()) {
        "kill-all" -> ok(a.size == 1, "am kill-all inválido")
        "kill", "force-stop", "get-standby-bucket" -> ok(a.size == 2 && pkgOk(a[1]), "am: paquete inválido/protegido")
        "set-standby-bucket" -> ok(a.size == 3 && pkgOk(a[1]) && a[2] in BUCKETS, "am set-standby-bucket inválido")
        else -> deny("am: subcomando no permitido")
    }

    private fun wm(a: List<String>): Verdict {
        if (a == listOf("size") || a == listOf("density") || a == listOf("size", "reset") || a == listOf("density", "reset")) return Verdict.Allowed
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
        return ok(a.drop(1).all(TOKEN::matches), "argumento dumpsys inválido")
    }

    fun pkgOk(p: String) = PACKAGE.matches(p) && p !in PROTECTED_PACKAGES
    private fun ok(cond: Boolean, reason: String) = if (cond) Verdict.Allowed else deny(reason)
    private fun deny(reason: String) = Verdict.Denied(reason)
}
```

### 2.5 Catálogo de `settings` permitidos (con validadores)

```kotlin
package com.example.gameboost.core.guard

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
```

### 2.6 Servicio privilegiado (corre como UID 2000)

```kotlin
package com.example.gameboost.core.shizuku

import android.system.Os
import com.example.gameboost.core.guard.CommandGuard
import com.example.gameboost.core.guard.Verdict
import org.json.JSONArray
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

class ShellService : IShellService.Stub() {

    @Volatile private var deadman: List<List<String>> = emptyList()

    override fun destroy() {
        runDeadman()          // mejor esfuerzo: Shizuku llama destroy() al cerrar el servicio
        exitProcess(0)
    }

    override fun getUid(): Int = Os.getuid()

    override fun exec(argv: Array<String>, timeoutMs: Long, maxChars: Int, lineContains: Array<String>): ShellResult {
        val cmd = argv.toList()
        val v = CommandGuard.check(cmd)
        if (v is Verdict.Denied) return ShellResult(126, "", "DENIED: ${v.reason}", false, false)
        return ProcessRunner.run(cmd, timeoutMs.coerceIn(100, 60_000), maxChars.coerceIn(1_000, 300_000), lineContains.toList())
    }

    override fun setDeadman(restoreCommandsJson: String) {
        val parsed = runCatching {
            val arr = JSONArray(restoreCommandsJson)
            (0 until arr.length()).map { i ->
                val c = arr.getJSONArray(i)
                (0 until c.length()).map { c.getString(it) }
            }
        }.getOrDefault(emptyList())
        // Solo se acepta lo que el guard permite: el dead-man no puede ser un vector de ataque.
        deadman = parsed.filter { CommandGuard.check(it) is Verdict.Allowed }
    }

    override fun clearDeadman() { deadman = emptyList() }

    private fun runDeadman() {
        val cmds = deadman
        deadman = emptyList()
        cmds.forEach { ProcessRunner.run(it, 5_000, 10_000, emptyList()) }
    }
}

internal object ProcessRunner {
    fun run(argv: List<String>, timeoutMs: Long, maxChars: Int, filters: List<String>): ShellResult {
        val process = try {
            ProcessBuilder(argv).start()          // argv directo: sin shell, sin interpolación
        } catch (e: IOException) {
            return ShellResult(127, "", e.message.orEmpty(), false, false)
        }
        runCatching { process.outputStream.close() }
        val out = StreamCollector(process.inputStream, maxChars, filters).also { it.start() }
        val err = StreamCollector(process.errorStream, 20_000, emptyList()).also { it.start() }

        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            process.waitFor(1, TimeUnit.SECONDS)
        }
        out.join(500); err.join(500)
        return ShellResult(
            exitCode = if (finished) process.exitValue() else -1,
            stdout = out.text(), stderr = err.text(),
            timedOut = !finished, truncated = out.truncated,
        )
    }
}

private class StreamCollector(
    private val stream: InputStream,
    private val maxChars: Int,
    private val filters: List<String>,
) : Thread("gb-stream") {
    private val sb = StringBuilder()
    @Volatile var truncated = false
        private set

    init { isDaemon = true }

    override fun run() {
        try {
            stream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (filters.isNotEmpty() && filters.none { line.contains(it) }) continue
                    synchronized(sb) {
                        if (sb.length + line.length + 1 > maxChars) truncated = true   // sigue drenando el pipe
                        else sb.append(line).append('\n')
                    }
                }
            }
        } catch (_: IOException) { /* proceso terminado/destruido */ }
    }

    fun text(): String = synchronized(sb) { sb.toString() }
}
```

### 2.7 Estado reactivo y binding de Shizuku

```kotlin
package com.example.gameboost.core.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import com.example.gameboost.BuildConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import javax.inject.Inject
import javax.inject.Singleton

sealed interface ShizukuState {
    data object NotInstalled : ShizukuState
    data object NotRunning : ShizukuState
    data object PermissionNeeded : ShizukuState
    data object PermissionDeniedForever : ShizukuState   // usuario marcó "no volver a preguntar"
    data object Connecting : ShizukuState
    data class Ready(val shellUid: Int, val serverUid: Int, val apiVersion: Int) : ShizukuState
    data class Error(val message: String) : ShizukuState
}

/** Abstracción mínima para poder testear el engine sin clases de Android. */
fun interface PrivilegeGate { fun isReady(): Boolean }

@Singleton
class ShizukuManager @Inject constructor(
    @ApplicationContext private val context: Context,
) : PrivilegeGate {

    private val _state = MutableStateFlow<ShizukuState>(ShizukuState.NotRunning)
    val state: StateFlow<ShizukuState> = _state.asStateFlow()

    private val service = MutableStateFlow<IShellService?>(null)

    private val args = Shizuku.UserServiceArgs(ComponentName(context.packageName, ShellService::class.java.name))
        .daemon(false)                       // si la app muere, el servicio muere (y dispara el dead-man)
        .processNameSuffix("shell")
        .debuggable(BuildConfig.DEBUG)
        .version(BuildConfig.VERSION_CODE)

    private val onBinderReceived = Shizuku.OnBinderReceivedListener { refresh() }
    private val onBinderDead = Shizuku.OnBinderDeadListener { service.value = null; refresh() }
    private val onPermission = Shizuku.OnRequestPermissionResultListener { code, _ ->
        if (code == REQUEST_CODE) refresh()
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder?) {
            if (binder == null || !binder.pingBinder()) {
                _state.value = ShizukuState.Error("Binder inválido del UserService"); return
            }
            val svc = IShellService.Stub.asInterface(binder)
            val uid = runCatching { svc.uid }.getOrElse {
                _state.value = ShizukuState.Error("No se pudo leer el UID: ${it.message}"); return
            }
            // La app está pensada para modo ADB. Con otro UID (p. ej. root) se rechaza explícitamente.
            if (uid != SHELL_UID) {
                _state.value = ShizukuState.Error("UID inesperado ($uid). Esta app está diseñada para Shizuku en modo ADB (2000).")
                runCatching { Shizuku.unbindUserService(args, this, true) }
                return
            }
            service.value = svc
            _state.value = ShizukuState.Ready(uid, Shizuku.getUid(), Shizuku.getVersion())
        }

        override fun onServiceDisconnected(name: ComponentName) {
            service.value = null
            if (_state.value is ShizukuState.Ready) _state.value = ShizukuState.Connecting
            refresh()
        }
    }

    fun start() {
        Shizuku.addBinderReceivedListenerSticky(onBinderReceived)
        Shizuku.addBinderDeadListener(onBinderDead)
        Shizuku.addRequestPermissionResultListener(onPermission)
        refresh()
    }

    fun stop() {
        Shizuku.removeBinderReceivedListener(onBinderReceived)
        Shizuku.removeBinderDeadListener(onBinderDead)
        Shizuku.removeRequestPermissionResultListener(onPermission)
        runCatching { Shizuku.unbindUserService(args, connection, true) }
        service.value = null
    }

    fun requestPermission() { runCatching { Shizuku.requestPermission(REQUEST_CODE) } }

    fun openShizukuApp() {
        context.packageManager.getLaunchIntentForPackage(SHIZUKU_PKG)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ?.let(context::startActivity)
    }

    fun refresh() {
        val installed = isShizukuInstalled()
        try {
            when {
                !Shizuku.pingBinder() -> {
                    service.value = null
                    _state.value = if (installed) ShizukuState.NotRunning else ShizukuState.NotInstalled
                }
                Shizuku.isPreV11() -> _state.value = ShizukuState.Error("Se requiere Shizuku v11 o superior")
                Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED ->
                    _state.value = if (Shizuku.shouldShowRequestPermissionRationale())
                        ShizukuState.PermissionDeniedForever else ShizukuState.PermissionNeeded
                else -> bindIfNeeded()
            }
        } catch (t: Throwable) {
            _state.value = ShizukuState.Error(t.message ?: t.javaClass.simpleName)
        }
    }

    private fun bindIfNeeded() {
        if (service.value != null) return
        _state.value = ShizukuState.Connecting
        Shizuku.bindUserService(args, connection)
    }

    /** Espera brevemente a una reconexión antes de rendirse. */
    suspend fun awaitService(timeoutMs: Long = 1_500): IShellService? =
        service.value ?: withTimeoutOrNull(timeoutMs) { service.filterNotNull().first() }

    override fun isReady() = _state.value is ShizukuState.Ready

    private fun isShizukuInstalled() = try {
        context.packageManager.getPackageInfo(SHIZUKU_PKG, 0); true
    } catch (_: PackageManager.NameNotFoundException) { false }

    private companion object {
        const val REQUEST_CODE = 4101
        const val SHELL_UID = 2000
        const val SHIZUKU_PKG = "moe.shizuku.privileged.api"
    }
}
```

### 2.8 Ejecutor seguro con resultados tipados

```kotlin
package com.example.gameboost.core.shell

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
```

```kotlin
package com.example.gameboost.core.shell

import android.os.DeadObjectException
import android.os.RemoteException
import com.example.gameboost.core.guard.CommandGuard
import com.example.gameboost.core.guard.Verdict
import com.example.gameboost.core.shizuku.ShizukuManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ShizukuShellExecutor @Inject constructor(
    private val shizuku: ShizukuManager,
) : ShellExecutor {

    override suspend fun exec(cmd: ShellCmd): ShellOutcome {
        (CommandGuard.check(cmd.argv) as? Verdict.Denied)?.let { return ShellOutcome.Rejected(it.reason) }
        val svc = shizuku.awaitService() ?: return ShellOutcome.Unavailable("Shizuku no listo")
        return withContext(Dispatchers.IO) {
            try {
                val r = svc.exec(cmd.argv.toTypedArray(), cmd.timeoutMs, cmd.maxChars, cmd.lineContains.toTypedArray())
                when {
                    r.timedOut -> ShellOutcome.TimedOut
                    r.exitCode == 126 && r.stderr.startsWith("DENIED") -> ShellOutcome.Rejected(r.stderr)
                    r.exitCode == 0 -> ShellOutcome.Success(r.stdout, r.truncated)
                    else -> ShellOutcome.Failure(r.exitCode, r.stdout, r.stderr)
                }
            } catch (e: DeadObjectException) {
                ShellOutcome.Unavailable("servicio muerto")
            } catch (e: RemoteException) {
                ShellOutcome.Unavailable(e.message ?: "RemoteException")
            } catch (e: SecurityException) {
                ShellOutcome.Unavailable("permiso Shizuku revocado")
            }
        }
    }

    override suspend fun armDeadman(inverse: List<List<String>>) {
        val svc = shizuku.awaitService() ?: return
        val json = JSONArray(inverse.map { JSONArray(it) }).toString()
        withContext(Dispatchers.IO) { runCatching { svc.setDeadman(json) } }
    }

    override suspend fun clearDeadman() {
        val svc = shizuku.awaitService() ?: return
        withContext(Dispatchers.IO) { runCatching { svc.clearDeadman() } }
    }
}

/** Distinguir "no existe" de "no pude leer" es crítico: confundirlos haría borrar valores reales al restaurar. */
sealed interface SettingRead {
    data class Value(val v: String) : SettingRead
    data object Unset : SettingRead
    data class Error(val why: String) : SettingRead
}

suspend fun ShellExecutor.readSetting(ns: com.example.gameboost.core.guard.SettingsCatalog.Ns, key: String): SettingRead =
    when (val r = exec(ShellCmd(listOf("settings", "get", ns.arg, key)))) {
        is ShellOutcome.Success -> r.stdout.trim().let { if (it.isEmpty() || it == "null") SettingRead.Unset else SettingRead.Value(it) }
        else -> SettingRead.Error(r.describe())
    }
```

> `settings put` puede devolver exit 0 aun cuando el valor no surta efecto, y `cmd` puede imprimir errores sin código ≠ 0. Por eso **todo `apply` hace read-back** en vez de confiar en el exit code.

### 2.9 DI y ViewModel mínimo (Compose)

```kotlin
@Module @InstallIn(SingletonComponent::class)
abstract class BindingsModule {
    @Binds abstract fun shell(impl: ShizukuShellExecutor): ShellExecutor
    @Binds abstract fun gate(impl: ShizukuManager): PrivilegeGate
    @Binds abstract fun journal(impl: FileJournalStore): JournalStore
    @Binds abstract fun detector(impl: ShellForegroundDetector): ForegroundDetector
}

@Qualifier annotation class ApplicationScope

@Module @InstallIn(SingletonComponent::class)
object ScopeModule {
    @Provides @Singleton @ApplicationScope
    fun appScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1)) // serializa estado del orquestador
}
```

```kotlin
@HiltViewModel
class ShizukuViewModel @Inject constructor(private val manager: ShizukuManager) : ViewModel() {
    val state = manager.state.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ShizukuState.NotRunning)
    fun onResume() = manager.refresh()
    fun request() = manager.requestPermission()
    fun openShizuku() = manager.openShizukuApp()
}

@Composable
fun ShizukuStatusCard(vm: ShizukuViewModel = hiltViewModel()) {
    val state by vm.state.collectAsStateWithLifecycle()
    LifecycleResumeEffect(Unit) { vm.onResume(); onPauseOrDispose { } }

    Card(Modifier.fillMaxWidth().padding(16.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val (title, action) = when (val s = state) {
                ShizukuState.NotInstalled -> "Shizuku no está instalado" to null
                ShizukuState.NotRunning -> "Shizuku no está en ejecución. Inícialo con Depuración inalámbrica." to ("Abrir Shizuku" to vm::openShizuku)
                ShizukuState.PermissionNeeded -> "Falta conceder permiso" to ("Conceder" to vm::request)
                ShizukuState.PermissionDeniedForever -> "Permiso denegado. Actívalo desde la app Shizuku." to ("Abrir Shizuku" to vm::openShizuku)
                ShizukuState.Connecting -> "Conectando…" to null
                is ShizukuState.Ready -> "Listo · UID ${s.shellUid} · API ${s.apiVersion}" to null
                is ShizukuState.Error -> s.message to ("Reintentar" to vm::onResume)
            }
            Text(title, style = MaterialTheme.typography.titleMedium)
            action?.let { (label, onClick) -> Button(onClick = onClick) { Text(label) } }
        }
    }
}
```

---

## 3. Motor de perfiles y sistema de rollback

### 3.1 Modelos

```kotlin
package com.example.gameboost.domain.model

import kotlinx.serialization.Serializable

@Serializable enum class ProfileKind { COMPETITIVE, BALANCED, BATTERY, CUSTOM }
@Serializable enum class OnFailure { SKIP, ABORT }
@Serializable enum class Risk { LOW, MEDIUM, HIGH }

@Serializable
data class TweakConfig(
    val tweakId: String,
    val params: Map<String, String> = emptyMap(),
    val onFailure: OnFailure = OnFailure.SKIP,
)

@Serializable
data class Profile(
    val id: String,
    val name: String,
    val kind: ProfileKind,
    val tweaks: List<TweakConfig>,
    val builtIn: Boolean = true,
)

@Serializable
data class GameBinding(
    val packageName: String,
    val label: String,
    val profileId: String,
    val autoActivate: Boolean = true,
)

// ---- Journal (fuente de verdad del rollback) ----
@Serializable enum class Phase { CAPTURED, APPLYING, ACTIVE, RESTORING, PARTIAL_RESTORE }

@Serializable
data class Memento(val tweakId: String, val data: Map<String, String>)

@Serializable
data class Journal(
    val sessionId: String,
    val profileId: String,
    val gamePackage: String,
    val startedAtMs: Long,
    val phase: Phase,
    val mementos: List<Memento>,
    val applied: List<String> = emptyList(),
    val restoreFailures: List<String> = emptyList(),
)
```

### 3.2 Perfiles incorporados

```kotlin
object BuiltInProfiles {
    private fun anims(v: String) = listOf(
        TweakConfig("anim_window", mapOf("value" to v)),
        TweakConfig("anim_transition", mapOf("value" to v)),
        TweakConfig("anim_animator", mapOf("value" to v)),
    )

    val competitive = Profile(
        id = "competitive", name = "Competitivo", kind = ProfileKind.COMPETITIVE,
        tweaks = listOf(
            TweakConfig("game_mode", mapOf("mode" to "performance")),
            TweakConfig("trim_background", mapOf("scope" to "cached")),
            TweakConfig("refresh_min", mapOf("value" to "120")),   // ⚠️ verificar en HyperOS 3
            TweakConfig("refresh_peak", mapOf("value" to "120")),  // ⚠️
            TweakConfig("dnd_zen", mapOf("value" to "1")),         // ⚠️ prioridad
        ) + anims("0.5"),
    )

    val balanced = Profile(
        id = "balanced", name = "Equilibrado", kind = ProfileKind.BALANCED,
        tweaks = listOf(
            TweakConfig("game_mode", mapOf("mode" to "standard")),
            TweakConfig("refresh_peak", mapOf("value" to "120")),
        ) + anims("0.5"),
    )

    val battery = Profile(
        id = "battery", name = "Batería", kind = ProfileKind.BATTERY,
        tweaks = listOf(
            TweakConfig("game_mode", mapOf("mode" to "battery")),
            TweakConfig("refresh_min", mapOf("value" to "60")),
            TweakConfig("refresh_peak", mapOf("value" to "60")),
            TweakConfig("battery_saver", mapOf("value" to "1")),   // ⚠️
        ) + anims("0.5"),
    )

    val all = listOf(competitive, balanced, battery)
}
```

### 3.3 Contrato de `Tweak`

```kotlin
package com.example.gameboost.domain.tweak

data class TweakContext(val gamePackage: String, val params: Map<String, String>)

sealed interface Probe {
    data object Supported : Probe
    data class Unverified(val note: String) : Probe      // funciona en AOSP, no confirmado en HyperOS
    data class Unsupported(val why: String) : Probe
}

sealed interface Capture {
    data object Nothing : Capture                        // acción sin estado que restaurar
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
```

### 3.4 `SettingTweak` (genérico para toda clave del catálogo)

```kotlin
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
            is SettingRead.Value -> if (same(back.v, v)) StepResult.Ok() else StepResult.Failed("read-back=${back.v}, esperado=$v")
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
            else listOf("settings", "put", spec.ns.arg, spec.key, prev)
        )
    }

    private fun same(a: String, b: String) = a == b || (a.toFloatOrNull() != null && a.toFloatOrNull() == b.toFloatOrNull())
}
```

### 3.5 `GameModeTweak` y `TrimBackgroundTweak`

```kotlin
/** Game Mode de AOSP vía `cmd game`. ⚠️ HyperOS puede ignorarlo: verifica con `dumpsys game`. */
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
        val prev = (r as? ShellOutcome.Success)?.stdout?.let(::parseCurrentMode).orEmpty()
        return Capture.Saved(Memento(id, mapOf("pkg" to ctx.gamePackage, "prev" to prev, "applied" to mode)))
    }

    override suspend fun apply(sh: ShellExecutor, ctx: TweakContext): StepResult {
        val r = sh.exec(ShellCmd(set(ctx.gamePackage, ctx.params.getValue("mode"))))
        return if (r is ShellOutcome.Success) StepResult.Ok("aplicado; verifica efecto con `dumpsys game`") else StepResult.Failed(r.describe())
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

    override suspend fun probe(sh: ShellExecutor) = Probe.Supported
    override suspend fun capture(sh: ShellExecutor, ctx: TweakContext) = Capture.Nothing
    override suspend fun restore(sh: ShellExecutor, m: Memento) = StepResult.Ok()
    override fun inverse(m: Memento) = emptyList<List<String>>()

    override suspend fun apply(sh: ShellExecutor, ctx: TweakContext): StepResult {
        val cmds = when (ctx.params["scope"]) {
            "cached" -> listOf(listOf("am", "kill-all"))                 // solo procesos en caché/background
            "list" -> ctx.params["packages"].orEmpty().split(',').map(String::trim)
                .filter(CommandGuard::pkgOk).filter { it != ctx.gamePackage }
                .map { listOf("am", "kill", it) }
            else -> return StepResult.Failed("scope inválido")
        }
        val failures = cmds.map { sh.exec(ShellCmd(it)) }.filter { it !is ShellOutcome.Success }
        return if (failures.isEmpty()) StepResult.Ok() else StepResult.Failed(failures.first().describe())
    }
}
```

Registro con Hilt:

```kotlin
@Module @InstallIn(SingletonComponent::class)
object TweakModule {
    @Provides @Singleton
    fun tweaks(): Set<@JvmSuppressWildcards Tweak> {
        fun s(id: String, title: String, ns: SettingsCatalog.Ns, key: String, risk: Risk = Risk.LOW) =
            SettingTweak(id, title, checkNotNull(SettingsCatalog.find(ns.arg, key)), risk)
        return setOf(
            s("anim_window", "Animación de ventanas", SettingsCatalog.Ns.GLOBAL, "window_animation_scale"),
            s("anim_transition", "Animación de transiciones", SettingsCatalog.Ns.GLOBAL, "transition_animation_scale"),
            s("anim_animator", "Duración de animadores", SettingsCatalog.Ns.GLOBAL, "animator_duration_scale"),
            s("refresh_peak", "Tasa de refresco máxima", SettingsCatalog.Ns.SYSTEM, "peak_refresh_rate", Risk.MEDIUM),
            s("refresh_min", "Tasa de refresco mínima", SettingsCatalog.Ns.SYSTEM, "min_refresh_rate", Risk.MEDIUM),
            s("battery_saver", "Ahorro de batería", SettingsCatalog.Ns.GLOBAL, "low_power", Risk.MEDIUM),
            s("dnd_zen", "No molestar", SettingsCatalog.Ns.GLOBAL, "zen_mode"),
            GameModeTweak(),
            TrimBackgroundTweak(),
        )
    }
}
```

### 3.6 Persistencia del journal (atómica)

```kotlin
sealed interface JournalRead {
    data object None : JournalRead
    data class Ok(val journal: Journal) : JournalRead
    data object Corrupt : JournalRead
}

interface JournalStore {
    suspend fun read(): JournalRead
    suspend fun write(j: Journal)
    suspend fun clear()
}

@Singleton
class FileJournalStore @Inject constructor(@ApplicationContext ctx: Context) : JournalStore {
    private val file = AtomicFile(File(ctx.filesDir, "journal.json"))
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    override suspend fun read(): JournalRead = withContext(Dispatchers.IO) {
        if (!file.baseFile.exists()) JournalRead.None
        else runCatching { JournalRead.Ok(json.decodeFromString<Journal>(file.readFully().decodeToString())) }
            .getOrDefault(JournalRead.Corrupt)
    }

    override suspend fun write(j: Journal) = withContext(Dispatchers.IO) {
        val out = file.startWrite()
        try {
            out.write(json.encodeToString(j).encodeToByteArray())
            file.finishWrite(out)            // fsync + rename atómico
        } catch (e: IOException) { file.failWrite(out); throw e }
    }

    override suspend fun clear() = withContext(Dispatchers.IO) { file.delete() }
}
```

### 3.7 `ProfileEngine`

```kotlin
package com.example.gameboost.domain.engine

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
            JournalRead.Corrupt -> { _state.value = EngineState.NeedsRecovery(null); RestoreReport.Partial(listOf("journal corrupto")) }
            JournalRead.None -> { _state.value = EngineState.Idle; RestoreReport.NothingToDo }
        }
    }

    /** Llamar al arrancar el proceso y cada vez que Shizuku pase a Ready. */
    suspend fun recoverIfNeeded(foregroundPkg: String?): RestoreReport = mutex.withLock {
        when (val r = store.read()) {
            JournalRead.None -> RestoreReport.NothingToDo
            JournalRead.Corrupt -> { _state.value = EngineState.NeedsRecovery(null); RestoreReport.Partial(listOf("journal corrupto")) }
            is JournalRead.Ok -> {
                val j = r.journal
                if (j.phase == Phase.ACTIVE && j.gamePackage == foregroundPkg) {
                    adoptLocked(j); RestoreReport.NothingToDo           // la app murió pero el juego sigue: se adopta la sesión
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
                if (r is RestoreReport.Partial) return ActivationReport.Rejected("Sesión previa sin restaurar por completo → Modo Seguro")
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
                is Capture.Failed -> skipped += "${t.id}: sin captura confiable (${c.why})"
                Capture.Nothing -> steps += Step(t, cfg, ctx, null)
                is Capture.Saved -> steps += Step(t, cfg, ctx, c.memento)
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
                is StepResult.Ok -> { applied += s.tweak.id; j = j.copy(applied = applied.toList()); store.write(j) }
                is StepResult.Failed ->
                    if (s.cfg.onFailure == OnFailure.ABORT) {
                        val rb = restoreLocked(j, Reason.ABORT)
                        return ActivationReport.Aborted("${s.tweak.id}: ${r.detail}", rb)
                    } else skipped += "${s.tweak.id}: ${r.detail}"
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
            repeat(3) { attempt ->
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
```

### 3.8 Detección del juego en primer plano y orquestador

```kotlin
interface ForegroundDetector {
    suspend fun current(): String?
    fun foreground(intervalMs: () -> Long): Flow<String>
}

/**
 * Usa dumpsys filtrado en el lado privilegiado.
 * ⚠️ Verifica el formato en HyperOS 3: `adb shell dumpsys activity activities | grep -E "topResumedActivity|ResumedActivity"`
 * Alternativa más liviana: UsageStatsManager.queryEvents tras `appops set <pkg> GET_USAGE_STATS allow`.
 */
@Singleton
class ShellForegroundDetector @Inject constructor(private val sh: ShellExecutor) : ForegroundDetector {
    private val record = Regex("ActivityRecord\\{[0-9a-f]+ u(\\d+) ([A-Za-z0-9_.]+)/")

    override suspend fun current(): String? {
        val out = sh.exec(ShellCmd(listOf("dumpsys", "activity", "activities"), 4_000, 8_000, listOf("topResumedActivity", "ResumedActivity")))
        val text = (out as? ShellOutcome.Success)?.stdout ?: return null
        return text.lineSequence().firstNotNullOfOrNull { record.find(it)?.groupValues?.get(2) }
    }

    override fun foreground(intervalMs: () -> Long): Flow<String> = flow {
        while (true) { current()?.let { emit(it) }; delay(intervalMs()) }
    }.distinctUntilChanged()
}

interface ProfileRepository { suspend fun get(id: String): Profile? }
interface BindingRepository { suspend fun find(pkg: String): GameBinding?; suspend fun all(): List<GameBinding> }

@Singleton
class GameSessionOrchestrator @Inject constructor(
    private val detector: ForegroundDetector,
    private val engine: ProfileEngine,
    private val bindings: BindingRepository,
    private val profiles: ProfileRepository,
    @ApplicationScope private val scope: CoroutineScope,
) {
    private var job: Job? = null
    private var grace: Job? = null
    private var lastPkg: String? = null

    /** Paquetes que no cuentan como "salí del juego" (notificaciones, overlay de Game Turbo). ⚠️ ajustar con el Lab */
    private val transient = setOf("com.android.systemui", "com.miui.securitycenter", "com.example.gameboost")

    fun start() {
        if (job?.isActive == true) return
        job = scope.launch {
            engine.recoverIfNeeded(detector.current())
            detector.foreground { if (engine.state.value is EngineState.Active) 5_000 else 1_500 }
                .collect(::onForeground)
        }
    }

    fun stop() {
        job?.cancel(); grace?.cancel()
        scope.launch { engine.deactivate(Reason.SERVICE_STOPPED) }
    }

    private suspend fun onForeground(pkg: String) {
        lastPkg = pkg
        val active = engine.state.value as? EngineState.Active
        if (active != null) {
            if (pkg == active.gamePackage || pkg in transient) { grace?.cancel(); grace = null }
            else if (grace == null) grace = scope.launch {
                delay(GRACE_MS)
                engine.deactivate(Reason.GAME_EXITED)
                grace = null
                lastPkg?.let { onForeground(it) }          // por si saltó directo a otro juego con binding
            }
            return
        }
        val binding = bindings.find(pkg)?.takeIf { it.autoActivate } ?: return
        val profile = profiles.get(binding.profileId) ?: return
        engine.activate(profile, pkg)
    }

    private companion object { const val GRACE_MS = 8_000L }
}
```

Servicio en primer plano mínimo:

```kotlin
@AndroidEntryPoint
class GameSessionService : Service() {
    @Inject lateinit var orchestrator: GameSessionOrchestrator
    @Inject lateinit var shizuku: ShizukuManager

    override fun onBind(i: Intent?) = null

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("session", "Sesión de juego", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "session")
            .setSmallIcon(R.drawable.ic_stat_boost)
            .setContentTitle("Game Booster activo")
            .setContentText("Vigilando juegos configurados")
            .setOngoing(true).build()
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        shizuku.start()
        orchestrator.start()
        return START_STICKY
    }

    override fun onDestroy() { orchestrator.stop(); super.onDestroy() }
}
```

---

## 4. Catálogo de acciones y diagnósticos (shell/dumpsys)

Leyenda: ✅ estable en AOSP · ⚠️ verificar en HyperOS 3 · ❌ requiere root / no viable.

### 4.1 Acciones (escritura, todas pasan por `CommandGuard` y tienen inverso)

| Acción | Comando (argv) | Reversible | Estado | Notas |
|---|---|---|---|---|
| Game Mode | `cmd game set --mode performance\|standard\|battery --user 0 <pkg>` | `reset` o modo previo | ⚠️ | Verificar con `dumpsys game` si HyperOS lo respeta; Game Turbo puede pisarlo. |
| Animaciones | `settings put global window_animation_scale / transition_animation_scale / animator_duration_scale` | ✅ | ✅ | Efecto en UI de sistema, poco en el juego. |
| Tasa de refresco | `settings put system peak_refresh_rate / min_refresh_rate` | ✅ | ⚠️ | Claves AOSP. En guías comunitarias de MIUI aparece `user_refresh_rate`; **no lo asumas**: descúbrelo con el Diff Lab. Validar con `dumpsys display`. |
| Ahorro de batería | `settings put global low_power 1` | ✅ | ⚠️ | HyperOS tiene su propio modo; confirma que el sistema reacciona al cambio. |
| No molestar | `settings put global zen_mode 1` o `cmd notification set_dnd priority` | ✅ | ⚠️ | Escritura directa vs. API de servicio: prueba ambas. |
| Liberar caché de procesos | `am kill-all` | ❌ (no aplica) | ✅ | HyperOS relanza apps con autoinicio; ganancia real acotada. |
| Matar lista elegida | `am kill <pkg>` (`force-stop` solo manual) | ❌ | ✅ | Nunca paquetes protegidos. |
| Whitelist Doze | `cmd deviceidle whitelist +<pkg>` / `-<pkg>` | ✅ | ✅ | Poco valor para un juego en primer plano. |
| Standby bucket | `am set-standby-bucket <pkg> active` | ✅ (valor previo) | ✅ | Valor bajo en primer plano; útil para apps de voz/chat. |
| AOT del juego (mantenimiento, no en sesión) | `cmd package compile -m speed-profile <pkg>` / `--reset` | ✅ | ⚠️ | CPU intensiva; ejecutar fuera de partida. Poco efecto en motores nativos. |
| Modo de rendimiento fijo | `cmd power set-fixed-performance-mode-enabled true` | ✅ | ⚠️ | Depende del HAL del SoC; puede rechazarse. Solo experimental. |
| Resolución/densidad | `wm size WxH` / `wm density N` | `reset` | ⚠️ | **Disruptivo**: relayout/cierre del juego. Solo "pre-lanzamiento", apagado por defecto, con confirmación. |
| Governors, frecuencias, `/sys/**`, drop_caches | — | — | ❌ | SELinux/shell no escribe. No exponer. |
| Quitar throttling térmico | — | — | ❌ | `override-status` solo simula. |
| Sensibilidad táctil / funciones Game Turbo | sin CLI público | — | ❌/⚠️ | Solo vía descubrimiento de claves con Diff Lab y mucho cuidado. |

### 4.2 Diagnósticos (solo lectura)

| Métrica | Comando | Estado | Parseo / limitaciones |
|---|---|---|---|
| Memoria | `cat /proc/meminfo` | ✅ | `MemAvailable`, `SwapFree`. |
| Presión de memoria (PSI) | `cat /proc/pressure/memory` | ⚠️ | Puede no ser legible por `shell`. |
| Procesos / carga | `dumpsys cpuinfo`, `dumpsys meminfo` | ✅ | Grandes: usar `lineContains`. |
| Térmica | `dumpsys thermalservice` | ✅/⚠️ | `Thermal Status: N` y `Temperature{mValue=…, mName=…}`. |
| Batería | `dumpsys battery` | ✅ | `temperature` en décimas de °C. |
| Foreground | `dumpsys activity activities` (filtrado) | ⚠️ | Formato de `topResumedActivity` a confirmar. |
| FPS / frame-time | `dumpsys SurfaceFlinger --list` + `--latency <layer>` | ⚠️ | Nombre de layer con BLAST; `gfxinfo` **no** sirve para juegos Vulkan/GL. |
| Refresco real | `dumpsys display` | ✅ | Para confirmar modos y cambios. |
| Game Mode actual | `dumpsys game`, `cmd game list-modes <pkg>` | ⚠️ | Formato no garantizado. |
| Temperaturas `/sys/class/thermal/*` | lectura directa | ⚠️ | Puede estar bloqueado por SELinux; no es esencial. |
| Frecuencias CPU/GPU | `/sys/…/cur_freq` | ❌ | No confiable sin root. |

### 4.3 Parsers de telemetría

```kotlin
data class ThermalSample(val status: Int?, val skinC: Float?, val maxC: Float?, val batteryC: Float?)
data class FrameStats(val fps: Double, val avgMs: Double, val p95Ms: Double, val p99Ms: Double, val janks: Int, val samples: Int)

object ThermalParser {
    private val temp = Regex("mValue=(-?\\d+(?:\\.\\d+)?), mType=(\\d+), mName=([^,}]+)")
    private val status = Regex("Thermal Status:\\s*(\\d+)")
    private val batt = Regex("temperature:\\s*(-?\\d+)")

    fun parse(thermalDump: String, batteryDump: String): ThermalSample {
        val temps = temp.findAll(thermalDump).map { it.groupValues[3].trim().lowercase() to it.groupValues[1].toFloat() }.toList()
        return ThermalSample(
            status = status.find(thermalDump)?.groupValues?.get(1)?.toInt(),
            skinC = temps.firstOrNull { it.first.contains("skin") }?.second,
            maxC = temps.maxOfOrNull { it.second },
            batteryC = batt.find(batteryDump)?.groupValues?.get(1)?.toFloat()?.div(10f),
        )
    }
}

object FrameParser {
    /** Salida de `dumpsys SurfaceFlinger --latency <layer>`: 1ª línea = periodo de refresco (ns); luego filas de 3 timestamps. */
    fun parse(latency: String): FrameStats? {
        val lines = latency.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
        if (lines.size < 12) return null
        val presents = lines.drop(1).mapNotNull { l ->
            l.split(Regex("\\s+")).takeIf { it.size == 3 }?.get(1)?.toLongOrNull()
        }.filter { it > 0 && it != Long.MAX_VALUE }
        if (presents.size < 10) return null
        val deltas = presents.zipWithNext { a, b -> (b - a) / 1e6 }.filter { it > 0 }
        if (deltas.isEmpty()) return null
        val sorted = deltas.sorted()
        fun pct(p: Double) = sorted[((sorted.size - 1) * p).toInt()]
        val median = pct(0.5)
        val avg = deltas.average()
        return FrameStats(
            fps = 1000.0 / avg, avgMs = avg, p95Ms = pct(0.95), p99Ms = pct(0.99),
            janks = deltas.count { it > median * 1.5 }, samples = deltas.size,
        )
    }
}

class FrameTelemetry @Inject constructor(private val sh: ShellExecutor) {
    suspend fun sample(pkg: String): FrameStats? {
        val list = sh.exec(ShellCmd(listOf("dumpsys", "SurfaceFlinger", "--list"), 3_000, 60_000, listOf(pkg))) as? ShellOutcome.Success ?: return null
        val layers = list.stdout.lines().map(String::trim).filter(String::isNotEmpty)
        val layer = layers.firstOrNull { it.startsWith("SurfaceView[$pkg") && it.contains("BLAST") }
            ?: layers.firstOrNull { it.startsWith("SurfaceView[$pkg") } ?: layers.firstOrNull() ?: return null
        val out = sh.exec(ShellCmd(listOf("dumpsys", "SurfaceFlinger", "--latency", layer), 3_000, 60_000)) as? ShellOutcome.Success ?: return null
        return FrameParser.parse(out.stdout)
    }
}
```

### 4.4 Lab de verificación en el dispositivo (obligatorio antes de usar cualquier clave nueva)

**A. `DeviceProbe`: huella del firmware y matriz de capacidades**

```kotlin
@Serializable
data class ProbeEntry(val label: String, val argv: List<String>, val exit: Int?, val head: String, val verdict: String)

class DeviceProbe @Inject constructor(private val sh: ShellExecutor) {
    private val props = listOf(
        "ro.mi.os.version.name", "ro.mi.os.version.code", "ro.miui.ui.version.name",
        "ro.build.version.release", "ro.build.version.sdk", "ro.build.version.incremental",
        "ro.miui.region", "ro.product.model", "ro.product.mod_device",
    )
    private val probes = listOf(
        "cmd game help" to listOf("cmd", "game", "help"),
        "dumpsys game" to listOf("dumpsys", "game"),
        "dumpsys thermalservice" to listOf("dumpsys", "thermalservice"),
        "dumpsys display" to listOf("dumpsys", "display"),
        "SurfaceFlinger layers" to listOf("dumpsys", "SurfaceFlinger", "--list"),
        "PSI memoria" to listOf("cat", "/proc/pressure/memory"),
        "wm size" to listOf("wm", "size"),
        "wm density" to listOf("wm", "density"),
        "peak_refresh_rate" to listOf("settings", "get", "system", "peak_refresh_rate"),
        "min_refresh_rate" to listOf("settings", "get", "system", "min_refresh_rate"),
        "zen_mode" to listOf("settings", "get", "global", "zen_mode"),
        "low_power" to listOf("settings", "get", "global", "low_power"),
    )

    suspend fun run(): List<ProbeEntry> =
        (props.map { "getprop $it" to listOf("getprop", it) } + probes).map { (label, argv) ->
            val r = sh.exec(ShellCmd(argv, 4_000, 20_000))
            when (r) {
                is ShellOutcome.Success -> ProbeEntry(label, argv, 0, r.stdout.lineSequence().take(6).joinToString("\n"), "OK")
                is ShellOutcome.Failure -> ProbeEntry(label, argv, r.exitCode, r.stderr.take(200), "FALLA")
                else -> ProbeEntry(label, argv, null, r.describe(), "NO EJECUTADO")
            }
        }
}
```
Exporta el resultado como JSON (compartir/copiar). **Ese reporte decide qué tweaks pasas de ⚠️ a ✅ para tu build.**

**B. `SettingsDiffLab`: descubrir qué claves toca Game Turbo / el modo rendimiento de HyperOS**

```kotlin
class SettingsDiffLab @Inject constructor(private val sh: ShellExecutor) {
    data class Change(val key: String, val before: String?, val after: String?)

    suspend fun snapshot(): Map<String, String> = coroutineScope {
        SettingsCatalog.Ns.entries.map { ns -> async { list(ns) } }.awaitAll().fold(emptyMap()) { a, b -> a + b }
    }

    private suspend fun list(ns: SettingsCatalog.Ns): Map<String, String> {
        val r = sh.exec(ShellCmd(listOf("settings", "list", ns.arg), 8_000, 280_000)) as? ShellOutcome.Success ?: return emptyMap()
        return r.stdout.lineSequence().mapNotNull { l ->
            val i = l.indexOf('='); if (i > 0) "${ns.arg}/${l.substring(0, i)}" to l.substring(i + 1) else null
        }.toMap()
    }

    fun diff(a: Map<String, String>, b: Map<String, String>): List<Change> =
        (a.keys + b.keys).sorted().mapNotNull { k -> if (a[k] != b[k]) Change(k, a[k], b[k]) else null }
}
```
Uso: snapshot A → cambias **una** cosa desde la UI de HyperOS (modo rendimiento, tasa de refresco, DND…) → snapshot B → `diff`. Descarta claves ruidosas (timestamps, contadores). Solo las claves estables, reproducibles y reversibles entran al `SettingsCatalog`, **con validador estricto**.

**C. Comandos para inspeccionar a mano (PC con ADB o terminal de Shizuku)**

```bash
# Identidad del firmware / región
adb shell getprop ro.mi.os.version.name
adb shell getprop ro.mi.os.version.code
adb shell getprop ro.build.version.incremental
adb shell getprop ro.miui.region
adb shell getprop ro.build.version.sdk          # HyperOS 3 ⇒ 36 (Android 16)

# Game Mode: ¿qué sintaxis y estado tiene tu build?
adb shell cmd game help
adb shell cmd game list-modes <paquete.del.juego>
adb shell dumpsys game | head -80

# Refresco: ¿qué modos existen y cuál está activo?
adb shell dumpsys display | grep -iE "refreshRate|fps|mode"
adb shell settings get system peak_refresh_rate
adb shell settings get system min_refresh_rate

# Foreground / capas de render
adb shell dumpsys activity activities | grep -E "topResumedActivity|ResumedActivity"
adb shell dumpsys SurfaceFlinger --list | grep -i <paquete>

# Térmica
adb shell dumpsys thermalservice | head -60
adb shell dumpsys battery | grep -i temperature

# Diff manual de settings
for ns in system secure global; do adb shell settings list $ns > ${ns}_A.txt; done
#   … cambia UNA opción en HyperOS …
for ns in system secure global; do adb shell settings list $ns > ${ns}_B.txt; done
diff system_A.txt system_B.txt; diff secure_A.txt secure_B.txt; diff global_A.txt global_B.txt
```

### 4.5 Limitaciones específicas de HyperOS 3 a tener presentes
- **Shizuku no sobrevive al reinicio** en modo ADB: hay que reiniciarlo con Depuración inalámbrica (requiere Wi-Fi). Diseña la UI para ese estado, no como "error".
- **Autostart y batería:** para esta app y para Shizuku → Inicio automático ON, Ahorro de batería "Sin restricciones", bloquear en recientes. Aun así puede morir: por eso existen L2–L5.
- **Game Turbo (Herramientas de juego)** administra rendimiento por juego y puede competir con `cmd game` y con la tasa de refresco. Puede existir variación entre ROM China/Global/EEA ⚠️.
- **Opciones de desarrollador:** si ves `SecurityException` al escribir claves `system`, revisa las opciones de "Depuración USB (configuración de seguridad)" en tu build. No lo he verificado en HyperOS 3 ⚠️.
- **Android 16:** el FGS requiere tipo declarado (`specialUse`) y justificación en el manifiesto (ya incluido).
- Cada actualización OTA puede cambiar claves/formatos: guarda en la app la huella (`ro.build.version.incremental`) y vuelve a ejecutar el Lab cuando cambie, deshabilitando automáticamente tweaks ⚠️ hasta reverificarlos.

---

## 5. Safe Mode, recuperación y plan de implementación

### 5.1 Componentes de recuperación

```kotlin
class SafeModeController @Inject constructor(
    private val engine: ProfileEngine,
    private val shell: ShellExecutor,
    private val bindings: BindingRepository,
) {
    suspend fun restoreFromJournal(): RestoreReport = engine.deactivate(Reason.SAFE_MODE)

    /**
     * Reset de pánico: NO restaura tus valores previos (no los conoce); fuerza valores por defecto de AOSP
     * en las claves que esta app gestiona. Úsalo solo si el journal está corrupto o la restauración falla.
     */
    suspend fun panicReset(): List<String> {
        val cmds = buildList<List<String>> {
            listOf("window_animation_scale", "transition_animation_scale", "animator_duration_scale")
                .forEach { add(listOf("settings", "put", "global", it, "1.0")) }
            add(listOf("settings", "delete", "system", "peak_refresh_rate"))
            add(listOf("settings", "delete", "system", "min_refresh_rate"))
            add(listOf("settings", "put", "global", "low_power", "0"))
            add(listOf("wm", "size", "reset"))
            add(listOf("wm", "density", "reset"))
            bindings.all().forEach { add(listOf("cmd", "game", "reset", it.packageName)) }
        }
        return cmds.map { c -> "${c.joinToString(" ")} → ${shell.exec(ShellCmd(c)).describe()}" }
    }
}

/** Detecta bucles de crash: tras 3 arranques sin llegar a "estable", abre Safe Mode y desactiva el auto-activado. */
class BootGuard(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("bootguard", Context.MODE_PRIVATE)
    fun onStart(): Boolean {
        val n = prefs.getInt("unclean", 0) + 1
        prefs.edit().putInt("unclean", n).commit()
        return n >= 3
    }
    fun markStable() = prefs.edit().putInt("unclean", 0).apply()   // llamar ~20 s después con Shizuku Ready y journal limpio
}

/** Tras reiniciar: los settings siguen modificados y Shizuku no está. Avisar. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val journal = File(ctx.filesDir, "journal.json")
        if (!journal.exists()) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("recovery", "Recuperación", NotificationManager.IMPORTANCE_HIGH))
        val pi = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java).putExtra("safe_mode", true), PendingIntent.FLAG_IMMUTABLE)
        nm.notify(2, Notification.Builder(ctx, "recovery").setSmallIcon(R.drawable.ic_stat_boost)
            .setContentTitle("Quedaron cambios de rendimiento sin revertir")
            .setContentText("Inicia Shizuku y abre la app para restaurar.")
            .setContentIntent(pi).setAutoCancel(true).build())
    }
}
```

**Pantalla Safe Mode** (Compose): estado del journal (fase, juego, mementos, fallos), botones **"Restaurar desde journal"**, **"Reset de pánico"** (con confirmación y aviso de que usa valores por defecto), y un bloque copiable con el cheat-sheet manual:

```bash
adb shell settings put global window_animation_scale 1.0
adb shell settings put global transition_animation_scale 1.0
adb shell settings put global animator_duration_scale 1.0
adb shell settings delete system peak_refresh_rate
adb shell settings delete system min_refresh_rate
adb shell settings put global low_power 0
adb shell wm size reset
adb shell wm density reset
adb shell cmd game reset <paquete.del.juego>
```
Si algo dejó el equipo inusable: reiniciar en modo normal restaura el sistema solo en lo que no sea `settings` persistente; los `settings` se arreglan con los comandos de arriba por ADB desde un PC.

### 5.2 Plan de implementación (orden recomendado)

**Fase 0 — Laboratorio (antes de escribir producto).**
Proyecto mínimo con `ShellService` + `CommandGuard` + `DeviceProbe` + `SettingsDiffLab`. Corre en tu POCO X6 Pro, guarda el JSON de capacidades y decide qué ⚠️ pasan a ✅. *Salida:* `SettingsCatalog` real y tabla de compatibilidad por huella de firmware.

**Fase 1 — Núcleo de privilegios.**
`ShizukuManager` (estados), `ShizukuShellExecutor`, tests unitarios exhaustivos de `CommandGuard` (cada regla: permitido, denegado, paquete protegido, inyección de tokens). Pantalla `ShizukuStatusCard`. Prueba manual: quitar permiso, matar Shizuku, reiniciar Shizuku, revocar el binder.

**Fase 2 — Journal + engine con solo `SettingTweak`.**
`Journal`, `FileJournalStore`, `ProfileEngine` y botones manuales Activar/Restaurar (sin autodetección). Usa primero animaciones (riesgo mínimo). Tests con `FakeShell` (ver 5.3) y pruebas de **inyección de fallos** reales:
- `adb shell am force-stop com.example.gameboost` a mitad de `APPLYING`.
- Detener Shizuku durante `ACTIVE` y luego restaurar.
- Reiniciar el teléfono con perfil activo → `BootReceiver` + Safe Mode.
- Corromper `journal.json` a mano → `Corrupt` → reset de pánico.

**Fase 3 — Detección y automatización.**
`ForegroundDetector`, `GameSessionOrchestrator`, FGS. Ajusta `transient` y la gracia con el Lab; mide coste de polling (batería/CPU) y evalúa pasar a UsageStats.

**Fase 4 — Telemetría y A/B.**
`ThermalParser`, `FrameParser/FrameTelemetry`, memoria. Modo "benchmark": 2 min sin perfil vs 2 min con perfil, mismo escenario del juego, comparando FPS, p95/p99 de frame-time, temperatura y `MemAvailable`. Sin diferencia medible ⇒ marcar el tweak como "sin efecto" en tu build.

**Fase 5 — Tweaks de mayor riesgo, uno a uno.**
`GameModeTweak` (verificar con `dumpsys game`), `TrimBackgroundTweak`, refresco (verificar con `dumpsys display`), DND, ahorro de batería. Cada uno entra con su prueba de rollback y con `Risk` visible en la UI. `wm size` queda fuera de los perfiles por defecto.

**Fase 6 — Safe Mode y endurecimiento.**
`SafeModeController`, `BootGuard`, `BootReceiver`, dead-man (verifica en tu equipo que `destroy()` se invoque al hacer `force-stop` de la app: es **mejor esfuerzo**, no lo vendas como garantía). Editor de perfiles personalizados y revalidación automática del catálogo cuando cambie `ro.build.version.incremental`.

**Reglas de pruebas seguras**
- Ten un PC con ADB a mano antes de cada sesión de pruebas y el cheat-sheet abierto.
- Empieza por claves de bajo riesgo; nunca experimentes con `secure` o `global` desconocidas sin diff previo y sin entrada en el catálogo.
- Un tweak nuevo se prueba **sin juego** primero (activar/restaurar a mano), luego con un juego ligero, luego con el real.
- Cada release: correr el Lab y comparar huella; si cambió el firmware, desactivar ⚠️ hasta reverificar.

### 5.3 Test del rollback con shell falso (JVM puro)

```kotlin
class FakeShell : ShellExecutor {
    val settings = mutableMapOf<String, String>()          // "global/window_animation_scale" -> "1.0"
    val failPut = mutableSetOf<String>()
    var armed: List<List<String>> = emptyList()

    override suspend fun exec(cmd: ShellCmd): ShellOutcome {
        val a = cmd.argv
        if (a[0] != "settings") return ShellOutcome.Failure(1, "", "no soportado en fake")
        val k = "${a[2]}/${a[3]}"                      // "<namespace>/<clave>"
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
    override suspend fun read() = current?.let { JournalRead.Ok(it) } ?: JournalRead.None
    override suspend fun write(j: Journal) { current = j }
    override suspend fun clear() { current = null }
}

class ProfileEngineTest {
    private fun tweaks() = TweakModule.tweaks()
    private val on = PrivilegeGate { true }

    @Test fun `restaura valores previos y borra claves que no existian`() = runTest {
        val sh = FakeShell().apply { settings["global/window_animation_scale"] = "1.0" }   // transition sin definir
        val store = InMemoryJournalStore()
        val engine = ProfileEngine(on, sh, store, tweaks())
        val profile = Profile("p", "p", ProfileKind.CUSTOM, listOf(
            TweakConfig("anim_window", mapOf("value" to "0")),
            TweakConfig("anim_transition", mapOf("value" to "0")),
        ), builtIn = false)

        assertIs<ActivationReport.Active>(engine.activate(profile, "com.fake.game"))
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
        val profile = Profile("p", "p", ProfileKind.CUSTOM, listOf(
            TweakConfig("anim_window", mapOf("value" to "0")),
            TweakConfig("anim_transition", mapOf("value" to "0"), OnFailure.ABORT),
        ), builtIn = false)

        assertIs<ActivationReport.Aborted>(engine.activate(profile, "com.fake.game"))
        assertEquals("1.0", sh.settings["global/window_animation_scale"])
    }

    @Test fun `un proceso nuevo recupera la sesion desde el journal`() = runTest {
        val sh = FakeShell().apply { settings["global/animator_duration_scale"] = "1.0" }
        val store = InMemoryJournalStore()
        val profile = Profile("p", "p", ProfileKind.CUSTOM, listOf(TweakConfig("anim_animator", mapOf("value" to "0"))), builtIn = false)

        ProfileEngine(on, sh, store, tweaks()).activate(profile, "com.fake.game")   // "proceso A" muere aquí
        val recovered = ProfileEngine(on, sh, store, tweaks()).recoverIfNeeded(foregroundPkg = null)  // "proceso B"

        assertEquals(RestoreReport.Clean, recovered)
        assertEquals("1.0", sh.settings["global/animator_duration_scale"])
    }
}
```

---

## Próximos pasos sugeridos
1. Ejecutar la Fase 0 en tu dispositivo y traer el JSON de `DeviceProbe` + el diff de Game Turbo; con eso se cierra el catálogo ⚠️ real de tu build.
2. Convertir esto en un proyecto Gradle multi-módulo compilable (con `libs.versions.toml`, Compose, Hilt y los tests).
3. Añadir el modo benchmark A/B para saber con datos qué tweaks sirven de verdad.
