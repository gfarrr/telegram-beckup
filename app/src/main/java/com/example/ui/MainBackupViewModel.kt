package com.example.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.ServiceLocator
import com.example.backup.ActiveTransferProgress
import com.example.backup.CatalogImportSummary
import com.example.backup.DeleteCollectionMode
import com.example.backup.EnqueueOutcome
import com.example.backup.MediaPermissionState
import com.example.backup.OldFilesScanPreview
import com.example.data.db.ActivityLogEntity
import com.example.data.db.BackupItemEntity
import java.io.File
import com.example.data.db.BackupPartEntity
import com.example.data.db.CollectionBackupBadgeState
import com.example.data.db.MonitoredFolderEntity
import com.example.data.db.TransferCanonicalStatus
import com.example.data.db.canonicalTransferStatus
import com.example.data.db.collectionBadgeState
import com.example.data.prefs.AutoClearCacheInterval
import com.example.data.prefs.BackupSettingsState
import com.example.data.prefs.NetworkPolicyMode
import com.example.data.prefs.UploadSpeedMode
import com.example.network.ActiveNetworkSnapshot
import com.example.network.PairingStepResult
import com.example.network.TelegramBotIdentity
import com.example.security.BotConfigStatus
import com.example.security.SecureTokenStore
import com.example.security.VerifiedBotConfig
import com.example.worker.BackupForegroundService
import com.example.worker.BackupSyncWorker
import android.provider.MediaStore
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

enum class CollectionTab(val label: String) {
    ALL("Semua"),
    PHOTO("Foto"),
    VIDEO("Vidio"),
    FILE("File"),
    MUSIC("Musik")
}

enum class SortOption(val label: String) {
    NEWEST("Terbaru → Terlama"),
    OLDEST("Terlama → Terbaru"),
    SIZE_DESC("Ukuran Terbesar"),
    SIZE_ASC("Ukuran Terkecil"),
    NAME_ASC("Nama (A - Z)")
}

@Immutable
data class BotConnectionSummary(
    val config: VerifiedBotConfig?,
    val status: BotConfigStatus,
    val statusBadge: String, // BELUM DIKONFIGURASI | BELUM DIVERIFIKASI | BERHASIL | GAGAL
    val isHealthy: Boolean,
    val ownerIdentityPaired: Boolean,
    val detailNote: String
)

@Immutable
data class BotFormInputState(
    val tokenInput: String = "",
    val targetChatIdInput: String = "",
    val isBusy: Boolean = false,
    val status: BotConfigStatus = BotConfigStatus.BELUM_DIKONFIGURASI,
    val statusFeedback: String = "",
    val errorFeedback: String? = null,
    val validatedBotUsername: String? = null,
    val ownerIdentityPaired: Boolean = false
)

data class PairingDialogUiState(
    val isOpen: Boolean = false,
    val isForBackupBot: Boolean = true,
    val rawTokenInput: String = "",
    val rawTargetChatIdInput: String = "",
    val isBusy: Boolean = false,
    val validatedIdentity: TelegramBotIdentity? = null,
    val verificationPin: String = "",
    val statusMessage: String = "",
    val errorMessage: String? = null,
    val webhookConflictUrl: String? = null,
    val isListeningForStart: Boolean = false
)

data class DuplicateConfirmDialogState(
    val existingItem: BackupItemEntity,
    val candidateUri: Uri,
    val candidateName: String,
    val candidateSize: Long,
    val candidateSha256: String
)

data class InAppMediaPreviewState(
    val item: BackupItemEntity,
    val mediaUri: Uri? = null,
    val isVideo: Boolean = false,
    val isAudio: Boolean = false,
    val audioTitle: String? = null,
    val audioArtist: String? = null,
    val audioAlbum: String? = null,
    val audioLyrics: String? = null,
    val audioDurationMs: Long? = null,
    val coverFile: File? = null,
    val coverPalette: com.example.media.CoverThemePalette? = null,
    val mimeType: String = "",
    val isLoading: Boolean = false,
    val isBuffering: Boolean = false,
    val bufferedBytes: Long = 0L,
    val bufferedFraction: Float = 1f,
    val bufferedDurationSeconds: Int = 0,
    val requiredBufferSeconds: Int = 0,
    val isStreamedFromTelegram: Boolean = false,
    val errorMessage: String? = null,
    val loadedSnapshotFraction: Float = 1f,
    val snapshotVersion: Int = 0,
    val isCompleted: Boolean = true
)

class MainBackupViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val locator = ServiceLocator.getInstance(appContext)

    private fun <T> observeDaoOnIo(
        block: (com.example.data.db.BackupDao) -> kotlinx.coroutines.flow.Flow<T>
    ): kotlinx.coroutines.flow.Flow<T> = flow {
        val dao = withContext(kotlinx.coroutines.Dispatchers.IO) { locator.dao }
        emitAll(block(dao))
    }.flowOn(kotlinx.coroutines.Dispatchers.IO)

    val settingsState: StateFlow<BackupSettingsState> = flow {
        val prefs = withContext(kotlinx.coroutines.Dispatchers.IO) { locator.preferences }
        emitAll(prefs.settingsFlow)
    }
        .flowOn(kotlinx.coroutines.Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.Eagerly, BackupSettingsState())

    val completedCount: StateFlow<Int> = observeDaoOnIo { it.observeCompletedCount() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(30_000L), 0)

    val totalBackedUpBytes: StateFlow<Long> = observeDaoOnIo { it.observeTotalBackedUpBytes() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(30_000L), 0L)

    val queuedCount: StateFlow<Int> = observeDaoOnIo { it.observeQueuedCount() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(30_000L), 0)

    val activeCount: StateFlow<Int> = observeDaoOnIo { it.observeActiveCount() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(30_000L), 0)

    val lastSuccessfulBackupTime: StateFlow<Long?> = observeDaoOnIo { it.observeLastSuccessfulBackupTime() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(30_000L), null)

    val activeTransferProgress: StateFlow<ActiveTransferProgress?> = flow {
        val orch = withContext(kotlinx.coroutines.Dispatchers.IO) { locator.orchestrator }
        emitAll(orch.activeTransferFlow)
    }
        .flowOn(kotlinx.coroutines.Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(30_000L), null)

    val activeTransfersMap: StateFlow<Map<String, ActiveTransferProgress>> = flow {
        val orch = withContext(kotlinx.coroutines.Dispatchers.IO) { locator.orchestrator }
        emitAll(orch.activeTransfersMapFlow)
    }
        .flowOn(kotlinx.coroutines.Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    val monitoredFolders: StateFlow<List<MonitoredFolderEntity>> = observeDaoOnIo { it.observeMonitoredFolders() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val recentLogs: StateFlow<List<ActivityLogEntity>> = observeDaoOnIo { it.observeRecentLogs() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val allItems: StateFlow<List<BackupItemEntity>> = observeDaoOnIo { it.observeAllItems() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val activityTransferItems: StateFlow<List<BackupItemEntity>> = combine(
        allItems,
        activeTransfersMap,
        settingsState
    ) { items, activeMap, settings ->
        filterItemsForTransferActivity(
            items = items,
            activeTransferIds = activeMap.keys,
            clearedBeforeMillis = settings.activityHistoryClearedAtMillis,
            dismissedItemKeys = settings.dismissedActivityItemKeys
        )
    }
        .flowOn(kotlinx.coroutines.Dispatchers.Default)
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    // Semua file media/dokumen di perangkat lokal (walau belum di-backup)
    private val _deviceMediaCandidates = MutableStateFlow<List<com.example.backup.MediaCandidateSummary>>(emptyList())
    val deviceMediaCandidates: StateFlow<List<com.example.backup.MediaCandidateSummary>> = _deviceMediaCandidates.asStateFlow()

    // Daftar ID item database yang file aslinya sudah tidak ada di perangkat lokal ("Hanya di Cloud")
    private val _missingLocalItemIds = MutableStateFlow<Set<String>>(emptySet())
    val missingLocalItemIds: StateFlow<Set<String>> = _missingLocalItemIds.asStateFlow()

    private val verifiedMissingLocalUris = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val verifiedPresentLocalUris = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val collectionSyncPrefs by lazy {
        appContext.getSharedPreferences("collection_sync_cache", android.content.Context.MODE_PRIVATE)
    }

    private fun loadPersistedMissingLocalItemIds(): Set<String> {
        return runCatching {
            collectionSyncPrefs.getStringSet("missing_local_item_ids", emptySet())?.toSet() ?: emptySet()
        }.getOrDefault(emptySet())
    }

    private fun persistMissingLocalItemIds(ids: Set<String>) {
        runCatching {
            collectionSyncPrefs.edit()
                .putStringSet("missing_local_item_ids", HashSet(ids))
                .apply()
        }
    }

    @Volatile
    private var lastGalleryRefreshAtMs: Long = 0L

    @Volatile
    private var lastGalleryScanStartedAtMs: Long = 0L

    @Volatile
    private var lastMissingVerifyCompletedAtMs: Long = 0L

    @Volatile
    private var hasEmittedInitialCatalog = false

    @Volatile
    private var hasCompletedInitialMissingScan = false

    // Collection filters & search
    private val _selectedCollectionTab = MutableStateFlow(CollectionTab.ALL)
    val selectedCollectionTab: StateFlow<CollectionTab> = _selectedCollectionTab.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _sortOption = MutableStateFlow(SortOption.NEWEST)
    val sortOption: StateFlow<SortOption> = _sortOption.asStateFlow()

    private val _collectionFilterInputs = combine(
        _selectedCollectionTab,
        _searchQuery,
        _sortOption
    ) { tab, query, sort ->
        Triple(tab, query, sort)
    }

    @OptIn(kotlinx.coroutines.FlowPreview::class)
    val filteredCatalogItems: StateFlow<List<BackupItemEntity>> = combine(
        allItems.debounce { items ->
            if (!hasEmittedInitialCatalog && items.isNotEmpty()) {
                hasEmittedInitialCatalog = true
                0L
            } else if (items.isEmpty()) {
                0L
            } else {
                55L
            }
        },
        _deviceMediaCandidates,
        _collectionFilterInputs,
        settingsState
    ) { dbItems, deviceCandidates, filterTriple, settings ->
        mergeFilterAndSortCollectionItems(
            dbItems = dbItems,
            deviceCandidates = deviceCandidates,
            tab = filterTriple.first,
            query = filterTriple.second,
            sort = filterTriple.third,
            deletedHiddenUris = settings.deletedHiddenUris,
            deletedLocalOnlyUris = settings.deletedLocalOnlyUris
        )
    }
        .flowOn(kotlinx.coroutines.Dispatchers.Default)
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    @Volatile
    private var backupBotFormTouchedByUser = false
    @Volatile
    private var loggingBotFormTouchedByUser = false

    // Bot status states (diinisialisasi tanpa I/O Keystore di Main Thread; dimuat via Dispatchers.IO pada init)
    private val _backupBotStatus = MutableStateFlow(computeBotSummary(isBackupBot = true, allowBlockingIo = false))
    val backupBotStatus: StateFlow<BotConnectionSummary> = _backupBotStatus.asStateFlow()

    private val _loggingBotStatus = MutableStateFlow(computeBotSummary(isBackupBot = false, allowBlockingIo = false))
    val loggingBotStatus: StateFlow<BotConnectionSummary> = _loggingBotStatus.asStateFlow()

    // Inline Settings Bot Form States (for Backup Bot and Logging Bot)
    private val _backupBotForm = MutableStateFlow(createInitialBotForm(isBackupBot = true, allowBlockingIo = false))
    val backupBotForm: StateFlow<BotFormInputState> = _backupBotForm.asStateFlow()

    private val _loggingBotForm = MutableStateFlow(createInitialBotForm(isBackupBot = false, allowBlockingIo = false))
    val loggingBotForm: StateFlow<BotFormInputState> = _loggingBotForm.asStateFlow()

    // Live network & permissions snapshot
    private val _networkSnapshot = MutableStateFlow(
        ActiveNetworkSnapshot(
            isConnected = true,
            isValidated = true,
            isWifi = true,
            isCellular = false,
            isMetered = false,
            transportLabel = "Memeriksa jaringan..."
        )
    )
    val networkSnapshot: StateFlow<ActiveNetworkSnapshot> = _networkSnapshot.asStateFlow()

    private val initialPermissionState = evaluateDetailedMediaPermissions()
    private val _mediaPermissionState = MutableStateFlow(initialPermissionState)
    val mediaPermissionState: StateFlow<MediaPermissionState> = _mediaPermissionState.asStateFlow()

    private val _hasMediaPermissions = MutableStateFlow(
        computeMediaPermissionsGranted(initialPermissionState, settingsState.value)
    )
    val hasMediaPermissions: StateFlow<Boolean> = _hasMediaPermissions.asStateFlow()

    private val _isBatteryOptimized = MutableStateFlow(false)
    val isBatteryOptimized: StateFlow<Boolean> = _isBatteryOptimized.asStateFlow()

    // Dialog & banner states
    private val _pairingDialogState = MutableStateFlow(PairingDialogUiState())
    val pairingDialogState: StateFlow<PairingDialogUiState> = _pairingDialogState.asStateFlow()

    private val _duplicateDialogState = MutableStateFlow<DuplicateConfirmDialogState?>(null)
    val duplicateDialogState: StateFlow<DuplicateConfirmDialogState?> = _duplicateDialogState.asStateFlow()

    private val _oldFilesPreview = MutableStateFlow<OldFilesScanPreview?>(null)
    val oldFilesPreview: StateFlow<OldFilesScanPreview?> = _oldFilesPreview.asStateFlow()

    private val _isScanningOldFiles = MutableStateFlow(false)
    val isScanningOldFiles: StateFlow<Boolean> = _isScanningOldFiles.asStateFlow()

    private val _selectedDetailItem = MutableStateFlow<BackupItemEntity?>(null)
    val selectedDetailItem: StateFlow<BackupItemEntity?> = _selectedDetailItem.asStateFlow()

    private val _selectedDetailParts = MutableStateFlow<List<BackupPartEntity>>(emptyList())
    val selectedDetailParts: StateFlow<List<BackupPartEntity>> = _selectedDetailParts.asStateFlow()

    private val _nonAudioMediaPreview = MutableStateFlow<InAppMediaPreviewState?>(null)
    private val _isMusicPlayerDialogVisible = MutableStateFlow(false)

    val backgroundMusicState: StateFlow<com.example.media.BackgroundMusicState> =
        locator.musicEngine.musicState

    val inAppMediaPreview: StateFlow<InAppMediaPreviewState?> = combine(
        _nonAudioMediaPreview,
        locator.musicEngine.previewStateFlow,
        _isMusicPlayerDialogVisible
    ) { nonAudio, musicPreview, showMusicDialog ->
        when {
            nonAudio != null -> nonAudio
            showMusicDialog && musicPreview != null -> musicPreview
            else -> null
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _itemPendingDelete = MutableStateFlow<BackupItemEntity?>(null)
    val itemPendingDelete: StateFlow<BackupItemEntity?> = _itemPendingDelete.asStateFlow()

    private val _isCollectionMultiSelectMode = MutableStateFlow(false)
    val isCollectionMultiSelectMode: StateFlow<Boolean> = _isCollectionMultiSelectMode.asStateFlow()

    private val _selectedCollectionItemIds = MutableStateFlow<Set<String>>(emptySet())
    val selectedCollectionItemIds: StateFlow<Set<String>> = _selectedCollectionItemIds.asStateFlow()

    private val _itemsPendingBatchDelete = MutableStateFlow<List<BackupItemEntity>>(emptyList())
    val itemsPendingBatchDelete: StateFlow<List<BackupItemEntity>> = _itemsPendingBatchDelete.asStateFlow()

    private val _snackbarMessage = MutableStateFlow<String?>(null)
    val snackbarMessage: StateFlow<String?> = _snackbarMessage.asStateFlow()

    private val _previewCacheSizeBytes = MutableStateFlow(0L)
    val previewCacheSizeBytes: StateFlow<Long> = _previewCacheSizeBytes.asStateFlow()

    private var pairingPollJob: Job? = null
    private var activePreviewJob: Job? = null
    private var activeStreamObserverJob: Job? = null
    private val localSyncMutex = kotlinx.coroutines.sync.Mutex()
    private val galleryScanMutex = kotlinx.coroutines.sync.Mutex()

    val systemDiagnostics: StateFlow<List<com.example.data.db.SystemDiagnosticEntity>> = observeDaoOnIo { it.observeRecentDiagnostics() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val systemMonitoringStatus: StateFlow<com.example.data.db.SystemMonitoringStatus> = combine(
        settingsState,
        _mediaPermissionState,
        activeTransfersMap,
        queuedCount,
        _networkSnapshot
    ) { settings, perms, activeTransfers, qCount, netSnap ->
        calculateMonitoringStatus(settings, perms, activeTransfers, qCount, netSnap)
    }
        .flowOn(kotlinx.coroutines.Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, com.example.data.db.SystemMonitoringStatus.MONITORING_CONFIGURED)

    fun calculateMonitoringStatus(
        settings: BackupSettingsState,
        perms: MediaPermissionState,
        activeTransfers: Map<String, ActiveTransferProgress>,
        queuedCount: Int,
        netSnap: ActiveNetworkSnapshot
    ): com.example.data.db.SystemMonitoringStatus {
        if (!settings.autoBackupEnabled) {
            return com.example.data.db.SystemMonitoringStatus.MONITORING_CONFIGURED
        }
        if (!perms.hasAnyMediaPermission) {
            return com.example.data.db.SystemMonitoringStatus.PERMISSION_REQUIRED
        }
        val isTransferActive = activeTransfers.values.any {
            it.canonicalStatus in setOf(
                com.example.data.db.TransferCanonicalStatus.UPLOADING,
                com.example.data.db.TransferCanonicalStatus.DOWNLOADING,
                com.example.data.db.TransferCanonicalStatus.ASSEMBLING,
                com.example.data.db.TransferCanonicalStatus.VERIFYING
            )
        }
        if (isTransferActive) {
            return com.example.data.db.SystemMonitoringStatus.UPLOAD_ACTIVE
        }
        if (com.example.worker.SystemDiagnosticTracker.schedulingFailed) {
            return com.example.data.db.SystemMonitoringStatus.SCHEDULING_FAILED
        }
        if (queuedCount > 0) {
            if (!netSnap.isConnected) {
                return com.example.data.db.SystemMonitoringStatus.NETWORK_UNAVAILABLE
            }
            val wifiPolicyBlocked = settings.networkPolicy == NetworkPolicyMode.WIFI_ONLY && !netSnap.isWifi
            if (wifiPolicyBlocked) {
                return com.example.data.db.SystemMonitoringStatus.NETWORK_UNAVAILABLE
            }
            return com.example.data.db.SystemMonitoringStatus.QUEUE_PENDING
        }
        val isObserverActive = com.example.backup.MediaDetectionAndScanner.isObserverRegistered ||
            (locator.isMediaScannerInitialized && locator.mediaScanner.isObserverRegistered())
        val isFgsActive = com.example.worker.BackupForegroundService.isServiceCurrentlyForeground
        if (isObserverActive || isFgsActive) {
            return com.example.data.db.SystemMonitoringStatus.MONITORING_ACTIVE
        }
        return com.example.data.db.SystemMonitoringStatus.MONITORING_CONFIGURED
    }

    fun clearAllDiagnostics() {
        com.example.worker.SystemDiagnosticTracker.clearAll()
        if (locator.isMediaScannerInitialized) {
            locator.mediaScanner.clearScanDiagnostics()
        }
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            locator.dao.clearAllDiagnostics()
            postMessage("Riwayat diagnostik 24/7 dibersihkan.")
        }
    }

    init {
        locator.startBackgroundAutoBackupEngine()
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val cachedMissing = loadPersistedMissingLocalItemIds()
            if (cachedMissing.isNotEmpty() && _missingLocalItemIds.value.isEmpty() && !hasCompletedInitialMissingScan) {
                _missingLocalItemIds.value = cachedMissing
            }
            val initialBackupForm = createInitialBotForm(isBackupBot = true, allowBlockingIo = true)
            if (!backupBotFormTouchedByUser) {
                _backupBotForm.value = initialBackupForm
            }
            val initialLoggingForm = createInitialBotForm(isBackupBot = false, allowBlockingIo = true)
            if (!loggingBotFormTouchedByUser) {
                _loggingBotForm.value = initialLoggingForm
            }
            // Selalu daftarkan pengamat perubahan media di background thread agar tidak menghambat Main Thread
            locator.mediaScanner.registerObserversIfNeeded()
        }
        refreshSystemAndBotState()
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            @OptIn(kotlinx.coroutines.FlowPreview::class)
            combine(allItems, settingsState) { items, settings ->
                items to settings.deletedLocalOnlyUris
            }
                .debounce { (items, _) ->
                    if (!hasCompletedInitialMissingScan && items.isNotEmpty()) 0L else 140L
                }
                .collect { (items, deletedLocalOnlyUris) ->
                    updateMissingLocalItemIds(
                        dbItems = items,
                        scanned = _deviceMediaCandidates.value,
                        deletedLocalOnlyUris = deletedLocalOnlyUris
                    )
                    if (items.isNotEmpty()) {
                        hasCompletedInitialMissingScan = true
                    }
                }
        }
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            @OptIn(kotlinx.coroutines.FlowPreview::class)
            locator.mediaScanner.deviceMediaChangeTick
                .debounce(1500L)
                .collect { tick ->
                    try {
                        if (tick > 0L && (tick > lastGalleryScanStartedAtMs || _deviceMediaCandidates.value.isEmpty())) {
                            refreshDeviceGalleryItems(force = true)
                        }
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                    }
                }
        }
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            locator.preferences.settingsFlow
                .map { s ->
                    listOf(
                        s.autoBackupEnabled,
                        s.networkPolicy,
                        s.backupPhotos,
                        s.backupVideos,
                        s.backupDocuments,
                        s.pauseOnLowBattery,
                        s.requireCharging
                    )
                }
                .distinctUntilChanged()
                .collect {
                    try {
                        val s = locator.preferences.getSnapshot()
                        _mediaPermissionState.value = evaluateDetailedMediaPermissions()
                        _hasMediaPermissions.value = checkMediaPermissionsGranted(s)
                        if (s.autoBackupEnabled) {
                            locator.mediaScanner.startContinuousBackgroundWatch()
                        } else {
                            BackupSyncWorker.scheduleOrUpdatePeriodicWork(
                                context = appContext,
                                autoBackupEnabled = false,
                                policyMode = s.networkPolicy
                            )
                        }
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                    }
                }
        }
    }

    /**
     * Dipanggil saat aplikasi kembali ke foreground setelah berada di latar belakang.
     * Memverifikasi ulang keberadaan file lokal via batch query MediaStore (< 15ms di IO thread)
     * agar foto/video/file yang dihapus dari luar aplikasi langsung berstatus "Hanya di Cloud"
     * tanpa memblokir Main Thread ataupun menunggu debounce scan galeri.
     */
    fun onAppResumedFromBackground() {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            localSyncMutex.withLock {
                val dbItems = allItems.value.ifEmpty {
                    runCatching { locator.dao.getAllItemsSnapshot() }.getOrDefault(emptyList())
                }
                if (dbItems.isNotEmpty()) {
                    val deletedLocalOnlyUris = runCatching {
                        locator.preferences.getSnapshot().deletedLocalOnlyUris
                    }.getOrDefault(emptySet())

                    val presentMediaKeys = queryPresentMediaStoreKeysBatch(dbItems)
                    val now = System.currentTimeMillis()
                    val detectedMissingIds = HashSet<String>(_missingLocalItemIds.value)
                    val missingCandidateUris = HashSet<String>()
                    val needVerifyItems = ArrayList<BackupItemEntity>()

                    for (dbItem in dbItems) {
                        if (dbItem.id.startsWith("device_")) continue
                        val uriStr = dbItem.sourceUri
                        if (uriStr.startsWith("deleted_local://") || uriStr.isBlank() || uriStr in deletedLocalOnlyUris) {
                            detectedMissingIds.add(dbItem.id)
                            continue
                        }
                        val target = extractMediaStoreMatchTarget(uriStr)
                        if (target != null && presentMediaKeys.matches(target)) {
                            verifiedMissingLocalUris.remove(uriStr)
                            if (verifiedPresentLocalUris.size < 5_000) {
                                verifiedPresentLocalUris[uriStr] = now
                            }
                            detectedMissingIds.remove(dbItem.id)
                        } else if (uriStr.startsWith("file://")) {
                            val path = runCatching { Uri.parse(uriStr).path }.getOrNull()
                            val exists = !path.isNullOrBlank() && File(path).let { it.exists() && it.length() > 0L }
                            if (exists) {
                                verifiedMissingLocalUris.remove(uriStr)
                                if (verifiedPresentLocalUris.size < 5_000) {
                                    verifiedPresentLocalUris[uriStr] = now
                                }
                                detectedMissingIds.remove(dbItem.id)
                            } else {
                                needVerifyItems.add(dbItem)
                            }
                        } else {
                            needVerifyItems.add(dbItem)
                        }
                    }

                    if (needVerifyItems.isNotEmpty()) {
                        val presentByNameSize = queryPresentMediaStoreNameSizeBatch(needVerifyItems)
                        val stillUnverified = ArrayList<BackupItemEntity>()
                        for (dbItem in needVerifyItems) {
                            val nameSizeKey = buildNameSizeKey(dbItem.displayName, dbItem.sizeBytes)
                            if (nameSizeKey != null && nameSizeKey in presentByNameSize) {
                                verifiedMissingLocalUris.remove(dbItem.sourceUri)
                                if (verifiedPresentLocalUris.size < 5_000) {
                                    verifiedPresentLocalUris[dbItem.sourceUri] = now
                                }
                                detectedMissingIds.remove(dbItem.id)
                            } else {
                                stillUnverified.add(dbItem)
                            }
                        }
                        if (stillUnverified.isNotEmpty()) {
                            val safSummaries = runCatching { locator.dao.getAllSafNameSizeSummaries() }.getOrDefault(emptyList())
                            val safDocUris = safSummaries.mapTo(HashSet(safSummaries.size)) { it.docUri }
                            val safNameSizeKeys = safSummaries.mapNotNullTo(HashSet(safSummaries.size)) {
                                buildNameSizeKey(it.displayName, it.sizeBytes)
                            }
                            val hasUnindexedSafFolders = safSummaries.isEmpty() &&
                                runCatching { locator.dao.countEnabledMonitoredFolders() > 0 }.getOrDefault(false)

                            val needIndividualProbe = ArrayList<BackupItemEntity>(stillUnverified.size)
                            for (dbItem in stillUnverified) {
                                val uriStr = dbItem.sourceUri
                                val nameSizeKey = buildNameSizeKey(dbItem.displayName, dbItem.sizeBytes)
                                val inSafIndex = uriStr in safDocUris || (nameSizeKey != null && nameSizeKey in safNameSizeKeys)
                                if (isStandardMediaStoreNonPickerUri(uriStr) && !inSafIndex && !hasUnindexedSafFolders) {
                                    verifiedPresentLocalUris.remove(uriStr)
                                    if (uriStr.isNotBlank() && verifiedMissingLocalUris.size < 5_000) {
                                        verifiedMissingLocalUris.add(uriStr)
                                    }
                                    detectedMissingIds.add(dbItem.id)
                                    missingCandidateUris.add(uriStr)
                                } else {
                                    needIndividualProbe.add(dbItem)
                                }
                            }

                            if (needIndividualProbe.isNotEmpty()) {
                                val immediateSnapshot = detectedMissingIds.toSet()
                                if (_missingLocalItemIds.value != immediateSnapshot) {
                                    _missingLocalItemIds.value = immediateSnapshot
                                    persistMissingLocalItemIds(immediateSnapshot)
                                }
                                val probeSemaphore = Semaphore(6)
                                val probeResults = java.util.Collections.synchronizedMap(HashMap<String, Boolean>(needIndividualProbe.size))
                                for (chunk in needIndividualProbe.chunked(80)) {
                                    coroutineScope {
                                        chunk.map { dbItem ->
                                            async(kotlinx.coroutines.Dispatchers.IO) {
                                                probeSemaphore.withPermit {
                                                    val present = runCatching {
                                                        locator.orchestrator.isOriginalLocalFilePresent(dbItem)
                                                    }.getOrDefault(false)
                                                    probeResults[dbItem.id] = present
                                                }
                                            }
                                        }.awaitAll()
                                    }
                                    kotlinx.coroutines.yield()
                                }
                                for (dbItem in needIndividualProbe) {
                                    val present = probeResults[dbItem.id] == true
                                    if (present) {
                                        verifiedMissingLocalUris.remove(dbItem.sourceUri)
                                        if (verifiedPresentLocalUris.size < 5_000) {
                                            verifiedPresentLocalUris[dbItem.sourceUri] = now
                                        }
                                        detectedMissingIds.remove(dbItem.id)
                                    } else {
                                        verifiedPresentLocalUris.remove(dbItem.sourceUri)
                                        if (dbItem.sourceUri.isNotBlank() && verifiedMissingLocalUris.size < 5_000) {
                                            verifiedMissingLocalUris.add(dbItem.sourceUri)
                                        }
                                        detectedMissingIds.add(dbItem.id)
                                        missingCandidateUris.add(dbItem.sourceUri)
                                    }
                                }
                            }
                        }
                    }

                    val currentCandidates = _deviceMediaCandidates.value
                    if (currentCandidates.isNotEmpty()) {
                        val fakeItemsForCandidateCheck = currentCandidates.mapNotNull { c ->
                            extractMediaStoreMatchTarget(c.uri.toString())?.let {
                                BackupItemEntity(
                                    id = "cand_${it.mediaId}",
                                    sourceUri = c.uri.toString(),
                                    displayName = c.displayName,
                                    mimeType = c.mimeType,
                                    category = "PHOTO",
                                    sizeBytes = c.sizeBytes,
                                    sha256 = "",
                                    status = "NOT_BACKED_UP",
                                    totalParts = 1,
                                    uploadedParts = 0,
                                    uploadedBytes = 0L,
                                    botId = 0L,
                                    targetChatId = 0L,
                                    createdAt = c.dateAddedMillis,
                                    updatedAt = c.dateAddedMillis,
                                    backedUpAt = null
                                )
                            }
                        }
                        val presentCandidateKeys = if (fakeItemsForCandidateCheck.isNotEmpty()) {
                            queryPresentMediaStoreKeysBatch(fakeItemsForCandidateCheck)
                        } else {
                            PresentMediaStoreKeys.EMPTY
                        }
                        val filteredCandidates = currentCandidates.filter { c ->
                            val uriStr = c.uri.toString()
                            val target = extractMediaStoreMatchTarget(uriStr)
                            when {
                                uriStr in missingCandidateUris -> false
                                target != null -> presentCandidateKeys.matches(target)
                                uriStr.startsWith("file://") -> {
                                    val path = runCatching { Uri.parse(uriStr).path }.getOrNull()
                                    !path.isNullOrBlank() && File(path).exists()
                                }
                                else -> true
                            }
                        }
                        if (filteredCandidates.size != currentCandidates.size) {
                            _deviceMediaCandidates.value = filteredCandidates
                        }
                    }

                    val nextMissing = detectedMissingIds.toSet()
                    if (_missingLocalItemIds.value != nextMissing) {
                        _missingLocalItemIds.value = nextMissing
                    }
                    persistMissingLocalItemIds(nextMissing)
                    lastMissingVerifyCompletedAtMs = System.currentTimeMillis()
                }
            }
            galleryScanMutex.withLock {
                refreshDeviceGalleryInternal(force = true, skipMissingRecheck = true)
            }
        }
    }

    internal suspend fun updateMissingLocalItemIds(
        dbItems: List<BackupItemEntity>,
        scanned: List<com.example.backup.MediaCandidateSummary>,
        deletedLocalOnlyUris: Set<String>
    ) {
        localSyncMutex.withLock {
            updateMissingLocalItemIdsInternal(
                dbItems = dbItems,
                scanned = scanned,
                deletedLocalOnlyUris = deletedLocalOnlyUris,
                bypassPresentCache = false
            )
        }
    }

    private suspend fun updateMissingLocalItemIdsInternal(
        dbItems: List<BackupItemEntity>,
        scanned: List<com.example.backup.MediaCandidateSummary>,
        deletedLocalOnlyUris: Set<String>,
        bypassPresentCache: Boolean
    ) {
        if (dbItems.isEmpty()) {
            if (_missingLocalItemIds.value.isNotEmpty()) {
                _missingLocalItemIds.value = emptySet()
            }
            persistMissingLocalItemIds(emptySet())
            return
        }
        val scannedUris = scanned.mapTo(HashSet(scanned.size.coerceAtLeast(1))) { it.uri.toString() }
        val scannedNameSize = HashSet<String>(scanned.size.coerceAtLeast(1))
        for (cand in scanned) {
            buildNameSizeKey(cand.displayName, cand.sizeBytes)?.let { scannedNameSize.add(it) }
        }
        val now = System.currentTimeMillis()
        val missing = java.util.Collections.synchronizedSet(HashSet<String>())
        val uncachedItems = ArrayList<BackupItemEntity>()

        for (dbItem in dbItems) {
            if (dbItem.id.startsWith("device_")) continue
            val uriStr = dbItem.sourceUri
            if (uriStr.startsWith("deleted_local://") || uriStr.isBlank() || uriStr in deletedLocalOnlyUris) {
                missing.add(dbItem.id)
                continue
            }
            val itemNameSizeKey = buildNameSizeKey(dbItem.displayName, dbItem.sizeBytes)
            if (uriStr in scannedUris || (itemNameSizeKey != null && itemNameSizeKey in scannedNameSize)) {
                verifiedMissingLocalUris.remove(uriStr)
                if (verifiedPresentLocalUris.size < 5_000) {
                    verifiedPresentLocalUris[uriStr] = now
                }
                continue
            }
            if (!bypassPresentCache && uriStr in verifiedMissingLocalUris) {
                missing.add(dbItem.id)
                continue
            }
            val cachedPresentAt = verifiedPresentLocalUris[uriStr]
            if (!bypassPresentCache && cachedPresentAt != null && (now - cachedPresentAt) in 0L until 120_000L) {
                continue
            }
            uncachedItems.add(dbItem)
        }

        if (uncachedItems.isEmpty()) {
            val finalSnapshot = missing.toSet()
            if (_missingLocalItemIds.value != finalSnapshot) {
                _missingLocalItemIds.value = finalSnapshot
            }
            persistMissingLocalItemIds(finalSnapshot)
            return
        }

        // Batch query MediaStore lintas kategori & semua volume (internal + MicroSD) (< 25ms)
        val presentMediaKeys = queryPresentMediaStoreKeysBatch(uncachedItems)
        val needNameSizeOrProbe = ArrayList<BackupItemEntity>(uncachedItems.size)
        for (dbItem in uncachedItems) {
            val target = extractMediaStoreMatchTarget(dbItem.sourceUri)
            if (target != null && presentMediaKeys.matches(target)) {
                verifiedMissingLocalUris.remove(dbItem.sourceUri)
                if (verifiedPresentLocalUris.size < 5_000) {
                    verifiedPresentLocalUris[dbItem.sourceUri] = now
                }
            } else if (dbItem.sourceUri.startsWith("file://")) {
                val path = runCatching { Uri.parse(dbItem.sourceUri).path }.getOrNull()
                if (!path.isNullOrBlank() && File(path).let { it.exists() && it.length() > 0L }) {
                    verifiedMissingLocalUris.remove(dbItem.sourceUri)
                    if (verifiedPresentLocalUris.size < 5_000) {
                        verifiedPresentLocalUris[dbItem.sourceUri] = now
                    }
                } else {
                    needNameSizeOrProbe.add(dbItem)
                }
            } else {
                needNameSizeOrProbe.add(dbItem)
            }
        }

        val afterNameSize = if (needNameSizeOrProbe.isNotEmpty()) {
            val matchedByNameSize = queryPresentMediaStoreNameSizeBatch(needNameSizeOrProbe)
            val remaining = ArrayList<BackupItemEntity>(needNameSizeOrProbe.size)
            for (dbItem in needNameSizeOrProbe) {
                val nameSizeKey = buildNameSizeKey(dbItem.displayName, dbItem.sizeBytes)
                if (nameSizeKey != null && nameSizeKey in matchedByNameSize) {
                    verifiedMissingLocalUris.remove(dbItem.sourceUri)
                    if (verifiedPresentLocalUris.size < 5_000) {
                        verifiedPresentLocalUris[dbItem.sourceUri] = now
                    }
                } else {
                    remaining.add(dbItem)
                }
            }
            remaining
        } else {
            emptyList()
        }

        val needIndividualProbe = if (afterNameSize.isNotEmpty()) {
            val safSummaries = runCatching { locator.dao.getAllSafNameSizeSummaries() }.getOrDefault(emptyList())
            val safDocUris = safSummaries.mapTo(HashSet(safSummaries.size)) { it.docUri }
            val safNameSizeKeys = safSummaries.mapNotNullTo(HashSet(safSummaries.size)) {
                buildNameSizeKey(it.displayName, it.sizeBytes)
            }
            val hasUnindexedSafFolders = safSummaries.isEmpty() &&
                runCatching { locator.dao.countEnabledMonitoredFolders() > 0 }.getOrDefault(false)

            val slowProbeList = ArrayList<BackupItemEntity>(afterNameSize.size)
            for (dbItem in afterNameSize) {
                val uriStr = dbItem.sourceUri
                val nameSizeKey = buildNameSizeKey(dbItem.displayName, dbItem.sizeBytes)
                val inSafIndex = uriStr in safDocUris || (nameSizeKey != null && nameSizeKey in safNameSizeKeys)
                if (isStandardMediaStoreNonPickerUri(uriStr) && !inSafIndex && !hasUnindexedSafFolders) {
                    verifiedPresentLocalUris.remove(uriStr)
                    if (uriStr.isNotBlank() && verifiedMissingLocalUris.size < 5_000) {
                        verifiedMissingLocalUris.add(uriStr)
                    }
                    missing.add(dbItem.id)
                } else {
                    slowProbeList.add(dbItem)
                }
            }
            slowProbeList
        } else {
            emptyList()
        }

        // Terbitkan hasil batch MediaStore seketika agar label "Hanya Cloud" tidak tertahan probe SAF
        if (needIndividualProbe.isNotEmpty()) {
            val immediateSnapshot = missing.toSet()
            if (_missingLocalItemIds.value != immediateSnapshot) {
                _missingLocalItemIds.value = immediateSnapshot
                persistMissingLocalItemIds(immediateSnapshot)
            }

            val probeSorted = needIndividualProbe.sortedByDescending {
                it.status == com.example.data.db.JobStatus.COMPLETED.name ||
                    it.status == com.example.data.db.JobStatus.RESTORED.name
            }
            val probeLimit = probeSorted.take(2_000)
            val probeSemaphore = Semaphore(6)
            val chunkSize = 80
            for (chunkStart in probeLimit.indices step chunkSize) {
                val chunk = probeLimit.subList(chunkStart, (chunkStart + chunkSize).coerceAtMost(probeLimit.size))
                coroutineScope {
                    chunk.map { dbItem ->
                        async(kotlinx.coroutines.Dispatchers.IO) {
                            probeSemaphore.withPermit {
                                val present = runCatching {
                                    locator.orchestrator.isOriginalLocalFilePresent(dbItem)
                                }.getOrDefault(false)
                                val uriStr = dbItem.sourceUri
                                if (!present) {
                                    verifiedPresentLocalUris.remove(uriStr)
                                    if (uriStr.isNotBlank() && verifiedMissingLocalUris.size < 5_000) {
                                        verifiedMissingLocalUris.add(uriStr)
                                    }
                                    missing.add(dbItem.id)
                                } else {
                                    verifiedMissingLocalUris.remove(uriStr)
                                    if (verifiedPresentLocalUris.size < 5_000) {
                                        verifiedPresentLocalUris[uriStr] = now
                                    }
                                }
                            }
                        }
                    }.awaitAll()
                }
                kotlinx.coroutines.yield()
            }
        }

        val finalSnapshot = missing.toSet()
        if (_missingLocalItemIds.value != finalSnapshot) {
            _missingLocalItemIds.value = finalSnapshot
        }
        persistMissingLocalItemIds(finalSnapshot)
        lastMissingVerifyCompletedAtMs = System.currentTimeMillis()
    }

    private data class MediaStoreMatchTarget(
        val volumeHint: String?,
        val mediaId: Long
    )

    private class PresentMediaStoreKeys(
        val foundInExternal: Set<Long>,
        val foundByVolume: Map<String, Set<Long>>
    ) {
        fun matches(target: MediaStoreMatchTarget): Boolean {
            val hint = target.volumeHint?.lowercase()
            if (hint.isNullOrBlank() || hint == "external" || hint == "picker" || hint == "picker_get_content") {
                if (target.mediaId in foundInExternal) return true
                return foundByVolume.values.any { target.mediaId in it }
            }
            val volSet = foundByVolume[hint]
            if (volSet != null) {
                return target.mediaId in volSet || (hint == "external_primary" && target.mediaId in foundInExternal)
            }
            return target.mediaId in foundInExternal
        }

        companion object {
            val EMPTY = PresentMediaStoreKeys(emptySet(), emptyMap())
        }
    }

    private fun buildNameSizeKey(displayName: String, sizeBytes: Long): String? {
        if (displayName.isBlank() || sizeBytes <= 0L) return null
        return "${displayName.trim().lowercase()}_$sizeBytes"
    }

    private fun isStandardMediaStoreNonPickerUri(uriStr: String): Boolean {
        if (!uriStr.startsWith("content://", ignoreCase = true)) return false
        val parsed = runCatching { Uri.parse(uriStr) }.getOrNull() ?: return false
        val authority = parsed.authority?.lowercase() ?: return false
        if (authority != MediaStore.AUTHORITY) return false
        val firstSeg = parsed.pathSegments.firstOrNull()?.lowercase()
        return firstSeg != "picker" && firstSeg != "picker_get_content"
    }

    private fun extractMediaStoreMatchTarget(uriStr: String): MediaStoreMatchTarget? {
        val parsed = runCatching { Uri.parse(uriStr) }.getOrNull() ?: return null
        if (!parsed.scheme.equals("content", ignoreCase = true)) return null
        val authority = parsed.authority?.lowercase() ?: return null
        if (authority == MediaStore.AUTHORITY) {
            val mediaId = parsed.lastPathSegment?.toLongOrNull()?.takeIf { it > 0L } ?: return null
            val firstSegment = parsed.pathSegments.firstOrNull()?.lowercase()
            return MediaStoreMatchTarget(volumeHint = firstSegment, mediaId = mediaId)
        }
        if (authority == "com.android.providers.media.documents") {
            val docId = runCatching { android.provider.DocumentsContract.getDocumentId(parsed) }.getOrNull()
                ?: parsed.lastPathSegment
                ?: return null
            val mediaId = docId.substringAfter(':', "").toLongOrNull()?.takeIf { it > 0L } ?: return null
            return MediaStoreMatchTarget(volumeHint = null, mediaId = mediaId)
        }
        return null
    }

    private fun resolveAllQueryableMediaStoreVolumes(extraVolumeHints: Collection<String>): List<String> {
        val volumes = LinkedHashSet<String>()
        volumes.add("external")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { MediaStore.getExternalVolumeNames(appContext) }
                .getOrDefault(emptySet())
                .forEach { vol ->
                    val clean = vol.trim().lowercase()
                    if (clean.isNotBlank() && clean != "external" && clean != MediaStore.VOLUME_EXTERNAL_PRIMARY.lowercase()) {
                        volumes.add(clean)
                    }
                }
        }
        for (hint in extraVolumeHints) {
            val clean = hint.trim().lowercase()
            if (clean.isNotBlank() &&
                clean != "external" &&
                clean != "picker" &&
                clean != "picker_get_content"
            ) {
                volumes.add(clean)
            }
        }
        return volumes.toList()
    }

    private fun buildMediaStoreCollectionsForVolume(volumeName: String): List<Uri> {
        val uris = ArrayList<Uri>(5)
        uris.add(MediaStore.Files.getContentUri(volumeName))
        uris.add(MediaStore.Images.Media.getContentUri(volumeName))
        uris.add(MediaStore.Video.Media.getContentUri(volumeName))
        uris.add(MediaStore.Audio.Media.getContentUri(volumeName))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            uris.add(MediaStore.Downloads.getContentUri(volumeName))
        }
        return uris
    }

    private fun queryPresentMediaStoreKeysBatch(items: List<BackupItemEntity>): PresentMediaStoreKeys {
        val allIds = LinkedHashSet<Long>()
        val explicitVolumeHints = LinkedHashSet<String>()
        for (item in items) {
            extractMediaStoreMatchTarget(item.sourceUri)?.let { target ->
                allIds.add(target.mediaId)
                target.volumeHint?.let { explicitVolumeHints.add(it) }
            }
        }
        if (allIds.isEmpty()) return PresentMediaStoreKeys.EMPTY

        val foundInExternal = HashSet<Long>(allIds.size)
        val foundByVolume = HashMap<String, HashSet<Long>>()
        val contentResolver = appContext.contentResolver
        val projection = arrayOf(MediaStore.MediaColumns._ID)
        val volumes = resolveAllQueryableMediaStoreVolumes(explicitVolumeHints)

        for (vol in volumes) {
            val collections = buildMediaStoreCollectionsForVolume(vol)
            val volSet = if (vol == "external") null else foundByVolume.getOrPut(vol) { HashSet() }
            val remainingIdsForVolume = allIds.toMutableList()
            remainingIdsForVolume.chunked(350).forEach { chunk ->
                val unresolvedInChunk = chunk.toMutableSet()
                for (collectionUri in collections) {
                    if (unresolvedInChunk.isEmpty()) break
                    val activeChunk = unresolvedInChunk.toList()
                    val placeholders = activeChunk.joinToString(",") { "?" }
                    val selection = "${MediaStore.MediaColumns._ID} IN ($placeholders)"
                    val args = Array(activeChunk.size) { idx -> activeChunk[idx].toString() }
                    runCatching {
                        contentResolver.query(collectionUri, projection, selection, args, null)?.use { cursor ->
                            val idCol = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
                            if (idCol >= 0) {
                                while (cursor.moveToNext()) {
                                    val id = cursor.getLong(idCol)
                                    if (id > 0L) {
                                        unresolvedInChunk.remove(id)
                                        if (vol == "external") {
                                            foundInExternal.add(id)
                                        } else {
                                            volSet?.add(id)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        return PresentMediaStoreKeys(foundInExternal = foundInExternal, foundByVolume = foundByVolume)
    }

    private fun queryPresentMediaStoreNameSizeBatch(items: List<BackupItemEntity>): Set<String> {
        val wantedKeys = HashSet<String>(items.size)
        val distinctNames = LinkedHashSet<String>()
        for (item in items) {
            val key = buildNameSizeKey(item.displayName, item.sizeBytes) ?: continue
            wantedKeys.add(key)
            distinctNames.add(item.displayName.trim())
        }
        if (distinctNames.isEmpty()) return emptySet()

        val foundKeys = HashSet<String>(wantedKeys.size)
        val contentResolver = appContext.contentResolver
        val projection = arrayOf(
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE
        )
        val volumes = resolveAllQueryableMediaStoreVolumes(emptyList())

        for (vol in volumes) {
            if (foundKeys.size >= wantedKeys.size) break
            val collections = buildMediaStoreCollectionsForVolume(vol)
            for (nameChunk in distinctNames.toList().chunked(120)) {
                if (foundKeys.size >= wantedKeys.size) break
                val placeholders = nameChunk.joinToString(",") { "?" }
                val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} IN ($placeholders)"
                val args = nameChunk.toTypedArray()
                for (collectionUri in collections) {
                    if (foundKeys.size >= wantedKeys.size) break
                    runCatching {
                        contentResolver.query(collectionUri, projection, selection, args, null)?.use { cursor ->
                            val nameCol = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                            val sizeCol = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                            if (nameCol >= 0 && sizeCol >= 0) {
                                while (cursor.moveToNext()) {
                                    val name = cursor.getString(nameCol) ?: continue
                                    val size = cursor.getLong(sizeCol)
                                    val key = buildNameSizeKey(name, size)
                                    if (key != null && key in wantedKeys) {
                                        foundKeys.add(key)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        return foundKeys
    }

    fun refreshDeviceGalleryItems(force: Boolean = false) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val now = System.currentTimeMillis()
            if (!force && _deviceMediaCandidates.value.isNotEmpty() && (now - lastGalleryRefreshAtMs) < 15_000L) {
                return@launch
            }
            if (!force && galleryScanMutex.isLocked) return@launch
            galleryScanMutex.withLock {
                refreshDeviceGalleryInternal(force = force, skipMissingRecheck = false)
            }
        }
    }

    private suspend fun refreshDeviceGalleryInternal(
        force: Boolean,
        skipMissingRecheck: Boolean
    ) {
        val innerNow = System.currentTimeMillis()
        if (!force && _deviceMediaCandidates.value.isNotEmpty() && (innerNow - lastGalleryRefreshAtMs) < 15_000L) {
            return
        }
        lastGalleryScanStartedAtMs = innerNow
        locator.orchestrator.deduplicateQueueItemsIfNeeded()
        val scanned = runCatching {
            locator.mediaScanner.requestManualCollectionScan(
                limitPerCategory = 5_000,
                source = com.example.backup.ScanTriggerSource.MANUAL
            )
        }.onFailure { err ->
            val safeReason = SecureTokenStore.redactSecrets(err.message ?: "Gagal memindai galeri perangkat")
            locator.logger.log(
                level = "WARN",
                category = "BACKUP",
                title = "Gagal Memuat Galeri Perangkat",
                message = "Diagnostik pemindaian: $safeReason"
            )
        }.getOrDefault(emptyList())

        lastGalleryRefreshAtMs = System.currentTimeMillis()

        // Segera terbitkan hasil pemindaian perangkat ke Koleksi sebelum sinkronisasi DB berjalan
        if (_deviceMediaCandidates.value != scanned) {
            _deviceMediaCandidates.value = scanned
        }

        // Sinkronkan timestamp asli (dateAddedMillis) dari perangkat ke database Room
        // agar ketika file dihapus dari perangkat, item tersebut TIDAK melompat ke urutan paling atas di Koleksi.
        // Sekaligus bersihkan entri belum-tercadangkan (NOT_BACKED_UP) yang file fisiknya sudah dihapus dari perangkat.
        runCatching {
            val dbSnapshot = locator.dao.getAllItemsSnapshot()
            val scannedByUri = scanned.associateBy { it.uri.toString() }
            val scannedByNameSize = scanned.associateBy { "${it.displayName.lowercase()}_${it.sizeBytes}" }
            val timestampUpdates = ArrayList<Pair<String, Long>>()
            val staleIdsToDelete = ArrayList<String>()
            val restoredFromLocalIds = HashSet<String>()
            val nowMs = System.currentTimeMillis()
            for (dbItem in dbSnapshot) {
                val matchedCandidate = scannedByUri[dbItem.sourceUri]
                    ?: scannedByNameSize["${dbItem.displayName.lowercase()}_${dbItem.sizeBytes}"]
                if (matchedCandidate != null) {
                    verifiedMissingLocalUris.remove(dbItem.sourceUri)
                    if (verifiedPresentLocalUris.size < 5_000) {
                        verifiedPresentLocalUris[dbItem.sourceUri] = nowMs
                    }
                    restoredFromLocalIds.add(dbItem.id)
                    if (matchedCandidate.dateAddedMillis > 0L) {
                        if (dbItem.createdAt <= 0L || (dbItem.createdAt - matchedCandidate.dateAddedMillis) > 5_000L) {
                            timestampUpdates.add(dbItem.id to matchedCandidate.dateAddedMillis)
                        }
                    }
                } else if (
                    dbItem.status == com.example.data.db.JobStatus.NOT_BACKED_UP.name &&
                    dbItem.backedUpAt == null &&
                    dbItem.uploadedParts == 0 &&
                    (dbItem.sourceUri.startsWith("deleted_local://") || dbItem.sourceUri.isBlank())
                ) {
                    staleIdsToDelete.add(dbItem.id)
                }
            }
            if (timestampUpdates.isNotEmpty()) {
                locator.dao.syncOriginalCreatedAtBatch(timestampUpdates)
            }
            if (staleIdsToDelete.isNotEmpty()) {
                staleIdsToDelete.chunked(200).forEach { chunk ->
                    locator.dao.deleteItemsByIds(chunk)
                }
            }
            if (skipMissingRecheck && (nowMs - lastMissingVerifyCompletedAtMs) < 10_000L) {
                if (restoredFromLocalIds.isNotEmpty()) {
                    localSyncMutex.withLock {
                        val currentMissing = _missingLocalItemIds.value
                        val updatedMissing = currentMissing - restoredFromLocalIds
                        if (updatedMissing != currentMissing) {
                            _missingLocalItemIds.value = updatedMissing
                            persistMissingLocalItemIds(updatedMissing)
                        }
                    }
                }
            } else {
                val deletedLocalOnly = locator.preferences.getSnapshot().deletedLocalOnlyUris
                localSyncMutex.withLock {
                    updateMissingLocalItemIdsInternal(
                        dbItems = dbSnapshot,
                        scanned = scanned,
                        deletedLocalOnlyUris = deletedLocalOnly,
                        bypassPresentCache = force
                    )
                }
            }
        }.onFailure { err ->
            val safeReason = SecureTokenStore.redactSecrets(err.message ?: "Gagal menyinkronkan metadata koleksi")
            locator.logger.log(
                level = "WARN",
                category = "BACKUP",
                title = "Gagal Sinkronisasi Metadata Koleksi",
                message = safeReason
            )
        }
    }

    fun dismissSnackbar() {
        _snackbarMessage.value = null
    }

    fun postMessage(msg: String) {
        _snackbarMessage.value = msg
    }

    private fun readBotConfigForUi(isBackupBot: Boolean, allowBlockingIo: Boolean): VerifiedBotConfig? {
        if (!allowBlockingIo) {
            if (!locator.isTokenStoreInitialized || !locator.tokenStore.isVaultLoadedInMemory) {
                return null
            }
            return if (isBackupBot) {
                locator.tokenStore.getCachedBackupBotConfigOrNull()
            } else {
                locator.tokenStore.getCachedLoggingBotConfigOrNull()
            }
        }
        return if (isBackupBot) {
            locator.tokenStore.getBackupBotConfig()
        } else {
            locator.tokenStore.getLoggingBotConfig()
        }
    }

    private fun createInitialBotForm(isBackupBot: Boolean, allowBlockingIo: Boolean = true): BotFormInputState {
        val cfg = readBotConfigForUi(isBackupBot, allowBlockingIo)
        if (cfg == null) {
            return BotFormInputState(
                status = BotConfigStatus.BELUM_DIKONFIGURASI,
                statusFeedback = if (isBackupBot) {
                    "Masukkan Bot API Token dan Telegram User ID / Chat ID tujuan backup."
                } else {
                    "Masukkan Logging Bot API Token dan Telegram Group ID tujuan log."
                }
            )
        }
        return BotFormInputState(
            tokenInput = cfg.token,
            targetChatIdInput = if (cfg.verifiedChatId != 0L) cfg.verifiedChatId.toString() else "",
            status = cfg.resolvedStatus,
            statusFeedback = if (cfg.isReadyForDispatch) {
                "Terverifikasi: @${cfg.botUsername} → ${cfg.verifiedChatTitle} (ID: ${cfg.verifiedChatId})"
            } else {
                cfg.lastErrorMessage ?: "Tujuan belum diverifikasi."
            },
            errorFeedback = if (!cfg.lastCheckOk) cfg.lastErrorMessage else null,
            validatedBotUsername = cfg.botUsername.takeIf { it.isNotBlank() },
            ownerIdentityPaired = cfg.ownerIdentityPaired
        )
    }

    @Volatile
    private var lastLightweightSystemRefreshAtMs: Long = 0L

    @Volatile
    private var lastPreviewCacheRefreshAtMs: Long = 0L

    fun onNavigationTabSelected(route: String) {
        val now = System.currentTimeMillis()
        when (route) {
            "koleksi" -> {
                refreshDeviceGalleryItems(force = false)
            }
            "pengaturan" -> {
                if ((now - lastPreviewCacheRefreshAtMs) >= 10_000L) {
                    refreshPreviewCacheSize()
                }
                refreshSystemAndBotStateLightweight(minIntervalMs = 10_000L)
            }
            "beranda" -> {
                refreshSystemAndBotStateLightweight(minIntervalMs = 10_000L)
            }
            else -> Unit
        }
    }

    private fun refreshSystemAndBotStateLightweight(minIntervalMs: Long = 10_000L) {
        val now = System.currentTimeMillis()
        if ((now - lastLightweightSystemRefreshAtMs) < minIntervalMs) return
        lastLightweightSystemRefreshAtMs = now
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val perms = evaluateDetailedMediaPermissions()
            _backupBotStatus.value = computeBotSummary(isBackupBot = true, allowBlockingIo = true)
            _loggingBotStatus.value = computeBotSummary(isBackupBot = false, allowBlockingIo = true)
            _networkSnapshot.value = locator.networkPolicyManager.getActiveNetworkSnapshot()
            _mediaPermissionState.value = perms
            _hasMediaPermissions.value = computeMediaPermissionsGranted(perms, settingsState.value)
            _isBatteryOptimized.value = checkIsBatteryOptimized()
        }
    }

    fun refreshSystemAndBotState(rescanGallery: Boolean = true) {
        lastLightweightSystemRefreshAtMs = System.currentTimeMillis()
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val perms = evaluateDetailedMediaPermissions()
            _backupBotStatus.value = computeBotSummary(isBackupBot = true, allowBlockingIo = true)
            _loggingBotStatus.value = computeBotSummary(isBackupBot = false, allowBlockingIo = true)
            _networkSnapshot.value = locator.networkPolicyManager.getActiveNetworkSnapshot()
            _mediaPermissionState.value = perms
            _hasMediaPermissions.value = computeMediaPermissionsGranted(perms, settingsState.value)
            _isBatteryOptimized.value = checkIsBatteryOptimized()
        }
        refreshPreviewCacheSize()
        if (rescanGallery) {
            refreshDeviceGalleryItems()
        }
    }

    fun refreshPreviewCacheSize() {
        lastPreviewCacheRefreshAtMs = System.currentTimeMillis()
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            _previewCacheSizeBytes.value = locator.orchestrator.calculatePreviewCacheSizeBytes()
        }
    }

    private fun computeBotSummary(isBackupBot: Boolean, allowBlockingIo: Boolean = true): BotConnectionSummary {
        val cfg = readBotConfigForUi(isBackupBot, allowBlockingIo)

        if (cfg == null || cfg.token.isBlank() || cfg.verifiedChatId == 0L) {
            return BotConnectionSummary(
                config = cfg,
                status = BotConfigStatus.BELUM_DIKONFIGURASI,
                statusBadge = BotConfigStatus.BELUM_DIKONFIGURASI.displayLabel,
                isHealthy = false,
                ownerIdentityPaired = false,
                detailNote = if (isBackupBot) {
                    "Token atau User ID / Chat ID tujuan backup belum dikonfigurasi."
                } else {
                    "Token atau Group ID tujuan log belum dikonfigurasi."
                }
            )
        }

        val resolved = cfg.resolvedStatus
        val identitySuffix = if (isBackupBot) {
            if (cfg.ownerIdentityPaired) " • Identitas Pemilik Tervalidasi (Pairing)" else " • Tujuan Terjangkau (Tanpa Klaim Kepemilikan)"
        } else {
            " • Grup Log Terverifikasi"
        }

        return when (resolved) {
            BotConfigStatus.BERHASIL -> BotConnectionSummary(
                config = cfg,
                status = BotConfigStatus.BERHASIL,
                statusBadge = BotConfigStatus.BERHASIL.displayLabel,
                isHealthy = true,
                ownerIdentityPaired = cfg.ownerIdentityPaired,
                detailNote = "@${cfg.botUsername} → ${cfg.verifiedChatTitle} (ID: ${cfg.verifiedChatId})$identitySuffix"
            )
            BotConfigStatus.BELUM_DIVERIFIKASI -> BotConnectionSummary(
                config = cfg,
                status = BotConfigStatus.BELUM_DIVERIFIKASI,
                statusBadge = BotConfigStatus.BELUM_DIVERIFIKASI.displayLabel,
                isHealthy = false,
                ownerIdentityPaired = false,
                detailNote = cfg.lastErrorMessage ?: "Tujuan ID ${cfg.verifiedChatId} berubah dan wajib diverifikasi ulang sebelum pengiriman."
            )
            BotConfigStatus.GAGAL -> BotConnectionSummary(
                config = cfg,
                status = BotConfigStatus.GAGAL,
                statusBadge = BotConfigStatus.GAGAL.displayLabel,
                isHealthy = false,
                ownerIdentityPaired = false,
                detailNote = cfg.lastErrorMessage ?: "Verifikasi atau pengiriman terakhir ke ID ${cfg.verifiedChatId} gagal."
            )
            BotConfigStatus.BELUM_DIKONFIGURASI -> BotConnectionSummary(
                config = cfg,
                status = BotConfigStatus.BELUM_DIKONFIGURASI,
                statusBadge = BotConfigStatus.BELUM_DIKONFIGURASI.displayLabel,
                isHealthy = false,
                ownerIdentityPaired = false,
                detailNote = "Belum dikonfigurasi lengkap."
            )
        }
    }

    // Inline Settings Bot Configuration Handlers
    fun onBackupBotTokenChange(newToken: String) {
        backupBotFormTouchedByUser = true
        val current = _backupBotForm.value
        if (newToken.trim() == current.tokenInput.trim()) {
            if (newToken != current.tokenInput) {
                _backupBotForm.value = current.copy(tokenInput = newToken)
            }
            return
        }
        val nextStatus = if (newToken.isBlank() || current.targetChatIdInput.isBlank()) {
            BotConfigStatus.BELUM_DIKONFIGURASI
        } else {
            BotConfigStatus.BELUM_DIVERIFIKASI
        }
        _backupBotForm.value = current.copy(
            tokenInput = newToken,
            status = nextStatus,
            errorFeedback = null,
            ownerIdentityPaired = false,
            statusFeedback = "Perubahan belum diverifikasi. Ketuk 'Verifikasi Tujuan' untuk mengaktifkan pengiriman."
        )
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val parsedId = locator.pairingManager.parseTargetIdOrNull(current.targetChatIdInput)
            locator.tokenStore.markTargetChangedRequiresVerification(
                isBackupBot = true,
                newToken = newToken,
                newTargetChatId = parsedId
            )
            refreshSystemAndBotState(rescanGallery = false)
        }
    }

    fun onBackupBotTargetIdChange(newTargetId: String) {
        backupBotFormTouchedByUser = true
        val current = _backupBotForm.value
        if (newTargetId.trim() == current.targetChatIdInput.trim()) {
            if (newTargetId != current.targetChatIdInput) {
                _backupBotForm.value = current.copy(targetChatIdInput = newTargetId)
            }
            return
        }
        val nextStatus = if (current.tokenInput.isBlank() || newTargetId.isBlank()) {
            BotConfigStatus.BELUM_DIKONFIGURASI
        } else {
            BotConfigStatus.BELUM_DIVERIFIKASI
        }
        _backupBotForm.value = current.copy(
            targetChatIdInput = newTargetId,
            status = nextStatus,
            errorFeedback = null,
            ownerIdentityPaired = false,
            statusFeedback = "ID tujuan diubah. Ketuk 'Verifikasi Tujuan' untuk memvalidasi ulang sebelum pengiriman berikutnya."
        )
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val parsedId = locator.pairingManager.parseTargetIdOrNull(newTargetId)
            locator.tokenStore.markTargetChangedRequiresVerification(
                isBackupBot = true,
                newToken = current.tokenInput,
                newTargetChatId = parsedId
            )
            refreshSystemAndBotState(rescanGallery = false)
        }
    }

    fun onLoggingBotTokenChange(newToken: String) {
        loggingBotFormTouchedByUser = true
        val current = _loggingBotForm.value
        if (newToken.trim() == current.tokenInput.trim()) {
            if (newToken != current.tokenInput) {
                _loggingBotForm.value = current.copy(tokenInput = newToken)
            }
            return
        }
        val nextStatus = if (newToken.isBlank() || current.targetChatIdInput.isBlank()) {
            BotConfigStatus.BELUM_DIKONFIGURASI
        } else {
            BotConfigStatus.BELUM_DIVERIFIKASI
        }
        _loggingBotForm.value = current.copy(
            tokenInput = newToken,
            status = nextStatus,
            errorFeedback = null,
            statusFeedback = "Token diubah. Ketuk 'Kirim Log Tes' untuk memverifikasi grup tujuan."
        )
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val parsedId = locator.pairingManager.parseTargetIdOrNull(current.targetChatIdInput)
            locator.tokenStore.markTargetChangedRequiresVerification(
                isBackupBot = false,
                newToken = newToken,
                newTargetChatId = parsedId
            )
            refreshSystemAndBotState(rescanGallery = false)
        }
    }

    fun onLoggingBotTargetGroupIdChange(newGroupId: String) {
        loggingBotFormTouchedByUser = true
        val current = _loggingBotForm.value
        if (newGroupId.trim() == current.targetChatIdInput.trim()) {
            if (newGroupId != current.targetChatIdInput) {
                _loggingBotForm.value = current.copy(targetChatIdInput = newGroupId)
            }
            return
        }
        val nextStatus = if (current.tokenInput.isBlank() || newGroupId.isBlank()) {
            BotConfigStatus.BELUM_DIKONFIGURASI
        } else {
            BotConfigStatus.BELUM_DIVERIFIKASI
        }
        _loggingBotForm.value = current.copy(
            targetChatIdInput = newGroupId,
            status = nextStatus,
            errorFeedback = null,
            statusFeedback = "Group ID diubah. Ketuk 'Kirim Log Tes' untuk memvalidasi izin grup."
        )
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val parsedId = locator.pairingManager.parseTargetIdOrNull(newGroupId)
            locator.tokenStore.markTargetChangedRequiresVerification(
                isBackupBot = false,
                newToken = current.tokenInput,
                newTargetChatId = parsedId
            )
            refreshSystemAndBotState(rescanGallery = false)
        }
    }

    /**
     * Tombol "Tes Koneksi" pada Backup Bot maupun Logging Bot:
     * Menguji token ke `getMe` dan memastikan tidak konflik dengan bot satunya.
     * Jika ID tujuan masih kosong atau belum diverifikasi, status tetap BELUM DIKONFIGURASI / BELUM DIVERIFIKASI.
     */
    fun testBotConnectionOnly(isForBackupBot: Boolean) {
        val formFlow = if (isForBackupBot) _backupBotForm else _loggingBotForm
        val current = formFlow.value
        if (current.isBusy) return

        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            formFlow.value = current.copy(
                isBusy = true,
                errorFeedback = null,
                statusFeedback = "Menguji koneksi Bot API Token via getMe..."
            )
            when (val res = locator.pairingManager.validateBotToken(current.tokenInput, isForBackupBot)) {
                is PairingStepResult.BotValidated -> {
                    val hasTarget = current.targetChatIdInput.isNotBlank()
                    val nextStatus = if (!hasTarget) {
                        BotConfigStatus.BELUM_DIKONFIGURASI
                    } else {
                        BotConfigStatus.BELUM_DIVERIFIKASI
                    }
                    val targetRequirementMsg = if (isForBackupBot) {
                        if (!hasTarget) {
                            "Token valid (@${res.identity.username}), namun kolom User ID / Chat ID tujuan masih kosong (BELUM DIKONFIGURASI)."
                        } else {
                            "Token valid (@${res.identity.username}). Sekarang ketuk 'Verifikasi Tujuan' untuk memvalidasi ID tujuan ${current.targetChatIdInput}."
                        }
                    } else {
                        if (!hasTarget) {
                            "Token valid (@${res.identity.username}), namun kolom Telegram Group ID masih kosong (BELUM DIKONFIGURASI)."
                        } else {
                            "Token valid (@${res.identity.username}). Sekarang ketuk 'Kirim Log Tes' untuk memverifikasi izin grup ${current.targetChatIdInput}."
                        }
                    }
                    formFlow.value = formFlow.value.copy(
                        isBusy = false,
                        status = nextStatus,
                        validatedBotUsername = res.identity.username,
                        statusFeedback = targetRequirementMsg,
                        errorFeedback = null
                    )
                }
                is PairingStepResult.ValidationFailed -> {
                    formFlow.value = formFlow.value.copy(
                        isBusy = false,
                        status = res.status,
                        errorFeedback = res.reason,
                        statusFeedback = ""
                    )
                }
                else -> {
                    formFlow.value = formFlow.value.copy(isBusy = false)
                }
            }
            refreshSystemAndBotState()
        }
    }

    /**
     * Tombol "Verifikasi Tujuan" (Backup Bot) & "Kirim Log Tes" (Logging Bot):
     * Memverifikasi keterjangkauan ID tujuan, izin grup (getChatMember), dan mengirim pesan verifikasi/log tes.
     */
    fun verifyTargetAndSendTest(isForBackupBot: Boolean) {
        val formFlow = if (isForBackupBot) _backupBotForm else _loggingBotForm
        val current = formFlow.value
        if (current.isBusy) return

        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            formFlow.value = current.copy(
                isBusy = true,
                errorFeedback = null,
                statusFeedback = if (isForBackupBot) {
                    "Memverifikasi keterjangkauan tujuan & izin pengiriman dokumen..."
                } else {
                    "Memeriksa keanggotaan grup & mengirim Log Tes ke Group ID..."
                }
            )

            when (val res = locator.pairingManager.verifyConfiguredTarget(
                rawToken = current.tokenInput,
                rawTargetChatId = current.targetChatIdInput,
                isForBackupBot = isForBackupBot
            )) {
                is PairingStepResult.TargetVerifiedSuccess -> {
                    formFlow.value = formFlow.value.copy(
                        isBusy = false,
                        tokenInput = res.config.token,
                        targetChatIdInput = res.config.verifiedChatId.toString(),
                        status = BotConfigStatus.BERHASIL,
                        validatedBotUsername = res.config.botUsername,
                        ownerIdentityPaired = res.config.ownerIdentityPaired,
                        statusFeedback = res.statusNote,
                        errorFeedback = null
                    )
                    val roleLabel = if (isForBackupBot) "Tujuan Backup Bot" else "Grup Logging Bot"
                    locator.logger.log(
                        level = "SUCCESS",
                        category = "PAIRING",
                        title = "$roleLabel Terverifikasi (BERHASIL)",
                        message = "Bot @${res.config.botUsername} → Tujuan ID ${res.config.verifiedChatId} (${res.config.verifiedChatTitle})"
                    )
                    if (!isForBackupBot) {
                        // Segera dorong seluruh log tertunda ke grup yang baru diverifikasi
                        locator.logger.flushPendingLogsToTelegram()
                    } else {
                        // Pastikan Auto Backup langsung aktif saat Backup Bot diverifikasi
                        locator.preferences.setAutoBackupEnabled(true)
                        locator.startBackgroundAutoBackupEngine()
                        locator.mediaScanner.requestMediaScan(
                            source = com.example.backup.ScanTriggerSource.RECOVERY
                        )
                        locator.mediaScanner.requestFullReconciliation(
                            source = com.example.backup.ScanTriggerSource.RECOVERY,
                            sinceTimestampMillis = 0L,
                            includeAllUnbackedUp = true
                        )
                        locator.orchestrator.triggerQueueProcessing(isManualTrigger = false)
                        locator.logger.flushPendingLogsToTelegram()
                    }
                    refreshSystemAndBotState()
                    postMessage("$roleLabel berhasil diverifikasi!")
                }
                is PairingStepResult.ValidationFailed -> {
                    formFlow.value = formFlow.value.copy(
                        isBusy = false,
                        status = res.status,
                        errorFeedback = res.reason,
                        statusFeedback = ""
                    )
                    refreshSystemAndBotState()
                    postMessage(res.reason)
                }
                else -> {
                    formFlow.value = formFlow.value.copy(isBusy = false)
                    refreshSystemAndBotState()
                }
            }
        }
    }

    fun evaluateDetailedMediaPermissions(): MediaPermissionState {
        val hasSaf = monitoredFolders.value.isNotEmpty()
        return if (locator.isMediaScannerInitialized) {
            locator.mediaScanner.evaluateMediaPermissions(hasSafFolders = hasSaf)
        } else {
            com.example.backup.MediaDetectionAndScanner.evaluateMediaPermissionsForContext(
                context = appContext,
                hasSafFolders = hasSaf
            )
        }
    }

    /**
     * Memeriksa apakah izin media untuk kategori yang diaktifkan telah terpenuhi.
     * Membedakan izin foto, video, dan audio/dokumen (tidak menganggap izin foto berarti akses audio/seluruh file tersedia).
     */
    fun checkMediaPermissionsGranted(
        settings: BackupSettingsState = settingsState.value
    ): Boolean {
        val perms = evaluateDetailedMediaPermissions()
        return computeMediaPermissionsGranted(perms, settings)
    }

    private fun computeMediaPermissionsGranted(
        perms: MediaPermissionState,
        settings: BackupSettingsState
    ): Boolean {
        val photosOk = !settings.backupPhotos || perms.canReadPhotos
        val videosOk = !settings.backupVideos || perms.canReadVideos
        val audioOrDocsOk = !settings.backupDocuments || perms.canReadAudio || perms.hasSafFoldersConfigured
        if (!settings.backupPhotos && !settings.backupVideos && !settings.backupDocuments) {
            return perms.hasAnyMediaPermission
        }
        return photosOk && videosOk && audioOrDocsOk
    }

    private fun checkIsBatteryOptimized(): Boolean {
        val pm = appContext.getSystemService(Application.POWER_SERVICE) as? PowerManager ?: return false
        return !pm.isIgnoringBatteryOptimizations(appContext.packageName)
    }

    // Collection Filters
    fun setCollectionTab(tab: CollectionTab) {
        _selectedCollectionTab.value = tab
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun setSortOption(option: SortOption) {
        _sortOption.value = option
    }

    fun openItemDetail(item: BackupItemEntity) {
        _selectedDetailItem.value = item
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val (resolvedItem, resolvedParts) = locator.orchestrator.getEffectiveItemAndPartsForDetail(item)
            _selectedDetailItem.value = resolvedItem
            _selectedDetailParts.value = resolvedParts
        }
    }

    fun closeItemDetail() {
        _selectedDetailItem.value = null
        _selectedDetailParts.value = emptyList()
    }

    /**
     * Aksi utama saat kartu di halaman Koleksi diketuk:
     * - Jika Foto, Video, atau Musik/Audio: tampilkan/putar langsung di dalam aplikasi (In-App Viewer/Player)
     *   tanpa harus membuka aplikasi pihak ketiga atau mengunduh manual ke Downloads.
     * - Jika File (dokumen, arsip, APK, dll.): langsung buka menggunakan aplikasi pihak ketiga yang mendukung.
     */
    fun onCollectionItemPrimaryClick(item: BackupItemEntity) {
        val descriptor = com.example.backup.UniversalFileFormatResolver.resolve(
            rawFileName = item.displayName,
            reportedMimeType = item.mimeType
        )
        val isPhoto = item.category == "PHOTO" ||
            descriptor.formatFamily == com.example.backup.UniversalFormatFamily.PHOTO
        val isVideo = item.category == "VIDEO" ||
            descriptor.formatFamily == com.example.backup.UniversalFormatFamily.VIDEO
        val isAudio = item.category == "MUSIC" ||
            descriptor.backupCategory == com.example.data.db.BackupCategory.MUSIC ||
            descriptor.formatFamily == com.example.backup.UniversalFormatFamily.AUDIO

        if (isPhoto || isVideo || isAudio) {
            openInAppMediaPreview(item, isVideo = isVideo, isAudio = isAudio)
        } else {
            openItemWithThirdPartyApp(item)
        }
    }

    private fun isAudioBackupItem(item: BackupItemEntity): Boolean {
        if (item.category == "MUSIC") return true
        val descriptor = com.example.backup.UniversalFileFormatResolver.resolve(
            rawFileName = item.displayName,
            reportedMimeType = item.mimeType
        )
        return descriptor.backupCategory == com.example.data.db.BackupCategory.MUSIC ||
            descriptor.formatFamily == com.example.backup.UniversalFormatFamily.AUDIO
    }

    private fun buildAudioPlaylistForItem(targetItem: BackupItemEntity): List<BackupItemEntity> {
        val visibleAudio = filteredCatalogItems.value.filter(::isAudioBackupItem)
        if (visibleAudio.any { it.id == targetItem.id }) {
            return visibleAudio
        }
        val allAudio = mergeFilterAndSortCollectionItems(
            dbItems = allItems.value,
            deviceCandidates = _deviceMediaCandidates.value,
            tab = CollectionTab.MUSIC,
            query = "",
            sort = _sortOption.value,
            deletedHiddenUris = settingsState.value.deletedHiddenUris,
            deletedLocalOnlyUris = settingsState.value.deletedLocalOnlyUris
        ).filter(::isAudioBackupItem)
        return if (allAudio.any { it.id == targetItem.id }) {
            allAudio
        } else {
            listOf(targetItem) + allAudio.filterNot { it.id == targetItem.id }
        }
    }

    fun reopenActiveMusicPlayer() {
        if (locator.musicEngine.musicState.value.hasActiveSession) {
            activePreviewJob?.cancel()
            activePreviewJob = null
            activeStreamObserverJob?.cancel()
            activeStreamObserverJob = null
            _nonAudioMediaPreview.value = null
            _isMusicPlayerDialogVisible.value = true
        }
    }

    fun stopBackgroundMusicPlayback() {
        _isMusicPlayerDialogVisible.value = false
        if (locator.isMusicEngineInitialized) {
            locator.musicEngine.stopPlayback()
        }
    }

    fun toggleBackgroundMusicPlayPause() {
        if (locator.isMusicEngineInitialized) {
            locator.musicEngine.togglePlayPause()
        }
    }

    fun skipToNextMusicTrack() {
        if (locator.isMusicEngineInitialized) {
            locator.musicEngine.skipToNext()
        }
    }

    fun skipToPreviousMusicTrack() {
        if (locator.isMusicEngineInitialized) {
            locator.musicEngine.skipToPrevious()
        }
    }

    fun toggleMusicAutoAdvance() {
        if (locator.isMusicEngineInitialized) {
            locator.musicEngine.toggleAutoAdvance()
        }
    }

    fun toggleMusicShuffle() {
        if (locator.isMusicEngineInitialized) {
            locator.musicEngine.toggleShuffle()
        }
    }

    fun getSharedMusicExoPlayer(): androidx.media3.exoplayer.ExoPlayer? =
        if (locator.isMusicEngineInitialized) locator.musicEngine.getOrCreateExoPlayer() else null

    fun openInAppMediaPreview(
        item: BackupItemEntity,
        isVideo: Boolean = item.category == "VIDEO",
        isAudio: Boolean = item.category == "MUSIC" ||
            com.example.backup.UniversalFileFormatResolver.resolve(item.displayName, item.mimeType).formatFamily ==
            com.example.backup.UniversalFormatFamily.AUDIO
    ) {
        if (isAudio) {
            val previousNonAudioId = _nonAudioMediaPreview.value?.item?.id
            activePreviewJob?.cancel()
            activePreviewJob = null
            activeStreamObserverJob?.cancel()
            activeStreamObserverJob = null
            _nonAudioMediaPreview.value = null
            if (previousNonAudioId != null && previousNonAudioId != item.id) {
                locator.orchestrator.cancelPreviewPreparation(previousNonAudioId)
            }
            val playlist = buildAudioPlaylistForItem(item)
            locator.musicEngine.playTrack(item = item, queue = playlist)
            _isMusicPlayerDialogVisible.value = true
            return
        }

        if (isVideo && locator.isMusicEngineInitialized) {
            locator.musicEngine.pauseIfPlaying()
        }
        _isMusicPlayerDialogVisible.value = false

        val previousItemId = _nonAudioMediaPreview.value?.item?.id
        activePreviewJob?.cancel()
        activeStreamObserverJob?.cancel()
        if (previousItemId != null && previousItemId != item.id) {
            locator.orchestrator.cancelPreviewPreparation(previousItemId)
        }
        locator.orchestrator.clearPreviewSeekTarget(item.id)
        activePreviewJob = viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val initialCover = runCatching { locator.orchestrator.getExistingPersistentCoverFile(item) }.getOrNull()
            val isLocalAvailable = runCatching { locator.orchestrator.isLocalSourceOrPreviewAvailable(item) }.getOrDefault(false)
            val requiredBufferSec = if (isVideo) 10 else 0

            // Untuk Vidio: JANGAN tampilkan layar progres unduhan pratinjau penuh (isLoading = false).
            // Langsung buka pemutar Vidio dengan indikator buffering di dalam player hingga minimal 10 dtk terunduh!
            val showBlockingLoader = !isVideo
            _nonAudioMediaPreview.value = InAppMediaPreviewState(
                item = item,
                mediaUri = null,
                isVideo = isVideo,
                isAudio = false,
                audioTitle = null,
                coverFile = initialCover,
                mimeType = item.mimeType,
                isLoading = showBlockingLoader,
                isBuffering = isVideo && !isLocalAvailable,
                bufferedBytes = if (isLocalAvailable) item.sizeBytes else 0L,
                bufferedFraction = if (isLocalAvailable) 1f else 0f,
                bufferedDurationSeconds = 0,
                requiredBufferSeconds = requiredBufferSec,
                isStreamedFromTelegram = !isLocalAvailable,
                errorMessage = null,
                loadedSnapshotFraction = if (isLocalAvailable) 1f else 0f,
                snapshotVersion = 0,
                isCompleted = isLocalAvailable
            )

            if (isVideo) {
                activeStreamObserverJob = viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    var lastEmittedBucket = -1
                    var lastEmittedBuffering: Boolean? = null
                    var lastEmittedCompleted: Boolean? = null
                    var lastEmittedVersion = -1
                    locator.orchestrator.progressiveStreamMapFlow.collect { map ->
                        val prog = map[item.id] ?: return@collect
                        val cur = _nonAudioMediaPreview.value ?: return@collect
                        if (cur.item.id != item.id) return@collect

                        // Jika sudah terikat dengan URI tgstream://, PERTAHANKAN URI tersebut sampai dialog ditutup
                        // agar ExoPlayer memutar secara kontinyu tanpa reload / tersendat.
                        val currentIsTgStream = cur.mediaUri?.scheme == com.example.backup.ProgressiveTelegramDataSource.SCHEME_TG_STREAM
                        val resolvedUri = when {
                            currentIsTgStream -> cur.mediaUri
                            prog.streamUri != null && (cur.mediaUri == null || prog.isCompleted) -> prog.streamUri
                            else -> cur.mediaUri
                        }
                        val nextBuffered = prog.bufferedFraction.coerceIn(0f, 1f)
                        val nextBucket = (nextBuffered * 200f).toInt()
                        val uriChanged = resolvedUri != cur.mediaUri
                        val stateChanged = uriChanged ||
                            lastEmittedBuffering != prog.isBuffering ||
                            lastEmittedCompleted != prog.isCompleted ||
                            lastEmittedVersion != prog.snapshotVersion ||
                            nextBucket != lastEmittedBucket
                        if (!stateChanged) return@collect

                        lastEmittedBucket = nextBucket
                        lastEmittedBuffering = prog.isBuffering
                        lastEmittedCompleted = prog.isCompleted
                        lastEmittedVersion = prog.snapshotVersion

                        _nonAudioMediaPreview.value = cur.copy(
                            mediaUri = resolvedUri,
                            isLoading = false,
                            isBuffering = prog.isBuffering,
                            bufferedBytes = prog.bufferedBytes,
                            bufferedFraction = nextBuffered,
                            bufferedDurationSeconds = prog.bufferedDurationSeconds,
                            requiredBufferSeconds = prog.requiredBufferSeconds,
                            loadedSnapshotFraction = if (prog.isCompleted) 1f else prog.snapshotFraction.coerceIn(0f, 1f),
                            snapshotVersion = prog.snapshotVersion,
                            isCompleted = prog.isCompleted
                        )
                    }
                }
            }

            val res = locator.orchestrator.prepareItemForPreviewOrOpen(item, isUserInteractive = true)
            refreshPreviewCacheSize()
            if (!isActive) return@launch
            res.onSuccess { prepared ->
                if (!isActive) return@launch
                val cur = _nonAudioMediaPreview.value
                val keepExistingTgStream = cur?.mediaUri?.scheme == com.example.backup.ProgressiveTelegramDataSource.SCHEME_TG_STREAM
                _nonAudioMediaPreview.value = InAppMediaPreviewState(
                    item = item,
                    mediaUri = if (keepExistingTgStream) cur?.mediaUri else prepared.uri,
                    isVideo = isVideo,
                    isAudio = false,
                    audioTitle = null,
                    coverFile = initialCover ?: runCatching { locator.orchestrator.getExistingPersistentCoverFile(item) }.getOrNull(),
                    mimeType = prepared.mimeType,
                    isLoading = false,
                    isBuffering = false,
                    bufferedBytes = prepared.localCacheFile?.length() ?: item.sizeBytes,
                    bufferedFraction = 1f,
                    bufferedDurationSeconds = maxOf(cur?.bufferedDurationSeconds ?: 0, requiredBufferSec),
                    requiredBufferSeconds = requiredBufferSec,
                    isStreamedFromTelegram = prepared.isStreamedFromTelegram,
                    errorMessage = null,
                    loadedSnapshotFraction = 1f,
                    snapshotVersion = maxOf(cur?.snapshotVersion ?: 1, 1),
                    isCompleted = true
                )
            }.onFailure { err ->
                if (!isActive) return@launch
                _nonAudioMediaPreview.value = InAppMediaPreviewState(
                    item = item,
                    mediaUri = null,
                    isVideo = isVideo,
                    isAudio = false,
                    audioTitle = null,
                    coverFile = initialCover,
                    mimeType = item.mimeType,
                    isLoading = false,
                    isBuffering = false,
                    bufferedFraction = 0f,
                    errorMessage = err.message ?: "Gagal memuat pratinjau media.",
                    loadedSnapshotFraction = 0f,
                    snapshotVersion = 0,
                    isCompleted = false
                )
            }
        }
    }

    /**
     * Meminta pengunduhan prioritas pada menit/posisi yang diminta pengguna saat memutar video atau musik.
     */
    fun requestMediaPreviewSeek(targetFraction: Float) {
        val current = _nonAudioMediaPreview.value
        if (current != null) {
            val clamped = targetFraction.coerceIn(0f, 1f)
            if (current.isCompleted) return
            val alreadyBuffered = locator.orchestrator.isSeekTargetBufferedOnDisk(current.item.id, clamped)
            locator.orchestrator.requestPreviewSeekTarget(current.item.id, clamped)
            _nonAudioMediaPreview.value = current.copy(isBuffering = !alreadyBuffered)
        } else if (_isMusicPlayerDialogVisible.value && locator.isMusicEngineInitialized) {
            locator.musicEngine.requestSeekFraction(targetFraction)
        }
    }

    fun closeInAppMediaPreview() {
        val nonAudioItemId = _nonAudioMediaPreview.value?.item?.id
        activePreviewJob?.cancel()
        activePreviewJob = null
        activeStreamObserverJob?.cancel()
        activeStreamObserverJob = null
        if (nonAudioItemId != null) {
            locator.orchestrator.cancelPreviewPreparation(nonAudioItemId)
            locator.orchestrator.clearActiveTransfer(nonAudioItemId)
        }
        val protectedMusicId = if (locator.isMusicEngineInitialized) locator.musicEngine.currentItemId() else null
        locator.orchestrator.cancelAllUserPreviewPreparationsExcept(protectedMusicId)
        BackupForegroundService.dismissCompletionNotification(appContext)
        _nonAudioMediaPreview.value = null
        // Saat dialog pemutar musik ditutup, JANGAN matikan musik: biarkan terus berjalan di background!
        _isMusicPlayerDialogVisible.value = false
    }

    /**
     * Membuka file koleksi (baik yang sudah di-backup maupun belum di-backup) menggunakan aplikasi pihak ketiga
     * yang mendukung di perangkat melalui FileProvider (FLAG_GRANT_READ_URI_PERMISSION).
     */
    fun openItemWithThirdPartyApp(item: BackupItemEntity) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            postMessage("Menyiapkan '${item.displayName}' untuk dibuka...")
            val res = locator.orchestrator.prepareItemForPreviewOrOpen(item)
            res.onSuccess { rawPrepared ->
                val prepared = locator.orchestrator.ensureShareablePreparedMedia(rawPrepared)
                val launched = runCatching {
                    val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(prepared.uri, prepared.mimeType)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    val pm = appContext.packageManager
                    if (viewIntent.resolveActivity(pm) != null) {
                        val chooser = Intent.createChooser(viewIntent, "Buka ${item.displayName} dengan").apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        withContext(kotlinx.coroutines.Dispatchers.Main) {
                            appContext.startActivity(chooser)
                        }
                        true
                    } else {
                        val fallbackIntent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(prepared.uri, "*/*")
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        val chooser = Intent.createChooser(fallbackIntent, "Buka ${item.displayName} dengan").apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        withContext(kotlinx.coroutines.Dispatchers.Main) {
                            appContext.startActivity(chooser)
                        }
                        true
                    }
                }.getOrDefault(false)

                if (!launched) {
                    postMessage("Tidak ditemukan aplikasi pihak ketiga yang mendukung format '${prepared.mimeType}'.")
                    openItemDetail(item)
                }
            }.onFailure { err ->
                postMessage("Gagal membuka file: ${err.message}")
            }
        }
    }

    /**
     * Mencadangkan satu item dari halaman Koleksi yang berstatus Belum Backup (Awan Biru).
     */
    fun backupSingleCollectionItem(item: BackupItemEntity) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val existingInDb = locator.dao.getItemById(item.id)
            if (existingInDb != null) {
                locator.orchestrator.retryJob(existingInDb.id)
                postMessage("'${item.displayName}' dimasukkan ke antrean backup.")
                refreshSystemAndBotState()
                return@launch
            }
            val parsedUri = runCatching { Uri.parse(item.sourceUri) }.getOrNull()
            if (parsedUri != null) {
                enqueueSelectedUris(listOf(parsedUri))
            } else {
                postMessage("URI sumber file tidak valid.")
            }
        }
    }

    /**
     * Membuka dialog konfirmasi penghapusan file pada halaman Koleksi.
     */
    fun requestDeleteCollectionItem(item: BackupItemEntity) {
        _itemPendingDelete.value = item
    }

    fun dismissDeleteCollectionItemDialog() {
        _itemPendingDelete.value = null
    }

    /**
     * Mengeksekusi penghapusan file (baik hapus permanen maupun hapus file lokal di HP saja dengan mempertahankan backup cloud).
     */
    fun confirmDeleteCollectionItem(
        mode: DeleteCollectionMode = DeleteCollectionMode.DELETE_FROM_COLLECTION_AND_DEVICE
    ) {
        val target = _itemPendingDelete.value ?: return
        _itemPendingDelete.value = null
        if (mode == DeleteCollectionMode.DELETE_FROM_COLLECTION_AND_DEVICE) {
            if (_selectedDetailItem.value?.id == target.id) {
                closeItemDetail()
            }
            if (_nonAudioMediaPreview.value?.item?.id == target.id) {
                closeInAppMediaPreview()
            }
            if (locator.isMusicEngineInitialized) {
                locator.musicEngine.handleItemDeleted(target.id)
            }
        }
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val matchingCandidateUris = removeMatchingCandidatesImmediately(listOf(target))
            if (mode == DeleteCollectionMode.DELETE_FROM_COLLECTION_AND_DEVICE && matchingCandidateUris.isNotEmpty()) {
                locator.preferences.markUrisDeletedFromCollection(matchingCandidateUris)
            }
            val res = locator.orchestrator.deleteCollectionItem(target, mode)
            res.onSuccess { outcome ->
                if (!outcome.deletedFromCollection && _selectedDetailItem.value?.id == target.id) {
                    _selectedDetailItem.value = locator.dao.getItemById(target.id)
                }
                postMessage(outcome.summaryMessage)
            }.onFailure { err ->
                postMessage("Gagal menghapus file: ${err.message}")
            }
            refreshDeviceGalleryItems(force = true)
            refreshSystemAndBotState()
        }
    }

    /**
     * Masuk ke mode pemilihan banyak file (Multi-Select) di halaman Koleksi mulai dari item yang ditekan lama.
     */
    fun enterCollectionMultiSelectWithItem(item: BackupItemEntity) {
        _isCollectionMultiSelectMode.value = true
        _selectedCollectionItemIds.value = _selectedCollectionItemIds.value + item.id
    }

    fun toggleCollectionItemSelection(item: BackupItemEntity) {
        val current = _selectedCollectionItemIds.value
        _selectedCollectionItemIds.value = if (item.id in current) {
            current - item.id
        } else {
            current + item.id
        }
    }

    fun selectAllCollectionItems(visibleItems: List<BackupItemEntity>) {
        if (visibleItems.isEmpty()) return
        val visibleIds = visibleItems.mapTo(LinkedHashSet(visibleItems.size)) { it.id }
        val current = _selectedCollectionItemIds.value
        val allVisibleSelected = visibleIds.all { it in current }
        _selectedCollectionItemIds.value = if (allVisibleSelected) {
            current - visibleIds
        } else {
            current + visibleIds
        }
    }

    fun clearCollectionSelection() {
        _isCollectionMultiSelectMode.value = false
        _selectedCollectionItemIds.value = emptySet()
    }

    fun requestBatchDeleteSelectedItems() {
        val selectedIds = _selectedCollectionItemIds.value
        if (selectedIds.isEmpty()) return
        val targets = filteredCatalogItems.value.filter { it.id in selectedIds }
            .ifEmpty { allItems.value.filter { it.id in selectedIds } }
        if (targets.isEmpty()) {
            clearCollectionSelection()
            return
        }
        _itemsPendingBatchDelete.value = targets
    }

    fun dismissBatchDeleteDialog() {
        _itemsPendingBatchDelete.value = emptyList()
    }

    fun confirmBatchDeleteCollectionItems(
        mode: DeleteCollectionMode = DeleteCollectionMode.DELETE_FROM_COLLECTION_AND_DEVICE
    ) {
        val targets = _itemsPendingBatchDelete.value
        if (targets.isEmpty()) return
        _itemsPendingBatchDelete.value = emptyList()
        clearCollectionSelection()
        val targetIds = targets.mapTo(HashSet(targets.size)) { it.id }
        if (mode == DeleteCollectionMode.DELETE_FROM_COLLECTION_AND_DEVICE) {
            if (_selectedDetailItem.value?.id in targetIds) {
                closeItemDetail()
            }
            if (_nonAudioMediaPreview.value?.item?.id in targetIds) {
                closeInAppMediaPreview()
            }
            if (locator.isMusicEngineInitialized) {
                targetIds.forEach { deletedId ->
                    locator.musicEngine.handleItemDeleted(deletedId)
                }
            }
        }
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val matchingCandidateUris = if (mode == DeleteCollectionMode.DELETE_FROM_COLLECTION_AND_DEVICE) {
                removeMatchingCandidatesImmediately(targets)
            } else {
                removeMatchingCandidatesImmediately(
                    targets.filter {
                        it.collectionBadgeState == com.example.data.db.CollectionBackupBadgeState.SUDAH_BACKUP
                    }
                )
            }
            if (mode == DeleteCollectionMode.DELETE_FROM_COLLECTION_AND_DEVICE && matchingCandidateUris.isNotEmpty()) {
                locator.preferences.markUrisDeletedFromCollection(matchingCandidateUris)
            }
            val res = locator.orchestrator.deleteMultipleCollectionItems(targets, mode)
            res.onSuccess { outcome ->
                if (outcome.deletedFromCollectionCount == 0) {
                    val detailId = _selectedDetailItem.value?.id
                    if (detailId != null && detailId in targetIds) {
                        _selectedDetailItem.value = locator.dao.getItemById(detailId)
                    }
                }
                postMessage(outcome.summaryMessage)
            }.onFailure { err ->
                postMessage("Gagal menghapus file terpilih: ${err.message}")
            }
            refreshDeviceGalleryItems(force = true)
            refreshSystemAndBotState()
        }
    }

    private fun removeMatchingCandidatesImmediately(targets: List<BackupItemEntity>): Set<String> {
        if (targets.isEmpty()) return emptySet()
        val targetUris = targets.mapNotNullTo(HashSet()) {
            it.sourceUri.takeIf { uri -> uri.isNotBlank() }
        }
        val targetNameSizeKeys = targets.mapNotNullTo(HashSet()) { item ->
            if (item.displayName.isNotBlank() && item.sizeBytes > 0L) {
                "${item.displayName.lowercase()}_${item.sizeBytes}"
            } else {
                null
            }
        }
        val current = _deviceMediaCandidates.value
        if (current.isEmpty()) return targetUris
        val matchedUris = LinkedHashSet<String>(targetUris)
        val kept = ArrayList<com.example.backup.MediaCandidateSummary>(current.size)
        for (candidate in current) {
            val uriStr = candidate.uri.toString()
            val nameSizeKey = if (candidate.displayName.isNotBlank() && candidate.sizeBytes > 0L) {
                "${candidate.displayName.lowercase()}_${candidate.sizeBytes}"
            } else {
                null
            }
            if (uriStr in targetUris || (nameSizeKey != null && nameSizeKey in targetNameSizeKeys)) {
                matchedUris.add(uriStr)
            } else {
                kept.add(candidate)
            }
        }
        if (kept.size != current.size) {
            _deviceMediaCandidates.value = kept
        }
        return matchedUris
    }

    fun getExistingCoverFile(item: BackupItemEntity): File? {
        return locator.orchestrator.getExistingPersistentCoverFile(item)
    }

    fun isLocalSourceOrPreviewAvailable(item: BackupItemEntity): Boolean {
        return locator.orchestrator.isLocalSourceOrPreviewAvailable(item)
    }

    fun isOriginalLocalFilePresent(item: BackupItemEntity): Boolean {
        return locator.orchestrator.isOriginalLocalFilePresent(item)
    }

    suspend fun ensureCollectionCoverAndPreview(item: BackupItemEntity): File? {
        return locator.orchestrator.ensureCollectionCoverAndPreview(item)
    }

    // File Backup Actions (diurutkan mulai dari file yang lebih lama terlebih dahulu)
    fun enqueueSelectedUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            var addedCount = 0
            // Urutkan file yang dipilih berdasarkan timestamp asli perangkat dari yang paling lama ke yang lebih baru
            val urisSortedOldestFirst = uris
                .mapIndexed { index, uri ->
                    val ts = locator.orchestrator.resolveSourceTimestampMillis(uri) ?: (System.currentTimeMillis() + index)
                    Triple(index, ts, uri)
                }
                .sortedWith(compareBy<Triple<Int, Long, Uri>> { it.second }.thenBy { it.first })

            for ((orderIdx, triple) in urisSortedOldestFirst.withIndex()) {
                val uri = triple.third
                val orderedCreatedAt = triple.second + orderIdx
                when (
                    val outcome = locator.orchestrator.inspectAndEnqueueUri(
                        uri = uri,
                        allowDuplicateOverride = false,
                        triggerQueueImmediately = false,
                        preferredCreatedAtMillis = orderedCreatedAt
                    )
                ) {
                    is EnqueueOutcome.Enqueued -> addedCount++
                    is EnqueueOutcome.DuplicateDetected -> {
                        _duplicateDialogState.value = DuplicateConfirmDialogState(
                            existingItem = outcome.existingItem,
                            candidateUri = outcome.candidateUri,
                            candidateName = outcome.candidateName,
                            candidateSize = outcome.candidateSize,
                            candidateSha256 = outcome.candidateSha256
                        )
                    }
                    is EnqueueOutcome.Rejected -> {
                        postMessage(outcome.reason)
                    }
                }
            }
            if (addedCount > 0) {
                val cfg = locator.tokenStore.getBackupBotConfig()
                if (cfg == null || !cfg.isReadyForDispatch) {
                    postMessage("$addedCount file masuk antrean (urutan terlama lebih dulu). Verifikasikan Tujuan Backup Bot di Pengaturan untuk mulai mengunggah.")
                } else {
                    postMessage("$addedCount file ditambahkan ke antrean backup (mulai dari file terlama).")
                    locator.orchestrator.triggerQueueProcessing(isManualTrigger = true)
                }
            }
            refreshSystemAndBotState()
        }
    }

    fun confirmDuplicateUploadAnyway() {
        val dup = _duplicateDialogState.value ?: return
        _duplicateDialogState.value = null
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val res = locator.orchestrator.inspectAndEnqueueUri(
                uri = dup.candidateUri,
                allowDuplicateOverride = true,
                triggerQueueImmediately = true
            )
            if (res is EnqueueOutcome.Enqueued) {
                postMessage("Salinan '${dup.candidateName}' dimasukkan ke antrean backup.")
            }
        }
    }

    fun dismissDuplicateDialog() {
        _duplicateDialogState.value = null
    }

    fun triggerManualBackupNow() {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            refreshSystemAndBotState()
            val cfg = locator.tokenStore.getBackupBotConfig()
            if (cfg == null || cfg.token.isBlank() || cfg.verifiedChatId == 0L) {
                postMessage("Backup Bot atau ID Tujuan belum dikonfigurasi (BELUM DIKONFIGURASI).")
                return@launch
            }
            if (!cfg.isReadyForDispatch) {
                postMessage("Tujuan Backup berstatus ${cfg.resolvedStatus.displayLabel}. Lakukan Verifikasi Tujuan terlebih dahulu.")
                return@launch
            }
            if (locator.preferences.getSnapshot().autoBackupEnabled) {
                locator.mediaScanner.requestFullReconciliation(
                    source = com.example.backup.ScanTriggerSource.MANUAL,
                    sinceTimestampMillis = 0L,
                    includeAllUnbackedUp = true
                )
            }
            locator.orchestrator.triggerQueueProcessing(isManualTrigger = true)
            postMessage("Memproses antrean backup ke tujuan ID ${cfg.verifiedChatId}...")
        }
    }

    fun retryBackupJob(itemId: String) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            locator.orchestrator.retryJob(itemId)
            refreshSystemAndBotState()
        }
    }

    fun pauseBackupJob(itemId: String) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            locator.orchestrator.pauseSingleJob(itemId)
            refreshSystemAndBotState()
        }
    }

    fun resumeBackupJob(itemId: String) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            locator.orchestrator.resumePausedJob(itemId)
            refreshSystemAndBotState()
        }
    }

    fun cancelBackupJob(itemId: String) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            locator.orchestrator.cancelJob(itemId)
            refreshSystemAndBotState()
        }
    }

    fun clearTransferActivityHistory(onlyFailed: Boolean = false) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val activeIds = activeTransfersMap.value.keys
            val deadTerminalStatuses = listOf(
                com.example.data.db.JobStatus.FAILED.name,
                com.example.data.db.JobStatus.FAILED_PERMANENT.name,
                com.example.data.db.JobStatus.CANCELED.name
            )
            val deadIds = locator.dao.getItemIdsByStatusesWithoutBackup(deadTerminalStatuses)
                .filter { it !in activeIds }
            if (deadIds.isNotEmpty()) {
                deadIds.chunked(200).forEach { chunk ->
                    locator.dao.deletePartsForItemIds(chunk)
                    locator.dao.deleteItemsByIds(chunk)
                }
            }

            if (onlyFailed) {
                val remainingFailedKeys = activityTransferItems.value
                    .filter {
                        it.id !in activeIds &&
                            it.id !in deadIds &&
                            it.canonicalTransferStatus == TransferCanonicalStatus.FAILED
                    }
                    .map { "${it.id}@${it.updatedAt}" }
                if (remainingFailedKeys.isNotEmpty()) {
                    locator.preferences.dismissActivityItemKeys(remainingFailedKeys)
                }
                postMessage("Daftar transfer gagal dibersihkan.")
            } else {
                val maxTerminalTs = allItems.value
                    .filter { isTerminalOrHistoryActivityItem(it) }
                    .maxOfOrNull { maxOf(it.updatedAt, it.backedUpAt ?: 0L) } ?: 0L
                locator.preferences.recordActivityHistoryCleared(
                    maxOf(System.currentTimeMillis(), maxTerminalTs)
                )
                postMessage("Riwayat aktivitas transfer dibersihkan. Koleksi cloud tetap tersimpan aman.")
            }
            refreshSystemAndBotState()
        }
    }

    fun dismissActivityItem(item: BackupItemEntity) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            if (item.id in activeTransfersMap.value.keys) {
                postMessage("Transfer '${item.displayName}' masih berjalan.")
                return@launch
            }
            val isDeadWithoutBackup = item.backedUpAt == null && item.status in setOf(
                com.example.data.db.JobStatus.FAILED.name,
                com.example.data.db.JobStatus.FAILED_PERMANENT.name,
                com.example.data.db.JobStatus.CANCELED.name
            )
            if (isDeadWithoutBackup) {
                locator.dao.deletePartsForItem(item.id)
                locator.dao.deleteItemById(item.id)
            } else {
                locator.preferences.dismissActivityItemKeys(listOf("${item.id}@${item.updatedAt}"))
            }
            postMessage("Item '${item.displayName}' dihapus dari daftar aktivitas.")
            refreshSystemAndBotState()
        }
    }

    fun restoreItem(item: BackupItemEntity) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            postMessage("Mengunduh & memverifikasi file asli '${item.displayName}'...")
            val res = locator.orchestrator.restoreBackedUpFile(item)
            res.onSuccess { path ->
                postMessage("Unduhan selesai & SHA-256 cocok! Disimpan di: $path")
                if (_selectedDetailItem.value?.id == item.id) {
                    val (resolved, parts) = locator.orchestrator.getEffectiveItemAndPartsForDetail(item)
                    _selectedDetailItem.value = resolved
                    _selectedDetailParts.value = parts
                }
            }.onFailure { err ->
                postMessage("Gagal mengunduh file: ${err.message}")
            }
            refreshSystemAndBotState()
        }
    }

    // Old files scanning with user consent
    fun scanOldFilesForPreview() {
        if (_isScanningOldFiles.value) return
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            _isScanningOldFiles.value = true
            try {
                val preview = locator.mediaScanner.requestManualOldFilesPreview(
                    source = com.example.backup.ScanTriggerSource.MANUAL
                )
                _oldFilesPreview.value = preview
                if (preview.candidates.isEmpty()) {
                    postMessage("Tidak ditemukan file lama baru yang belum tercadangkan.")
                }
            } finally {
                _isScanningOldFiles.value = false
            }
        }
    }

    fun dismissOldFilesPreview() {
        _oldFilesPreview.value = null
    }

    fun approveOldFilesBackup() {
        val preview = _oldFilesPreview.value ?: return
        _oldFilesPreview.value = null
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val count = locator.mediaScanner.enqueueApprovedOldFiles(preview.candidates)
            postMessage("$count file lama berhasil dimasukkan ke antrean backup (mulai dari yang terlama).")
        }
    }

    // SAF Monitored Folders
    fun addMonitoredSafFolder(treeUri: Uri) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                appContext.contentResolver.takePersistableUriPermission(
                    treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }.onFailure {
                runCatching {
                    appContext.contentResolver.takePersistableUriPermission(
                        treeUri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
            }
            val name = treeUri.lastPathSegment?.substringAfterLast(':')?.substringAfterLast('/')
                ?.takeIf { it.isNotBlank() } ?: "Folder Pilihan"
            locator.dao.insertMonitoredFolder(
                MonitoredFolderEntity(
                    treeUri = treeUri.toString(),
                    displayName = name,
                    addedAt = System.currentTimeMillis()
                )
            )
            locator.mediaScanner.registerObserversIfNeeded()
            val queuedFromFolder = locator.mediaScanner.requestSafScan(
                explicitTreeUri = treeUri,
                source = com.example.backup.ScanTriggerSource.SAF_SCANNER
            )
            locator.logger.log(
                "INFO",
                "SYSTEM",
                "Folder Pantauan Ditambahkan",
                "Folder SAF: $name | File baru antre: $queuedFromFolder"
            )
            if (locator.preferences.getSnapshot().autoBackupEnabled) {
                com.example.worker.BackupForegroundService.startStandbyWatchService(appContext)
                locator.mediaScanner.requestFullReconciliation(
                    source = com.example.backup.ScanTriggerSource.SAF_SCANNER,
                    sinceTimestampMillis = 0L,
                    includeAllUnbackedUp = true
                )
                locator.orchestrator.triggerQueueProcessing(isManualTrigger = false)
            }
            if (queuedFromFolder > 0) {
                postMessage("Folder '$name' ditambahkan: $queuedFromFolder file langsung dimasukkan ke antrean backup.")
            } else {
                postMessage("Folder '$name' ditambahkan ke pemantauan Auto Backup 24/7.")
            }
            refreshDeviceGalleryItems()
            refreshSystemAndBotState()
        }
    }

    fun removeMonitoredSafFolder(folderId: Long) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            locator.dao.deleteMonitoredFolder(folderId)
            locator.logger.log(
                level = "INFO",
                category = "PENGATURAN",
                title = "Folder Pantauan Dihapus",
                message = "Folder ID $folderId dihapus dari daftar folder yang dipantau 24/7."
            )
            postMessage("Folder dihapus dari daftar pemantauan.")
        }
    }

    // Settings updates: Pastikan sakelar ON/OFF langsung menghentikan atau menjalankan Auto Backup
    fun setAutoBackupEnabled(enabled: Boolean) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            locator.preferences.setAutoBackupEnabled(enabled)
            val s = locator.preferences.getSnapshot()
            BackupSyncWorker.ensurePersistentSchedulesRegistered(
                context = appContext,
                autoBackupEnabled = enabled,
                policyMode = s.networkPolicy,
                triggerSource = "MainBackupViewModel.setAutoBackupEnabled"
            )
            if (enabled) {
                com.example.worker.SystemDiagnosticTracker.record(
                    appContext,
                    eventType = "MONITORING_ENABLED",
                    componentName = "MainBackupViewModel",
                    status = "ENABLED",
                    details = "Auto Backup diaktifkan (ON) oleh pengguna"
                )
                com.example.worker.BackupForegroundService.startStandbyWatchService(appContext)
                locator.mediaScanner.registerObserversIfNeeded()
                locator.mediaScanner.startContinuousBackgroundWatch()
                locator.logger.log(
                    level = "INFO",
                    category = "PENGATURAN",
                    title = "Auto Backup Diaktifkan (ON)",
                    message = "Pemantauan otomatis foto/video/file baru dan pencadangan file yang belum di-backup aktif. Mode jaringan: ${s.networkPolicy.label}."
                )
                postMessage("Auto Backup diaktifkan. Memproses file baru, file dalam proses, dan file yang belum di-backup.")
                locator.mediaScanner.requestMediaScan(
                    source = com.example.backup.ScanTriggerSource.MANUAL
                )
                locator.mediaScanner.requestFullReconciliation(
                    source = com.example.backup.ScanTriggerSource.MANUAL,
                    sinceTimestampMillis = 0L,
                    includeAllUnbackedUp = true
                )
                locator.orchestrator.triggerQueueProcessing(isManualTrigger = false)
                locator.logger.flushPendingLogsToTelegram()
            } else {
                com.example.worker.MediaTriggerJobService.cancelAllLegacySystemJobs(appContext)
                com.example.worker.BootRecoveryReceiver.cancelKeepAliveAlarm(appContext)
                com.example.worker.SystemDiagnosticTracker.record(
                    appContext,
                    eventType = "MONITORING_DISABLED",
                    componentName = "MainBackupViewModel",
                    status = "DISABLED",
                    details = "Auto Backup dimatikan (OFF) oleh pengguna"
                )
                locator.logger.log(
                    level = "INFO",
                    category = "PENGATURAN",
                    title = "Auto Backup Dimatikan (OFF)",
                    message = "Pemantauan latar belakang dan proses pencadangan otomatis dihentikan oleh pengguna."
                )
                locator.mediaScanner.stopContinuousBackgroundWatch()
                locator.orchestrator.pauseActiveAutoBackupJobs()
                postMessage("Auto Backup dimatikan. Semua proses auto backup telah dihentikan.")
                locator.logger.flushPendingLogsToTelegram()
            }
            refreshSystemAndBotState()
        }
    }

    fun updateCategoryPreferences(photos: Boolean? = null, videos: Boolean? = null, documents: Boolean? = null) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            locator.preferences.setCategoryEnabled(photos, videos, documents)
            val s = locator.preferences.getSnapshot()
            locator.logger.log(
                level = "INFO",
                category = "PENGATURAN",
                title = "Kategori Backup Diperbarui",
                message = "Status kategori -> Foto: ${if (s.backupPhotos) "Aktif" else "Nonaktif"}, Video: ${if (s.backupVideos) "Aktif" else "Nonaktif"}, Dokumen/Musik: ${if (s.backupDocuments) "Aktif" else "Nonaktif"}."
            )
            if (s.autoBackupEnabled) {
                locator.mediaScanner.requestFullReconciliation(
                    source = com.example.backup.ScanTriggerSource.MANUAL,
                    sinceTimestampMillis = 0L,
                    includeAllUnbackedUp = true
                )
            }
        }
    }

    fun updateNetworkPolicy(mode: NetworkPolicyMode) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            locator.preferences.setNetworkPolicy(mode)
            val snap = locator.preferences.getSnapshot()
            BackupSyncWorker.ensurePersistentSchedulesRegistered(
                context = appContext,
                autoBackupEnabled = snap.autoBackupEnabled,
                policyMode = mode,
                triggerSource = "MainBackupViewModel.updateNetworkPolicy"
            )
            locator.logger.log("INFO", "PENGATURAN", "Kebijakan Jaringan Diubah", "Mode aktif: ${mode.label}")
            if (snap.autoBackupEnabled) {
                locator.orchestrator.triggerQueueProcessing(isManualTrigger = false)
            }
            refreshSystemAndBotState()
        }
    }

    fun updateUploadSpeedMode(mode: UploadSpeedMode) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            locator.preferences.setUploadSpeedMode(mode)
            locator.backupClient.applySpeedMode(mode)
            locator.orchestrator.notifyConcurrencyOrSpeedConfigChanged()
            locator.logger.log(
                level = "INFO",
                category = "PENGATURAN",
                title = "Kecepatan Upload Diubah: ${mode.label}",
                message = "Buffer I/O: ${mode.ioBufferSizeBytes / 1024} KB | Jeda bagian: ${mode.interChunkDelayMs} ms | Jeda file: ${mode.interItemDelayMs} ms."
            )
            postMessage("Kecepatan upload diatur ke mode ${mode.label}.")
        }
    }

    fun updateMaxConcurrentUploads(concurrency: Int) {
        val clamped = concurrency.coerceIn(1, 5)
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            locator.preferences.setMaxConcurrentUploads(clamped)
            locator.orchestrator.notifyConcurrencyOrSpeedConfigChanged()
            locator.logger.log(
                level = "INFO",
                category = "PENGATURAN",
                title = "Performa Upload Diubah: $clamped File Bersamaan",
                message = "Batas jumlah upload bersamaan diperbarui ke $clamped file tanpa menghentikan transfer yang sedang berjalan."
            )
            postMessage("Jumlah upload bersamaan diatur ke $clamped file.")
        }
    }

    fun updateDeviceConstraints(
        deferLargeOnCellular: Boolean? = null,
        requireCharging: Boolean? = null,
        pauseOnLowBattery: Boolean? = null
    ) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            locator.preferences.setConstraints(deferLargeOnCellular, requireCharging, pauseOnLowBattery)
            val s = locator.preferences.getSnapshot()
            locator.logger.log(
                level = "INFO",
                category = "PENGATURAN",
                title = "Batasan Perangkat Diperbarui",
                message = "Tunda file besar di seluler: ${if (s.deferLargeFilesOnCellular) "Ya" else "Tidak"}, Wajib dicas: ${if (s.requireCharging) "Ya" else "Tidak"}, Jeda saat baterai lemah: ${if (s.pauseOnLowBattery) "Ya" else "Tidak"}."
            )
        }
    }

    fun setForwardLogsToTelegram(enabled: Boolean) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            locator.preferences.setForwardLogsToTelegram(enabled)
            locator.logger.log(
                level = "INFO",
                category = "PENGATURAN",
                title = "Pengiriman Log ke Bot Telegram",
                message = "Status penerusan log ke bot log Telegram: ${if (enabled) "AKTIF (24/7)" else "NONAKTIF"}."
            )
            if (enabled) {
                locator.logger.flushPendingLogsToTelegram()
            }
        }
    }

    fun setChunkSizeMiB(sizeMiB: Int) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            locator.preferences.setChunkSizeMiB(sizeMiB)
            locator.logger.log(
                level = "INFO",
                category = "PENGATURAN",
                title = "Ukuran Bagian File Diubah: $sizeMiB MiB",
                message = "File lebih besar dari $sizeMiB MiB akan dipecah secara otomatis sebelum diunggah."
            )
            postMessage("Batas ukuran per bagian diatur ke $sizeMiB MiB.")
        }
    }

    fun setDarkThemeMode(mode: String) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            locator.preferences.setDarkThemeMode(mode)
            locator.logger.log(
                level = "INFO",
                category = "PENGATURAN",
                title = "Tema Aplikasi Diubah",
                message = "Mode tema baru: $mode"
            )
        }
    }

    fun setThemeColorPreset(preset: String) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            locator.preferences.setThemeColorPreset(preset)
            val resolved = com.example.ui.theme.LiquidColorPreset.fromNameOrDefault(preset)
            locator.logger.log(
                level = "INFO",
                category = "PENGATURAN",
                title = "Palet Warna Diubah: ${resolved.displayName}",
                message = "Perpaduan warna Liquid Glass diubah ke ${resolved.displayName} (${resolved.pairLabel})."
            )
        }
    }

    fun clearPreviewCacheManual() {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val (deletedCount, freedBytes) = locator.orchestrator.clearPreviewCacheNow(isAutoTriggered = false)
            _previewCacheSizeBytes.value = locator.orchestrator.calculatePreviewCacheSizeBytes()
            val formattedSize = com.example.backup.BackupAndRestoreOrchestrator.formatBytes(freedBytes)
            locator.logger.log(
                level = "SUCCESS",
                category = "CACHE",
                title = "Cache Pratinjau Dibersihkan Manual",
                message = "Membersihkan $deletedCount file cache lama, membebaskan total $formattedSize memori penyimpanan."
            )
            postMessage("Cache pratinjau berhasil dihapus ($deletedCount file, $formattedSize dibebaskan).")
        }
    }

    fun updateAutoClearCacheInterval(interval: AutoClearCacheInterval) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            locator.preferences.setAutoClearCacheInterval(interval)
            locator.logger.log(
                level = "INFO",
                category = "CACHE",
                title = "Penghapus Cache Otomatis Diatur: ${interval.label}",
                message = if (interval == AutoClearCacheInterval.OFF) {
                    "Penghapus cache pratinjau otomatis dimatikan."
                } else {
                    "Cache pratinjau foto/video/musik akan dibersihkan otomatis setiap ${interval.label}."
                }
            )
            postMessage("Penghapus cache otomatis diatur ke: ${interval.label}")
        }
    }

    // Catalog Export / Import / Snapshot
    fun exportCatalogToUri(uri: Uri) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val res = locator.catalogManager.exportCatalogToUri(uri)
            res.onSuccess { count ->
                postMessage("Katalog ($count item) berhasil diekspor ke file JSON.")
            }.onFailure { err ->
                postMessage("Gagal mengekspor katalog: ${err.message}")
            }
        }
    }

    fun importCatalogFromUri(uri: Uri) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val res: Result<CatalogImportSummary> = locator.catalogManager.importCatalogFromUri(uri)
            res.onSuccess { summary ->
                postMessage(
                    "Impor selesai: ${summary.importedItems} file baru ditambahkan, ${summary.skippedItems} duplikat dilewati."
                )
            }.onFailure { err ->
                postMessage("Gagal mengimpor katalog: ${err.message}")
            }
        }
    }

    fun sendCatalogSnapshotToTelegram() {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            postMessage("Mengirim snapshot katalog JSON ke tujuan Backup Bot...")
            val res = locator.catalogManager.uploadCatalogSnapshotToTelegram()
            res.onSuccess {
                postMessage("Snapshot katalog berhasil dikirim ke tujuan Backup Bot di Telegram!")
                refreshSystemAndBotState()
            }.onFailure { err ->
                postMessage("Gagal mengirim snapshot katalog: ${err.message}")
                refreshSystemAndBotState()
            }
        }
    }

    fun flushLogsNow() {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val logCfg = locator.tokenStore.getLoggingBotConfig()
            if (logCfg == null || !logCfg.isReadyForDispatch) {
                postMessage("Logging Bot atau Group ID tujuan log belum diverifikasi (${logCfg?.resolvedStatus?.displayLabel ?: "BELUM DIKONFIGURASI"}).")
                return@launch
            }
            val ok = locator.logger.flushPendingLogsToTelegram()
            refreshSystemAndBotState()
            if (ok) {
                postMessage("Log aktivitas berhasil dikirim ke grup tujuan (${logCfg.verifiedChatId}).")
            } else {
                postMessage("Gagal mengirim log ke grup tujuan. Periksa status Logging Bot.")
            }
        }
    }

    fun clearLocalLogs() {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            locator.logger.markClearedNow()
            locator.dao.clearAllLogs()
            postMessage("Log aktivitas lokal dibersihkan.")
        }
    }

    // Modal Pairing Autentik (Opsional untuk memvalidasi kepemilikan Telegram User ID via PIN)
    fun openBotPairingModal(isForBackupBot: Boolean) {
        pairingPollJob?.cancel()
        val form = if (isForBackupBot) _backupBotForm.value else _loggingBotForm.value
        _pairingDialogState.value = PairingDialogUiState(
            isOpen = true,
            isForBackupBot = isForBackupBot,
            rawTokenInput = form.tokenInput,
            rawTargetChatIdInput = form.targetChatIdInput,
            statusMessage = "Gunakan sesi Pairing PIN untuk memvalidasi kepemilikan Telegram User ID secara autentik."
        )
    }

    fun closeBotPairingModal() {
        pairingPollJob?.cancel()
        _pairingDialogState.value = PairingDialogUiState(isOpen = false)
    }

    fun updatePairingTokenInput(token: String) {
        _pairingDialogState.value = _pairingDialogState.value.copy(
            rawTokenInput = token,
            errorMessage = null,
            webhookConflictUrl = null
        )
    }

    fun updatePairingTargetIdInput(targetId: String) {
        _pairingDialogState.value = _pairingDialogState.value.copy(
            rawTargetChatIdInput = targetId,
            errorMessage = null
        )
    }

    fun validateBotTokenAndStartPairing() {
        val current = _pairingDialogState.value
        if (current.isBusy) return
        pairingPollJob?.cancel()

        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            _pairingDialogState.value = current.copy(
                isBusy = true,
                errorMessage = null,
                webhookConflictUrl = null,
                statusMessage = "Memeriksa getMe dan getWebhookInfo ke Telegram API..."
            )

            val expectedTargetId = if (current.rawTargetChatIdInput.isNotBlank()) {
                val parsed = locator.pairingManager.parseTargetIdOrNull(current.rawTargetChatIdInput)
                if (parsed == null) {
                    _pairingDialogState.value = _pairingDialogState.value.copy(
                        isBusy = false,
                        errorMessage = "Format ID Tujuan ('${current.rawTargetChatIdInput}') tidak valid.",
                        statusMessage = ""
                    )
                    return@launch
                }
                parsed
            } else null

            when (val step = locator.pairingManager.validateBotToken(current.rawTokenInput, current.isForBackupBot)) {
                is PairingStepResult.ValidationFailed -> {
                    _pairingDialogState.value = _pairingDialogState.value.copy(
                        isBusy = false,
                        errorMessage = step.reason,
                        statusMessage = ""
                    )
                }
                is PairingStepResult.WebhookConflict -> {
                    _pairingDialogState.value = _pairingDialogState.value.copy(
                        isBusy = false,
                        validatedIdentity = step.identity,
                        webhookConflictUrl = step.webhookUrl,
                        errorMessage = "Webhook aktif terdeteksi pada @${step.identity.username}. Aplikasi tidak menghapus webhook secara diam-diam."
                    )
                }
                is PairingStepResult.BotValidated -> {
                    if (step.webhookInfo.url.isNotBlank()) {
                        _pairingDialogState.value = _pairingDialogState.value.copy(
                            isBusy = false,
                            validatedIdentity = step.identity,
                            webhookConflictUrl = step.webhookInfo.url,
                            errorMessage = "Bot @${step.identity.username} memiliki webhook aktif (${step.webhookInfo.url}). Gunakan tombol 'Verifikasi Tujuan' langsung di halaman Pengaturan tanpa polling getUpdates."
                        )
                        return@launch
                    }

                    _pairingDialogState.value = _pairingDialogState.value.copy(
                        isBusy = false,
                        validatedIdentity = step.identity,
                        verificationPin = step.verificationCode,
                        isListeningForStart = true,
                        statusMessage = "Bot @${step.identity.username} valid! Kirim kode ${step.verificationCode} dari akun Telegram Anda ke bot."
                    )
                    startShortPairingSession(
                        token = current.rawTokenInput,
                        identity = step.identity,
                        pin = step.verificationCode,
                        isForBackupBot = current.isForBackupBot,
                        expectedTargetId = expectedTargetId
                    )
                }
                else -> Unit
            }
        }
    }

    private fun startShortPairingSession(
        token: String,
        identity: TelegramBotIdentity,
        pin: String,
        isForBackupBot: Boolean,
        expectedTargetId: Long?
    ) {
        pairingPollJob?.cancel()
        pairingPollJob = viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            var offset: Long? = null
            val maxAttempts = 12
            for (attempt in 1..maxAttempts) {
                if (!isActive || !_pairingDialogState.value.isOpen) break

                val (res, nextOffset) = locator.pairingManager.pollAndVerifyPairing(
                    rawToken = token,
                    identity = identity,
                    expectedPin = pin,
                    isForBackupBot = isForBackupBot,
                    expectedTargetChatId = expectedTargetId,
                    lastOffset = offset
                )
                offset = nextOffset

                when (res) {
                    is PairingStepResult.PairedSuccess -> {
                        val roleName = if (isForBackupBot) "Backup Bot" else "Logging Bot"
                        locator.logger.log(
                            level = "SUCCESS",
                            category = "PAIRING",
                            title = "$roleName Pairing Autentik Berhasil (@${res.config.botUsername})",
                            message = "Chat ID: ${res.config.verifiedChatId} | User ID Tervalidasi: ${res.config.verifiedUserId}"
                        )
                        if (isForBackupBot) {
                            _backupBotForm.value = createInitialBotForm(isBackupBot = true)
                            locator.preferences.setAutoBackupEnabled(true)
                            locator.startBackgroundAutoBackupEngine()
                            locator.mediaScanner.requestMediaScan(
                                source = com.example.backup.ScanTriggerSource.RECOVERY
                            )
                            locator.mediaScanner.requestFullReconciliation(
                                source = com.example.backup.ScanTriggerSource.RECOVERY,
                                sinceTimestampMillis = 0L,
                                includeAllUnbackedUp = true
                            )
                            locator.orchestrator.triggerQueueProcessing(isManualTrigger = false)
                            locator.logger.flushPendingLogsToTelegram()
                        } else {
                            _loggingBotForm.value = createInitialBotForm(isBackupBot = false)
                            locator.logger.flushPendingLogsToTelegram()
                        }
                        refreshSystemAndBotState()
                        _pairingDialogState.value = PairingDialogUiState(isOpen = false)
                        postMessage("$roleName (@${res.config.botUsername}) berhasil di-pair & identitas pemilik tervalidasi!")
                        return@launch
                    }
                    is PairingStepResult.WaitingForStartMessage -> {
                        _pairingDialogState.value = _pairingDialogState.value.copy(
                            isListeningForStart = true,
                            statusMessage = "${res.hintMessage} (Menunggu pesan... percobaan $attempt/$maxAttempts)"
                        )
                    }
                    is PairingStepResult.ValidationFailed -> {
                        _pairingDialogState.value = _pairingDialogState.value.copy(
                            isListeningForStart = false,
                            errorMessage = res.reason
                        )
                        return@launch
                    }
                    else -> Unit
                }
                delay(1500L)
            }

            if (_pairingDialogState.value.isOpen && _pairingDialogState.value.isListeningForStart) {
                _pairingDialogState.value = _pairingDialogState.value.copy(
                    isListeningForStart = false,
                    errorMessage = "Waktu sesi pairing habis (60 detik). Pastikan Anda mengirim kode $pin dari akun yang sesuai."
                )
            }
        }
    }

    fun disconnectBot(isForBackupBot: Boolean) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            if (isForBackupBot) {
                locator.tokenStore.clearBackupBotConfig()
                _backupBotForm.value = createInitialBotForm(isBackupBot = true)
                locator.logger.log("WARN", "PAIRING", "Backup Bot Diputuskan", "Token dan tujuan dihapus dari penyimpanan terenkripsi.")
            } else {
                locator.tokenStore.clearLoggingBotConfig()
                _loggingBotForm.value = createInitialBotForm(isBackupBot = false)
                locator.logger.log("WARN", "PAIRING", "Logging Bot Diputuskan", "Token dan Group ID dihapus dari penyimpanan terenkripsi.")
            }
            refreshSystemAndBotState()
            postMessage("Konfigurasi bot telah dihapus dengan aman.")
        }
    }

    companion object {
        private fun statusPriority(status: String): Int = when (status) {
            com.example.data.db.JobStatus.COMPLETED.name,
            com.example.data.db.JobStatus.RESTORED.name,
            com.example.data.db.JobStatus.RESTORING.name -> 3

            com.example.data.db.JobStatus.WAITING.name,
            com.example.data.db.JobStatus.UPLOADING.name,
            com.example.data.db.JobStatus.DOWNLOADING.name,
            com.example.data.db.JobStatus.ASSEMBLING.name,
            com.example.data.db.JobStatus.VERIFYING.name,
            com.example.data.db.JobStatus.PARTIAL.name,
            com.example.data.db.JobStatus.PAUSED.name,
            com.example.data.db.JobStatus.QUEUED.name,
            com.example.data.db.JobStatus.DISCOVERED.name,
            com.example.data.db.JobStatus.WAITING_NETWORK.name,
            com.example.data.db.JobStatus.RETRY_WAIT.name,
            com.example.data.db.JobStatus.FAILED_RETRYABLE.name,
            com.example.data.db.JobStatus.FAILED.name -> 2

            else -> 1
        }

        /**
         * Menggabungkan seluruh file di perangkat (walau belum di-backup) dengan data backup di database,
         * menetapkan status visual (Centang Hijau / Jam Oranye / Awan Biru), serta mengurutkan dari
         * yang terbaru hingga terlama (default) persis seperti tata letak Galeri bawaan.
         */
        fun mergeFilterAndSortCollectionItems(
            dbItems: List<BackupItemEntity>,
            deviceCandidates: List<com.example.backup.MediaCandidateSummary>,
            tab: CollectionTab,
            query: String,
            sort: SortOption,
            deletedHiddenUris: Set<String> = emptySet(),
            deletedLocalOnlyUris: Set<String> = emptySet()
        ): List<BackupItemEntity> {
            val visibleDbItems = dbItems.filter { it.sourceUri !in deletedHiddenUris }
            val dbByUri = LinkedHashMap<String, BackupItemEntity>()
            val dbByNameAndSize = LinkedHashMap<String, BackupItemEntity>()

            for (item in visibleDbItems) {
                val existingUri = dbByUri[item.sourceUri]
                if (existingUri == null || statusPriority(item.status) > statusPriority(existingUri.status)) {
                    dbByUri[item.sourceUri] = item
                }
                val nameSizeKey = "${item.displayName.lowercase()}_${item.sizeBytes}"
                val existingKey = dbByNameAndSize[nameSizeKey]
                if (existingKey == null || statusPriority(item.status) > statusPriority(existingKey.status)) {
                    dbByNameAndSize[nameSizeKey] = item
                }
            }

            val mergedById = LinkedHashMap<String, BackupItemEntity>()
            val keyToMergedId = LinkedHashMap<String, String>()

            fun tryAddOrUpdateItem(item: BackupItemEntity) {
                val nameSizeKey = if (item.displayName.isNotBlank() && item.sizeBytes > 0L) {
                    "${item.displayName.lowercase()}_${item.sizeBytes}"
                } else null

                val hashKey = if (item.sha256.isNotBlank() && item.sizeBytes > 0L) {
                    "${item.sha256}_${item.sizeBytes}"
                } else null

                val existingId = (hashKey?.let { keyToMergedId[it] }) ?: (nameSizeKey?.let { keyToMergedId[it] })
                if (existingId != null) {
                    val existingItem = mergedById[existingId]
                    if (existingItem != null) {
                        if (statusPriority(item.status) > statusPriority(existingItem.status)) {
                            mergedById.remove(existingId)
                            mergedById[item.id] = item
                            nameSizeKey?.let { keyToMergedId[it] = item.id }
                            hashKey?.let { keyToMergedId[it] = item.id }
                        }
                        return
                    }
                }

                mergedById[item.id] = item
                nameSizeKey?.let { keyToMergedId[it] = item.id }
                hashKey?.let { keyToMergedId[it] = item.id }
            }

            val uniqueCandidates = deviceCandidates.distinctBy { candidate ->
                if (candidate.sizeBytes > 0L && candidate.displayName.isNotBlank()) {
                    "${candidate.displayName.lowercase()}_${candidate.sizeBytes}"
                } else {
                    candidate.uri.toString()
                }
            }

            // 1. Proses seluruh file perangkat unik agar tata letak sama persis seperti membuka Galeri
            for (candidate in uniqueCandidates) {
                val uriStr = candidate.uri.toString()
                if (uriStr in deletedHiddenUris || uriStr in deletedLocalOnlyUris) {
                    continue
                }
                val nameSizeKey = "${candidate.displayName.lowercase()}_${candidate.sizeBytes}"
                val matchedDb = dbByUri[uriStr] ?: dbByNameAndSize[nameSizeKey]

                if (matchedDb != null) {
                    val effectiveCreated = if (candidate.dateAddedMillis > 0L) {
                        if (matchedDb.createdAt in 1L until candidate.dateAddedMillis) {
                            matchedDb.createdAt
                        } else {
                            candidate.dateAddedMillis
                        }
                    } else {
                        matchedDb.createdAt
                    }
                    val resolvedDescriptor = com.example.backup.UniversalFileFormatResolver.resolve(
                        rawFileName = matchedDb.displayName,
                        reportedMimeType = matchedDb.mimeType
                    )
                    val resolvedCategory = if (resolvedDescriptor.backupCategory == com.example.data.db.BackupCategory.MUSIC) {
                        com.example.data.db.BackupCategory.MUSIC.name
                    } else {
                        matchedDb.category
                    }
                    val liveSourceUri = if (
                        !matchedDb.sourceUri.startsWith("deleted_local://") &&
                        matchedDb.sourceUri !in deletedLocalOnlyUris &&
                        uriStr.isNotBlank()
                    ) {
                        uriStr
                    } else {
                        matchedDb.sourceUri
                    }
                    tryAddOrUpdateItem(
                        matchedDb.copy(
                            sourceUri = liveSourceUri,
                            category = resolvedCategory,
                            createdAt = effectiveCreated
                        )
                    )
                } else {
                    val descriptor = com.example.backup.UniversalFileFormatResolver.resolve(
                        rawFileName = candidate.displayName,
                        reportedMimeType = candidate.mimeType
                    )
                    val syntheticId = "device_${candidate.displayName.lowercase().hashCode().toUInt().toString(16)}_${candidate.sizeBytes}"
                    val ts = if (candidate.dateAddedMillis > 0L) candidate.dateAddedMillis else 0L
                    tryAddOrUpdateItem(
                        BackupItemEntity(
                            id = syntheticId,
                            sourceUri = uriStr,
                            displayName = descriptor.preservedFileName,
                            mimeType = descriptor.resolvedMimeType,
                            category = descriptor.backupCategory.name,
                            sizeBytes = candidate.sizeBytes,
                            sha256 = "",
                            status = com.example.data.db.JobStatus.NOT_BACKED_UP.name,
                            totalParts = 1,
                            uploadedParts = 0,
                            uploadedBytes = 0L,
                            botId = 0L,
                            targetChatId = 0L,
                            createdAt = ts,
                            updatedAt = ts,
                            backedUpAt = null
                        )
                    )
                }
            }

            // 2. Tambahkan juga item dari database yang tidak ada lagi di perangkat lokal (misal sudah dihapus dari memori HP tapi masih ada di backup Telegram)
            for (dbItem in visibleDbItems) {
                // Jika daftar kandidat perangkat aktif tersedia namun item DB ini berstatus NOT_BACKED_UP (belum pernah di-backup ke cloud)
                // dan sudah tidak ada di daftar file perangkat, abaikan agar file yang baru dihapus dari HP tidak muncul tiba-tiba di atas Koleksi.
                if (
                    uniqueCandidates.isNotEmpty() &&
                    dbItem.backedUpAt == null &&
                    dbItem.uploadedParts == 0 &&
                    (
                        dbItem.status == com.example.data.db.JobStatus.NOT_BACKED_UP.name ||
                            (dbItem.status == com.example.data.db.JobStatus.FAILED_PERMANENT.name &&
                                dbItem.lastError?.contains("dihapus", ignoreCase = true) == true)
                        )
                ) {
                    continue
                }
                val resolvedDescriptor = com.example.backup.UniversalFileFormatResolver.resolve(
                    rawFileName = dbItem.displayName,
                    reportedMimeType = dbItem.mimeType
                )
                val resolvedCategory = if (resolvedDescriptor.backupCategory == com.example.data.db.BackupCategory.MUSIC) {
                    com.example.data.db.BackupCategory.MUSIC.name
                } else {
                    dbItem.category
                }
                tryAddOrUpdateItem(dbItem.copy(category = resolvedCategory))
            }

            val rawMerged = mergedById.values.filter {
                !com.example.backup.MediaDetectionAndScanner.isThumbnailOrCameraArtifact(it.displayName, it.sourceUri)
            }
            val mediaGroups = LinkedHashMap<String, MutableList<BackupItemEntity>>()
            val allMerged = ArrayList<BackupItemEntity>(rawMerged.size)
            for (item in rawMerged) {
                val isPhotoOrVideo = item.category == com.example.data.db.BackupCategory.PHOTO.name ||
                    item.category == com.example.data.db.BackupCategory.VIDEO.name
                if (isPhotoOrVideo && !item.allowDuplicateOverride && item.displayName.isNotBlank()) {
                    val key = item.displayName.trim().lowercase()
                    mediaGroups.getOrPut(key) { mutableListOf() }.add(item)
                } else {
                    allMerged.add(item)
                }
            }
            for ((_, group) in mediaGroups) {
                if (group.size == 1) {
                    allMerged.add(group[0])
                } else {
                    val bestItem = group.maxWithOrNull(
                        compareBy<BackupItemEntity> { statusPriority(it.status) }
                            .thenBy { it.sizeBytes }
                            .thenBy { it.createdAt }
                    ) ?: group[0]
                    allMerged.add(bestItem)
                }
            }

            val byTab = when (tab) {
                CollectionTab.ALL -> allMerged
                CollectionTab.PHOTO -> allMerged.filter { it.category == "PHOTO" }
                CollectionTab.VIDEO -> allMerged.filter { it.category == "VIDEO" }
                CollectionTab.FILE -> allMerged.filter { it.category == "FILE" }
                CollectionTab.MUSIC -> allMerged.filter { it.category == "MUSIC" }
            }

            val bySearch = if (query.isBlank()) {
                byTab
            } else {
                val q = query.trim().removePrefix(".")
                byTab.filter { item ->
                    if (item.displayName.contains(q, ignoreCase = true) ||
                        item.sha256.contains(q, ignoreCase = true) ||
                        item.mimeType.contains(q, ignoreCase = true)
                    ) {
                        true
                    } else {
                        val descriptor = com.example.backup.UniversalFileFormatResolver.resolve(
                            rawFileName = item.displayName,
                            reportedMimeType = item.mimeType
                        )
                        descriptor.extension.equals(q, ignoreCase = true) ||
                            descriptor.badgeText.contains(q, ignoreCase = true) ||
                            descriptor.formatFamily.displayLabel.contains(q, ignoreCase = true)
                    }
                }
            }

            return when (sort) {
                SortOption.NEWEST -> bySearch.sortedWith(
                    compareByDescending<BackupItemEntity> {
                        if (it.createdAt > 0L) it.createdAt else (it.backedUpAt ?: it.updatedAt)
                    }.thenByDescending { it.id }
                )
                SortOption.OLDEST -> bySearch.sortedWith(
                    compareBy<BackupItemEntity> {
                        if (it.createdAt > 0L) it.createdAt else (it.backedUpAt ?: it.updatedAt)
                    }.thenBy { it.id }
                )
                SortOption.SIZE_DESC -> bySearch.sortedByDescending { it.sizeBytes }
                SortOption.SIZE_ASC -> bySearch.sortedBy { it.sizeBytes }
                SortOption.NAME_ASC -> bySearch.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.displayName })
            }
        }

        private const val MAX_RECENT_COMPLETED_ACTIVITY_ITEMS = 100

        private val ACTIVITY_ALWAYS_VISIBLE_STATUSES = setOf(
            com.example.data.db.JobStatus.NOT_BACKED_UP.name,
            com.example.data.db.JobStatus.DISCOVERED.name,
            com.example.data.db.JobStatus.WAITING.name,
            com.example.data.db.JobStatus.QUEUED.name,
            com.example.data.db.JobStatus.WAITING_NETWORK.name,
            com.example.data.db.JobStatus.UPLOADING.name,
            com.example.data.db.JobStatus.DOWNLOADING.name,
            com.example.data.db.JobStatus.ASSEMBLING.name,
            com.example.data.db.JobStatus.PARTIAL.name,
            com.example.data.db.JobStatus.PAUSED.name,
            com.example.data.db.JobStatus.VERIFYING.name,
            com.example.data.db.JobStatus.RESTORING.name
        )

        private fun isTerminalOrHistoryActivityItem(item: BackupItemEntity): Boolean {
            if (item.status in ACTIVITY_ALWAYS_VISIBLE_STATUSES) return false
            if (item.status == com.example.data.db.JobStatus.RETRY_WAIT.name) {
                if (item.lastError?.contains("dijeda", ignoreCase = true) == true ||
                    item.lastError?.contains("dimatikan", ignoreCase = true) == true
                ) {
                    return false
                }
                return item.retryCount > 0 || !item.lastError.isNullOrBlank()
            }
            return item.status in setOf(
                com.example.data.db.JobStatus.COMPLETED.name,
                com.example.data.db.JobStatus.RESTORED.name,
                com.example.data.db.JobStatus.FAILED.name,
                com.example.data.db.JobStatus.FAILED_RETRYABLE.name,
                com.example.data.db.JobStatus.FAILED_PERMANENT.name,
                com.example.data.db.JobStatus.CANCELED.name
            )
        }

        fun filterItemsForTransferActivity(
            items: List<BackupItemEntity>,
            activeTransferIds: Set<String> = emptySet(),
            clearedBeforeMillis: Long = 0L,
            dismissedItemKeys: Set<String> = emptySet(),
            maxRecentCompleted: Int = MAX_RECENT_COMPLETED_ACTIVITY_ITEMS
        ): List<BackupItemEntity> {
            val deduplicated = items.distinctBy { item ->
                if (item.allowDuplicateOverride) {
                    item.id
                } else if (item.sha256.isNotBlank() && item.sizeBytes > 0L) {
                    "${item.sha256}:${item.sizeBytes}"
                } else if (item.sourceUri.isNotBlank()) {
                    item.sourceUri
                } else {
                    item.id
                }
            }

            val nonCompleted = ArrayList<BackupItemEntity>()
            val completedHistory = ArrayList<BackupItemEntity>()

            for (item in deduplicated) {
                val isActivelyTransferring = item.id in activeTransferIds
                val isHistoryItem = !isActivelyTransferring && isTerminalOrHistoryActivityItem(item)
                if (isHistoryItem) {
                    val eventTs = maxOf(item.updatedAt, item.backedUpAt ?: 0L)
                    if (clearedBeforeMillis > 0L && eventTs <= clearedBeforeMillis) {
                        continue
                    }
                    if ("${item.id}@${item.updatedAt}" in dismissedItemKeys) {
                        continue
                    }
                }

                val isCompletedStatus = !isActivelyTransferring && (
                    item.status == com.example.data.db.JobStatus.COMPLETED.name ||
                        item.status == com.example.data.db.JobStatus.RESTORED.name
                    )
                if (isCompletedStatus) {
                    completedHistory.add(item)
                } else {
                    nonCompleted.add(item)
                }
            }

            val boundedCompleted = completedHistory
                .sortedByDescending { maxOf(it.updatedAt, it.backedUpAt ?: 0L) }
                .take(maxRecentCompleted.coerceAtLeast(0))

            return buildList(nonCompleted.size + boundedCompleted.size) {
                addAll(nonCompleted)
                addAll(boundedCompleted)
            }
        }
    }

    override fun onCleared() {
        if (locator.isOrchestratorInitialized) {
            val activeMusicId = if (locator.isMusicEngineInitialized) {
                locator.musicEngine.currentItemId()
            } else null
            locator.orchestrator.cancelAllUserPreviewPreparationsExcept(activeMusicId)
        }
        super.onCleared()
    }
}
