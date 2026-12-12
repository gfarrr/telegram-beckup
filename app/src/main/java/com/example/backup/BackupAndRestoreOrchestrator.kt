package com.example.backup

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.res.AssetFileDescriptor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.media.MediaMetadataRetriever
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Size
import androidx.annotation.VisibleForTesting
import androidx.core.content.FileProvider
import com.example.data.db.BackupCategory
import com.example.data.db.BackupDao
import com.example.data.db.BackupItemEntity
import com.example.data.db.BackupPartEntity
import com.example.data.db.CollectionBackupBadgeState
import com.example.data.db.JobStatus
import com.example.data.db.TransferCanonicalStatus
import com.example.data.db.TransferOperationType
import com.example.data.db.canonicalTransferStatus
import com.example.data.db.collectionBadgeState
import com.example.data.db.transferOperationType
import com.example.data.prefs.AppPreferencesRepository
import com.example.data.prefs.UploadSpeedMode
import com.example.logging.ActivityLogger
import com.example.network.NetworkPolicyManager
import com.example.network.PolicyCheckResult
import com.example.network.TelegramApiResult
import com.example.network.TelegramBackupClient
import com.example.security.SecureTokenStore
import com.example.ui.screens.CollectionCoverMemoryCache
import com.example.worker.BackupForegroundService
import com.example.worker.BackupSyncWorker
import com.example.worker.MediaTriggerJobService
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

@androidx.compose.runtime.Immutable
data class ActiveTransferProgress(
    val itemId: String,
    val displayName: String,
    val isRestore: Boolean,
    val currentPart: Int,
    val totalParts: Int,
    val transferredBytes: Long,
    val totalBytes: Long,
    val statusNote: String,
    val speedMode: UploadSpeedMode = UploadSpeedMode.SEDANG,
    val operationType: TransferOperationType = if (isRestore) TransferOperationType.RESTORE else TransferOperationType.UPLOAD,
    val canonicalStatus: TransferCanonicalStatus = if (isRestore) TransferCanonicalStatus.DOWNLOADING else TransferCanonicalStatus.UPLOADING,
    val measuredSpeedBytesPerSec: Long? = null,
    val startedAtMillis: Long = System.currentTimeMillis(),
    val updatedAtMillis: Long = System.currentTimeMillis(),
    val safeErrorMessage: String? = null
) {
    /**
     * Persentase progres akurat dari byte nyata. Mengembalikan null apabila total ukuran
     * tidak diketahui (<= 0) agar UI dan notifikasi tidak pernah menampilkan persentase simulasi.
     */
    val accurateProgressPercent: Int?
        get() = if (totalBytes > 0L) {
            ((transferredBytes.coerceIn(0L, totalBytes) * 100L) / totalBytes).toInt().coerceIn(0, 100)
        } else {
            null
        }
}

/**
 * Pengukur kecepatan transfer aktual (bytes/detik) berbasis selisih byte nyata dan waktu monotonik.
 * Mencegah lonjakan semu (misal 8 MB/dtk pada koneksi 2 MB/dtk) akibat penyalinan awal ke buffer RAM/TCP OS
 * dengan menggabungkan jendela geser (sliding window) dan kecepatan kumulatif bersih sejak awal transfer.
 */
class TransferSpeedTracker(
    private val nanoTimeProvider: () -> Long = { System.nanoTime() }
) {
    private data class ByteSample(val timeNano: Long, val bytes: Long)

    private var startNano: Long = 0L
    private var initialBytes: Long = 0L
    private var lastSampleNano: Long = 0L
    private var lastSampleBytes: Long = 0L
    private var smoothedSpeedBps: Long? = null
    private val windowSamples = ArrayDeque<ByteSample>()

    companion object {
        // Minimal 120ms waktu nyata sebelum menghitung kecepatan agar tidak tertipu penyalinan instan buffer RAM
        private const val MIN_ELAPSED_NANOS = 120_000_000L
        private const val SLIDING_WINDOW_NANOS = 1_800_000_000L
    }

    @Synchronized
    fun onStart(startingBytes: Long) {
        val now = nanoTimeProvider()
        startNano = now
        initialBytes = startingBytes.coerceAtLeast(0L)
        lastSampleNano = now
        lastSampleBytes = initialBytes
        smoothedSpeedBps = null
        windowSamples.clear()
        windowSamples.addLast(ByteSample(now, initialBytes))
    }

    @Synchronized
    fun onBytesTransferred(currentTransferredBytes: Long): Long? {
        val safeBytes = currentTransferredBytes.coerceAtLeast(0L)
        val now = nanoTimeProvider()
        if (startNano == 0L) {
            onStart(0L)
        }
        // Jika stream di-reset dari 0 (misal retry koneksi), reset titik awal pengukuran
        if (safeBytes < lastSampleBytes) {
            startNano = now
            initialBytes = safeBytes
            lastSampleNano = now
            lastSampleBytes = safeBytes
            windowSamples.clear()
            windowSamples.addLast(ByteSample(now, safeBytes))
            return smoothedSpeedBps
        }

        val totalDeltaBytes = safeBytes - initialBytes
        val totalElapsedNanos = (now - startNano).coerceAtLeast(1L)
        if (totalDeltaBytes <= 0L) {
            return smoothedSpeedBps
        }

        // Tunggu hingga minimal 120ms berlalu agar lonjakan pengisian buffer socket OS di milidetik pertama tidak membuat angka palsu
        if (totalElapsedNanos < MIN_ELAPSED_NANOS) {
            lastSampleBytes = safeBytes
            lastSampleNano = now
            return smoothedSpeedBps
        }

        windowSamples.addLast(ByteSample(now, safeBytes))
        while (windowSamples.size > 2 && (now - windowSamples.first().timeNano) > SLIDING_WINDOW_NANOS) {
            windowSamples.removeFirst()
        }

        // Kecepatan rata-rata bersih sejak transfer dimulai (tidak bisa dimanipulasi oleh lonjakan buffer TCP awal)
        val netCumulativeBps = ((totalDeltaBytes.toDouble() * 1_000_000_000.0) / totalElapsedNanos.toDouble())
            .toLong()
            .coerceAtLeast(1L)

        val anchor = windowSamples.firstOrNull()
        val windowDeltaBytes = if (anchor != null) (safeBytes - anchor.bytes).coerceAtLeast(0L) else totalDeltaBytes
        val windowElapsedNanos = if (anchor != null) (now - anchor.timeNano).coerceAtLeast(1L) else totalElapsedNanos

        val rawWindowBps = if (windowDeltaBytes > 0L && windowElapsedNanos >= MIN_ELAPSED_NANOS) {
            ((windowDeltaBytes.toDouble() * 1_000_000_000.0) / windowElapsedNanos.toDouble())
                .toLong()
                .coerceAtLeast(1L)
        } else {
            netCumulativeBps
        }

        // Batasi lonjakan jendela sesaat agar tidak melampaui 1.15x rata-rata kumulatif nyata
        val boundedBps = minOf(rawWindowBps, ((netCumulativeBps * 115L) / 100L).coerceAtLeast(1L))
        val blendedBps = ((boundedBps * 6L + netCumulativeBps * 4L) / 10L).coerceAtLeast(1L)

        val prev = smoothedSpeedBps
        smoothedSpeedBps = if (prev == null) {
            blendedBps
        } else {
            ((prev * 5L + blendedBps * 5L) / 10L).coerceAtLeast(1L)
        }
        lastSampleBytes = safeBytes
        lastSampleNano = now
        return smoothedSpeedBps
    }

    @Synchronized
    fun currentSpeed(): Long? = smoothedSpeedBps
}

data class PreparedCollectionMedia(
    val item: BackupItemEntity,
    val uri: Uri,
    val mimeType: String,
    val localCacheFile: File?,
    val isStreamedFromTelegram: Boolean
)

/**
 * Status progres streaming progresif untuk pemutaran langsung Vidio (buffer >= 10 dtk)
 * dan Musik (buffer >= 5 dtk) beserta bayangan abu-abu progres unduhan (bufferedFraction)
 * dan dukungan permintaan menit (seek target).
 */
data class ProgressiveStreamState(
    val itemId: String,
    val bufferedBytes: Long,
    val totalBytes: Long,
    val bufferedFraction: Float,
    val bufferedDurationSeconds: Int,
    val requiredBufferSeconds: Int,
    val isPlaybackReady: Boolean,
    val isBuffering: Boolean,
    val streamFile: File?,
    val streamUri: Uri?,
    val isCompleted: Boolean,
    val requestedSeekFraction: Float? = null,
    val snapshotFraction: Float = if (isCompleted) 1f else 0f,
    val snapshotVersion: Int = 0
)

data class AudioTrackMetadata(
    val title: String?,
    val artist: String?,
    val album: String?,
    val durationMs: Long?,
    val coverFile: File?,
    val lyrics: String? = null
)

enum class DeleteCollectionMode {
    /**
     * Menghapus file sepenuhnya dari Koleksi, database lokal, file perangkat (jika ada),
     * serta berupaya menghapus pesan cadangan di Telegram.
     */
    DELETE_FROM_COLLECTION_AND_DEVICE,

    /**
     * Menghapus file asli di penyimpanan perangkat saja untuk menghemat ruang,
     * namun tetap mempertahankan item cadangan beserta sampul (cover thumbnail) di halaman Koleksi.
     */
    DELETE_LOCAL_ONLY_KEEP_COVER
}

data class DeleteCollectionResult(
    val deletedFromCollection: Boolean,
    val localFileDeleted: Boolean,
    val telegramMessagesDeleted: Int,
    val coverPreserved: Boolean,
    val summaryMessage: String
)

data class BatchDeleteCollectionResult(
    val totalRequested: Int,
    val processedCount: Int,
    val deletedFromCollectionCount: Int,
    val localOnlyDeletedCount: Int,
    val localFilesRemovedCount: Int,
    val telegramMessagesDeletedCount: Int,
    val skippedCount: Int,
    val affectedIds: Set<String>,
    val summaryMessage: String
)

sealed class EnqueueOutcome {
    data class Enqueued(val item: BackupItemEntity) : EnqueueOutcome()
    data class DuplicateDetected(
        val existingItem: BackupItemEntity,
        val candidateUri: Uri,
        val candidateName: String,
        val candidateSize: Long,
        val candidateSha256: String
    ) : EnqueueOutcome()
    data class Rejected(val reason: String) : EnqueueOutcome()
}

data class PacingEvent(
    val mode: UploadSpeedMode,
    val delayMs: Long,
    val stage: String // "INTER_CHUNK", "INTER_ITEM", "RATE_LIMIT_429"
)

/**
 * Mengelola metadata file, deduplikasi SHA-256 + ukuran, antrean persisten (urutan file terlama lebih dulu),
 * eksekusi upload per bagian ukuran asli tanpa konversi, kontrol kecepatan upload (Lambat/Sedang/Cepat),
 * penjedaan langsung saat Auto Backup dimatikan, pratinjau langsung, penyimpanan sampul (cover) permanen,
 * pengunduhan pratinjau otomatis sebelum diketuk, serta penghapusan file.
 */
