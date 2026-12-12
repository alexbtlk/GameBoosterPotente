package com.example.gameboost.di

import com.example.gameboost.core.guard.SettingsCatalog
import com.example.gameboost.core.shell.ShellExecutor
import com.example.gameboost.core.shell.ShizukuShellExecutor
import com.example.gameboost.core.shizuku.PrivilegeGate
import com.example.gameboost.core.shizuku.ShizukuManager
import com.example.gameboost.data.BindingRepository
import com.example.gameboost.data.BuiltInProfileRepository
import com.example.gameboost.data.DataStoreBindingRepository
import com.example.gameboost.data.FileJournalStore
import com.example.gameboost.data.JournalStore
import com.example.gameboost.data.ProfileRepository
import com.example.gameboost.domain.engine.ForegroundDetector
import com.example.gameboost.domain.engine.ShellForegroundDetector
import com.example.gameboost.domain.model.Risk
import com.example.gameboost.domain.tweak.GameModeTweak
import com.example.gameboost.domain.tweak.SettingTweak
import com.example.gameboost.domain.tweak.Tweak
import com.example.gameboost.domain.tweak.TrimBackgroundTweak
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import javax.inject.Qualifier
import javax.inject.Singleton

@Qualifier annotation class ApplicationScope

@Module
@InstallIn(SingletonComponent::class)
abstract class BindingsModule {
    @Binds abstract fun shell(impl: ShizukuShellExecutor): ShellExecutor
    @Binds abstract fun gate(impl: ShizukuManager): PrivilegeGate
    @Binds abstract fun journal(impl: FileJournalStore): JournalStore
    @Binds abstract fun detector(impl: ShellForegroundDetector): ForegroundDetector
    @Binds abstract fun profiles(impl: BuiltInProfileRepository): ProfileRepository
    @Binds abstract fun bindings(impl: DataStoreBindingRepository): BindingRepository
}

@Module
@InstallIn(SingletonComponent::class)
object ScopeModule {
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Provides @Singleton @ApplicationScope
    fun appScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1)) // serializa estado del orquestador
}

@Module
@InstallIn(SingletonComponent::class)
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
