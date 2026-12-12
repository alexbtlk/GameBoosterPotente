package com.example.gameboost.data

import android.content.Context
import android.util.AtomicFile
import com.example.gameboost.domain.model.Journal
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

sealed interface JournalRead {
    data object None : JournalRead
    data class Ok(val journal: Journal) : JournalRead
    data object Corrupt : JournalRead
}

interface JournalStore {
    suspend fun read(): JournalRead
    suspend fun write(j: Journal)
    suspend fun clear()
}

@Singleton
class FileJournalStore @Inject constructor(@ApplicationContext ctx: Context) : JournalStore {
    private val file = AtomicFile(File(ctx.filesDir, JOURNAL_FILE))
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    override suspend fun read(): JournalRead = withContext(Dispatchers.IO) {
        if (!file.baseFile.exists()) JournalRead.None
        else runCatching { JournalRead.Ok(json.decodeFromString<Journal>(file.readFully().decodeToString())) }
            .getOrDefault(JournalRead.Corrupt)
    }

    override suspend fun write(j: Journal) = withContext(Dispatchers.IO) {
        val out = file.startWrite()
        try {
            out.write(json.encodeToString(j).encodeToByteArray())
            file.finishWrite(out)            // fsync + rename atómico
        } catch (e: IOException) {
            file.failWrite(out); throw e
        }
    }

    override suspend fun clear() = withContext(Dispatchers.IO) { file.delete() }

    companion object { const val JOURNAL_FILE = "journal.json" }
}
