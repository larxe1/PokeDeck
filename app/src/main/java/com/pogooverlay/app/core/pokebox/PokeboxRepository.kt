package com.pogooverlay.app.core.pokebox

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.util.AtomicFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

@Serializable
data class PokeboxBackupEnvelope(
    val schemaVersion: Int = 1,
    val exportedAtEpochMs: Long,
    val count: Int,
    val pokemon: List<SavedPokemon>,
)

enum class PokeboxImportMode {
    MERGE,
    REPLACE,
}

data class PokeboxImportResult(
    val totalAfter: Int,
    val addedCount: Int,
    val updatedCount: Int,
    val mode: PokeboxImportMode,
)

data class PendingPokeboxImport(
    val fileName: String,
    val pokemon: List<SavedPokemon>,
)

data class PokeboxAutoBackupState(
    val uriString: String? = null,
    val displayName: String? = null,
    val lastSyncedEpochMs: Long? = null,
    val lastError: String? = null,
    val isSyncing: Boolean = false,
) {
    val isEnabled: Boolean get() = !uriString.isNullOrBlank()
}

class PokeboxRepository(
    private val context: Context
) {
    private val appContext = context.applicationContext
    private val backupPrefs by lazy {
        appContext.getSharedPreferences(BACKUP_PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    private val loaded = AtomicBoolean(false)
    private val loadCorrupted = AtomicBoolean(false)
    private val backupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val autoBackupMutex = Mutex()

    private val _movesById = MutableStateFlow<Map<String, MoveData>>(emptyMap())
    val movesById: StateFlow<Map<String, MoveData>> = _movesById.asStateFlow()

    private val _savedPokemon = MutableStateFlow<List<SavedPokemon>>(emptyList())
    val savedPokemon: StateFlow<List<SavedPokemon>> = _savedPokemon.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _autoBackupState = MutableStateFlow(PokeboxAutoBackupState())
    val autoBackupState: StateFlow<PokeboxAutoBackupState> = _autoBackupState.asStateFlow()

    init {
        loadAutoBackupPrefs()
    }

    fun ensureLoaded() {
        if (!loaded.compareAndSet(false, true)) return

        loadAutoBackupPrefs()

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

    fun exportBackupBytes(): ByteArray {
        ensureLoaded()
        return encodeBackupJson(_savedPokemon.value).encodeToByteArray()
    }

    suspend fun exportToUri(uri: Uri): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            ensureLoaded()
            val snapshot = _savedPokemon.value
            val bytes = encodeBackupJson(snapshot).encodeToByteArray()
            writeBytesToUri(uri, bytes)
            snapshot.size
        }
    }

    suspend fun previewBackupFromUri(uri: Uri): Result<PendingPokeboxImport> = withContext(Dispatchers.IO) {
        runCatching {
            val bytes = readBytesFromUriBounded(uri, MAX_BACKUP_BYTES)
            val text = bytes.decodeToString()
            val decoded = decodeBackupJson(text).getOrThrow()
            val fileName = queryDisplayName(uri) ?: DEFAULT_BACKUP_FILENAME
            PendingPokeboxImport(fileName = fileName, pokemon = decoded)
        }
    }

    @Synchronized
    fun importPokemon(
        incoming: List<SavedPokemon>,
        mode: PokeboxImportMode = PokeboxImportMode.MERGE,
    ): Result<PokeboxImportResult> {
        ensureLoaded()
        val (merged, result) = mergePokemonLists(_savedPokemon.value, incoming, mode)
        val wasCorrupted = loadCorrupted.get()
        if (wasCorrupted) {
            loadCorrupted.set(false)
        }
        return if (persist(merged, triggerAutoBackup = true)) {
            _savedPokemon.value = merged
            Result.success(result)
        } else {
            if (wasCorrupted) {
                loadCorrupted.set(true)
            }
            Result.failure(IOException(_lastError.value ?: "Failed to save imported Pokébox."))
        }
    }

    suspend fun configureAutoBackup(uri: Uri, displayName: String? = null): Result<Int> =
        withContext(Dispatchers.IO) {
            ensureLoaded()
            val resolvedName = queryDisplayName(uri)
                ?: displayName?.takeIf { it.isNotBlank() }
                ?: DEFAULT_BACKUP_FILENAME
            val uriStr = uri.toString()
            backupPrefs.edit()
                .putString(KEY_AUTO_BACKUP_URI, uriStr)
                .putString(KEY_AUTO_BACKUP_NAME, resolvedName)
                .remove(KEY_AUTO_BACKUP_LAST_SYNC_MS)
                .apply()
            _autoBackupState.value = PokeboxAutoBackupState(
                uriString = uriStr,
                displayName = resolvedName,
                lastSyncedEpochMs = null,
                lastError = null,
                isSyncing = true,
            )
            syncAutoBackupInternal(uriStr, _savedPokemon.value)
        }

    suspend fun syncAutoBackupNow(): Result<Int> = withContext(Dispatchers.IO) {
        ensureLoaded()
        val uriStr = _autoBackupState.value.uriString
            ?: return@withContext Result.failure(IllegalStateException("Auto-backup is not configured."))
        syncAutoBackupInternal(uriStr, _savedPokemon.value)
    }

    fun disableAutoBackup(): String? {
        val oldUri = _autoBackupState.value.uriString
            ?: backupPrefs.getString(KEY_AUTO_BACKUP_URI, null)
        backupPrefs.edit()
            .remove(KEY_AUTO_BACKUP_URI)
            .remove(KEY_AUTO_BACKUP_NAME)
            .remove(KEY_AUTO_BACKUP_LAST_SYNC_MS)
            .apply()
        _autoBackupState.value = PokeboxAutoBackupState()
        return oldUri
    }

    private fun loadAutoBackupPrefs() {
        runCatching {
            val uriStr = backupPrefs.getString(KEY_AUTO_BACKUP_URI, null)?.takeIf { it.isNotBlank() }
            val name = backupPrefs.getString(KEY_AUTO_BACKUP_NAME, null)?.takeIf { it.isNotBlank() }
            val lastSync = backupPrefs.getLong(KEY_AUTO_BACKUP_LAST_SYNC_MS, 0L).takeIf { it > 0L }
            _autoBackupState.value = PokeboxAutoBackupState(
                uriString = uriStr,
                displayName = name,
                lastSyncedEpochMs = lastSync,
                lastError = null,
                isSyncing = false,
            )
        }
    }

    private fun scheduleAutoBackup(snapshot: List<SavedPokemon>) {
        val uriStr = _autoBackupState.value.uriString ?: return
        backupScope.launch {
            syncAutoBackupInternal(uriStr, snapshot)
        }
    }

    private suspend fun syncAutoBackupInternal(
        uriStr: String,
        snapshot: List<SavedPokemon>,
    ): Result<Int> = autoBackupMutex.withLock {
        if (_autoBackupState.value.uriString != uriStr) {
            return Result.failure(IllegalStateException("Auto-backup destination changed."))
        }
        _autoBackupState.value = _autoBackupState.value.copy(isSyncing = true, lastError = null)
        runCatching {
            val uri = Uri.parse(uriStr)
            val bytes = encodeBackupJson(snapshot).encodeToByteArray()
            writeBytesToUri(uri, bytes)
            val now = System.currentTimeMillis()
            backupPrefs.edit().putLong(KEY_AUTO_BACKUP_LAST_SYNC_MS, now).apply()
            if (_autoBackupState.value.uriString == uriStr) {
                _autoBackupState.value = _autoBackupState.value.copy(
                    lastSyncedEpochMs = now,
                    lastError = null,
                    isSyncing = false,
                )
            }
            snapshot.size
        }.onFailure { error ->
            if (_autoBackupState.value.uriString == uriStr) {
                _autoBackupState.value = _autoBackupState.value.copy(
                    lastError = error.message ?: "Could not update backup file",
                    isSyncing = false,
                )
            }
        }
    }

    private fun writeBytesToUri(uri: Uri, bytes: ByteArray) {
        val resolver = appContext.contentResolver
        // Try "wt" first to truncate cleanly; fall back to "w" for providers like Google Drive that reject "wt".
        val stream = runCatching { resolver.openOutputStream(uri, "wt") }.getOrNull()
            ?: runCatching { resolver.openOutputStream(uri, "w") }.getOrNull()
            ?: resolver.openOutputStream(uri)
            ?: throw IOException("Could not open backup file for writing.")
        stream.use { out ->
            out.write(bytes)
            out.flush()
        }
    }

    private fun readBytesFromUriBounded(uri: Uri, maxBytes: Int): ByteArray {
        val input = appContext.contentResolver.openInputStream(uri)
            ?: throw IOException("Could not open backup file for reading.")
        return input.use { stream ->
            val buf = ByteArray(8192)
            val out = ByteArrayOutputStream()
            while (true) {
                val read = stream.read(buf)
                if (read < 0) break
                if (out.size() + read > maxBytes) {
                    throw IOException("Backup file is too large (limit ${maxBytes / (1024 * 1024)} MB).")
                }
                out.write(buf, 0, read)
            }
            out.toByteArray()
        }
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx)?.takeIf { it.isNotBlank() } else null
                } else {
                    null
                }
            }
    }.getOrNull()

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

    private fun persist(list: List<SavedPokemon>, triggerAutoBackup: Boolean = true): Boolean {
        if (loadCorrupted.get()) {
            _lastError.value = "Cannot overwrite unreadable $POKEBOX_FILENAME. Repair or clear app data first."
            return false
        }
        val ok = runCatching {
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
        if (ok && triggerAutoBackup) {
            scheduleAutoBackup(list)
        }
        return ok
    }

    companion object {
        private const val MOVES_DB_ASSET = "moves_db.json"
        private const val POKEBOX_FILENAME = "pokebox.json"
        private const val POKEBOX_BACKUP_FILENAME = "pokebox_backup.json"
        private const val BACKUP_PREFS_NAME = "pokebox_backup_prefs"
        private const val KEY_AUTO_BACKUP_URI = "auto_backup_uri"
        private const val KEY_AUTO_BACKUP_NAME = "auto_backup_name"
        private const val KEY_AUTO_BACKUP_LAST_SYNC_MS = "auto_backup_last_sync_ms"

        const val DEFAULT_BACKUP_FILENAME = "pokedeck-pokebox-backup.json"
        internal const val MAX_BACKUP_BYTES = 5 * 1024 * 1024

        private val backupEncodeJson = Json {
            prettyPrint = true
            encodeDefaults = true
        }

        private val backupDecodeJson = Json {
            ignoreUnknownKeys = true
            isLenient = true
            coerceInputValues = true
        }

        internal fun encodeBackupJson(
            list: List<SavedPokemon>,
            exportedAtEpochMs: Long = System.currentTimeMillis(),
        ): String {
            val envelope = PokeboxBackupEnvelope(
                schemaVersion = 1,
                exportedAtEpochMs = exportedAtEpochMs,
                count = list.size,
                pokemon = list,
            )
            return backupEncodeJson.encodeToString(envelope) + "\n"
        }

        internal fun decodeBackupJson(raw: String): Result<List<SavedPokemon>> = runCatching {
            val byteLength = raw.encodeToByteArray().size
            require(byteLength <= MAX_BACKUP_BYTES) {
                "Backup file exceeds ${MAX_BACKUP_BYTES / (1024 * 1024)} MB limit."
            }
            val trimmed = raw.trim()
            require(trimmed.isNotEmpty()) { "Backup file is empty." }
            require(!trimmed.startsWith("<")) { "Selected file is HTML, not a JSON backup." }

            val decoded = when {
                trimmed.startsWith("{") -> {
                    backupDecodeJson.decodeFromString<PokeboxBackupEnvelope>(trimmed).pokemon
                }
                trimmed.startsWith("[") -> {
                    backupDecodeJson.decodeFromString<List<SavedPokemon>>(trimmed)
                }
                else -> throw IllegalArgumentException("Backup file is not valid PokeDeck JSON.")
            }

            decoded.map { entry ->
                require(entry.speciesId.isNotBlank()) { "Backup contains an entry with a missing species ID." }
                require(entry.cp > 0) { "Backup contains an entry (${entry.speciesId}) with invalid CP." }
                if (entry.id.isBlank()) entry.copy(id = UUID.randomUUID().toString()) else entry
            }
        }

        private fun fingerprint(p: SavedPokemon): String = listOf(
            p.speciesId,
            p.cp,
            p.ivAtk,
            p.ivDef,
            p.ivSta,
            p.fastMoveId.orEmpty(),
            p.chargedMove1Id.orEmpty(),
            p.chargedMove2Id.orEmpty(),
            p.isShadow,
            p.isPurified,
            p.isLucky,
        ).joinToString("|")

        internal fun mergePokemonLists(
            existing: List<SavedPokemon>,
            incoming: List<SavedPokemon>,
            mode: PokeboxImportMode,
        ): Pair<List<SavedPokemon>, PokeboxImportResult> {
            if (mode == PokeboxImportMode.REPLACE) {
                val deduped = linkedMapOf<String, SavedPokemon>()
                for (entry in incoming) {
                    deduped[entry.id] = entry
                }
                val sorted = deduped.values.sortedByDescending { it.cp }
                return sorted to PokeboxImportResult(
                    totalAfter = sorted.size,
                    addedCount = sorted.size,
                    updatedCount = 0,
                    mode = PokeboxImportMode.REPLACE,
                )
            }

            val merged = existing.toMutableList()
            var added = 0
            var updated = 0

            for (entry in incoming) {
                val byIdIdx = merged.indexOfFirst { it.id == entry.id }
                val matchIdx = if (byIdIdx >= 0) {
                    byIdIdx
                } else {
                    val fp = fingerprint(entry)
                    merged.indexOfFirst { fingerprint(it) == fp }
                }

                if (matchIdx >= 0) {
                    val current = merged[matchIdx]
                    val candidate = if (byIdIdx >= 0) entry else entry.copy(id = current.id)
                    if (candidate != current) {
                        merged[matchIdx] = candidate
                        updated++
                    }
                } else {
                    merged.add(entry)
                    added++
                }
            }

            val sorted = merged.sortedByDescending { it.cp }
            return sorted to PokeboxImportResult(
                totalAfter = sorted.size,
                addedCount = added,
                updatedCount = updated,
                mode = PokeboxImportMode.MERGE,
            )
        }
    }
}
