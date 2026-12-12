# Game Booster (Shizuku · HyperOS 3)

App Android (Kotlin + Jetpack Compose + Hilt) que aplica **perfiles de rendimiento reversibles** al abrir un juego,
usando [Shizuku](https://shizuku.rikka.app/) en modo ADB (UID `shell`, **sin root**).

> ⚠️ **Estado: esqueleto sin probar en dispositivo.** Escrito a partir de [`docs/DISENO.md`](docs/DISENO.md).
> Todo lo marcado ⚠️ en ese documento debe verificarse con la pestaña **Lab** en tu equipo (objetivo: POCO X6 Pro, HyperOS 3 / Android 16) antes de confiar en un tweak.

## Qué hace (y qué no)
- ✅ Game Mode del sistema (`cmd game`), animaciones, tasa de refresco, DND, ahorro de batería, liberar procesos en caché.
- ✅ **Rollback robusto**: captura estado previo → journal en disco → aplica con read-back → restaura (5 capas de recuperación).
- ✅ Lab: `DeviceProbe` (huella del firmware) y `SettingsDiffLab` (descubrir qué claves toca Game Turbo).
- ✅ Medición de FPS/frame-time y temperatura para comprobar con datos si un perfil sirve.
- ❌ No cambia governors/frecuencias ni quita throttling térmico (requiere root; no se promete en la UI).

## Compilar
**Con GitHub Actions** (sin instalar nada): haz push a `main` → pestaña *Actions* → artefacto `GameBooster-debug` (APK).
Si subes un tag `v0.1.0`, el APK se adjunta además a un *Release*.

**En local:** Android Studio (Ladybug+) → *Open* → ejecutar. O por consola con JDK 17:
```bash
gradle assembleDebug testDebugUnitTest
```
(Opcional: `gradle wrapper --gradle-version 8.11.1` y commitea el wrapper.)

## Usar
1. Instala **Shizuku** e inícialo por *Depuración inalámbrica* (no sobrevive al reinicio).
2. Abre Game Booster → concede el permiso de Shizuku.
3. Pestaña **Lab** → *DeviceProbe* y guarda el JSON; úsalo para decidir qué ⚠️ funcionan en tu build.
4. Pestaña **Juegos** → vincula un juego a un perfil. Prueba primero con **Activar ahora** y con animaciones (riesgo mínimo).
5. Inicio → *Iniciar* vigilancia automática.
6. Si algo queda mal: pestaña **Seguro** (restaurar desde journal / reset de pánico / cheat-sheet ADB).

Ten un PC con ADB a mano en las primeras pruebas.

## Estructura
```
app/src/main/java/com/example/gameboost
├─ core/{guard,shizuku,shell}   allowlist de comandos, UserService (AIDL), ejecutor tipado
├─ domain/{model,tweak,engine}  perfiles, tweaks, ProfileEngine (journal + rollback), orquestador
├─ data  diagnostics  recovery  session  di  ui
```
Antes de publicar con tu propio nombre cambia `com.example.gameboost` (namespace, `applicationId`, paquetes y la constante `transient` en `GameSession.kt`).

## Licencia
MIT (ajusta el nombre en `LICENSE`).
