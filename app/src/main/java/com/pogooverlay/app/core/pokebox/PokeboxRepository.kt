package com.pogooverlay.app.core.pokebox

import android.content.Context
import androidx.core.util.AtomicFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class PokeboxRepository(
    private val context: Context
) {
    private val appContext = context.applicationContext

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    private val loaded = AtomicBoolean(false)
    private val loadCorrupted = AtomicBoolean(false)

    private val _movesById = MutableStateFlow<Map<String, MoveData>>(emptyMap())
    val movesById: StateFlow<Map<String, MoveData>> = _movesById.asStateFlow()

    private val _savedPokemon = MutableStateFlow<List<SavedPokemon>>(emptyList())
    val savedPokemon: StateFlow<List<SavedPokemon>> = _savedPokemon.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    fun ensureLoaded() {
        if (!loaded.compareAndSet(false, true)) return

        runCatching {
            val movesText = appContext.assets.open(MOVES_DB_ASSET).bufferedReader().use { it.readText() }
            val movesList = json.decodeFromString<List<MoveData>>(movesText)
            _movesById.value = movesList.associateBy { it.moveId }
        }.onFailure { e ->
            _lastError.value = "Failed to load moves database: ${e.message ?: "unknown error"}"
        }

        val boxFile = File(appContext.filesDir, POKEBOX_FILENAME)
        val internalAtomicBak = File(appContext.filesDir, "$POKEBOX_FILENAME.bak")
        val backupFile = File(appContext.filesDir, POKEBOX_BACKUP_FILENAME)

        val hasPrimary = (boxFile.exists() && boxFile.length() > 0L) || internalAtomicBak.exists()
        if (hasPrimary) {
            val primaryResult = readPokeboxFile(boxFile)
            if (primaryResult.isSuccess) {
                _savedPokemon.value = primaryResult.getOrThrow().sortedByDescending { it.cp }
                loadCorrupted.set(false)
                return
            }

            val primaryError = primaryResult.exceptionOrNull()
            if (backupFile.exists() && backupFile.length() > 0L) {
                val backupResult = readPokeboxFile(backupFile)
                if (backupResult.isSuccess) {
                    val restored = backupResult.getOrThrow().sortedByDescending { it.cp }
                    _savedPokemon.value = restored
                    loadCorrupted.set(false)
                    runCatching { writeAtomic(boxFile, json.encodeToString(restored).encodeToByteArray()) }
                    _lastError.value = "Pokébox file was corrupted; restored from backup."
                    return
                }
            }

            loadCorrupted.set(true)
            _lastError.value = "Saved Pokébox file could not be read (${primaryError?.message ?: "corrupt data"}). Existing file was kept intact."
        } else if (backupFile.exists() && backupFile.length() > 0L) {
            val backupResult = readPokeboxFile(backupFile)
            if (backupResult.isSuccess) {
                val restored = backupResult.getOrThrow().sortedByDescending { it.cp }
                _savedPokemon.value = restored
                loadCorrupted.set(false)
                runCatching { writeAtomic(boxFile, json.encodeToString(restored).encodeToByteArray()) }
                _lastError.value = "Pokébox file was missing; restored from backup."
            } else {
                loadCorrupted.set(true)
                _lastError.value = "Saved Pokébox backup could not be read. Existing files were kept intact."
            }
        }
    }

    @Synchronized
    fun savePokemon(pokemon: SavedPokemon) {
        ensureLoaded()
        val updated = (_savedPokemon.value.filterNot { it.id == pokemon.id } + pokemon)
            .sortedByDescending { it.cp }
        if (persist(updated)) {
            _savedPokemon.value = updated
        }
    }

    @Synchronized
    fun deletePokemon(id: String) {
        ensureLoaded()
        val updated = _savedPokemon.value.filterNot { it.id == id }
        if (persist(updated)) {
            _savedPokemon.value = updated
        }
    }

    private fun readPokeboxFile(file: File): Result<List<SavedPokemon>> = runCatching {
        val raw = AtomicFile(file).readFully().decodeToString()
        json.decodeFromString<List<SavedPokemon>>(raw)
    }

    private fun writeAtomic(file: File, bytes: ByteArray) {
        val atomicFile = AtomicFile(file)
        val output = atomicFile.startWrite()
        try {
            output.write(bytes)
            atomicFile.finishWrite(output)
        } catch (error: Exception) {
            atomicFile.failWrite(output)
            throw error
        }
    }

    private fun persist(list: List<SavedPokemon>): Boolean {
        if (loadCorrupted.get()) {
            _lastError.value = "Cannot overwrite unreadable $POKEBOX_FILENAME. Repair or clear app data first."
            return false
        }
        return runCatching {
            val bytes = json.encodeToString(list).encodeToByteArray()
            val boxFile = File(appContext.filesDir, POKEBOX_FILENAME)
            val backupFile = File(appContext.filesDir, POKEBOX_BACKUP_FILENAME)
            writeAtomic(boxFile, bytes)
            // Separate filename avoids colliding with AtomicFile's internal ".bak" temp file.
            runCatching { writeAtomic(backupFile, bytes) }
            _lastError.value = null
            true
        }.getOrElse { error ->
            _lastError.value = "Failed to save Pokébox: ${error.message ?: "write error"}"
            false
        }
    }

    companion object {
        private const val MOVES_DB_ASSET = "moves_db.json"
        private const val POKEBOX_FILENAME = "pokebox.json"
        private const val POKEBOX_BACKUP_FILENAME = "pokebox_backup.json"
    }
}
