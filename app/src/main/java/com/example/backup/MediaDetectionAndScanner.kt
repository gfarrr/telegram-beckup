package com.example.backup

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import com.example.data.db.BackupCategory
import com.example.data.db.BackupDao
import com.example.data.db.BackupItemEntity
import com.example.data.db.BackupUriStatusSummary
import com.example.data.db.JobStatus
import com.example.data.db.MonitoredFolderEntity
import com.example.data.db.SafDocumentMetadataEntity
import com.example.data.prefs.AppPreferencesRepository
import com.example.data.prefs.MediaStoreVolumeCheckpoint
import com.example.logging.ActivityLogger
import com.example.security.SecureTokenStore
import com.example.worker.BackupSyncWorker
import com.example.worker.MediaTriggerJobService
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Klasifikasi URI pemicu pemindaian (Tahap 3 — Section D1).
 */
enum class ClassifiedUriType {
    MEDIASTORE_ITEM,
    MEDIASTORE_COLLECTION,
    SAF_DOCUMENT_OR_TREE,
    FILE_URI,
    INVALID_OR_NULL
}

data class MediaCandidateSummary(
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long,
    val mimeType: String,
    val dateAddedMillis: Long,
    val isFromSafFolder: Boolean = false,
    val sizeKnown: Boolean = sizeBytes > 0L,
    val providerLastModifiedMillis: Long = -1L
)

data class OldFilesScanPreview(
    val candidates: List<MediaCandidateSummary>,
    val totalBytes: Long,
    val photoCount: Int,
    val videoCount: Int,
    val documentCount: Int
)

/**
 * Status izin media terperinci per kategori (tidak menganggap izin foto berarti akses audio/seluruh file).
 */
data class MediaPermissionState(
    val hasImagesPermission: Boolean,
    val hasVideosPermission: Boolean,
    val hasAudioPermission: Boolean,
    val hasLegacyStoragePermission: Boolean,
    val isVisualUserSelectedOnly: Boolean,
    val hasSafFoldersConfigured: Boolean
) {
    val canReadPhotos: Boolean
        get() = hasImagesPermission || hasLegacyStoragePermission || isVisualUserSelectedOnly
    val canReadVideos: Boolean
        get() = hasVideosPermission || hasLegacyStoragePermission || isVisualUserSelectedOnly
    val canReadAudio: Boolean
        get() = hasAudioPermission || hasLegacyStoragePermission
    val hasAnyMediaPermission: Boolean
        get() = canReadPhotos || canReadVideos || canReadAudio || hasSafFoldersConfigured
}

data class ScanSourceDiagnostic(
    val sourceLabel: String,
    val sourceUri: String,
    val status: String, // "SUCCESS", "PERMISSION_DENIED", "SECURITY_EXCEPTION", "QUERY_ERROR", "EMPTY"
    val discoveredCount: Int,
    val skippedPendingWriteCount: Int = 0,
    val skippedInvalidOrZeroCount: Int = 0,
    val errorReason: String? = null,
    val timestampMillis: Long = System.currentTimeMillis()
)

data class ScanSkippedFileReason(
    val uri: String,
    val displayName: String,
    val reason: String, // "IS_PENDING_WRITING", "ZERO_BYTES_OR_WRITING", "UNREADABLE_STREAM", "TRASHED", "DELETED_ON_DISK", "CATEGORY_DISABLED"
    val timestampMillis: Long = System.currentTimeMillis()
)

/**
 * Mengamati perubahan MediaStore (Foto, Video, Audio, Unduhan, dan File umum) melalui ContentObserver,
 * memantau secara berkala di latar belakang, serta memindai folder SAF secara inkremental berbasis indeks metadata.
 */
