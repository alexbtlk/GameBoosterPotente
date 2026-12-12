package com.example.gameboost.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.gameboost.domain.model.BuiltInProfiles
import com.example.gameboost.domain.model.GameBinding
import com.example.gameboost.domain.model.Profile
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

interface ProfileRepository {
    suspend fun get(id: String): Profile?
    fun all(): List<Profile>
}

interface BindingRepository {
    fun observe(): Flow<List<GameBinding>>
    suspend fun find(pkg: String): GameBinding?
    suspend fun all(): List<GameBinding>
    suspend fun upsert(b: GameBinding)
    suspend fun remove(pkg: String)
}

@Singleton
class BuiltInProfileRepository @Inject constructor() : ProfileRepository {
    override suspend fun get(id: String) = BuiltInProfiles.all.firstOrNull { it.id == id }
    override fun all() = BuiltInProfiles.all
}

private val Context.bindingsStore by preferencesDataStore("bindings")

@Singleton
class DataStoreBindingRepository @Inject constructor(
    @ApplicationContext private val ctx: Context,
) : BindingRepository {
    private val key = stringPreferencesKey("bindings_json")
    private val json = Json { ignoreUnknownKeys = true }

    override fun observe(): Flow<List<GameBinding>> = ctx.bindingsStore.data.map { p ->
        p[key]?.let { runCatching { json.decodeFromString<List<GameBinding>>(it) }.getOrNull() }.orEmpty()
    }

    override suspend fun all() = observe().first()
    override suspend fun find(pkg: String) = all().firstOrNull { it.packageName == pkg }

    override suspend fun upsert(b: GameBinding) = save(all().filter { it.packageName != b.packageName } + b)
    override suspend fun remove(pkg: String) = save(all().filter { it.packageName != pkg })

    private suspend fun save(list: List<GameBinding>) {
        ctx.bindingsStore.edit { it[key] = json.encodeToString(list) }
    }
}
