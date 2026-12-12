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
            TweakConfig("refresh_min", mapOf("value" to "120")),   // verificar en HyperOS 3
            TweakConfig("refresh_peak", mapOf("value" to "120")),
            TweakConfig("dnd_zen", mapOf("value" to "1")),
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
            TweakConfig("battery_saver", mapOf("value" to "1")),
        ) + anims("0.5"),
    )

    val all = listOf(competitive, balanced, battery)
}