class MediaDetectionAndScanner(
    private val context: Context,
    private val dao: BackupDao,
    private val preferences: AppPreferencesRepository,
    private val orchestrator: BackupAndRestoreOrchestrator,
    private val logger: ActivityLogger
) {
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + kotlinx.coroutines.CoroutineExceptionHandler { _, throwable ->
            android.util.Log.w("MediaScanner", "Background scanner coroutine error handled safely", throwable)
        }
    )
    private val knownDuplicateUris = ConcurrentHashMap.newKeySet<String>()
    private val knownSafFileMetadata = ConcurrentHashMap<String, SafDocumentMetadataEntity>()
    private val registeredSafObserverUris = ConcurrentHashMap.newKeySet<String>()
    private var observerRegistered = false
    private var sessionStartMillis: Long = System.currentTimeMillis()
    private var followUpScanJob: Job? = null
    private var backgroundWatchdogJob: Job? = null
    private val activeScanCountAtomic = AtomicInteger(0)
    private val totalScanExecutedAtomic = AtomicInteger(0)
    private val duplicateScanSuppressedAtomic = AtomicInteger(0)
    @Volatile
    private var lastBackgroundTriggerMillis: Long = 0L

    @Volatile
    var lastScanExecutionResult: ScanExecutionResult? = null
        private set

    // Hook uji untuk simulasi versi dan generasi MediaStore pada unit test
    var customMediaStoreVersionProvider: ((String) -> String?)? = null
    var customMediaStoreGenerationProvider: ((String) -> Long)? = null
    var customSecondaryVolumeNamesProvider: (() -> List<String>)? = null
    var maxSafNewCandidatesPerPass: Int = 500
    var mediaStoreIncrementalPageSize: Int = 100

    /**
     * Pengendali pusat seluruh aktivitas pemindaian file aplikasi (Tahap 2 — Centralized Scan Coordinator).
     * Menjamin maksimal 1 pemindaian berat aktif dalam satu waktu (`maxActiveHeavyScansObserved <= 1`).
     */
    val scanCoordinator: ScanCoordinator = ScanCoordinator(
        context = context,
        dispatcher = Dispatchers.IO,
        coalesceWindowMs = 10L,
        executor = ::executeCoordinatedScanBatch
    )

    private val scanHistoryLock = Any()
    val recentScanDiagnostics = CopyOnWriteArrayList<ScanSourceDiagnostic>()
    val recentSkippedFiles = CopyOnWriteArrayList<ScanSkippedFileReason>()
    val pendingWriteUris = ConcurrentHashMap.newKeySet<String>()
    val simulatedSecurityExceptionUris = ConcurrentHashMap.newKeySet<String>()
    var customPermissionEvaluator: (() -> MediaPermissionState)? = null

    private val _deviceMediaChangeTick = kotlinx.coroutines.flow.MutableStateFlow(0L)
    val deviceMediaChangeTick: kotlinx.coroutines.flow.StateFlow<Long> = _deviceMediaChangeTick

    val totalScanExecutedCount: Int
        get() = totalScanExecutedAtomic.get()

    val duplicateScanSuppressedCount: Int
        get() = duplicateScanSuppressedAtomic.get() + scanCoordinator.totalRequestsMerged.get()

    val cachedSafMetadataSize: Int
        get() = knownSafFileMetadata.size

    fun clearScanDiagnostics() {
        synchronized(scanHistoryLock) {
            recentScanDiagnostics.clear()
            recentSkippedFiles.clear()
        }
    }

    /**
     * Melepaskan cache sementara di RAM ketika sistem mengalami tekanan memori (onTrimMemory / onLowMemory).
     * Indeks SAF dan checkpoint MediaStore tetap aman karena telah dipersistensikan di Room & DataStore.
     */
    fun trimTransientMemoryCaches() {
        mediaStoreIndexedPaths.clear()
        synchronized(scanHistoryLock) {
            recentScanDiagnostics.clear()
            recentSkippedFiles.clear()
        }
        knownSafFileMetadata.clear()
        if (knownDuplicateUris.size > 1_000) {
            knownDuplicateUris.clear()
        }
    }

    /**
     * Mencegah pemindaian latar belakang ganda/tumpang-tindih dari beberapa pemicu sekaligus
     * (ContentObserver, JobScheduler, WorkManager, ForegroundService, NetworkCallback).
     */
    fun shouldCoalesceDuplicateBackgroundTrigger(
        triggerSource: String,
        minIntervalMs: Long = 1_500L
    ): Boolean {
        val now = System.currentTimeMillis()
        val prev = lastBackgroundTriggerMillis
        val isConcurrent = scanCoordinator.activeHeavyScans.get() > 0 || activeScanCountAtomic.get() > 0
        val isTooFrequent = minIntervalMs > 0L && prev > 0L && (now - prev) in 0L until minIntervalMs
        if (isConcurrent || isTooFrequent) {
            val suppressed = duplicateScanSuppressedAtomic.incrementAndGet()
            com.example.worker.SystemDiagnosticTracker.record(
                context,
                eventType = "SCAN_DUPLICATE_TRIGGER",
                componentName = "MediaScanner",
                status = "COALESCED",
                details = "Pemicu scan duplikat dari $triggerSource digabungkan (activeScans=${scanCoordinator.activeHeavyScans.get()}, totalSuppressed=$suppressed)"
            )
            return true
        }
        lastBackgroundTriggerMillis = now
        return false
    }

    private fun recordSafMetadataInRamBounded(entity: SafDocumentMetadataEntity) {
        if (knownSafFileMetadata.size >= 5_000 && !knownSafFileMetadata.containsKey(entity.docUri)) {
            val iterator = knownSafFileMetadata.keys.iterator()
            var removed = 0
            while (iterator.hasNext() && removed < 1_000) {
                iterator.next()
                iterator.remove()
                removed++
            }
        }
        knownSafFileMetadata[entity.docUri] = entity
    }

    private fun addKnownDuplicateBounded(uriStr: String) {
        if (knownDuplicateUris.size >= 5_000 && uriStr !in knownDuplicateUris) {
            val iterator = knownDuplicateUris.iterator()
            var removed = 0
            while (iterator.hasNext() && removed < 1_000) {
                iterator.next()
                iterator.remove()
                removed++
            }
        }
        knownDuplicateUris.add(uriStr)
    }

    private fun recordScanDiagnostic(diagnostic: ScanSourceDiagnostic) {
        synchronized(scanHistoryLock) {
            recentScanDiagnostics.add(diagnostic)
            while (recentScanDiagnostics.size > 40) {
                recentScanDiagnostics.removeAt(0)
            }
        }
    }

    private fun recordSkippedFile(uri: String, displayName: String, reason: String) {
        synchronized(scanHistoryLock) {
            recentSkippedFiles.add(
                ScanSkippedFileReason(
                    uri = uri,
                    displayName = displayName,
                    reason = reason
                )
            )
            while (recentSkippedFiles.size > 40) {
                recentSkippedFiles.removeAt(0)
            }
        }
        com.example.worker.SystemDiagnosticTracker.totalFilesSkipped++
    }

    private fun canReadCandidateUri(uri: Uri): Boolean {
        return try {
            if (uri.toString() in simulatedSecurityExceptionUris) {
                return false
            }
            if (uri.scheme == "file") {
                val path = uri.path ?: return false
                val file = java.io.File(path)
                file.exists() && file.isFile && file.canRead() && file.length() > 0L
            } else {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    stream.read() >= 0
                } ?: false
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun evaluateMediaPermissions(hasSafFolders: Boolean = false): MediaPermissionState {
        customPermissionEvaluator?.let { return it.invoke() }
        return evaluateMediaPermissionsForContext(context, hasSafFolders)
    }

    /**
     * Memicu pemindaian perubahan MediaStore secara langsung (baik dari ContentObserver, JobScheduler,
     * WorkManager, maupun pengujian deterministik saat aplikasi di background/layar mati).
     */
    fun notifyMediaStoreChanged(uri: Uri? = null) {
        mediaObserver.onChange(false, uri)
    }

    private val mediaStoreIndexedPaths: MutableSet<String> = ConcurrentHashMap.newKeySet()

    companion object {
        @Volatile var isObserverRegistered: Boolean = false

        fun evaluateMediaPermissionsForContext(
            context: Context,
            hasSafFolders: Boolean = false
        ): MediaPermissionState {
            fun hasPermSafe(permission: String): Boolean = runCatching {
                ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)

            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val img = hasPermSafe(Manifest.permission.READ_MEDIA_IMAGES)
                val vid = hasPermSafe(Manifest.permission.READ_MEDIA_VIDEO)
                val aud = hasPermSafe(Manifest.permission.READ_MEDIA_AUDIO)
                val visualSelected = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    hasPermSafe(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) && (!img || !vid)
                } else {
                    false
                }
                MediaPermissionState(
                    hasImagesPermission = img,
                    hasVideosPermission = vid,
                    hasAudioPermission = aud,
                    hasLegacyStoragePermission = false,
                    isVisualUserSelectedOnly = visualSelected,
                    hasSafFoldersConfigured = hasSafFolders
                )
            } else {
                val legacy = hasPermSafe(Manifest.permission.READ_EXTERNAL_STORAGE)
                MediaPermissionState(
                    hasImagesPermission = legacy,
                    hasVideosPermission = legacy,
                    hasAudioPermission = legacy,
                    hasLegacyStoragePermission = legacy,
                    isVisualUserSelectedOnly = false,
                    hasSafFoldersConfigured = hasSafFolders
                )
            }
        }

        /**
         * Mendeteksi apakah file/path merupakan thumbnail kamera, pratinjau sementara (.pending / .thumbnails),
         * atau cache sistem yang beresolusi rendah sehingga tidak boleh menimbulkan duplikat.
         */
        fun isThumbnailOrCameraArtifact(fileName: String, filePath: String? = null): Boolean {
            val lowerName = fileName.trim().lowercase()
            if (lowerName.isEmpty() || lowerName.startsWith(".")) return true
            if (lowerName.startsWith("thumb_") ||
                lowerName.startsWith("thumbnail_") ||
                lowerName.startsWith(".pending-") ||
                lowerName.startsWith(".trashed-") ||
                lowerName.endsWith(".thumb") ||
                lowerName.endsWith(".tmp") ||
                lowerName.endsWith(".temp") ||
                lowerName.contains("_thumb.") ||
                lowerName.contains(".thumbnail.")
            ) {
                return true
            }
            if (!filePath.isNullOrBlank()) {
                val normPath = filePath.replace('\\', '/').lowercase()
                if (normPath.contains("/.thumbnails/") ||
                    normPath.contains("/thumbnails/") ||
                    normPath.contains("/.cache/") ||
                    normPath.contains("/.trash/") ||
                    normPath.contains("/.pending-") ||
                    normPath.contains("/.trashed-") ||
                    normPath.contains("/.temp/")
                ) {
                    return true
                }
            }
            return false
        }

        /**
         * Menghilangkan duplikat file foto/video kamera yang memiliki nama file sama namun ukuran berbeda
         * (akibat thumbnail/preview resolusi rendah vs file asli resolusi penuh, atau duplikasi file:// vs content://),
         * dengan selalu mempertahankan kandidat berukuran terbesar (resolusi tertinggi).
         */
        fun deduplicateKeepHighestResolution(candidates: List<MediaCandidateSummary>): List<MediaCandidateSummary> {
            if (candidates.size <= 1) return candidates
            val result = ArrayList<MediaCandidateSummary>(candidates.size)
            val mediaGroupsByName = LinkedHashMap<String, MutableList<MediaCandidateSummary>>()

            for (cand in candidates) {
                if (isThumbnailOrCameraArtifact(cand.displayName, cand.uri.path)) {
                    continue
                }
                val lowerMime = cand.mimeType.lowercase()
                val isPhotoOrVideo = lowerMime.startsWith("image/") || lowerMime.startsWith("video/")
                if (isPhotoOrVideo && cand.displayName.isNotBlank() && !cand.isFromSafFolder) {
                    val key = cand.displayName.trim().lowercase()
                    mediaGroupsByName.getOrPut(key) { mutableListOf() }.add(cand)
                } else {
                    result.add(cand)
                }
            }

            for ((_, group) in mediaGroupsByName) {
                if (group.size == 1) {
                    result.add(group[0])
                } else {
                    // Pilih kandidat dengan ukuran byte terbesar (resolusi tertinggi); jika sama, utamakan content://
                    val best = group.maxWithOrNull(
                        compareBy<MediaCandidateSummary> { it.sizeBytes }
                            .thenBy { if (it.uri.scheme == "content") 1 else 0 }
                            .thenBy { it.dateAddedMillis }
                    ) ?: group[0]
                    result.add(best)
                }
            }
            return result
        }
    }

    fun isObserverRegistered(): Boolean = observerRegistered

    private val observerHandler: Handler by lazy {
        val thread = HandlerThread("GfarMediaObserverThread").apply {
            isDaemon = true
            start()
        }
        Handler(thread.looper)
    }

    internal fun getObserverLooperForTesting(): Looper = observerHandler.looper

    private val pendingObserverUris = ConcurrentHashMap.newKeySet<String>()
    private val observerHasGenericChange = java.util.concurrent.atomic.AtomicBoolean(false)

    private val observerFlushRunnable = Runnable {
        flushCoalescedObserverEvents()
    }

    private fun flushCoalescedObserverEvents() {
        val batchUriStrings = mutableListOf<String>()
        val iterator = pendingObserverUris.iterator()
        while (iterator.hasNext()) {
            val next = iterator.next()
            iterator.remove()
            batchUriStrings.add(next)
            if (batchUriStrings.size >= 100) break
        }
        val hadGeneric = observerHasGenericChange.getAndSet(false)
        if (batchUriStrings.isEmpty() && !hadGeneric) return

        val uris = batchUriStrings.mapNotNull { raw -> runCatching { Uri.parse(raw) }.getOrNull() }
        val firstUriLabel = uris.firstOrNull()?.let {
            com.example.worker.SystemDiagnosticTracker.maskSafUrisAndSecrets(it.toString())
        } ?: "semua"
        val summaryLabel = if (uris.size > 1) "$firstUriLabel (+${uris.size - 1} lainnya)" else firstUriLabel

        _deviceMediaChangeTick.value = System.currentTimeMillis()
        com.example.worker.SystemDiagnosticTracker.record(
            context,
            eventType = "OBSERVER_EVENT_RECEIVED",
            componentName = "MediaStoreContentObserver",
            status = "EVENT_FIRED",
            details = "Perubahan konten terdeteksi pada URI: $summaryLabel"
        )

        val safUris = uris.filter { u ->
            !u.authority.isNullOrBlank() && !u.authority.equals("media", ignoreCase = true)
        }
        val mediaUris = uris.filter { u ->
            u.authority.isNullOrBlank() || u.authority.equals("media", ignoreCase = true)
        }
        val hasMediaEvent = mediaUris.isNotEmpty() || (hadGeneric && safUris.isEmpty())

        if (hasMediaEvent) {
            com.example.worker.BackupSyncWorker.markMediaEventDirty(
                context = context,
                changedUris = mediaUris,
                triggerSource = "MediaStoreContentObserver"
            )
        }

        scope.launch {
            val settings = preferences.getSnapshot()
            if (!settings.autoBackupEnabled) return@launch
            var newlyQueued = 0

            if (safUris.isNotEmpty()) {
                var cachedEnabledTrees: List<String>? = null
                val matchedTrees = LinkedHashSet<Uri>()
                for (notifiedUri in safUris) {
                    val notifiedStr = notifiedUri.toString()
                    val matched = registeredSafObserverUris.filter { treeStr ->
                        notifiedStr.startsWith(treeStr) || treeStr.startsWith(notifiedStr)
                    }.ifEmpty {
                        cachedEnabledTrees ?: dao.getEnabledMonitoredFolders().map { it.treeUri }.also {
                            cachedEnabledTrees = it
                        }
                    }
                    matched.mapNotNullTo(matchedTrees) { raw -> runCatching { Uri.parse(raw) }.getOrNull() }
                }
                if (matchedTrees.isNotEmpty()) {
                    com.example.worker.BackupSyncWorker.markSafEventDirty(
                        context = context,
                        treeUris = matchedTrees,
                        triggerSource = "SafContentObserver"
                    )
                    for (treeUri in matchedTrees) {
                        newlyQueued += requestSafScan(
                            source = ScanTriggerSource.SAF_SCANNER,
                            explicitTreeUri = treeUri
                        )
                    }
                } else {
                    newlyQueued += requestSafScan(
                        source = ScanTriggerSource.SAF_SCANNER,
                        explicitTreeUri = null
                    )
                }
            }

            if (hasMediaEvent) {
                newlyQueued += requestMediaScan(
                    source = ScanTriggerSource.CONTENT_OBSERVER,
                    changedUris = mediaUris
                )
            }

            if (hasMediaEvent && pendingWriteUris.isNotEmpty()) {
                com.example.worker.BackupSyncWorker.schedulePendingWriteFollowUpWork(
                    context = context,
                    attempt = 0,
                    triggerSource = "ContentObserverPendingWrite"
                )
                if (!Build.FINGERPRINT.equals("robolectric", ignoreCase = true) &&
                    followUpScanJob?.isActive != true
                ) {
                    followUpScanJob = scope.launch {
                        delay(1_200L)
                        if (pendingWriteUris.isNotEmpty()) {
                            val pendingBatch = pendingWriteUris.mapNotNull { raw ->
                                runCatching { Uri.parse(raw) }.getOrNull()
                            }
                            val queuedAfterWrite = requestMediaScan(
                                source = ScanTriggerSource.CONTENT_OBSERVER,
                                changedUris = pendingBatch
                            )
                            if (queuedAfterWrite > 0 || dao.getPendingItemsForWorker().isNotEmpty()) {
                                orchestrator.triggerQueueProcessing(isManualTrigger = false)
                            }
                        }
                    }
                }
            }
            if (newlyQueued > 0 || dao.getPendingItemsForWorker().isNotEmpty()) {
                orchestrator.triggerQueueProcessing(isManualTrigger = false)
            }
        }
    }

    private val mediaObserver = object : ContentObserver(observerHandler) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            super.onChange(selfChange, uri)
            if (uri != null) {
                if (pendingObserverUris.size < 250) {
                    pendingObserverUris.add(uri.toString())
                }
            } else {
                observerHasGenericChange.set(true)
            }
            observerHandler.removeCallbacks(observerFlushRunnable)
            val coalesceMs = if (Build.FINGERPRINT.equals("robolectric", ignoreCase = true)) 15L else 120L
            observerHandler.postDelayed(observerFlushRunnable, coalesceMs)
        }
    }

    /**
     * Memulai pemantau latar belakang otomatis berbasis event (ContentObserver saat proses hidup +
     * konsolidasi penuh jadwal persisten di WorkManager) tanpa duplikasi timer/watchdog loop.
     */
    fun startContinuousBackgroundWatch() {
        registerObserversIfNeeded()
        runCatching {
            val cached = preferences.getOrHydrateCachedSnapshot()
            com.example.worker.BackupSyncWorker.ensurePersistentSchedulesRegistered(
                context = context,
                autoBackupEnabled = cached.autoBackupEnabled,
                policyMode = cached.networkPolicy,
                triggerSource = "MediaDetectionAndScanner.startContinuousBackgroundWatch"
            )
        }
    }

    fun stopContinuousBackgroundWatch() {
        backgroundWatchdogJob?.cancel()
        backgroundWatchdogJob = null
        followUpScanJob?.cancel()
        followUpScanJob = null
        unregisterObservers()
        scanCoordinator.cancelActiveAndPendingScansAsync("Continuous background watch dihentikan")
    }

    fun registerObserversIfNeeded() {
        if (!observerRegistered) {
            try {
                sessionStartMillis = System.currentTimeMillis()
                context.contentResolver.registerContentObserver(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    true,
                    mediaObserver
                )
                context.contentResolver.registerContentObserver(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    true,
                    mediaObserver
                )
                context.contentResolver.registerContentObserver(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    true,
                    mediaObserver
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    context.contentResolver.registerContentObserver(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        true,
                        mediaObserver
                    )
                }
                runCatching {
                    context.contentResolver.registerContentObserver(
                        MediaStore.Files.getContentUri("external"),
                        true,
                        mediaObserver
                    )
                }
                observerRegistered = true
                Companion.isObserverRegistered = true
                com.example.worker.SystemDiagnosticTracker.record(
                    context,
                    eventType = "OBSERVER_REGISTERED",
                    componentName = "MediaStoreContentObserver",
                    status = "REGISTERED",
                    details = "ContentObserver terdaftar untuk Foto, Video, Audio, Dokumen, Unduhan, dan Folder SAF"
                )
            } catch (e: SecurityException) {
                val safeReason = SecureTokenStore.redactSecrets(e.message ?: "SecurityException saat mendaftarkan ContentObserver")
                com.example.worker.SystemDiagnosticTracker.record(
                    context,
                    eventType = "OBSERVER_REGISTERED",
                    componentName = "MediaStoreContentObserver",
                    status = "FAILED",
                    details = safeReason,
                    exceptionClass = e.javaClass.simpleName
                )
                recordScanDiagnostic(
                    ScanSourceDiagnostic(
                        sourceLabel = "ContentObserverRegistration",
                        sourceUri = "content://media/external",
                        status = "SECURITY_EXCEPTION",
                        discoveredCount = 0,
                        errorReason = safeReason
                    )
                )
                scope.launch {
                    runCatching {
                        logger.log(
                            level = "WARN",
                            category = "BACKUP",
                            title = "Gagal Mendaftarkan ContentObserver MediaStore",
                            message = "Izin media belum lengkap: $safeReason"
                        )
                    }
                }
            }
        }
        // Daftarkan juga ContentObserver pada setiap folder SAF yang dipantau pengguna (baik treeUri maupun childDocumentsUri)
        scope.launch {
            runCatching {
                val folders = dao.getEnabledMonitoredFolders()
                for (folder in folders) {
                    if (registeredSafObserverUris.add(folder.treeUri)) {
                        runCatching {
                            val treeUri = Uri.parse(folder.treeUri)
                            context.contentResolver.registerContentObserver(
                                treeUri,
                                true,
                                mediaObserver
                            )
                            if (treeUri.scheme == "content") {
                                val rootDocId = runCatching {
                                    DocumentsContract.getTreeDocumentId(treeUri)
                                }.getOrElse {
                                    runCatching { DocumentsContract.getDocumentId(treeUri) }.getOrNull()
                                }
                                if (!rootDocId.isNullOrBlank()) {
                                    val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, rootDocId)
                                    context.contentResolver.registerContentObserver(
                                        childrenUri,
                                        true,
                                        mediaObserver
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    fun unregisterObservers() {
        followUpScanJob?.cancel()
        followUpScanJob = null
        observerHandler.removeCallbacks(observerFlushRunnable)
        pendingObserverUris.clear()
        observerHasGenericChange.set(false)
        registeredSafObserverUris.clear()
        if (!observerRegistered) return
        runCatching {
            context.contentResolver.unregisterContentObserver(mediaObserver)
        }
        observerRegistered = false
        Companion.isObserverRegistered = false
        com.example.worker.SystemDiagnosticTracker.record(
            context,
            eventType = "OBSERVER_UNREGISTERED",
            componentName = "MediaStoreContentObserver",
            status = "UNREGISTERED",
            details = "ContentObserver dilepas (unregistered) dari ContentResolver"
        )
    }

    // =========================================================================
    // PUBLIC REQUEST API (TAHAP 2 — CENTRALIZED SCAN COORDINATOR)
    // Seluruh pemicu eksternal dan komponen aplikasi memanggil fungsi request* ini.
    // =========================================================================

    suspend fun requestMediaScan(
        source: ScanTriggerSource = ScanTriggerSource.CONTENT_OBSERVER,
        changedUri: Uri? = null,
        changedUris: List<Uri> = emptyList(),
        recentWindowMs: Long = 30 * 60_000L,
        parentScanId: Long? = null
    ): Int {
        val allUris = buildSet {
            if (changedUri != null) add(changedUri.toString())
            for (u in changedUris) add(u.toString())
        }
        val result = scanCoordinator.submitScanRequest(
            type = ScanType.MEDIASTORE_FAST,
            source = source,
            changedUris = allUris,
            recentWindowMs = recentWindowMs,
            parentScanId = parentScanId
        )
        return result.enqueuedCount
    }

    suspend fun requestSafScan(
        source: ScanTriggerSource = ScanTriggerSource.MANUAL,
        folderUri: Uri? = null,
        explicitTreeUri: Uri? = null,
        parentScanId: Long? = null
    ): Int {
        val targetUri = explicitTreeUri ?: folderUri
        val result = scanCoordinator.submitScanRequest(
            type = ScanType.SAF_INCREMENTAL,
            source = source,
            safTreeUris = targetUri?.let { setOf(it.toString()) } ?: emptySet(),
            scanAllSafFolders = (targetUri == null),
            parentScanId = parentScanId
        )
        return result.enqueuedCount
    }

    suspend fun requestFullReconciliation(
        source: ScanTriggerSource = ScanTriggerSource.SCHEDULED,
        sinceTimestampMillis: Long = 0L,
        includeAllUnbackedUp: Boolean = true,
        parentScanId: Long? = null
    ): Int {
        val result = scanCoordinator.submitScanRequest(
            type = ScanType.FULL_RECONCILIATION,
            source = source,
            sinceTimestampMillis = sinceTimestampMillis,
            includeAllUnbackedUp = includeAllUnbackedUp,
            scanAllSafFolders = true,
            parentScanId = parentScanId
        )
        return result.enqueuedCount
    }

    suspend fun requestManualOldFilesPreview(
        source: ScanTriggerSource = ScanTriggerSource.MANUAL
    ): OldFilesScanPreview {
        val result = scanCoordinator.submitScanRequest(
            type = ScanType.MANUAL_SCAN,
            source = source,
            manualAction = ManualScanAction.PREVIEW_OLD_FILES,
            scanAllSafFolders = true
        )
        return result.oldFilesPreview ?: OldFilesScanPreview(
            candidates = emptyList(),
            totalBytes = 0L,
            photoCount = 0,
            videoCount = 0,
            documentCount = 0
        )
    }

    suspend fun requestManualCollectionScan(
        limitPerCategory: Int = 5_000,
        source: ScanTriggerSource = ScanTriggerSource.MANUAL
    ): List<MediaCandidateSummary> {
        val result = scanCoordinator.submitScanRequest(
            type = ScanType.MANUAL_SCAN,
            source = source,
            manualAction = ManualScanAction.COLLECTION_GALLERY_SCAN,
            collectionLimitPerCategory = limitPerCategory,
            scanAllSafFolders = true
        )
        return result.collectionItems
    }

    suspend fun requestEnsureCandidatesProcessed(
        candidates: List<MediaCandidateSummary>,
        source: ScanTriggerSource = ScanTriggerSource.RECOVERY
    ): Int {
        val result = scanCoordinator.submitScanRequest(
            type = ScanType.MANUAL_SCAN,
            source = source,
            manualAction = ManualScanAction.PROCESS_EXPLICIT_CANDIDATES,
            explicitCandidates = candidates
        )
        return result.enqueuedCount
    }

    /**
     * Wrapper kompatibilitas publik yang meneruskan seluruh permintaan ke ScanCoordinator.
     */
    suspend fun reconcileNewlyCapturedMedia(
        triggeredUris: List<Uri> = emptyList(),
        recentWindowMs: Long = 30 * 60_000L,
        triggerSource: String = "FAST_CAPTURE_TRIGGER",
        parentScanId: Long? = null
    ): Int {
        return requestMediaScan(
            source = ScanTriggerSource.fromRawLabel(triggerSource),
            changedUris = triggeredUris,
            recentWindowMs = recentWindowMs,
            parentScanId = parentScanId
        )
    }

    /**
     * Wrapper kompatibilitas publik untuk memindai folder SAF melalui ScanCoordinator.
     */
    suspend fun scanAndEnqueueSafFoldersNow(
        explicitTreeUri: Uri? = null,
        triggerSource: String = "MANUAL_SCAN",
        parentScanId: Long? = null
    ): Int {
        return requestSafScan(
            source = ScanTriggerSource.fromRawLabel(triggerSource),
            folderUri = explicitTreeUri,
            parentScanId = parentScanId
        )
    }

    // =========================================================================
    // STAGE 3 URI CLASSIFICATION & CHECKPOINT HELPERS
    // =========================================================================

    fun classifyUri(uri: Uri?): ClassifiedUriType {
        if (uri == null) return ClassifiedUriType.INVALID_OR_NULL
        val raw = uri.toString().trim()
        if (raw.isBlank()) return ClassifiedUriType.INVALID_OR_NULL
        val scheme = uri.scheme?.lowercase() ?: return ClassifiedUriType.INVALID_OR_NULL
        if (scheme == "file") {
            return if (!uri.path.isNullOrBlank()) ClassifiedUriType.FILE_URI else ClassifiedUriType.INVALID_OR_NULL
        }
        if (scheme != "content") {
            return ClassifiedUriType.INVALID_OR_NULL
        }
        val authority = uri.authority?.lowercase() ?: return ClassifiedUriType.INVALID_OR_NULL
        if (authority == "media") {
            val lastSeg = uri.lastPathSegment
            return if (!lastSeg.isNullOrBlank() && lastSeg.all { it.isDigit() }) {
                ClassifiedUriType.MEDIASTORE_ITEM
            } else {
                ClassifiedUriType.MEDIASTORE_COLLECTION
            }
        }
        return ClassifiedUriType.SAF_DOCUMENT_OR_TREE
    }

    fun classifyRawUriString(rawUri: String?): ClassifiedUriType {
        if (rawUri.isNullOrBlank()) return ClassifiedUriType.INVALID_OR_NULL
        val parsed = runCatching { Uri.parse(rawUri.trim()) }.getOrNull() ?: return ClassifiedUriType.INVALID_OR_NULL
        return classifyUri(parsed)
    }

    private fun resolveCurrentMediaStoreVersion(volumeName: String = "external_primary"): String {
        customMediaStoreVersionProvider?.invoke(volumeName)?.let { return it }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val v = runCatching { MediaStore.getVersion(context, volumeName) }.getOrNull()
                ?: runCatching { MediaStore.getVersion(context) }.getOrNull()
            if (!v.isNullOrBlank()) return v
        }
        return "v_default_$volumeName"
    }

    private fun resolveCurrentMediaStoreGeneration(volumeName: String = "external_primary"): Long {
        customMediaStoreGenerationProvider?.invoke(volumeName)?.let { return it }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val gen = runCatching { MediaStore.getGeneration(context, volumeName) }.getOrDefault(0L)
            if (gen > 0L) return gen
        }
        return 0L
    }

    // =========================================================================
    // INTERNAL EXECUTION API (TAHAP 2 & TAHAP 3 — HANYA DIPANGGIL OLEH SCAN COORDINATOR)
    // Fungsi-fungsi ini DILARANG memanggil fungsi request* atau memicu rekursi.
    // =========================================================================

    internal suspend fun executeCoordinatedScanBatch(
        batch: CoalescedScanBatch,
        scanSessionId: Long
    ): ScanExecutionResult {
        activeScanCountAtomic.incrementAndGet()
        totalScanExecutedAtomic.incrementAndGet()
        return try {
            val res = when (batch.type) {
                ScanType.MEDIASTORE_FAST -> executeMediaStoreFastScan(batch, scanSessionId)
                ScanType.SAF_INCREMENTAL -> executeSafDirectoryScan(batch, scanSessionId)
                ScanType.FULL_RECONCILIATION -> executeFullReconciliation(batch, scanSessionId)
                ScanType.MANUAL_SCAN -> executeManualScan(batch, scanSessionId)
            }
            lastScanExecutionResult = res
            res
        } finally {
            activeScanCountAtomic.decrementAndGet()
        }
    }

    internal suspend fun executeMediaStoreFastScan(
        batch: CoalescedScanBatch,
        scanSessionId: Long
    ): ScanExecutionResult = withContext(Dispatchers.IO) {
        val scanStartMs = System.currentTimeMillis()
        val settings = preferences.getSnapshot()
        if (!settings.autoBackupEnabled && batch.primarySource != ScanTriggerSource.MANUAL) {
            return@withContext ScanExecutionResult(
                status = "CANCELLED",
                errorReason = "AutoBackup nonaktif"
            )
        }

        val triggerSourceLabel = batch.sources.joinToString("+") { it.name }
        com.example.worker.SystemDiagnosticTracker.record(
            context,
            eventType = "SCAN_STARTED",
            componentName = "MediaScanner",
            status = "FAST_SCAN_STARTED",
            details = "Fast scan dimulai via ScanCoordinator (scan_id=$scanSessionId, batchId=${batch.batchId}, sources=$triggerSourceLabel, triggers=${batch.changedUris.size})"
        )

        var dbLookupCounter = 0
        val uriSummaryMap = buildBackupUriSummaryMap().also { dbLookupCounter++ }
        val skipUris = buildSkipSetFromSummaryMap(uriSummaryMap)
        val persistedPending = preferences.getPersistedPendingMediaUris()
        for (pendingUri in persistedPending) {
            pendingWriteUris.add(pendingUri)
        }

        val itemUris = LinkedHashSet<Uri>()
        val collectionUris = LinkedHashSet<Uri>()
        val safTargetUris = LinkedHashSet<String>(batch.safTreeUris)

        for (raw in batch.changedUris) {
            val parsed = runCatching { Uri.parse(raw) }.getOrNull()
            when (classifyUri(parsed)) {
                ClassifiedUriType.MEDIASTORE_ITEM,
                ClassifiedUriType.FILE_URI -> if (parsed != null) itemUris.add(parsed)
                ClassifiedUriType.MEDIASTORE_COLLECTION -> if (parsed != null) collectionUris.add(parsed)
                ClassifiedUriType.SAF_DOCUMENT_OR_TREE -> if (parsed != null) safTargetUris.add(parsed.toString())
                ClassifiedUriType.INVALID_OR_NULL -> Unit
            }
        }
        for (pendingStr in pendingWriteUris.toList()) {
            val parsed = runCatching { Uri.parse(pendingStr) }.getOrNull()
            if (parsed != null && classifyUri(parsed) in setOf(ClassifiedUriType.MEDIASTORE_ITEM, ClassifiedUriType.FILE_URI)) {
                itemUris.add(parsed)
            }
        }

        var msRowsExamined = 0
        var msNewRows = 0
        var msSkippedKnown = 0
        val candidates = mutableListOf<MediaCandidateSummary>()
        val explicitUriStrings = HashSet<String>()

        var unresolvedItemUriCount = 0
        for (trigUri in itemUris) {
            coroutineContext.ensureActive()
            msRowsExamined++
            val trigUriStr = trigUri.toString()
            val single = querySingleMediaCandidate(trigUri)
            if (single != null) {
                pendingWriteUris.remove(trigUriStr)
                val existingSummary = findUriSummary(single.uri, uriSummaryMap)
                if (existingSummary != null && isAlreadyBackedUpAndUnchanged(existingSummary, single.sizeBytes)) {
                    msSkippedKnown++
                    addKnownDuplicateBounded(trigUriStr)
                } else {
                    msNewRows++
                    candidates.add(single)
                    explicitUriStrings.add(trigUriStr)
                }
            } else if (trigUriStr !in pendingWriteUris) {
                unresolvedItemUriCount++
            }
        }

        // Case 1: Jika notifikasi berisi URI item spesifik dan semuanya berhasil diperiksa (atau terdeteksi sedang IS_PENDING),
        // tidak perlu menjalankan query koleksi MediaStore.
        // Case 2 & 3: Jalankan kueri delta inkremental berbasis checkpoint hanya bila pemicu berupa URI koleksi/umum
        // atau bila ada URI item yang gagal diresolusikan langsung.
        val shouldRunIncrementalMediaStoreDelta =
            itemUris.isEmpty() ||
                collectionUris.isNotEmpty() ||
                unresolvedItemUriCount > 0 ||
                ScanTriggerSource.RECOVERY in batch.sources ||
                ScanTriggerSource.WORK_MANAGER in batch.sources

        var pendingCheckpointUpdates: List<MediaStoreVolumeCheckpoint> = emptyList()
        if (shouldRunIncrementalMediaStoreDelta) {
            val deltaOut = queryIncrementalMediaStoreCandidates(
                backupPhotos = settings.backupPhotos,
                backupVideos = settings.backupVideos,
                backupDocuments = settings.backupDocuments,
                uriSummaryMap = uriSummaryMap,
                skipUris = skipUris,
                forceFullScan = false,
                minDateMillisOverride = 0L,
                maxPagesPerCategory = if (itemUris.isNotEmpty() && collectionUris.isEmpty()) 5 else 10
            )
            msRowsExamined += deltaOut.rowsExamined
            msNewRows += deltaOut.newCandidates.size
            msSkippedKnown += deltaOut.skippedKnown
            pendingCheckpointUpdates = deltaOut.updatedCheckpoints
            for (cand in deltaOut.newCandidates) {
                if (cand.uri.toString() !in explicitUriStrings) {
                    candidates.add(cand)
                }
            }
        }

        val nowMs = System.currentTimeMillis()
        val recentMinDate = (nowMs - batch.recentWindowMs).coerceAtLeast(0L)
        if (itemUris.isEmpty() || unresolvedItemUriCount > 0) {
            scanRecentPublicMediaDirectories(recentMinDate, skipUris, candidates)
        }

        // Pemindaian SAF di dalam MEDIASTORE_FAST hanya dijalankan bila TIDAK ada notifikasi spesifik MediaStore item/collection,
        // atau bila batch memang membawa URI SAF (memperbaiki masalah C.1 di mana fast scan MediaStore selalu memindai ulang SAF).
        val shouldScanSafInFastScan =
            safTargetUris.isNotEmpty() ||
                (batch.changedUris.isEmpty() && batch.scanAllSafFolders)

        val safOutput = if (shouldScanSafInFastScan) {
            executeSafFoldersScanInternal(
                minModifiedMillis = 0L,
                limit = maxSafNewCandidatesPerPass,
                skipUris = skipUris,
                targetTreeUris = safTargetUris,
                scanAllFolders = batch.scanAllSafFolders && safTargetUris.isEmpty(),
                uriSummaryMap = uriSummaryMap,
                forceFullReconciliation = false
            ).also { dbLookupCounter += it.dbLookupCount }
        } else {
            SafScanInternalOutput.EMPTY
        }

        candidates.addAll(safOutput.candidates)
        val filesFoundCount = candidates.size
        val deduplicatedCandidates = deduplicateKeepHighestResolution(candidates)

        val enqueueResult = if (deduplicatedCandidates.isEmpty()) {
            EnqueueBatchMetrics(queuedCount = 0, dbLookups = 0)
        } else {
            enqueueFastCapturedCandidatesWithMetrics(
                candidates = deduplicatedCandidates,
                explicitUriStrings = explicitUriStrings,
                uriSummaryMap = uriSummaryMap
            )
        }
        dbLookupCounter += enqueueResult.dbLookups
        val queued = enqueueResult.queuedCount

        // Komit checkpoint MediaStore per volume & daftar URI pending HANYA setelah kandidat diproses ke database antrean
        for (ckpt in pendingCheckpointUpdates) {
            preferences.saveMediaStoreCheckpoint(ckpt)
        }
        preferences.updatePersistedPendingMediaUris(pendingWriteUris.toSet())
        val nowAfterScanMs = System.currentTimeMillis()
        if (shouldRunIncrementalMediaStoreDelta && pendingCheckpointUpdates.isNotEmpty()) {
            preferences.recordReconciliationTime(nowAfterScanMs)
        }

        val postScanSettings = preferences.getSnapshot()
        if (queued > 0 && postScanSettings.autoBackupEnabled && orchestrator.canAttemptAutoDispatchOrSelfHeal()) {
            if (!com.example.worker.BackupSyncWorker.isAnyWorkerRunningInMemory()) {
                orchestrator.triggerQueueProcessing(isManualTrigger = false)
            }
        }

        val durationMs = (System.currentTimeMillis() - scanStartMs).coerceAtLeast(0L)
        val totalExamined = msRowsExamined + safOutput.entriesExamined
        val totalSkipped = msSkippedKnown + safOutput.skippedKnown

        com.example.worker.SystemDiagnosticTracker.lastScanTimestamp = nowAfterScanMs
        if (shouldRunIncrementalMediaStoreDelta && pendingCheckpointUpdates.isNotEmpty()) {
            com.example.worker.SystemDiagnosticTracker.lastReconciliationTimestamp = nowAfterScanMs
        }
        if (queued > 0) {
            com.example.worker.SystemDiagnosticTracker.record(
                context,
                eventType = "SCAN_COMPLETED",
                componentName = "MediaScanner",
                status = "FAST_SCAN_COMPLETED",
                details = "Fast scan selesai dalam ${durationMs}ms (enqueued=$queued, msRows=$msRowsExamined, safEntries=${safOutput.entriesExamined})"
            )
        }

        ScanExecutionResult(
            enqueuedCount = queued,
            entriesExamined = maxOf(totalExamined, filesFoundCount),
            filesFound = filesFoundCount,
            skippedKnown = totalSkipped,
            foldersTraversed = safOutput.foldersTraversed,
            maxSafDepth = safOutput.maxSafDepth,
            mediaStoreRowsExamined = msRowsExamined,
            mediaStoreNewRows = msNewRows,
            mediaStoreSkippedKnown = msSkippedKnown,
            safDirectoriesExamined = safOutput.foldersTraversed,
            safDocumentEntriesExamined = safOutput.entriesExamined,
            safNewDocuments = safOutput.newDocumentsCount,
            safUnchangedDocuments = safOutput.unchangedDocumentsCount,
            safMetadataUnavailable = safOutput.metadataUnavailableCount,
            safPermissionErrors = safOutput.permissionErrorCount,
            safTraversalTruncation = safOutput.truncationCount,
            databaseLookupCount = dbLookupCounter,
            durationMs = durationMs,
            status = "SUCCESS"
        )
    }

    internal suspend fun executeSafDirectoryScan(
        batch: CoalescedScanBatch,
        scanSessionId: Long
    ): ScanExecutionResult = withContext(Dispatchers.IO) {
        val scanStartMs = System.currentTimeMillis()

        var dbLookupCounter = 0
        val uriSummaryMap = buildBackupUriSummaryMap().also { dbLookupCounter++ }
        val skipUris = buildSkipSetFromSummaryMap(uriSummaryMap)
        val completedUris = uriSummaryMap.values
            .filter { it.status == JobStatus.COMPLETED.name || it.status == JobStatus.RESTORED.name }
            .map { it.sourceUri }
            .toHashSet()
        knownDuplicateUris.retainAll(completedUris)

        val safOutput = executeSafFoldersScanInternal(
            minModifiedMillis = 0L,
            limit = maxSafNewCandidatesPerPass,
            skipUris = skipUris,
            targetTreeUris = batch.safTreeUris,
            scanAllFolders = batch.scanAllSafFolders || batch.safTreeUris.isEmpty(),
            uriSummaryMap = uriSummaryMap,
            forceFullReconciliation = false
        )
        dbLookupCounter += safOutput.dbLookupCount

        val safItems = safOutput.candidates
        val filesFoundCount = safItems.size
        if (safItems.isEmpty()) {
            val durationMs = (System.currentTimeMillis() - scanStartMs).coerceAtLeast(0L)
            com.example.worker.SystemDiagnosticTracker.lastScanTimestamp = System.currentTimeMillis()
            return@withContext ScanExecutionResult(
                enqueuedCount = 0,
                entriesExamined = safOutput.entriesExamined,
                filesFound = 0,
                skippedKnown = safOutput.skippedKnown,
                foldersTraversed = safOutput.foldersTraversed,
                maxSafDepth = safOutput.maxSafDepth,
                safDirectoriesExamined = safOutput.foldersTraversed,
                safDocumentEntriesExamined = safOutput.entriesExamined,
                safNewDocuments = safOutput.newDocumentsCount,
                safUnchangedDocuments = safOutput.unchangedDocumentsCount,
                safMetadataUnavailable = safOutput.metadataUnavailableCount,
                safPermissionErrors = safOutput.permissionErrorCount,
                safTraversalTruncation = safOutput.truncationCount,
                databaseLookupCount = dbLookupCounter,
                durationMs = durationMs,
                status = "SUCCESS"
            )
        }

        val settings = preferences.getSnapshot()
        var newlyQueued = 0
        val sortedOldestFirst = safItems
            .distinctBy { it.uri.toString() }
            .sortedBy { it.dateAddedMillis }

        for ((idx, candidate) in sortedOldestFirst.withIndex()) {
            coroutineContext.ensureActive()
            val uriStr = candidate.uri.toString()
            if (uriStr in pendingWriteUris || candidate.sizeBytes == 0L) {
                recordSkippedFile(uriStr, candidate.displayName, "IS_PENDING_WRITING")
                continue
            }
            if (uriStr in settings.deletedHiddenUris || uriStr in settings.deletedLocalOnlyUris) {
                recordSkippedFile(uriStr, candidate.displayName, "DELETED_BY_USER")
                continue
            }
            if (!canReadCandidateUri(candidate.uri)) {
                recordSkippedFile(uriStr, candidate.displayName, "UNREADABLE_STREAM")
                continue
            }
            val existing = uriSummaryMap[uriStr]
            if (existing != null) {
                if (existing.status == JobStatus.NOT_BACKED_UP.name || existing.status == JobStatus.DISCOVERED.name) {
                    dao.updateStatus(
                        id = existing.id,
                        status = JobStatus.QUEUED.name,
                        lastError = null,
                        permanent = false
                    )
                    dbLookupCounter++
                    newlyQueued++
                    com.example.worker.SystemDiagnosticTracker.totalFilesEnqueued++
                    if (preferences.getSnapshot().autoBackupEnabled && (newlyQueued == 1 || newlyQueued % 3 == 0)) {
                        orchestrator.triggerQueueProcessing(isManualTrigger = false)
                    }
                    continue
                } else if ((existing.status == JobStatus.COMPLETED.name || existing.status == JobStatus.RESTORED.name) &&
                    (candidate.sizeBytes <= 0L || candidate.sizeBytes <= existing.sizeBytes)
                ) {
                    addKnownDuplicateBounded(uriStr)
                    recordSkippedFile(uriStr, candidate.displayName, "ALREADY_BACKED_UP")
                    continue
                } else if (existing.status in setOf(
                        JobStatus.QUEUED.name,
                        JobStatus.WAITING.name,
                        JobStatus.UPLOADING.name,
                        JobStatus.VERIFYING.name,
                        JobStatus.PARTIAL.name,
                        JobStatus.PAUSED.name,
                        JobStatus.WAITING_NETWORK.name,
                        JobStatus.RETRY_WAIT.name
                    ) && (candidate.sizeBytes <= 0L || candidate.sizeBytes <= existing.sizeBytes)
                ) {
                    recordSkippedFile(uriStr, candidate.displayName, "ALREADY_IN_QUEUE_${existing.status}")
                    continue
                }
            }
            val orderedTimestamp = if (candidate.dateAddedMillis > 0L) {
                candidate.dateAddedMillis
            } else {
                System.currentTimeMillis() + idx
            }
            dbLookupCounter++
            when (
                val outcome = orchestrator.inspectAndEnqueueUri(
                    uri = candidate.uri,
                    allowDuplicateOverride = false,
                    triggerQueueImmediately = false,
                    preferredCreatedAtMillis = orderedTimestamp,
                    isAutoBackgroundScan = batch.primarySource != ScanTriggerSource.MANUAL
                )
            ) {
                is EnqueueOutcome.Enqueued -> {
                    newlyQueued++
                    updateSafMetadataResolvedSizeIfNeeded(uriStr, outcome.item.sizeBytes)
                    com.example.worker.SystemDiagnosticTracker.totalFilesEnqueued++
                    if (preferences.getSnapshot().autoBackupEnabled && orchestrator.isBackupBotReadyForAutoDispatch() && (newlyQueued == 1 || newlyQueued % 3 == 0)) {
                        orchestrator.triggerQueueProcessing(isManualTrigger = false)
                    }
                }
                is EnqueueOutcome.DuplicateDetected -> {
                    addKnownDuplicateBounded(uriStr)
                    updateSafMetadataResolvedSizeIfNeeded(uriStr, outcome.candidateSize)
                    recordSkippedFile(uriStr, candidate.displayName, "DUPLICATE_DETECTED")
                }
                is EnqueueOutcome.Rejected -> {
                    recordSkippedFile(uriStr, candidate.displayName, outcome.reason)
                }
            }
        }
        if (newlyQueued > 0 && preferences.getSnapshot().autoBackupEnabled && orchestrator.isBackupBotReadyForAutoDispatch()) {
            orchestrator.triggerQueueProcessing(isManualTrigger = false)
        }
        val durationMs = (System.currentTimeMillis() - scanStartMs).coerceAtLeast(0L)
        if (newlyQueued > 0) {
            com.example.worker.SystemDiagnosticTracker.record(
                context,
                eventType = "SCAN_COMPLETED",
                componentName = "MediaScanner",
                status = "SAF_DIRECT_SCAN_COMPLETED",
                details = "SAF direct scan selesai: $newlyQueued berkas masuk antrean (enqueued=$newlyQueued, ${durationMs}ms)"
            )
        } else {
            com.example.worker.SystemDiagnosticTracker.lastScanTimestamp = System.currentTimeMillis()
        }
        ScanExecutionResult(
            enqueuedCount = newlyQueued,
            entriesExamined = maxOf(safOutput.entriesExamined, filesFoundCount),
            filesFound = filesFoundCount,
            skippedKnown = safOutput.skippedKnown,
            foldersTraversed = safOutput.foldersTraversed,
            maxSafDepth = safOutput.maxSafDepth,
            safDirectoriesExamined = safOutput.foldersTraversed,
            safDocumentEntriesExamined = safOutput.entriesExamined,
            safNewDocuments = safOutput.newDocumentsCount,
            safUnchangedDocuments = safOutput.unchangedDocumentsCount,
            safMetadataUnavailable = safOutput.metadataUnavailableCount,
            safPermissionErrors = safOutput.permissionErrorCount,
            safTraversalTruncation = safOutput.truncationCount,
            databaseLookupCount = dbLookupCounter,
            durationMs = durationMs,
            status = "SUCCESS"
        )
    }

    private suspend fun updateSafMetadataResolvedSizeIfNeeded(docUriStr: String, resolvedSize: Long) {
        if (resolvedSize <= 0L) return
        val existingMeta = knownSafFileMetadata[docUriStr] ?: dao.getSafMetadataByUris(listOf(docUriStr)).firstOrNull()
        if (existingMeta != null && (!existingMeta.sizeKnown || existingMeta.sizeBytes <= 0L)) {
            val updated = existingMeta.copy(
                sizeBytes = resolvedSize,
                sizeKnown = true,
                lastSeenAt = System.currentTimeMillis()
            )
            recordSafMetadataInRamBounded(updated)
            runCatching { dao.upsertSafMetadataBatch(listOf(updated)) }
        }
    }

    private fun scanRecentPublicMediaDirectories(
        recentMinDateMillis: Long,
        skipUris: Set<String>,
        outCandidates: MutableList<MediaCandidateSummary>
    ) {
        runCatching {
            val publicDirs = listOfNotNull(
                android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DCIM),
                android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_PICTURES),
                android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_MOVIES),
                android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS),
                android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_MUSIC),
                android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOCUMENTS),
                java.io.File("/storage/emulated/0/Screenshots"),
                java.io.File("/storage/emulated/0/Pictures/Screenshots"),
                java.io.File("/storage/emulated/0/DCIM/Screenshots")
            ).distinct()
            val recentFiles = mutableListOf<java.io.File>()
            for (root in publicDirs) {
                if (!root.exists() || !root.canRead()) continue
                collectRecentFilesFromDir(root, recentMinDateMillis, currentDepth = 0, maxDepth = 4, out = recentFiles)
            }
            if (recentFiles.isNotEmpty()) {
                android.media.MediaScannerConnection.scanFile(
                    context,
                    recentFiles.map { it.absolutePath }.toTypedArray(),
                    null,
                    null
                )
                val existingMediaNames = outCandidates
                    .map { it.displayName.trim().lowercase() }
                    .toHashSet()
                for (f in recentFiles) {
                    if (isThumbnailOrCameraArtifact(f.name, f.absolutePath)) {
                        continue
                    }
                    if (f.absolutePath in mediaStoreIndexedPaths) {
                        continue
                    }
                    if (f.name.trim().lowercase() in existingMediaNames) {
                        continue
                    }
                    val fileUri = Uri.fromFile(f)
                    if (fileUri.toString() in pendingWriteUris) {
                        recordSkippedFile(fileUri.toString(), f.name, "IS_PENDING_WRITING")
                        continue
                    }
                    if (!f.exists() || !f.canRead() || f.length() <= 0L) {
                        recordSkippedFile(fileUri.toString(), f.name, "ZERO_BYTES_OR_WRITING")
                        continue
                    }
                    if (!isUriAlreadySkipped(fileUri, skipUris)) {
                        val descriptor = UniversalFileFormatResolver.resolve(f.name, null)
                        val summary = MediaCandidateSummary(
                            uri = fileUri,
                            displayName = descriptor.preservedFileName,
                            sizeBytes = f.length(),
                            mimeType = descriptor.resolvedMimeType,
                            dateAddedMillis = f.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis()
                        )
                        outCandidates.add(summary)
                        com.example.worker.SystemDiagnosticTracker.totalFilesDiscovered++
                        com.example.worker.SystemDiagnosticTracker.lastScanTimestamp = System.currentTimeMillis()
                    }
                }
            }
        }.onFailure { e ->
            val safeReason = SecureTokenStore.redactSecrets(e.message ?: "Gagal memindai direktori publik")
            recordScanDiagnostic(
                ScanSourceDiagnostic(
                    sourceLabel = "PublicMediaDirectories",
                    sourceUri = "file:///storage/emulated/0",
                    status = "QUERY_ERROR",
                    discoveredCount = 0,
                    errorReason = safeReason
                )
            )
        }
    }

    private fun collectRecentFilesFromDir(
        dir: java.io.File,
        minModifiedMillis: Long,
        currentDepth: Int,
        maxDepth: Int,
        out: MutableList<java.io.File>,
        maxFilesToCollect: Int = 100,
        skipUris: Set<String> = emptySet(),
        onSkippedAlreadyBackedUp: ((String, String) -> Unit)? = null
    ) {
        if (currentDepth > maxDepth || out.size >= maxFilesToCollect) return
        val children = dir.listFiles() ?: return
        for (child in children) {
            if (out.size >= maxFilesToCollect) break
            if (child.name.startsWith(".")) continue
            val lowerDirName = child.name.lowercase()
            if (child.isDirectory) {
                if (lowerDirName == "thumbnails" ||
                    lowerDirName == ".thumbnails" ||
                    lowerDirName == "cache" ||
                    lowerDirName == ".cache" ||
                    lowerDirName == "temp" ||
                    lowerDirName == ".temp" ||
                    lowerDirName == "trash" ||
                    lowerDirName == ".trash"
                ) {
                    continue
                }
                if (currentDepth < maxDepth) {
                    collectRecentFilesFromDir(
                        dir = child,
                        minModifiedMillis = minModifiedMillis,
                        currentDepth = currentDepth + 1,
                        maxDepth = maxDepth,
                        out = out,
                        maxFilesToCollect = maxFilesToCollect,
                        skipUris = skipUris,
                        onSkippedAlreadyBackedUp = onSkippedAlreadyBackedUp
                    )
                }
            } else if (child.isFile) {
                if (isThumbnailOrCameraArtifact(child.name, child.absolutePath)) {
                    continue
                }
                val fileUri = Uri.fromFile(child)
                val fileUriStr = fileUri.toString()
                if (!child.canRead()) {
                    recordSkippedFile(fileUriStr, child.name, "UNREADABLE_STREAM")
                    continue
                }
                val fileLength = child.length()
                val fileLastMod = child.lastModified()
                if (isUriAlreadySkipped(fileUri, skipUris)) {
                    onSkippedAlreadyBackedUp?.invoke(fileUriStr, child.name)
                    continue
                }
                if (fileUriStr in pendingWriteUris) {
                    recordSkippedFile(fileUriStr, child.name, "IS_PENDING_WRITING")
                    continue
                }
                if (fileLength <= 0L) {
                    recordSkippedFile(fileUriStr, child.name, "ZERO_BYTES_OR_WRITING")
                    continue
                }
                if (fileLastMod >= minModifiedMillis) {
                    out.add(child)
                }
            }
        }
    }

    private data class EnqueueBatchMetrics(
        val queuedCount: Int,
        val dbLookups: Int
    )

    private suspend fun enqueueFastCapturedCandidatesWithMetrics(
        candidates: List<MediaCandidateSummary>,
        explicitUriStrings: Set<String>,
        uriSummaryMap: Map<String, BackupUriStatusSummary>
    ): EnqueueBatchMetrics {
        val settings = preferences.getSnapshot()
        if (!settings.autoBackupEnabled) return EnqueueBatchMetrics(0, 0)

        val completedUris = uriSummaryMap.values
            .filter { it.status == JobStatus.COMPLETED.name || it.status == JobStatus.RESTORED.name }
            .map { it.sourceUri }
            .toHashSet()
        knownDuplicateUris.retainAll(completedUris)

        val eligible = candidates
            .distinctBy { it.uri.toString() }
            .filter { candidate ->
                val uriStr = candidate.uri.toString()
                if (uriStr in pendingWriteUris || candidate.sizeBytes == 0L) {
                    recordSkippedFile(uriStr, candidate.displayName, "IS_PENDING_WRITING")
                    return@filter false
                }
                if (uriStr in settings.deletedHiddenUris || uriStr in settings.deletedLocalOnlyUris) {
                    recordSkippedFile(uriStr, candidate.displayName, "DELETED_BY_USER")
                    return@filter false
                }
                if (uriStr in knownDuplicateUris && uriStr !in explicitUriStrings) {
                    recordSkippedFile(uriStr, candidate.displayName, "ALREADY_BACKED_UP")
                    return@filter false
                }
                if (candidate.isFromSafFolder) {
                    return@filter true
                }
                val descriptor = UniversalFileFormatResolver.resolve(candidate.displayName, candidate.mimeType)
                val allowed = when (descriptor.backupCategory) {
                    BackupCategory.PHOTO -> settings.backupPhotos
                    BackupCategory.VIDEO -> settings.backupVideos
                    BackupCategory.FILE,
                    BackupCategory.MUSIC -> settings.backupDocuments
                }
                if (!allowed) {
                    recordSkippedFile(uriStr, candidate.displayName, "CATEGORY_DISABLED")
                }
                allowed
            }
            .sortedBy { it.dateAddedMillis }

        var newlyQueued = 0
        var dbLookups = 0
        for ((idx, candidate) in eligible.withIndex()) {
            coroutineContext.ensureActive()
            if (!preferences.getSnapshot().autoBackupEnabled) break
            val uriStr = candidate.uri.toString()
            if (uriStr in pendingWriteUris) {
                recordSkippedFile(uriStr, candidate.displayName, "IS_PENDING_WRITING")
                continue
            }
            if (!canReadCandidateUri(candidate.uri)) {
                if (!candidate.uri.scheme.equals("file", ignoreCase = true) ||
                    candidate.uri.path?.let { java.io.File(it).exists() } == true
                ) {
                    pendingWriteUris.add(uriStr)
                }
                recordSkippedFile(uriStr, candidate.displayName, "UNREADABLE_STREAM")
                continue
            }
            val existing = findUriSummary(candidate.uri, uriSummaryMap)
            if (existing != null) {
                if (existing.status == JobStatus.NOT_BACKED_UP.name || existing.status == JobStatus.DISCOVERED.name) {
                    dao.updateStatus(
                        id = existing.id,
                        status = JobStatus.QUEUED.name,
                        lastError = null,
                        permanent = false
                    )
                    dbLookups++
                    newlyQueued++
                    com.example.worker.SystemDiagnosticTracker.totalFilesEnqueued++
                    orchestrator.triggerQueueProcessing(isManualTrigger = false)
                    continue
                } else if (isAlreadyBackedUpAndUnchanged(existing, candidate.sizeBytes)) {
                    addKnownDuplicateBounded(uriStr)
                    recordSkippedFile(uriStr, candidate.displayName, "ALREADY_BACKED_UP")
                    continue
                } else if (existing.status in setOf(
                        JobStatus.QUEUED.name,
                        JobStatus.WAITING.name,
                        JobStatus.UPLOADING.name,
                        JobStatus.VERIFYING.name,
                        JobStatus.PARTIAL.name,
                        JobStatus.PAUSED.name,
                        JobStatus.WAITING_NETWORK.name,
                        JobStatus.RETRY_WAIT.name
                    ) && (candidate.sizeBytes <= 0L || candidate.sizeBytes <= existing.sizeBytes)
                ) {
                    recordSkippedFile(uriStr, candidate.displayName, "ALREADY_IN_QUEUE_${existing.status}")
                    continue
                }
            }

            val orderedTimestamp = if (candidate.dateAddedMillis > 0L) {
                candidate.dateAddedMillis
            } else {
                System.currentTimeMillis() + idx
            }
            dbLookups++
            when (
                val outcome = orchestrator.inspectAndEnqueueUri(
                    uri = candidate.uri,
                    allowDuplicateOverride = false,
                    triggerQueueImmediately = false,
                    preferredCreatedAtMillis = orderedTimestamp,
                    isAutoBackgroundScan = true
                )
            ) {
                is EnqueueOutcome.Enqueued -> {
                    newlyQueued++
                    if (candidate.isFromSafFolder) {
                        updateSafMetadataResolvedSizeIfNeeded(uriStr, outcome.item.sizeBytes)
                    }
                    com.example.worker.SystemDiagnosticTracker.totalFilesEnqueued++
                    orchestrator.triggerQueueProcessing(isManualTrigger = false)
                }
                is EnqueueOutcome.DuplicateDetected -> {
                    addKnownDuplicateBounded(uriStr)
                    if (candidate.isFromSafFolder) {
                        updateSafMetadataResolvedSizeIfNeeded(uriStr, outcome.candidateSize)
                    }
                    recordSkippedFile(uriStr, candidate.displayName, "DUPLICATE_DETECTED")
                }
                is EnqueueOutcome.Rejected -> {
                    recordSkippedFile(uriStr, candidate.displayName, outcome.reason)
                }
            }
        }

        if (newlyQueued > 0) {
            orchestrator.triggerQueueProcessing(isManualTrigger = false)
        }
        return EnqueueBatchMetrics(newlyQueued, dbLookups)
    }

    private fun isUriAlreadySkipped(uri: Uri, skipUris: Set<String>): Boolean {
        if (skipUris.isEmpty()) return false
        val raw = uri.toString()
        if (raw in skipUris) return true
        val lastSeg = uri.lastPathSegment
        if (!lastSeg.isNullOrBlank() && lastSeg.all { it.isDigit() }) {
            if ("media_id:$lastSeg" in skipUris) return true
        }
        return false
    }

    private fun findUriSummary(uri: Uri, uriSummaryMap: Map<String, BackupUriStatusSummary>): BackupUriStatusSummary? {
        val raw = uri.toString()
        uriSummaryMap[raw]?.let { return it }
        val lastSeg = uri.lastPathSegment
        if (!lastSeg.isNullOrBlank() && lastSeg.all { it.isDigit() }) {
            return uriSummaryMap["media_id:$lastSeg"]
        }
        return null
    }

    private fun isAlreadyBackedUpAndUnchanged(summary: BackupUriStatusSummary, candidateSize: Long): Boolean {
        val isCompletedStatus = summary.status in setOf(
            JobStatus.COMPLETED.name,
            JobStatus.RESTORED.name,
            JobStatus.RESTORING.name,
            JobStatus.DOWNLOADING.name,
            JobStatus.ASSEMBLING.name
        )
        if (!isCompletedStatus) return false
        return candidateSize <= 0L || summary.sizeBytes <= 0L || candidateSize <= summary.sizeBytes
    }

    private suspend fun buildBackupUriSummaryMap(): Map<String, BackupUriStatusSummary> {
        return com.example.worker.SystemDiagnosticTracker.traceSuspendOperation(
            context = context,
            operationName = "RoomScanQuery:buildBackupUriSummaryMap",
            componentName = "MediaScanner",
            warnThresholdMs = 350L
        ) {
            runCatching {
                val summaries = dao.getLightweightUriSummaries()
                val map = HashMap<String, BackupUriStatusSummary>(summaries.size * 2)
                for (s in summaries) {
                    if (s.sourceUri.isNotBlank()) {
                        map[s.sourceUri] = s
                        val parsed = runCatching { Uri.parse(s.sourceUri) }.getOrNull()
                        val lastSeg = parsed?.lastPathSegment
                        if (!lastSeg.isNullOrBlank() && lastSeg.all { it.isDigit() } && parsed.authority == "media") {
                            val existingById = map["media_id:$lastSeg"]
                            if (existingById == null || s.sizeBytes >= existingById.sizeBytes) {
                                map["media_id:$lastSeg"] = s
                            }
                        }
                    }
                }
                map
            }.getOrDefault(emptyMap())
        }
    }

    private fun buildSkipSetFromSummaryMap(uriSummaryMap: Map<String, BackupUriStatusSummary>): Set<String> {
        val activeOrDoneStatuses = setOf(
            JobStatus.COMPLETED.name,
            JobStatus.RESTORED.name,
            JobStatus.RESTORING.name,
            JobStatus.DOWNLOADING.name,
            JobStatus.ASSEMBLING.name,
            JobStatus.QUEUED.name,
            JobStatus.WAITING.name,
            JobStatus.UPLOADING.name,
            JobStatus.VERIFYING.name,
            JobStatus.PARTIAL.name,
            JobStatus.PAUSED.name,
            JobStatus.WAITING_NETWORK.name,
            JobStatus.RETRY_WAIT.name
        )
        val set = HashSet<String>(uriSummaryMap.size)
        for ((key, summary) in uriSummaryMap) {
            if (summary.status in activeOrDoneStatuses) {
                set.add(key)
            }
        }
        return set
    }

    private suspend fun buildCompletedUriSet(): Set<String> {
        return com.example.worker.SystemDiagnosticTracker.traceSuspendOperation(
            context = context,
            operationName = "RoomScanQuery:buildCompletedUriSet",
            componentName = "MediaScanner",
            warnThresholdMs = 350L
        ) {
            runCatching {
                dao.getAllCompletedSourceUris().toHashSet()
            }.getOrDefault(emptySet())
        }
    }

    private suspend fun buildAlreadyProcessedUriSet(): Set<String> {
        val map = buildBackupUriSummaryMap()
        return buildSkipSetFromSummaryMap(map)
    }

    /**
     * Wrapper kompatibilitas publik untuk rekonsiliasi penuh/inkremental melalui ScanCoordinator.
     */
    suspend fun reconcileRecentMedia(
        sinceTimestampMillis: Long = 0L,
        includeAllUnbackedUp: Boolean = true,
        triggerSource: String = "RECONCILIATION_TRIGGER",
        parentScanId: Long? = null
    ): Int {
        return requestFullReconciliation(
            source = ScanTriggerSource.fromRawLabel(triggerSource),
            sinceTimestampMillis = sinceTimestampMillis,
            includeAllUnbackedUp = includeAllUnbackedUp,
            parentScanId = parentScanId
        )
    }

    internal suspend fun executeFullReconciliation(
        batch: CoalescedScanBatch,
        scanSessionId: Long
    ): ScanExecutionResult = withContext(Dispatchers.IO) {
        val settings = preferences.getSnapshot()
        if (!settings.autoBackupEnabled && batch.primarySource != ScanTriggerSource.MANUAL) {
            return@withContext ScanExecutionResult(
                status = "CANCELLED",
                errorReason = "AutoBackup nonaktif"
            )
        }

        val scanStartMs = System.currentTimeMillis()
        val includeAllUnbackedUp = batch.includeAllUnbackedUp
        val sinceTimestampMillis = batch.sinceTimestampMillis

        var dbLookupCounter = 0
        val uriSummaryMap = buildBackupUriSummaryMap().also { dbLookupCounter++ }
        val skipUris = buildSkipSetFromSummaryMap(uriSummaryMap)
        val effectiveMinDate = if (includeAllUnbackedUp) 0L else sinceTimestampMillis.coerceAtLeast(0L)

        val persistedPending = preferences.getPersistedPendingMediaUris()
        for (pendingUri in persistedPending) {
            pendingWriteUris.add(pendingUri)
        }
        val candidates = mutableListOf<MediaCandidateSummary>()
        val explicitUriStrings = HashSet<String>()

        var msRowsExamined = 0
        var msNewRows = 0
        var msSkippedKnown = 0

        val itemUrisToInspect = LinkedHashSet<Uri>()
        for (rawUri in batch.changedUris) {
            val parsed = runCatching { Uri.parse(rawUri) }.getOrNull() ?: continue
            if (classifyUri(parsed) in setOf(ClassifiedUriType.MEDIASTORE_ITEM, ClassifiedUriType.FILE_URI)) {
                itemUrisToInspect.add(parsed)
            }
        }
        for (pendingStr in pendingWriteUris.toList()) {
            val parsed = runCatching { Uri.parse(pendingStr) }.getOrNull() ?: continue
            if (classifyUri(parsed) in setOf(ClassifiedUriType.MEDIASTORE_ITEM, ClassifiedUriType.FILE_URI)) {
                itemUrisToInspect.add(parsed)
            }
        }

        for (parsed in itemUrisToInspect) {
            coroutineContext.ensureActive()
            msRowsExamined++
            val uriStr = parsed.toString()
            val single = querySingleMediaCandidate(parsed)
            if (single != null) {
                pendingWriteUris.remove(uriStr)
                val existingSummary = findUriSummary(single.uri, uriSummaryMap)
                if (existingSummary != null && isAlreadyBackedUpAndUnchanged(existingSummary, single.sizeBytes)) {
                    msSkippedKnown++
                    addKnownDuplicateBounded(uriStr)
                } else {
                    msNewRows++
                    candidates.add(single)
                    explicitUriStrings.add(uriStr)
                }
            }
        }

        val deltaOut = queryIncrementalMediaStoreCandidates(
            backupPhotos = settings.backupPhotos,
            backupVideos = settings.backupVideos,
            backupDocuments = settings.backupDocuments,
            uriSummaryMap = uriSummaryMap,
            skipUris = skipUris,
            forceFullScan = includeAllUnbackedUp,
            minDateMillisOverride = effectiveMinDate,
            maxPagesPerCategory = if (includeAllUnbackedUp) 20 else 8
        )
        msRowsExamined += deltaOut.rowsExamined
        msNewRows += deltaOut.newCandidates.size
        msSkippedKnown += deltaOut.skippedKnown
        for (cand in deltaOut.newCandidates) {
            if (cand.uri.toString() !in explicitUriStrings) {
                candidates.add(cand)
            }
        }

        val recentMinDate = (System.currentTimeMillis() - batch.recentWindowMs).coerceAtLeast(0L)
        scanRecentPublicMediaDirectories(recentMinDate, skipUris, candidates)

        val safOutput = executeSafFoldersScanInternal(
            minModifiedMillis = 0L,
            limit = maxSafNewCandidatesPerPass,
            skipUris = skipUris,
            targetTreeUris = batch.safTreeUris,
            scanAllFolders = batch.scanAllSafFolders || batch.safTreeUris.isEmpty(),
            uriSummaryMap = uriSummaryMap,
            forceFullReconciliation = includeAllUnbackedUp
        )
        dbLookupCounter += safOutput.dbLookupCount
        candidates.addAll(safOutput.candidates)
        val filesFoundCount = candidates.size

        val enqueueMetrics = com.example.worker.SystemDiagnosticTracker.traceSuspendOperation(
            context = context,
            operationName = "FileReconciliation:ensureUnbackedUpAndPendingProcessed",
            componentName = "MediaScanner",
            warnThresholdMs = 800L
        ) {
            executeEnsureUnbackedUpAndPendingProcessedWithMetrics(
                candidates = candidates,
                forceAllowWhenAutoBackupDisabled = (batch.primarySource == ScanTriggerSource.MANUAL),
                preloadedUriSummaryMap = uriSummaryMap
            )
        }
        val queued = enqueueMetrics.queuedCount
        dbLookupCounter += enqueueMetrics.dbLookups

        // Simpan checkpoint per volume hanya setelah kandidat selesai diproses ke antrean
        for (ckpt in deltaOut.updatedCheckpoints) {
            preferences.saveMediaStoreCheckpoint(ckpt)
        }
        preferences.updatePersistedPendingMediaUris(pendingWriteUris.toSet())

        val durationMs = (System.currentTimeMillis() - scanStartMs).coerceAtLeast(0L)
        val totalExamined = msRowsExamined + safOutput.entriesExamined
        val totalSkipped = msSkippedKnown + safOutput.skippedKnown

        if (queued > 0) {
            com.example.worker.SystemDiagnosticTracker.record(
                context,
                eventType = "SCAN_COMPLETED",
                componentName = "MediaScanner",
                status = "RECONCILE_COMPLETED",
                details = "Pemindaian penuh inkremental selesai dalam ${durationMs}ms (enqueued=$queued, msRows=$msRowsExamined, safEntries=${safOutput.entriesExamined})"
            )
        } else {
            val nowScan = System.currentTimeMillis()
            com.example.worker.SystemDiagnosticTracker.lastScanTimestamp = nowScan
            com.example.worker.SystemDiagnosticTracker.lastReconciliationTimestamp = nowScan
        }
        ScanExecutionResult(
            enqueuedCount = queued,
            entriesExamined = maxOf(totalExamined, filesFoundCount),
            filesFound = filesFoundCount,
            skippedKnown = totalSkipped,
            foldersTraversed = safOutput.foldersTraversed,
            maxSafDepth = safOutput.maxSafDepth,
            mediaStoreRowsExamined = msRowsExamined,
            mediaStoreNewRows = msNewRows,
            mediaStoreSkippedKnown = msSkippedKnown,
            safDirectoriesExamined = safOutput.foldersTraversed,
            safDocumentEntriesExamined = safOutput.entriesExamined,
            safNewDocuments = safOutput.newDocumentsCount,
            safUnchangedDocuments = safOutput.unchangedDocumentsCount,
            safMetadataUnavailable = safOutput.metadataUnavailableCount,
            safPermissionErrors = safOutput.permissionErrorCount,
            safTraversalTruncation = safOutput.truncationCount,
            databaseLookupCount = dbLookupCounter,
            durationMs = durationMs,
            status = "SUCCESS"
        )
    }

    internal suspend fun executeManualScan(
        batch: CoalescedScanBatch,
        scanSessionId: Long
    ): ScanExecutionResult = withContext(Dispatchers.IO) {
        when (batch.manualAction) {
            ManualScanAction.PREVIEW_OLD_FILES,
            ManualScanAction.OLD_FILES_PREVIEW -> executeManualOldFilesPreviewInternal(batch, scanSessionId)
            ManualScanAction.COLLECTION_GALLERY_SCAN,
            ManualScanAction.COLLECTION_SCAN -> executeManualCollectionScanInternal(batch, scanSessionId)
            ManualScanAction.SAF_DIRECT_ENQUEUE -> executeSafDirectoryScan(batch, scanSessionId)
            ManualScanAction.PROCESS_EXPLICIT_CANDIDATES,
            ManualScanAction.ENSURE_CANDIDATES_PROCESSED -> {
                val startMs = System.currentTimeMillis()
                val metrics = executeEnsureUnbackedUpAndPendingProcessedWithMetrics(
                    candidates = batch.explicitCandidates,
                    forceAllowWhenAutoBackupDisabled = (batch.primarySource == ScanTriggerSource.MANUAL)
                )
                val durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
                ScanExecutionResult(
                    enqueuedCount = metrics.queuedCount,
                    entriesExamined = batch.explicitCandidates.size,
                    filesFound = batch.explicitCandidates.size,
                    skippedKnown = (batch.explicitCandidates.size - metrics.queuedCount).coerceAtLeast(0),
                    databaseLookupCount = metrics.dbLookups,
                    durationMs = durationMs,
                    status = "SUCCESS"
                )
            }
            ManualScanAction.ENQUEUE_BACKUP -> {
                executeFullReconciliation(batch, scanSessionId)
            }
        }
    }

    /**
     * Publik API kompatibilitas untuk memproses kandidat yang belum dicadangkan.
     * Jika dipanggil dari luar konteks eksekusi ScanCoordinator, permintaan diarahkan melalui ScanCoordinator.
     */
    suspend fun ensureUnbackedUpAndPendingProcessed(
        candidates: List<MediaCandidateSummary>
    ): Int = withContext(Dispatchers.IO) {
        if (kotlin.coroutines.coroutineContext[ActiveScanExecutionContext] != null) {
            executeEnsureUnbackedUpAndPendingProcessedInternal(candidates)
        } else {
            requestEnsureCandidatesProcessed(candidates, source = ScanTriggerSource.RECOVERY)
        }
    }

    internal suspend fun executeEnsureUnbackedUpAndPendingProcessedInternal(
        candidates: List<MediaCandidateSummary>,
        forceAllowWhenAutoBackupDisabled: Boolean = false
    ): Int {
        return executeEnsureUnbackedUpAndPendingProcessedWithMetrics(
            candidates = candidates,
            forceAllowWhenAutoBackupDisabled = forceAllowWhenAutoBackupDisabled
        ).queuedCount
    }

    private suspend fun executeEnsureUnbackedUpAndPendingProcessedWithMetrics(
        candidates: List<MediaCandidateSummary>,
        forceAllowWhenAutoBackupDisabled: Boolean = false,
        preloadedUriSummaryMap: Map<String, BackupUriStatusSummary>? = null
    ): EnqueueBatchMetrics = withContext(Dispatchers.IO) {
        val settings = preferences.getSnapshot()
        if (!settings.autoBackupEnabled && !forceAllowWhenAutoBackupDisabled) {
            return@withContext EnqueueBatchMetrics(0, 0)
        }

        orchestrator.recoverInterruptedJobsIfNeeded()

        if (orchestrator.canAttemptAutoDispatchOrSelfHeal() &&
            orchestrator.hasRunnablePendingItems(isManualTrigger = false) &&
            !com.example.worker.BackupSyncWorker.isAnyWorkerRunningInMemory()
        ) {
            orchestrator.triggerQueueProcessing(isManualTrigger = false)
        }

        var dbLookups = 0
        val uriSummaryMap = preloadedUriSummaryMap ?: buildBackupUriSummaryMap().also { dbLookups++ }
        if (knownDuplicateUris.isNotEmpty()) {
            val completedSet = uriSummaryMap.values
                .filter { it.status == JobStatus.COMPLETED.name || it.status == JobStatus.RESTORED.name }
                .map { it.sourceUri }
                .toHashSet()
            knownDuplicateUris.retainAll(completedSet)
        }

        val eligibleCandidates = candidates.filter { candidate ->
            val uriStr = candidate.uri.toString()
            if (uriStr in pendingWriteUris || candidate.sizeBytes == 0L || (!candidate.isFromSafFolder && candidate.sizeBytes < 0L)) {
                recordSkippedFile(uriStr, candidate.displayName, "IS_PENDING_WRITING")
                return@filter false
            }
            if (uriStr in settings.deletedHiddenUris || uriStr in settings.deletedLocalOnlyUris) {
                recordSkippedFile(uriStr, candidate.displayName, "DELETED_BY_USER")
                return@filter false
            }
            if (uriStr in knownDuplicateUris) {
                recordSkippedFile(uriStr, candidate.displayName, "ALREADY_BACKED_UP")
                return@filter false
            }
            if (candidate.isFromSafFolder) return@filter true
            val descriptor = UniversalFileFormatResolver.resolve(candidate.displayName, candidate.mimeType)
            val allowed = when (descriptor.backupCategory) {
                BackupCategory.PHOTO -> settings.backupPhotos
                BackupCategory.VIDEO -> settings.backupVideos
                BackupCategory.FILE, BackupCategory.MUSIC -> settings.backupDocuments
            }
            if (!allowed) recordSkippedFile(uriStr, candidate.displayName, "CATEGORY_DISABLED")
            allowed
        }

        val nowMs = System.currentTimeMillis()
        val recentThresholdMs = nowMs - 15 * 60_000L
        val deduplicatedCandidates = deduplicateKeepHighestResolution(eligibleCandidates)
            .distinctBy { candidate ->
                if (candidate.isFromSafFolder) {
                    candidate.uri.toString()
                } else if (candidate.sizeBytes > 0L && candidate.displayName.isNotBlank()) {
                    "${candidate.displayName.lowercase()}_${candidate.sizeBytes}"
                } else {
                    candidate.uri.toString()
                }
            }
            .sortedWith(
                compareBy<MediaCandidateSummary> {
                    if (it.isFromSafFolder || it.dateAddedMillis in recentThresholdMs..(nowMs + 60_000L)) 0 else 1
                }.thenByDescending { it.dateAddedMillis }
            )

        var newlyQueued = 0
        for ((idx, candidate) in deduplicatedCandidates.withIndex()) {
            coroutineContext.ensureActive()
            if (!preferences.getSnapshot().autoBackupEnabled && !forceAllowWhenAutoBackupDisabled) break
            val uriStr = candidate.uri.toString()
            if (uriStr in pendingWriteUris) {
                recordSkippedFile(uriStr, candidate.displayName, "IS_PENDING_WRITING")
                continue
            }

            val summary = findUriSummary(candidate.uri, uriSummaryMap)
            if (summary != null) {
                if (isAlreadyBackedUpAndUnchanged(summary, candidate.sizeBytes)) {
                    addKnownDuplicateBounded(uriStr)
                    recordSkippedFile(uriStr, candidate.displayName, "ALREADY_BACKED_UP")
                    continue
                }
                if (summary.status in setOf(
                        JobStatus.QUEUED.name,
                        JobStatus.UPLOADING.name,
                        JobStatus.VERIFYING.name,
                        JobStatus.PARTIAL.name,
                        JobStatus.WAITING.name,
                        JobStatus.PAUSED.name,
                        JobStatus.WAITING_NETWORK.name,
                        JobStatus.RETRY_WAIT.name
                    ) && (candidate.sizeBytes <= 0L || candidate.sizeBytes <= summary.sizeBytes)
                ) {
                    recordSkippedFile(uriStr, candidate.displayName, "ALREADY_IN_QUEUE_${summary.status}")
                    continue
                }
                if (summary.status == JobStatus.NOT_BACKED_UP.name || summary.status == JobStatus.DISCOVERED.name) {
                    dao.updateStatus(summary.id, JobStatus.QUEUED.name, lastError = null, permanent = false)
                    dbLookups++
                    newlyQueued++
                    com.example.worker.SystemDiagnosticTracker.totalFilesEnqueued++
                    if (newlyQueued == 1 || newlyQueued % 3 == 0) {
                        orchestrator.triggerQueueProcessing(isManualTrigger = false)
                    }
                    continue
                }
            } else if (!candidate.isFromSafFolder && candidate.displayName.isNotBlank() && candidate.sizeBytes > 0L) {
                dbLookups++
                val existingByName = dao.findAnyByNameAndSize(candidate.displayName, candidate.sizeBytes)
                if (existingByName != null) {
                    if (candidate.dateAddedMillis > 0L && (existingByName.createdAt <= 0L || existingByName.createdAt > candidate.dateAddedMillis)) {
                        dao.syncOriginalCreatedAt(existingByName.id, candidate.dateAddedMillis)
                    }
                    if (existingByName.status in setOf(
                            JobStatus.COMPLETED.name,
                            JobStatus.RESTORED.name,
                            JobStatus.RESTORING.name,
                            JobStatus.DOWNLOADING.name,
                            JobStatus.ASSEMBLING.name
                        )
                    ) {
                        addKnownDuplicateBounded(uriStr)
                        recordSkippedFile(uriStr, candidate.displayName, "ALREADY_BACKED_UP")
                        continue
                    }
                    if (existingByName.status in setOf(
                            JobStatus.QUEUED.name,
                            JobStatus.UPLOADING.name,
                            JobStatus.VERIFYING.name,
                            JobStatus.PARTIAL.name,
                            JobStatus.WAITING.name,
                            JobStatus.WAITING_NETWORK.name,
                            JobStatus.RETRY_WAIT.name
                        )
                    ) {
                        recordSkippedFile(uriStr, candidate.displayName, "ALREADY_IN_QUEUE_${existingByName.status}")
                        continue
                    }
                    if (existingByName.status == JobStatus.NOT_BACKED_UP.name || existingByName.status == JobStatus.DISCOVERED.name) {
                        dao.updateStatus(existingByName.id, JobStatus.QUEUED.name, lastError = null, permanent = false)
                        newlyQueued++
                        if (newlyQueued == 1 || newlyQueued % 3 == 0) {
                            orchestrator.triggerQueueProcessing(isManualTrigger = false)
                        }
                        continue
                    }
                }
            }

            val orderedTimestamp = if (candidate.dateAddedMillis > 0L) candidate.dateAddedMillis else System.currentTimeMillis() + idx
            dbLookups++
            when (
                val outcome = orchestrator.inspectAndEnqueueUri(
                    uri = candidate.uri,
                    allowDuplicateOverride = false,
                    triggerQueueImmediately = false,
                    preferredCreatedAtMillis = orderedTimestamp,
                    isAutoBackgroundScan = true
                )
            ) {
                is EnqueueOutcome.Enqueued -> {
                    newlyQueued++
                    if (candidate.isFromSafFolder) {
                        updateSafMetadataResolvedSizeIfNeeded(uriStr, outcome.item.sizeBytes)
                    }
                    com.example.worker.SystemDiagnosticTracker.totalFilesEnqueued++
                    if ((newlyQueued == 1 || newlyQueued % 3 == 0) &&
                        !com.example.worker.BackupSyncWorker.isAnyWorkerRunningInMemory()
                    ) {
                        orchestrator.triggerQueueProcessing(isManualTrigger = false)
                    }
                }
                is EnqueueOutcome.DuplicateDetected -> {
                    addKnownDuplicateBounded(uriStr)
                    if (candidate.isFromSafFolder) {
                        updateSafMetadataResolvedSizeIfNeeded(uriStr, outcome.candidateSize)
                    }
                    recordSkippedFile(uriStr, candidate.displayName, "DUPLICATE_DETECTED")
                }
                is EnqueueOutcome.Rejected -> {
                    recordSkippedFile(uriStr, candidate.displayName, outcome.reason)
                }
            }
        }

        orchestrator.deduplicateQueueItemsIfNeeded()
        preferences.recordReconciliationTime(System.currentTimeMillis())

        val shouldStartQueue = newlyQueued > 0 ||
            (orchestrator.canAttemptAutoDispatchOrSelfHeal() &&
                orchestrator.hasRunnablePendingItems(isManualTrigger = false))

        if (shouldStartQueue && (preferences.getSnapshot().autoBackupEnabled || forceAllowWhenAutoBackupDisabled)) {
            if (!com.example.worker.BackupSyncWorker.isAnyWorkerRunningInMemory()) {
                orchestrator.triggerQueueProcessing(isManualTrigger = false)
            }
        }
        val nowReconcile = System.currentTimeMillis()
        com.example.worker.SystemDiagnosticTracker.lastReconciliationTimestamp = nowReconcile
        com.example.worker.SystemDiagnosticTracker.lastScanTimestamp = nowReconcile
        if (newlyQueued > 0) {
            com.example.worker.SystemDiagnosticTracker.record(
                context,
                eventType = "RECONCILIATION_COMPLETED",
                componentName = "MediaScanner",
                status = "COMPLETED",
                details = "Rekonsiliasi selesai: $newlyQueued berkas dimasukkan antrean"
            )
        }
        EnqueueBatchMetrics(newlyQueued, dbLookups)
    }

    suspend fun previewOldFilesForApproval(): OldFilesScanPreview {
        return requestManualOldFilesPreview(source = ScanTriggerSource.MANUAL)
    }

    private suspend fun executeManualOldFilesPreviewInternal(
        batch: CoalescedScanBatch,
        @Suppress("UNUSED_PARAMETER") scanSessionId: Long
    ): ScanExecutionResult = withContext(Dispatchers.IO) {
        val scanStartMs = System.currentTimeMillis()
        var dbLookups = 0
        val uriSummaryMap = buildBackupUriSummaryMap().also { dbLookups++ }
        val skipUris = buildSkipSetFromSummaryMap(uriSummaryMap)
        val settings = preferences.getSnapshot()
        val found = queryEnabledCategoryCandidates(
            backupPhotos = settings.backupPhotos,
            backupVideos = settings.backupVideos,
            backupDocuments = settings.backupDocuments,
            minDateMillis = 0L,
            photoLimit = 200,
            videoLimit = 100,
            docLimit = 100,
            newestFirst = false,
            skipUris = skipUris
        )
        val msFoundCount = found.size
        val safOutput = executeSafFoldersScanInternal(
            minModifiedMillis = 0L,
            limit = 400,
            skipUris = skipUris,
            targetTreeUris = batch.safTreeUris,
            scanAllFolders = batch.scanAllSafFolders || batch.safTreeUris.isEmpty(),
            uriSummaryMap = uriSummaryMap,
            forceFullReconciliation = true
        )
        dbLookups += safOutput.dbLookupCount
        found.addAll(safOutput.candidates)
        val foundCount = found.size

        val unbackedUp = found
            .distinctBy { it.uri.toString() }
            .distinctBy {
                if (it.sizeBytes > 0L && it.displayName.isNotBlank()) {
                    "${it.displayName.lowercase()}:${it.sizeBytes}:${it.dateAddedMillis / 1000L}"
                } else {
                    it.uri.toString()
                }
            }
            .filter { candidate ->
                val summary = findUriSummary(candidate.uri, uriSummaryMap)
                summary == null || summary.status in setOf(JobStatus.NOT_BACKED_UP.name, JobStatus.DISCOVERED.name)
            }
            .sortedBy { it.dateAddedMillis }
        val unbackedCount = unbackedUp.size

        var photos = 0
        var videos = 0
        var docs = 0
        for (item in unbackedUp) {
            when (orchestrator.resolveCategory(item.mimeType, item.displayName)) {
                BackupCategory.PHOTO -> photos++
                BackupCategory.VIDEO -> videos++
                BackupCategory.FILE, BackupCategory.MUSIC -> docs++
            }
        }
        val preview = OldFilesScanPreview(
            candidates = unbackedUp,
            totalBytes = unbackedUp.sumOf { it.sizeBytes.coerceAtLeast(0L) },
            photoCount = photos,
            videoCount = videos,
            documentCount = docs
        )
        val durationMs = (System.currentTimeMillis() - scanStartMs).coerceAtLeast(0L)
        ScanExecutionResult(
            enqueuedCount = unbackedCount,
            entriesExamined = maxOf(foundCount, safOutput.entriesExamined + msFoundCount),
            filesFound = foundCount,
            skippedKnown = (foundCount - unbackedCount).coerceAtLeast(0) + safOutput.skippedKnown,
            foldersTraversed = safOutput.foldersTraversed,
            maxSafDepth = safOutput.maxSafDepth,
            mediaStoreRowsExamined = msFoundCount,
            mediaStoreNewRows = msFoundCount,
            safDirectoriesExamined = safOutput.foldersTraversed,
            safDocumentEntriesExamined = safOutput.entriesExamined,
            safNewDocuments = safOutput.newDocumentsCount,
            safUnchangedDocuments = safOutput.unchangedDocumentsCount,
            safMetadataUnavailable = safOutput.metadataUnavailableCount,
            safPermissionErrors = safOutput.permissionErrorCount,
            safTraversalTruncation = safOutput.truncationCount,
            databaseLookupCount = dbLookups,
            durationMs = durationMs,
            oldFilesPreview = preview,
            status = "SUCCESS"
        )
    }

    suspend fun enqueueApprovedOldFiles(candidates: List<MediaCandidateSummary>): Int = withContext(Dispatchers.IO) {
        var added = 0
        val uriSummaryMap = buildBackupUriSummaryMap()
        val sortedOldestFirst = candidates
            .distinctBy { it.uri.toString() }
            .sortedBy { it.dateAddedMillis }
        for ((idx, item) in sortedOldestFirst.withIndex()) {
            val existing = findUriSummary(item.uri, uriSummaryMap)
            if (existing != null && existing.status !in setOf(JobStatus.NOT_BACKED_UP.name, JobStatus.DISCOVERED.name)) {
                continue
            }
            val orderedTimestamp = if (item.dateAddedMillis > 0L) item.dateAddedMillis else System.currentTimeMillis() + idx
            val res = orchestrator.inspectAndEnqueueUri(
                uri = item.uri,
                allowDuplicateOverride = false,
                triggerQueueImmediately = false,
                preferredCreatedAtMillis = orderedTimestamp,
                isAutoBackgroundScan = true
            )
            if (res is EnqueueOutcome.Enqueued) added++
        }
        orchestrator.deduplicateQueueItemsIfNeeded()
        if (added > 0) orchestrator.triggerQueueProcessing(isManualTrigger = true)
        added
    }

    suspend fun scanAllDeviceFilesForCollection(limitPerCategory: Int = 5_000): List<MediaCandidateSummary> {
        return requestManualCollectionScan(limitPerCategory = limitPerCategory, source = ScanTriggerSource.MANUAL)
    }

    private suspend fun executeManualCollectionScanInternal(
        batch: CoalescedScanBatch,
        @Suppress("UNUSED_PARAMETER") scanSessionId: Long
    ): ScanExecutionResult = withContext(Dispatchers.IO) {
        val scanStartMs = System.currentTimeMillis()
        val limitPerCategory = batch.collectionLimitPerCategory.coerceAtLeast(50)
        var dbLookups = 0
        val uriSummaryMap = buildBackupUriSummaryMap().also { dbLookups++ }
        val allFound = queryEnabledCategoryCandidates(
            backupPhotos = true,
            backupVideos = true,
            backupDocuments = true,
            minDateMillis = 0L,
            photoLimit = limitPerCategory,
            videoLimit = limitPerCategory,
            docLimit = limitPerCategory,
            newestFirst = true
        )
        val msFoundCount = allFound.size
        val safOutput = executeSafFoldersScanInternal(
            minModifiedMillis = 0L,
            limit = limitPerCategory,
            skipUris = emptySet(),
            targetTreeUris = batch.safTreeUris,
            scanAllFolders = batch.scanAllSafFolders || batch.safTreeUris.isEmpty(),
            uriSummaryMap = uriSummaryMap,
            forceFullReconciliation = false,
            includeAlreadyBackedUp = true
        )
        dbLookups += safOutput.dbLookupCount
        allFound.addAll(safOutput.candidates)
        val rawFoundCount = allFound.size

        val deduplicated = deduplicateKeepHighestResolution(allFound)
            .distinctBy { candidate ->
                if (candidate.sizeBytes > 0L && candidate.displayName.isNotBlank()) {
                    "${candidate.displayName.lowercase()}_${candidate.sizeBytes}"
                } else {
                    candidate.uri.toString()
                }
            }
            .sortedByDescending { it.dateAddedMillis }
        val finalCount = deduplicated.size
        val durationMs = (System.currentTimeMillis() - scanStartMs).coerceAtLeast(0L)
        ScanExecutionResult(
            enqueuedCount = finalCount,
            entriesExamined = maxOf(rawFoundCount, safOutput.entriesExamined + msFoundCount),
            filesFound = finalCount,
            skippedKnown = (rawFoundCount - finalCount).coerceAtLeast(0),
            foldersTraversed = safOutput.foldersTraversed,
            maxSafDepth = safOutput.maxSafDepth,
            mediaStoreRowsExamined = msFoundCount,
            mediaStoreNewRows = msFoundCount,
            safDirectoriesExamined = safOutput.foldersTraversed,
            safDocumentEntriesExamined = safOutput.entriesExamined,
            safNewDocuments = safOutput.newDocumentsCount,
            safUnchangedDocuments = safOutput.unchangedDocumentsCount,
            safMetadataUnavailable = safOutput.metadataUnavailableCount,
            safPermissionErrors = safOutput.permissionErrorCount,
            safTraversalTruncation = safOutput.truncationCount,
            databaseLookupCount = dbLookups,
            durationMs = durationMs,
            collectionItems = deduplicated,
            status = "SUCCESS"
        )
    }

    @Volatile
    var simulatedMediaStoreVersionOverride: String? = null

    @Volatile
    var simulatedMediaStoreGenerationOverride: Long? = null

    internal data class IncrementalMediaStoreDeltaOutput(
        val newCandidates: List<MediaCandidateSummary>,
        val rowsExamined: Int,
        val skippedKnown: Int,
        val updatedCheckpoint: MediaStoreVolumeCheckpoint?,
        val updatedCheckpoints: List<MediaStoreVolumeCheckpoint> = listOfNotNull(updatedCheckpoint)
    )

    private fun getMediaStoreVolumeVersionSafe(volumeName: String = "external_primary"): String {
        simulatedMediaStoreVersionOverride?.let { return it }
        customMediaStoreVersionProvider?.invoke(volumeName)?.let { return it }
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaStore.getVersion(context, volumeName) ?: ""
            } else {
                MediaStore.getVersion(context) ?: ""
            }
        }.getOrDefault("")
    }

    private fun getMediaStoreCurrentGenerationSafe(volumeName: String = "external_primary"): Long {
        simulatedMediaStoreGenerationOverride?.let { return it }
        customMediaStoreGenerationProvider?.invoke(volumeName)?.let { return it }
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                MediaStore.getGeneration(context, volumeName)
            } else {
                0L
            }
        }.getOrDefault(0L)
    }

    private suspend fun queryIncrementalMediaStoreCandidates(
        backupPhotos: Boolean,
        backupVideos: Boolean,
        backupDocuments: Boolean,
        uriSummaryMap: Map<String, BackupUriStatusSummary>,
        skipUris: Set<String>,
        forceFullScan: Boolean,
        minDateMillisOverride: Long = 0L,
        maxPagesPerCategory: Int = 10,
        volumeName: String = "external_primary"
    ): IncrementalMediaStoreDeltaOutput {
        val allNewCandidates = mutableListOf<MediaCandidateSummary>()
        var totalRowsExamined = 0
        var totalSkippedKnown = 0
        val updatedCheckpoints = mutableListOf<MediaStoreVolumeCheckpoint>()

        suspend fun scanSingleVolumeWithOwnCheckpoint(
            volName: String,
            isPrimaryDefault: Boolean
        ): MediaStoreVolumeCheckpoint {
            val currentVersion = getMediaStoreVolumeVersionSafe(volName)
            val currentVolumeGeneration = getMediaStoreCurrentGenerationSafe(volName)
            var savedCheckpoint = preferences.getMediaStoreCheckpoint(volName)

            val versionChanged = savedCheckpoint.mediaStoreVersion.isNotBlank() &&
                currentVersion.isNotBlank() &&
                savedCheckpoint.mediaStoreVersion != currentVersion
            val generationReset = savedCheckpoint.lastGenerationAdded > 0L &&
                currentVolumeGeneration > 0L &&
                currentVolumeGeneration < savedCheckpoint.lastGenerationAdded

            if (versionChanged || generationReset) {
                val resetReason = if (versionChanged) {
                    "MediaStore[$volName] version berubah (${savedCheckpoint.mediaStoreVersion} -> $currentVersion)"
                } else {
                    "MediaStore[$volName] generation reset (${savedCheckpoint.lastGenerationAdded} -> $currentVolumeGeneration)"
                }
                preferences.resetMediaStoreCheckpoint(volName)
                savedCheckpoint = MediaStoreVolumeCheckpoint(volumeName = volName)
                com.example.worker.SystemDiagnosticTracker.record(
                    context,
                    eventType = "MEDIASTORE_VERSION_RESET",
                    componentName = "MediaScanner",
                    status = "CHECKPOINT_RESET",
                    details = "$resetReason. Checkpoint di-reset otomatis untuk rekonsiliasi penuh aman."
                )
                logger.log("INFO", "BACKUP", "Reset Checkpoint MediaStore", resetReason)
            }

            val useIncrementalCheckpoint = !forceFullScan &&
                !versionChanged &&
                !generationReset &&
                savedCheckpoint.initialBaselineEstablished &&
                minDateMillisOverride <= 0L

            val effectiveMaxPages = if (versionChanged || generationReset || !savedCheckpoint.initialBaselineEstablished || forceFullScan) {
                maxOf(maxPagesPerCategory, 20)
            } else {
                maxPagesPerCategory.coerceAtLeast(5)
            }
            val pageSize = 100
            val maxCandidatesPerCategory = effectiveMaxPages * pageSize

            var maxGenAdded = savedCheckpoint.lastGenerationAdded
            var maxGenModified = savedCheckpoint.lastGenerationModified
            var maxDateAddedSec = savedCheckpoint.lastDateAddedSec
            var maxDateModifiedSec = savedCheckpoint.lastDateModifiedSec
            var maxMediaId = savedCheckpoint.lastMaxMediaId
            var anyCategoryTruncated = false

            suspend fun runCategory(collectionUri: Uri, fallbackMime: String) {
                val catOut = queryMediaStoreUriWithMetrics(
                    collectionUri = collectionUri,
                    fallbackMime = fallbackMime,
                    minDateMillis = minDateMillisOverride,
                    limit = maxCandidatesPerCategory,
                    newestFirst = true,
                    skipUris = skipUris,
                    uriSummaryMap = uriSummaryMap,
                    checkpoint = if (useIncrementalCheckpoint) savedCheckpoint else null
                )
                allNewCandidates.addAll(catOut.candidates)
                totalRowsExamined += catOut.rowsExamined
                totalSkippedKnown += catOut.skippedKnown
                if (catOut.maxGenerationAdded > maxGenAdded) maxGenAdded = catOut.maxGenerationAdded
                if (catOut.maxGenerationModified > maxGenModified) maxGenModified = catOut.maxGenerationModified
                if (catOut.maxDateAddedSec > maxDateAddedSec) maxDateAddedSec = catOut.maxDateAddedSec
                if (catOut.maxDateModifiedSec > maxDateModifiedSec) maxDateModifiedSec = catOut.maxDateModifiedSec
                if (catOut.maxMediaId > maxMediaId) maxMediaId = catOut.maxMediaId
                if (catOut.truncatedByLimit) anyCategoryTruncated = true
            }

            if (isPrimaryDefault) {
                if (backupPhotos) {
                    runCategory(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "image/jpeg")
                }
                if (backupVideos) {
                    runCategory(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "video/mp4")
                }
                if (backupDocuments) {
                    runCategory(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, "audio/mpeg")
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        runCategory(MediaStore.Downloads.EXTERNAL_CONTENT_URI, "application/octet-stream")
                    }
                    runCategory(MediaStore.Files.getContentUri("external"), "application/octet-stream")
                }
            } else {
                if (backupPhotos) {
                    runCategory(MediaStore.Images.Media.getContentUri(volName), "image/jpeg")
                }
                if (backupVideos) {
                    runCategory(MediaStore.Video.Media.getContentUri(volName), "video/mp4")
                }
                if (backupDocuments) {
                    runCategory(MediaStore.Audio.Media.getContentUri(volName), "audio/mpeg")
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        runCategory(MediaStore.Downloads.getContentUri(volName), "application/octet-stream")
                    }
                    runCategory(MediaStore.Files.getContentUri(volName), "application/octet-stream")
                }
            }

            // Jangan melompatkan lastGenerationAdded ke currentVolumeGeneration tanpa baris terkomit,
            // karena pada Android 11+ baris IS_PENDING=1 milik aplikasi lain tersembunyi dari query()
            // sehingga lompatan checkpoint berisiko melewati file baru yang belum selesai ditulis.
            val hasTopWatermark = maxMediaId > 0L || maxGenAdded > 0L || maxDateAddedSec > 0L
            return MediaStoreVolumeCheckpoint(
                volumeName = volName,
                mediaStoreVersion = currentVersion.ifBlank { savedCheckpoint.mediaStoreVersion },
                lastGenerationAdded = maxGenAdded,
                lastGenerationModified = maxGenModified,
                lastDateAddedSec = maxDateAddedSec,
                lastDateModifiedSec = maxDateModifiedSec,
                lastMaxMediaId = maxMediaId,
                initialBaselineEstablished = when {
                    savedCheckpoint.initialBaselineEstablished -> true
                    minDateMillisOverride > 0L && !hasTopWatermark -> false
                    anyCategoryTruncated && !hasTopWatermark -> false
                    else -> true
                }
            )
        }

        val primaryCheckpoint = scanSingleVolumeWithOwnCheckpoint(
            volName = volumeName,
            isPrimaryDefault = true
        )
        updatedCheckpoints.add(primaryCheckpoint)

        // Sertakan juga volume eksternal sekunder (mis. kartu MicroSD) dengan checkpoint independen per volume
        val secondaryVolumes = resolveSecondaryExternalVolumeNames()
        for (secVol in secondaryVolumes) {
            if (!secVol.equals(volumeName, ignoreCase = true)) {
                updatedCheckpoints.add(
                    scanSingleVolumeWithOwnCheckpoint(
                        volName = secVol,
                        isPrimaryDefault = false
                    )
                )
            }
        }

        return IncrementalMediaStoreDeltaOutput(
            newCandidates = allNewCandidates.distinctBy { it.uri.toString() },
            rowsExamined = totalRowsExamined,
            skippedKnown = totalSkippedKnown,
            updatedCheckpoint = primaryCheckpoint,
            updatedCheckpoints = updatedCheckpoints
        )
    }

    private fun resolveSecondaryExternalVolumeNames(): List<String> {
        customSecondaryVolumeNamesProvider?.let { provider ->
            return provider()
                .filter { vol ->
                    vol.isNotBlank() &&
                        !vol.equals("external", ignoreCase = true) &&
                        !vol.equals(MediaStore.VOLUME_EXTERNAL_PRIMARY, ignoreCase = true)
                }
                .sorted()
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return emptyList()
        return runCatching {
            MediaStore.getExternalVolumeNames(context)
                .filter { vol ->
                    vol.isNotBlank() &&
                        !vol.equals("external", ignoreCase = true) &&
                        !vol.equals(MediaStore.VOLUME_EXTERNAL_PRIMARY, ignoreCase = true)
                }
                .sorted()
        }.getOrDefault(emptyList())
    }

    private suspend fun queryEnabledCategoryCandidates(
        backupPhotos: Boolean,
        backupVideos: Boolean,
        backupDocuments: Boolean,
        minDateMillis: Long,
        photoLimit: Int,
        videoLimit: Int,
        docLimit: Int,
        newestFirst: Boolean,
        skipUris: Set<String> = emptySet(),
        includeGeneralFilesTable: Boolean = true
    ): MutableList<MediaCandidateSummary> {
        val list = mutableListOf<MediaCandidateSummary>()
        val seenUris = HashSet<String>()
        fun appendUnique(items: List<MediaCandidateSummary>) {
            for (cand in items) {
                if (seenUris.add(cand.uri.toString())) {
                    list.add(cand)
                }
            }
        }
        if (backupPhotos) {
            appendUnique(
                queryMediaStoreUri(
                    collectionUri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    fallbackMime = "image/jpeg",
                    minDateMillis = minDateMillis,
                    limit = photoLimit,
                    newestFirst = newestFirst,
                    skipUris = skipUris
                )
            )
        }
        if (backupVideos) {
            appendUnique(
                queryMediaStoreUri(
                    collectionUri = MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    fallbackMime = "video/mp4",
                    minDateMillis = minDateMillis,
                    limit = videoLimit,
                    newestFirst = newestFirst,
                    skipUris = skipUris
                )
            )
        }
        if (backupDocuments) {
            appendUnique(
                queryMediaStoreUri(
                    collectionUri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    fallbackMime = "audio/mpeg",
                    minDateMillis = minDateMillis,
                    limit = docLimit,
                    newestFirst = newestFirst,
                    skipUris = skipUris
                )
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appendUnique(
                    queryMediaStoreUri(
                        collectionUri = MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        fallbackMime = "application/octet-stream",
                        minDateMillis = minDateMillis,
                        limit = docLimit,
                        newestFirst = newestFirst,
                        skipUris = skipUris
                    )
                )
            }
            if (includeGeneralFilesTable) {
                appendUnique(
                    queryMediaStoreUri(
                        collectionUri = MediaStore.Files.getContentUri("external"),
                        fallbackMime = "application/octet-stream",
                        minDateMillis = minDateMillis,
                        limit = docLimit,
                        newestFirst = newestFirst,
                        skipUris = skipUris
                    )
                )
            }
        }
        // Query eksplisit seluruh volume sekunder (termasuk MicroSD) agar file SD card selalu terdeteksi
        // meski OEM membatasi alias "external" atau batas kuota utama tercapai oleh penyimpanan internal.
        for (secVol in resolveSecondaryExternalVolumeNames()) {
            if (backupPhotos) {
                appendUnique(
                    queryMediaStoreUri(
                        collectionUri = MediaStore.Images.Media.getContentUri(secVol),
                        fallbackMime = "image/jpeg",
                        minDateMillis = minDateMillis,
                        limit = photoLimit,
                        newestFirst = newestFirst,
                        skipUris = skipUris
                    )
                )
            }
            if (backupVideos) {
                appendUnique(
                    queryMediaStoreUri(
                        collectionUri = MediaStore.Video.Media.getContentUri(secVol),
                        fallbackMime = "video/mp4",
                        minDateMillis = minDateMillis,
                        limit = videoLimit,
                        newestFirst = newestFirst,
                        skipUris = skipUris
                    )
                )
            }
            if (backupDocuments) {
                appendUnique(
                    queryMediaStoreUri(
                        collectionUri = MediaStore.Audio.Media.getContentUri(secVol),
                        fallbackMime = "audio/mpeg",
                        minDateMillis = minDateMillis,
                        limit = docLimit,
                        newestFirst = newestFirst,
                        skipUris = skipUris
                    )
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    appendUnique(
                        queryMediaStoreUri(
                            collectionUri = MediaStore.Downloads.getContentUri(secVol),
                            fallbackMime = "application/octet-stream",
                            minDateMillis = minDateMillis,
                            limit = docLimit,
                            newestFirst = newestFirst,
                            skipUris = skipUris
                        )
                    )
                }
                if (includeGeneralFilesTable) {
                    appendUnique(
                        queryMediaStoreUri(
                            collectionUri = MediaStore.Files.getContentUri(secVol),
                            fallbackMime = "application/octet-stream",
                            minDateMillis = minDateMillis,
                            limit = docLimit,
                            newestFirst = newestFirst,
                            skipUris = skipUris
                        )
                    )
                }
            }
        }
        return list
    }

    private suspend fun querySingleMediaCandidate(targetUri: Uri): MediaCandidateSummary? {
        val targetUriStr = targetUri.toString()
        if (targetUriStr in simulatedSecurityExceptionUris) {
            val safeReason = "SecurityException: Izin baca dicabut untuk URI $targetUriStr"
            recordScanDiagnostic(
                ScanSourceDiagnostic(
                    sourceLabel = "SingleMediaUri",
                    sourceUri = targetUriStr,
                    status = "SECURITY_EXCEPTION",
                    discoveredCount = 0,
                    errorReason = safeReason
                )
            )
            logger.log("WARN", "BACKUP", "Akses URI Media Ditolak", safeReason)
            return null
        }
        if (targetUri.scheme == "file") {
            val filePath = targetUri.path ?: return null
            val diskFile = java.io.File(filePath)
            if (!diskFile.exists() || !diskFile.isFile || !diskFile.canRead()) {
                recordSkippedFile(targetUriStr, diskFile.name, "UNREADABLE_STREAM")
                return null
            }
            val size = diskFile.length()
            if (size <= 0L) {
                pendingWriteUris.add(targetUriStr)
                recordSkippedFile(targetUriStr, diskFile.name, "ZERO_BYTES_OR_WRITING")
                return null
            }
            pendingWriteUris.remove(targetUriStr)
            val descriptor = UniversalFileFormatResolver.resolve(
                rawFileName = diskFile.name,
                reportedMimeType = null
            )
            return MediaCandidateSummary(
                uri = targetUri,
                displayName = descriptor.preservedFileName,
                sizeBytes = size,
                mimeType = descriptor.resolvedMimeType,
                dateAddedMillis = diskFile.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis()
            )
        }
        val lastSeg = targetUri.lastPathSegment ?: return null
        if (lastSeg.none { it.isDigit() }) return null
        val projection = mutableListOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.DATA
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            projection.add(MediaStore.MediaColumns.IS_PENDING)
            projection.add(MediaStore.MediaColumns.DATE_TAKEN)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            projection.add(MediaStore.MediaColumns.IS_TRASHED)
        }
        return try {
            context.contentResolver.query(
                targetUri,
                projection.toTypedArray(),
                null,
                null,
                null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val nameCol = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val rawName = if (nameCol >= 0 && !cursor.isNull(nameCol)) cursor.getString(nameCol) else null
                val pendingCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.MediaColumns.IS_PENDING)
                } else -1
                val trashedCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    cursor.getColumnIndex(MediaStore.MediaColumns.IS_TRASHED)
                } else -1
                if (pendingCol >= 0 && !cursor.isNull(pendingCol) && cursor.getInt(pendingCol) == 1) {
                    pendingWriteUris.add(targetUriStr)
                    recordSkippedFile(targetUriStr, rawName ?: "pending_$lastSeg", "IS_PENDING_WRITING")
                    return@use null
                }
                if (trashedCol >= 0 && !cursor.isNull(trashedCol) && cursor.getInt(trashedCol) == 1) {
                    pendingWriteUris.remove(targetUriStr)
                    recordSkippedFile(targetUriStr, rawName ?: "trashed_$lastSeg", "TRASHED")
                    return@use null
                }
                val sizeCol = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val mimeCol = cursor.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
                val dateCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_ADDED)
                val modCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                val dataCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                val dateTakenCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.MediaColumns.DATE_TAKEN)
                } else -1

                var size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else 0L
                if (size <= 0L && dataCol >= 0 && !cursor.isNull(dataCol)) {
                    val path = cursor.getString(dataCol)
                    if (!path.isNullOrBlank()) {
                        size = java.io.File(path).length()
                    }
                }
                if (size <= 0L) {
                    size = runCatching {
                        context.contentResolver.openAssetFileDescriptor(targetUri, "r")?.use { it.length } ?: 0L
                    }.getOrDefault(0L)
                }
                if (size <= 0L) {
                    pendingWriteUris.add(targetUriStr)
                    recordSkippedFile(targetUriStr, rawName ?: "empty_$lastSeg", "ZERO_BYTES_OR_WRITING")
                    return@use null
                }
                // File sudah selesai ditulis (IS_PENDING == 0 dan size > 0)
                pendingWriteUris.remove(targetUriStr)
                val rawMime = if (mimeCol >= 0 && !cursor.isNull(mimeCol)) cursor.getString(mimeCol) else null
                val descriptor = UniversalFileFormatResolver.resolve(
                    rawFileName = rawName ?: "media_${System.currentTimeMillis()}",
                    reportedMimeType = rawMime
                )
                val dateRaw = if (dateCol >= 0 && !cursor.isNull(dateCol)) cursor.getLong(dateCol) else 0L
                val modRaw = if (modCol >= 0 && !cursor.isNull(modCol)) cursor.getLong(modCol) else 0L
                val takenMillis = if (dateTakenCol >= 0 && !cursor.isNull(dateTakenCol)) cursor.getLong(dateTakenCol) else 0L
                val effectiveRaw = if (dateRaw > 0L) dateRaw else modRaw
                val effectiveMillis = when {
                    effectiveRaw > 100_000_000_000L -> effectiveRaw
                    effectiveRaw > 0L -> effectiveRaw * 1000L
                    takenMillis > 0L -> takenMillis
                    else -> System.currentTimeMillis()
                }
                MediaCandidateSummary(
                    uri = targetUri,
                    displayName = descriptor.preservedFileName,
                    sizeBytes = size,
                    mimeType = descriptor.resolvedMimeType,
                    dateAddedMillis = effectiveMillis
                )
            }
        } catch (se: SecurityException) {
            val safeReason = SecureTokenStore.redactSecrets(se.message ?: "SecurityException pada $targetUriStr")
            recordScanDiagnostic(
                ScanSourceDiagnostic(
                    sourceLabel = "SingleMediaUri",
                    sourceUri = targetUriStr,
                    status = "SECURITY_EXCEPTION",
                    discoveredCount = 0,
                    errorReason = safeReason
                )
            )
            logger.log("WARN", "BACKUP", "Izin Media Ditolak pada URI", "URI: $targetUriStr | Detail: $safeReason")
            null
        } catch (e: Exception) {
            val safeReason = SecureTokenStore.redactSecrets(e.message ?: "Error membaca URI $targetUriStr")
            recordScanDiagnostic(
                ScanSourceDiagnostic(
                    sourceLabel = "SingleMediaUri",
                    sourceUri = targetUriStr,
                    status = "QUERY_ERROR",
                    discoveredCount = 0,
                    errorReason = safeReason
                )
            )
            null
        }
    }

    private data class MediaStoreCategoryQueryOutput(
        val candidates: List<MediaCandidateSummary>,
        val rowsExamined: Int,
        val skippedKnown: Int,
        val maxGenerationAdded: Long,
        val maxGenerationModified: Long,
        val maxDateAddedSec: Long,
        val maxDateModifiedSec: Long,
        val maxMediaId: Long,
        val truncatedByLimit: Boolean
    )

    private suspend fun queryMediaStoreUri(
        collectionUri: Uri,
        fallbackMime: String,
        minDateMillis: Long,
        limit: Int,
        newestFirst: Boolean = false,
        skipUris: Set<String> = emptySet()
    ): List<MediaCandidateSummary> {
        return queryMediaStoreUriWithMetrics(
            collectionUri = collectionUri,
            fallbackMime = fallbackMime,
            minDateMillis = minDateMillis,
            limit = limit,
            newestFirst = newestFirst,
            skipUris = skipUris,
            uriSummaryMap = emptyMap(),
            checkpoint = null
        ).candidates
    }

    private suspend fun queryMediaStoreUriWithMetrics(
        collectionUri: Uri,
        fallbackMime: String,
        minDateMillis: Long,
        limit: Int,
        newestFirst: Boolean = false,
        skipUris: Set<String> = emptySet(),
        uriSummaryMap: Map<String, BackupUriStatusSummary> = emptyMap(),
        checkpoint: MediaStoreVolumeCheckpoint? = null
    ): MediaStoreCategoryQueryOutput {
        val result = mutableListOf<MediaCandidateSummary>()
        val collectionUriStr = collectionUri.toString()
        val sourceLabel = when {
            collectionUriStr.contains("images", ignoreCase = true) -> "MediaStore.Images"
            collectionUriStr.contains("video", ignoreCase = true) -> "MediaStore.Video"
            collectionUriStr.contains("audio", ignoreCase = true) -> "MediaStore.Audio"
            collectionUriStr.contains("downloads", ignoreCase = true) -> "MediaStore.Downloads"
            collectionUriStr.contains("file", ignoreCase = true) -> "MediaStore.Files"
            else -> "MediaStore"
        }

        if (collectionUriStr in simulatedSecurityExceptionUris || "ALL_MEDIASTORE" in simulatedSecurityExceptionUris) {
            val safeReason = "SecurityException: Izin akses dicabut untuk $sourceLabel ($collectionUriStr)"
            recordScanDiagnostic(
                ScanSourceDiagnostic(
                    sourceLabel = sourceLabel,
                    sourceUri = collectionUriStr,
                    status = "SECURITY_EXCEPTION",
                    discoveredCount = 0,
                    errorReason = safeReason
                )
            )
            logger.log(
                level = "WARN",
                category = "BACKUP",
                title = "Izin Media Dicabut ($sourceLabel)",
                message = "Tidak dapat memindai $collectionUriStr: $safeReason"
            )
            return MediaStoreCategoryQueryOutput(
                candidates = result,
                rowsExamined = 0,
                skippedKnown = 0,
                maxGenerationAdded = checkpoint?.lastGenerationAdded ?: 0L,
                maxGenerationModified = checkpoint?.lastGenerationModified ?: 0L,
                maxDateAddedSec = checkpoint?.lastDateAddedSec ?: 0L,
                maxDateModifiedSec = checkpoint?.lastDateModifiedSec ?: 0L,
                maxMediaId = checkpoint?.lastMaxMediaId ?: 0L,
                truncatedByLimit = false
            )
        }

        val projection = mutableListOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.DATA
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            projection.add(MediaStore.MediaColumns.IS_PENDING)
            projection.add(MediaStore.MediaColumns.DATE_TAKEN)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            projection.add(MediaStore.MediaColumns.IS_TRASHED)
            projection.add(MediaStore.MediaColumns.GENERATION_ADDED)
            projection.add(MediaStore.MediaColumns.GENERATION_MODIFIED)
        }

        val minDateSeconds = (minDateMillis / 1000L).coerceAtLeast(0L)
        val isFilesTable = collectionUriStr.contains("file", ignoreCase = true)
        val filesMediaExclusion = if (isFilesTable) {
            "(${MediaStore.MediaColumns.MIME_TYPE} NOT LIKE 'image/%' AND ${MediaStore.MediaColumns.MIME_TYPE} NOT LIKE 'video/%' AND ${MediaStore.MediaColumns.MIME_TYPE} NOT LIKE 'audio/%')"
        } else null

        val selectionParts = mutableListOf<String>()
        val selectionArgsList = mutableListOf<String>()

        if (checkpoint != null && checkpoint.initialBaselineEstablished) {
            val hasGenCheckpoint = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                (checkpoint.lastGenerationAdded > 0L || checkpoint.lastGenerationModified > 0L)
            val overlapDateSec = (checkpoint.lastDateAddedSec - 2L).coerceAtLeast(0L)
            val overlapModSec = (checkpoint.lastDateModifiedSec - 2L).coerceAtLeast(0L)
            if (hasGenCheckpoint) {
                selectionParts.add(
                    "(${MediaStore.MediaColumns.GENERATION_ADDED} > ? OR " +
                        "${MediaStore.MediaColumns.GENERATION_MODIFIED} > ? OR " +
                        "${MediaStore.MediaColumns._ID} > ?)"
                )
                selectionArgsList.add(checkpoint.lastGenerationAdded.toString())
                selectionArgsList.add(checkpoint.lastGenerationModified.toString())
                selectionArgsList.add(checkpoint.lastMaxMediaId.toString())
            } else if (checkpoint.lastDateAddedSec > 0L || checkpoint.lastMaxMediaId > 0L) {
                selectionParts.add(
                    "(${MediaStore.MediaColumns.DATE_ADDED} >= ? OR " +
                        "${MediaStore.MediaColumns.DATE_MODIFIED} >= ? OR " +
                        "${MediaStore.MediaColumns._ID} > ?)"
                )
                selectionArgsList.add(overlapDateSec.toString())
                selectionArgsList.add(overlapModSec.toString())
                selectionArgsList.add(checkpoint.lastMaxMediaId.toString())
            }
        } else if (minDateSeconds > 0L) {
            selectionParts.add("(${MediaStore.MediaColumns.DATE_ADDED} >= ? OR ${MediaStore.MediaColumns.DATE_MODIFIED} >= ?)")
            selectionArgsList.add(minDateSeconds.toString())
            selectionArgsList.add(minDateSeconds.toString())
        }
        if (filesMediaExclusion != null) {
            selectionParts.add(filesMediaExclusion)
        }

        val selection = if (selectionParts.isNotEmpty()) selectionParts.joinToString(" AND ") else null
        val selectionArgs = if (selectionArgsList.isNotEmpty()) selectionArgsList.toTypedArray() else null
        val sortOrder = if (newestFirst) {
            "${MediaStore.MediaColumns.DATE_ADDED} DESC, ${MediaStore.MediaColumns.DATE_MODIFIED} DESC, ${MediaStore.MediaColumns._ID} DESC"
        } else {
            "${MediaStore.MediaColumns.DATE_ADDED} ASC, ${MediaStore.MediaColumns._ID} ASC"
        }

        var rowsExamined = 0
        var skippedKnownCount = 0
        var skippedPendingCount = 0
        var skippedZeroOrInvalidCount = 0
        var maxGenAdded = checkpoint?.lastGenerationAdded ?: 0L
        var maxGenMod = checkpoint?.lastGenerationModified ?: 0L
        var maxDateAddedSec = checkpoint?.lastDateAddedSec ?: 0L
        var maxDateModSec = checkpoint?.lastDateModifiedSec ?: 0L
        var maxMediaId = checkpoint?.lastMaxMediaId ?: 0L
        var truncatedByLimit = false

        try {
            com.example.worker.SystemDiagnosticTracker.traceSyncOperation(
                context = context,
                operationName = "MediaStoreQuery:$sourceLabel",
                componentName = "MediaScanner",
                warnThresholdMs = 500L
            ) {
                context.contentResolver.query(
                    collectionUri,
                    projection.toTypedArray(),
                    selection,
                    selectionArgs,
                    sortOrder
                )
            }?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameCol = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val sizeCol = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val mimeCol = cursor.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
                val dateCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_ADDED)
                val modCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                val dataCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                val dateTakenCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.MediaColumns.DATE_TAKEN)
                } else -1
                val pendingCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.MediaColumns.IS_PENDING)
                } else -1
                val trashedCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    cursor.getColumnIndex(MediaStore.MediaColumns.IS_TRASHED)
                } else -1
                val genAddedCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    cursor.getColumnIndex(MediaStore.MediaColumns.GENERATION_ADDED)
                } else -1
                val genModCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    cursor.getColumnIndex(MediaStore.MediaColumns.GENERATION_MODIFIED)
                } else -1

                while (cursor.moveToNext()) {
                    if (result.size >= limit) {
                        truncatedByLimit = true
                        break
                    }
                    if (rowsExamined > 0 && rowsExamined % 100 == 0) {
                        coroutineContext.ensureActive()
                    }
                    val id = cursor.getLong(idCol)
                    val dateRaw = if (dateCol >= 0 && !cursor.isNull(dateCol)) cursor.getLong(dateCol) else 0L
                    val modRaw = if (modCol >= 0 && !cursor.isNull(modCol)) cursor.getLong(modCol) else 0L
                    val dateSec = if (dateRaw > 100_000_000_000L) dateRaw / 1000L else dateRaw
                    val modSec = if (modRaw > 100_000_000_000L) modRaw / 1000L else modRaw
                    val genAdded = if (genAddedCol >= 0 && !cursor.isNull(genAddedCol)) cursor.getLong(genAddedCol) else 0L
                    val genMod = if (genModCol >= 0 && !cursor.isNull(genModCol)) cursor.getLong(genModCol) else 0L

                    // Jika ContentProvider tiruan (mis. di unit test) tidak memfilter SQL WHERE secara internal,
                    // pastikan filter inkremental checkpoint tetap ditegakkan sebelum memeriksa penuh baris lama.
                    val hasAnyWatermark = checkpoint != null && (
                        checkpoint.lastGenerationAdded > 0L ||
                            checkpoint.lastGenerationModified > 0L ||
                            checkpoint.lastMaxMediaId > 0L ||
                            checkpoint.lastDateAddedSec > 0L ||
                            checkpoint.lastDateModifiedSec > 0L
                        )
                    if (checkpoint != null && checkpoint.initialBaselineEstablished && hasAnyWatermark) {
                        val isAfterGen = (checkpoint.lastGenerationAdded > 0L || checkpoint.lastGenerationModified > 0L) &&
                            (genAdded > checkpoint.lastGenerationAdded || genMod > checkpoint.lastGenerationModified)
                        val isAfterId = checkpoint.lastMaxMediaId > 0L && id > checkpoint.lastMaxMediaId
                        val isAfterDate = checkpoint.lastDateAddedSec > 0L &&
                            (dateSec > checkpoint.lastDateAddedSec || modSec > checkpoint.lastDateModifiedSec)
                        val isSameTimestampNewId = checkpoint.lastDateAddedSec > 0L &&
                            dateSec == checkpoint.lastDateAddedSec &&
                            id > checkpoint.lastMaxMediaId
                        if (!isAfterGen && !isAfterId && !isAfterDate && !isSameTimestampNewId) {
                            continue
                        }
                    }

                    rowsExamined++

                    val contentUri = ContentUris.withAppendedId(collectionUri, id)
                    val contentUriStr = contentUri.toString()
                    val rawName = if (nameCol >= 0 && !cursor.isNull(nameCol)) cursor.getString(nameCol) else null

                    if (pendingCol >= 0 && !cursor.isNull(pendingCol) && cursor.getInt(pendingCol) == 1) {
                        pendingWriteUris.add(contentUriStr)
                        skippedPendingCount++
                        recordSkippedFile(contentUriStr, rawName ?: "media_$id", "IS_PENDING_WRITING")
                        continue
                    }

                    fun recordWatermarkFromCommittedRow() {
                        if (id > maxMediaId) maxMediaId = id
                        if (dateSec > maxDateAddedSec) maxDateAddedSec = dateSec
                        if (modSec > maxDateModSec) maxDateModSec = modSec
                        if (genAdded > maxGenAdded) maxGenAdded = genAdded
                        if (genMod > maxGenMod) maxGenMod = genMod
                    }

                    if (trashedCol >= 0 && !cursor.isNull(trashedCol) && cursor.getInt(trashedCol) == 1) {
                        pendingWriteUris.remove(contentUriStr)
                        recordWatermarkFromCommittedRow()
                        recordSkippedFile(contentUriStr, rawName ?: "media_$id", "TRASHED")
                        continue
                    }

                    val existingSummary = findUriSummary(contentUri, uriSummaryMap)
                    val reportedSize = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else 0L
                    if (isUriAlreadySkipped(contentUri, skipUris) &&
                        (existingSummary == null || isAlreadyBackedUpAndUnchanged(existingSummary, reportedSize) ||
                            existingSummary.status in setOf(
                                JobStatus.QUEUED.name,
                                JobStatus.UPLOADING.name,
                                JobStatus.VERIFYING.name,
                                JobStatus.PARTIAL.name,
                                JobStatus.WAITING.name
                            ))
                    ) {
                        recordWatermarkFromCommittedRow()
                        skippedKnownCount++
                        continue
                    }

                    var diskFileLength = 0L
                    var diskFilePath: String? = null
                    if (dataCol >= 0 && !cursor.isNull(dataCol)) {
                        val filePath = cursor.getString(dataCol)
                        if (!filePath.isNullOrBlank()) {
                            diskFilePath = filePath
                            if (isThumbnailOrCameraArtifact(rawName ?: "", filePath)) {
                                continue
                            }
                            val diskFile = java.io.File(filePath)
                            if (diskFile.isDirectory) {
                                continue
                            }
                            if (diskFile.parentFile?.exists() == true && !diskFile.exists()) {
                                val afdLength = runCatching {
                                    context.contentResolver.openAssetFileDescriptor(contentUri, "r")?.use { afd ->
                                        val len = afd.length
                                        val stat = afd.parcelFileDescriptor.statSize
                                        when {
                                            len > 0L -> len
                                            stat > 0L -> stat
                                            len < 0L -> -1L
                                            else -> 0L
                                        }
                                    }
                                }.getOrNull()
                                if (afdLength == null || afdLength == 0L) {
                                    skippedZeroOrInvalidCount++
                                    recordSkippedFile(contentUriStr, rawName ?: diskFile.name, "DELETED_ON_DISK")
                                    continue
                                } else if (afdLength > 0L) {
                                    diskFileLength = afdLength
                                }
                            }
                            if (diskFile.exists()) {
                                diskFileLength = diskFile.length()
                                if (mediaStoreIndexedPaths.size >= 5_000) {
                                    mediaStoreIndexedPaths.clear()
                                }
                                mediaStoreIndexedPaths.add(diskFile.absolutePath)
                            }
                        }
                    }
                    if (rawName != null && isThumbnailOrCameraArtifact(rawName, diskFilePath)) {
                        continue
                    }
                    var size = maxOf(reportedSize, diskFileLength)
                    if (size <= 0L) {
                        val fallbackAfdLen = runCatching {
                            context.contentResolver.openAssetFileDescriptor(contentUri, "r")?.use { afd ->
                                maxOf(afd.length, afd.parcelFileDescriptor.statSize)
                            } ?: 0L
                        }.getOrDefault(0L)
                        if (fallbackAfdLen > 0L) {
                            size = fallbackAfdLen
                        }
                    }
                    if (size <= 0L) {
                        pendingWriteUris.add(contentUriStr)
                        skippedZeroOrInvalidCount++
                        recordSkippedFile(contentUriStr, rawName ?: "media_$id", "ZERO_BYTES_OR_WRITING")
                        continue
                    }
                    pendingWriteUris.remove(contentUriStr)
                    recordWatermarkFromCommittedRow()
                    val rawMime = if (mimeCol >= 0 && !cursor.isNull(mimeCol)) cursor.getString(mimeCol) else null
                    if (rawMime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        continue
                    }
                    val descriptor = UniversalFileFormatResolver.resolve(
                        rawFileName = rawName ?: "media_$id",
                        reportedMimeType = rawMime ?: fallbackMime
                    )
                    val takenMillis = if (dateTakenCol >= 0 && !cursor.isNull(dateTakenCol)) cursor.getLong(dateTakenCol) else 0L
                    val effectiveRaw = if (dateRaw > 0L) dateRaw else modRaw
                    val effectiveMillis = when {
                        effectiveRaw > 100_000_000_000L -> effectiveRaw
                        effectiveRaw > 0L -> effectiveRaw * 1000L
                        takenMillis > 0L -> takenMillis
                        else -> 0L
                    }
                    val candidate = MediaCandidateSummary(
                        uri = contentUri,
                        displayName = descriptor.preservedFileName,
                        sizeBytes = size,
                        mimeType = descriptor.resolvedMimeType,
                        dateAddedMillis = effectiveMillis
                    )
                    result.add(candidate)
                    com.example.worker.SystemDiagnosticTracker.totalFilesDiscovered++
                    com.example.worker.SystemDiagnosticTracker.lastScanTimestamp = System.currentTimeMillis()
                }
            }
            recordScanDiagnostic(
                ScanSourceDiagnostic(
                    sourceLabel = sourceLabel,
                    sourceUri = collectionUriStr,
                    status = if (result.isNotEmpty()) "SUCCESS" else "EMPTY",
                    discoveredCount = result.size,
                    skippedPendingWriteCount = skippedPendingCount,
                    skippedInvalidOrZeroCount = skippedZeroOrInvalidCount
                )
            )
        } catch (e: SecurityException) {
            val safeReason = SecureTokenStore.redactSecrets(e.message ?: "SecurityException saat membaca $sourceLabel")
            recordScanDiagnostic(
                ScanSourceDiagnostic(
                    sourceLabel = sourceLabel,
                    sourceUri = collectionUriStr,
                    status = "SECURITY_EXCEPTION",
                    discoveredCount = 0,
                    skippedPendingWriteCount = skippedPendingCount,
                    skippedInvalidOrZeroCount = skippedZeroOrInvalidCount,
                    errorReason = safeReason
                )
            )
            logger.log(
                level = "WARN",
                category = "BACKUP",
                title = "Izin Media Tidak Tersedia ($sourceLabel)",
                message = "Pemindaian $collectionUriStr ditolak: $safeReason"
            )
        } catch (e: Exception) {
            val safeReason = SecureTokenStore.redactSecrets(e.message ?: "Kesalahan query pada $sourceLabel")
            recordScanDiagnostic(
                ScanSourceDiagnostic(
                    sourceLabel = sourceLabel,
                    sourceUri = collectionUriStr,
                    status = "QUERY_ERROR",
                    discoveredCount = 0,
                    skippedPendingWriteCount = skippedPendingCount,
                    skippedInvalidOrZeroCount = skippedZeroOrInvalidCount,
                    errorReason = safeReason
                )
            )
            logger.log(
                level = "WARN",
                category = "BACKUP",
                title = "Gagal Memindai Sumber Media ($sourceLabel)",
                message = "URI: $collectionUriStr | Alasan: $safeReason"
            )
        }
        return MediaStoreCategoryQueryOutput(
            candidates = result,
            rowsExamined = rowsExamined,
            skippedKnown = skippedKnownCount,
            maxGenerationAdded = maxGenAdded,
            maxGenerationModified = maxGenMod,
            maxDateAddedSec = maxDateAddedSec,
            maxDateModifiedSec = maxDateModSec,
            maxMediaId = maxMediaId,
            truncatedByLimit = truncatedByLimit
        )
    }

    internal data class SafScanInternalOutput(
        val candidates: List<MediaCandidateSummary>,
        val entriesExamined: Int,
        val skippedKnown: Int,
        val foldersTraversed: Int,
        val maxSafDepth: Int,
        val newDocumentsCount: Int = 0,
        val unchangedDocumentsCount: Int = 0,
        val metadataUnavailableCount: Int = 0,
        val permissionErrorCount: Int = 0,
        val truncationCount: Int = 0,
        val dbLookupCount: Int = 0
    ) {
        companion object {
            val EMPTY = SafScanInternalOutput(
                candidates = emptyList(),
                entriesExamined = 0,
                skippedKnown = 0,
                foldersTraversed = 0,
                maxSafDepth = 0
            )
        }
    }

    /**
     * Memindai folder SAF aktif pilihan pengguna beserta subfoldernya (hingga 8 tingkat) secara inkremental
     * menggunakan indeks metadata persisten (`SafDocumentMetadataEntity`) dan ringkasan batch database.
     *
     * Optimasi Tahap 3:
     * 1. File lama yang tidak berubah dilewati secara O(1) saat iterasi cursor berlangsung tanpa mengambil slot kandidat,
     *    sehingga file baru di urutan akhir folder besar (mis. posisi 5.001–5.005) tetap ditemukan dalam satu pass.
     * 2. Tidak pernah memalsukan `COLUMN_LAST_MODIFIED` dengan `System.currentTimeMillis()`; jika tidak tersedia,
     *    disimpan sebagai `providerLastModified = -1L` dan `lastModifiedKnown = false`.
     * 3. Menghapus pembacaan stream parsial 64 KB saat traversal; ukuran diresolusikan dari `COLUMN_SIZE`,
     *    `AssetFileDescriptor.length`, atau `ParcelFileDescriptor.statSize`, atau ditandai `-1L` (`sizeKnown = false`)
     *    untuk dihitung penuh saat persiapan upload.
     * 4. Mendeteksi siklus direktori (`visitedDocumentIds`) dan mendukung pembatalan korutin (`ensureActive()`).
     */
    internal suspend fun executeSafFoldersScanInternal(
        minModifiedMillis: Long,
        limit: Int,
        skipUris: Set<String> = emptySet(),
        targetTreeUris: Set<String> = emptySet(),
        scanAllFolders: Boolean = true,
        uriSummaryMap: Map<String, BackupUriStatusSummary> = emptyMap(),
        forceFullReconciliation: Boolean = false,
        includeAlreadyBackedUp: Boolean = false
    ): SafScanInternalOutput {
        val result = mutableListOf<MediaCandidateSummary>()
        var dbLookups = 0
        val allEnabledFolders = dao.getEnabledMonitoredFolders().also { dbLookups++ }
        val folders = if (!scanAllFolders && targetTreeUris.isNotEmpty()) {
            allEnabledFolders.filter { folder ->
                folder.treeUri in targetTreeUris ||
                    targetTreeUris.any { target -> target.startsWith(folder.treeUri) || folder.treeUri.startsWith(target) }
            }
        } else {
            allEnabledFolders
        }
        if (folders.isEmpty()) {
            return SafScanInternalOutput.EMPTY.copy(dbLookupCount = dbLookups)
        }

        val activeUriSummaryMap = if (uriSummaryMap.isEmpty() && skipUris.isNotEmpty()) {
            buildBackupUriSummaryMap().also { dbLookups++ }
        } else {
            uriSummaryMap
        }

        var totalEntriesExamined = 0
        var totalSkippedKnown = 0
        var totalFoldersTraversed = 0
        var maxSafDepthObserved = 0
        var totalNewDocuments = 0
        var totalUnchangedDocuments = 0
        var totalMetadataUnavailable = 0
        var totalPermissionErrors = 0
        var totalTruncationCount = 0

        val perFolderNewLimit = limit.coerceAtLeast(150)

        for (folder in folders) {
            coroutineContext.ensureActive()
            val maskedTreeUri = com.example.worker.SystemDiagnosticTracker.maskSafUrisAndSecrets(folder.treeUri)
            val folderCandidates = mutableListOf<MediaCandidateSummary>()
            val metadataUpsertBuffer = mutableListOf<SafDocumentMetadataEntity>()
            val traversalMetrics = SafTraversalMetrics()
            val nowScanMillis = System.currentTimeMillis()

            val existingSafMetadataList = runCatching {
                dao.getSafMetadataForTree(folder.treeUri).also { dbLookups++ }
            }.getOrDefault(emptyList())
            val existingSafIndexMap = HashMap<String, SafDocumentMetadataEntity>(existingSafMetadataList.size * 2)
            for (meta in existingSafMetadataList) {
                existingSafIndexMap[meta.docUri] = meta
                recordSafMetadataInRamBounded(meta)
            }

            try {
                if (folder.treeUri in simulatedSecurityExceptionUris) {
                    throw SecurityException("Izin SAF dicabut untuk folder ${folder.displayName}")
                }
                val treeUri = Uri.parse(folder.treeUri)
                if (treeUri.scheme == "file") {
                    val dirFile = treeUri.path?.let { java.io.File(it) }
                    if (dirFile == null || !dirFile.exists() || !dirFile.isDirectory || !dirFile.canRead()) {
                        throw SecurityException("Folder lokal SAF tidak dapat dibaca: ${folder.displayName}")
                    }
                    collectSafLocalDirectoryIncremental(
                        treeUriStr = folder.treeUri,
                        dir = dirFile,
                        parentDocId = dirFile.absolutePath,
                        minModifiedMillis = minModifiedMillis,
                        newCandidateLimit = perFolderNewLimit,
                        currentDepth = 0,
                        maxDepth = 8,
                        skipUris = skipUris,
                        uriSummaryMap = activeUriSummaryMap,
                        existingSafIndexMap = existingSafIndexMap,
                        nowScanMillis = nowScanMillis,
                        outCandidates = folderCandidates,
                        outMetadataUpserts = metadataUpsertBuffer,
                        metrics = traversalMetrics,
                        includeAlreadyBackedUp = includeAlreadyBackedUp
                    )
                } else {
                    val rootDocId = runCatching {
                        DocumentsContract.getTreeDocumentId(treeUri)
                    }.getOrElse {
                        runCatching { DocumentsContract.getDocumentId(treeUri) }.getOrNull()
                    }
                    if (rootDocId.isNullOrBlank()) {
                        throw SecurityException("Document ID pohon SAF tidak valid untuk ${folder.displayName}")
                    }
                    val visitedDocumentIds = HashSet<String>()
                    com.example.worker.SystemDiagnosticTracker.traceSuspendOperation(
                        context = context,
                        operationName = "SAFTraversal:${folder.displayName}",
                        componentName = "MediaScanner",
                        warnThresholdMs = 800L
                    ) {
                        traverseSafDirectory(
                            treeUri = treeUri,
                            treeUriStr = folder.treeUri,
                            parentDocumentId = rootDocId,
                            minModifiedMillis = minModifiedMillis,
                            limit = perFolderNewLimit,
                            currentDepth = 0,
                            maxDepth = 8,
                            skipUris = skipUris,
                            uriSummaryMap = activeUriSummaryMap,
                            existingSafIndexMap = existingSafIndexMap,
                            visitedDocumentIds = visitedDocumentIds,
                            nowScanMillis = nowScanMillis,
                            outList = folderCandidates,
                            outMetadataUpserts = metadataUpsertBuffer,
                            metrics = traversalMetrics,
                            includeAlreadyBackedUp = includeAlreadyBackedUp
                        )
                    }
                }

                if (metadataUpsertBuffer.isNotEmpty()) {
                    for (chunk in metadataUpsertBuffer.chunked(250)) {
                        runCatching {
                            dao.upsertSafMetadataBatch(chunk)
                            dbLookups++
                        }
                    }
                }

                val selectedFromFolder = folderCandidates
                    .sortedByDescending { it.dateAddedMillis }
                    .take(perFolderNewLimit)

                for (cand in selectedFromFolder) {
                    result.add(cand)
                    com.example.worker.SystemDiagnosticTracker.totalFilesDiscovered++
                    com.example.worker.SystemDiagnosticTracker.lastScanTimestamp = System.currentTimeMillis()
                }

                val completedFullPass = !traversalMetrics.truncated
                runCatching {
                    dao.updateMonitoredFolderScanState(
                        id = folder.id,
                        scannedAt = nowScanMillis,
                        initialScanCompleted = folder.initialScanCompleted || completedFullPass,
                        lastCompleteScanAt = if (completedFullPass) nowScanMillis else folder.lastCompleteScanAt,
                        resumeCursorDocId = if (traversalMetrics.truncated) traversalMetrics.lastExaminedDocId else null,
                        lastKnownFileCount = traversalMetrics.entriesExamined,
                        lastPermissionError = null
                    )
                    dbLookups++
                }

                totalEntriesExamined += traversalMetrics.entriesExamined
                totalSkippedKnown += traversalMetrics.unchangedCount
                totalFoldersTraversed += maxOf(1, traversalMetrics.foldersTraversed)
                maxSafDepthObserved = maxOf(maxSafDepthObserved, traversalMetrics.maxDepthObserved)
                totalNewDocuments += selectedFromFolder.size
                totalUnchangedDocuments += traversalMetrics.unchangedCount
                totalMetadataUnavailable += traversalMetrics.metadataUnavailableCount
                if (traversalMetrics.truncated) {
                    totalTruncationCount++
                }

                recordScanDiagnostic(
                    ScanSourceDiagnostic(
                        sourceLabel = "SAF:${folder.displayName}",
                        sourceUri = folder.treeUri,
                        status = if (selectedFromFolder.isNotEmpty()) "SUCCESS" else "EMPTY",
                        discoveredCount = selectedFromFolder.size
                    )
                )
                if (selectedFromFolder.isNotEmpty()) {
                    com.example.worker.SystemDiagnosticTracker.record(
                        context,
                        eventType = "SAF_SCAN_COMPLETED",
                        componentName = "MediaScanner",
                        status = "COMPLETED",
                        details = "Folder SAF '${folder.displayName}' menemukan ${selectedFromFolder.size} item baru (diperiksa=${traversalMetrics.entriesExamined}, folders=${maxOf(1, traversalMetrics.foldersTraversed)})"
                    )
                }
            } catch (se: SecurityException) {
                totalPermissionErrors++
                val safeReason = SecureTokenStore.redactSecrets(se.message ?: "Izin SAF dicabut")
                runCatching {
                    dao.updateMonitoredFolderScanState(
                        id = folder.id,
                        scannedAt = nowScanMillis,
                        initialScanCompleted = folder.initialScanCompleted,
                        lastCompleteScanAt = folder.lastCompleteScanAt,
                        resumeCursorDocId = folder.resumeCursorDocId,
                        lastKnownFileCount = folder.lastKnownFileCount,
                        lastPermissionError = safeReason
                    )
                    dbLookups++
                }
                recordScanDiagnostic(
                    ScanSourceDiagnostic(
                        sourceLabel = "SAF:${folder.displayName}",
                        sourceUri = folder.treeUri,
                        status = "SECURITY_EXCEPTION",
                        discoveredCount = 0,
                        errorReason = safeReason
                    )
                )
                com.example.worker.SystemDiagnosticTracker.record(
                    context,
                    eventType = "SAF_PERMISSION_ERROR",
                    componentName = "MediaScanner",
                    status = "PERMISSION_DENIED",
                    details = "Izin baca SAF tidak valid pada '${folder.displayName}' ($maskedTreeUri): $safeReason",
                    exceptionClass = se.javaClass.simpleName
                )
                logger.log(
                    level = "WARN",
                    category = "BACKUP",
                    title = "Izin Folder SAF Dicabut: ${folder.displayName}",
                    message = "URI: $maskedTreeUri | Detail: $safeReason"
                )
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: Exception) {
                totalPermissionErrors++
                val safeReason = SecureTokenStore.redactSecrets(e.message ?: "Folder SAF tidak dapat diakses")
                recordScanDiagnostic(
                    ScanSourceDiagnostic(
                        sourceLabel = "SAF:${folder.displayName}",
                        sourceUri = folder.treeUri,
                        status = "QUERY_ERROR",
                        discoveredCount = 0,
                        errorReason = safeReason
                    )
                )
                com.example.worker.SystemDiagnosticTracker.record(
                    context,
                    eventType = "SAF_PERMISSION_ERROR",
                    componentName = "MediaScanner",
                    status = "QUERY_ERROR",
                    details = "Gagal mengakses folder SAF '${folder.displayName}': $safeReason",
                    exceptionClass = e.javaClass.simpleName
                )
                logger.log(
                    level = "WARN",
                    category = "BACKUP",
                    title = "Gagal Memindai Folder SAF: ${folder.displayName}",
                    message = "URI: $maskedTreeUri | Detail: $safeReason"
                )
            }
        }

        return SafScanInternalOutput(
            candidates = result,
            entriesExamined = totalEntriesExamined,
            skippedKnown = totalSkippedKnown,
            foldersTraversed = totalFoldersTraversed,
            maxSafDepth = maxSafDepthObserved,
            newDocumentsCount = totalNewDocuments,
            unchangedDocumentsCount = totalUnchangedDocuments,
            metadataUnavailableCount = totalMetadataUnavailable,
            permissionErrorCount = totalPermissionErrors,
            truncationCount = totalTruncationCount,
            dbLookupCount = dbLookups
        )
    }

    private class SafTraversalMetrics(
        var entriesExamined: Int = 0,
        var foldersTraversed: Int = 0,
        var maxDepthObserved: Int = 0,
        var newCandidatesCount: Int = 0,
        var unchangedCount: Int = 0,
        var metadataUnavailableCount: Int = 0,
        var truncated: Boolean = false,
        var lastExaminedDocId: String? = null
    )

    private suspend fun collectSafLocalDirectoryIncremental(
        treeUriStr: String,
        dir: java.io.File,
        parentDocId: String,
        minModifiedMillis: Long,
        newCandidateLimit: Int,
        currentDepth: Int,
        maxDepth: Int,
        skipUris: Set<String>,
        uriSummaryMap: Map<String, BackupUriStatusSummary>,
        existingSafIndexMap: Map<String, SafDocumentMetadataEntity>,
        nowScanMillis: Long,
        outCandidates: MutableList<MediaCandidateSummary>,
        outMetadataUpserts: MutableList<SafDocumentMetadataEntity>,
        metrics: SafTraversalMetrics,
        includeAlreadyBackedUp: Boolean = false
    ) {
        if (currentDepth > maxDepth || metrics.truncated) return
        coroutineContext.ensureActive()
        metrics.foldersTraversed++
        if (currentDepth > metrics.maxDepthObserved) {
            metrics.maxDepthObserved = currentDepth
        }
        val children = dir.listFiles() ?: return
        val subDirs = mutableListOf<java.io.File>()
        for (child in children) {
            if (metrics.entriesExamined > 0 && metrics.entriesExamined % 100 == 0) {
                coroutineContext.ensureActive()
            }
            if (child.name.startsWith(".")) continue
            if (child.isDirectory) {
                val lowerDirName = child.name.lowercase()
                if (lowerDirName in setOf("thumbnails", ".thumbnails", "cache", ".cache", "temp", ".temp", "trash", ".trash")) {
                    continue
                }
                if (currentDepth < maxDepth) {
                    subDirs.add(child)
                }
                continue
            }
            if (!child.isFile) continue
            metrics.entriesExamined++
            if (isThumbnailOrCameraArtifact(child.name, child.absolutePath)) continue
            val fileUri = Uri.fromFile(child)
            val fileUriStr = fileUri.toString()
            if (!child.canRead()) {
                recordSkippedFile(fileUriStr, child.name, "UNREADABLE_STREAM")
                continue
            }
            val fileLength = child.length()
            val rawLastMod = child.lastModified()
            val lastModKnown = rawLastMod > 0L
            val providerLastMod = if (lastModKnown) rawLastMod else -1L
            if (!lastModKnown) {
                metrics.metadataUnavailableCount++
            }
            if (fileLength <= 0L) {
                recordSkippedFile(fileUriStr, child.name, "ZERO_BYTES_OR_WRITING")
                continue
            }
            val prevMeta = existingSafIndexMap[fileUriStr] ?: knownSafFileMetadata[fileUriStr]
            val existingBackup = uriSummaryMap[fileUriStr]
            val isBackedUpOrInQueue = isUriAlreadySkipped(fileUri, skipUris) ||
                (existingBackup != null && existingBackup.status !in setOf(JobStatus.NOT_BACKED_UP.name, JobStatus.DISCOVERED.name, JobStatus.FAILED.name, JobStatus.FAILED_PERMANENT.name))

            val isUnchanged = if (prevMeta != null) {
                prevMeta.displayName == child.name &&
                    (!prevMeta.sizeKnown || prevMeta.sizeBytes <= 0L || prevMeta.sizeBytes == fileLength) &&
                    (!lastModKnown || !prevMeta.lastModifiedKnown || prevMeta.providerLastModified == providerLastMod)
            } else {
                existingBackup != null && (existingBackup.sizeBytes <= 0L || existingBackup.sizeBytes == fileLength)
            }

            val descriptor = UniversalFileFormatResolver.resolve(
                rawFileName = child.name,
                reportedMimeType = null
            )
            val updatedMeta = SafDocumentMetadataEntity(
                docUri = fileUriStr,
                treeUri = treeUriStr,
                documentId = child.absolutePath,
                parentDocumentId = parentDocId,
                displayName = child.name,
                mimeType = descriptor.resolvedMimeType,
                sizeBytes = fileLength,
                sizeKnown = true,
                providerLastModified = providerLastMod,
                lastModifiedKnown = lastModKnown,
                firstObservedAt = prevMeta?.firstObservedAt ?: nowScanMillis,
                lastSeenAt = nowScanMillis,
                contentFingerprint = prevMeta?.contentFingerprint ?: "${child.name}|$fileLength|$providerLastMod"
            )
            recordSafMetadataInRamBounded(updatedMeta)
            outMetadataUpserts.add(updatedMeta)

            if (isBackedUpOrInQueue && isUnchanged) {
                metrics.unchangedCount++
                if (!includeAlreadyBackedUp) {
                    if (metrics.unchangedCount <= 10) {
                        recordSkippedFile(fileUriStr, child.name, "ALREADY_BACKED_UP")
                    }
                    continue
                }
            }
            if (minModifiedMillis > 0L && lastModKnown && providerLastMod < minModifiedMillis) {
                metrics.unchangedCount++
                continue
            }
            if (outCandidates.size >= newCandidateLimit) {
                metrics.truncated = true
                metrics.lastExaminedDocId = child.absolutePath
                break
            }
            outCandidates.add(
                MediaCandidateSummary(
                    uri = fileUri,
                    displayName = descriptor.preservedFileName,
                    sizeBytes = fileLength,
                    mimeType = descriptor.resolvedMimeType,
                    dateAddedMillis = if (lastModKnown) providerLastMod else (prevMeta?.firstObservedAt ?: nowScanMillis),
                    isFromSafFolder = true
                )
            )
            metrics.newCandidatesCount++
        }
        for (sub in subDirs) {
            if (metrics.truncated) break
            collectSafLocalDirectoryIncremental(
                treeUriStr = treeUriStr,
                dir = sub,
                parentDocId = sub.absolutePath,
                minModifiedMillis = minModifiedMillis,
                newCandidateLimit = newCandidateLimit,
                currentDepth = currentDepth + 1,
                maxDepth = maxDepth,
                skipUris = skipUris,
                uriSummaryMap = uriSummaryMap,
                existingSafIndexMap = existingSafIndexMap,
                nowScanMillis = nowScanMillis,
                outCandidates = outCandidates,
                outMetadataUpserts = outMetadataUpserts,
                metrics = metrics,
                includeAlreadyBackedUp = includeAlreadyBackedUp
            )
        }
    }

    private suspend fun traverseSafDirectory(
        treeUri: Uri,
        treeUriStr: String,
        parentDocumentId: String,
        minModifiedMillis: Long,
        limit: Int,
        currentDepth: Int,
        maxDepth: Int,
        skipUris: Set<String>,
        uriSummaryMap: Map<String, BackupUriStatusSummary>,
        existingSafIndexMap: Map<String, SafDocumentMetadataEntity>,
        visitedDocumentIds: MutableSet<String>,
        nowScanMillis: Long,
        outList: MutableList<MediaCandidateSummary>,
        outMetadataUpserts: MutableList<SafDocumentMetadataEntity>,
        metrics: SafTraversalMetrics,
        includeAlreadyBackedUp: Boolean = false
    ): Int {
        if (currentDepth > maxDepth || metrics.truncated) return 0
        if (!visitedDocumentIds.add(parentDocumentId)) {
            return 0
        }
        coroutineContext.ensureActive()
        metrics.foldersTraversed++
        if (currentDepth > metrics.maxDepthObserved) {
            metrics.maxDepthObserved = currentDepth
        }
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocumentId)
        if (childrenUri.toString() in simulatedSecurityExceptionUris) {
            throw SecurityException("Izin akses dicabut pada subdirektori SAF $parentDocumentId")
        }
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )

        var skippedCount = 0
        val subdirectories = mutableListOf<String>()
        val cursor = context.contentResolver.query(childrenUri, projection, null, null, null)
            ?: throw SecurityException("Provider dokumen mengembalikan cursor null untuk $childrenUri (izin SAF tidak valid)")

        val activeOrDoneStatuses = setOf(
            JobStatus.COMPLETED.name,
            JobStatus.RESTORED.name,
            JobStatus.RESTORING.name,
            JobStatus.DOWNLOADING.name,
            JobStatus.ASSEMBLING.name,
            JobStatus.QUEUED.name,
            JobStatus.WAITING.name,
            JobStatus.UPLOADING.name,
            JobStatus.VERIFYING.name,
            JobStatus.PARTIAL.name,
            JobStatus.PAUSED.name,
            JobStatus.WAITING_NETWORK.name,
            JobStatus.RETRY_WAIT.name
        )

        cursor.use { c ->
            val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            val modIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)

            while (c.moveToNext()) {
                if (metrics.entriesExamined > 0 && metrics.entriesExamined % 100 == 0) {
                    coroutineContext.ensureActive()
                }
                if (idIdx < 0 || c.isNull(idIdx)) continue
                val childId = c.getString(idIdx) ?: continue
                val rawMime = if (mimeIdx >= 0 && !c.isNull(mimeIdx)) c.getString(mimeIdx) else null
                if (rawMime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    if (currentDepth < maxDepth && childId !in visitedDocumentIds) {
                        subdirectories.add(childId)
                    }
                    continue
                }

                metrics.entriesExamined++
                val rawName = if (nameIdx >= 0 && !c.isNull(nameIdx)) c.getString(nameIdx) else null
                val fallbackName = childId.substringAfterLast('/').substringAfterLast(':').ifBlank {
                    "file_${childId.hashCode()}"
                }
                val displayName = rawName ?: fallbackName
                val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                val docUriStr = docUri.toString()

                val hasCursorSize = sizeIdx >= 0 && !c.isNull(sizeIdx)
                val rawCursorSize = if (hasCursorSize) c.getLong(sizeIdx) else -1L
                if (!hasCursorSize || rawCursorSize < 0L) {
                    metrics.metadataUnavailableCount++
                }

                val hasCursorMod = modIdx >= 0 && !c.isNull(modIdx)
                val rawCursorMod = if (hasCursorMod) c.getLong(modIdx) else -1L
                val lastModifiedKnown = rawCursorMod > 0L
                val providerLastModified = when {
                    !lastModifiedKnown -> -1L
                    rawCursorMod > 100_000_000_000L -> rawCursorMod
                    else -> rawCursorMod * 1000L
                }
                if (!lastModifiedKnown) {
                    metrics.metadataUnavailableCount++
                }

                val prevMeta = existingSafIndexMap[docUriStr] ?: knownSafFileMetadata[docUriStr]
                val existingBackup = uriSummaryMap[docUriStr]
                val isBackedUpOrQueued = isUriAlreadySkipped(docUri, skipUris) ||
                    (existingBackup != null && existingBackup.status in activeOrDoneStatuses)

                val isUnchangedFromMetadata = if (prevMeta != null) {
                    val nameSame = prevMeta.displayName == displayName
                    val sizeSame = if (rawCursorSize > 0L && prevMeta.sizeKnown && prevMeta.sizeBytes > 0L) {
                        rawCursorSize == prevMeta.sizeBytes
                    } else {
                        true
                    }
                    val modSame = if (lastModifiedKnown && prevMeta.lastModifiedKnown && prevMeta.providerLastModified > 0L) {
                        providerLastModified == prevMeta.providerLastModified
                    } else {
                        true
                    }
                    nameSame && sizeSame && modSame
                } else if (existingBackup != null) {
                    rawCursorSize <= 0L || existingBackup.sizeBytes <= 0L || rawCursorSize == existingBackup.sizeBytes
                } else {
                    false
                }

                // Jika dokumen sudah dicadangkan/dalam antrean dan metadata tidak berubah,
                // lewati segera secara O(1) TANPA membuka stream/descriptor dan TANPA mengurangi kuota kandidat baru!
                // Namun saat pemindaian tampilan Koleksi (`includeAlreadyBackedUp = true`), tetap sertakan
                // kandidatnya secara O(1) agar file MicroSD / SAF yang sudah dibackup tidak dianggap hilang ("Hanya Cloud").
                if (isBackedUpOrQueued && isUnchangedFromMetadata) {
                    val knownSize = when {
                        rawCursorSize > 0L -> rawCursorSize
                        prevMeta != null && prevMeta.sizeKnown && prevMeta.sizeBytes > 0L -> prevMeta.sizeBytes
                        existingBackup != null && existingBackup.sizeBytes > 0L -> existingBackup.sizeBytes
                        else -> -1L
                    }
                    val updatedMeta = SafDocumentMetadataEntity(
                        docUri = docUriStr,
                        treeUri = treeUriStr,
                        documentId = childId,
                        parentDocumentId = parentDocumentId,
                        displayName = displayName,
                        mimeType = rawMime ?: prevMeta?.mimeType ?: "application/octet-stream",
                        sizeBytes = knownSize,
                        sizeKnown = knownSize > 0L,
                        providerLastModified = providerLastModified,
                        lastModifiedKnown = lastModifiedKnown,
                        firstObservedAt = prevMeta?.firstObservedAt ?: nowScanMillis,
                        lastSeenAt = nowScanMillis,
                        contentFingerprint = prevMeta?.contentFingerprint ?: "$childId|$knownSize|$providerLastModified"
                    )
                    recordSafMetadataInRamBounded(updatedMeta)
                    if (prevMeta == null || nowScanMillis - prevMeta.lastSeenAt >= 60_000L) {
                        outMetadataUpserts.add(updatedMeta)
                    }
                    skippedCount++
                    metrics.unchangedCount++
                    if (includeAlreadyBackedUp && outList.size < limit) {
                        val descriptor = UniversalFileFormatResolver.resolve(
                            rawFileName = displayName,
                            reportedMimeType = rawMime ?: prevMeta?.mimeType
                        )
                        outList.add(
                            MediaCandidateSummary(
                                uri = docUri,
                                displayName = descriptor.preservedFileName,
                                sizeBytes = if (knownSize > 0L) knownSize else -1L,
                                mimeType = descriptor.resolvedMimeType,
                                dateAddedMillis = if (lastModifiedKnown) providerLastModified else updatedMeta.firstObservedAt,
                                isFromSafFolder = true
                            )
                        )
                    } else if (!includeAlreadyBackedUp && skippedCount <= 10) {
                        recordSkippedFile(docUriStr, displayName, "ALREADY_BACKED_UP")
                    }
                    continue
                }

                if (docUriStr in pendingWriteUris) {
                    skippedCount++
                    recordSkippedFile(docUriStr, displayName, "IS_PENDING_WRITING")
                    continue
                }

                // Resolusi ukuran akurat untuk dokumen baru/berubah tanpa pembacaan parsial 64 KB:
                // 1. Gunakan COLUMN_SIZE dari cursor jika > 0.
                // 2. Gunakan AssetFileDescriptor.length atau ParcelFileDescriptor.statSize jika > 0.
                // 3. Jika masih tidak diketahui, tandai sizeBytes = -1L (sizeKnown = false) untuk dihitung penuh saat upload.
                var resolvedSize = -1L
                var sizeKnown = false
                var explicitlyZeroBytes = false

                if (rawCursorSize > 0L) {
                    resolvedSize = rawCursorSize
                    sizeKnown = true
                } else {
                    val descriptorLength = runCatching {
                        context.contentResolver.openAssetFileDescriptor(docUri, "r")?.use { afd ->
                            val len = afd.length
                            val statLen = afd.parcelFileDescriptor.statSize
                            when {
                                len > 0L -> len
                                statLen > 0L -> statLen
                                len == 0L && statLen == 0L -> 0L
                                else -> -1L
                            }
                        }
                    }.getOrNull() ?: runCatching {
                        context.contentResolver.openFileDescriptor(docUri, "r")?.use { pfd ->
                            val statLen = pfd.statSize
                            if (statLen >= 0L) statLen else -1L
                        }
                    }.getOrNull()

                    if (descriptorLength != null && descriptorLength > 0L) {
                        resolvedSize = descriptorLength
                        sizeKnown = true
                    } else if (hasCursorSize && rawCursorSize == 0L && descriptorLength == 0L) {
                        explicitlyZeroBytes = true
                    } else if (hasCursorSize && rawCursorSize == 0L && descriptorLength == null) {
                        // Cek 1 byte apakah file benar-benar 0 byte atau provider hanya mengembalikan 0 untuk ukuran tidak diketahui
                        val firstByte = runCatching {
                            context.contentResolver.openInputStream(docUri)?.use { it.read() }
                        }.getOrNull()
                        if (firstByte == -1) {
                            explicitlyZeroBytes = true
                        } else if (firstByte != null && firstByte >= 0) {
                            resolvedSize = -1L
                            sizeKnown = false
                            metrics.metadataUnavailableCount++
                        } else {
                            explicitlyZeroBytes = true
                        }
                    } else {
                        resolvedSize = -1L
                        sizeKnown = false
                        metrics.metadataUnavailableCount++
                    }
                }

                if (explicitlyZeroBytes) {
                    skippedCount++
                    recordSkippedFile(docUriStr, displayName, "ZERO_BYTES_OR_WRITING")
                    continue
                }

                if (minModifiedMillis > 0L && lastModifiedKnown && providerLastModified < minModifiedMillis) {
                    skippedCount++
                    metrics.unchangedCount++
                    continue
                }

                if (outList.size >= limit) {
                    metrics.truncated = true
                    metrics.lastExaminedDocId = childId
                    break
                }

                val descriptor = UniversalFileFormatResolver.resolve(
                    rawFileName = displayName,
                    reportedMimeType = rawMime
                )
                val firstSeenMillis = prevMeta?.firstObservedAt ?: nowScanMillis
                val effectiveSize = if (sizeKnown) resolvedSize else -1L
                val metadataEntity = SafDocumentMetadataEntity(
                    docUri = docUriStr,
                    treeUri = treeUriStr,
                    documentId = childId,
                    parentDocumentId = parentDocumentId,
                    displayName = descriptor.preservedFileName,
                    mimeType = descriptor.resolvedMimeType,
                    sizeBytes = effectiveSize,
                    sizeKnown = sizeKnown,
                    providerLastModified = providerLastModified,
                    lastModifiedKnown = lastModifiedKnown,
                    firstObservedAt = firstSeenMillis,
                    lastSeenAt = nowScanMillis,
                    contentFingerprint = prevMeta?.contentFingerprint ?: "$childId|$effectiveSize|$providerLastModified"
                )
                recordSafMetadataInRamBounded(metadataEntity)
                outMetadataUpserts.add(metadataEntity)

                outList.add(
                    MediaCandidateSummary(
                        uri = docUri,
                        displayName = descriptor.preservedFileName,
                        sizeBytes = if (sizeKnown) resolvedSize else -1L,
                        mimeType = descriptor.resolvedMimeType,
                        dateAddedMillis = if (lastModifiedKnown) providerLastModified else firstSeenMillis,
                        isFromSafFolder = true
                    )
                )
                metrics.newCandidatesCount++
            }
        }

        for (subDirId in subdirectories) {
            if (metrics.truncated) break
            skippedCount += traverseSafDirectory(
                treeUri = treeUri,
                treeUriStr = treeUriStr,
                parentDocumentId = subDirId,
                minModifiedMillis = minModifiedMillis,
                limit = limit,
                currentDepth = currentDepth + 1,
                maxDepth = maxDepth,
                skipUris = skipUris,
                uriSummaryMap = uriSummaryMap,
                existingSafIndexMap = existingSafIndexMap,
                visitedDocumentIds = visitedDocumentIds,
                nowScanMillis = nowScanMillis,
                outList = outList,
                outMetadataUpserts = outMetadataUpserts,
                metrics = metrics,
                includeAlreadyBackedUp = includeAlreadyBackedUp
            )
        }
        return skippedCount
    }
}

