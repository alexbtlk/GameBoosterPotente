package com.example.gameboost

import android.app.Application
import com.example.gameboost.core.shizuku.ShizukuManager
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject

@HiltAndroidApp
class App : Application() {
    @Inject lateinit var shizuku: ShizukuManager

    override fun onCreate() {
        super.onCreate()
        shizuku.start()
    }
}
