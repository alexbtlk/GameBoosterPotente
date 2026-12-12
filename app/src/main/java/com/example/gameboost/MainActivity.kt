package com.example.gameboost

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import com.example.gameboost.recovery.BootGuard
import com.example.gameboost.ui.AppRoot
import com.example.gameboost.ui.AppTheme
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.delay
import androidx.compose.runtime.LaunchedEffect

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* sin acción */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)

        val guard = BootGuard(this)
        val crashLoop = guard.onStart()
        val startOnSafe = crashLoop || intent.getBooleanExtra(EXTRA_SAFE_MODE, false)

        setContent {
            AppTheme {
                LaunchedEffect(Unit) { delay(20_000); guard.markStable() }
                AppRoot(startTab = if (startOnSafe) TAB_SAFE else 0)
            }
        }
    }

    companion object {
        const val EXTRA_SAFE_MODE = "safe_mode"
        const val TAB_SAFE = 4
    }
}