class BackupAndRestoreOrchestrator(
    private val context: Context,
    private val dao: BackupDao,
    private val tokenStore: SecureTokenStore,
    private val preferences: AppPreferencesRepository,
    private val networkPolicyManager: NetworkPolicyManager,
    private val backupClient: TelegramBackupClient,
    private val logger: ActivityLogger,
    private val delayProvider: suspend (Long) -> Unit = { ms -> if (ms > 0) delay(ms) }
) {
    private val scopeExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        android.util.Log.w("BackupOrchestrator", "Background coroutine error handled safely", throwable)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + scopeExceptionHandler)
    private val queueMutex = Mutex()
    private val enqueueMutex = Mutex()
    private val activeItemJobs = ConcurrentHashMap<String, Job>()
    private val activeDownloadJobs = ConcurrentHashMap<String, Job>()
    private val activeDownloadItemIds = ConcurrentHashMap.newKeySet<String>()
    private val liveActiveTransfers = ConcurrentHashMap<String, ActiveTransferProgress>()
    private val lastProgressEmitMillis = ConcurrentHashMap<String, Long>()
    private val slotWakeupChannel = Channel<Unit>(Channel.CONFLATED)
    private val autoCoverDownloadSemaphore = Semaphore(permits = 1)
    private val inFlightCoverDownloads = ConcurrentHashMap<String, Deferred<File?>>()
    private val inFlightPreviewPreparations = ConcurrentHashMap<String, Deferred<Result<PreparedCollectionMedia>>>()
    private val activeUserPreviewCount = AtomicInteger(0)
    private val _isUserPreviewDownloadingFlow = MutableStateFlow(false)
    private val requestedPreviewSeekFractions = ConcurrentHashMap<String, Float>()
    private val previewSeekRequestSeq = ConcurrentHashMap<String, Long>()
    private val activeProgressiveSessions = ConcurrentHashMap<String, ProgressiveMediaSession>()
    private val lastProgressiveUiEmitMillis = ConcurrentHashMap<String, Long>()
    private val _progressiveStreamMap = MutableStateFlow<Map<String, ProgressiveStreamState>>(emptyMap())
    val progressiveStreamMapFlow: StateFlow<Map<String, ProgressiveStreamState>> = _progressiveStreamMap.asStateFlow()

    @VisibleForTesting
    internal var externalVolumeNamesProvider: (() -> Set<String>)? = null

    private data class ResolvedLocalMediaSource(
        val uri: Uri,
        val localFile: File? = null,
        val resolvedFromFallback: Boolean = false
    )

    fun getProgressiveMediaSession(itemId: String): ProgressiveMediaSession? = activeProgressiveSessions[itemId]

    private fun syncUserPreviewYieldState(countNow: Int) {
        val active = countNow > 0
        backupClient.backgroundUploadYieldActive = active
        _isUserPreviewDownloadingFlow.value = active
        if (!active) {
            slotWakeupChannel.trySend(Unit)
        }
    }

    private suspend fun waitWhileBackgroundUploadShouldYield(isManualTrigger: Boolean) {
        if (isManualTrigger) return
        while (activeUserPreviewCount.get() > 0 || backupClient.backgroundUploadYieldActive) {
            kotlin.coroutines.coroutineContext.ensureActive()
            _isUserPreviewDownloadingFlow.first { !it && !backupClient.backgroundUploadYieldActive }
        }
    }
    private val activeUploadSlotCounter = AtomicInteger(0)
    private val maxConcurrentObservedAtomic = AtomicInteger(0)
    private val globalRateLimitUntilMillis = AtomicLong(0L)
    @Volatile
    private var queueRerunRequested = false
    @Volatile
    private var manualUpgradeRequested = false
    private var scheduledRetryWakeupJob: Job? = null
    private val diagnosticHistoryLock = Any()
    val recordedPacingHistory = CopyOnWriteArrayList<PacingEvent>()
    val concurrencySlotHistory = CopyOnWriteArrayList<Int>()
    val recordedStatusTransitions = CopyOnWriteArrayList<Pair<String, String>>()
    var onBackupItemCompleted: (suspend (BackupItemEntity) -> Unit)? = null

    val maxObservedConcurrentUploads: Int
        get() = maxConcurrentObservedAtomic.get()

    fun hasActiveTransfersOrDownloads(): Boolean {
        activeItemJobs.entries.removeIf { !it.value.isActive }
        activeDownloadJobs.entries.removeIf { !it.value.isActive }
        return activeItemJobs.isNotEmpty() ||
            activeDownloadJobs.isNotEmpty() ||
            activeDownloadItemIds.isNotEmpty() ||
            liveActiveTransfers.isNotEmpty()
    }

    suspend fun hasEligibleTransferWork(isManualTrigger: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        if (hasActiveTransfersOrDownloads()) return@withContext true
        val pendingItems = dao.getPendingItemsForWorker()
        if (pendingItems.isEmpty()) return@withContext false
        val settings = preferences.getSnapshot()
        if (!isManualTrigger && !settings.autoBackupEnabled) return@withContext false
        if (!isManualTrigger && !canAttemptAutoDispatchOrSelfHeal()) return@withContext false
        val now = System.currentTimeMillis()
        pendingItems.any { item ->
            when (item.status) {
                JobStatus.PAUSED.name,
                JobStatus.CANCELED.name,
                JobStatus.COMPLETED.name,
                JobStatus.RESTORED.name,
                JobStatus.FAILED_PERMANENT.name -> false
                JobStatus.RETRY_WAIT.name -> isManualTrigger || item.nextRetryAt == null || item.nextRetryAt <= now
                JobStatus.WAITING_NETWORK.name -> {
                    networkPolicyManager.evaluateUploadAllowed(
                        settings = settings,
                        fileSizeBytes = item.sizeBytes,
                        isManualTrigger = isManualTrigger
                    ) is PolicyCheckResult.Allowed
                }
                else -> true
            }
        }
    }

    fun currentActiveCoroutinesCount(): Int {
        activeItemJobs.entries.removeIf { !it.value.isActive }
        activeDownloadJobs.entries.removeIf { !it.value.isActive }
        val previewCount = inFlightPreviewPreparations.count { it.value.isActive }
        val coverCount = inFlightCoverDownloads.count { it.value.isActive }
        val retryCount = if (scheduledRetryWakeupJob?.isActive == true) 1 else 0
        val coordinatorCount = if (queueMutex.isLocked) 1 else 0
        return activeItemJobs.size + activeDownloadJobs.size + previewCount + coverCount + retryCount + coordinatorCount
    }

    /**
     * Dipanggil saat sistem Android mengirimkan sinyal tekanan memori (onTrimMemory / onLowMemory).
     * Membatalkan unduhan cover latar belakang yang tidak esensial dan membersihkan riwayat diagnostik transien di RAM
     * tanpa merusak upload utama yang sedang berjalan.
     */
    fun onTrimMemory(level: Int) {
        IntegrityChecker.onTrimMemorySignal(level)
        synchronized(diagnosticHistoryLock) {
            while (recordedPacingHistory.size > 60) {
                recordedPacingHistory.removeAt(0)
            }
            while (concurrencySlotHistory.size > 60) {
                concurrencySlotHistory.removeAt(0)
            }
            while (recordedStatusTransitions.size > 100) {
                recordedStatusTransitions.removeAt(0)
            }
        }
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
        ) {
            val coverIds = inFlightCoverDownloads.keys.toList()
            for (cid in coverIds) {
                inFlightCoverDownloads.remove(cid)?.cancel()
            }
            if (activeUserPreviewCount.get() == 0) {
                runCatching {
                    File(context.cacheDir, "collection_preview").listFiles()?.forEach { dir ->
                        dir.listFiles()?.forEach { f ->
                            if (f.name.startsWith("stream_tmp_") || f.name.contains(".tmp_")) {
                                f.delete()
                            }
                        }
                    }
                }
            }
        }
        notifyConcurrencyOrSpeedConfigChanged()
        com.example.worker.SystemDiagnosticTracker.recordMemorySnapshot(
            context = context,
            componentName = "BackupOrchestrator",
            stage = "ON_TRIM_MEMORY_LEVEL_$level"
        )
    }

    fun resetConcurrencyMetrics() {
        maxConcurrentObservedAtomic.set(activeUploadSlotCounter.get())
        synchronized(diagnosticHistoryLock) {
            concurrencySlotHistory.clear()
            recordedStatusTransitions.clear()
        }
    }

    private val _activeTransfersMapFlow = MutableStateFlow<Map<String, ActiveTransferProgress>>(emptyMap())
    val activeTransfersMapFlow: StateFlow<Map<String, ActiveTransferProgress>> = _activeTransfersMapFlow.asStateFlow()

    private val _activeTransferFlow = MutableStateFlow<ActiveTransferProgress?>(null)
    val activeTransferFlow: StateFlow<ActiveTransferProgress?> = _activeTransferFlow.asStateFlow()

    private fun recordStatusTransition(itemId: String, statusName: String) {
        synchronized(diagnosticHistoryLock) {
            recordedStatusTransitions.add(itemId to statusName)
            while (recordedStatusTransitions.size > 250) {
                recordedStatusTransitions.removeAt(0)
            }
        }
    }

    private fun publishActiveTransfer(progress: ActiveTransferProgress, force: Boolean = false) {
        val prev = liveActiveTransfers.put(progress.itemId, progress)
        val now = System.currentTimeMillis()
        val lastEmit = lastProgressEmitMillis[progress.itemId] ?: 0L
        val isStageOrPartChange = prev == null ||
            prev.canonicalStatus != progress.canonicalStatus ||
            prev.operationType != progress.operationType ||
            prev.currentPart != progress.currentPart ||
            (progress.totalBytes > 0L && progress.transferredBytes >= progress.totalBytes && prev.transferredBytes < progress.totalBytes)
        if (force || isStageOrPartChange || (now - lastEmit) >= 250L) {
            lastProgressEmitMillis[progress.itemId] = now
            syncActiveTransferFlows()
        }
    }

    private fun emitTransferProgress(
        item: BackupItemEntity,
        currentPart: Int,
        totalParts: Int,
        transferredBytes: Long,
        statusNote: String,
        operationType: TransferOperationType,
        canonicalStatus: TransferCanonicalStatus,
        startedAtMillis: Long,
        speedMode: UploadSpeedMode = UploadSpeedMode.SEDANG,
        measuredSpeedBytesPerSec: Long? = null,
        isRestore: Boolean = operationType == TransferOperationType.RESTORE,
        force: Boolean = false
    ) {
        publishActiveTransfer(
            ActiveTransferProgress(
                itemId = item.id,
                displayName = item.displayName,
                isRestore = isRestore,
                currentPart = currentPart,
                totalParts = totalParts,
                transferredBytes = transferredBytes,
                totalBytes = item.sizeBytes.coerceAtLeast(1L),
                statusNote = statusNote,
                speedMode = speedMode,
                operationType = operationType,
                canonicalStatus = canonicalStatus,
                measuredSpeedBytesPerSec = measuredSpeedBytesPerSec,
                startedAtMillis = startedAtMillis,
                updatedAtMillis = System.currentTimeMillis()
            ),
            force = force
        )
    }

    fun clearActiveTransfer(itemId: String) {
        liveActiveTransfers.remove(itemId)
        lastProgressEmitMillis.remove(itemId)
        syncActiveTransferFlows()
    }

    private fun syncActiveTransferFlows() {
        val snapshot = LinkedHashMap<String, ActiveTransferProgress>()
        liveActiveTransfers.entries
            .sortedBy { it.value.startedAtMillis }
            .forEach { (k, v) -> snapshot[k] = v }
        _activeTransfersMapFlow.value = snapshot
        _activeTransferFlow.value = snapshot.values.firstOrNull()
    }

    private fun publishProgressiveStreamState(state: ProgressiveStreamState) {
        val updated = LinkedHashMap(_progressiveStreamMap.value)
        updated[state.itemId] = state
        _progressiveStreamMap.value = updated
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun registerPreviewSeekMap(itemId: String, seekMap: androidx.media3.extractor.SeekMap) {
        val session = activeProgressiveSessions[itemId] ?: return
        session.updateSeekMap(seekMap)
        val existing = _progressiveStreamMap.value[itemId] ?: return
        if (!existing.isCompleted) {
            val calibratedFraction = session.calibratedBufferedFraction()
            publishProgressiveStreamState(
                existing.copy(
                    bufferedFraction = calibratedFraction,
                    snapshotFraction = calibratedFraction
                )
            )
        }
    }

    fun isSeekTargetBufferedOnDisk(itemId: String, targetFraction: Float): Boolean {
        val clamped = targetFraction.coerceIn(0f, 1f)
        val existing = _progressiveStreamMap.value[itemId]
        if (existing?.isCompleted == true) return true
        val session = activeProgressiveSessions[itemId]
        if (session != null) {
            return session.isTimeFractionBuffered(clamped)
        }
        return existing != null && clamped <= existing.bufferedFraction
    }

    fun requestPreviewSeekTarget(itemId: String, targetFraction: Float) {
        val clamped = targetFraction.coerceIn(0f, 1f)
        requestedPreviewSeekFractions[itemId] = clamped
        previewSeekRequestSeq[itemId] = (previewSeekRequestSeq[itemId] ?: 0L) + 1L
        val session = activeProgressiveSessions[itemId]
        val existing = _progressiveStreamMap.value[itemId] ?: return
        if (existing.isCompleted || session?.assembledFinalFile != null) {
            publishProgressiveStreamState(
                existing.copy(
                    requestedSeekFraction = clamped,
                    isBuffering = false
                )
            )
            return
        }
        val targetOffset = session?.targetByteOffsetForFraction(clamped) ?: run {
            val total = existing.totalBytes
            if (total > 0L) (total.toDouble() * clamped.toDouble()).toLong() else 0L
        }
        val targetSlot = session?.findSlotForOffset(targetOffset)
        val isTargetBuffered = if (session != null) {
            session.isOffsetBuffered(targetOffset)
        } else {
            clamped <= existing.bufferedFraction + 0.005f
        }
        if (targetSlot != null && !targetSlot.isCompleted) {
            session.requestSeekHint(targetOffset)
        }
        publishProgressiveStreamState(
            existing.copy(
                requestedSeekFraction = clamped,
                isBuffering = !isTargetBuffered
            )
        )
    }

    fun clearPreviewSeekTarget(itemId: String) {
        requestedPreviewSeekFractions.remove(itemId)
        val existing = _progressiveStreamMap.value[itemId] ?: return
        publishProgressiveStreamState(
            existing.copy(
                requestedSeekFraction = null,
                isBuffering = if (existing.isCompleted) false else !existing.isPlaybackReady
            )
        )
    }

    /**
     * Membatalkan proses unduhan/streaming pratinjau untuk satu item media secara langsung
     * ketika pengguna berhenti menonton vidio atau mendengarkan musik.
     */
    fun cancelPreviewPreparation(itemId: String) {
        if (itemId.isBlank()) return
        requestedPreviewSeekFractions.remove(itemId)
        previewSeekRequestSeq.remove(itemId)
        lastProgressiveUiEmitMillis.remove(itemId)
        activeProgressiveSessions.remove(itemId)?.cancel()
        inFlightPreviewPreparations.remove(itemId)?.cancel(
            CancellationException("Unduhan pratinjau dihentikan karena pemutaran ditutup pengguna")
        )
        clearActiveTransfer(itemId)
        val existingStream = _progressiveStreamMap.value[itemId]
        if (existingStream != null) {
            val updated = LinkedHashMap(_progressiveStreamMap.value)
            updated.remove(itemId)
            _progressiveStreamMap.value = updated
        }
        val previewDir = File(context.cacheDir, "collection_preview/$itemId")
        runCatching {
            previewDir.listFiles()?.forEach { f ->
                if (f.name.startsWith("stream_buffer_") ||
                    f.name.startsWith("stream_snap_") ||
                    f.name.startsWith("stream_tmp_") ||
                    f.name.contains(".tmp_") ||
                    f.name.contains(".local_tmp_")
                ) {
                    f.delete()
                }
            }
        }
    }

    /**
     * Membatalkan seluruh unduhan/streaming pratinjau interaktif yang masih berjalan.
     */
    fun cancelAllUserPreviewPreparations() {
        val activeIds = (inFlightPreviewPreparations.keys + activeProgressiveSessions.keys).distinct()
        for (id in activeIds) {
            cancelPreviewPreparation(id)
        }
    }

    /**
     * Membatalkan seluruh unduhan/streaming pratinjau kecuali item musik yang sedang aktif diputar di latar belakang.
     */
    fun cancelAllUserPreviewPreparationsExcept(protectedItemId: String?) {
        val activeIds = (inFlightPreviewPreparations.keys + activeProgressiveSessions.keys).distinct()
        for (id in activeIds) {
            if (id != protectedItemId) {
                cancelPreviewPreparation(id)
            }
        }
    }

    fun getRequestedPreviewSeekFraction(itemId: String): Float? = requestedPreviewSeekFractions[itemId]

    /**
     * Memberi sinyal ke koordinator antrean bahwa pengaturan jumlah upload bersamaan (1..5)
     * atau mode kecepatan telah diubah saat antrean sedang berjalan, tanpa menghentikan
     * pekerjaan upload yang sedang berlangsung.
     */
    fun notifyConcurrencyOrSpeedConfigChanged() {
        slotWakeupChannel.trySend(Unit)
        if (queueMutex.isLocked || activeItemJobs.isNotEmpty()) {
            queueRerunRequested = true
        }
    }

    @Volatile
    private var lastNotificationDbScanAtMs: Long = 0L

    @Volatile
    private var lastNotificationActiveCount: Int = -1

    @Volatile
    private var lastSlotMemorySnapshotAtMs: Long = 0L

    suspend fun refreshAndroidTransferProgressNotification(forceUpdate: Boolean = false) = withContext(Dispatchers.IO) {
        runCatching {
            val activeMap = _activeTransfersMapFlow.value
            val activeCount = activeMap.size
            val now = System.currentTimeMillis()
            val isRobolectric = Build.FINGERPRINT.equals("robolectric", ignoreCase = true)
            if (!forceUpdate &&
                !isRobolectric &&
                activeCount > 0 &&
                activeCount == lastNotificationActiveCount &&
                (now - lastNotificationDbScanAtMs) in 0L until 900L
            ) {
                return@runCatching
            }
            lastNotificationDbScanAtMs = now
            lastNotificationActiveCount = activeCount

            val pendingItems = dao.getPendingItemsForWorker()
            val waitingItems = pendingItems.filter {
                it.id !in activeMap.keys && it.canonicalTransferStatus == TransferCanonicalStatus.WAITING
            }
            val waitingCount = waitingItems.size
            if (activeCount == 0 && (waitingCount == 0 || !BackupForegroundService.isServiceCurrentlyForeground)) {
                if (!hasActiveTransfersOrDownloads() && !BackupForegroundService.isServiceCurrentlyForeground) {
                    val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
                    nm?.cancel(BackupForegroundService.NOTIFICATION_ID)
                }
                if (!forceUpdate || activeCount == 0) {
                    return@runCatching
                }
            }

            val completedCount = dao.countCompletedSince(0L)

            // Hitung total progres byte jika semua item aktif & menunggu memiliki ukuran yang diketahui (> 0)
            val activeList = activeMap.values.toList()
            val allRelevantSizesKnown = activeList.all { it.totalBytes > 0L } &&
                waitingItems.all { it.sizeBytes > 0L }
            val activeTransferredSum = activeList.sumOf { it.transferredBytes.coerceAtLeast(0L) }
            val activeTotalSum = activeList.sumOf { it.totalBytes.coerceAtLeast(0L) }
            val waitingTotalSum = waitingItems.sumOf { it.sizeBytes.coerceAtLeast(0L) }

            val combinedTotalBytes = activeTotalSum + waitingTotalSum
            val combinedProcessedBytes = activeTransferredSum
            val overallPercent: Int? = if (allRelevantSizesKnown && combinedTotalBytes > 0L) {
                ((combinedProcessedBytes.coerceIn(0L, combinedTotalBytes) * 100L) / combinedTotalBytes)
                    .toInt()
                    .coerceIn(0, 100)
            } else {
                null
            }

            val measuredSpeedSum = activeList.mapNotNull { it.measuredSpeedBytesPerSec }.takeIf { it.isNotEmpty() }?.sum()
            val speedSummary = formatSpeedBytesPerSec(measuredSpeedSum)
            val contentSummary = when {
                activeList.size == 1 -> {
                    val single = activeList.first()
                    val pctLabel = single.accurateProgressPercent?.let { " ($it%)" } ?: ""
                    val spdLabel = formatSpeedBytesPerSec(single.measuredSpeedBytesPerSec)?.let { " $it" } ?: ""
                    "${single.canonicalStatus.displayLabel}: ${single.displayName}$pctLabel$spdLabel"
                }
                activeList.size > 1 -> {
                    val spdLabel = speedSummary?.let { " $it" } ?: ""
                    "Memproses ${activeList.size} file bersamaan$spdLabel"
                }
                waitingCount > 0 -> "Menunggu di antrean: $waitingCount file"
                else -> "Memindai dan menyiapkan antrean transfer..."
            }
            val remainingCount = activeCount + waitingCount

            val resolvedIconMode = when {
                activeList.any { it.isRestore || it.operationType == TransferOperationType.DOWNLOAD || it.canonicalStatus == TransferCanonicalStatus.DOWNLOADING } ->
                    com.example.worker.NotificationIconMode.DOWNLOADING_ANIMATED_DOWN
                activeList.isNotEmpty() ->
                    com.example.worker.NotificationIconMode.UPLOADING_ANIMATED_UP
                else ->
                    com.example.worker.NotificationIconMode.STANDBY_SCAN_BOX
            }

            val notificationTitle = if (activeCount > 0) {
                "Transfer Telegram Berjalan ($activeCount aktif)"
            } else {
                "Menyiapkan Antrean Backup ($waitingCount menunggu)"
            }

            BackupForegroundService.updateProgressNotification(
                context = context,
                title = notificationTitle,
                content = contentSummary,
                completedFilesCount = completedCount,
                remainingFilesCount = remainingCount,
                overallProgressPercent = overallPercent,
                forceUpdate = forceUpdate,
                iconMode = resolvedIconMode
            )
        }
    }

    fun isQueueProcessingActive(): Boolean {
        activeItemJobs.entries.removeIf { !it.value.isActive }
        return queueMutex.isLocked || activeItemJobs.isNotEmpty()
    }

    fun isBackupBotReadyForAutoDispatch(): Boolean {
        return tokenStore.getBackupBotConfig()?.isReadyForDispatch == true
    }

    fun canAttemptAutoDispatchOrSelfHeal(): Boolean {
        val cfg = tokenStore.getBackupBotConfig() ?: return false
        if (cfg.token.isBlank() || cfg.verifiedChatId == 0L) return false
        return cfg.isReadyForDispatch || cfg.verifiedAt > 0L
    }

    suspend fun hasRunnablePendingItems(isManualTrigger: Boolean = false): Boolean {
        val pendingItems = dao.getPendingItemsForWorker()
        if (pendingItems.isEmpty()) return false
        val botConfig = tokenStore.getBackupBotConfig() ?: return isManualTrigger
        val snapshotSettings = preferences.getSnapshot()
        val now = System.currentTimeMillis()
        return pendingItems.any { candidate ->
            if (candidate.status == JobStatus.PAUSED.name) return@any false
            if (!isManualTrigger &&
                candidate.status == JobStatus.RETRY_WAIT.name &&
                candidate.nextRetryAt != null &&
                candidate.nextRetryAt > now
            ) {
                return@any false
            }
            if (!isManualTrigger &&
                (candidate.status == JobStatus.FAILED_RETRYABLE.name || candidate.status == JobStatus.FAILED.name)
            ) {
                val maxRetries = snapshotSettings.uploadSpeedMode.maxRetryAttempts
                val sameBotAndTarget = candidate.botId == botConfig.effectiveBotId &&
                    candidate.targetChatId == botConfig.verifiedChatId
                if (sameBotAndTarget && candidate.retryCount >= maxRetries) {
                    return@any false
                }
            }
            if (!isManualTrigger && candidate.status == JobStatus.WAITING_NETWORK.name) {
                val policy = networkPolicyManager.evaluateUploadAllowed(
                    snapshotSettings,
                    candidate.sizeBytes,
                    isManualTrigger = false
                )
                if (policy !is PolicyCheckResult.Allowed) {
                    return@any false
                }
            }
            true
        }
    }

    fun resolveCategory(mimeType: String, fileName: String): BackupCategory {
        return UniversalFileFormatResolver.resolve(
            rawFileName = fileName,
            reportedMimeType = mimeType
        ).backupCategory
    }

    /**
     * Membaca timestamp asli file dari perangkat (DATE_ADDED / DATE_MODIFIED / LAST_MODIFIED / File.lastModified)
     * agar pengurutan antrean selalu mendahulukan file yang lebih lama (oldest-first).
     */
    fun resolveSourceTimestampMillis(uri: Uri): Long? {
        return runCatching {
            if (uri.scheme == "file") {
                val f = uri.path?.let { File(it) }
                if (f != null && f.exists() && f.lastModified() > 0L) {
                    return@runCatching f.lastModified()
                }
            }
            var resolvedMillis: Long? = null
            val desiredProjection = mutableListOf(
                MediaStore.MediaColumns.DATE_ADDED,
                MediaStore.MediaColumns.DATE_MODIFIED,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
            ).apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    add(MediaStore.MediaColumns.DATE_TAKEN)
                }
            }.toTypedArray()

            val cursor = runCatching {
                context.contentResolver.query(uri, desiredProjection, null, null, null)
            }.getOrNull() ?: runCatching {
                context.contentResolver.query(uri, null, null, null, null)
            }.getOrNull()

            cursor?.use { c ->
                if (c.moveToFirst()) {
                    val dateAddedIdx = c.getColumnIndex(MediaStore.MediaColumns.DATE_ADDED)
                    val dateTakenIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        c.getColumnIndex(MediaStore.MediaColumns.DATE_TAKEN)
                    } else -1
                    val dateModIdx = c.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                    val docLastModIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)

                    if (dateAddedIdx >= 0 && !c.isNull(dateAddedIdx)) {
                        val v = c.getLong(dateAddedIdx)
                        if (v > 0L) {
                            resolvedMillis = if (v < 100_000_000_000L) v * 1000L else v
                        }
                    }
                    if (resolvedMillis == null && dateTakenIdx >= 0 && !c.isNull(dateTakenIdx)) {
                        val v = c.getLong(dateTakenIdx)
                        if (v > 0L) {
                            resolvedMillis = if (v < 100_000_000_000L) v * 1000L else v
                        }
                    }
                    if (resolvedMillis == null && dateModIdx >= 0 && !c.isNull(dateModIdx)) {
                        val v = c.getLong(dateModIdx)
                        if (v > 0L) {
                            resolvedMillis = if (v < 100_000_000_000L) v * 1000L else v
                        }
                    }
                    if (resolvedMillis == null && docLastModIdx >= 0 && !c.isNull(docLastModIdx)) {
                        val v = c.getLong(docLastModIdx)
                        if (v > 0L) {
                            resolvedMillis = if (v < 100_000_000_000L) v * 1000L else v
                        }
                    }
                }
            }
            resolvedMillis
        }.getOrNull()
    }

    suspend fun inspectAndEnqueueUri(
        uri: Uri,
        allowDuplicateOverride: Boolean = false,
        triggerQueueImmediately: Boolean = true,
        preferredCreatedAtMillis: Long? = null,
        isAutoBackgroundScan: Boolean = false
    ): EnqueueOutcome = withContext(Dispatchers.IO) {
        com.example.worker.SystemDiagnosticTracker.traceSuspendOperation(
            context = context,
            operationName = "UploadPreparation:inspectAndEnqueueUri",
            componentName = "BackupOrchestrator",
            warnThresholdMs = 600L
        ) {
        try {
            val uriStr = uri.toString()

            // 1. Pemeriksaan cepat di luar mutex (tanpa membaca seluruh isi file jika URI sudah terdaftar)
            if (!allowDuplicateOverride) {
                val quickExisting = dao.getItemsBySourceUri(uriStr)
                if (quickExisting.isNotEmpty()) {
                    val completedForUri = quickExisting.firstOrNull {
                        it.status == JobStatus.COMPLETED.name ||
                            it.status == JobStatus.RESTORED.name ||
                            it.status == JobStatus.RESTORING.name
                    }
                    if (completedForUri != null) {
                        return@withContext EnqueueOutcome.DuplicateDetected(
                            existingItem = completedForUri,
                            candidateUri = uri,
                            candidateName = completedForUri.displayName,
                            candidateSize = completedForUri.sizeBytes,
                            candidateSha256 = completedForUri.sha256
                        )
                    }
                    if (isAutoBackgroundScan) {
                        val activeOrQueued = quickExisting.firstOrNull {
                            it.status in setOf(
                                JobStatus.WAITING.name,
                                JobStatus.QUEUED.name,
                                JobStatus.DISCOVERED.name,
                                JobStatus.UPLOADING.name,
                                JobStatus.DOWNLOADING.name,
                                JobStatus.ASSEMBLING.name,
                                JobStatus.VERIFYING.name,
                                JobStatus.PARTIAL.name,
                                JobStatus.PAUSED.name,
                                JobStatus.WAITING_NETWORK.name,
                                JobStatus.RETRY_WAIT.name,
                                JobStatus.FAILED_RETRYABLE.name,
                                JobStatus.FAILED.name
                            )
                        }
                        if (activeOrQueued != null) {
                            return@withContext EnqueueOutcome.Enqueued(activeOrQueued)
                        }
                        val terminal = quickExisting.firstOrNull {
                            it.status == JobStatus.CANCELED.name || it.status == JobStatus.FAILED_PERMANENT.name
                        }
                        if (terminal != null) {
                            return@withContext EnqueueOutcome.Rejected(
                                "Dilewati pemindaian otomatis karena berstatus ${terminal.status}"
                            )
                        }
                    }
                }
            }

            // Try taking persistable read permission if offered via SAF
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }

            var displayName: String? = null
            var reportedSize = -1L
            var cursorReportedZero = false
            var isPendingInMediaStore = false

            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val pendingCol = cursor.getColumnIndex(MediaStore.MediaColumns.IS_PENDING)
                        if (pendingCol >= 0 && !cursor.isNull(pendingCol) && cursor.getInt(pendingCol) == 1) {
                            isPendingInMediaStore = true
                        }
                    }
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        .takeIf { it >= 0 } ?: cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                        .takeIf { it >= 0 } ?: cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                        displayName = cursor.getString(nameIdx)
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        val rawSize = cursor.getLong(sizeIdx)
                        reportedSize = rawSize
                        if (rawSize == 0L) {
                            cursorReportedZero = true
                        }
                    }
                }
            }

            if (isPendingInMediaStore) {
                return@withContext EnqueueOutcome.Rejected(
                    "File masih dalam proses penulisan sistem (IS_PENDING)."
                )
            }

            if (displayName.isNullOrBlank()) {
                val lastSeg = uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':')
                displayName = if (!lastSeg.isNullOrBlank()) lastSeg else "file_${System.currentTimeMillis()}"
            }

            val rawMime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
            val descriptor = UniversalFileFormatResolver.resolve(
                rawFileName = displayName,
                reportedMimeType = rawMime
            )

            if (isAutoBackgroundScan &&
                MediaDetectionAndScanner.isThumbnailOrCameraArtifact(descriptor.preservedFileName, uri.path)
            ) {
                return@withContext EnqueueOutcome.Rejected(
                    "Dilewati karena merupakan thumbnail kamera atau file sementara resolusi rendah."
                )
            }

            // 2. Urutan pemeriksaan ukuran file yang akurat (Tahap 3 — Section F7):
            // (a) COLUMN_SIZE / OpenableColumns.SIZE dari cursor jika valid (> 0)
            // (b) AssetFileDescriptor.length jika tersedia dan valid (> 0)
            // (c) ParcelFileDescriptor.statSize jika tersedia dan valid (> 0)
            // (d) File.length() untuk skema file://
            // (e) Hanya jika seluruh metadata provider menghasilkan UNKNOWN (< 0, bukan 0 byte kosong),
            //     hitung ukuran penuh sebenarnya + SHA-256 secara streaming pada tahap persiapan upload ini.
            var descriptorReportedZero = false
            val metadataResolvedSize: Long = if (reportedSize > 0L) {
                reportedSize
            } else {
                val afdLength = runCatching {
                    context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length }
                }.getOrNull()
                if (afdLength == 0L) descriptorReportedZero = true
                val pfdLength = if (afdLength != null && afdLength > 0L) {
                    afdLength
                } else {
                    runCatching {
                        context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize }
                    }.getOrNull()?.also { if (it == 0L) descriptorReportedZero = true }
                }
                val fileLength = if (pfdLength != null && pfdLength > 0L) {
                    pfdLength
                } else {
                    runCatching {
                        if (uri.scheme == "file") uri.path?.let { File(it).length() } else null
                    }.getOrNull()?.also { if (it == 0L) descriptorReportedZero = true }
                }
                fileLength?.takeIf { it > 0L } ?: if (cursorReportedZero || descriptorReportedZero) 0L else -1L
            }

            val maxEagerHashBytes = if (isAutoBackgroundScan) {
                2L * 1024L * 1024L
            } else {
                4L * 1024L * 1024L
            }

            var resolvedSha256 = ""
            val finalSize: Long = when {
                metadataResolvedSize > 0L -> {
                    if (metadataResolvedSize in 1L..maxEagerHashBytes) {
                        val streamedPair = runCatching { IntegrityChecker.computeSha256AndSize(context, uri) }.getOrNull()
                        if (streamedPair != null) {
                            resolvedSha256 = streamedPair.first
                            if (streamedPair.second > 0L) streamedPair.second else metadataResolvedSize
                        } else {
                            metadataResolvedSize
                        }
                    } else {
                        metadataResolvedSize
                    }
                }
                metadataResolvedSize == 0L -> 0L
                else -> {
                    // Ukuran dari provider berstatus UNKNOWN (-1L): hitung ukuran utuh sebenarnya saat persiapan upload
                    val streamedPair = runCatching { IntegrityChecker.computeSha256AndSize(context, uri) }.getOrNull()
                    if (streamedPair != null && streamedPair.second > 0L) {
                        resolvedSha256 = streamedPair.first
                        streamedPair.second
                    } else {
                        0L
                    }
                }
            }
            val sha256 = resolvedSha256

            val settings = preferences.getSnapshot()
            val limitValidation = UniversalFileFormatResolver.validateSizeAgainstTelegramLimits(
                fileSizeBytes = finalSize,
                chunkSizeMiB = settings.chunkSizeMiB
            )
            if (limitValidation.isFailure) {
                return@withContext EnqueueOutcome.Rejected(
                    limitValidation.exceptionOrNull()?.message
                        ?: "File '${descriptor.preservedFileName}' tidak memenuhi batas ukuran Telegram Bot API."
                )
            }

            val resolvedSourceTimestamp = preferredCreatedAtMillis?.takeIf { it > 0L }
                ?: resolveSourceTimestampMillis(uri)?.takeIf { it > 0L }

            // 3. Kunci enqueueMutex HANYA untuk pemeriksaan & penulisan cepat ke database Room (< 2ms)
            var newlyCreatedEntity: BackupItemEntity? = null
            val mutexOutcome: EnqueueOutcome = enqueueMutex.withLock {
                val existingForUri = dao.getItemsBySourceUri(uriStr)

                if (!allowDuplicateOverride && existingForUri.isNotEmpty()) {
                    val completedForUri = existingForUri.firstOrNull {
                        it.status == JobStatus.COMPLETED.name ||
                            it.status == JobStatus.RESTORED.name ||
                            it.status == JobStatus.RESTORING.name
                    }
                    if (completedForUri != null) {
                        // Jangan pernah menghapus item COMPLETED / RESTORED / RESTORING beserta backup_parts-nya!
                        return@withLock EnqueueOutcome.DuplicateDetected(
                            existingItem = completedForUri,
                            candidateUri = uri,
                            candidateName = completedForUri.displayName,
                            candidateSize = completedForUri.sizeBytes,
                            candidateSha256 = completedForUri.sha256
                        )
                    }

                    val activeOrQueuedForUri = existingForUri.firstOrNull {
                        it.status in setOf(
                            JobStatus.WAITING.name,
                            JobStatus.QUEUED.name,
                            JobStatus.DISCOVERED.name,
                            JobStatus.UPLOADING.name,
                            JobStatus.DOWNLOADING.name,
                            JobStatus.ASSEMBLING.name,
                            JobStatus.VERIFYING.name,
                            JobStatus.PARTIAL.name,
                            JobStatus.PAUSED.name,
                            JobStatus.WAITING_NETWORK.name,
                            JobStatus.RETRY_WAIT.name,
                            JobStatus.FAILED_RETRYABLE.name,
                            JobStatus.FAILED.name
                        )
                    }
                    if (activeOrQueuedForUri != null) {
                        if (finalSize > activeOrQueuedForUri.sizeBytes &&
                            !activeItemJobs.containsKey(activeOrQueuedForUri.id) &&
                            (descriptor.backupCategory == BackupCategory.PHOTO || descriptor.backupCategory == BackupCategory.VIDEO)
                        ) {
                            dao.deletePartsForItemIds(listOf(activeOrQueuedForUri.id))
                            dao.deleteItemsByIds(listOf(activeOrQueuedForUri.id))
                        } else {
                            if (!isAutoBackgroundScan &&
                                activeOrQueuedForUri.status in setOf(
                                    JobStatus.PAUSED.name,
                                    JobStatus.WAITING_NETWORK.name,
                                    JobStatus.RETRY_WAIT.name,
                                    JobStatus.FAILED_RETRYABLE.name,
                                    JobStatus.FAILED.name
                                )
                            ) {
                                val refreshed = activeOrQueuedForUri.copy(
                                    status = JobStatus.QUEUED.name,
                                    lastError = null,
                                    errorPermanent = false,
                                    nextRetryAt = null,
                                    updatedAt = System.currentTimeMillis()
                                )
                                dao.upsertItem(refreshed)
                                return@withLock EnqueueOutcome.Enqueued(refreshed)
                            }
                            return@withLock EnqueueOutcome.Enqueued(activeOrQueuedForUri)
                        }
                    }

                    val terminalForUri = existingForUri.firstOrNull {
                        it.status == JobStatus.CANCELED.name || it.status == JobStatus.FAILED_PERMANENT.name
                    }
                    if (terminalForUri != null && isAutoBackgroundScan) {
                        return@withLock EnqueueOutcome.Rejected(
                            "Dilewati pemindaian otomatis karena berstatus ${terminalForUri.status}"
                        )
                    }
                }

                if (!allowDuplicateOverride) {
                    val completedDuplicate = (if (sha256.isNotBlank()) dao.findCompletedDuplicate(sha256, finalSize) else null)
                        ?: if (descriptor.preservedFileName.isNotBlank() && finalSize > 0L) {
                            dao.findCompletedByNameAndSize(descriptor.preservedFileName, finalSize)
                        } else null

                    if (completedDuplicate != null) {
                        return@withLock EnqueueOutcome.DuplicateDetected(
                            existingItem = completedDuplicate,
                            candidateUri = uri,
                            candidateName = descriptor.preservedFileName,
                            candidateSize = finalSize,
                            candidateSha256 = if (completedDuplicate.sha256.isNotBlank()) completedDuplicate.sha256 else sha256
                        )
                    }

                    val activeOrPendingDuplicate = (if (sha256.isNotBlank()) dao.findActiveOrPendingDuplicate(sha256, finalSize) else null)
                        ?: if (descriptor.preservedFileName.isNotBlank() && finalSize > 0L) {
                            dao.findActiveOrPendingByNameAndSize(descriptor.preservedFileName, finalSize)
                        } else null

                    if (activeOrPendingDuplicate != null && activeOrPendingDuplicate.status != JobStatus.NOT_BACKED_UP.name) {
                        return@withLock if (isAutoBackgroundScan) {
                            EnqueueOutcome.DuplicateDetected(
                                existingItem = activeOrPendingDuplicate,
                                candidateUri = uri,
                                candidateName = descriptor.preservedFileName,
                                candidateSize = finalSize,
                                candidateSha256 = if (activeOrPendingDuplicate.sha256.isNotBlank()) activeOrPendingDuplicate.sha256 else sha256
                            )
                        } else {
                            EnqueueOutcome.Enqueued(activeOrPendingDuplicate)
                        }
                    }

                    // Cegah duplikasi 2 file foto/video kamera dengan nama sama namun resolusi berbeda
                    // (misal 1 pratinjau resolusi rendah + 1 foto asli resolusi tinggi, atau file:// + content://)
                    if (isAutoBackgroundScan &&
                        (descriptor.backupCategory == BackupCategory.PHOTO || descriptor.backupCategory == BackupCategory.VIDEO) &&
                        descriptor.preservedFileName.isNotBlank() &&
                        finalSize > 0L
                    ) {
                        val sameNameMedia = dao.findCameraMediaByName(descriptor.preservedFileName)
                        val higherOrEqualRes = sameNameMedia.firstOrNull { it.sizeBytes >= finalSize }
                        if (higherOrEqualRes != null) {
                            return@withLock EnqueueOutcome.DuplicateDetected(
                                existingItem = higherOrEqualRes,
                                candidateUri = uri,
                                candidateName = descriptor.preservedFileName,
                                candidateSize = finalSize,
                                candidateSha256 = higherOrEqualRes.sha256.ifBlank { sha256 }
                            )
                        }
                        val lowerResIds = sameNameMedia
                            .filter {
                                it.sizeBytes < finalSize &&
                                    !activeItemJobs.containsKey(it.id) &&
                                    it.status != JobStatus.COMPLETED.name &&
                                    it.status != JobStatus.RESTORED.name &&
                                    it.status != JobStatus.RESTORING.name
                            }
                            .map { it.id }
                        if (lowerResIds.isNotEmpty()) {
                            dao.deletePartsForItemIds(lowerResIds)
                            dao.deleteItemsByIds(lowerResIds)
                        }
                    }

                    if (isAutoBackgroundScan) {
                        val anyByHash = (if (sha256.isNotBlank()) dao.findAnyByHashAndSize(sha256, finalSize) else null)
                            ?: if (descriptor.preservedFileName.isNotBlank() && finalSize > 0L) {
                                dao.findAnyByNameAndSize(descriptor.preservedFileName, finalSize)
                            } else null
                        if (anyByHash != null &&
                            (anyByHash.status == JobStatus.CANCELED.name || anyByHash.status == JobStatus.FAILED_PERMANENT.name)
                        ) {
                            return@withLock EnqueueOutcome.Rejected(
                                "File identik sudah tercatat dengan status ${anyByHash.status}"
                            )
                        }
                    }
                }

                val maxPartBytes = settings.chunkSizeMiB.toLong() * 1024L * 1024L
                val partSpecs = FileSplitter.calculateParts(finalSize, maxPartBytes)
                val botConfig = tokenStore.getBackupBotConfig()
                val now = System.currentTimeMillis()
                val effectiveCreatedAt = resolvedSourceTimestamp ?: now

                val reusableId = if (!allowDuplicateOverride) {
                    val candidateIdFromUri = existingForUri.firstOrNull()?.id
                    val candidateIdFromHash = dao.findActiveOrPendingDuplicate(sha256, finalSize)
                        ?.takeIf { it.status == JobStatus.NOT_BACKED_UP.name }
                        ?.id
                    val candidateIdFromName = if (descriptor.preservedFileName.isNotBlank() && finalSize > 0L) {
                        dao.findActiveOrPendingByNameAndSize(descriptor.preservedFileName, finalSize)
                            ?.takeIf { it.status == JobStatus.NOT_BACKED_UP.name }
                            ?.id
                    } else null
                    candidateIdFromUri ?: candidateIdFromHash ?: candidateIdFromName ?: UUID.randomUUID().toString()
                } else {
                    UUID.randomUUID().toString()
                }

                val entity = BackupItemEntity(
                    id = reusableId,
                    sourceUri = uriStr,
                    displayName = descriptor.preservedFileName,
                    mimeType = descriptor.resolvedMimeType,
                    category = descriptor.backupCategory.name,
                    sizeBytes = finalSize,
                    sha256 = sha256,
                    status = JobStatus.QUEUED.name,
                    totalParts = partSpecs.size,
                    uploadedParts = 0,
                    uploadedBytes = 0L,
                    botId = botConfig?.botId ?: 0L,
                    targetChatId = botConfig?.verifiedChatId ?: 0L,
                    createdAt = effectiveCreatedAt,
                    updatedAt = now,
                    backedUpAt = null,
                    allowDuplicateOverride = allowDuplicateOverride
                )

                dao.upsertItem(entity)
                newlyCreatedEntity = entity
                EnqueueOutcome.Enqueued(entity)
            }

            // 4. Pekerjaan pasca-insert di luar enqueueMutex agar tidak menahan antrean lain
            val created = newlyCreatedEntity
            if (created != null) {
                preferences.unmarkUriDeletedFromCollection(uriStr)
            }

            if (mutexOutcome is EnqueueOutcome.Enqueued && triggerQueueImmediately && !isAutoBackgroundScan) {
                triggerQueueProcessing(isManualTrigger = true)
            }

            mutexOutcome
        } catch (e: Exception) {
            EnqueueOutcome.Rejected("Gagal membaca file: ${e.message ?: "Izin akses ditolak"}")
        }
        }
    }

    fun requestQueueRerun(isManualTrigger: Boolean = false) {
        queueRerunRequested = true
        if (isManualTrigger) {
            manualUpgradeRequested = true
        }
        slotWakeupChannel.trySend(Unit)
    }

    private fun deduplicationRank(item: BackupItemEntity): Int {
        if (activeItemJobs.containsKey(item.id)) return 100
        return when (item.status) {
            JobStatus.COMPLETED.name, JobStatus.RESTORED.name, JobStatus.RESTORING.name -> 90
            JobStatus.UPLOADING.name, JobStatus.DOWNLOADING.name, JobStatus.ASSEMBLING.name, JobStatus.VERIFYING.name -> 80
            JobStatus.PARTIAL.name -> 70
            JobStatus.QUEUED.name, JobStatus.WAITING.name -> 60
            JobStatus.PAUSED.name, JobStatus.WAITING_NETWORK.name, JobStatus.RETRY_WAIT.name -> 50
            JobStatus.DISCOVERED.name, JobStatus.NOT_BACKED_UP.name -> 40
            JobStatus.FAILED_RETRYABLE.name, JobStatus.FAILED.name -> 30
            JobStatus.FAILED_PERMANENT.name -> 20
            JobStatus.CANCELED.name -> 10
            else -> 0
        }
    }

    /**
     * Membersihkan entri antrean ganda (berdasarkan sourceUri maupun SHA-256 + ukuran file)
     * agar jumlah antrean selalu akurat sesuai jumlah asli file unik.
     */
    suspend fun deduplicateQueueItemsIfNeeded(): Int = withContext(Dispatchers.IO) {
        enqueueMutex.withLock {
            val allItems = dao.getAllItemsSnapshot()
            if (allItems.size <= 1) return@withLock 0

            val idsToDelete = LinkedHashSet<String>()
            val comparator = compareByDescending<BackupItemEntity> { deduplicationRank(it) }
                .thenByDescending { it.uploadedParts }
                .thenBy { it.createdAt }

            // 1. Deduplikasi berdasarkan sourceUri yang sama (kecuali allowDuplicateOverride = true)
            val byUri = allItems
                .filter { !it.allowDuplicateOverride && it.sourceUri.isNotBlank() }
                .groupBy { it.sourceUri }

            for ((_, group) in byUri) {
                if (group.size > 1) {
                    val sorted = group.sortedWith(comparator)
                    for (dup in sorted.drop(1)) {
                        if (!activeItemJobs.containsKey(dup.id)) {
                            idsToDelete.add(dup.id)
                        }
                    }
                }
            }

            // 2. Deduplikasi berdasarkan konten identik (sha256 + sizeBytes) pada item yang tersisa
            val remaining = allItems.filter { it.id !in idsToDelete && !it.allowDuplicateOverride && it.sha256.isNotBlank() && it.sizeBytes > 0L }
            val byHashAndSize = remaining.groupBy { "${it.sha256}:${it.sizeBytes}" }

            for ((_, group) in byHashAndSize) {
                if (group.size > 1) {
                    val sorted = group.sortedWith(comparator)
                    for (dup in sorted.drop(1)) {
                        if (!activeItemJobs.containsKey(dup.id)) {
                            idsToDelete.add(dup.id)
                        }
                    }
                }
            }

            // 3. Deduplikasi berdasarkan nama file dan ukuran (displayName + sizeBytes) pada item yang tersisa
            val remainingByName = allItems.filter {
                it.id !in idsToDelete && !it.allowDuplicateOverride && it.displayName.isNotBlank() && it.sizeBytes > 0L
            }
            val byNameAndSize = remainingByName.groupBy { "${it.displayName.lowercase()}:${it.sizeBytes}" }

            for ((_, group) in byNameAndSize) {
                if (group.size > 1) {
                    val sorted = group.sortedWith(comparator)
                    for (dup in sorted.drop(1)) {
                        if (!activeItemJobs.containsKey(dup.id)) {
                            idsToDelete.add(dup.id)
                        }
                    }
                }
            }

            // 4. Deduplikasi foto/video kamera dengan nama sama namun ukuran berbeda:
            // Prioritaskan item yang sudah COMPLETED / RESTORED lebih dulu agar cadangan dan backup_parts tidak pernah terhapus!
            val remainingCameraMedia = allItems.filter {
                it.id !in idsToDelete &&
                    !it.allowDuplicateOverride &&
                    (it.category == BackupCategory.PHOTO.name || it.category == BackupCategory.VIDEO.name) &&
                    it.displayName.isNotBlank() &&
                    it.sizeBytes > 0L
            }
            val byMediaNameOnly = remainingCameraMedia.groupBy { it.displayName.trim().lowercase() }
            val resolutionComparator = compareByDescending<BackupItemEntity> { deduplicationRank(it) }
                .thenByDescending { it.sizeBytes }
                .thenByDescending { it.uploadedParts }
                .thenBy { it.createdAt }
            for ((_, group) in byMediaNameOnly) {
                if (group.size > 1) {
                    val sorted = group.sortedWith(resolutionComparator)
                    val winner = sorted.first()
                    val winnerCompleted = deduplicationRank(winner) >= 90
                    for (dup in sorted.drop(1)) {
                        val dupCompleted = deduplicationRank(dup) >= 90
                        if (!activeItemJobs.containsKey(dup.id) && (!dupCompleted || winnerCompleted)) {
                            idsToDelete.add(dup.id)
                        }
                    }
                }
            }

            if (idsToDelete.isNotEmpty()) {
                // Pastikan tidak menghapus item yang masih menyimpan backup_parts apabila tidak ada pengganti completed yang memiliki parts
                val partsForCandidates = idsToDelete.chunked(200).flatMap { dao.getPartsForItemIds(it) }
                    .groupBy { it.itemId }
                val safeToDelete = idsToDelete.filter { id ->
                    val item = allItems.firstOrNull { it.id == id }
                    val isCompleted = item != null && (
                        item.status == JobStatus.COMPLETED.name ||
                            item.status == JobStatus.RESTORED.name ||
                            item.status == JobStatus.RESTORING.name
                        )
                    val hasParts = !partsForCandidates[id].isNullOrEmpty()
                    if (!isCompleted || !hasParts) {
                        true
                    } else {
                        // Hanya izinkan hapus jika ada item surviving lain yang completed dan juga memiliki parts untuk sha256/nama/uri yang sama
                        val survivingCompletedWithSameContent = allItems.any { other ->
                            other.id !in idsToDelete &&
                                (other.status == JobStatus.COMPLETED.name || other.status == JobStatus.RESTORED.name) &&
                                other.uploadedParts > 0 &&
                                (
                                    (item!!.sha256.isNotBlank() && other.sha256 == item.sha256 && other.sizeBytes == item.sizeBytes) ||
                                        (other.sourceUri.isNotBlank() && other.sourceUri == item.sourceUri) ||
                                        (other.displayName.equals(item.displayName, ignoreCase = true) && other.sizeBytes == item.sizeBytes)
                                    )
                        }
                        survivingCompletedWithSameContent
                    }
                }
                if (safeToDelete.isNotEmpty()) {
                    safeToDelete.chunked(200).forEach { chunk ->
                        dao.deletePartsForItemIds(chunk)
                        dao.deleteItemsByIds(chunk)
                    }
                    logger.log(
                        level = "INFO",
                        category = "BACKUP",
                        title = "Pembersihan Data Duplikat",
                        message = "Berhasil membersihkan ${safeToDelete.size} rekaman duplikat dari database."
                    )
                }
                return@withLock safeToDelete.size
            }
            0
        }
    }

    /**
     * Memulihkan item yang masih berstatus UPLOADING / DOWNLOADING / ASSEMBLING / VERIFYING / NOT_BACKED_UP
     * (misal karena aplikasi sempat ditutup, dihapus dari Recents, atau proses dihentikan oleh sistem)
     * serta menyinkronkan ulang jumlah bagian yang sudah terverifikasi di Room agar tidak terjadi upload duplikat.
     */
    suspend fun recoverInterruptedJobsIfNeeded(triggerSource: String = "ORCHESTRATOR_RECOVERY"): Int = withContext(Dispatchers.IO) {
        val recoveryStartMs = System.currentTimeMillis()
        com.example.worker.SystemDiagnosticTracker.recordServiceLifecycle(
            context = context,
            event = "SERVICE_RECOVERY_STARTED",
            startId = BackupForegroundService.currentStartId,
            trigger = triggerSource,
            serviceStatus = "RECOVERING",
            stopReason = "NONE",
            activeJobsCount = activeItemJobs.size + activeDownloadJobs.size,
            pendingJobsCount = runCatching { dao.getPendingItemsForWorker().size }.getOrDefault(0),
            dbStatus = "SCANNING_INTERRUPTED"
        )
        if (activeItemJobs.isEmpty() && activeDownloadJobs.isEmpty() && activeDownloadItemIds.isEmpty()) {
            runCatching {
                File(context.cacheDir, "backup_staging").listFiles()?.forEach { it.deleteRecursively() }
                File(context.cacheDir, "restore_staging").listFiles()?.forEach { it.deleteRecursively() }
            }
        }
        deduplicateQueueItemsIfNeeded()
        val pendingItems = dao.getPendingItemsForWorker()
        val pendingIds = pendingItems.mapTo(HashSet(pendingItems.size.coerceAtLeast(1))) { it.id }
        val interruptedDownloadItems = dao.getInterruptedDownloadItems().filter {
            it.id !in pendingIds
        }
        val itemsToInspect = pendingItems + interruptedDownloadItems
        var recoveredCount = 0
        var lastRecoveredItemId = "NONE"
        var lastRecoveredStatus = "IDLE"

        for (item in itemsToInspect) {
            if (activeItemJobs.containsKey(item.id) || activeDownloadJobs.containsKey(item.id) || activeDownloadItemIds.contains(item.id)) {
                continue
            }
            val savedParts = dao.getPartsForItem(item.id)
                .filter { it.telegramFileId.isNotBlank() && it.partSizeBytes > 0L }
                .distinctBy { it.partIndex }
            val verifiedPartCount = savedParts.size
            val verifiedBytes = savedParts.sumOf { it.partSizeBytes }

            if (item.status in setOf(
                    JobStatus.DOWNLOADING.name,
                    JobStatus.ASSEMBLING.name,
                    JobStatus.RESTORING.name
                )
            ) {
                runCatching {
                    File(context.cacheDir, "restore_staging/${item.id}").deleteRecursively()
                }
                val isFullyBackedUpInTelegram = item.totalParts > 0 && verifiedPartCount == item.totalParts
                val recoveredDownloadStatus = when {
                    isFullyBackedUpInTelegram -> JobStatus.COMPLETED.name
                    verifiedPartCount > 0 -> JobStatus.PARTIAL.name
                    else -> JobStatus.QUEUED.name
                }
                val now = System.currentTimeMillis()
                dao.upsertItem(
                    item.copy(
                        status = recoveredDownloadStatus,
                        uploadedParts = verifiedPartCount,
                        uploadedBytes = verifiedBytes,
                        backedUpAt = if (isFullyBackedUpInTelegram) (item.backedUpAt ?: now) else item.backedUpAt,
                        lastError = "Unduhan/pemulihan terputus saat proses berhenti; file sementara dibersihkan & siap dilanjutkan secara aman.",
                        errorPermanent = false,
                        updatedAt = now
                    )
                )
                clearActiveTransfer(item.id)
                recoveredCount++
                lastRecoveredItemId = item.id
                lastRecoveredStatus = recoveredDownloadStatus
                continue
            }

            if (item.status in setOf(
                    JobStatus.UPLOADING.name,
                    JobStatus.VERIFYING.name
                )
            ) {
                if (item.totalParts > 0 &&
                    verifiedPartCount == item.totalParts &&
                    (item.sizeBytes <= 0L || verifiedBytes == item.sizeBytes)
                ) {
                    val now = System.currentTimeMillis()
                    dao.upsertItem(
                        item.copy(
                            status = JobStatus.COMPLETED.name,
                            uploadedParts = verifiedPartCount,
                            uploadedBytes = verifiedBytes,
                            backedUpAt = item.backedUpAt ?: now,
                            updatedAt = now,
                            lastError = null,
                            errorPermanent = false
                        )
                    )
                    clearActiveTransfer(item.id)
                    recoveredCount++
                    lastRecoveredItemId = item.id
                    lastRecoveredStatus = JobStatus.COMPLETED.name
                    continue
                }
                val fallbackStatus = if (verifiedPartCount > 0) JobStatus.PARTIAL.name else JobStatus.QUEUED.name
                dao.upsertItem(
                    item.copy(
                        status = fallbackStatus,
                        uploadedParts = verifiedPartCount,
                        uploadedBytes = verifiedBytes,
                        lastError = "Dilanjutkan otomatis setelah proses terputus ($verifiedPartCount/${item.totalParts} bagian tersimpan).",
                        errorPermanent = false,
                        updatedAt = System.currentTimeMillis()
                    )
                )
                clearActiveTransfer(item.id)
                recoveredCount++
                lastRecoveredItemId = item.id
                lastRecoveredStatus = fallbackStatus
            } else if (item.status == JobStatus.NOT_BACKED_UP.name || item.status == JobStatus.WAITING.name) {
                val nextStatus = if (verifiedPartCount > 0) JobStatus.PARTIAL.name else JobStatus.QUEUED.name
                dao.upsertItem(
                    item.copy(
                        status = nextStatus,
                        uploadedParts = verifiedPartCount,
                        uploadedBytes = verifiedBytes,
                        lastError = null,
                        errorPermanent = false,
                        updatedAt = System.currentTimeMillis()
                    )
                )
                recoveredCount++
                lastRecoveredItemId = item.id
                lastRecoveredStatus = nextStatus
            } else if (item.uploadedParts != verifiedPartCount || item.uploadedBytes != verifiedBytes) {
                val syncedStatus = if (item.totalParts > 0 && verifiedPartCount == item.totalParts && (item.sizeBytes <= 0L || verifiedBytes == item.sizeBytes)) {
                    JobStatus.COMPLETED.name
                } else if (verifiedPartCount > 0 && item.status == JobStatus.QUEUED.name) {
                    JobStatus.PARTIAL.name
                } else {
                    item.status
                }
                val now = System.currentTimeMillis()
                dao.upsertItem(
                    item.copy(
                        status = syncedStatus,
                        uploadedParts = verifiedPartCount,
                        uploadedBytes = verifiedBytes,
                        backedUpAt = if (syncedStatus == JobStatus.COMPLETED.name) (item.backedUpAt ?: now) else item.backedUpAt,
                        updatedAt = now
                    )
                )
            }
        }
        val remainingPendingCount = runCatching { dao.getPendingItemsForWorker().size }.getOrDefault(0)
        com.example.worker.SystemDiagnosticTracker.recordServiceLifecycle(
            context = context,
            event = "SERVICE_RECOVERY_FINISHED",
            startId = BackupForegroundService.currentStartId,
            trigger = triggerSource,
            serviceStatus = if (recoveredCount > 0) "RECOVERED_$recoveredCount" else "NO_INTERRUPTED_ITEMS",
            stopReason = "NONE",
            transferId = lastRecoveredItemId,
            maskedFileId = lastRecoveredItemId,
            activeJobsCount = activeItemJobs.size + activeDownloadJobs.size,
            pendingJobsCount = remainingPendingCount,
            dbStatus = lastRecoveredStatus,
            serviceDurationMs = (System.currentTimeMillis() - recoveryStartMs).coerceAtLeast(0L)
        )
        if (recoveredCount > 0) {
            com.example.worker.SystemDiagnosticTracker.record(
                context,
                eventType = "PROCESS_RECOVERY",
                componentName = "BackupOrchestrator",
                status = "RECOVERED_INTERRUPTED_JOBS",
                details = "Memulihkan $recoveredCount pekerjaan yang terputus tanpa duplikasi bagian"
            )
            logger.log(
                level = "INFO",
                category = "RECOVERY",
                title = "Pemulihan Antrean ($recoveredCount Item)",
                message = "Memulihkan status item yang terputus dan menjadwalkan pemindaian ulang sesuai aturan Android."
            )
            runCatching {
                val snap = preferences.getSnapshot()
                if (snap.autoBackupEnabled) {
                    BackupSyncWorker.ensurePersistentSchedulesRegistered(
                        context = context,
                        autoBackupEnabled = true,
                        policyMode = snap.networkPolicy,
                        triggerSource = "BackupOrchestrator.recoverInterruptedJobsIfNeeded"
                    )
                }
            }
        }
        recoveredCount
    }

    fun triggerQueueProcessing(isManualTrigger: Boolean = false) {
        requestQueueRerun(isManualTrigger = isManualTrigger)
        scope.launch {
            try {
                val eligible = runCatching { hasEligibleTransferWork(isManualTrigger = isManualTrigger) }.getOrDefault(false)
                if (!eligible) {
                    com.example.worker.SystemDiagnosticTracker.recordServiceLifecycle(
                        context = context,
                        event = "SERVICE_IDLE",
                        startId = BackupForegroundService.currentStartId,
                        trigger = if (isManualTrigger) "MANUAL_QUEUE_TRIGGER_EMPTY" else "AUTO_QUEUE_TRIGGER_EMPTY",
                        serviceStatus = "IDLE_QUEUE_EMPTY",
                        stopReason = "NO_ELIGIBLE_WORK",
                        activeJobsCount = 0,
                        pendingJobsCount = 0,
                        dbStatus = "EMPTY"
                    )
                    return@launch
                }
                val insideWorker = com.example.worker.BackupSyncWorker.isAnyWorkerRunningInMemory()
                if (!isManualTrigger && insideWorker) {
                    return@launch
                }
                val inForeground = BackupForegroundService.isAppProcessInForeground(context)
                val shouldAttemptFgs = isManualTrigger ||
                    (inForeground && !BackupForegroundService.isWithinDataSyncTimeoutCooldown())
                val started = if (!shouldAttemptFgs) {
                    false
                } else {
                    runCatching {
                        BackupForegroundService.startQueueTransferService(
                            context = context,
                            isManualTrigger = isManualTrigger,
                            triggerReason = if (isManualTrigger) "ORCHESTRATOR_MANUAL_TRIGGER" else "ORCHESTRATOR_AUTO_TRIGGER"
                        )
                    }.getOrDefault(false)
                }
                if (!started) {
                    BackupSyncWorker.enqueuePendingRecoveryWork(
                        context = context,
                        triggerSource = when {
                            !inForeground -> "BACKGROUND_WORK_MANAGER_DELEGATE"
                            else -> "ORCHESTRATOR_FALLBACK"
                        }
                    )
                }
                if (!BackupForegroundService.isServiceCurrentlyForeground && (isManualTrigger || inForeground)) {
                    processPendingQueue(isManualTrigger = isManualTrigger, waitIfAlreadyRunning = false)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                android.util.Log.w("BackupOrchestrator", "triggerQueueProcessing background execution interrupted", t)
            }
        }
        if (!isManualTrigger) {
            com.example.worker.SystemDiagnosticTracker.record(
                context,
                eventType = "AUTO_QUEUE_TRIGGERED",
                componentName = "BackupOrchestrator",
                status = "TRIGGERED",
                details = "Pemicu antrean upload otomatis dijalankan"
            )
        }
    }

    /**
     * Menghentikan semua antrean otomatis yang sedang berjalan seketika saat pengguna mematikan sakelar Auto Backup.
     */
    suspend fun pauseActiveAutoBackupJobs() = withContext(Dispatchers.IO) {
        queueRerunRequested = false
        manualUpgradeRequested = false
        scheduledRetryWakeupJob?.cancel()
        scheduledRetryWakeupJob = null
        val activeIds = activeItemJobs.keys.toList()
        for (id in activeIds) {
            activeItemJobs[id]?.cancel()
            activeItemJobs.remove(id)
            clearActiveTransfer(id)
        }
        liveActiveTransfers.clear()
        syncActiveTransferFlows()
        runCatching {
            BackupForegroundService.stopQueueTransferService(context, reason = "Semua transfer dihentikan karena Auto Backup dimatikan")
        }
        val pendingItems = dao.getPendingItemsForWorker()
        for (item in pendingItems) {
            if (item.status in setOf(
                    JobStatus.UPLOADING.name,
                    JobStatus.DOWNLOADING.name,
                    JobStatus.ASSEMBLING.name,
                    JobStatus.VERIFYING.name
                )
            ) {
                val fallbackStatus = if (item.uploadedParts > 0) JobStatus.PARTIAL.name else JobStatus.QUEUED.name
                dao.updateStatus(
                    id = item.id,
                    status = fallbackStatus,
                    lastError = "Dijeda karena Auto Backup dimatikan.",
                    permanent = false
                )
            }
        }
        logger.log(
            level = "INFO",
            category = "BACKUP",
            title = "Auto Backup Dimatikan",
            message = "Seluruh proses auto backup aktif telah dihentikan sesuai pengaturan pengguna."
        )
    }

    /**
     * Menjeda seluruh pekerjaan transfer aktif (misal dari tombol aksi notifikasi Pause)
     * tanpa menghilangkan progres chunk yang sudah terverifikasi.
     */
    suspend fun pauseAllActiveTransfers(reason: String = "Dijeda oleh pengguna.") = withContext(Dispatchers.IO) {
        queueRerunRequested = false
        manualUpgradeRequested = false
        scheduledRetryWakeupJob?.cancel()
        scheduledRetryWakeupJob = null
        val activeUploadIds = activeItemJobs.keys.toList()
        for (id in activeUploadIds) {
            activeItemJobs[id]?.cancel()
            activeItemJobs.remove(id)
            clearActiveTransfer(id)
        }
        val activeDlIds = activeDownloadJobs.keys.toList()
        for (id in activeDlIds) {
            activeDownloadJobs[id]?.cancel()
            activeDownloadJobs.remove(id)
            activeDownloadItemIds.remove(id)
            clearActiveTransfer(id)
        }
        liveActiveTransfers.clear()
        syncActiveTransferFlows()
        val pendingItems = dao.getPendingItemsForWorker()
        for (item in pendingItems) {
            if (item.status in setOf(
                    JobStatus.UPLOADING.name,
                    JobStatus.VERIFYING.name,
                    JobStatus.QUEUED.name,
                    JobStatus.PARTIAL.name,
                    JobStatus.WAITING.name
                )
            ) {
                dao.updateStatus(
                    id = item.id,
                    status = JobStatus.PAUSED.name,
                    lastError = reason,
                    permanent = false
                )
                recordStatusTransition(item.id, TransferCanonicalStatus.PAUSED.name)
            }
        }
        slotWakeupChannel.trySend(Unit)
    }

    /**
     * Melanjutkan seluruh pekerjaan yang berstatus PAUSED / tertunda.
     */
    suspend fun resumeAllPausedTransfers() = withContext(Dispatchers.IO) {
        val pendingItems = dao.getPendingItemsForWorker()
        var resumedCount = 0
        for (item in pendingItems) {
            if (item.status in setOf(JobStatus.PAUSED.name, JobStatus.WAITING_NETWORK.name, JobStatus.RETRY_WAIT.name, JobStatus.FAILED_RETRYABLE.name)) {
                val nextStatus = if (item.uploadedParts > 0) JobStatus.PARTIAL.name else JobStatus.QUEUED.name
                dao.upsertItem(
                    item.copy(
                        status = nextStatus,
                        lastError = null,
                        errorPermanent = false,
                        nextRetryAt = null,
                        updatedAt = System.currentTimeMillis()
                    )
                )
                recordStatusTransition(item.id, TransferCanonicalStatus.WAITING.name)
                resumedCount++
            }
        }
        if (resumedCount > 0 || dao.getPendingItemsForWorker().isNotEmpty()) {
            triggerQueueProcessing(isManualTrigger = true)
        }
    }

    /**
     * Membatalkan seluruh pekerjaan transfer yang sedang aktif maupun dalam antrean.
     */
    suspend fun cancelAllActiveTransfers(reason: String = "Dibatalkan oleh pengguna.") = withContext(Dispatchers.IO) {
        queueRerunRequested = false
        manualUpgradeRequested = false
        scheduledRetryWakeupJob?.cancel()
        scheduledRetryWakeupJob = null
        val activeUploadIds = activeItemJobs.keys.toList()
        for (id in activeUploadIds) {
            activeItemJobs[id]?.cancel()
            activeItemJobs.remove(id)
            clearActiveTransfer(id)
        }
        val activeDlIds = activeDownloadJobs.keys.toList()
        for (id in activeDlIds) {
            activeDownloadJobs[id]?.cancel()
            activeDownloadJobs.remove(id)
            activeDownloadItemIds.remove(id)
            clearActiveTransfer(id)
        }
        liveActiveTransfers.clear()
        syncActiveTransferFlows()
        val pendingItems = dao.getPendingItemsForWorker()
        for (item in pendingItems) {
            if (item.status != JobStatus.COMPLETED.name && item.status != JobStatus.RESTORED.name) {
                dao.updateStatus(
                    id = item.id,
                    status = JobStatus.CANCELED.name,
                    lastError = reason,
                    permanent = false
                )
                recordStatusTransition(item.id, TransferCanonicalStatus.FAILED.name)
            }
        }
        slotWakeupChannel.trySend(Unit)
    }

    /**
     * Menghentikan sementara transfer aktif secara aman saat sistem Android memanggil onTimeout (Android 15/16)
     * dengan menyimpan status progres (PARTIAL/QUEUED) ke Room tanpa kehilangan chunk yang sudah selesai.
     */
    suspend fun interruptActiveTransfersOnTimeout(reason: String = "Batas waktu Foreground Service dataSync tercapai; dilanjutkan via WorkManager.") = withContext(Dispatchers.IO) {
        queueRerunRequested = false
        manualUpgradeRequested = false
        val activeUploadIds = activeItemJobs.keys.toList()
        for (id in activeUploadIds) {
            activeItemJobs[id]?.cancel()
            activeItemJobs.remove(id)
            clearActiveTransfer(id)
        }
        val activeDlIds = activeDownloadJobs.keys.toList()
        for (id in activeDlIds) {
            activeDownloadJobs[id]?.cancel()
            activeDownloadJobs.remove(id)
            activeDownloadItemIds.remove(id)
            clearActiveTransfer(id)
        }
        liveActiveTransfers.clear()
        syncActiveTransferFlows()
        recoverInterruptedJobsIfNeeded(triggerSource = "FGS_ON_TIMEOUT")
        slotWakeupChannel.trySend(Unit)
    }

    /**
     * Menjeda satu pekerjaan transfer tertentu tanpa membatalkan progres bagian yang sudah selesai.
     */
    suspend fun pauseSingleJob(itemId: String) = withContext(Dispatchers.IO) {
        activeItemJobs[itemId]?.cancel()
        activeItemJobs.remove(itemId)
        clearActiveTransfer(itemId)
        slotWakeupChannel.trySend(Unit)
        val item = dao.getItemById(itemId) ?: return@withContext
        if (item.status != JobStatus.COMPLETED.name && item.status != JobStatus.RESTORED.name) {
            dao.updateStatus(
                id = itemId,
                status = JobStatus.PAUSED.name,
                lastError = "Dijeda oleh pengguna.",
                permanent = false
            )
            recordStatusTransition(itemId, TransferCanonicalStatus.PAUSED.name)
            logger.log("INFO", "BACKUP", "Pekerjaan Dijeda: ${item.displayName}", "Bagian yang telah selesai tetap disimpan.")
        }
    }

    /**
     * Melanjutkan kembali pekerjaan yang dijeda (PAUSED).
     */
    suspend fun resumePausedJob(itemId: String) = withContext(Dispatchers.IO) {
        val item = dao.getItemById(itemId) ?: return@withContext
        val nextStatus = if (item.uploadedParts > 0) JobStatus.PARTIAL.name else JobStatus.QUEUED.name
        dao.upsertItem(
            item.copy(
                status = nextStatus,
                lastError = null,
                errorPermanent = false,
                nextRetryAt = null,
                updatedAt = System.currentTimeMillis()
            )
        )
        recordStatusTransition(itemId, TransferCanonicalStatus.WAITING.name)
        triggerQueueProcessing(isManualTrigger = true)
    }

    /**
     * Koordinator antrean terpusat yang mendukung 1 sampai 5 upload bersamaan (concurrency 1..5).
     * - Tidak pernah membuat executor atau thread pool baru per file (menggunakan CoroutineScope IO terpusat).
     * - Menangani perubahan pengaturan jumlah upload bersamaan & kecepatan secara dinamis saat antrean berjalan
     *   tanpa menghentikan atau mengulang upload yang sedang berlangsung.
     * - Ketika satu file selesai, slot kosong langsung digunakan oleh file berikutnya.
     */
    suspend fun processPendingQueue(
        isManualTrigger: Boolean = false,
        waitIfAlreadyRunning: Boolean = false
    ) {
        requestQueueRerun(isManualTrigger = isManualTrigger)
        if (queueMutex.isLocked && !waitIfAlreadyRunning && !isManualTrigger) return
        queueMutex.withLock {
            com.example.worker.SystemDiagnosticTracker.traceSuspendOperation(
                context = context,
                operationName = "QueueProcessing:processPendingQueue",
                componentName = "BackupOrchestrator",
                warnThresholdMs = 5_000L
            ) {
            var earliestNextRetryAt: Long? = null
            var completedInBatchCount = 0
            var failedInBatchCount = 0
            var processedAnyInBatch = false

            do {
                var effectiveManual = isManualTrigger || manualUpgradeRequested
                queueRerunRequested = false
                manualUpgradeRequested = false

                if (!effectiveManual && !preferences.getSnapshot().autoBackupEnabled) {
                    break
                }
                recoverInterruptedJobsIfNeeded()

                var botConfig = tokenStore.getBackupBotConfig()
                val currentConfig = botConfig
                // Pemulihan mandiri yang aman: HANYA jika tujuan SUDAH pernah diverifikasi oleh pengguna (verifiedAt > 0L)
                // namun status kesehatan sempat turun akibat gangguan jaringan sementara, cek ringan via getChat pada backupClient.
                // Jangan pernah memverifikasi otomatis tujuan baru yang belum diverifikasi pengguna (verifiedAt == 0L).
                if (currentConfig != null &&
                    currentConfig.token.isNotBlank() &&
                    currentConfig.verifiedChatId != 0L &&
                    currentConfig.verifiedAt > 0L &&
                    !currentConfig.isReadyForDispatch
                ) {
                    runCatching {
                        val chatCheck = backupClient.getChat(currentConfig.token, currentConfig.verifiedChatId)
                        if (chatCheck is TelegramApiResult.Success) {
                            tokenStore.updateBotHealthStatus(
                                isBackupBot = true,
                                isOk = true,
                                explicitStatus = com.example.security.BotConfigStatus.BERHASIL
                            )
                            botConfig = tokenStore.getBackupBotConfig()
                        }
                    }
                }
                if (botConfig == null || !botConfig.isReadyForDispatch) {
                    val pendingItemsOnGate = dao.getPendingItemsForWorker()
                    if (pendingItemsOnGate.isNotEmpty()) {
                        val reason = if (botConfig == null || botConfig.token.isBlank() || botConfig.verifiedChatId == 0L) {
                            "Backup Bot belum dikonfigurasi (Token / Chat ID kosong)"
                        } else {
                            "Tujuan backup belum diverifikasi (status: ${botConfig.resolvedStatus.displayLabel})"
                        }
                        for (pending in pendingItemsOnGate) {
                            if (pending.status in setOf(JobStatus.QUEUED.name, JobStatus.WAITING.name, JobStatus.PARTIAL.name) &&
                                pending.lastError != reason
                            ) {
                                dao.updateStatus(
                                    id = pending.id,
                                    status = pending.status,
                                    lastError = reason,
                                    permanent = false
                                )
                            }
                        }
                        logger.log(
                            level = "WARN",
                            category = "BACKUP",
                            title = "Antrean (${pendingItemsOnGate.size} File) Belum Dapat Diunggah",
                            message = "$reason. Silakan periksa pengaturan Backup Bot."
                        )
                    }
                    break
                }

                val attemptedIdsInWave = ConcurrentHashMap.newKeySet<String>()
                while (true) {
                    if (manualUpgradeRequested) {
                        effectiveManual = true
                        manualUpgradeRequested = false
                    }
                    if (!effectiveManual && !preferences.getSnapshot().autoBackupEnabled) {
                        break
                    }
                    val latestBotConfig = tokenStore.getBackupBotConfig()
                    if (latestBotConfig == null || !latestBotConfig.isReadyForDispatch) {
                        break
                    }

                    // Bersihkan referensi job yang sudah selesai
                    val finishedIds = activeItemJobs.entries.filter { !it.value.isActive }.map { it.key }
                    for (fid in finishedIds) {
                        activeItemJobs.remove(fid)
                    }

                    // Hormati jendela rate limit global HTTP 429 sebelum membuka slot baru
                    val rateLimitWaitMs = (globalRateLimitUntilMillis.get() - System.currentTimeMillis())
                    if (rateLimitWaitMs > 0L) {
                        delayProvider(rateLimitWaitMs.coerceAtMost(15_000L))
                    }

                    val snapshotSettings = preferences.getSnapshot()
                    val isLowMem = IntegrityChecker.isHeapMemoryConstrained()
                    val maxAllowedConcurrency = snapshotSettings.uploadSpeedMode.resolveEffectiveConcurrency(
                        userConfiguredConcurrency = snapshotSettings.maxConcurrentUploads,
                        isLowMemory = isLowMem,
                        isSlowConnection = false
                    ).coerceIn(1, 5)

                    val rawPendingItems = dao.getPendingItemsForWorker()
                    val now = System.currentTimeMillis()
                    // Urutkan seluruh antrean dari YANG TERBARU DAHULU HINGGA TERLAMA (createdAt DESC)
                    // sesuai instruksi pengguna, sehingga file/foto/video/musik yang baru saja dibuat
                    // langsung diunggah seketika ke Telegram tanpa harus menunggu antrean file-file lama.
                    // Bagian yang sedang berlangsung (PARTIAL / UPLOADING) tetap diprioritaskan agar tidak terulang dari nol.
                    val pendingItems = rawPendingItems.sortedWith(
                        compareBy<BackupItemEntity> { item ->
                            if (item.status in setOf(JobStatus.PARTIAL.name, JobStatus.UPLOADING.name, JobStatus.VERIFYING.name)) 0 else 1
                        }.thenByDescending { item ->
                            if (item.createdAt > 0L) item.createdAt else 0L
                        }.thenByDescending { it.id }
                    )

                    val hasRecentWaitingItem = pendingItems.any { candidate ->
                        !activeItemJobs.containsKey(candidate.id) &&
                            candidate.id !in attemptedIdsInWave &&
                            candidate.status != JobStatus.PAUSED.name &&
                            candidate.createdAt > 0L &&
                            (now - candidate.createdAt) in -60_000L..(15 * 60_000L)
                    }
                    val allActiveAreOldBacklog = activeItemJobs.isNotEmpty() && activeItemJobs.keys.all { activeId ->
                        val activeEntity = rawPendingItems.firstOrNull { it.id == activeId }
                            ?: dao.getItemById(activeId)
                        activeEntity != null &&
                            activeEntity.createdAt > 0L &&
                            (now - activeEntity.createdAt) > (15 * 60_000L)
                    }
                    val effectiveMaxConcurrency = if (hasRecentWaitingItem && allActiveAreOldBacklog) {
                        (maxAllowedConcurrency + 1).coerceAtMost(5)
                    } else {
                        maxAllowedConcurrency
                    }

                    // Jangan memulai item auto-backup baru selama pengguna sedang menonton/streaming pratinjau agar bandwidth 100% milik streaming
                    if (!effectiveManual && activeItemJobs.isEmpty() && pendingItems.isNotEmpty() &&
                        (activeUserPreviewCount.get() > 0 || backupClient.backgroundUploadYieldActive)
                    ) {
                        waitWhileBackgroundUploadShouldYield(isManualTrigger = false)
                        continue
                    }

                    // Isi semua slot kosong hingga batas concurrency yang dipilih pengguna (1..5),
                    // ditambah 1 jalur cepat (express slot) jika ada foto/file baru saat slot utama sedang mengunggah file lama.
                    while (activeItemJobs.size < effectiveMaxConcurrency) {
                        if (!effectiveManual && !preferences.getSnapshot().autoBackupEnabled) {
                            break
                        }
                        if (!effectiveManual && (activeUserPreviewCount.get() > 0 || backupClient.backgroundUploadYieldActive)) {
                            break
                        }
                        // Proteksi RAM/OOM: Jika sudah ada file besar yang sedang diunggah bersamaan dan memori mulai sempit,
                        // tunggu hingga salah satu slot selesai sebelum membuka slot baru.
                        if (activeItemJobs.isNotEmpty() && IntegrityChecker.isHeapMemoryConstrained()) {
                            break
                        }

                        val nextItem = pendingItems.firstOrNull { candidate ->
                            if (activeItemJobs.containsKey(candidate.id)) return@firstOrNull false
                            if (candidate.status == JobStatus.PAUSED.name) return@firstOrNull false

                            if (candidate.status == JobStatus.RETRY_WAIT.name &&
                                candidate.nextRetryAt != null &&
                                candidate.nextRetryAt > now
                            ) {
                                earliestNextRetryAt = earliestNextRetryAt?.coerceAtMost(candidate.nextRetryAt)
                                    ?: candidate.nextRetryAt
                                if (!effectiveManual ||
                                    globalRateLimitUntilMillis.get() > now ||
                                    candidate.id in attemptedIdsInWave
                                ) {
                                    return@firstOrNull false
                                }
                            }

                            if (candidate.id in attemptedIdsInWave) return@firstOrNull false

                            if (!effectiveManual &&
                                (candidate.status == JobStatus.FAILED_RETRYABLE.name || candidate.status == JobStatus.FAILED.name)
                            ) {
                                val maxRetries = snapshotSettings.uploadSpeedMode.maxRetryAttempts
                                val sameBotAndTarget = candidate.botId == latestBotConfig.effectiveBotId &&
                                    candidate.targetChatId == latestBotConfig.verifiedChatId
                                if (sameBotAndTarget && candidate.retryCount >= maxRetries) {
                                    return@firstOrNull false
                                }
                            }

                            if (!effectiveManual && candidate.status == JobStatus.WAITING_NETWORK.name) {
                                val policy = networkPolicyManager.evaluateUploadAllowed(
                                    snapshotSettings,
                                    candidate.sizeBytes,
                                    isManualTrigger = false
                                )
                                if (policy !is PolicyCheckResult.Allowed) {
                                    return@firstOrNull false
                                }
                            }

                            true
                        } ?: break

                        attemptedIdsInWave.add(nextItem.id)
                        processedAnyInBatch = true
                        recordStatusTransition(nextItem.id, TransferCanonicalStatus.WAITING.name)

                        val slotManualFlag = effectiveManual
                        val job = scope.launch {
                            val currentActive = activeUploadSlotCounter.incrementAndGet()
                            maxConcurrentObservedAtomic.updateAndGet { prev -> maxOf(prev, currentActive) }
                            synchronized(diagnosticHistoryLock) {
                                concurrencySlotHistory.add(currentActive)
                                while (concurrencySlotHistory.size > 200) {
                                    concurrencySlotHistory.removeAt(0)
                                }
                            }
                            com.example.worker.SystemDiagnosticTracker.recordActiveConcurrency(
                                context = context,
                                componentName = "BackupOrchestrator",
                                activeWorkers = com.example.worker.SystemDiagnosticTracker.currentActiveWorkersCount(),
                                activeCoroutines = currentActiveCoroutinesCount()
                            )
                            try {
                                executeSingleBackupJob(nextItem.id, isManualTrigger = slotManualFlag)
                                val finishedItem = dao.getItemById(nextItem.id)
                                if (finishedItem?.status == JobStatus.COMPLETED.name) {
                                    completedInBatchCount++
                                } else if (finishedItem?.status in setOf(
                                        JobStatus.FAILED_RETRYABLE.name,
                                        JobStatus.FAILED_PERMANENT.name,
                                        JobStatus.FAILED.name,
                                        JobStatus.RETRY_WAIT.name
                                    )
                                ) {
                                    failedInBatchCount++
                                }

                                // Terapkan jeda antar-file sesuai mode Kecepatan Upload terbaru jika masih ada item berikutnya
                                val remainingPending = dao.getPendingItemsForWorker().any {
                                    it.id !in attemptedIdsInWave &&
                                        !activeItemJobs.containsKey(it.id) &&
                                        it.status != JobStatus.PAUSED.name
                                }
                                if (remainingPending) {
                                    val latestPrefs = preferences.getSnapshot()
                                    if (slotManualFlag || latestPrefs.autoBackupEnabled) {
                                        val liveSpeedMode = latestPrefs.uploadSpeedMode
                                        if (finishedItem?.status == JobStatus.COMPLETED.name) {
                                            synchronized(diagnosticHistoryLock) {
                                                recordedPacingHistory.add(
                                                    PacingEvent(
                                                        mode = liveSpeedMode,
                                                        delayMs = liveSpeedMode.interItemDelayMs,
                                                        stage = "INTER_ITEM"
                                                    )
                                                )
                                                while (recordedPacingHistory.size > 200) {
                                                    recordedPacingHistory.removeAt(0)
                                                }
                                            }
                                            delayProvider(liveSpeedMode.interItemDelayMs)
                                        }
                                    }
                                }
                            } finally {
                                activeUploadSlotCounter.decrementAndGet()
                                activeItemJobs.remove(nextItem.id)
                                clearActiveTransfer(nextItem.id)
                                slotWakeupChannel.trySend(Unit)
                            }
                        }
                        activeItemJobs[nextItem.id] = job
                    }

                    refreshAndroidTransferProgressNotification(forceUpdate = false)

                    if (activeItemJobs.isEmpty()) {
                        break
                    }

                    // Tunggu hingga salah satu slot selesai atau ada perubahan konfigurasi concurrency/antrean baru
                    withTimeoutOrNull(200L) {
                        slotWakeupChannel.receive()
                    }
                }

                // Pastikan semua pekerjaan aktif pada gelombang ini selesai sebelum memeriksa gelombang berikutnya
                val remainingActive = activeItemJobs.values.toList()
                for (activeJob in remainingActive) {
                    runCatching { activeJob.join() }
                }
                activeItemJobs.clear()
            } while (queueRerunRequested || (dao.getPendingItemsForWorker().any {
                it.status in setOf(
                    JobStatus.QUEUED.name,
                    JobStatus.WAITING.name,
                    JobStatus.PARTIAL.name,
                    JobStatus.UPLOADING.name,
                    JobStatus.NOT_BACKED_UP.name
                ) || (it.status == JobStatus.RETRY_WAIT.name && (it.nextRetryAt == null || it.nextRetryAt <= System.currentTimeMillis()))
            } && (isManualTrigger || preferences.getSnapshot().autoBackupEnabled)))

            if (processedAnyInBatch && activeItemJobs.isEmpty()) {
                runCatching {
                    val completionTitle = if (failedInBatchCount == 0) {
                        "Transfer Selesai ($completedInBatchCount file berhasil)"
                    } else {
                        "Transfer Selesai ($completedInBatchCount berhasil, $failedInBatchCount tertunda/gagal)"
                    }
                    val completionBody = if (failedInBatchCount == 0) {
                        "Seluruh $completedInBatchCount file dalam antrean telah diverifikasi dan selesai."
                    } else {
                        "$completedInBatchCount file selesai, $failedInBatchCount file memerlukan perhatian/jadwal ulang."
                    }
                    BackupForegroundService.postCompletionNotification(
                        context = context,
                        title = completionTitle,
                        content = completionBody,
                        completedFilesCount = completedInBatchCount,
                        failedFilesCount = failedInBatchCount
                    )
                    if (!hasActiveTransfersOrDownloads()) {
                        BackupForegroundService.notifyTransferQueueDrained(
                            context = context,
                            reason = "Seluruh antrean transfer selesai ($completedInBatchCount berhasil, $failedInBatchCount gagal/tertunda)"
                        )
                    }
                    if (!BackupForegroundService.isServiceCurrentlyForeground) {
                        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
                        nm?.cancel(BackupForegroundService.NOTIFICATION_ID)
                    }
                }
            } else if (activeItemJobs.isEmpty() && !hasActiveTransfersOrDownloads()) {
                BackupForegroundService.notifyTransferQueueDrained(
                    context = context,
                    reason = "Tidak ada transfer aktif yang tersisa"
                )
                if (!BackupForegroundService.isServiceCurrentlyForeground) {
                    runCatching {
                        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
                        nm?.cancel(BackupForegroundService.NOTIFICATION_ID)
                    }
                }
            }

            scope.launch(Dispatchers.IO) {
                runCatching { logger.flushPendingLogsToTelegram() }
            }

            val remainingRetryTimes = dao.getPendingItemsForWorker().mapNotNull { item ->
                if (item.status == JobStatus.RETRY_WAIT.name) item.nextRetryAt else null
            }
            val nextRetryTime = listOfNotNull(earliestNextRetryAt, remainingRetryTimes.minOrNull()).minOrNull()
            if (nextRetryTime != null && (isManualTrigger || preferences.getSnapshot().autoBackupEnabled)) {
                val waitMs = (nextRetryTime - System.currentTimeMillis()).coerceIn(100L, 60_000L)
                scheduledRetryWakeupJob?.cancel()
                scheduledRetryWakeupJob = scope.launch {
                    delayProvider(waitMs)
                    val nowAfterDelay = System.currentTimeMillis()
                    if (nowAfterDelay >= nextRetryTime && (isManualTrigger || preferences.getSnapshot().autoBackupEnabled)) {
                        triggerQueueProcessing(isManualTrigger = isManualTrigger)
                    }
                }
                if (!isManualTrigger &&
                    !BackupForegroundService.isServiceCurrentlyForeground &&
                    !BackupForegroundService.isAppProcessInForeground(context) &&
                    !BackupSyncWorker.isWorkerCurrentlyActiveInMemory(BackupSyncWorker.WORK_PENDING_RECOVERY)
                ) {
                    BackupSyncWorker.scheduleDelayedRetryRecoveryIfNeeded(
                        context = context,
                        fromWorkerWorkId = null,
                        triggerSource = "ORCHESTRATOR_RETRY_WAIT"
                    )
                }
            }
            }
        }
    }

    suspend fun retryJob(itemId: String) {
        val item = dao.getItemById(itemId) ?: return
        dao.upsertItem(
            item.copy(
                status = JobStatus.QUEUED.name,
                lastError = null,
                errorPermanent = false,
                nextRetryAt = null,
                updatedAt = System.currentTimeMillis()
            )
        )
        recordStatusTransition(itemId, TransferCanonicalStatus.WAITING.name)
        logger.log("INFO", "BACKUP", "Mengulang Pekerjaan: ${item.displayName}", "Dijadwalkan ulang oleh pengguna.")
        triggerQueueProcessing(isManualTrigger = true)
    }

    suspend fun cancelJob(itemId: String) {
        activeItemJobs[itemId]?.cancel()
        activeItemJobs.remove(itemId)
        clearActiveTransfer(itemId)
        slotWakeupChannel.trySend(Unit)
        val item = dao.getItemById(itemId) ?: return
        if (item.status != JobStatus.COMPLETED.name && item.status != JobStatus.RESTORED.name) {
            dao.updateStatus(
                id = itemId,
                status = JobStatus.CANCELED.name,
                lastError = "Dibatalkan oleh pengguna.",
                permanent = false
            )
            logger.log("WARN", "BACKUP", "Pekerjaan Dibatalkan: ${item.displayName}", "Proses dihentikan dengan aman.")
        }
    }

    private fun isMediaStoreUriPending(uri: Uri): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || uri.authority != MediaStore.AUTHORITY) {
            return false
        }
        return runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.IS_PENDING),
                null,
                null,
                null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@use false
                val idx = cursor.getColumnIndex(MediaStore.MediaColumns.IS_PENDING)
                idx >= 0 && !cursor.isNull(idx) && cursor.getInt(idx) == 1
            } ?: false
        }.getOrDefault(false)
    }

    private fun isMissingLocalSourceThrowable(throwable: Throwable?): Boolean {
        var current = throwable
        var depth = 0
        while (current != null && depth < 6) {
            if (current is java.io.FileNotFoundException) return true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && current is java.nio.file.NoSuchFileException) {
                return true
            }
            val msg = current.message?.lowercase().orEmpty()
            if (msg.contains("no item at") ||
                msg.contains("enoent") ||
                msg.contains("no such file") ||
                msg.contains("file sumber tidak dapat diakses") ||
                msg.contains("does not exist") ||
                msg.contains("open failed: enoent")
            ) {
                return true
            }
            current = current.cause
            depth++
        }
        return false
    }

    internal suspend fun executeSingleBackupJob(itemId: String, isManualTrigger: Boolean) = withContext(Dispatchers.IO) {
        var item = dao.getItemById(itemId) ?: return@withContext
        if (!isManualTrigger && !preferences.getSnapshot().autoBackupEnabled) {
            val pausedStatus = if (item.uploadedParts > 0) JobStatus.PARTIAL.name else JobStatus.QUEUED.name
            dao.updateStatus(
                id = itemId,
                status = pausedStatus,
                lastError = "Auto Backup dimatikan.",
                permanent = false
            )
            return@withContext
        }

        val botConfig = tokenStore.getBackupBotConfig()
        if (botConfig == null || botConfig.token.isBlank() || botConfig.verifiedChatId == 0L) {
            val reason = "Backup Bot atau ID tujuan belum dikonfigurasi (BELUM DIKONFIGURASI)."
            dao.updateStatus(
                id = itemId,
                status = JobStatus.FAILED_PERMANENT.name,
                lastError = reason,
                permanent = true
            )
            if (!isManualTrigger) {
                com.example.worker.SystemDiagnosticTracker.record(
                    context,
                    eventType = "AUTO_UPLOAD_FAILED",
                    componentName = "BackupOrchestrator",
                    status = "BOT_NOT_CONFIGURED",
                    details = "Auto upload gagal untuk ${item.displayName}: $reason"
                )
            }
            return@withContext
        }

        if (!botConfig.isReadyForDispatch) {
            val reason = "Tujuan Backup (${botConfig.verifiedChatId}) berstatus ${botConfig.resolvedStatus.displayLabel}. Wajib Verifikasi Tujuan terlebih dahulu."
            dao.updateStatus(
                id = itemId,
                status = JobStatus.FAILED_RETRYABLE.name,
                lastError = reason,
                permanent = false
            )
            if (!isManualTrigger) {
                com.example.worker.SystemDiagnosticTracker.record(
                    context,
                    eventType = "AUTO_UPLOAD_FAILED",
                    componentName = "BackupOrchestrator",
                    status = "BOT_NOT_VERIFIED",
                    details = "Auto upload gagal untuk ${item.displayName}: $reason"
                )
            }
            return@withContext
        }

        // Prevent mixing file_id or split parts across different bots or different target chat IDs
        val botChanged = item.botId != 0L && item.botId != botConfig.effectiveBotId
        val targetChanged = item.targetChatId != 0L && item.targetChatId != botConfig.verifiedChatId
        if (botChanged || targetChanged || item.botId == 0L || item.targetChatId == 0L) {
            if (item.uploadedParts > 0 && (botChanged || targetChanged)) {
                dao.deletePartsForItem(itemId)
            }
            val updatedItem = item.copy(
                botId = botConfig.effectiveBotId,
                targetChatId = botConfig.verifiedChatId,
                uploadedParts = if (botChanged || targetChanged) 0 else item.uploadedParts,
                uploadedBytes = if (botChanged || targetChanged) 0L else item.uploadedBytes,
                updatedAt = System.currentTimeMillis()
            )
            dao.upsertItem(updatedItem)
            item = updatedItem
        }

        val settings = preferences.getSnapshot()
        when (val policy = networkPolicyManager.evaluateUploadAllowed(settings, item.sizeBytes, isManualTrigger)) {
            is PolicyCheckResult.BlockedByNetwork -> {
                dao.updateStatus(
                    id = itemId,
                    status = JobStatus.WAITING_NETWORK.name,
                    lastError = policy.reason,
                    permanent = false
                )
                return@withContext
            }
            is PolicyCheckResult.BlockedByDeviceState -> {
                dao.updateStatus(
                    id = itemId,
                    status = JobStatus.WAITING_NETWORK.name,
                    lastError = policy.reason,
                    permanent = false
                )
                return@withContext
            }
            PolicyCheckResult.Allowed -> Unit
        }

        val sourceUri = Uri.parse(item.sourceUri)
        val maxPartBytes = settings.chunkSizeMiB.toLong() * 1024L * 1024L
        val jobStartedAtMillis = System.currentTimeMillis()

        // Jika file MediaStore sedang IS_PENDING == 1 (mis. screenshot/unduhan masih ditulis sistem),
        // tunda aman ke RETRY_WAIT tanpa menandai gagal permanen atau menghitung sebagai error.
        if (isMediaStoreUriPending(sourceUri)) {
            dao.upsertItem(
                item.copy(
                    status = JobStatus.RETRY_WAIT.name,
                    nextRetryAt = System.currentTimeMillis() + 8_000L,
                    lastError = "File masih dalam proses penulisan sistem (IS_PENDING). Menunggu selesai...",
                    errorPermanent = false,
                    updatedAt = System.currentTimeMillis()
                )
            )
            return@withContext
        }

        // Jika file lokal sudah dihapus oleh pengguna (misal saat offline setelah masuk antrean),
        // hentikan segera secara permanen agar tidak mengulang kegagalan FileNotFoundException tanpa batas.
        val existingSavedParts = dao.getPartsForItem(itemId)
        val allPartsAlreadyOnTelegram = item.totalParts > 0 &&
            existingSavedParts.count { it.telegramFileId.isNotBlank() && it.partSizeBytes > 0L } >= item.totalParts
        if (!allPartsAlreadyOnTelegram && !isOriginalLocalFilePresent(item)) {
            if (item.uploadedParts == 0) {
                dao.deletePartsForItem(itemId)
            }
            val missingReason = "File sumber sudah dihapus atau tidak tersedia lagi di perangkat sebelum pencadangan selesai."
            dao.upsertItem(
                item.copy(
                    status = JobStatus.FAILED_PERMANENT.name,
                    lastError = missingReason,
                    errorPermanent = true,
                    nextRetryAt = null,
                    updatedAt = System.currentTimeMillis()
                )
            )
            recordStatusTransition(itemId, TransferCanonicalStatus.FAILED.name)
            logger.log("WARN", "BACKUP", "File Tidak Tersedia: ${item.displayName}", missingReason)
            return@withContext
        }

        // Jangan memulai pemrosesan/persiapan file auto-backup saat pengguna sedang menonton pratinjau streaming
        if (!isManualTrigger && (activeUserPreviewCount.get() > 0 || backupClient.backgroundUploadYieldActive)) {
            waitWhileBackgroundUploadShouldYield(isManualTrigger = false)
            if (!preferences.getSnapshot().autoBackupEnabled) {
                return@withContext
            }
        }

        // Segera tandai UPLOADING dan publikasikan transfer aktif di dalam blok try/finally
        // agar jika terjadi pembatalan atau error di tahap mana pun, slot aktif dijamin dibersihkan.
        dao.updateStatus(itemId, JobStatus.UPLOADING.name, lastError = null)
        item = item.copy(status = JobStatus.UPLOADING.name, lastError = null)
        recordStatusTransition(itemId, TransferCanonicalStatus.UPLOADING.name)
        if (!isManualTrigger) {
            com.example.worker.SystemDiagnosticTracker.record(
                context,
                eventType = "AUTO_UPLOAD_STARTED",
                componentName = "BackupOrchestrator",
                status = "STARTED",
                details = "Auto upload dimulai: ${item.displayName} (${item.sizeBytes} bytes)"
            )
        }
        emitTransferProgress(
            item = item,
            currentPart = (item.uploadedParts + 1).coerceAtLeast(1),
            totalParts = item.totalParts.coerceAtLeast(1),
            transferredBytes = item.uploadedBytes.coerceAtLeast(0L),
            statusNote = "Menyiapkan bagian ${(item.uploadedParts + 1).coerceAtLeast(1)}/${item.totalParts.coerceAtLeast(1)}...",
            operationType = TransferOperationType.UPLOAD,
            canonicalStatus = TransferCanonicalStatus.UPLOADING,
            startedAtMillis = jobStartedAtMillis,
            speedMode = settings.uploadSpeedMode,
            force = true
        )

        try {
            // Hanya baca ukuran penuh terlebih dahulu jika ukuran file benar-benar belum diketahui (<= 0 byte).
            // Jika ukuran sudah diketahui dari MediaStore/FileDescriptor, JANGAN membaca seluruh file di awal
            // agar file video/besar langsung masuk ke tahap pengiriman bagian 1 tanpa macet di validasi awal!
            if (item.sizeBytes <= 0L) {
                val resolvedStatSize = runCatching {
                    context.contentResolver.openFileDescriptor(sourceUri, "r")?.use { it.statSize }
                }.getOrNull()?.takeIf { it > 0L } ?: runCatching {
                    if (sourceUri.scheme == "file") sourceUri.path?.let { File(it).length() } else null
                }.getOrNull()?.takeIf { it > 0L } ?: 0L

                if (resolvedStatSize > 0L) {
                    val calculatedParts = FileSplitter.calculateParts(resolvedStatSize, maxPartBytes)
                    val updated = item.copy(
                        status = JobStatus.UPLOADING.name,
                        sizeBytes = resolvedStatSize,
                        totalParts = calculatedParts.size,
                        updatedAt = System.currentTimeMillis()
                    )
                    dao.upsertItem(updated)
                    item = updated
                } else {
                    val computed = runCatching {
                        IntegrityChecker.computeSha256AndSize(context, sourceUri)
                    }.getOrNull()
                    if (computed != null) {
                        val (computedSha, computedSize) = computed
                        val resolvedSize = if (computedSize > 0L) computedSize else item.sizeBytes
                        val calculatedParts = FileSplitter.calculateParts(resolvedSize, maxPartBytes)
                        val updated = item.copy(
                            status = JobStatus.UPLOADING.name,
                            sha256 = computedSha,
                            sizeBytes = resolvedSize,
                            totalParts = calculatedParts.size,
                            updatedAt = System.currentTimeMillis()
                        )
                        dao.upsertItem(updated)
                        item = updated
                    }
                }
            }

            if (item.sizeBytes <= 0L) {
                dao.updateStatus(
                    id = itemId,
                    status = JobStatus.FAILED_PERMANENT.name,
                    lastError = "Berkas berukuran 0 byte atau tidak dapat diakses dari penyimpanan.",
                    permanent = true
                )
                recordStatusTransition(itemId, TransferCanonicalStatus.FAILED.name)
                logger.log("ERROR", "BACKUP", "File Tidak Valid: ${item.displayName}", "Ukuran file 0 byte atau stream tidak dapat dibaca.")
                return@withContext
            }

            var sizeResyncAttempt = 0
            var partSpecs = FileSplitter.calculateParts(item.sizeBytes, maxPartBytes)
            val existingParts = dao.getPartsForItem(itemId).associateBy { it.partIndex }
            val verifiedPartsByIndex = existingParts.toMutableMap()

            class AbortPartUploadException(val apiError: TelegramApiResult.Error) : RuntimeException(apiError.description)
            class AbortJobEarlyException(message: String) : RuntimeException(message)

            val initialCompletedBytes = existingParts.values.sumOf { it.partSizeBytes }
            val speedTracker = TransferSpeedTracker().apply { onStart(initialCompletedBytes) }
            var streamingFullFileDigest = if (item.sha256.isBlank() && existingParts.isEmpty() && partSpecs.size > 1) {
                java.security.MessageDigest.getInstance("SHA-256")
            } else {
                null
            }
            var hasLoggedUploadStart = false

            resyncLoop@ while (true) {
                var needsSizeResyncRestart = false
                val pendingSpecs = partSpecs.filter { !verifiedPartsByIndex.containsKey(it.partIndex) }
                val initialSpeedMode = preferences.getSnapshot().uploadSpeedMode
                val canParallelizeParts = pendingSpecs.size > 1 &&
                    initialSpeedMode != UploadSpeedMode.LAMBAT &&
                    activeUploadSlotCounter.get() <= 1 &&
                    !IntegrityChecker.isHeapMemoryConstrained() &&
                    IntegrityChecker.hasEnoughFreeDiskSpace(
                        File(context.cacheDir, "backup_staging").apply { mkdirs() },
                        maxPartBytes * 2
                    )
                val partUploadPermits = if (canParallelizeParts) 2 else 1
                val partUploadSemaphore = Semaphore(partUploadPermits)
                val partProgressMap = ConcurrentHashMap<Int, Long>().apply {
                    verifiedPartsByIndex.forEach { (idx, part) -> put(idx, part.partSizeBytes) }
                }
                val partDbMutex = Mutex()
                val stagedFilesToCleanup = ConcurrentHashMap.newKeySet<File>()

                try {
                    coroutineScope {
                        val partJobs = ArrayList<Deferred<Unit>>(pendingSpecs.size)
                        for (spec in pendingSpecs) {
                            coroutineContext.ensureActive()
                            partUploadSemaphore.acquire()

                            var permitTransferredToJob = false
                            try {
                                // Jika slot lain menerima HTTP 429 retry_after, hormati jeda rate limit global terlebih dahulu
                                val globalWaitMs = globalRateLimitUntilMillis.get() - System.currentTimeMillis()
                                if (globalWaitMs > 0L) {
                                    delayProvider(globalWaitMs.coerceAtMost(15_000L))
                                }

                                // Beri prioritas bandwidth penuh & I/O penyimpanan penuh untuk pratinjau foto/video/musik yang sedang dibuka
                                // dengan menjeda antrean bagian baru untuk auto-backup hingga pratinjau selesai/ditutup.
                                if (!isManualTrigger && (activeUserPreviewCount.get() > 0 || backupClient.backgroundUploadYieldActive)) {
                                    emitTransferProgress(
                                        item = item,
                                        currentPart = spec.partIndex,
                                        totalParts = spec.totalParts,
                                        transferredBytes = partProgressMap.values.sum(),
                                        statusNote = "Menunggu pratinjau media selesai...",
                                        operationType = TransferOperationType.UPLOAD,
                                        canonicalStatus = TransferCanonicalStatus.UPLOADING,
                                        startedAtMillis = jobStartedAtMillis,
                                        speedMode = preferences.getSnapshot().uploadSpeedMode,
                                        measuredSpeedBytesPerSec = 0L,
                                        force = true
                                    )
                                    waitWhileBackgroundUploadShouldYield(isManualTrigger = false)
                                } else {
                                    var previewYieldRounds = 0
                                    while ((activeUserPreviewCount.get() > 0 || backupClient.backgroundUploadYieldActive) && previewYieldRounds < 40) {
                                        coroutineContext.ensureActive()
                                        previewYieldRounds++
                                        delayProvider(250L)
                                    }
                                }

                                val liveSettings = preferences.getSnapshot()
                                if (!isManualTrigger && !liveSettings.autoBackupEnabled) {
                                    val pausedStatus = if (verifiedPartsByIndex.isNotEmpty()) JobStatus.PARTIAL.name else JobStatus.QUEUED.name
                                    dao.updateStatus(
                                        id = itemId,
                                        status = pausedStatus,
                                        lastError = "Dijeda karena Auto Backup dimatikan oleh pengguna.",
                                        permanent = false
                                    )
                                    recordStatusTransition(itemId, TransferCanonicalStatus.PAUSED.name)
                                    logger.log(
                                        level = "INFO",
                                        category = "BACKUP",
                                        title = "Upload Dijeda: ${item.displayName}",
                                        message = "Auto Backup dimatikan saat proses sedang berjalan."
                                    )
                                    throw AbortJobEarlyException("Auto Backup dimatikan oleh pengguna.")
                                }

                                val liveBotConfig = tokenStore.getBackupBotConfig()
                                if (liveBotConfig == null ||
                                    !liveBotConfig.isReadyForDispatch ||
                                    liveBotConfig.botId != botConfig.botId ||
                                    liveBotConfig.verifiedChatId != botConfig.verifiedChatId
                                ) {
                                    dao.updateStatus(
                                        id = itemId,
                                        status = JobStatus.FAILED_RETRYABLE.name,
                                        lastError = "Tujuan backup berubah atau belum diverifikasi ulang saat antrean berjalan. Pengiriman dihentikan demi keamanan.",
                                        permanent = false
                                    )
                                    recordStatusTransition(itemId, TransferCanonicalStatus.FAILED.name)
                                    logger.log(
                                        level = "WARN",
                                        category = "BACKUP",
                                        title = "Pengiriman Dihentikan: Perubahan Tujuan Terdeteksi",
                                        message = "File '${item.displayName}' dijeda karena ID tujuan backup berubah dan wajib diverifikasi ulang."
                                    )
                                    throw AbortJobEarlyException("Tujuan backup berubah saat transfer.")
                                }

                                when (val livePolicy = networkPolicyManager.evaluateUploadAllowed(liveSettings, item.sizeBytes, isManualTrigger = isManualTrigger)) {
                                    is PolicyCheckResult.BlockedByNetwork -> {
                                        dao.updateStatus(
                                            id = itemId,
                                            status = JobStatus.WAITING_NETWORK.name,
                                            lastError = livePolicy.reason,
                                            permanent = false
                                        )
                                        recordStatusTransition(itemId, TransferCanonicalStatus.PAUSED.name)
                                        logger.log("WARN", "NETWORK", "Upload Dijeda: ${item.displayName}", livePolicy.reason)
                                        throw AbortJobEarlyException(livePolicy.reason)
                                    }
                                    is PolicyCheckResult.BlockedByDeviceState -> {
                                        if (!isManualTrigger) {
                                            dao.updateStatus(
                                                id = itemId,
                                                status = JobStatus.WAITING_NETWORK.name,
                                                lastError = livePolicy.reason,
                                                permanent = false
                                            )
                                            recordStatusTransition(itemId, TransferCanonicalStatus.PAUSED.name)
                                            throw AbortJobEarlyException(livePolicy.reason)
                                        }
                                    }
                                    PolicyCheckResult.Allowed -> Unit
                                }

                                val currentSpeedMode = liveSettings.uploadSpeedMode
                                if (!hasLoggedUploadStart) {
                                    hasLoggedUploadStart = true
                                    logger.log(
                                        level = "INFO",
                                        category = "UPLOAD",
                                        title = "Proses Upload Dimulai: ${item.displayName}",
                                        message = "Ukuran: ${formatBytes(item.sizeBytes)} (${spec.totalParts} bagian, Mode ${currentSpeedMode.label})."
                                    )
                                }

                                val liveSoFar = partProgressMap.values.sum()
                                emitTransferProgress(
                                    item = item,
                                    currentPart = spec.partIndex,
                                    totalParts = spec.totalParts,
                                    transferredBytes = liveSoFar,
                                    statusNote = "Menyiapkan bagian ${spec.partIndex}/${spec.totalParts} (Mode ${currentSpeedMode.label})...",
                                    operationType = TransferOperationType.UPLOAD,
                                    canonicalStatus = TransferCanonicalStatus.UPLOADING,
                                    startedAtMillis = jobStartedAtMillis,
                                    speedMode = currentSpeedMode,
                                    measuredSpeedBytesPerSec = speedTracker.currentSpeed(),
                                    force = true
                                )

                                val materialized: MaterializedPartFile = try {
                                    FileSplitter.materializeSinglePart(
                                        context = context,
                                        sourceUri = sourceUri,
                                        itemId = item.id,
                                        originalFileName = item.displayName,
                                        spec = spec,
                                        fullFileDigest = streamingFullFileDigest,
                                        bufferSizeBytes = currentSpeedMode.ioBufferSizeBytes,
                                        onProgressBytes = { stagedBytes ->
                                            val curTransferred = partProgressMap.values.sum()
                                            emitTransferProgress(
                                                item = item,
                                                currentPart = spec.partIndex,
                                                totalParts = spec.totalParts,
                                                transferredBytes = curTransferred,
                                                statusNote = "Menyiapkan bagian ${spec.partIndex}/${spec.totalParts} (${formatBytes(stagedBytes)}/${formatBytes(spec.lengthBytes)})...",
                                                operationType = TransferOperationType.UPLOAD,
                                                canonicalStatus = TransferCanonicalStatus.UPLOADING,
                                                startedAtMillis = jobStartedAtMillis,
                                                speedMode = currentSpeedMode,
                                                measuredSpeedBytesPerSec = speedTracker.currentSpeed()
                                            )
                                        }
                                    )
                                } catch (sizeErr: SourceFileSizeMismatchException) {
                                    if (isMediaStoreUriPending(sourceUri)) {
                                        dao.upsertItem(
                                            item.copy(
                                                status = JobStatus.RETRY_WAIT.name,
                                                nextRetryAt = System.currentTimeMillis() + 8_000L,
                                                lastError = "File sedang diperbarui sistem (IS_PENDING). Menunggu penulisan selesai...",
                                                errorPermanent = false,
                                                updatedAt = System.currentTimeMillis()
                                            )
                                        )
                                        throw AbortJobEarlyException("IS_PENDING")
                                    }
                                    if (!isOriginalLocalFilePresent(item)) {
                                        if (item.uploadedParts == 0) {
                                            dao.deletePartsForItem(itemId)
                                        }
                                        val deletedReason = "File sumber sudah dihapus atau tidak tersedia lagi di perangkat saat pembacaan."
                                        dao.upsertItem(
                                            item.copy(
                                                status = JobStatus.FAILED_PERMANENT.name,
                                                lastError = deletedReason,
                                                errorPermanent = true,
                                                nextRetryAt = null,
                                                updatedAt = System.currentTimeMillis()
                                            )
                                        )
                                        recordStatusTransition(itemId, TransferCanonicalStatus.FAILED.name)
                                        logger.log("WARN", "BACKUP", "File Hilang Saat Dibaca: ${item.displayName}", deletedReason)
                                        throw AbortJobEarlyException(deletedReason)
                                    }
                                    if (sizeResyncAttempt < 2) {
                                        sizeResyncAttempt++
                                        val remeasured = runCatching {
                                            IntegrityChecker.computeSha256AndSize(context, sourceUri)
                                        }.getOrNull()
                                        if (remeasured != null && remeasured.second > 0L) {
                                            val (newSha, newSize) = remeasured
                                            val limitCheck = UniversalFileFormatResolver.validateSizeAgainstTelegramLimits(
                                                fileSizeBytes = newSize,
                                                chunkSizeMiB = settings.chunkSizeMiB
                                            )
                                            if (limitCheck.isFailure) {
                                                throw IllegalStateException(
                                                    limitCheck.exceptionOrNull()?.message
                                                        ?: "Ukuran baru file '${item.displayName}' melebihi batas Telegram Bot API."
                                                )
                                            }
                                            dao.deletePartsForItem(itemId)
                                            val newSpecs = FileSplitter.calculateParts(newSize, maxPartBytes)
                                            item = item.copy(
                                                sizeBytes = newSize,
                                                sha256 = newSha,
                                                totalParts = newSpecs.size,
                                                uploadedParts = 0,
                                                uploadedBytes = 0L,
                                                lastError = null,
                                                errorPermanent = false,
                                                updatedAt = System.currentTimeMillis()
                                            )
                                            dao.upsertItem(item)
                                            partSpecs = newSpecs
                                            verifiedPartsByIndex.clear()
                                            streamingFullFileDigest = null
                                            logger.log(
                                                level = "INFO",
                                                category = "BACKUP",
                                                title = "Sinkronisasi Ukuran File: ${item.displayName}",
                                                message = "Ukuran file diperbarui otomatis menjadi ${formatBytes(newSize)} sebelum upload."
                                            )
                                            delayProvider(250L)
                                            needsSizeResyncRestart = true
                                            partJobs.forEach { it.cancel() }
                                            break
                                        }
                                    }
                                    throw sizeErr
                                }

                                if (materialized.isTempStagingFile) {
                                    stagedFilesToCleanup.add(materialized.file)
                                }

                                if (item.sha256.isBlank()) {
                                    if (spec.totalParts == 1) {
                                        val updatedWithSha = item.copy(
                                            sha256 = materialized.sha256,
                                            updatedAt = System.currentTimeMillis()
                                        )
                                        dao.upsertItem(updatedWithSha)
                                        item = updatedWithSha
                                    } else if (spec.partIndex == spec.totalParts && streamingFullFileDigest != null) {
                                        val fullShaHex = IntegrityChecker.bytesToHex(streamingFullFileDigest.digest())
                                        val updatedWithSha = item.copy(
                                            sha256 = fullShaHex,
                                            updatedAt = System.currentTimeMillis()
                                        )
                                        dao.upsertItem(updatedWithSha)
                                        item = updatedWithSha
                                    }
                                }

                                val partJob = async {
                                    try {
                                        val effectiveShaForCaption = item.sha256.ifBlank { materialized.sha256 }
                                        val caption = buildString {
                                            appendLine("📦 GFAR Backup v1")
                                            appendLine("Nama: ${item.displayName}")
                                            if (spec.totalParts > 1) {
                                                appendLine("Bagian: ${spec.partIndex}/${spec.totalParts}")
                                                appendLine("SHA256 Bagian: ${materialized.sha256.take(16)}...")
                                            }
                                            appendLine("SHA256 Asli: ${effectiveShaForCaption.take(16)}...")
                                            appendLine("Ukuran Asli: ${formatBytes(item.sizeBytes)}")
                                        }

                                        val uploadFileName = if (spec.totalParts == 1) {
                                            item.displayName
                                        } else {
                                            "%s.part%03dof%03d".format(item.displayName, spec.partIndex, spec.totalParts)
                                        }

                                        emitTransferProgress(
                                            item = item,
                                            currentPart = spec.partIndex,
                                            totalParts = spec.totalParts,
                                            transferredBytes = partProgressMap.values.sum(),
                                            statusNote = "Mengunggah bagian ${spec.partIndex}/${spec.totalParts} (Mode ${currentSpeedMode.label})...",
                                            operationType = TransferOperationType.UPLOAD,
                                            canonicalStatus = TransferCanonicalStatus.UPLOADING,
                                            startedAtMillis = jobStartedAtMillis,
                                            speedMode = currentSpeedMode,
                                            measuredSpeedBytesPerSec = speedTracker.currentSpeed(),
                                            force = true
                                        )

                                        backupClient.applySpeedMode(currentSpeedMode)
                                        if (spec.partIndex == 1 && initialCompletedBytes == 0L) {
                                            speedTracker.onStart(0L)
                                        }
                                        val uploadRes = backupClient.sendDocumentFile(
                                            token = liveBotConfig.token,
                                            chatId = liveBotConfig.verifiedChatId,
                                            file = materialized.file,
                                            uploadFileName = uploadFileName,
                                            mimeType = item.mimeType,
                                            caption = caption,
                                            onProgressBytes = { partSentBytes ->
                                                partProgressMap[spec.partIndex] = partSentBytes
                                                val liveTotalBytes = partProgressMap.values.sum().let { sum ->
                                                    if (item.sizeBytes > 0L) sum.coerceAtMost(item.sizeBytes) else sum.coerceAtLeast(0L)
                                                }
                                                val liveSpeedBps = speedTracker.onBytesTransferred(liveTotalBytes)
                                                emitTransferProgress(
                                                    item = item,
                                                    currentPart = spec.partIndex,
                                                    totalParts = spec.totalParts,
                                                    transferredBytes = liveTotalBytes,
                                                    statusNote = "Mengunggah bagian ${spec.partIndex}/${spec.totalParts} (Mode ${currentSpeedMode.label})",
                                                    operationType = TransferOperationType.UPLOAD,
                                                    canonicalStatus = TransferCanonicalStatus.UPLOADING,
                                                    startedAtMillis = jobStartedAtMillis,
                                                    speedMode = currentSpeedMode,
                                                    measuredSpeedBytesPerSec = liveSpeedBps
                                                )
                                            }
                                        )

                                        when (uploadRes) {
                                            is TelegramApiResult.Success -> {
                                                val receipt = uploadRes.data
                                                partProgressMap[spec.partIndex] = materialized.sizeBytes
                                                val combinedSoFar = partProgressMap.values.sum()
                                                val measuredSpeed = speedTracker.onBytesTransferred(combinedSoFar)

                                                val partEntity = BackupPartEntity(
                                                    itemId = item.id,
                                                    partIndex = spec.partIndex,
                                                    totalParts = spec.totalParts,
                                                    partSizeBytes = materialized.sizeBytes,
                                                    partSha256 = materialized.sha256,
                                                    telegramFileId = receipt.fileId,
                                                    telegramFileUniqueId = receipt.fileUniqueId,
                                                    telegramMessageId = receipt.messageId,
                                                    botId = liveBotConfig.effectiveBotId,
                                                    chatId = liveBotConfig.verifiedChatId,
                                                    uploadedAt = System.currentTimeMillis()
                                                )
                                                partDbMutex.withLock {
                                                    verifiedPartsByIndex[spec.partIndex] = partEntity
                                                    val completedPartsCount = verifiedPartsByIndex.size
                                                    val persistedBytes = verifiedPartsByIndex.values.sumOf { it.partSizeBytes }
                                                    val nextStatus = if (completedPartsCount >= spec.totalParts) {
                                                        JobStatus.VERIFYING.name
                                                    } else {
                                                        JobStatus.PARTIAL.name
                                                    }
                                                    dao.recordPartAndProgress(
                                                        part = partEntity,
                                                        uploadedParts = completedPartsCount,
                                                        uploadedBytes = persistedBytes,
                                                        newStatus = nextStatus
                                                    )
                                                    if (nextStatus == JobStatus.VERIFYING.name) {
                                                        recordStatusTransition(itemId, TransferCanonicalStatus.VERIFYING.name)
                                                    }
                                                }
                                                tokenStore.updateBotHealthStatus(isBackupBot = true, isOk = true)

                                                if (spec.partIndex < spec.totalParts) {
                                                    logger.log(
                                                        level = "INFO",
                                                        category = "UPLOAD",
                                                        title = "Bagian ${spec.partIndex}/${spec.totalParts} Terkirim: ${item.displayName}",
                                                        message = "Progres: ${formatBytes(combinedSoFar)} / ${formatBytes(item.sizeBytes)} | Kecepatan: ${formatBytes(measuredSpeed ?: 0L)}/dtk"
                                                    )
                                                    val postChunkSpeedMode = preferences.getSnapshot().uploadSpeedMode
                                                    emitTransferProgress(
                                                        item = item,
                                                        currentPart = spec.partIndex,
                                                        totalParts = spec.totalParts,
                                                        transferredBytes = combinedSoFar,
                                                        statusNote = if (postChunkSpeedMode.interChunkDelayMs > 0L) {
                                                            "Jeda mode ${postChunkSpeedMode.label} (${postChunkSpeedMode.interChunkDelayMs} ms) sebelum bagian berikutnya..."
                                                        } else {
                                                            "Bagian ${spec.partIndex}/${spec.totalParts} selesai..."
                                                        },
                                                        operationType = TransferOperationType.UPLOAD,
                                                        canonicalStatus = TransferCanonicalStatus.UPLOADING,
                                                        startedAtMillis = jobStartedAtMillis,
                                                        speedMode = postChunkSpeedMode,
                                                        measuredSpeedBytesPerSec = measuredSpeed
                                                    )
                                                    synchronized(diagnosticHistoryLock) {
                                                        recordedPacingHistory.add(
                                                            PacingEvent(
                                                                mode = postChunkSpeedMode,
                                                                delayMs = postChunkSpeedMode.interChunkDelayMs,
                                                                stage = "INTER_CHUNK"
                                                            )
                                                        )
                                                        while (recordedPacingHistory.size > 200) {
                                                            recordedPacingHistory.removeAt(0)
                                                        }
                                                    }
                                                    if (postChunkSpeedMode.interChunkDelayMs > 0L) {
                                                        delayProvider(postChunkSpeedMode.interChunkDelayMs)
                                                    }
                                                }
                                            }
                                            is TelegramApiResult.Error -> {
                                                throw AbortPartUploadException(uploadRes)
                                            }
                                        }
                                    } finally {
                                        if (materialized.isTempStagingFile) {
                                            stagedFilesToCleanup.remove(materialized.file)
                                            materialized.file.delete()
                                        }
                                        partUploadSemaphore.release()
                                    }
                                }
                                permitTransferredToJob = true
                                partJobs.add(partJob)
                            } finally {
                                if (!permitTransferredToJob) {
                                    partUploadSemaphore.release()
                                }
                            }
                        }
                        if (!needsSizeResyncRestart) {
                            partJobs.awaitAll()
                        }
                    }
                } catch (_: AbortJobEarlyException) {
                    return@withContext
                } catch (abort: AbortPartUploadException) {
                    val uploadRes = abort.apiError
                    val isAuthOrChatPermanentError = !uploadRes.isRetryable && (
                        uploadRes.errorCode == 401 ||
                            uploadRes.errorCode == 403 ||
                            uploadRes.description.contains("chat not found", ignoreCase = true)
                        )
                    if (isAuthOrChatPermanentError) {
                        tokenStore.updateBotHealthStatus(
                            isBackupBot = true,
                            isOk = false,
                            errorMessage = uploadRes.description
                        )
                    }
                    if (!isManualTrigger) {
                        val maxAttempts = preferences.getSnapshot().uploadSpeedMode.maxRetryAttempts
                        val willRetryAutomatically =
                            (uploadRes.errorCode == 429 || uploadRes.isRetryable) &&
                                item.retryCount < maxAttempts
                        com.example.worker.SystemDiagnosticTracker.record(
                            context,
                            eventType = if (willRetryAutomatically) {
                                "AUTO_UPLOAD_RETRY_SCHEDULED"
                            } else {
                                "AUTO_UPLOAD_FAILED"
                            },
                            componentName = "BackupOrchestrator",
                            status = "HTTP_${uploadRes.errorCode}",
                            details = if (willRetryAutomatically) {
                                "Auto upload dijadwalkan ulang untuk ${item.displayName}: ${uploadRes.description}"
                            } else {
                                "Auto upload gagal untuk ${item.displayName}: ${uploadRes.description}"
                            }
                        )
                    }
                    handleUploadError(item, uploadRes)
                    return@withContext
                } finally {
                    stagedFilesToCleanup.forEach { runCatching { it.delete() } }
                    stagedFilesToCleanup.clear()
                }

                if (!needsSizeResyncRestart) {
                    break@resyncLoop
                }
            }

            // Verifikasi akhir secara instan di memori (0 ms) tanpa pembacaan ulang disk/database yang lambat
            val finalParts = verifiedPartsByIndex.values
                .filter { it.telegramFileId.isNotBlank() && it.partSha256.isNotBlank() && it.partSizeBytes > 0L }
                .sortedBy { it.partIndex }
            val totalPartsBytes = finalParts.sumOf { it.partSizeBytes }
            val allIndicesPresent = finalParts.size == partSpecs.size &&
                (1..partSpecs.size).all { idx -> verifiedPartsByIndex.containsKey(idx) }
            if (allIndicesPresent && totalPartsBytes == item.sizeBytes) {
                val resolvedFinalSha = item.sha256.ifBlank {
                    finalParts.first().partSha256
                }
                val now = System.currentTimeMillis()
                val completedSpeedMode = preferences.getSnapshot().uploadSpeedMode
                val completedItem = item.copy(
                    sha256 = resolvedFinalSha,
                    status = JobStatus.COMPLETED.name,
                    totalParts = partSpecs.size,
                    uploadedParts = finalParts.size,
                    uploadedBytes = totalPartsBytes,
                    botId = botConfig.effectiveBotId,
                    targetChatId = botConfig.verifiedChatId,
                    backedUpAt = now,
                    updatedAt = now,
                    lastError = null,
                    errorPermanent = false
                )
                dao.upsertItem(completedItem)
                recordStatusTransition(itemId, TransferCanonicalStatus.COMPLETED.name)
                // Segera bersihkan dari antrean aktif sebelum ekstraksi sampul & penyimpanan katalog latar belakang!
                clearActiveTransfer(itemId)
                refreshAndroidTransferProgressNotification(forceUpdate = false)
                if (!isManualTrigger) {
                    com.example.worker.SystemDiagnosticTracker.record(
                        context,
                        eventType = "AUTO_UPLOAD_COMPLETED",
                        componentName = "BackupOrchestrator",
                        status = "SUCCESS",
                        details = "Backup otomatis berhasil untuk ${completedItem.displayName}"
                    )
                }
                com.example.worker.SystemDiagnosticTracker.clearTransientUploadFailure(completedItem.displayName)

                logger.log(
                    level = "SUCCESS",
                    category = "BACKUP",
                    title = "Backup Berhasil: ${item.displayName}",
                    message = "Ukuran Asli: ${formatBytes(item.sizeBytes)} (${finalParts.size} bagian, Mode ${completedSpeedMode.label}) terverifikasi di Telegram."
                )

                if (Build.FINGERPRINT.equals("robolectric", ignoreCase = true)) {
                    runCatching { captureAndPersistCoverFromLocalOrCache(completedItem) }
                    runCatching { onBackupItemCompleted?.invoke(completedItem) }
                } else {
                    // Ekstrak sampul & perbarui katalog secara asinkron agar notifikasi penyelesaian langsung muncul
                    // tepat setelah upload mencapai 100% tanpa menahan notifikasi progres.
                    scope.launch(Dispatchers.IO) {
                        runCatching { captureAndPersistCoverFromLocalOrCache(completedItem) }
                        runCatching { onBackupItemCompleted?.invoke(completedItem) }
                    }
                }
            } else {
                val incompleteReason = "Validasi akhir belum lengkap (${finalParts.size}/${partSpecs.size} bagian)."
                val nextRetry = item.retryCount + 1
                dao.upsertItem(
                    item.copy(
                        status = JobStatus.FAILED_RETRYABLE.name,
                        retryCount = nextRetry,
                        lastError = incompleteReason,
                        errorPermanent = false,
                        updatedAt = System.currentTimeMillis()
                    )
                )
                recordStatusTransition(itemId, TransferCanonicalStatus.FAILED.name)
                if (!isManualTrigger) {
                    com.example.worker.SystemDiagnosticTracker.record(
                        context,
                        eventType = "AUTO_UPLOAD_FAILED",
                        componentName = "BackupOrchestrator",
                        status = "INCOMPLETE_PARTS",
                        details = "Auto upload gagal untuk ${item.displayName}: $incompleteReason"
                    )
                }
            }
        } catch (ce: CancellationException) {
            runCatching {
                val snap = dao.getItemById(itemId)
                if (snap != null && (snap.status == JobStatus.UPLOADING.name || snap.status == JobStatus.VERIFYING.name)) {
                    val hasParts = dao.getPartsForItem(itemId).isNotEmpty()
                    dao.updateStatus(
                        id = itemId,
                        status = if (hasParts) JobStatus.PARTIAL.name else JobStatus.QUEUED.name,
                        lastError = null,
                        permanent = false
                    )
                }
            }
            throw ce
        } catch (e: Exception) {
            val msg = SecureTokenStore.redactSecrets(e.message ?: "Kesalahan pemrosesan file")
            val isSizeChangeError = e is SourceFileSizeMismatchException ||
                msg.contains("berubah ukuran", ignoreCase = true)
            val isMissingSource = !isSizeChangeError &&
                !isMediaStoreUriPending(sourceUri) &&
                (isMissingLocalSourceThrowable(e) || !isOriginalLocalFilePresent(item))

            val latestSnapshot = dao.getItemById(itemId) ?: item
            val speedMode = preferences.getSnapshot().uploadSpeedMode
            val maxRetries = speedMode.maxRetryAttempts
            val nextRetryCount = latestSnapshot.retryCount + 1
            val now = System.currentTimeMillis()

            if (isMissingSource) {
                if (latestSnapshot.uploadedParts == 0) {
                    dao.deletePartsForItem(itemId)
                }
                val finalMissingMsg = "File sumber sudah dihapus atau tidak ditemukan di perangkat ($msg)."
                dao.upsertItem(
                    latestSnapshot.copy(
                        status = JobStatus.FAILED_PERMANENT.name,
                        retryCount = nextRetryCount,
                        nextRetryAt = null,
                        lastError = finalMissingMsg,
                        errorPermanent = true,
                        updatedAt = now
                    )
                )
                recordStatusTransition(itemId, TransferCanonicalStatus.FAILED.name)
                if (!isManualTrigger) {
                    com.example.worker.SystemDiagnosticTracker.record(
                        context,
                        eventType = "AUTO_UPLOAD_FAILED",
                        componentName = "BackupOrchestrator",
                        status = "FAILED_PERMANENT_SOURCE_MISSING",
                        details = "File sumber tidak ditemukan lagi (${item.displayName}): $finalMissingMsg",
                        exceptionClass = e.javaClass.simpleName
                    )
                }
                logger.log("WARN", "BACKUP", "File Dihapus / Hilang: ${item.displayName}", finalMissingMsg)
            } else {
                val canRetryWithinCap = nextRetryCount < maxRetries
                val nextStatus = if (canRetryWithinCap) JobStatus.RETRY_WAIT.name else JobStatus.FAILED_RETRYABLE.name
                val backoffMs = speedMode.computeRetryDelaySeconds(latestSnapshot.retryCount, null) * 1000L
                val finalErrMsg = if (canRetryWithinCap) {
                    "$msg (Menunggu jadwal ulang $nextRetryCount/$maxRetries)"
                } else {
                    "Batas percobaan ulang ($maxRetries kali) tercapai: $msg"
                }
                dao.upsertItem(
                    latestSnapshot.copy(
                        status = nextStatus,
                        retryCount = nextRetryCount,
                        nextRetryAt = if (canRetryWithinCap) now + backoffMs else null,
                        lastError = finalErrMsg,
                        errorPermanent = false,
                        updatedAt = now
                    )
                )
                recordStatusTransition(itemId, TransferCanonicalStatus.FAILED.name)
                if (!isManualTrigger) {
                    com.example.worker.SystemDiagnosticTracker.record(
                        context,
                        eventType = if (canRetryWithinCap) {
                            "AUTO_UPLOAD_RETRY_SCHEDULED"
                        } else {
                            "AUTO_UPLOAD_FAILED"
                        },
                        componentName = "BackupOrchestrator",
                        status = nextStatus,
                        details = "Auto upload tertunda untuk ${item.displayName}: $finalErrMsg",
                        exceptionClass = e.javaClass.simpleName
                    )
                }
                logger.log("ERROR", "BACKUP", "Backup Tertunda: ${item.displayName}", finalErrMsg)
            }
            runCatching { logger.flushPendingLogsToTelegram() }
        } finally {
            clearActiveTransfer(itemId)
            refreshAndroidTransferProgressNotification(forceUpdate = false)
        }
    }

    private suspend fun handleUploadError(item: BackupItemEntity, error: TelegramApiResult.Error) {
        val speedMode = preferences.getSnapshot().uploadSpeedMode
        val maxAttempts = speedMode.maxRetryAttempts
        recordStatusTransition(item.id, TransferCanonicalStatus.FAILED.name)

        if (error.errorCode == 429) {
            if (item.retryCount >= maxAttempts) {
                dao.upsertItem(
                    item.copy(
                        status = JobStatus.FAILED_RETRYABLE.name,
                        retryCount = item.retryCount + 1,
                        lastError = "Batas percobaan ulang ($maxAttempts kali) tercapai akibat rate limit Telegram (HTTP 429). Silakan coba lagi nanti.",
                        errorPermanent = false,
                        updatedAt = System.currentTimeMillis()
                    )
                )
                logger.log(
                    level = "ERROR",
                    category = "BACKUP",
                    title = "Batas Retry Tercapai (HTTP 429): ${item.displayName}",
                    message = "Berhenti otomatis setelah $maxAttempts percobaan untuk mencegah retry tanpa batas."
                )
                return
            }

            val serverRetryAfter = error.retryAfterSeconds ?: 5
            val waitSec = speedMode.computeRetryDelaySeconds(item.retryCount, serverRetryAfter)
            val nextTime = System.currentTimeMillis() + (waitSec * 1000L)
            globalRateLimitUntilMillis.updateAndGet { prev -> maxOf(prev, nextTime) }
            dao.upsertItem(
                item.copy(
                    status = JobStatus.RETRY_WAIT.name,
                    retryCount = item.retryCount + 1,
                    nextRetryAt = nextTime,
                    lastError = "Batas laju Telegram (429, retry_after=${serverRetryAfter}d). Mode ${speedMode.label}: menunggu $waitSec detik (percobaan ${item.retryCount + 1}/$maxAttempts).",
                    errorPermanent = false,
                    updatedAt = System.currentTimeMillis()
                )
            )
            logger.log(
                level = "WARN",
                category = "BACKUP",
                title = "Rate Limit Telegram (429)",
                message = "Menunda ${item.displayName} selama $waitSec detik sesuai retry_after=${serverRetryAfter}d (Mode ${speedMode.label})."
            )
            synchronized(diagnosticHistoryLock) {
                recordedPacingHistory.add(
                    PacingEvent(
                        mode = speedMode,
                        delayMs = waitSec * 1000L,
                        stage = "RATE_LIMIT_429"
                    )
                )
                while (recordedPacingHistory.size > 200) {
                    recordedPacingHistory.removeAt(0)
                }
            }
            delayProvider(waitSec.coerceAtMost(15L) * 1000L)
            return
        }

        if (error.isRetryable && item.retryCount < maxAttempts) {
            val backoffSec = speedMode.computeRetryDelaySeconds(item.retryCount, null)
            val nextTime = System.currentTimeMillis() + (backoffSec * 1000L)
            dao.upsertItem(
                item.copy(
                    status = JobStatus.RETRY_WAIT.name,
                    retryCount = item.retryCount + 1,
                    nextRetryAt = nextTime,
                    lastError = "${error.description} (Mode ${speedMode.label}, percobaan ulang ke-${item.retryCount + 1}/$maxAttempts dalam ${backoffSec} dtk)",
                    errorPermanent = false,
                    updatedAt = System.currentTimeMillis()
                )
            )
            logger.log("WARN", "BACKUP", "Gagal Sementara: ${item.displayName}", error.description)
        } else {
            val isPerm = !error.isRetryable
            val reason = if (!error.isRetryable) {
                error.description
            } else {
                "Batas percobaan ulang maksimum ($maxAttempts kali) tercapai: ${error.description}"
            }
            dao.upsertItem(
                item.copy(
                    status = if (isPerm) JobStatus.FAILED_PERMANENT.name else JobStatus.FAILED_RETRYABLE.name,
                    retryCount = item.retryCount + 1,
                    lastError = reason,
                    errorPermanent = isPerm,
                    updatedAt = System.currentTimeMillis()
                )
            )
            logger.log("ERROR", "BACKUP", "Backup Terhenti: ${item.displayName}", reason)
        }
    }

    /**
     * Menyiapkan item dari halaman Koleksi berdasarkan ID database.
     */
    suspend fun prepareItemForPreviewOrOpen(
        itemId: String,
        isUserInteractive: Boolean = true
    ): Result<PreparedCollectionMedia> = withContext(Dispatchers.IO) {
        val item = dao.getItemById(itemId)
            ?: return@withContext Result.failure(IllegalArgumentException("Data koleksi tidak ditemukan."))
        prepareItemForPreviewOrOpen(item, isUserInteractive = isUserInteractive)
    }

    /**
     * Menyiapkan item dari halaman Koleksi (baik yang sudah di-backup, sedang diproses, maupun yang belum di-backup) agar:
     * - Foto & Video & Musik dapat langsung dilihat/diputar di dalam aplikasi tanpa harus mengunduh manual ke folder Downloads.
     * - Jika sedang melakukan upload dan pengguna membuka gambar/media, pratinjau pengguna mendapat prioritas penuh
     *   dan hanya mengunduh 1x (tanpa duplikasi penyusunan/unduhan 2x).
     * - Untuk Vidio & Musik dari cloud, mendukung streaming progresif (mulai putar otomatis saat buffer >= 10 dtk untuk vidio
     *   atau >= 5 dtk untuk musik sambil melanjutkan unduhan di latar belakang tanpa mengganggu pemutaran).
     */
    suspend fun prepareItemForPreviewOrOpen(
        targetItem: BackupItemEntity,
        isUserInteractive: Boolean = true
    ): Result<PreparedCollectionMedia> = withContext(Dispatchers.IO) {
        val itemId = targetItem.id

        if (isUserInteractive) {
            // Batalkan unduhan sampul dan pratinjau item lain agar bandwidth fokus 100% pada item yang dibuka pengguna
            for ((otherId, coverJob) in inFlightCoverDownloads) {
                if (otherId != itemId && coverJob.isActive) {
                    coverJob.cancel()
                }
            }
            for ((otherId, otherPreviewJob) in inFlightPreviewPreparations) {
                if (otherId != itemId && otherPreviewJob.isActive) {
                    cancelPreviewPreparation(otherId)
                }
            }
        }

        val existingInFlight = inFlightPreviewPreparations[itemId]
        if (existingInFlight != null && existingInFlight.isActive) {
            if (isUserInteractive) {
                val countNow = activeUserPreviewCount.incrementAndGet()
                syncUserPreviewYieldState(countNow)
            }
            return@withContext try {
                existingInFlight.await()
            } catch (ce: CancellationException) {
                if (isUserInteractive) {
                    cancelPreviewPreparation(itemId)
                }
                throw ce
            } finally {
                if (isUserInteractive) {
                    val countNow = activeUserPreviewCount.decrementAndGet().coerceAtLeast(0)
                    syncUserPreviewYieldState(countNow)
                }
            }
        }

        if (isUserInteractive) {
            val countNow = activeUserPreviewCount.incrementAndGet()
            syncUserPreviewYieldState(countNow)
        }

        val deferred = scope.async(Dispatchers.IO) {
            prepareItemForPreviewOrOpenInternal(targetItem, isUserInteractive = isUserInteractive)
        }
        val previous = inFlightPreviewPreparations.putIfAbsent(itemId, deferred)
        val activeDeferred = if (previous != null && previous.isActive) {
            deferred.cancel()
            previous
        } else {
            inFlightPreviewPreparations[itemId] = deferred
            deferred
        }

        try {
            activeDeferred.await()
        } catch (ce: CancellationException) {
            if (isUserInteractive) {
                activeDeferred.cancel(ce)
                cancelPreviewPreparation(itemId)
            }
            throw ce
        } finally {
            if (isUserInteractive) {
                val countNow = activeUserPreviewCount.decrementAndGet().coerceAtLeast(0)
                syncUserPreviewYieldState(countNow)
            }
            inFlightPreviewPreparations.remove(itemId, activeDeferred)
        }
    }

    private suspend fun prepareItemForPreviewOrOpenInternal(
        targetItem: BackupItemEntity,
        isUserInteractive: Boolean = true
    ): Result<PreparedCollectionMedia> = withContext(Dispatchers.IO) {
        val item = dao.getItemById(targetItem.id) ?: targetItem

        val descriptor = UniversalFileFormatResolver.resolve(item.displayName, item.mimeType)
        val effectiveMime = descriptor.resolvedMimeType.ifBlank { "application/octet-stream" }
        val isVideo = item.category == BackupCategory.VIDEO.name || descriptor.formatFamily == UniversalFormatFamily.VIDEO
        val isAudio = item.category == BackupCategory.MUSIC.name || descriptor.formatFamily == UniversalFormatFamily.AUDIO
        val requiredBufferSeconds = if (isVideo) 10 else if (isAudio) 5 else 0

        val safeFileName = item.displayName.substringAfterLast('/').substringAfterLast('\\').ifBlank {
            "item_${item.id}"
        }
        if (isUserInteractive) {
            logger.log(
                level = "INFO",
                category = "PREVIEW",
                title = "Pratinjau Media: ${item.displayName}",
                message = "Membuka pratinjau ${descriptor.formatFamily.displayLabel} (${formatBytes(item.sizeBytes)})."
            )
        }
        val previewDir = File(context.cacheDir, "collection_preview/${item.id}").apply { mkdirs() }
        val cachedPreviewFile = File(previewDir, safeFileName)

        val validCompletedCache = getValidCompletedPreviewCacheFile(item)
        // 1. Jika sudah ada di cache pratinjau dengan ukuran yang valid, langsung gunakan secara instan (tanpa unduh ulang)
        if (validCompletedCache != null) {
            runCatching { validCompletedCache.setLastModified(System.currentTimeMillis()) }
            val providerUri = wrapFileWithProvider(validCompletedCache)
            if (isVideo || isAudio) {
                publishProgressiveStreamState(
                    ProgressiveStreamState(
                        itemId = item.id,
                        bufferedBytes = validCompletedCache.length(),
                        totalBytes = validCompletedCache.length(),
                        bufferedFraction = 1f,
                        bufferedDurationSeconds = maxOf(requiredBufferSeconds, 60),
                        requiredBufferSeconds = requiredBufferSeconds,
                        isPlaybackReady = true,
                        isBuffering = false,
                        streamFile = validCompletedCache,
                        streamUri = providerUri,
                        isCompleted = true,
                        requestedSeekFraction = null,
                        snapshotFraction = 1f,
                        snapshotVersion = 10_000
                    )
                )
            }
            return@withContext Result.success(
                PreparedCollectionMedia(
                    item = item,
                    uri = providerUri,
                    mimeType = effectiveMime,
                    localCacheFile = validCompletedCache,
                    isStreamedFromTelegram = false
                )
            )
        }

        // 2. Periksa apakah file sumber asli masih tersedia di perangkat lokal (termasuk volume MicroSD / SAF)
        val fallbackUriHint = if (!targetItem.sourceUri.startsWith("deleted_local://") &&
            targetItem.sourceUri.isNotBlank() &&
            targetItem.sourceUri != item.sourceUri
        ) {
            runCatching { Uri.parse(targetItem.sourceUri) }.getOrNull()
        } else null
        val deletedLocalOnlyUris = runCatching {
            preferences.getSnapshot().deletedLocalOnlyUris
        }.getOrDefault(emptySet())
        val isMarkedDeletedLocally = item.sourceUri.startsWith("deleted_local://") ||
            item.sourceUri in deletedLocalOnlyUris ||
            (fallbackUriHint != null && fallbackUriHint.toString() in deletedLocalOnlyUris)
        val resolvedLocal = if (!isMarkedDeletedLocally) {
            resolveLocalMediaSource(
                item = item,
                fallbackUriHint = fallbackUriHint,
                requireStreamOpen = true,
                preferContentUriForUnsharedFiles = true
            )
        } else null

        if (resolvedLocal != null) {
            val resolvedUri = resolvedLocal.uri
            val directLocalFile = resolvedLocal.localFile
            if (resolvedLocal.resolvedFromFallback &&
                !item.id.startsWith("device_") &&
                resolvedUri.toString() != item.sourceUri
            ) {
                runCatching { dao.updateSourceUri(item.id, resolvedUri.toString()) }
            }

            val isPhotoVideoOrMusic = item.category == BackupCategory.PHOTO.name ||
                item.category == BackupCategory.VIDEO.name ||
                item.category == BackupCategory.MUSIC.name ||
                descriptor.formatFamily == UniversalFormatFamily.AUDIO ||
                descriptor.supportsVisualThumbnail

            // Jika foto/video/musik dengan content:// URI masih bisa dibuka langsung, gunakan secara instan tanpa salin ulang
            if (isPhotoVideoOrMusic && resolvedUri.scheme == "content") {
                if (isVideo || isAudio) {
                    publishProgressiveStreamState(
                        ProgressiveStreamState(
                            itemId = item.id,
                            bufferedBytes = item.sizeBytes.coerceAtLeast(1L),
                            totalBytes = item.sizeBytes.coerceAtLeast(1L),
                            bufferedFraction = 1f,
                            bufferedDurationSeconds = maxOf(requiredBufferSeconds, 60),
                            requiredBufferSeconds = requiredBufferSeconds,
                            isPlaybackReady = true,
                            isBuffering = false,
                            streamFile = directLocalFile,
                            streamUri = resolvedUri,
                            isCompleted = true
                        )
                    )
                }
                return@withContext Result.success(
                    PreparedCollectionMedia(
                        item = item.copy(sourceUri = resolvedUri.toString()),
                        uri = resolvedUri,
                        mimeType = effectiveMime,
                        localCacheFile = directLocalFile,
                        isStreamedFromTelegram = false
                    )
                )
            }

            // Jika skema file:// lokal masih ada di perangkat dan merupakan foto/vidio/musik, buka langsung tanpa salin ganda!
            if (isPhotoVideoOrMusic && resolvedUri.scheme == "file" &&
                directLocalFile != null && directLocalFile.exists() && directLocalFile.length() > 0L && directLocalFile.canRead()
            ) {
                val providerUri = wrapFileWithProvider(directLocalFile)
                if (isVideo || isAudio) {
                    publishProgressiveStreamState(
                        ProgressiveStreamState(
                            itemId = item.id,
                            bufferedBytes = directLocalFile.length(),
                            totalBytes = directLocalFile.length(),
                            bufferedFraction = 1f,
                            bufferedDurationSeconds = maxOf(requiredBufferSeconds, 60),
                            requiredBufferSeconds = requiredBufferSeconds,
                            isPlaybackReady = true,
                            isBuffering = false,
                            streamFile = directLocalFile,
                            streamUri = providerUri,
                            isCompleted = true
                        )
                    )
                }
                return@withContext Result.success(
                    PreparedCollectionMedia(
                        item = item,
                        uri = providerUri,
                        mimeType = effectiveMime,
                        localCacheFile = directLocalFile,
                        isStreamedFromTelegram = false
                    )
                )
            }

            // Untuk kategori FILE (dibuka aplikasi pihak ke-3), jika sudah berupa content:// MediaStore/SAF gunakan langsung,
            // atau salin ke cache FileProvider secara atomik jika masih file:// di luar cakupan FileProvider.
            if (resolvedUri.scheme == "content") {
                return@withContext Result.success(
                    PreparedCollectionMedia(
                        item = item.copy(sourceUri = resolvedUri.toString()),
                        uri = resolvedUri,
                        mimeType = effectiveMime,
                        localCacheFile = directLocalFile,
                        isStreamedFromTelegram = false
                    )
                )
            }

            val tempLocalCopyFile = File(previewDir, "${safeFileName}.local_tmp_${System.nanoTime()}")
            val copiedFromLocal = runCatching {
                IntegrityChecker.openOriginalInputStream(context, resolvedUri)?.use { input ->
                    FileOutputStream(tempLocalCopyFile).use { output ->
                        input.copyTo(output, 64 * 1024)
                    }
                    if (tempLocalCopyFile.exists() && tempLocalCopyFile.length() > 0L) {
                        if (!tempLocalCopyFile.renameTo(cachedPreviewFile)) {
                            tempLocalCopyFile.copyTo(cachedPreviewFile, overwrite = true)
                            tempLocalCopyFile.delete()
                        }
                        cachedPreviewFile.exists() && cachedPreviewFile.length() > 0L
                    } else {
                        false
                    }
                } ?: false
            }.getOrDefault(false)

            if (copiedFromLocal) {
                runCatching {
                    captureAndPersistCoverFromLocalOrCache(item, explicitSourceFile = cachedPreviewFile)
                }
                val providerUri = wrapFileWithProvider(cachedPreviewFile)
                return@withContext Result.success(
                    PreparedCollectionMedia(
                        item = item,
                        uri = providerUri,
                        mimeType = effectiveMime,
                        localCacheFile = cachedPreviewFile,
                        isStreamedFromTelegram = false
                    )
                )
            }
        }

        // 3. Jika file lokal sudah tidak ada di perangkat, streaming/ambil dari Telegram ke cache pratinjau internal
        val botConfig = tokenStore.getBackupBotConfig()
            ?: return@withContext Result.failure(
                IllegalStateException("File lokal sudah tidak tersedia di perangkat dan Backup Bot belum dikonfigurasi untuk mengambil dari Telegram.")
            )

        val (resolvedBackupItem, parts) = resolveEffectiveBackupAndParts(item)
        val effectiveTotalParts = if (resolvedBackupItem.totalParts > 0) {
            resolvedBackupItem.totalParts
        } else {
            parts.size
        }
        val partsSizeSum = parts.sumOf { it.partSizeBytes }
        val isPartsComplete = parts.isNotEmpty() && (
            parts.size == effectiveTotalParts ||
                (resolvedBackupItem.sizeBytes > 0L && partsSizeSum == resolvedBackupItem.sizeBytes)
            )
        if (!isPartsComplete) {
            return@withContext Result.failure(
                IllegalStateException("File lokal tidak ditemukan dan bagian backup di Telegram belum lengkap (${parts.size}/$effectiveTotalParts).")
            )
        }

        val effectiveItemForVerify = resolvedBackupItem
        val totalExpectedBytes = when {
            effectiveItemForVerify.sizeBytes > 0L -> effectiveItemForVerify.sizeBytes
            partsSizeSum > 0L -> partsSizeSum
            else -> 1L
        }

        val estimatedTotalSeconds = when {
            isAudio -> (totalExpectedBytes / 24_000L).toInt().coerceIn(12, 3600)
            isVideo -> (totalExpectedBytes / 160_000L).toInt().coerceIn(20, 7200)
            else -> 1
        }
        val initialBufferThresholdBytes = when {
            isAudio -> minOf(64 * 1024L, totalExpectedBytes)
            isVideo -> minOf(256 * 1024L, totalExpectedBytes)
            else -> 1L
        }

        // Bersihkan file stream snapshot warisan jika masih ada
        runCatching {
            previewDir.listFiles()?.forEach { f ->
                if (f.name.startsWith("stream_buffer_") ||
                    f.name.startsWith("stream_snap_") ||
                    f.name.startsWith("stream_tmp_")
                ) {
                    f.delete()
                }
            }
        }

        // Gunakan direktori staging deterministik berdasarkan item.id agar bagian yang selesai diunduh tetap
        // tersimpan aman dan langsung dilanjutkan (resume) jika pratinjau ditutup lalu dibuka kembali.
        val stagingRoot = File(context.cacheDir, "preview_staging").apply { mkdirs() }
        runCatching {
            stagingRoot.listFiles()?.forEach { f ->
                if (f.isDirectory && f.name.startsWith("${item.id}_")) {
                    f.deleteRecursively()
                }
            }
        }
        val stagingDir = File(stagingRoot, item.id).apply {
            mkdirs()
        }

        var runningOffset = 0L
        val slots = parts.map { part ->
            val tempPart = File(stagingDir, "part_%03d.bin".format(part.partIndex))
            val partLen = if (part.partSizeBytes > 0L) part.partSizeBytes else 0L
            val slot = ProgressiveMediaPartSlot(
                partIndex = part.partIndex,
                startOffset = runningOffset,
                partSizeBytes = partLen,
                file = tempPart
            )
            runningOffset += partLen
            slot
        }
        val slotByPartIndex = slots.associateBy { it.partIndex }
        val priorityPartIndex = AtomicInteger(-1)
        val seekCursorPartIndex = AtomicInteger(-1)
        val seekPartChannel = kotlinx.coroutines.channels.Channel<Int>(kotlinx.coroutines.channels.Channel.CONFLATED)
        val partSeekOffsetChannels = ConcurrentHashMap<Int, kotlinx.coroutines.channels.Channel<Long>>()
        val streamUri = ProgressiveTelegramDataSource.buildStreamUri(item.id)

        val downloadedPartsByIndex = ConcurrentHashMap<Int, File>()
        val bytesPerPart = ConcurrentHashMap<Int, Long>()
        val partsToDownload = ArrayList<BackupPartEntity>(parts.size)
        for (part in parts) {
            val slot = slotByPartIndex[part.partIndex]
            val partFile = slot?.file ?: File(stagingDir, "part_%03d.bin".format(part.partIndex))
            val okMarker = File(stagingDir, "part_%03d.ok".format(part.partIndex))
            val sizeValid = part.partSizeBytes <= 0L || partFile.length() == part.partSizeBytes
            if (okMarker.exists() && partFile.exists() && partFile.length() > 0L && sizeValid) {
                val cachedLen = partFile.length()
                slot?.markCompleted(cachedLen)
                downloadedPartsByIndex[part.partIndex] = partFile
                bytesPerPart[part.partIndex] = cachedLen
            } else {
                runCatching { okMarker.delete() }
                runCatching { partFile.delete() }
                partsToDownload.add(part)
            }
        }

        val mediaSession = if (isVideo || isAudio) {
            ProgressiveMediaSession(
                itemId = item.id,
                totalBytes = totalExpectedBytes,
                slots = slots,
                onSeekByteOffsetRequested = { requestedOffset ->
                    val targetSlot = slots.firstOrNull { s ->
                        val end = if (s.partSizeBytes > 0L) s.startOffset + s.partSizeBytes else Long.MAX_VALUE
                        requestedOffset >= s.startOffset && requestedOffset < end
                    }
                    if (targetSlot != null && !targetSlot.isCompleted) {
                        val localOff = (requestedOffset - targetSlot.startOffset).coerceAtLeast(0L)
                        partSeekOffsetChannels[targetSlot.partIndex]?.trySend(localOff)
                        seekCursorPartIndex.set(targetSlot.partIndex)
                        priorityPartIndex.set(targetSlot.partIndex)
                        seekPartChannel.trySend(targetSlot.partIndex)
                    }
                }
            ).also { session ->
                activeProgressiveSessions[item.id] = session
                val preBufferedBytes = session.currentContiguousAvailableBytes()
                val preBufferedTotal = bytesPerPart.values.sum().coerceIn(0L, totalExpectedBytes)
                val preBufferedFraction = session.calibratedBufferedFraction()
                val preReady = preBufferedBytes >= initialBufferThresholdBytes || preBufferedTotal >= totalExpectedBytes
                val preSec = (preBufferedFraction * estimatedTotalSeconds).toInt().coerceAtLeast(0)
                publishProgressiveStreamState(
                    ProgressiveStreamState(
                        itemId = item.id,
                        bufferedBytes = preBufferedBytes,
                        totalBytes = totalExpectedBytes,
                        bufferedFraction = preBufferedFraction,
                        bufferedDurationSeconds = preSec,
                        requiredBufferSeconds = requiredBufferSeconds,
                        isPlaybackReady = true,
                        isBuffering = !preReady,
                        streamFile = null,
                        streamUri = streamUri,
                        isCompleted = false,
                        requestedSeekFraction = requestedPreviewSeekFractions[item.id],
                        snapshotFraction = preBufferedFraction,
                        snapshotVersion = 1
                    )
                )
            }
        } else null

        var streamCompletedSuccessfully = false
        try {
            val preCompletedSum = bytesPerPart.values.sum()
            val dlStartedAt = System.currentTimeMillis()
            val dlSpeedTracker = TransferSpeedTracker().apply { onStart(preCompletedSum) }
            if (isUserInteractive) {
                recordStatusTransition(item.id, TransferCanonicalStatus.DOWNLOADING.name)
                logger.log(
                    level = "INFO",
                    category = "DOWNLOAD",
                    title = "Unduh Pratinjau Dimulai: ${item.displayName}",
                    message = if (partsToDownload.size < parts.size) {
                        "Melanjutkan ${partsToDownload.size}/${parts.size} bagian pratinjau dari cache..."
                    } else {
                        "Mengunduh ${parts.size} bagian pratinjau dari Telegram..."
                    }
                )
            }

            val uiEmitLock = Any()
            fun emitLiveDownloadProgress(
                partIndex: Int,
                partBytes: Long,
                forceEmit: Boolean = false,
                notifySessionLinear: Boolean = true
            ) {
                bytesPerPart[partIndex] = partBytes
                if (notifySessionLinear) {
                    mediaSession?.onPartProgress(partIndex, partBytes)
                }
                val totalDownloadedNow = bytesPerPart.values.sum().coerceIn(0L, totalExpectedBytes)
                val contiguousNow = mediaSession?.currentContiguousAvailableBytes() ?: totalDownloadedNow
                val now = System.currentTimeMillis()
                val shouldPublishStreamState = if (isVideo || isAudio) {
                    synchronized(uiEmitLock) {
                        val lastUiEmit = lastProgressiveUiEmitMillis[item.id] ?: 0L
                        val isInteractiveReady = contiguousNow >= initialBufferThresholdBytes || totalDownloadedNow >= totalExpectedBytes
                        if (forceEmit || (now - lastUiEmit) >= 90L || (isInteractiveReady && lastUiEmit == 0L)) {
                            lastProgressiveUiEmitMillis[item.id] = now
                            true
                        } else {
                            false
                        }
                    }
                } else {
                    false
                }
                if (shouldPublishStreamState) {
                    val isInteractiveReady = contiguousNow >= initialBufferThresholdBytes || totalDownloadedNow >= totalExpectedBytes
                    val liveFraction = mediaSession?.calibratedBufferedFraction() ?: if (totalExpectedBytes > 0L) {
                        (contiguousNow.toFloat() / totalExpectedBytes.toFloat()).coerceIn(0f, 1f)
                    } else 0f
                    val bufferedSecs = (liveFraction * estimatedTotalSeconds).toInt().coerceAtLeast(0)
                    publishProgressiveStreamState(
                        ProgressiveStreamState(
                            itemId = item.id,
                            bufferedBytes = contiguousNow,
                            totalBytes = totalExpectedBytes,
                            bufferedFraction = liveFraction,
                            bufferedDurationSeconds = bufferedSecs,
                            requiredBufferSeconds = requiredBufferSeconds,
                            isPlaybackReady = true,
                            isBuffering = !isInteractiveReady,
                            streamFile = null,
                            streamUri = streamUri,
                            isCompleted = false,
                            requestedSeekFraction = requestedPreviewSeekFractions[item.id],
                            snapshotFraction = liveFraction,
                            snapshotVersion = 1
                        )
                    )
                }

                if (isUserInteractive) {
                    val liveSpeed = dlSpeedTracker.onBytesTransferred(totalDownloadedNow)
                    publishActiveTransfer(
                        ActiveTransferProgress(
                            itemId = item.id,
                            displayName = item.displayName,
                            isRestore = true,
                            currentPart = partIndex,
                            totalParts = effectiveTotalParts,
                            transferredBytes = totalDownloadedNow,
                            totalBytes = totalExpectedBytes,
                            statusNote = "Mengunduh pratinjau ${item.displayName}...",
                            operationType = TransferOperationType.DOWNLOAD,
                            canonicalStatus = TransferCanonicalStatus.DOWNLOADING,
                            measuredSpeedBytesPerSec = liveSpeed,
                            startedAtMillis = dlStartedAt,
                            updatedAtMillis = now
                        ),
                        force = forceEmit
                    )
                }
            }

            class AbortPreviewDownloadException(val apiError: TelegramApiResult.Error) : RuntimeException(apiError.description)
            val remainingParts = partsToDownload.toMutableList()
            val partQueueMutex = Mutex()
            val inFlightPartIndices = ConcurrentHashMap.newKeySet<Int>()
            // Untuk video/musik: fokuskan 100% koneksi Range paralel ke bagian berurutan saat ini agar
            // progres abu-abu mengalir mulus tanpa loncatan & tanpa terbagi 50/50 ke part jauh,
            // ditambah 1 helper khusus bila pengguna lompat (seek) ke bagian yang belum terunduh.
            val workerCount = when {
                remainingParts.isEmpty() -> 0
                remainingParts.size == 1 -> 1
                isVideo || isAudio -> 1
                else -> minOf(3, remainingParts.size)
            }

            suspend fun downloadOnePart(nextPart: BackupPartEntity) {
                val slot = slotByPartIndex[nextPart.partIndex]
                val tempPart = slot?.file ?: File(stagingDir, "part_%03d.bin".format(nextPart.partIndex))
                val okMarker = File(stagingDir, "part_%03d.ok".format(nextPart.partIndex))
                try {
                    runCatching { okMarker.delete() }
                    val dlRes = if (isVideo || isAudio) {
                        val localSeekChan = kotlinx.coroutines.channels.Channel<Long>(kotlinx.coroutines.channels.Channel.CONFLATED)
                        partSeekOffsetChannels[nextPart.partIndex] = localSeekChan
                        try {
                            backupClient.downloadFileByIdStreaming(
                                token = botConfig.token,
                                fileId = nextPart.telegramFileId,
                                destinationFile = tempPart,
                                seekLocalOffsetChannel = localSeekChan,
                                prefetchTailForHeader = isVideo || parts.size == 1,
                                onRangeFlushed = { localStart, localEndExclusive ->
                                    mediaSession?.onPartRangeFlushed(nextPart.partIndex, localStart, localEndExclusive)
                                },
                                onProgressBytes = { partBytes ->
                                    emitLiveDownloadProgress(
                                        partIndex = nextPart.partIndex,
                                        partBytes = partBytes,
                                        forceEmit = false,
                                        notifySessionLinear = false
                                    )
                                }
                            )
                        } finally {
                            partSeekOffsetChannels.remove(nextPart.partIndex)
                            localSeekChan.close()
                        }
                    } else {
                        backupClient.downloadFileById(
                            token = botConfig.token,
                            fileId = nextPart.telegramFileId,
                            destinationFile = tempPart,
                            onProgressBytes = { partBytes ->
                                emitLiveDownloadProgress(nextPart.partIndex, partBytes, forceEmit = false)
                            }
                        )
                    }
                    when (dlRes) {
                        is TelegramApiResult.Error -> throw AbortPreviewDownloadException(dlRes)
                        is TelegramApiResult.Success -> {
                            val finalLen = tempPart.length()
                            if (nextPart.partSizeBytes <= 0L || finalLen == nextPart.partSizeBytes) {
                                runCatching { okMarker.writeText(finalLen.toString()) }
                            }
                            bytesPerPart[nextPart.partIndex] = finalLen
                            mediaSession?.onPartCompleted(nextPart.partIndex, finalLen)
                            downloadedPartsByIndex[nextPart.partIndex] = tempPart
                            emitLiveDownloadProgress(nextPart.partIndex, finalLen, forceEmit = true)
                        }
                    }
                } finally {
                    inFlightPartIndices.remove(nextPart.partIndex)
                }
            }

            if (remainingParts.isNotEmpty()) {
                try {
                    coroutineScope {
                        val seekHelperJob = if ((isVideo || isAudio) && parts.size > 1) {
                            async {
                                for (requestedIdx in seekPartChannel) {
                                    while (true) {
                                        coroutineContext.ensureActive()
                                        val seekPart = partQueueMutex.withLock {
                                            val cursor = seekCursorPartIndex.get().let { if (it > 0) it else requestedIdx }
                                            if (inFlightPartIndices.any { it >= cursor }) {
                                                null
                                            } else {
                                                val chosen = remainingParts.firstOrNull { it.partIndex == cursor }
                                                    ?: remainingParts.firstOrNull { it.partIndex > cursor }
                                                chosen?.also {
                                                    remainingParts.remove(it)
                                                    inFlightPartIndices.add(it.partIndex)
                                                }
                                            }
                                        } ?: break
                                        downloadOnePart(seekPart)
                                    }
                                }
                            }
                        } else null

                        val workers = (1..workerCount).map {
                            async {
                                while (true) {
                                    coroutineContext.ensureActive()
                                    val nextPart = partQueueMutex.withLock {
                                        if (remainingParts.isEmpty()) {
                                            null
                                        } else {
                                            val prioIdx = priorityPartIndex.getAndSet(-1)
                                            val cursor = seekCursorPartIndex.get()
                                            val chosen = (if (prioIdx > 0) remainingParts.firstOrNull { it.partIndex == prioIdx } else null)
                                                ?: (if (cursor > 0) remainingParts.firstOrNull { it.partIndex >= cursor } else null)
                                                ?: remainingParts.first()
                                            remainingParts.remove(chosen)
                                            inFlightPartIndices.add(chosen.partIndex)
                                            chosen
                                        }
                                    } ?: break

                                    downloadOnePart(nextPart)
                                }
                            }
                        }
                        workers.awaitAll()
                        seekPartChannel.close()
                        seekHelperJob?.await()
                    }
                } catch (abort: AbortPreviewDownloadException) {
                    seekPartChannel.close()
                    val err = IllegalStateException("Gagal memuat file dari Telegram: ${abort.apiError.description}")
                    mediaSession?.onFailed(err)
                    if (isUserInteractive) {
                        recordStatusTransition(item.id, TransferCanonicalStatus.FAILED.name)
                        logger.log(
                            level = "ERROR",
                            category = "DOWNLOAD",
                            title = "Gagal Mengunduh Pratinjau: ${item.displayName}",
                            message = abort.apiError.description
                        )
                    }
                    return@withContext Result.failure(err)
                }
            }

            val orderedParts = parts.mapNotNull { downloadedPartsByIndex[it.partIndex] }
            val tempFinalFile = File(previewDir, "${safeFileName}.tmp_${System.nanoTime()}")

            val isVerified = if (orderedParts.size == 1) {
                if (isUserInteractive) {
                    recordStatusTransition(item.id, TransferCanonicalStatus.VERIFYING.name)
                }
                val singleFile = orderedParts.first()
                val sizeOk = effectiveItemForVerify.sizeBytes <= 0L || singleFile.length() == effectiveItemForVerify.sizeBytes
                val hashOk = effectiveItemForVerify.sha256.isBlank() ||
                    IntegrityChecker.computeFileSha256(singleFile).equals(effectiveItemForVerify.sha256, ignoreCase = true)
                if (sizeOk && hashOk) {
                    // Salin agar slot part_001.bin tetap utuh terbaca ExoPlayer sampai onAssembledComplete(cachedPreviewFile) aktif
                    singleFile.copyTo(tempFinalFile, overwrite = true)
                    true
                } else {
                    false
                }
            } else {
                if (isUserInteractive) {
                    recordStatusTransition(item.id, TransferCanonicalStatus.ASSEMBLING.name)
                }
                FileAssembler.assembleAndVerify(
                    orderedPartFiles = orderedParts,
                    destinationFile = tempFinalFile,
                    expectedTotalSize = effectiveItemForVerify.sizeBytes,
                    expectedSha256 = effectiveItemForVerify.sha256,
                    onProgressBytes = { _ -> },
                    onStageChanged = { stageName ->
                        if (isUserInteractive) {
                            val stage = if (stageName == "VERIFYING") {
                                TransferCanonicalStatus.VERIFYING
                            } else {
                                TransferCanonicalStatus.ASSEMBLING
                            }
                            recordStatusTransition(item.id, stage.name)
                        }
                    }
                )
            }

            if (!isVerified) {
                tempFinalFile.delete()
                val err = IllegalStateException("Verifikasi integritas SHA-256 gagal saat menyiapkan file dari Telegram.")
                mediaSession?.onFailed(err)
                if (isUserInteractive) {
                    recordStatusTransition(item.id, TransferCanonicalStatus.FAILED.name)
                }
                return@withContext Result.failure(err)
            }

            if (!tempFinalFile.renameTo(cachedPreviewFile)) {
                tempFinalFile.copyTo(cachedPreviewFile, overwrite = true)
                tempFinalFile.delete()
            }
            runCatching { cachedPreviewFile.setLastModified(System.currentTimeMillis()) }

            mediaSession?.onAssembledComplete(cachedPreviewFile)
            streamCompletedSuccessfully = true

            if (isUserInteractive) {
                recordStatusTransition(item.id, TransferCanonicalStatus.COMPLETED.name)
                logger.log(
                    level = "SUCCESS",
                    category = "DOWNLOAD",
                    title = "Pratinjau Selesai Diunduh: ${item.displayName}",
                    message = "File pratinjau berhasil disimpan dan diverifikasi (Ukuran: ${formatBytes(cachedPreviewFile.length())})."
                )
            }
            runCatching {
                captureAndPersistCoverFromLocalOrCache(item, explicitSourceFile = cachedPreviewFile)
            }

            val providerUri = wrapFileWithProvider(cachedPreviewFile)
            if (isVideo || isAudio) {
                publishProgressiveStreamState(
                    ProgressiveStreamState(
                        itemId = item.id,
                        bufferedBytes = cachedPreviewFile.length(),
                        totalBytes = cachedPreviewFile.length(),
                        bufferedFraction = 1f,
                        bufferedDurationSeconds = maxOf(estimatedTotalSeconds, requiredBufferSeconds),
                        requiredBufferSeconds = requiredBufferSeconds,
                        isPlaybackReady = true,
                        isBuffering = false,
                        streamFile = cachedPreviewFile,
                        streamUri = streamUri,
                        isCompleted = true,
                        requestedSeekFraction = null,
                        snapshotFraction = 1f,
                        snapshotVersion = 1
                    )
                )
            }
            requestedPreviewSeekFractions.remove(item.id)
            previewSeekRequestSeq.remove(item.id)

            Result.success(
                PreparedCollectionMedia(
                    item = item,
                    uri = providerUri,
                    mimeType = effectiveMime,
                    localCacheFile = cachedPreviewFile,
                    isStreamedFromTelegram = true
                )
            )
        } finally {
            lastProgressiveUiEmitMillis.remove(item.id)
            if (!streamCompletedSuccessfully) {
                activeProgressiveSessions.remove(item.id)?.cancel()
            } else {
                // Hapus folder staging sementara hanya setelah file akhir di collection_preview terverifikasi lengkap;
                // jika pratinjau ditutup/terjeda di tengah jalan, part yang sudah .ok tetap dipertahankan untuk resume instan.
                stagingDir.deleteRecursively()
            }
            if (coroutineContext[Job]?.isActive == false) {
                requestedPreviewSeekFractions.remove(item.id)
                previewSeekRequestSeq.remove(item.id)
                val existingStream = _progressiveStreamMap.value[item.id]
                if (existingStream != null && !existingStream.isCompleted) {
                    val updated = LinkedHashMap(_progressiveStreamMap.value)
                    updated.remove(item.id)
                    _progressiveStreamMap.value = updated
                }
            }
            if (isUserInteractive) {
                clearActiveTransfer(item.id)
            }
        }
    }

    private fun wrapFileWithProviderOrNull(file: File): Uri? {
        return runCatching {
            FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file
            )
        }.getOrNull()
    }

    private fun wrapFileWithProvider(file: File): Uri {
        return wrapFileWithProviderOrNull(file) ?: Uri.fromFile(file)
    }

    /**
     * Memastikan URI yang dikirim ke aplikasi pihak ketiga (`Intent.ACTION_VIEW`) selalu berupa
     * `content://` yang dapat diberi `FLAG_GRANT_READ_URI_PERMISSION` (mencegah `FileUriExposedException`
     * untuk file lokal dari MicroSD yang berada di luar cakupan `file_paths.xml`).
     */
    suspend fun ensureShareablePreparedMedia(prepared: PreparedCollectionMedia): PreparedCollectionMedia =
        withContext(Dispatchers.IO) {
            if (!prepared.uri.scheme.equals("file", ignoreCase = true)) {
                return@withContext prepared
            }
            val sourceFile = prepared.localCacheFile ?: prepared.uri.path?.let { File(it) }
            if (sourceFile != null && sourceFile.exists() && sourceFile.isFile && sourceFile.length() > 0L) {
                wrapFileWithProviderOrNull(sourceFile)?.let { wrapped ->
                    return@withContext prepared.copy(uri = wrapped)
                }
            }
            val safeFileName = prepared.item.displayName.substringAfterLast('/').substringAfterLast('\\')
                .ifBlank { "item_${prepared.item.id}" }
            val previewDir = File(context.cacheDir, "collection_preview/${prepared.item.id}").apply { mkdirs() }
            val cachedPreviewFile = File(previewDir, safeFileName)
            val tempFile = File(previewDir, "${safeFileName}.share_tmp_${System.nanoTime()}")
            val copied = runCatching {
                IntegrityChecker.openOriginalInputStream(context, prepared.uri)?.use { input ->
                    FileOutputStream(tempFile).use { output ->
                        input.copyTo(output, 64 * 1024)
                    }
                    if (tempFile.exists() && tempFile.length() > 0L) {
                        if (!tempFile.renameTo(cachedPreviewFile)) {
                            tempFile.copyTo(cachedPreviewFile, overwrite = true)
                            tempFile.delete()
                        }
                        cachedPreviewFile.exists() && cachedPreviewFile.length() > 0L
                    } else {
                        false
                    }
                } ?: false
            }.getOrDefault(false)
            if (!copied) {
                runCatching { tempFile.delete() }
                return@withContext prepared
            }
            prepared.copy(
                uri = wrapFileWithProvider(cachedPreviewFile),
                localCacheFile = cachedPreviewFile
            )
        }

    /**
     * Mencari rekaman item backup beserta daftar bagian Telegram (`backup_parts`) yang lengkap
     * menggunakan fallback berlapis (ID -> SHA-256+ukuran -> sourceUri -> displayName+ukuran)
     * sehingga item yang pernah dicadangkan tetap bisa dilihat/diunduh meski ID sintetis atau terdapat duplikasi baris.
     */
    suspend fun resolveEffectiveBackupAndParts(
        targetItem: BackupItemEntity
    ): Pair<BackupItemEntity, List<BackupPartEntity>> = withContext(Dispatchers.IO) {
        val candidates = LinkedHashMap<String, BackupItemEntity>()
        if (!targetItem.id.startsWith("device_")) {
            dao.getItemById(targetItem.id)?.let { candidates[it.id] = it }
        }
        candidates.putIfAbsent(targetItem.id, targetItem)

        if (targetItem.sha256.isNotBlank() && targetItem.sizeBytes > 0L) {
            dao.findCompletedItemsByHashAndSize(targetItem.sha256, targetItem.sizeBytes)
                .forEach { candidates.putIfAbsent(it.id, it) }
        }
        if (targetItem.sourceUri.isNotBlank() && !targetItem.sourceUri.startsWith("deleted_local://")) {
            dao.getItemsBySourceUri(targetItem.sourceUri)
                .sortedByDescending { deduplicationRank(it) }
                .forEach { candidates.putIfAbsent(it.id, it) }
        }
        if (targetItem.displayName.isNotBlank() && targetItem.sizeBytes > 0L) {
            dao.findCompletedItemsByNameAndSize(targetItem.displayName, targetItem.sizeBytes)
                .forEach { candidates.putIfAbsent(it.id, it) }
        }

        var bestPartial: Pair<BackupItemEntity, List<BackupPartEntity>>? = null
        for (candidate in candidates.values) {
            if (candidate.id.startsWith("device_")) continue
            val validParts = dao.getPartsForItem(candidate.id)
                .filter { it.telegramFileId.isNotBlank() }
                .sortedBy { it.partIndex }
                .distinctBy { it.partIndex }
            if (validParts.isEmpty()) continue

            val partsSum = validParts.sumOf { it.partSizeBytes }
            val expectedCount = candidate.totalParts
            val matchesExpected = if (expectedCount > 0) {
                validParts.size == expectedCount
            } else {
                candidate.sizeBytes <= 0L || partsSum == candidate.sizeBytes
            }
            if (matchesExpected) {
                return@withContext candidate to validParts
            }
            if (bestPartial == null || validParts.size > bestPartial.second.size) {
                bestPartial = candidate to validParts
            }
        }
        bestPartial ?: (candidates.values.first() to emptyList())
    }

    suspend fun getEffectiveItemAndPartsForDetail(
        targetItem: BackupItemEntity
    ): Pair<BackupItemEntity, List<BackupPartEntity>> = resolveEffectiveBackupAndParts(targetItem)

    /**
     * Mengunduh semua bagian file dari Telegram menggunakan Backup Bot yang sesuai,
     * memverifikasi hash setiap bagian, menyusun ulang secara berurutan, memverifikasi SHA-256 akhir,
     * lalu menyimpannya ke folder Downloads/TelegramAutoBackup di perangkat.
     */
    suspend fun restoreBackedUpFile(itemId: String): Result<String> = withContext(Dispatchers.IO) {
        val initialItem = dao.getItemById(itemId)
            ?: return@withContext Result.failure(IllegalArgumentException("Data item backup tidak ditemukan."))
        restoreBackedUpFile(initialItem)
    }

    suspend fun restoreBackedUpFile(targetItem: BackupItemEntity): Result<String> = withContext(Dispatchers.IO) {
        val (item, parts) = resolveEffectiveBackupAndParts(targetItem)
        val effectiveItemId = item.id
        val effectiveTotalParts = if (item.totalParts > 0) item.totalParts else parts.size

        val botConfig = tokenStore.getBackupBotConfig()
            ?: return@withContext Result.failure(IllegalStateException("Backup Bot belum dikonfigurasi."))

        if (item.botId != 0L && item.botId != botConfig.effectiveBotId) {
            return@withContext Result.failure(
                IllegalStateException(
                    "File ini dicadangkan menggunakan Bot ID ${item.botId}, sedangkan Backup Bot aktif saat ini adalah ID ${botConfig.effectiveBotId}. Telegram mengikat file_id pada bot pengunggah asli."
                )
            )
        }

        val partsSizeSum = parts.sumOf { it.partSizeBytes }
        val isPartsComplete = parts.isNotEmpty() && (
            parts.size == effectiveTotalParts ||
                (item.sizeBytes > 0L && partsSizeSum == item.sizeBytes)
            )
        if (!isPartsComplete) {
            return@withContext Result.failure(
                IllegalStateException("Metadata bagian file tidak lengkap (${parts.size}/$effectiveTotalParts bagian).")
            )
        }

        val restoreTempDir = File(context.cacheDir, "restore_staging/$effectiveItemId").apply {
            deleteRecursively()
            mkdirs()
        }

        if (!IntegrityChecker.hasEnoughFreeDiskSpace(restoreTempDir, item.sizeBytes * 2)) {
            return@withContext Result.failure(
                IllegalStateException("Ruang penyimpanan perangkat tidak cukup untuk mengunduh dan menyusun ulang file (${formatBytes(item.sizeBytes)}).")
            )
        }

        val previousStatus = item.status
        val restoreStartedAt = System.currentTimeMillis()
        val restoreSpeedTracker = TransferSpeedTracker().apply { onStart(0L) }
        activeDownloadItemIds.add(effectiveItemId)
        coroutineContext[Job]?.let { activeDownloadJobs[effectiveItemId] = it }
        dao.updateStatus(effectiveItemId, JobStatus.DOWNLOADING.name, lastError = null)
        recordStatusTransition(effectiveItemId, TransferCanonicalStatus.DOWNLOADING.name)
        emitTransferProgress(
            item = item,
            currentPart = 1,
            totalParts = effectiveTotalParts.coerceAtLeast(1),
            transferredBytes = 0L,
            statusNote = "Menyiapkan unduhan ${item.displayName}...",
            operationType = TransferOperationType.RESTORE,
            canonicalStatus = TransferCanonicalStatus.DOWNLOADING,
            startedAtMillis = restoreStartedAt,
            measuredSpeedBytesPerSec = 0L,
            force = true
        )
        runCatching {
            BackupForegroundService.startQueueTransferService(
                context = context,
                isManualTrigger = true,
                triggerReason = "DOWNLOAD_RESTORE:$effectiveItemId"
            )
        }
        refreshAndroidTransferProgressNotification(forceUpdate = true)
        logger.log(
            level = "INFO",
            category = "DOWNLOAD",
            title = "Proses Download Dimulai: ${item.displayName}",
            message = "Mengunduh ${parts.size} bagian (${formatBytes(item.sizeBytes)}) dari Telegram."
        )

        try {
            class AbortRestorePartException(val userMessage: String) : RuntimeException(userMessage)
            val maxDownloadConcurrency = if (parts.size > 1) minOf(3, parts.size) else 1
            val downloadSemaphore = Semaphore(maxDownloadConcurrency)
            val partProgressMap = ConcurrentHashMap<Int, Long>()
            val downloadedPartsByIndex = ConcurrentHashMap<Int, File>()

            try {
                coroutineScope {
                    parts.map { part ->
                        async {
                            downloadSemaphore.withPermit {
                                coroutineContext.ensureActive()
                                val tempPartFile = File(restoreTempDir, "part_%03d.bin".format(part.partIndex))
                                val dlRes = backupClient.downloadFileById(
                                    token = botConfig.token,
                                    fileId = part.telegramFileId,
                                    destinationFile = tempPartFile,
                                    onProgressBytes = { partBytes ->
                                        partProgressMap[part.partIndex] = partBytes
                                        val liveTransferred = partProgressMap.values.sum().let { sum ->
                                            if (item.sizeBytes > 0L) sum.coerceAtMost(item.sizeBytes) else sum.coerceAtLeast(0L)
                                        }
                                        val liveSpeed = restoreSpeedTracker.onBytesTransferred(liveTransferred)
                                        emitTransferProgress(
                                            item = item,
                                            currentPart = part.partIndex,
                                            totalParts = effectiveTotalParts,
                                            transferredBytes = liveTransferred,
                                            statusNote = "Mengunduh bagian ${part.partIndex}/$effectiveTotalParts dari Telegram",
                                            operationType = TransferOperationType.RESTORE,
                                            canonicalStatus = TransferCanonicalStatus.DOWNLOADING,
                                            startedAtMillis = restoreStartedAt,
                                            measuredSpeedBytesPerSec = liveSpeed
                                        )
                                    }
                                )

                                when (dlRes) {
                                    is TelegramApiResult.Error -> {
                                        logger.log("ERROR", "RESTORE", "Gagal Mengunduh Bagian Restore: ${item.displayName}", dlRes.description)
                                        throw AbortRestorePartException(dlRes.description)
                                    }
                                    is TelegramApiResult.Success -> {
                                        val actualPartHash = IntegrityChecker.computeFileSha256(tempPartFile)
                                        if (tempPartFile.length() != part.partSizeBytes ||
                                            !actualPartHash.equals(part.partSha256, ignoreCase = true)
                                        ) {
                                            val err = "Integritas bagian ${part.partIndex}/$effectiveTotalParts tidak cocok (hash mismatch)."
                                            logger.log("ERROR", "RESTORE", "Kerusakan Bagian File: ${item.displayName}", err)
                                            throw AbortRestorePartException(err)
                                        }
                                        partProgressMap[part.partIndex] = part.partSizeBytes
                                        val liveTransferred = partProgressMap.values.sum().let { sum ->
                                            if (item.sizeBytes > 0L) sum.coerceAtMost(item.sizeBytes) else sum.coerceAtLeast(0L)
                                        }
                                        restoreSpeedTracker.onBytesTransferred(liveTransferred)
                                        downloadedPartsByIndex[part.partIndex] = tempPartFile
                                    }
                                }
                            }
                        }
                    }.awaitAll()
                }
            } catch (abort: AbortRestorePartException) {
                dao.updateStatus(effectiveItemId, previousStatus, lastError = "Restore gagal: ${abort.userMessage}")
                recordStatusTransition(effectiveItemId, TransferCanonicalStatus.FAILED.name)
                return@withContext Result.failure(IllegalStateException(abort.userMessage))
            }
            val downloadedPartFiles = parts.map { downloadedPartsByIndex.getValue(it.partIndex) }

            // Susun ulang semua bagian (ASSEMBLING) dan verifikasi SHA-256 akhir (VERIFYING) terhadap file asli
            dao.updateStatus(effectiveItemId, JobStatus.ASSEMBLING.name, lastError = null)
            var currentRestoreStage = TransferCanonicalStatus.ASSEMBLING
            val assembledFile = File(restoreTempDir, item.displayName)
            val isVerified = FileAssembler.assembleAndVerify(
                orderedPartFiles = downloadedPartFiles,
                destinationFile = assembledFile,
                expectedTotalSize = item.sizeBytes,
                expectedSha256 = item.sha256,
                onProgressBytes = { written ->
                    emitTransferProgress(
                        item = item,
                        currentPart = effectiveTotalParts,
                        totalParts = effectiveTotalParts,
                        transferredBytes = written,
                        statusNote = if (currentRestoreStage == TransferCanonicalStatus.VERIFYING) {
                            "Memverifikasi SHA-256 akhir..."
                        } else {
                            "Menyusun bagian file (${formatBytes(written)} / ${formatBytes(item.sizeBytes)})..."
                        },
                        operationType = TransferOperationType.RESTORE,
                        canonicalStatus = currentRestoreStage,
                        startedAtMillis = restoreStartedAt,
                        measuredSpeedBytesPerSec = restoreSpeedTracker.currentSpeed()
                    )
                },
                onStageChanged = { stageName ->
                    if (stageName == "VERIFYING") {
                        currentRestoreStage = TransferCanonicalStatus.VERIFYING
                        recordStatusTransition(effectiveItemId, TransferCanonicalStatus.VERIFYING.name)
                    } else {
                        currentRestoreStage = TransferCanonicalStatus.ASSEMBLING
                        recordStatusTransition(effectiveItemId, TransferCanonicalStatus.ASSEMBLING.name)
                    }
                    emitTransferProgress(
                        item = item,
                        currentPart = effectiveTotalParts,
                        totalParts = effectiveTotalParts,
                        transferredBytes = if (currentRestoreStage == TransferCanonicalStatus.VERIFYING) item.sizeBytes else 0L,
                        statusNote = if (currentRestoreStage == TransferCanonicalStatus.VERIFYING) {
                            "Memverifikasi SHA-256 akhir terhadap hash asli..."
                        } else {
                            "Menyusun bagian file secara berurutan..."
                        },
                        operationType = TransferOperationType.RESTORE,
                        canonicalStatus = currentRestoreStage,
                        startedAtMillis = restoreStartedAt,
                        measuredSpeedBytesPerSec = restoreSpeedTracker.currentSpeed()
                    )
                }
            )

            if (!isVerified) {
                val err = "Verifikasi SHA-256 akhir gagal! File hasil penyusunan tidak identik dengan file asli."
                dao.updateStatus(effectiveItemId, previousStatus, lastError = err)
                recordStatusTransition(effectiveItemId, TransferCanonicalStatus.FAILED.name)
                logger.log("ERROR", "RESTORE", "Verifikasi SHA-256 Gagal: ${item.displayName}", err)
                return@withContext Result.failure(IllegalStateException(err))
            }

            // Simpan ke MediaStore Downloads (Android 10+) atau app external Downloads
            val savedPathLabel = exportRestoredFileToPublicDownloads(assembledFile, item.displayName, item.mimeType)

            dao.upsertItem(
                item.copy(
                    status = JobStatus.RESTORED.name,
                    restoredPath = savedPathLabel,
                    updatedAt = System.currentTimeMillis(),
                    lastError = null
                )
            )
            recordStatusTransition(effectiveItemId, TransferCanonicalStatus.COMPLETED.name)
            logger.log(
                level = "SUCCESS",
                category = "RESTORE",
                title = "Unduh / Restore Berhasil: ${item.displayName}",
                message = "Disimpan di $savedPathLabel (SHA-256 cocok 100%)."
            )
            Result.success(savedPathLabel)
        } catch (ce: CancellationException) {
            runCatching {
                dao.updateStatus(
                    id = effectiveItemId,
                    status = previousStatus,
                    lastError = "Unduhan dihentikan sementara/dibatalkan."
                )
            }
            throw ce
        } finally {
            activeDownloadItemIds.remove(effectiveItemId)
            activeDownloadJobs.remove(effectiveItemId)
            restoreTempDir.deleteRecursively()
            clearActiveTransfer(effectiveItemId)
            refreshAndroidTransferProgressNotification(forceUpdate = false)
            if (!hasActiveTransfersOrDownloads()) {
                runCatching {
                    BackupForegroundService.notifyTransferQueueDrained(
                        context = context,
                        reason = "Proses unduh/restore selesai untuk $effectiveItemId"
                    )
                }
            }
        }
    }

    private fun exportRestoredFileToPublicDownloads(
        assembledFile: File,
        displayName: String,
        mimeType: String
    ): String {
        val safeFileName = displayName.substringAfterLast('/').substringAfterLast('\\').ifBlank {
            "restored_file_${System.currentTimeMillis()}"
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            // Gunakan application/octet-stream bila file tidak memiliki ekstensi atau berekstensi kustom
            // agar MediaStore Android tidak menambahkan ekstensi tambahan (.bin/.txt) pada DISPLAY_NAME asli.
            val ext = UniversalFileFormatResolver.extractExtension(safeFileName)
            val mediaStoreMime = if (ext.isEmpty() || mimeType.isBlank()) {
                "application/octet-stream"
            } else {
                mimeType
            }
            val contentValues = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeFileName)
                put(MediaStore.Downloads.MIME_TYPE, mediaStoreMime)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/TelegramAutoBackup")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val targetUri = runCatching { resolver.insert(collection, contentValues) }.getOrNull()
            if (targetUri != null) {
                val writtenOk = runCatching {
                    val outStream = resolver.openOutputStream(targetUri) ?: return@runCatching false
                    outStream.use { out ->
                        FileInputStream(assembledFile).use { input ->
                            val copied = input.copyTo(out, 64 * 1024)
                            out.flush()
                            copied == assembledFile.length()
                        }
                    }
                }.getOrDefault(false)
                if (writtenOk) {
                    contentValues.clear()
                    contentValues.put(MediaStore.Downloads.IS_PENDING, 0)
                    contentValues.put(MediaStore.Downloads.SIZE, assembledFile.length())
                    resolver.update(targetUri, contentValues, null, null)
                    return "Download/TelegramAutoBackup/$safeFileName"
                } else {
                    runCatching { resolver.delete(targetUri, null, null) }
                }
            }
        }

        // Fallback ke direktori unduhan aplikasi dengan nama file & ekstensi asli yang dipertahankan 100%
        val appDownloads = File(
            context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
            "TelegramAutoBackup"
        ).apply { mkdirs() }
        var finalDest = File(appDownloads, safeFileName)
        if (finalDest.exists() && finalDest.length() != assembledFile.length()) {
            val dotIdx = safeFileName.lastIndexOf('.')
            val baseName = if (dotIdx > 0) safeFileName.substring(0, dotIdx) else safeFileName
            val extSuffix = if (dotIdx > 0) safeFileName.substring(dotIdx) else ""
            var suffixCounter = 1
            while (finalDest.exists() && finalDest.length() != assembledFile.length() && suffixCounter <= 100) {
                finalDest = File(appDownloads, "$baseName ($suffixCounter)$extSuffix")
                suffixCounter++
            }
        }
        assembledFile.copyTo(finalDest, overwrite = true)
        return finalDest.absolutePath
    }

    // =========================================================================
    // PERSISTENT COVER THUMBNAIL ("SAMPUL TETAP DIPERTAHANKAN") &
    // AUTO PRE-DOWNLOAD SEBELUM FILE DITEKAN / DILIHAT
    // =========================================================================

    private fun getPersistentCoversDir(): File {
        return File(context.filesDir, "collection_covers").apply { mkdirs() }
    }

    private val SAFE_FILE_KEY_REGEX = Regex("[^a-zA-Z0-9._-]")

    private fun sanitizeFileKey(raw: String): String {
        return raw.replace(SAFE_FILE_KEY_REGEX, "_").take(90)
    }

    private fun getCoverFileCandidates(item: BackupItemEntity): List<File> {
        val dir = getPersistentCoversDir()
        val list = ArrayList<File>(3)
        list.add(File(dir, "cover_id_${sanitizeFileKey(item.id)}.jpg"))
        if (item.sha256.isNotBlank()) {
            list.add(File(dir, "cover_sha_${sanitizeFileKey(item.sha256)}.jpg"))
        }
        if (item.displayName.isNotBlank() && item.sizeBytes > 0L) {
            list.add(File(dir, "cover_ns_${sanitizeFileKey(item.displayName.lowercase())}_${item.sizeBytes}.jpg"))
        }
        return list
    }

    /**
     * Mengembalikan file sampul (cover thumbnail) persisten jika sudah tersimpan di penyimpanan internal aplikasi.
     * File sampul ini tetap bertahan walau file foto/video asli di perangkat telah dihapus.
     */
    fun getExistingPersistentCoverFile(item: BackupItemEntity): File? {
        val candidates = getCoverFileCandidates(item)
        val found = candidates.firstOrNull { it.exists() && it.length() > 0L } ?: return null
        val primaryById = candidates.first()
        if (found != primaryById && !primaryById.exists()) {
            runCatching { found.copyTo(primaryById, overwrite = true) }
        }
        return if (primaryById.exists() && primaryById.length() > 0L) primaryById else found
    }

    private fun isRobolectricRuntime(): Boolean {
        val fp = Build.FINGERPRINT
        return fp == null || fp.equals("robolectric", ignoreCase = true)
    }

    private fun isProgressiveSnapshotPlayable(file: File, isVideo: Boolean, isAudio: Boolean): Boolean {
        if (!file.exists() || file.length() <= 0L) return false
        if (!isVideo && !isAudio) return true
        if (isRobolectricRuntime()) return true
        val retriever = MediaMetadataRetriever()
        return try {
            FileInputStream(file).use { fis ->
                retriever.setDataSource(fis.fd)
            }
            val durationStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            val hasVideo = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)
            val hasAudio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO)
            val durationMs = durationStr?.toLongOrNull() ?: 0L
            durationMs > 0L || !hasVideo.isNullOrBlank() || !hasAudio.isNullOrBlank()
        } catch (_: Throwable) {
            // Jika ekstraksi metadata gagal pada snapshot parsial (misal moov di akhir pada MP4 atau frame audio awal),
            // izinkan snapshot dengan ukuran memadai (>=64KB audio atau >=256KB vidio) agar dekoder native MediaPlayer/VideoView
            // dapat memutarnya tanpa menunggu seluruh file selesai terunduh
            if (isAudio && file.length() >= 64 * 1024L) {
                true
            } else if (isVideo && file.length() >= 256 * 1024L) {
                true
            } else {
                false
            }
        } finally {
            runCatching { retriever.release() }
        }
    }

    /**
     * Memvalidasi bahwa file cache pratinjau utuh 100% sesuai ukuran asli item.
     * Jika ditemukan file parsial/korup sisa unduhan yang terputus dan tidak ada unduhan aktif,
     * hapus file parsial tersebut agar pemutaran ulang/restart tidak gagal dengan "Video tidak dapat diputar".
     */
    fun getValidCompletedPreviewCacheFile(item: BackupItemEntity): File? {
        val safeFileName = item.displayName.substringAfterLast('/').substringAfterLast('\\').ifBlank {
            "item_${item.id}"
        }
        val previewDir = File(context.cacheDir, "collection_preview/${item.id}")
        val cachedPreviewFile = File(previewDir, safeFileName)
        if (!cachedPreviewFile.exists()) return null
        val len = cachedPreviewFile.length()
        val isCompleteSize = len > 0L && (item.sizeBytes <= 0L || len == item.sizeBytes)
        if (isCompleteSize) {
            return cachedPreviewFile
        }
        val isDownloadActive = inFlightPreviewPreparations[item.id]?.isActive == true
        if (!isDownloadActive) {
            runCatching { cachedPreviewFile.delete() }
        }
        return null
    }

    private fun extractVolumeHintFromUri(uri: Uri?): String? {
        if (uri == null) return null
        if (uri.scheme.equals("content", ignoreCase = true)) {
            val authority = uri.authority?.lowercase().orEmpty()
            if (authority == MediaStore.AUTHORITY) {
                val firstSeg = uri.pathSegments.firstOrNull()?.trim()?.lowercase()
                if (!firstSeg.isNullOrBlank() &&
                    firstSeg != "external" &&
                    firstSeg != "picker" &&
                    firstSeg != "picker_get_content"
                ) {
                    return firstSeg
                }
            }
            if (authority == "com.android.externalstorage.documents") {
                val docId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
                    ?: runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
                val vol = docId?.substringBefore(':', "")?.trim()?.lowercase()
                if (!vol.isNullOrBlank() && vol != "primary" && vol != "home") {
                    return vol
                }
            }
        } else if (uri.scheme.equals("file", ignoreCase = true)) {
            val path = uri.path.orEmpty()
            if (path.startsWith("/storage/")) {
                val seg = path.removePrefix("/storage/").substringBefore('/').trim().lowercase()
                if (seg.isNotBlank() && seg != "emulated" && seg != "self") {
                    return seg
                }
            }
        }
        return null
    }

    private fun resolveQueryableMediaStoreVolumes(preferredVolumeHint: String? = null): List<String> {
        val volumes = LinkedHashSet<String>()
        val cleanHint = preferredVolumeHint?.trim()?.lowercase()
        if (!cleanHint.isNullOrBlank() &&
            cleanHint != "external" &&
            cleanHint != "picker" &&
            cleanHint != "picker_get_content"
        ) {
            volumes.add(cleanHint)
        }
        volumes.add("external")
        val secondaryVolumes = externalVolumeNamesProvider?.invoke()
            ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching { MediaStore.getExternalVolumeNames(context) }.getOrDefault(emptySet())
            } else {
                emptySet()
            }
        secondaryVolumes
            .map { it.trim().lowercase() }
            .filter {
                it.isNotBlank() &&
                    it != "external" &&
                    it != MediaStore.VOLUME_EXTERNAL_PRIMARY.lowercase()
            }
            .sorted()
            .forEach { volumes.add(it) }
        return volumes.toList()
    }

    private fun buildVolumeAwareMediaStoreCandidates(
        uri: Uri,
        descriptor: UniversalFileDescriptor
    ): List<Uri> {
        if (!uri.scheme.equals("content", ignoreCase = true) || uri.authority != MediaStore.AUTHORITY) {
            return listOf(uri)
        }
        val mediaId = uri.lastPathSegment?.toLongOrNull()?.takeIf { it > 0L } ?: return listOf(uri)
        val rawVolume = uri.pathSegments.firstOrNull()?.trim()?.lowercase()
        if (rawVolume.isNullOrBlank() || rawVolume == "picker" || rawVolume == "picker_get_content") {
            return listOf(uri)
        }
        val candidates = LinkedHashSet<Uri>(6)
        candidates.add(uri)
        when (descriptor.backupCategory) {
            BackupCategory.MUSIC -> {
                candidates.add(ContentUris.withAppendedId(MediaStore.Audio.Media.getContentUri(rawVolume), mediaId))
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    candidates.add(ContentUris.withAppendedId(MediaStore.Downloads.getContentUri(rawVolume), mediaId))
                }
            }
            BackupCategory.VIDEO -> {
                candidates.add(ContentUris.withAppendedId(MediaStore.Video.Media.getContentUri(rawVolume), mediaId))
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    candidates.add(ContentUris.withAppendedId(MediaStore.Downloads.getContentUri(rawVolume), mediaId))
                }
            }
            BackupCategory.PHOTO -> {
                candidates.add(ContentUris.withAppendedId(MediaStore.Images.Media.getContentUri(rawVolume), mediaId))
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    candidates.add(ContentUris.withAppendedId(MediaStore.Downloads.getContentUri(rawVolume), mediaId))
                }
            }
            BackupCategory.FILE -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    candidates.add(ContentUris.withAppendedId(MediaStore.Downloads.getContentUri(rawVolume), mediaId))
                }
                candidates.add(ContentUris.withAppendedId(MediaStore.Audio.Media.getContentUri(rawVolume), mediaId))
                candidates.add(ContentUris.withAppendedId(MediaStore.Video.Media.getContentUri(rawVolume), mediaId))
                candidates.add(ContentUris.withAppendedId(MediaStore.Images.Media.getContentUri(rawVolume), mediaId))
            }
        }
        candidates.add(ContentUris.withAppendedId(MediaStore.Files.getContentUri(rawVolume), mediaId))
        return candidates.toList()
    }

    private fun canReadUriBytesOrDescriptor(uri: Uri, requireStreamOpen: Boolean): Boolean {
        if (uri.scheme.equals("file", ignoreCase = true)) {
            val f = uri.path?.let { File(it) } ?: return false
            if (!f.exists() || !f.isFile || f.length() <= 0L || !f.canRead()) return false
            return runCatching {
                FileInputStream(f).use { it.read() != -1 }
            }.getOrDefault(false)
        }
        if (uri.scheme.equals("content", ignoreCase = true)) {
            if (!requireStreamOpen) {
                try {
                    val afd = context.contentResolver.openAssetFileDescriptor(uri, "r")
                    if (afd != null) {
                        val validAfd = afd.use { descriptor ->
                            val len = descriptor.length
                            val stat = runCatching { descriptor.parcelFileDescriptor.statSize }.getOrDefault(-1L)
                            len > 0L || stat > 0L || len == AssetFileDescriptor.UNKNOWN_LENGTH
                        }
                        if (validAfd) return true
                    }
                } catch (_: java.io.FileNotFoundException) {
                    return false
                } catch (_: Throwable) {
                    // Lanjutkan ke pengecekan openInputStream di bawah
                }
            }
            val streamOpened = try {
                context.contentResolver.openInputStream(uri)?.use { true } ?: false
            } catch (_: java.io.FileNotFoundException) {
                false
            } catch (_: Throwable) {
                false
            }
            if (streamOpened) return true

            if (requireStreamOpen) {
                val afdOpened = try {
                    context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                        afd.length > 0L ||
                            runCatching { afd.parcelFileDescriptor.statSize }.getOrDefault(-1L) > 0L ||
                            afd.length == AssetFileDescriptor.UNKNOWN_LENGTH
                    } ?: false
                } catch (_: Throwable) {
                    false
                }
                if (afdOpened) return true
            }
        }
        return false
    }

    private fun buildVolumeOrderedMediaCollections(
        volumeName: String,
        descriptor: UniversalFileDescriptor
    ): List<Uri> {
        val collections = ArrayList<Uri>(5)
        when (descriptor.backupCategory) {
            BackupCategory.MUSIC -> {
                collections.add(MediaStore.Audio.Media.getContentUri(volumeName))
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    collections.add(MediaStore.Downloads.getContentUri(volumeName))
                }
                collections.add(MediaStore.Files.getContentUri(volumeName))
                collections.add(MediaStore.Video.Media.getContentUri(volumeName))
                collections.add(MediaStore.Images.Media.getContentUri(volumeName))
            }
            BackupCategory.VIDEO -> {
                collections.add(MediaStore.Video.Media.getContentUri(volumeName))
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    collections.add(MediaStore.Downloads.getContentUri(volumeName))
                }
                collections.add(MediaStore.Files.getContentUri(volumeName))
                collections.add(MediaStore.Images.Media.getContentUri(volumeName))
                collections.add(MediaStore.Audio.Media.getContentUri(volumeName))
            }
            BackupCategory.PHOTO -> {
                collections.add(MediaStore.Images.Media.getContentUri(volumeName))
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    collections.add(MediaStore.Downloads.getContentUri(volumeName))
                }
                collections.add(MediaStore.Files.getContentUri(volumeName))
                collections.add(MediaStore.Video.Media.getContentUri(volumeName))
                collections.add(MediaStore.Audio.Media.getContentUri(volumeName))
            }
            BackupCategory.FILE -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    collections.add(MediaStore.Downloads.getContentUri(volumeName))
                }
                collections.add(MediaStore.Files.getContentUri(volumeName))
                collections.add(MediaStore.Audio.Media.getContentUri(volumeName))
                collections.add(MediaStore.Video.Media.getContentUri(volumeName))
                collections.add(MediaStore.Images.Media.getContentUri(volumeName))
            }
        }
        return collections
    }

    private fun queryReadableMediaStoreUriByNameAndSize(
        displayName: String,
        sizeBytes: Long,
        preferredVolumeHint: String?,
        descriptor: UniversalFileDescriptor,
        requireStreamOpen: Boolean
    ): Uri? {
        val cleanName = displayName.trim()
        if (cleanName.isBlank()) return null
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE
        )
        val selection = if (sizeBytes > 0L) {
            "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.SIZE} = ?"
        } else {
            "${MediaStore.MediaColumns.DISPLAY_NAME} = ?"
        }
        val args = if (sizeBytes > 0L) {
            arrayOf(cleanName, sizeBytes.toString())
        } else {
            arrayOf(cleanName)
        }
        val volumes = resolveQueryableMediaStoreVolumes(preferredVolumeHint)
        for (vol in volumes) {
            val collections = buildVolumeOrderedMediaCollections(vol, descriptor)
            for (collectionUri in collections) {
                val foundId = runCatching {
                    context.contentResolver.query(collectionUri, projection, selection, args, null)?.use { cursor ->
                        val idCol = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
                        val nameCol = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                        val sizeCol = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                        if (idCol >= 0) {
                            while (cursor.moveToNext()) {
                                val rowName = if (nameCol >= 0 && !cursor.isNull(nameCol)) cursor.getString(nameCol) else cleanName
                                val rowSize = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else sizeBytes
                                if (!rowName.equals(cleanName, ignoreCase = true)) continue
                                if (sizeBytes > 0L && rowSize != sizeBytes) continue
                                if (sizeBytes <= 0L && rowSize <= 0L) continue
                                val rowId = cursor.getLong(idCol)
                                if (rowId > 0L) {
                                    val candidateUri = ContentUris.withAppendedId(collectionUri, rowId)
                                    if (canReadUriBytesOrDescriptor(candidateUri, requireStreamOpen)) {
                                        return@use candidateUri
                                    }
                                }
                            }
                        }
                        null
                    }
                }.getOrNull()
                if (foundId != null) {
                    return foundId
                }
            }
        }
        return null
    }

    private fun queryReadableSafMetadataUriByNameAndSize(
        displayName: String,
        sizeBytes: Long,
        requireStreamOpen: Boolean
    ): Uri? {
        val cleanName = displayName.trim()
        if (cleanName.isBlank()) return null
        val matches = runCatching {
            dao.findSafMetadataByNameAndSizeSync(cleanName, sizeBytes)
        }.getOrDefault(emptyList())
        for (meta in matches) {
            val docUri = runCatching { Uri.parse(meta.docUri) }.getOrNull() ?: continue
            if (canReadUriBytesOrDescriptor(docUri, requireStreamOpen)) {
                return docUri
            }
        }
        return null
    }

    private fun resolveLocalMediaSource(
        item: BackupItemEntity,
        fallbackUriHint: Uri? = null,
        requireStreamOpen: Boolean = false,
        preferContentUriForUnsharedFiles: Boolean = false
    ): ResolvedLocalMediaSource? {
        if (item.sourceUri.startsWith("deleted_local://")) {
            return null
        }
        val descriptor = UniversalFileFormatResolver.resolve(item.displayName, item.mimeType)
        val rawUris = LinkedHashSet<Uri>(2)
        if (item.sourceUri.isNotBlank()) {
            runCatching { Uri.parse(item.sourceUri) }.getOrNull()?.let { rawUris.add(it) }
        }
        if (fallbackUriHint != null && !fallbackUriHint.toString().startsWith("deleted_local://")) {
            rawUris.add(fallbackUriHint)
        }
        if (rawUris.isEmpty()) return null

        var deferredReadableExternalFile: ResolvedLocalMediaSource? = null
        var firstVolumeHint: String? = null

        for (rawUri in rawUris) {
            if (firstVolumeHint == null) {
                firstVolumeHint = extractVolumeHintFromUri(rawUri)
            }
            if (rawUri.scheme.equals("file", ignoreCase = true)) {
                val localFile = rawUri.path?.let { File(it) }
                if (localFile != null && canReadUriBytesOrDescriptor(rawUri, requireStreamOpen)) {
                    val isCoveredByFileProvider = wrapFileWithProviderOrNull(localFile) != null
                    if (!preferContentUriForUnsharedFiles || isCoveredByFileProvider) {
                        return ResolvedLocalMediaSource(
                            uri = rawUri,
                            localFile = localFile,
                            resolvedFromFallback = rawUri.toString() != item.sourceUri
                        )
                    } else if (deferredReadableExternalFile == null) {
                        deferredReadableExternalFile = ResolvedLocalMediaSource(
                            uri = rawUri,
                            localFile = localFile,
                            resolvedFromFallback = rawUri.toString() != item.sourceUri
                        )
                    }
                }
            } else if (rawUri.scheme.equals("content", ignoreCase = true)) {
                val candidates = buildVolumeAwareMediaStoreCandidates(rawUri, descriptor)
                for (candidateUri in candidates) {
                    if (canReadUriBytesOrDescriptor(candidateUri, requireStreamOpen)) {
                        return ResolvedLocalMediaSource(
                            uri = candidateUri,
                            localFile = null,
                            resolvedFromFallback = candidateUri.toString() != item.sourceUri
                        )
                    }
                }
            }
        }

        // Fallback lintas volume MediaStore (termasuk MicroSD) & metadata SAF berdasarkan nama + ukuran file
        val mediaStoreFallback = queryReadableMediaStoreUriByNameAndSize(
            displayName = item.displayName,
            sizeBytes = item.sizeBytes,
            preferredVolumeHint = firstVolumeHint,
            descriptor = descriptor,
            requireStreamOpen = requireStreamOpen
        )
        if (mediaStoreFallback != null) {
            return ResolvedLocalMediaSource(
                uri = mediaStoreFallback,
                localFile = deferredReadableExternalFile?.localFile,
                resolvedFromFallback = mediaStoreFallback.toString() != item.sourceUri
            )
        }

        val safFallback = queryReadableSafMetadataUriByNameAndSize(
            displayName = item.displayName,
            sizeBytes = item.sizeBytes,
            requireStreamOpen = requireStreamOpen
        )
        if (safFallback != null) {
            return ResolvedLocalMediaSource(
                uri = safFallback,
                localFile = deferredReadableExternalFile?.localFile,
                resolvedFromFallback = safFallback.toString() != item.sourceUri
            )
        }

        return deferredReadableExternalFile
    }

    /**
     * Memeriksa apakah file ASLI masih ada di penyimpanan lokal perangkat (mengabaikan cache pratinjau internal).
     * Mendukung volume penyimpanan sekunder (MicroSD) MediaStore, SAF, dan resolusi fallback nama + ukuran.
     * Digunakan untuk membedakan item "Lokal + Cloud" vs "Hanya di Cloud".
     */
    fun isOriginalLocalFilePresent(item: BackupItemEntity): Boolean {
        return resolveLocalMediaSource(
            item = item,
            fallbackUriHint = null,
            requireStreamOpen = false,
            preferContentUriForUnsharedFiles = false
        ) != null
    }

    /**
     * Memeriksa apakah file sumber asli masih ada di perangkat lokal atau sudah ada di cache pratinjau secara utuh.
     */
    fun isLocalSourceOrPreviewAvailable(item: BackupItemEntity): Boolean {
        if (getValidCompletedPreviewCacheFile(item) != null) {
            return true
        }
        return isOriginalLocalFilePresent(item)
    }

    /**
     * Mengekstrak dan menyimpan sampul (cover thumbnail) dari file lokal atau cache pratinjau ke penyimpanan
     * internal aplikasi (`filesDir/collection_covers`) agar sampul tetap bertahan walau file asli dihapus.
     */
    suspend fun captureAndPersistCoverFromLocalOrCache(
        item: BackupItemEntity,
        explicitSourceFile: File? = null
    ): File? = withContext(Dispatchers.IO) {
        val descriptor = UniversalFileFormatResolver.resolve(item.displayName, item.mimeType)
        val isVisual = item.category == BackupCategory.PHOTO.name ||
            item.category == BackupCategory.VIDEO.name ||
            item.category == BackupCategory.MUSIC.name ||
            descriptor.supportsVisualThumbnail ||
            descriptor.formatFamily == UniversalFormatFamily.PHOTO ||
            descriptor.formatFamily == UniversalFormatFamily.VIDEO ||
            descriptor.formatFamily == UniversalFormatFamily.AUDIO

        if (!isVisual) return@withContext null

        val validCachedPreviewFile = getValidCompletedPreviewCacheFile(item)

        val directExplicitOrCache: File? = when {
            explicitSourceFile != null && explicitSourceFile.exists() && explicitSourceFile.length() > 0L -> explicitSourceFile
            validCachedPreviewFile != null -> validCachedPreviewFile
            else -> null
        }
        val resolvedLocal = if (directExplicitOrCache == null) {
            resolveLocalMediaSource(item = item, requireStreamOpen = false)
        } else null
        val resolvedLocalFile: File? = directExplicitOrCache ?: resolvedLocal?.localFile
        val sourceUri: Uri? = resolvedLocal?.uri ?: if (!item.sourceUri.startsWith("deleted_local://") && item.sourceUri.isNotBlank()) {
            runCatching { Uri.parse(item.sourceUri) }.getOrNull()
        } else null

        val canReadUri = if (resolvedLocalFile != null || resolvedLocal != null) {
            true
        } else if (sourceUri != null) {
            runCatching {
                IntegrityChecker.openOriginalInputStream(context, sourceUri)?.use { stream ->
                    stream.read() != -1
                } ?: false
            }.getOrDefault(false)
        } else {
            false
        }

        // Jika sumber lokal maupun cache belum tersedia (karena file asli telah dihapus dan belum diunduh dari Telegram),
        // kembalikan null agar ensureCollectionCoverAndPreview memulai pengunduhan otomatis dari Telegram!
        if (!canReadUri) {
            return@withContext null
        }

        val existingCover = getExistingPersistentCoverFile(item)
        if (existingCover != null) {
            syncCoverAliases(item, existingCover)
            return@withContext existingCover
        }

        val isVideo = item.category == BackupCategory.VIDEO.name ||
            descriptor.formatFamily == UniversalFormatFamily.VIDEO
        val isAudio = item.category == BackupCategory.MUSIC.name ||
            descriptor.formatFamily == UniversalFormatFamily.AUDIO

        val bitmap = decodeVisualCoverBitmap(
            item = item,
            localFile = resolvedLocalFile,
            sourceUri = sourceUri,
            isVideo = isVideo,
            isAudio = isAudio
        ) ?: return@withContext null

        persistCoverBitmapToDisk(item = item, bitmap = bitmap, recycleAfterSave = true)
    }

    /**
     * Menyimpan bitmap sampul hasil dekode (mis. dari thumbnail video di layar Koleksi) ke disk
     * agar sampul tetap instan pada sesi berikutnya & tetap muncul jika file lokal dihapus.
     */
    suspend fun persistDecodedCoverBitmapIfMissing(
        item: BackupItemEntity,
        bitmap: Bitmap
    ): File? = withContext(Dispatchers.IO) {
        val existingCover = getExistingPersistentCoverFile(item)
        if (existingCover != null) {
            syncCoverAliases(item, existingCover)
            return@withContext existingCover
        }
        persistCoverBitmapToDisk(item = item, bitmap = bitmap, recycleAfterSave = false)
    }

    private fun persistCoverBitmapToDisk(
        item: BackupItemEntity,
        bitmap: Bitmap,
        recycleAfterSave: Boolean
    ): File? {
        val targetCandidates = getCoverFileCandidates(item)
        val primaryCoverFile = targetCandidates.firstOrNull() ?: return null
        val savedOk = try {
            runCatching {
                FileOutputStream(primaryCoverFile).use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)
                    out.fd.sync()
                }
                primaryCoverFile.exists() && primaryCoverFile.length() > 0L
            }.getOrDefault(false)
        } finally {
            if (recycleAfterSave) {
                runCatching {
                    if (!bitmap.isRecycled) {
                        bitmap.recycle()
                    }
                }
            }
        }
        if (!savedOk) return null
        syncCoverAliases(item, primaryCoverFile)
        return primaryCoverFile
    }

    /**
     * Mengekstrak metadata lagu/musik (judul, artis, album, durasi, lirik) serta sampul album (cover art)
     * di background thread (Dispatchers.IO) untuk ditampilkan pada pemutar musik bawaan aplikasi.
     */
    suspend fun extractAudioMetadata(
        item: BackupItemEntity,
        localFile: File?,
        mediaUri: Uri?
    ): AudioTrackMetadata = withContext(Dispatchers.IO) {
        var title: String? = null
        var artist: String? = null
        var album: String? = null
        var durationMs: Long? = null

        val retriever = MediaMetadataRetriever()
        try {
            var sourceSet = false
            if (localFile != null && localFile.exists() && localFile.length() > 0L) {
                runCatching {
                    retriever.setDataSource(localFile.absolutePath)
                    sourceSet = true
                }
            }
            if (!sourceSet && mediaUri != null) {
                runCatching {
                    if (mediaUri.scheme == "file" && mediaUri.path != null) {
                        retriever.setDataSource(mediaUri.path)
                    } else {
                        retriever.setDataSource(context, mediaUri)
                    }
                    sourceSet = true
                }
            }
            if (sourceSet) {
                title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }
                artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.takeIf { it.isNotBlank() }
                    ?: retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST)?.takeIf { it.isNotBlank() }
                album = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)?.takeIf { it.isNotBlank() }
                durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            }
        } catch (_: Throwable) {
        } finally {
            runCatching { retriever.release() }
        }

        val coverFile = runCatching {
            captureAndPersistCoverFromLocalOrCache(item, explicitSourceFile = localFile)
                ?: getExistingPersistentCoverFile(item)
        }.getOrNull()

        val extractedLyrics = runCatching {
            BackupMediaMetadataHelper.extractAudioLyrics(
                context = context,
                localFile = localFile,
                mediaUri = mediaUri,
                displayName = item.displayName
            )
        }.getOrNull()

        AudioTrackMetadata(
            title = title ?: item.displayName.substringBeforeLast('.').ifBlank { item.displayName },
            artist = artist,
            album = album,
            durationMs = durationMs,
            coverFile = coverFile,
            lyrics = extractedLyrics
        )
    }

    private fun syncCoverAliases(item: BackupItemEntity, sourceCoverFile: File) {
        if (!sourceCoverFile.exists() || sourceCoverFile.length() <= 0L) return
        val candidates = getCoverFileCandidates(item)
        for (dest in candidates) {
            if (dest.absolutePath != sourceCoverFile.absolutePath && (!dest.exists() || dest.length() == 0L)) {
                runCatching { sourceCoverFile.copyTo(dest, overwrite = true) }
            }
        }
    }

    private fun decodeVisualCoverBitmap(
        item: BackupItemEntity,
        localFile: File?,
        sourceUri: Uri?,
        isVideo: Boolean,
        isAudio: Boolean = false
    ): Bitmap? {
        if (isAudio) {
            val extractedAudioArt = BackupMediaMetadataHelper.extractAudioArtworkBitmap(
                context = context,
                sourceUri = sourceUri,
                localFile = localFile,
                maxDim = 480
            )
            if (extractedAudioArt != null && extractedAudioArt.width > 0 && extractedAudioArt.height > 0) {
                return extractedAudioArt
            }
            return renderRichCoverPosterBitmap(item = item, isVideo = false, isAudio = true)
        }

        if (isVideo) {
            val extractedVideoFrame = BackupMediaMetadataHelper.extractVideoThumbnailBitmap(
                context = context,
                sourceUri = sourceUri,
                localFile = localFile,
                maxDim = 480
            )
            if (extractedVideoFrame != null && extractedVideoFrame.width > 0 && extractedVideoFrame.height > 0) {
                return extractedVideoFrame
            }
        } else {
            val decodedPhoto = BackupMediaMetadataHelper.extractImageThumbnailBitmap(
                context = context,
                sourceUri = sourceUri,
                localFile = localFile,
                maxDim = 480
            )
            if (decodedPhoto != null && decodedPhoto.width > 0 && decodedPhoto.height > 0) {
                return decodedPhoto
            }
        }

        // Fallback poster visual jika dekoder perangkat tidak mendukung format mentah tertentu
        return renderRichCoverPosterBitmap(item = item, isVideo = isVideo, isAudio = false)
    }

    private fun scaleDownBitmap(source: Bitmap, maxDimension: Int): Bitmap {
        val w = source.width
        val h = source.height
        if (w <= maxDimension && h <= maxDimension) return source
        val ratio = w.toFloat() / h.toFloat()
        val (targetW, targetH) = if (w >= h) {
            maxDimension to (maxDimension / ratio).toInt().coerceAtLeast(1)
        } else {
            (maxDimension * ratio).toInt().coerceAtLeast(1) to maxDimension
        }
        return runCatching {
            val scaled = Bitmap.createScaledBitmap(source, targetW, targetH, true)
            if (scaled !== source && !source.isRecycled) {
                runCatching { source.recycle() }
            }
            scaled
        }.getOrDefault(source)
    }

    /**
     * Membuat sampul visual kaya (poster thumbnail) yang unik untuk setiap file berdasarkan hash/nama file
     * ketika decoder perangkat tidak dapat membaca frame codec mentah atau ketika file musik tidak memiliki embedded cover.
     */
    private fun renderRichCoverPosterBitmap(
        item: BackupItemEntity,
        isVideo: Boolean,
        isAudio: Boolean = false
    ): Bitmap {
        val sizePx = 320
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val seed = (item.sha256.ifBlank { item.displayName }).hashCode()

        val palettes = listOf(
            intArrayOf(0xFF0F2027.toInt(), 0xFF203A43.toInt(), 0xFF2C5364.toInt(), 0xFF38BDF8.toInt()),
            intArrayOf(0xFF1A1C2E.toInt(), 0xFF2D1B4E.toInt(), 0xFF4A2574.toInt(), 0xFFA855F7.toInt()),
            intArrayOf(0xFF0B2522.toInt(), 0xFF134E4A.toInt(), 0xFF0F766E.toInt(), 0xFF10B981.toInt()),
            intArrayOf(0xFF27151D.toInt(), 0xFF4C1D3D.toInt(), 0xFF831843.toInt(), 0xFFF43F5E.toInt()),
            intArrayOf(0xFF1E293B.toInt(), 0xFF1E3A8A.toInt(), 0xFF1D4ED8.toInt(), 0xFF60A5FA.toInt())
        )
        val palette = palettes[(seed.toUInt() % palettes.size.toUInt()).toInt()]

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f,
                0f,
                sizePx.toFloat(),
                sizePx.toFloat(),
                intArrayOf(palette[0], palette[1], palette[2]),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRect(0f, 0f, sizePx.toFloat(), sizePx.toFloat(), bgPaint)

        // Elemen lanskap / piringan musik visual
        val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette[3]
            alpha = 65
        }
        if (isAudio) {
            // Gambar piringan hitam / gelombang musik untuk sampul album musik
            val discPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0x66000000
            }
            canvas.drawCircle(sizePx / 2f, sizePx / 2f - 18f, 92f, discPaint)
            canvas.drawCircle(sizePx / 2f, sizePx / 2f - 18f, 64f, accentPaint)
            val centerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = palette[3]
                alpha = 180
            }
            canvas.drawCircle(sizePx / 2f, sizePx / 2f - 18f, 22f, centerPaint)
        } else {
            val sunX = 75f + ((seed.toUInt() % 170u).toFloat())
            val sunY = 70f + (((seed ushr 4).toUInt() % 65u).toFloat())
            canvas.drawCircle(sunX, sunY, 44f, accentPaint)
        }

        val hillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette[3]
            alpha = 42
        }
        canvas.drawOval(RectF(-40f, 185f, 240f, 360f), hillPaint)
        canvas.drawOval(RectF(95f, 165f, 370f, 360f), hillPaint)

        // Bingkai tengah sampul
        val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x55000000
        }
        canvas.drawRoundRect(RectF(28f, 36f, sizePx - 28f, sizePx - 36f), 28f, 28f, cardPaint)

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt()
            textSize = 22f
            isFakeBoldText = true
            textAlign = Paint.Align.CENTER
        }
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFD1FAE5.toInt()
            textSize = 16f
            textAlign = Paint.Align.CENTER
        }

        val kindLabel = when {
            isAudio -> "SAMPUL MUSIK"
            isVideo -> "PRATINJAU VIDEO"
            else -> "PRATINJAU FOTO"
        }
        val shortName = item.displayName.take(20)
        canvas.drawText(kindLabel, sizePx / 2f, sizePx / 2f - 8f, subPaint)
        canvas.drawText(shortName, sizePx / 2f, sizePx / 2f + 24f, titlePaint)
        canvas.drawText(formatBytes(item.sizeBytes), sizePx / 2f, sizePx / 2f + 50f, subPaint)

        return bmp
    }

    /**
     * Memastikan sampul (cover thumbnail) tersedia dan otomatis memulai proses pengunduhan tampilan dari Telegram
     * di latar belakang apabila file asli di perangkat telah dihapus — bahkan sebelum pengguna menekan file tersebut.
     */
    suspend fun ensureCollectionCoverAndPreview(targetItem: BackupItemEntity): File? = withContext(Dispatchers.IO) {
        val dbItem = dao.getItemById(targetItem.id)
        val item = if (dbItem != null &&
            !dbItem.sourceUri.startsWith("deleted_local://") &&
            targetItem.sourceUri.isNotBlank() &&
            !targetItem.sourceUri.startsWith("deleted_local://") &&
            dbItem.sourceUri != targetItem.sourceUri
        ) {
            dbItem.copy(sourceUri = targetItem.sourceUri)
        } else {
            dbItem ?: targetItem
        }
        val descriptor = UniversalFileFormatResolver.resolve(item.displayName, item.mimeType)
        val isVisual = item.category == BackupCategory.PHOTO.name ||
            item.category == BackupCategory.VIDEO.name ||
            item.category == BackupCategory.MUSIC.name ||
            descriptor.supportsVisualThumbnail ||
            descriptor.formatFamily == UniversalFormatFamily.PHOTO ||
            descriptor.formatFamily == UniversalFormatFamily.VIDEO ||
            descriptor.formatFamily == UniversalFormatFamily.AUDIO

        if (!isVisual) return@withContext null

        // 1. Jika file lokal atau cache pratinjau tersedia, ekstrak & simpan sampul sekarang juga
        val localOrCacheCover = captureAndPersistCoverFromLocalOrCache(item)
        if (localOrCacheCover != null) {
            return@withContext localOrCacheCover
        }

        val existingPrep = inFlightPreviewPreparations[item.id]
        if (existingPrep != null) {
            existingPrep.join()
            val existing = getExistingPersistentCoverFile(item)
            if (existing != null) return@withContext existing
            val cachedFile = getValidCompletedPreviewCacheFile(item)
            if (cachedFile != null) {
                val created = captureAndPersistCoverFromLocalOrCache(item, explicitSourceFile = cachedFile)
                if (created != null) return@withContext created
            }
        }

        // Jangan jalankan pengunduhan sampul latar belakang item lain saat pengguna sedang membuka pratinjau
        // atau saat proses upload aktif agar melihat gambar/video tetap kencang penuh
        if (activeUserPreviewCount.get() > 0 || activeUploadSlotCounter.get() > 0) {
            return@withContext getExistingPersistentCoverFile(item)
        }

        // 2. Jika file asli telah dihapus dari perangkat, lakukan auto-fetch latar belakang
        //    untuk FOTO atau VIDEO kecil single-part (<= 15 MB) agar sampul foto & video tetap terlihat
        //    tanpa membebani jaringan/CPU pada file berukuran besar.
        val isAutoFetchEligibleMedia = (
            item.category == BackupCategory.PHOTO.name ||
                descriptor.formatFamily == UniversalFormatFamily.PHOTO ||
                item.category == BackupCategory.VIDEO.name ||
                descriptor.formatFamily == UniversalFormatFamily.VIDEO
            ) && item.sizeBytes in 1L..(15L * 1024L * 1024L)
        if (!isAutoFetchEligibleMedia) {
            return@withContext getExistingPersistentCoverFile(item)
        }

        val (_, resolvedParts) = resolveEffectiveBackupAndParts(item)
        val canDownloadFromTelegram = resolvedParts.size == 1 && tokenStore.getBackupBotConfig() != null

        if (!canDownloadFromTelegram) {
            return@withContext getExistingPersistentCoverFile(item)
        }

        val existingDeferred = inFlightCoverDownloads[item.id]
        if (existingDeferred != null && existingDeferred.isActive) {
            return@withContext existingDeferred.await()
        }

        val deferred = scope.async {
            autoCoverDownloadSemaphore.withPermit {
                if (activeUserPreviewCount.get() > 0 || activeUploadSlotCounter.get() > 0) {
                    return@withPermit getExistingPersistentCoverFile(item)
                }
                val prepResult = prepareItemForPreviewOrOpen(item, isUserInteractive = false)
                val downloadedFile = prepResult.getOrNull()?.localCacheFile
                captureAndPersistCoverFromLocalOrCache(item, explicitSourceFile = downloadedFile)
                    ?: getExistingPersistentCoverFile(item)
            }
        }
        inFlightCoverDownloads[item.id] = deferred
        try {
            deferred.await()
        } finally {
            inFlightCoverDownloads.remove(item.id, deferred)
        }
    }

    // =========================================================================
    // MANAJEMEN CACHE PRATINJAU (HAPUS MANUAL & PENGHAPUS CACHE OTOMATIS)
    // =========================================================================

    /**
     * Menghitung total ukuran byte cache pratinjau foto/video/musik yang telah dilihat sebelumnya.
     * Sampul kecil (collection_covers di filesDir) tetap dipertahankan agar galeri Koleksi tetap instan.
     */
    suspend fun calculatePreviewCacheSizeBytes(): Long = withContext(Dispatchers.IO) {
        val cacheFolders = listOf(
            File(context.cacheDir, "collection_preview"),
            File(context.cacheDir, "preview_parts"),
            File(context.cacheDir, "preview_staging"),
            File(context.cacheDir, "restore_staging"),
            File(context.cacheDir, "backup_staging")
        )
        var total = 0L
        for (folder in cacheFolders) {
            runCatching {
                if (folder.exists()) {
                    folder.walkTopDown().filter { it.isFile }.forEach { total += it.length() }
                }
            }
        }
        runCatching {
            val externalCache = context.externalCacheDir
            if (externalCache != null && externalCache.exists()) {
                val extPreview = File(externalCache, "collection_preview")
                if (extPreview.exists()) {
                    extPreview.walkTopDown().filter { it.isFile }.forEach { total += it.length() }
                }
            }
        }
        total
    }

    /**
     * Menghapus seluruh cache memory dan penyimpanan disk (internal cache, external cache, Coil disk/memory cache,
     * serta LruCache bitmap thumbnail) secara menyeluruh sehingga tidak sekadar tampilan atau gimik.
     * Mengembalikan pasangan (jumlahFileDihapus, totalBytesDibebaskan).
     */
    @OptIn(coil.annotation.ExperimentalCoilApi::class)
    suspend fun clearPreviewCacheNow(isAutoTriggered: Boolean = false): Pair<Int, Long> = withContext(Dispatchers.IO) {
        var deletedCount = 0
        var freedBytes = 0L

        val cacheFolders = listOf(
            File(context.cacheDir, "collection_preview"),
            File(context.cacheDir, "preview_parts"),
            File(context.cacheDir, "preview_staging"),
            File(context.cacheDir, "restore_staging"),
            File(context.cacheDir, "backup_staging")
        )

        for (folder in cacheFolders) {
            runCatching {
                if (folder.exists()) {
                    folder.walkTopDown().filter { it.isFile }.forEach { file ->
                        freedBytes += file.length()
                        deletedCount++
                    }
                    folder.deleteRecursively()
                    folder.mkdirs()
                }
            }
        }

        // 2. Bersihkan seluruh file di dalam context.externalCacheDir jika ada
        runCatching {
            val extCache = context.externalCacheDir
            if (extCache != null && extCache.exists()) {
                extCache.listFiles()?.forEach { fileOrDir ->
                    runCatching {
                        if (fileOrDir.isFile) {
                            freedBytes += fileOrDir.length()
                            deletedCount++
                            fileOrDir.delete()
                        } else if (fileOrDir.isDirectory) {
                            extCache.walkTopDown().filter { it.isFile }.forEach { f ->
                                freedBytes += f.length()
                                deletedCount++
                            }
                            fileOrDir.deleteRecursively()
                        }
                    }
                }
            }
        }

        // 3. Bersihkan Coil disk cache & memory cache
        runCatching {
            val loader = coil.Coil.imageLoader(context)
            loader.diskCache?.clear()
            loader.memoryCache?.clear()
        }

        // 4. Bersihkan memori cache bitmap thumbnail galeri
        runCatching {
            CollectionCoverMemoryCache.clear()
        }

        _progressiveStreamMap.value = emptyMap()
        preferences.recordCacheClearedTime(System.currentTimeMillis())

        if (deletedCount > 0 || !isAutoTriggered) {
            logger.log(
                level = "INFO",
                category = "CACHE",
                title = if (isAutoTriggered) "Cache Memory Dihapus Otomatis" else "Cache Memory Dihapus Total",
                message = "Berhasil menghapus $deletedCount file cache (${formatBytes(freedBytes)} dibebaskan dari cache memory & disk)."
            )
        }
        deletedCount to freedBytes
    }

    /**
     * Menjalankan penghapusan cache pratinjau otomatis sesuai interval pilihan pengguna:
     * Off, 5 menit, 15 menit, 30 menit, 1 jam, 5 jam, atau 24 jam.
     */
    suspend fun runAutoClearPreviewCacheIfDue(nowMillis: Long = System.currentTimeMillis()): Boolean = withContext(Dispatchers.IO) {
        val snap = preferences.getSnapshot()
        val intervalMs = snap.autoClearCacheInterval.intervalMillis
        if (intervalMs <= 0L) return@withContext false
        if (activeUserPreviewCount.get() > 0) return@withContext false

        val previewDir = File(context.cacheDir, "collection_preview")
        if (!previewDir.exists()) return@withContext false

        val lastCleared = snap.lastCacheClearedAt
        var clearedAny = false

        // Hapus file pratinjau yang sudah melewati batas usia interval atau jika jadwal global sudah jatuh tempo
        val globalDue = lastCleared > 0L && (nowMillis - lastCleared) >= intervalMs
        if (globalDue) {
            val (count, _) = clearPreviewCacheNow(isAutoTriggered = true)
            return@withContext count > 0
        }

        previewDir.listFiles()?.forEach { itemDir ->
            val files = itemDir.walkTopDown().filter { it.isFile }.toList()
            val newestModified = files.maxOfOrNull { it.lastModified() } ?: itemDir.lastModified()
            if (newestModified > 0L && (nowMillis - newestModified) >= intervalMs) {
                itemDir.deleteRecursively()
                clearedAny = true
            }
        }
        val stagingRoot = File(context.cacheDir, "preview_staging")
        if (stagingRoot.exists()) {
            stagingRoot.listFiles()?.forEach { itemStagingDir ->
                val files = itemStagingDir.walkTopDown().filter { it.isFile }.toList()
                val newestModified = files.maxOfOrNull { it.lastModified() } ?: itemStagingDir.lastModified()
                if (newestModified > 0L && (nowMillis - newestModified) >= intervalMs) {
                    itemStagingDir.deleteRecursively()
                    clearedAny = true
                }
            }
        }
        if (clearedAny) {
            preferences.recordCacheClearedTime(nowMillis)
        } else if (lastCleared == 0L) {
            preferences.recordCacheClearedTime(nowMillis)
        }
        clearedAny
    }

    // =========================================================================
    // OPSI MENGHAPUS FILE DARI KOLEKSI & PERANGKAT
    // =========================================================================

    /**
     * Menghapus foto, video, atau file dari halaman Koleksi sesuai mode yang dipilih pengguna:
     * - DELETE_FROM_COLLECTION_AND_DEVICE: menghapus file dari Koleksi, perangkat, database, cache, dan pesan Telegram.
     * - DELETE_LOCAL_ONLY_KEEP_COVER: menghapus file asli di perangkat saja namun tetap mempertahankan sampul & cadangan di Koleksi.
     */
    suspend fun deleteCollectionItem(
        targetItem: BackupItemEntity,
        mode: DeleteCollectionMode = DeleteCollectionMode.DELETE_FROM_COLLECTION_AND_DEVICE
    ): Result<DeleteCollectionResult> = withContext(Dispatchers.IO) {
        try {
            val dbItem = dao.getItemById(targetItem.id)
            val effectiveItem = dbItem ?: targetItem

            when (mode) {
                DeleteCollectionMode.DELETE_LOCAL_ONLY_KEEP_COVER -> {
                    // 1. Pastikan sampul (cover thumbnail) sudah disimpan secara permanen terlebih dahulu
                    val coverFile = captureAndPersistCoverFromLocalOrCache(effectiveItem)
                        ?: getExistingPersistentCoverFile(effectiveItem)

                    // 2. Hapus file asli di perangkat lokal & cache pratinjau ukuran penuh
                    val localDeleted = deletePhysicalLocalSource(effectiveItem.sourceUri)
                    File(context.cacheDir, "collection_preview/${effectiveItem.id}").deleteRecursively()
                    File(context.cacheDir, "preview_staging/${effectiveItem.id}").deleteRecursively()

                    if (effectiveItem.sourceUri.isNotBlank() && !effectiveItem.sourceUri.startsWith("deleted_local://")) {
                        preferences.markUriLocalFileDeletedKeepCover(effectiveItem.sourceUri)
                    }

                    // 3. Perbarui entitas di database agar menunjuk ke penanda lokal telah dihapus namun tetap COMPLETED
                    // Jangan mengubah createdAt atau updatedAt ke waktu sekarang agar posisi urutan di Koleksi tidak melompat ke atas!
                    if (dbItem != null) {
                        dao.upsertItem(
                            dbItem.copy(
                                sourceUri = "deleted_local://${dbItem.id}",
                                restoredPath = null,
                                createdAt = dbItem.createdAt,
                                updatedAt = dbItem.updatedAt
                            )
                        )
                    }

                    logger.log(
                        level = "INFO",
                        category = "CATALOG",
                        title = "File Lokal Dihapus (Sampul Dipertahankan): ${effectiveItem.displayName}",
                        message = "File asli di perangkat dihapus untuk menghemat ruang. Sampul & cadangan Telegram tetap tersedia di Koleksi."
                    )

                    Result.success(
                        DeleteCollectionResult(
                            deletedFromCollection = false,
                            localFileDeleted = localDeleted,
                            telegramMessagesDeleted = 0,
                            coverPreserved = coverFile != null,
                            summaryMessage = "File asli '${effectiveItem.displayName}' dihapus dari perangkat. Sampul & cadangan di Koleksi tetap dipertahankan."
                        )
                    )
                }

                DeleteCollectionMode.DELETE_FROM_COLLECTION_AND_DEVICE -> {
                    // 1. Batalkan seluruh antrean, pratinjau, maupun unduhan sampul yang masih berjalan untuk item ini
                    activeItemJobs[effectiveItem.id]?.cancel()
                    activeItemJobs.remove(effectiveItem.id)
                    inFlightPreviewPreparations[effectiveItem.id]?.cancel()
                    inFlightCoverDownloads.remove(effectiveItem.id)?.cancel()
                    clearActiveTransfer(effectiveItem.id)

                    // 2. Kumpulkan seluruh baris terkait di database (ID, sourceUri, sha256+ukuran, atau nama+ukuran)
                    //    agar tidak ada baris duplikat/alias yang tertinggal dan memaksa pengguna menghapus 2x.
                    val matchingDbItems = LinkedHashMap<String, BackupItemEntity>()
                    if (dbItem != null) {
                        matchingDbItems[dbItem.id] = dbItem
                    }
                    val allSnapshot = dao.getAllItemsSnapshot()
                    for (candidate in allSnapshot) {
                        val uriMatches = effectiveItem.sourceUri.isNotBlank() &&
                            candidate.sourceUri == effectiveItem.sourceUri
                        val shaMatches = effectiveItem.sha256.isNotBlank() &&
                            effectiveItem.sizeBytes > 0L &&
                            candidate.sha256.equals(effectiveItem.sha256, ignoreCase = true) &&
                            candidate.sizeBytes == effectiveItem.sizeBytes
                        val nameSizeMatches = effectiveItem.displayName.isNotBlank() &&
                            effectiveItem.sizeBytes > 0L &&
                            candidate.displayName.equals(effectiveItem.displayName, ignoreCase = true) &&
                            candidate.sizeBytes == effectiveItem.sizeBytes
                        if (uriMatches || shaMatches || nameSizeMatches) {
                            matchingDbItems[candidate.id] = candidate
                        }
                    }

                    // 3. Tandai seluruh URI terkait sebagai terhapus SEBELUM operasi jaringan agar pemindai
                    //    atau tampilan Koleksi tidak memunculkannya kembali.
                    val urisToHide = LinkedHashSet<String>()
                    if (effectiveItem.sourceUri.isNotBlank()) {
                        urisToHide.add(effectiveItem.sourceUri)
                    }
                    for (matched in matchingDbItems.values) {
                        if (matched.sourceUri.isNotBlank()) {
                            urisToHide.add(matched.sourceUri)
                        }
                    }
                    if (urisToHide.isNotEmpty()) {
                        preferences.markUrisDeletedFromCollection(urisToHide)
                    }

                    // 4. Ambil daftar pesan Telegram & hapus baris DB + cache + file lokal TERLEBIH DAHULU
                    //    agar item langsung hilang seketika di UI tanpa menunggu jaringan Telegram selesai.
                    val dbIdsToDelete = matchingDbItems.keys.toList()
                    val allParts = if (dbIdsToDelete.isNotEmpty()) {
                        dbIdsToDelete.chunked(200).flatMap { dao.getPartsForItemIds(it) }
                    } else {
                        emptyList()
                    }

                    for (itemToDelete in matchingDbItems.values) {
                        activeItemJobs[itemToDelete.id]?.cancel()
                        activeItemJobs.remove(itemToDelete.id)
                        inFlightPreviewPreparations[itemToDelete.id]?.cancel()
                        inFlightCoverDownloads.remove(itemToDelete.id)?.cancel()
                        clearActiveTransfer(itemToDelete.id)
                    }

                    if (dbIdsToDelete.isNotEmpty()) {
                        dbIdsToDelete.chunked(200).forEach { chunk ->
                            dao.deletePartsForItemIds(chunk)
                            dao.deleteItemsByIds(chunk)
                        }
                    }

                    var localDeleted = false
                    for (uriStr in urisToHide) {
                        if (deletePhysicalLocalSource(uriStr)) {
                            localDeleted = true
                        }
                    }
                    for (itemToDelete in matchingDbItems.values) {
                        File(context.cacheDir, "collection_preview/${itemToDelete.id}").deleteRecursively()
                        File(context.cacheDir, "preview_staging/${itemToDelete.id}").deleteRecursively()
                        deletePersistentCoversForItem(itemToDelete)
                    }
                    File(context.cacheDir, "collection_preview/${effectiveItem.id}").deleteRecursively()
                    File(context.cacheDir, "preview_staging/${effectiveItem.id}").deleteRecursively()
                    deletePersistentCoversForItem(effectiveItem)

                    // 5. Hapus pesan cadangan Telegram secara paralel (maks 4) dengan batas waktu per request
                    val deletedTelegramMessages = AtomicInteger(0)
                    val botConfig = tokenStore.getBackupBotConfig()
                    if (botConfig != null && botConfig.token.isNotBlank() && allParts.isNotEmpty()) {
                        val deleteSemaphore = Semaphore(4)
                        coroutineScope {
                            allParts.mapNotNull { part ->
                                val targetChat = if (part.chatId != 0L) part.chatId else botConfig.verifiedChatId
                                if (targetChat != 0L && part.telegramMessageId > 0L) {
                                    async(Dispatchers.IO) {
                                        deleteSemaphore.withPermit {
                                            val delRes = runCatching {
                                                kotlinx.coroutines.withTimeoutOrNull(8_000L) {
                                                    backupClient.deleteMessage(
                                                        token = botConfig.token,
                                                        chatId = targetChat,
                                                        messageId = part.telegramMessageId
                                                    )
                                                }
                                            }.getOrNull()
                                            if (delRes is TelegramApiResult.Success) {
                                                deletedTelegramMessages.incrementAndGet()
                                            }
                                        }
                                    }
                                } else {
                                    null
                                }
                            }.awaitAll()
                        }
                    }

                    val tgDeleted = deletedTelegramMessages.get()
                    logger.log(
                        level = "WARN",
                        category = "CATALOG",
                        title = "File Dihapus dari Koleksi: ${effectiveItem.displayName}",
                        message = "Ukuran: ${formatBytes(effectiveItem.sizeBytes)} | Pesan Telegram dihapus: $tgDeleted"
                    )

                    Result.success(
                        DeleteCollectionResult(
                            deletedFromCollection = true,
                            localFileDeleted = localDeleted,
                            telegramMessagesDeleted = tgDeleted,
                            coverPreserved = false,
                            summaryMessage = "'${effectiveItem.displayName}' berhasil dihapus permanen."
                        )
                    )
                }
            }
        } catch (e: Exception) {
            Result.failure(IllegalStateException("Gagal menghapus file: ${e.message ?: "Kesalahan tidak diketahui"}"))
        }
    }

    /**
     * Menghapus banyak item sekaligus secara aman dan atomik dari halaman Koleksi:
     * - DELETE_FROM_COLLECTION_AND_DEVICE: membatalkan antrean aktif, menandai URI terhapus dalam 1 transaksi,
     *   menghapus file lokal, menghapus pesan cadangan Telegram secara paralel terukur (maks 4),
     *   serta menghapus baris DB dan cache/sampul terkait secara batch.
     * - DELETE_LOCAL_ONLY_KEEP_COVER: khusus item yang sudah di-backup & masih punya file lokal,
     *   memastikan sampul tersimpan, menghapus file fisik perangkat, menandai deleted_local:// di DB tanpa mengubah
     *   urutan tanggal (createdAt/updatedAt), dan melewati item yang belum di-backup dengan aman.
     */
    suspend fun deleteMultipleCollectionItems(
        targets: List<BackupItemEntity>,
        mode: DeleteCollectionMode = DeleteCollectionMode.DELETE_FROM_COLLECTION_AND_DEVICE
    ): Result<BatchDeleteCollectionResult> = withContext(Dispatchers.IO) {
        try {
            val uniqueTargets = targets.distinctBy { it.id }
            if (uniqueTargets.isEmpty()) {
                return@withContext Result.success(
                    BatchDeleteCollectionResult(
                        totalRequested = 0,
                        processedCount = 0,
                        deletedFromCollectionCount = 0,
                        localOnlyDeletedCount = 0,
                        localFilesRemovedCount = 0,
                        telegramMessagesDeletedCount = 0,
                        skippedCount = 0,
                        affectedIds = emptySet(),
                        summaryMessage = "Tidak ada file yang dipilih untuk dihapus."
                    )
                )
            }

            val allDbById = dao.getAllItemsSnapshot().associateBy { it.id }
            val effectiveTargets = uniqueTargets.map { target -> allDbById[target.id] ?: target }

            when (mode) {
                DeleteCollectionMode.DELETE_LOCAL_ONLY_KEEP_COVER -> {
                    val urisToMark = LinkedHashSet<String>()
                    val itemsToUpdate = ArrayList<BackupItemEntity>()
                    val affectedIds = LinkedHashSet<String>()
                    var localFilesRemoved = 0
                    var processedCount = 0
                    var skippedCount = 0

                    for (item in effectiveTargets) {
                        val hasLocal = !item.sourceUri.startsWith("deleted_local://") && item.sourceUri.isNotBlank()
                        if (item.collectionBadgeState != CollectionBackupBadgeState.SUDAH_BACKUP || !hasLocal) {
                            skippedCount++
                            continue
                        }
                        captureAndPersistCoverFromLocalOrCache(item)
                            ?: getExistingPersistentCoverFile(item)

                        if (deletePhysicalLocalSource(item.sourceUri)) {
                            localFilesRemoved++
                        }
                        runCatching {
                            File(context.cacheDir, "collection_preview/${item.id}").deleteRecursively()
                            File(context.cacheDir, "preview_staging/${item.id}").deleteRecursively()
                        }
                        urisToMark.add(item.sourceUri)
                        allDbById[item.id]?.let { dbRow ->
                            itemsToUpdate.add(
                                dbRow.copy(
                                    sourceUri = "deleted_local://${dbRow.id}",
                                    restoredPath = null,
                                    createdAt = dbRow.createdAt,
                                    updatedAt = dbRow.updatedAt
                                )
                            )
                        }
                        affectedIds.add(item.id)
                        processedCount++
                    }

                    if (urisToMark.isNotEmpty()) {
                        preferences.markUrisLocalFileDeletedKeepCover(urisToMark)
                    }
                    if (itemsToUpdate.isNotEmpty()) {
                        itemsToUpdate.chunked(200).forEach { chunk ->
                            dao.upsertItemsBatch(chunk)
                        }
                    }

                    val summary = buildString {
                        append("$processedCount file lokal berhasil dihapus (sampul & cadangan cloud dipertahankan).")
                        if (skippedCount > 0) {
                            append(" $skippedCount item belum ter-backup atau sudah Hanya di Cloud dilewati.")
                        }
                    }

                    logger.log(
                        level = "INFO",
                        category = "CATALOG",
                        title = "Hapus Massal File Lokal ($processedCount Item)",
                        message = summary
                    )

                    Result.success(
                        BatchDeleteCollectionResult(
                            totalRequested = uniqueTargets.size,
                            processedCount = processedCount,
                            deletedFromCollectionCount = 0,
                            localOnlyDeletedCount = processedCount,
                            localFilesRemovedCount = localFilesRemoved,
                            telegramMessagesDeletedCount = 0,
                            skippedCount = skippedCount,
                            affectedIds = affectedIds,
                            summaryMessage = summary
                        )
                    )
                }

                DeleteCollectionMode.DELETE_FROM_COLLECTION_AND_DEVICE -> {
                    val urisToHide = LinkedHashSet<String>()
                    val matchingDbItems = LinkedHashMap<String, BackupItemEntity>()
                    val affectedIds = LinkedHashSet<String>()
                    val shaSizeKeys = HashSet<String>()
                    val nameSizeKeys = HashSet<String>()

                    for (item in effectiveTargets) {
                        affectedIds.add(item.id)
                        activeItemJobs[item.id]?.cancel()
                        activeItemJobs.remove(item.id)
                        inFlightPreviewPreparations[item.id]?.cancel()
                        inFlightCoverDownloads.remove(item.id)?.cancel()
                        clearActiveTransfer(item.id)
                        if (item.sourceUri.isNotBlank()) {
                            urisToHide.add(item.sourceUri)
                        }
                        if (item.sha256.isNotBlank() && item.sizeBytes > 0L) {
                            shaSizeKeys.add("${item.sha256.lowercase()}_${item.sizeBytes}")
                        }
                        if (item.displayName.isNotBlank() && item.sizeBytes > 0L) {
                            nameSizeKeys.add("${item.displayName.lowercase()}_${item.sizeBytes}")
                        }
                        allDbById[item.id]?.let { matchingDbItems[it.id] = it }
                    }

                    // Cocokkan seluruh baris duplikat/alias berdasarkan sourceUri, sha256+ukuran, atau nama+ukuran
                    for (candidate in allDbById.values) {
                        val uriHit = candidate.sourceUri.isNotBlank() && candidate.sourceUri in urisToHide
                        val shaHit = candidate.sha256.isNotBlank() && candidate.sizeBytes > 0L &&
                            "${candidate.sha256.lowercase()}_${candidate.sizeBytes}" in shaSizeKeys
                        val nameHit = candidate.displayName.isNotBlank() && candidate.sizeBytes > 0L &&
                            "${candidate.displayName.lowercase()}_${candidate.sizeBytes}" in nameSizeKeys
                        if (uriHit || shaHit || nameHit) {
                            matchingDbItems[candidate.id] = candidate
                            affectedIds.add(candidate.id)
                            if (candidate.sourceUri.isNotBlank()) {
                                urisToHide.add(candidate.sourceUri)
                            }
                        }
                    }

                    if (urisToHide.isNotEmpty()) {
                        preferences.markUrisDeletedFromCollection(urisToHide)
                    }

                    val dbIdsToDelete = matchingDbItems.keys.toList()
                    val allParts = if (dbIdsToDelete.isNotEmpty()) {
                        dbIdsToDelete.chunked(200).flatMap { dao.getPartsForItemIds(it) }
                    } else {
                        emptyList()
                    }

                    for (dbItem in matchingDbItems.values) {
                        activeItemJobs[dbItem.id]?.cancel()
                        activeItemJobs.remove(dbItem.id)
                        inFlightPreviewPreparations[dbItem.id]?.cancel()
                        inFlightCoverDownloads.remove(dbItem.id)?.cancel()
                        clearActiveTransfer(dbItem.id)
                    }

                    // Hapus entitas Room DB TERLEBIH DAHULU sebelum pembersihan jaringan Telegram
                    // agar daftar Koleksi langsung bersih tanpa jeda/terangkut lama.
                    if (dbIdsToDelete.isNotEmpty()) {
                        dbIdsToDelete.chunked(200).forEach { chunk ->
                            dao.deletePartsForItemIds(chunk)
                            dao.deleteItemsByIds(chunk)
                        }
                    }

                    var localFilesRemoved = 0
                    for (uriStr in urisToHide) {
                        if (deletePhysicalLocalSource(uriStr)) {
                            localFilesRemoved++
                        }
                    }
                    for (item in effectiveTargets) {
                        runCatching {
                            File(context.cacheDir, "collection_preview/${item.id}").deleteRecursively()
                            File(context.cacheDir, "preview_staging/${item.id}").deleteRecursively()
                        }
                        deletePersistentCoversForItem(item)
                    }
                    for (dbItem in matchingDbItems.values) {
                        runCatching {
                            File(context.cacheDir, "collection_preview/${dbItem.id}").deleteRecursively()
                            File(context.cacheDir, "preview_staging/${dbItem.id}").deleteRecursively()
                        }
                        deletePersistentCoversForItem(dbItem)
                    }

                    val deletedTelegramMessagesCount = AtomicInteger(0)
                    val botConfig = tokenStore.getBackupBotConfig()
                    if (botConfig != null && botConfig.token.isNotBlank() && allParts.isNotEmpty()) {
                        val deleteSemaphore = Semaphore(4)
                        coroutineScope {
                            allParts.mapNotNull { part ->
                                val targetChat = if (part.chatId != 0L) part.chatId else botConfig.verifiedChatId
                                if (targetChat != 0L && part.telegramMessageId > 0L) {
                                    async(Dispatchers.IO) {
                                        deleteSemaphore.withPermit {
                                            val delRes = runCatching {
                                                kotlinx.coroutines.withTimeoutOrNull(8_000L) {
                                                    backupClient.deleteMessage(
                                                        token = botConfig.token,
                                                        chatId = targetChat,
                                                        messageId = part.telegramMessageId
                                                    )
                                                }
                                            }.getOrNull()
                                            if (delRes is TelegramApiResult.Success) {
                                                deletedTelegramMessagesCount.incrementAndGet()
                                            }
                                        }
                                    }
                                } else {
                                    null
                                }
                            }.awaitAll()
                        }
                    }

                    val tgDeleted = deletedTelegramMessagesCount.get()
                    val totalSize = effectiveTargets.sumOf { it.sizeBytes.coerceAtLeast(0L) }
                    val summary = "${effectiveTargets.size} file (${formatBytes(totalSize)}) berhasil dihapus permanen."
                    logger.log(
                        level = "WARN",
                        category = "CATALOG",
                        title = "Hapus Massal Koleksi (${effectiveTargets.size} File)",
                        message = "Total ukuran: ${formatBytes(totalSize)} | File lokal dihapus: $localFilesRemoved | Pesan Telegram dihapus: $tgDeleted"
                    )

                    Result.success(
                        BatchDeleteCollectionResult(
                            totalRequested = uniqueTargets.size,
                            processedCount = effectiveTargets.size,
                            deletedFromCollectionCount = effectiveTargets.size,
                            localOnlyDeletedCount = 0,
                            localFilesRemovedCount = localFilesRemoved,
                            telegramMessagesDeletedCount = tgDeleted,
                            skippedCount = 0,
                            affectedIds = affectedIds,
                            summaryMessage = summary
                        )
                    )
                }
            }
        } catch (e: Exception) {
            Result.failure(IllegalStateException("Gagal menghapus file terpilih: ${e.message ?: "Kesalahan tidak diketahui"}"))
        }
    }

    private fun deletePhysicalLocalSource(sourceUriString: String): Boolean {
        if (sourceUriString.isBlank() || sourceUriString.startsWith("deleted_local://")) return false
        return runCatching {
            val uri = Uri.parse(sourceUriString)
            when (uri.scheme) {
                "file" -> {
                    val file = uri.path?.let { File(it) }
                    if (file != null && file.exists()) file.delete() else false
                }
                "content" -> {
                    val deletedRows = runCatching {
                        context.contentResolver.delete(uri, null, null)
                    }.getOrDefault(0)
                    if (deletedRows > 0) {
                        true
                    } else {
                        runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }.getOrDefault(false)
                    }
                }
                else -> false
            }
        }.getOrDefault(false)
    }

    private fun deletePersistentCoversForItem(item: BackupItemEntity) {
        for (coverFile in getCoverFileCandidates(item)) {
            runCatching {
                if (coverFile.exists()) coverFile.delete()
            }
        }
    }

    companion object {
        fun formatBytes(bytes: Long): String {
            if (bytes < 0L) return "Tidak diketahui"
            if (bytes < 1024L) return "$bytes B"
            val idLocale = Locale.forLanguageTag("id-ID")
            val kb = bytes / 1024.0
            if (kb < 1024.0) return String.format(idLocale, "%.1f KB", kb)
            val mb = kb / 1024.0
            if (mb < 1024.0) return String.format(idLocale, "%.2f MB", mb)
            val gb = mb / 1024.0
            return String.format(idLocale, "%.2f GB", gb)
        }

        fun formatSpeedBytesPerSec(bytesPerSec: Long?): String? {
            val bps = bytesPerSec ?: return null
            if (bps <= 0L) return null
            return "${formatBytes(bps)}/dtk"
        }
    }
}
