package com.example.gameboost.session

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import com.example.gameboost.R
import com.example.gameboost.domain.engine.GameSessionOrchestrator
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject

@AndroidEntryPoint
class GameSessionService : Service() {
    @Inject lateinit var orchestrator: GameSessionOrchestrator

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
        _running.value = true
        orchestrator.start()
        return START_STICKY
    }

    override fun onDestroy() {
        _running.value = false
        orchestrator.stop()
        super.onDestroy()
    }

    companion object {
        private val _running = MutableStateFlow(false)
        val running: StateFlow<Boolean> = _running.asStateFlow()
    }
}
