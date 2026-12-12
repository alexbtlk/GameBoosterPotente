package com.example.gameboost.recovery

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.example.gameboost.MainActivity
import com.example.gameboost.R
import com.example.gameboost.core.shell.ShellCmd
import com.example.gameboost.core.shell.ShellExecutor
import com.example.gameboost.core.shell.describe
import com.example.gameboost.data.BindingRepository
import com.example.gameboost.data.FileJournalStore
import com.example.gameboost.domain.engine.ProfileEngine
import com.example.gameboost.domain.engine.Reason
import com.example.gameboost.domain.engine.RestoreReport
import java.io.File
import javax.inject.Inject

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

    companion object {
        val CHEAT_SHEET = """
            adb shell settings put global window_animation_scale 1.0
            adb shell settings put global transition_animation_scale 1.0
            adb shell settings put global animator_duration_scale 1.0
            adb shell settings delete system peak_refresh_rate
            adb shell settings delete system min_refresh_rate
            adb shell settings put global low_power 0
            adb shell wm size reset
            adb shell wm density reset
            adb shell cmd game reset <paquete.del.juego>
        """.trimIndent()
    }
}

/** Detecta bucles de crash: tras 3 arranques sin llegar a "estable", la UI abre Safe Mode. */
class BootGuard(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("bootguard", Context.MODE_PRIVATE)
    fun onStart(): Boolean {
        val n = prefs.getInt("unclean", 0) + 1
        prefs.edit().putInt("unclean", n).commit()
        return n >= 3
    }
    fun markStable() = prefs.edit().putInt("unclean", 0).apply()
}

/** Tras reiniciar: los settings siguen modificados y Shizuku no está. Avisar. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!File(ctx.filesDir, FileJournalStore.JOURNAL_FILE).exists()) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("recovery", "Recuperación", NotificationManager.IMPORTANCE_HIGH))
        val pi = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java).putExtra(MainActivity.EXTRA_SAFE_MODE, true),
            PendingIntent.FLAG_IMMUTABLE,
        )
        nm.notify(
            2,
            Notification.Builder(ctx, "recovery").setSmallIcon(R.drawable.ic_stat_boost)
                .setContentTitle("Quedaron cambios de rendimiento sin revertir")
                .setContentText("Inicia Shizuku y abre la app para restaurar.")
                .setContentIntent(pi).setAutoCancel(true).build(),
        )
    }
}
