package com.example.gameboost.core.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import com.example.gameboost.BuildConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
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
    private var started = false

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

    @Synchronized
    fun start() {
        if (started) return
        started = true
        Shizuku.addBinderReceivedListenerSticky(onBinderReceived)
        Shizuku.addBinderDeadListener(onBinderDead)
        Shizuku.addRequestPermissionResultListener(onPermission)
        refresh()
    }

    @Synchronized
    fun stop() {
        if (!started) return
        started = false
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
