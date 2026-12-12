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
