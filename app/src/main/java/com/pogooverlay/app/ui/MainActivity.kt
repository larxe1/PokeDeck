package com.pogooverlay.app.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.pogooverlay.app.BuildConfig
import com.pogooverlay.app.PoGoOverlayApp
import com.pogooverlay.app.core.data.OverlayStateHolder
import com.pogooverlay.app.core.pokebox.PendingPokeboxImport
import com.pogooverlay.app.core.pokebox.PokeboxImportMode
import com.pogooverlay.app.core.update.AppUpdateManager
import com.pogooverlay.app.overlay.OverlayService
import com.pogooverlay.app.ui.home.HomeScreen
import com.pogooverlay.app.ui.theme.PoGoOverlayTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    companion object {
        private const val PREFS_NAME = "pogo_overlay_prefs"
        private const val KEY_DEBUG_ANNOTATED_CAPTURE = "debug_annotated_capture"
        private const val EXTRA_DEBUG_AUTO_START_UPDATE = "debug_auto_start_update"
    }

    private val updateManager by lazy { AppUpdateManager.getInstance(this) }
    private var hasOverlayPermission by mutableStateOf(false)
    private var hasNotificationPermission by mutableStateOf(true)
    private var pendingPokeboxImport by mutableStateOf<PendingPokeboxImport?>(null)
    private var pokeboxBackupNotice by mutableStateOf<String?>(null)

    private val exportBackupLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            PoGoOverlayApp.instance.pokeboxRepository.exportToUri(uri)
                .onSuccess { count ->
                    pokeboxBackupNotice = "Saved backup ($count Pokémon)."
                }
                .onFailure { error ->
                    pokeboxBackupNotice = "Backup failed: ${error.message ?: "could not write file"}"
                }
        }
    }

    private val importBackupLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            PoGoOverlayApp.instance.pokeboxRepository.previewBackupFromUri(uri)
                .onSuccess { preview ->
                    pendingPokeboxImport = preview
                    pokeboxBackupNotice = null
                }
                .onFailure { error ->
                    pokeboxBackupNotice = "Could not read backup: ${error.message ?: "invalid file"}"
                }
        }
    }

    private val autoBackupLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val persisted = runCatching {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
            true
        }.getOrDefault(false)
        lifecycleScope.launch {
            PoGoOverlayApp.instance.pokeboxRepository.configureAutoBackup(uri, null)
                .onSuccess { count ->
                    pokeboxBackupNotice = if (persisted) {
                        "Auto-backup enabled ($count Pokémon saved)."
                    } else {
                        "Saved $count Pokémon. Selected app may not allow background updates; use Export Backup if sync pauses."
                    }
                }
                .onFailure { error ->
                    pokeboxBackupNotice = "Auto-backup setup failed: ${error.message ?: "could not write file"}"
                }
        }
    }

    private val overlayPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        hasOverlayPermission = Settings.canDrawOverlays(this)
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasNotificationPermission = granted
    }

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            OverlayService.start(this, result.resultCode, result.data)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        refreshPermissionFlags()

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        OverlayStateHolder.setDebugSaveAnnotatedCapture(
            prefs.getBoolean(KEY_DEBUG_ANNOTATED_CAPTURE, false)
        )

        val repository = PoGoOverlayApp.instance.repository
        val pokeboxRepository = PoGoOverlayApp.instance.pokeboxRepository
        repository.ensureLoaded()
        pokeboxRepository.ensureLoaded()
        val battles = PoGoOverlayApp.instance.battles
        lifecycleScope.launch {
            repository.refreshLiveRaids(force = false)
        }
        lifecycleScope.launch {
            battles.refreshIfStale()
        }
        maybeHandleDebugAutoUpdate(intent)

        setContent {
            PoGoOverlayTheme {
                val species by repository.species.collectAsStateWithLifecycle()
                val activeRaids by repository.activeRaids.collectAsStateWithLifecycle()
                val lastRefresh by repository.lastRaidsRefreshEpochMs.collectAsStateWithLifecycle()
                val isRefreshing by repository.isRefreshing.collectAsStateWithLifecycle()
                val lastError by repository.lastError.collectAsStateWithLifecycle()
                val savedPokemon by pokeboxRepository.savedPokemon.collectAsStateWithLifecycle()
                val movesById by pokeboxRepository.movesById.collectAsStateWithLifecycle()
                val pokeboxError by pokeboxRepository.lastError.collectAsStateWithLifecycle()
                val autoBackupState by pokeboxRepository.autoBackupState.collectAsStateWithLifecycle()
                val overlayState by OverlayStateHolder.state.collectAsStateWithLifecycle()
                val battleSources by PoGoOverlayApp.instance.battles.sources.collectAsStateWithLifecycle()
                val updateState by updateManager.state.collectAsStateWithLifecycle()
                val (currentVersionName, currentVersionCode) = remember { updateManager.getCurrentVersionInfo() }
                val matcher = remember(species) { repository.getMatcher() }

                HomeScreen(
                    species = species,
                    activeRaids = activeRaids,
                    lastRaidsRefreshEpochMs = lastRefresh,
                    isRefreshing = isRefreshing,
                    lastError = lastError,
                    savedPokemon = savedPokemon,
                    movesById = movesById,
                    pokeboxError = pokeboxError,
                    autoBackupState = autoBackupState,
                    pendingPokeboxImport = pendingPokeboxImport,
                    pokeboxBackupNotice = pokeboxBackupNotice,
                    overlayState = overlayState,
                    hasOverlayPermission = hasOverlayPermission,
                    hasNotificationPermission = hasNotificationPermission,
                    needsNotificationPermission = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
                    matcher = matcher,
                    currentVersionName = currentVersionName,
                    currentVersionCode = currentVersionCode,
                    updateState = updateState,
                    rocketLineupsRevision = battleSources.revision,
                    rocketLineupsDownloadedMs = battleSources.downloaded,
                    rocketMovesDownloadedMs = battleSources.movesDownloaded,
                    rocketFeedMessage = battleSources.message,
                    onRefreshRaids = {
                        lifecycleScope.launch {
                            repository.refreshLiveRaids(force = true)
                        }
                    },
                    onSavePokemon = { pokeboxRepository.savePokemon(it) },
                    onDeletePokemon = { pokeboxRepository.deletePokemon(it) },
                    onExportPokebox = {
                        exportBackupLauncher.launch(
                            com.pogooverlay.app.core.pokebox.PokeboxRepository.DEFAULT_BACKUP_FILENAME,
                        )
                    },
                    onRequestImportPokebox = {
                        importBackupLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                    },
                    onConfirmImportPokebox = { mode ->
                        val preview = pendingPokeboxImport ?: return@HomeScreen
                        pokeboxRepository.importPokemon(preview.pokemon, mode)
                            .onSuccess { result ->
                                pokeboxBackupNotice = if (mode == PokeboxImportMode.REPLACE) {
                                    "Restored ${result.totalAfter} Pokémon (replaced box)."
                                } else {
                                    "Imported ${preview.pokemon.size} Pokémon (${result.addedCount} added, ${result.updatedCount} updated)."
                                }
                            }
                            .onFailure { error ->
                                pokeboxBackupNotice = "Restore failed: ${error.message ?: "write error"}"
                            }
                        pendingPokeboxImport = null
                    },
                    onDismissPendingImport = { pendingPokeboxImport = null },
                    onConfigureAutoBackup = {
                        autoBackupLauncher.launch(
                            com.pogooverlay.app.core.pokebox.PokeboxRepository.DEFAULT_BACKUP_FILENAME,
                        )
                    },
                    onSyncAutoBackupNow = {
                        lifecycleScope.launch {
                            pokeboxRepository.syncAutoBackupNow()
                                .onSuccess { count ->
                                    pokeboxBackupNotice = "Synced auto-backup ($count Pokémon)."
                                }
                                .onFailure { error ->
                                    pokeboxBackupNotice = "Sync failed: ${error.message ?: "could not write file"}"
                                }
                        }
                    },
                    onDisableAutoBackup = {
                        val oldUri = pokeboxRepository.disableAutoBackup()
                        if (!oldUri.isNullOrBlank()) {
                            runCatching {
                                contentResolver.releasePersistableUriPermission(
                                    Uri.parse(oldUri),
                                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                                )
                            }
                        }
                        pokeboxBackupNotice = "Auto-backup turned off. Local Pokébox is untouched."
                    },
                    onDismissBackupNotice = { pokeboxBackupNotice = null },
                    onRequestOverlayPermission = ::launchOverlayPermissionSettings,
                    onRequestNotificationPermission = ::requestNotificationPermissionIfNeeded,
                    onToggleDebugAnnotatedCapture = { enabled ->
                        prefs.edit().putBoolean(KEY_DEBUG_ANNOTATED_CAPTURE, enabled).apply()
                        OverlayStateHolder.setDebugSaveAnnotatedCapture(enabled)
                    },
                    onCheckForUpdate = { updateManager.checkForUpdate() },
                    onStartUpdate = { updateManager.startUpdate(it) },
                    onCancelUpdateDownload = { updateManager.cancelDownload() },
                    onRetryCachedInstall = { updateManager.retryCachedInstall() },
                    onConfirmPendingInstall = { updateManager.confirmPendingInstall() },
                    onOpenFallbackInstaller = { updateManager.openFileProviderFallback() },
                    onActivateOverlay = ::activateOverlayWithCapture,
                    onStartManualOnly = ::startManualOnlyOverlay,
                    onStopOverlay = { OverlayService.stop(this) },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        maybeHandleDebugAutoUpdate(intent)
    }

    private fun maybeHandleDebugAutoUpdate(intent: Intent?) {
        if (BuildConfig.DEBUG && intent?.getBooleanExtra(EXTRA_DEBUG_AUTO_START_UPDATE, false) == true) {
            updateManager.checkForUpdate(autoStartDownload = true)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionFlags()
    }

    private fun refreshPermissionFlags() {
        hasOverlayPermission = Settings.canDrawOverlays(this)
        hasNotificationPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun launchOverlayPermissionSettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName"),
        )
        overlayPermissionLauncher.launch(intent)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun activateOverlayWithCapture() {
        if (!Settings.canDrawOverlays(this)) {
            launchOverlayPermissionSettings()
            return
        }
        val projectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjectionLauncher.launch(projectionManager.createScreenCaptureIntent())
    }

    private fun startManualOnlyOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            launchOverlayPermissionSettings()
            return
        }
        OverlayService.start(this, null, null)
    }
}
