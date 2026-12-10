package com.example.backup

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import com.example.logging.ActivityLogger
import com.example.worker.SystemDiagnosticTracker
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Jenis operasi pemindaian terpusat (Tahap 2 — Centralized Scan Coordinator).
 */
enum class ScanType(val scopeRank: Int) {
    MEDIASTORE_FAST(scopeRank = 1),
    SAF_INCREMENTAL(scopeRank = 1),
    FULL_RECONCILIATION(scopeRank = 2),
    MANUAL_SCAN(scopeRank = 3)
}

/**
 * Sumber pemicu pemindaian (terpisah secara tegas dari [ScanType]).
 */
enum class ScanTriggerSource {
    CONTENT_OBSERVER,
    WORK_MANAGER,
    JOB_SCHEDULER,
    ALARM_MANAGER,
    FOREGROUND_SERVICE,
    WATCHDOG,
    MANUAL,
    SAF_SCANNER,
    RECOVERY,
    SCHEDULED,
    INTERNAL,
    INTERNAL_FALLBACK;

    companion object {
        fun fromRawString(raw: String?): ScanTriggerSource = fromRawLabel(raw)

        fun fromRawLabel(raw: String?): ScanTriggerSource {
            val normalized = raw?.trim()?.uppercase() ?: return INTERNAL
            return when {
                normalized.contains("OBSERVER") -> CONTENT_OBSERVER
                normalized.contains("WORK") -> WORK_MANAGER
                normalized.contains("JOB") -> JOB_SCHEDULER
                normalized.contains("ALARM") -> ALARM_MANAGER
                normalized.contains("FOREGROUND") || normalized == "FGS" -> FOREGROUND_SERVICE
                normalized.contains("WATCHDOG") || normalized.contains("STANDBY") -> WATCHDOG
                normalized.contains("SAF") -> SAF_SCANNER
                normalized.contains("MANUAL") || normalized.contains("USER") -> MANUAL
                normalized.contains("RECOVERY") || normalized.contains("BOOT") || normalized.contains("STARTUP") || normalized.contains("NETWORK") -> RECOVERY
                normalized.contains("SCHEDULE") -> SCHEDULED
                else -> INTERNAL
            }
        }
    }
}

/**
 * Prioritas pemindaian untuk permintaan yang sedang menunggu di antrean Coordinator.
 * Urutan dasar:
 * 1. MANUAL_SCAN
 * 2. NEW_FILE_EVENT (EVENT FILE BARU)
 * 3. RECOVERY_SCAN
 * 4. SCHEDULED_RECONCILIATION
 */
enum class ScanPriority(val baseScore: Int) {
    SCHEDULED_RECONCILIATION(baseScore = 100),
    RECOVERY_SCAN(baseScore = 200),
    NEW_FILE_EVENT(baseScore = 300),
    MANUAL_SCAN(baseScore = 400);

    companion object {
        fun defaultFor(source: ScanTriggerSource, type: ScanType): ScanPriority {
            if (type == ScanType.MANUAL_SCAN || source == ScanTriggerSource.MANUAL) {
                return MANUAL_SCAN
            }
            return when (source) {
                ScanTriggerSource.CONTENT_OBSERVER,
                ScanTriggerSource.SAF_SCANNER -> NEW_FILE_EVENT
                ScanTriggerSource.RECOVERY -> RECOVERY_SCAN
                ScanTriggerSource.JOB_SCHEDULER,
                ScanTriggerSource.WORK_MANAGER,
                ScanTriggerSource.ALARM_MANAGER,
                ScanTriggerSource.FOREGROUND_SERVICE,
                ScanTriggerSource.WATCHDOG,
                ScanTriggerSource.SCHEDULED,
                ScanTriggerSource.INTERNAL,
                ScanTriggerSource.INTERNAL_FALLBACK -> {
                    if (type == ScanType.MEDIASTORE_FAST || type == ScanType.SAF_INCREMENTAL) {
                        NEW_FILE_EVENT
                    } else {
                        SCHEDULED_RECONCILIATION
                    }
                }
                ScanTriggerSource.MANUAL -> MANUAL_SCAN
            }
        }
    }
}

/**
 * Sub-aksi khusus untuk pemindaian manual/interaktif agar hasil spesifik pemanggil tidak saling menimpa.
 */
enum class ManualScanAction {
    ENQUEUE_BACKUP,
    SAF_DIRECT_ENQUEUE,
    PREVIEW_OLD_FILES,
    OLD_FILES_PREVIEW,
    COLLECTION_GALLERY_SCAN,
    COLLECTION_SCAN,
    ENSURE_CANDIDATES_PROCESSED,
    PROCESS_EXPLICIT_CANDIDATES
}

/**
 * Model permintaan pemindaian yang dikirim ke [ScanCoordinator].
 */
data class ScanRequest(
    val requestId: Long = 0L,
    val type: ScanType,
    val source: ScanTriggerSource,
    val priority: ScanPriority = ScanPriority.defaultFor(source, type),
    val timestampMillis: Long = System.currentTimeMillis(),
    val changedUris: Set<String> = emptySet(),
    val safTreeUris: Set<String> = emptySet(),
    val scanAllSafFolders: Boolean = type == ScanType.FULL_RECONCILIATION || (type == ScanType.SAF_INCREMENTAL && safTreeUris.isEmpty()),
    val recentWindowMs: Long = 30 * 60_000L,
    val sinceTimestampMillis: Long = 0L,
    val includeAllUnbackedUp: Boolean = true,
    val collectionLimitPerCategory: Int = 500,
    val manualAction: ManualScanAction = ManualScanAction.ENQUEUE_BACKUP,
    val explicitCandidates: List<MediaCandidateSummary> = emptyList(),
    val allowCrossTypeCoalescing: Boolean = true,
    val parentScanId: Long? = null,
    val reason: String = "",
    val callerId: String = ""
)

/**
 * Snapshot batch permintaan yang telah digabungkan (coalesced) dan siap dieksekusi oleh [ScanCoordinator].
 */
data class CoalescedScanBatch(
    val batchId: Long,
    val primaryRequestId: Long,
    val mergedRequestIds: List<Long>,
    val mergedRequestCount: Int,
    val primarySource: ScanTriggerSource,
    val allSources: Set<ScanTriggerSource>,
    val type: ScanType,
    val mergedTypes: Set<ScanType>,
    val priority: ScanPriority,
    val firstTimestampMillis: Long,
    val lastTimestampMillis: Long,
    val changedUris: Set<String>,
    val safTreeUris: Set<String>,
    val scanAllSafFolders: Boolean,
    val recentWindowMs: Long,
    val sinceTimestampMillis: Long,
    val includeAllUnbackedUp: Boolean,
    val collectionLimitPerCategory: Int,
    val manualAction: ManualScanAction,
    val explicitCandidates: List<MediaCandidateSummary>,
    val reasons: List<String>,
    val deferCount: Int
) {
    val sources: Set<ScanTriggerSource>
        get() = allSources

    val mergedCount: Int
        get() = mergedRequestCount
}

/**
 * Hasil eksekusi satu operasi logis pemindaian dari [ScanCoordinator].
 */
data class ScanExecutionResult(
    val scanId: Long = 0L,
    val batchId: Long = 0L,
    val primaryRequestId: Long = 0L,
    val mergedRequestIds: List<Long> = emptyList(),
    val mergedRequestCount: Int = 1,
    val executedType: ScanType = ScanType.MEDIASTORE_FAST,
    val primarySource: ScanTriggerSource = ScanTriggerSource.INTERNAL,
    val priority: ScanPriority = ScanPriority.SCHEDULED_RECONCILIATION,
    val enqueuedCount: Int = 0,
    val entriesExamined: Int = 0,
    val filesFound: Int = 0,
    val skippedKnown: Int = 0,
    val foldersTraversed: Int = 0,
    val maxSafDepth: Int = 0,
    val mediaStoreRowsExamined: Int = 0,
    val mediaStoreNewRows: Int = 0,
    val mediaStoreSkippedKnown: Int = 0,
    val safDirectoriesExamined: Int = 0,
    val safDocumentEntriesExamined: Int = 0,
    val safNewDocuments: Int = 0,
    val safUnchangedDocuments: Int = 0,
    val safMetadataUnavailable: Int = 0,
    val safPermissionErrors: Int = 0,
    val safTraversalTruncation: Int = 0,
    val databaseLookupCount: Int = 0,
    val changedUrisProcessed: Set<String> = emptySet(),
    val safFoldersProcessed: Set<String> = emptySet(),
    val durationMs: Long = 0L,
    val oldFilesPreview: OldFilesScanPreview? = null,
    val collectionCandidates: List<MediaCandidateSummary> = emptyList(),
    val collectionItems: List<MediaCandidateSummary> = collectionCandidates,
    val status: String = "SUCCESS",
    val errorReason: String? = null,
    val wasRecursiveBypassed: Boolean = false
) {
    val totalScanDuration: Long
        get() = durationMs
}

/**
 * Catatan event internal [ScanCoordinator] untuk audit dan pengujian.
 */
data class CoordinatorDiagnosticEvent(
    val event: String, // SCAN_REQUESTED, SCAN_MERGED, SCAN_QUEUED, SCAN_STARTED, SCAN_FINISHED, SCAN_FAILED, SCAN_CANCELLED, SCAN_RECURSIVE_PREVENTED
    val requestId: Long,
    val scanId: Long,
    val source: ScanTriggerSource,
    val type: ScanType,
    val priority: ScanPriority,
    val mergedCount: Int,
    val uriCount: Int,
    val safFolderCount: Int,
    val pendingRequests: Int,
    val activeScans: Int,
    val maxActiveScans: Int,
    val durationMs: Long = 0L,
    val status: String = "OK",
    val details: String = "",
    val timestampMillis: Long = System.currentTimeMillis()
) {
    fun toFormattedLogString(): String {
        return "[SCAN_COORDINATOR] event=$event | request_id=$requestId | scan_id=${if (scanId > 0L) scanId else "none"} | " +
            "source=$source | type=$type | priority=$priority | merged_requests=$mergedCount | " +
            "uri_count=$uriCount | saf_folders=$safFolderCount | pending_requests=$pendingRequests | " +
            "active_scans=$activeScans | max_active_scans=$maxActiveScans | duration_ms=$durationMs | " +
            "status=$status | details=$details"
    }
}

/**
 * Elemen CoroutineContext untuk mendeteksi dan mencegah pemanggilan rekursif ke [ScanCoordinator]
 * dari dalam fungsi eksekusi scan yang sedang berjalan.
 */
internal class ActiveScanExecutionContext(
    val activeScanId: Long = 1L,
    val activeBatchId: Long = 1L,
    val activeType: ScanType = ScanType.FULL_RECONCILIATION
) : AbstractCoroutineContextElement(Key) {
    constructor(
        batchId: String,
        scanType: ScanType
    ) : this(
        activeScanId = 1L,
        activeBatchId = batchId.hashCode().toLong(),
        activeType = scanType
    )

    companion object Key : CoroutineContext.Key<ActiveScanExecutionContext>
}

/**
 * Pengendali pusat seluruh aktivitas pemindaian file aplikasi (Tahap 2 — Centralized Scan Coordinator).
 */
class ScanCoordinator(
    private val context: Context?,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val coalesceWindowMs: Long = 10L,
    private val scope: CoroutineScope? = null,
    private val executor: suspend (CoalescedScanBatch, Long) -> ScanExecutionResult
) {
    constructor(
        context: Context?,
        scope: CoroutineScope,
        executor: suspend (CoalescedScanBatch) -> ScanExecutionResult
    ) : this(
        context = context,
        dispatcher = Dispatchers.IO,
        coalesceWindowMs = 10L,
        scope = scope,
        executor = { batch, _ -> executor(batch) }
    )

    companion object {
        const val MAX_PENDING_QUEUE_SIZE = 64
        const val MAX_TRACKED_URIS_PER_BATCH = 512
        const val MAX_TRACKED_SAF_FOLDERS_PER_BATCH = 128
        const val MAX_TRACKED_MERGED_IDS = 128
        const val STARVATION_DEFER_BOOST_SCORE = 120
        const val STARVATION_AGE_STEP_MS = 5_000L
        const val STARVATION_AGE_BOOST_SCORE = 50
    }

    private val coordinatorScope = scope ?: CoroutineScope(SupervisorJob() + dispatcher)
    private val queueMutex = Mutex()
    private val executionMutex = Mutex()
    private val wakeUpChannel = Channel<Unit>(Channel.CONFLATED)

    private val requestIdGenerator = AtomicLong(0L)
    private val batchIdGenerator = AtomicLong(0L)
    private val localScanIdGenerator = AtomicLong(0L)

    private val pendingQueue = ArrayList<MutablePendingBatch>()
    private val consumerRunning = AtomicBoolean(false)

    @Volatile
    private var activeExecutionJob: Job? = null

    @Volatile
    private var currentRunningBatch: CoalescedScanBatch? = null

    @Volatile
    private var currentRunningScanId: Long = 0L

    val activeHeavyScans = AtomicInteger(0)
    val maxActiveHeavyScansObserved = AtomicInteger(0)
    val totalRequestsSubmitted = AtomicInteger(0)
    val totalRequestsMerged = AtomicInteger(0)
    val totalBatchesQueued = AtomicInteger(0)
    val totalScansStarted = AtomicInteger(0)
    val totalScansFinished = AtomicInteger(0)
    val totalScansFailed = AtomicInteger(0)
    val totalScansCancelled = AtomicInteger(0)
    val recursiveCallsPrevented = AtomicInteger(0)

    val totalRequestsReceived: AtomicInteger
        get() = totalRequestsSubmitted

    val totalRequestsQueued: AtomicInteger
        get() = totalBatchesQueued

    val totalBatchesExecuted: AtomicInteger
        get() = totalScansFinished

    val totalRecursivePrevented: AtomicInteger
        get() = recursiveCallsPrevented

    val totalFailedCount: AtomicInteger
        get() = totalScansFailed

    val totalCancelledCount: AtomicInteger
        get() = totalScansCancelled

    private val coordinatorHistoryLock = Any()
    val recordedCoordinatorEvents = CopyOnWriteArrayList<CoordinatorDiagnosticEvent>()

    private class MutablePendingBatch(
        val batchId: Long,
        val primaryRequestId: Long,
        var primarySource: ScanTriggerSource,
        var type: ScanType,
        var priority: ScanPriority,
        val firstTimestampMillis: Long,
        var lastTimestampMillis: Long,
        var scanAllSafFolders: Boolean,
        var recentWindowMs: Long,
        var sinceTimestampMillis: Long,
        var includeAllUnbackedUp: Boolean,
        var collectionLimitPerCategory: Int,
        val manualAction: ManualScanAction,
        val allowCrossTypeCoalescing: Boolean
    ) {
        val mergedRequestIds = LinkedHashSet<Long>().apply { add(primaryRequestId) }
        var mergedRequestCount: Int = 1
        val allSources = LinkedHashSet<ScanTriggerSource>().apply { add(primarySource) }
        val mergedTypes = LinkedHashSet<ScanType>().apply { add(type) }
        val changedUris = LinkedHashSet<String>()
        val safTreeUris = LinkedHashSet<String>()
        val explicitCandidates = ArrayList<MediaCandidateSummary>()
        val reasons = ArrayList<String>()
        val waiters = ArrayList<CompletableDeferred<ScanExecutionResult>>()
        var deferCount: Int = 0

        fun effectivePriorityScore(nowMillis: Long): Int {
            val ageSteps = ((nowMillis - firstTimestampMillis).coerceAtLeast(0L) / STARVATION_AGE_STEP_MS).toInt()
            return priority.baseScore +
                (deferCount * STARVATION_DEFER_BOOST_SCORE) +
                (ageSteps * STARVATION_AGE_BOOST_SCORE)
        }

        fun toImmutableSnapshot(): CoalescedScanBatch {
            return CoalescedScanBatch(
                batchId = batchId,
                primaryRequestId = primaryRequestId,
                mergedRequestIds = mergedRequestIds.toList(),
                mergedRequestCount = mergedRequestCount,
                primarySource = primarySource,
                allSources = allSources.toSet(),
                type = type,
                mergedTypes = mergedTypes.toSet(),
                priority = priority,
                firstTimestampMillis = firstTimestampMillis,
                lastTimestampMillis = lastTimestampMillis,
                changedUris = changedUris.toSet(),
                safTreeUris = safTreeUris.toSet(),
                scanAllSafFolders = scanAllSafFolders,
                recentWindowMs = recentWindowMs,
                sinceTimestampMillis = sinceTimestampMillis,
                includeAllUnbackedUp = includeAllUnbackedUp,
                collectionLimitPerCategory = collectionLimitPerCategory,
                manualAction = manualAction,
                explicitCandidates = explicitCandidates.toList(),
                reasons = reasons.toList(),
                deferCount = deferCount
            )
        }
    }

    /**
     * Convenience wrapper untuk mengirim permintaan pemindaian dan menunggu hasilnya.
     */
    suspend fun submitScanRequest(
        type: ScanType,
        source: ScanTriggerSource,
        priority: ScanPriority = ScanPriority.defaultFor(source, type),
        changedUris: Set<String> = emptySet(),
        safTreeUris: Set<String> = emptySet(),
        scanAllSafFolders: Boolean = type == ScanType.FULL_RECONCILIATION || (type == ScanType.SAF_INCREMENTAL && safTreeUris.isEmpty()),
        recentWindowMs: Long = 30 * 60_000L,
        sinceTimestampMillis: Long = 0L,
        includeAllUnbackedUp: Boolean = true,
        collectionLimitPerCategory: Int = 500,
        manualAction: ManualScanAction = ManualScanAction.ENQUEUE_BACKUP,
        explicitCandidates: List<MediaCandidateSummary> = emptyList(),
        parentScanId: Long? = null,
        reason: String = ""
    ): ScanExecutionResult {
        return submitScanAndAwait(
            ScanRequest(
                type = type,
                source = source,
                priority = priority,
                changedUris = changedUris,
                safTreeUris = safTreeUris,
                scanAllSafFolders = scanAllSafFolders,
                recentWindowMs = recentWindowMs,
                sinceTimestampMillis = sinceTimestampMillis,
                includeAllUnbackedUp = includeAllUnbackedUp,
                collectionLimitPerCategory = collectionLimitPerCategory,
                manualAction = manualAction,
                explicitCandidates = explicitCandidates,
                parentScanId = parentScanId,
                reason = reason
            )
        )
    }

    /**
     * Mengirim permintaan scan secara asynchronous tanpa memblokir pemanggil (cocok untuk ContentObserver / BroadcastReceiver).
     */
    fun submitScanAsync(request: ScanRequest): CompletableDeferred<ScanExecutionResult> {
        val deferred = CompletableDeferred<ScanExecutionResult>()
        coordinatorScope.launch {
            try {
                val res = submitScanAndAwait(request)
                deferred.complete(res)
            } catch (ce: CancellationException) {
                deferred.cancel(ce)
            } catch (t: Throwable) {
                deferred.completeExceptionally(t)
            }
        }
        return deferred
    }

    /**
     * Mengirim permintaan pemindaian ke Coordinator dan menunggu hasilnya secara aman.
     * Jika pemanggil membatalkan coroutine miliknya sendiri saat menunggu, pemanggil langsung berhenti menunggu
     * tanpa membatalkan atau merusak eksekusi scan bagi pemanggil lain yang tergabung.
     */
    suspend fun submitScanAndAwait(rawRequest: ScanRequest): ScanExecutionResult {
        val existingExecCtx = coroutineContext[ActiveScanExecutionContext]
        if (existingExecCtx != null) {
            val preventedCount = recursiveCallsPrevented.incrementAndGet()
            val reqId = requestIdGenerator.incrementAndGet()
            recordCoordinatorEvent(
                event = "SCAN_RECURSIVE_PREVENTED",
                requestId = reqId,
                scanId = existingExecCtx.activeScanId,
                source = rawRequest.source,
                type = rawRequest.type,
                priority = rawRequest.priority,
                mergedCount = 1,
                uriCount = rawRequest.changedUris.size,
                safFolderCount = rawRequest.safTreeUris.size,
                pendingRequests = pendingQueueSize(),
                status = "BYPASSED_RECURSION",
                details = "Recursive scan request dicegah di dalam scan_id=${existingExecCtx.activeScanId} (active_type=${existingExecCtx.activeType}, prevented=$preventedCount)"
            )
            return ScanExecutionResult(
                scanId = existingExecCtx.activeScanId,
                batchId = existingExecCtx.activeBatchId,
                primaryRequestId = reqId,
                mergedRequestIds = listOf(reqId),
                mergedRequestCount = 1,
                executedType = existingExecCtx.activeType,
                primarySource = rawRequest.source,
                priority = rawRequest.priority,
                changedUrisProcessed = rawRequest.changedUris,
                safFoldersProcessed = rawRequest.safTreeUris,
                wasRecursiveBypassed = true
            )
        }

        val requestId = if (rawRequest.requestId > 0L) rawRequest.requestId else requestIdGenerator.incrementAndGet()
        val request = validateAndNormalizeRequest(rawRequest.copy(requestId = requestId))
        totalRequestsSubmitted.incrementAndGet()

        val waiter = CompletableDeferred<ScanExecutionResult>()

        queueMutex.withLock {
            val currentPendingCount = pendingQueue.size
            SystemDiagnosticTracker.recordScanRequested(
                context = context,
                triggerSource = request.source.name,
                scanType = request.type.name,
                parentScanId = null,
                details = "request_id=$requestId, priority=${request.priority}, uris=${request.changedUris.size}, saf=${request.safTreeUris.size}, reason=${request.reason}"
            )
            recordCoordinatorEvent(
                event = "SCAN_REQUESTED",
                requestId = requestId,
                scanId = currentRunningScanId,
                source = request.source,
                type = request.type,
                priority = request.priority,
                mergedCount = 1,
                uriCount = request.changedUris.size,
                safFolderCount = request.safTreeUris.size,
                pendingRequests = currentPendingCount,
                status = "REQUESTED",
                details = request.reason.ifBlank { "Scan requested" }
            )

            val mergeTarget = findMergeableBatchLocked(request)
            if (mergeTarget != null) {
                mergeIntoBatchLocked(mergeTarget, request, waiter)
                totalRequestsMerged.incrementAndGet()
                recordCoordinatorEvent(
                    event = "SCAN_MERGED",
                    requestId = requestId,
                    scanId = currentRunningScanId,
                    source = request.source,
                    type = mergeTarget.type,
                    priority = mergeTarget.priority,
                    mergedCount = mergeTarget.mergedRequestCount,
                    uriCount = mergeTarget.changedUris.size,
                    safFolderCount = mergeTarget.safTreeUris.size,
                    pendingRequests = pendingQueue.size,
                    status = "MERGED",
                    details = "Digabungkan ke batch_id=${mergeTarget.batchId} (primary_req=${mergeTarget.primaryRequestId}, total_merged=${mergeTarget.mergedRequestCount})"
                )
            } else {
                enforceQueueCapacityLocked(request)
                val newBatch = createNewBatchLocked(request, waiter)
                pendingQueue.add(newBatch)
                totalBatchesQueued.incrementAndGet()
                recordCoordinatorEvent(
                    event = "SCAN_QUEUED",
                    requestId = requestId,
                    scanId = currentRunningScanId,
                    source = request.source,
                    type = newBatch.type,
                    priority = newBatch.priority,
                    mergedCount = newBatch.mergedRequestCount,
                    uriCount = newBatch.changedUris.size,
                    safFolderCount = newBatch.safTreeUris.size,
                    pendingRequests = pendingQueue.size,
                    status = "QUEUED",
                    details = "Masuk antrean batch_id=${newBatch.batchId} (queue_size=${pendingQueue.size})"
                )
            }
        }

        ensureConsumerLoopRunning()
        wakeUpChannel.trySend(Unit)

        return try {
            waiter.await()
        } catch (callerCancelled: CancellationException) {
            queueMutex.withLock {
                for (batch in pendingQueue) {
                    batch.waiters.remove(waiter)
                }
            }
            throw callerCancelled
        }
    }

    private fun validateAndNormalizeRequest(request: ScanRequest): ScanRequest {
        val boundedUris = if (request.changedUris.size > MAX_TRACKED_URIS_PER_BATCH) {
            request.changedUris.take(MAX_TRACKED_URIS_PER_BATCH).toSet()
        } else {
            request.changedUris
        }
        val boundedSaf = if (request.safTreeUris.size > MAX_TRACKED_SAF_FOLDERS_PER_BATCH) {
            request.safTreeUris.take(MAX_TRACKED_SAF_FOLDERS_PER_BATCH).toSet()
        } else {
            request.safTreeUris
        }
        val safeWindow = request.recentWindowMs.coerceIn(1_000L, 24 * 60 * 60_000L)
        val safeLimit = request.collectionLimitPerCategory.coerceIn(10, 5_000)
        return request.copy(
            changedUris = boundedUris,
            safTreeUris = boundedSaf,
            recentWindowMs = safeWindow,
            collectionLimitPerCategory = safeLimit
        )
    }

    /**
     * Menentukan apakah [incoming] dapat digabungkan dengan salah satu batch tertunda di [pendingQueue].
     *
     * Aturan Penggabungan (Bagian E):
     * 1. Permintaan MANUAL_SCAN tidak pernah dibuang dan hanya digabungkan dengan MANUAL_SCAN lain
     *    yang memiliki `manualAction` serta target yang sama.
     * 2. MEDIASTORE_FAST + MEDIASTORE_FAST -> digabungkan (union changedUris).
     * 3. SAF_INCREMENTAL + SAF_INCREMENTAL -> digabungkan (union safTreeUris).
     * 4. FULL_RECONCILIATION + FULL_RECONCILIATION -> digabungkan.
     * 5. MEDIASTORE_FAST + FULL_RECONCILIATION (atau sebaliknya) -> ditingkatkan menjadi FULL_RECONCILIATION
     *    dengan tetap mempertahankan seluruh `changedUris` dan `safTreeUris` (Aturan E.4, E.5, E.6).
     */
    private fun findMergeableBatchLocked(incoming: ScanRequest): MutablePendingBatch? {
        if (pendingQueue.isEmpty()) return null

        if (incoming.type == ScanType.MANUAL_SCAN) {
            return pendingQueue.firstOrNull { existing ->
                existing.type == ScanType.MANUAL_SCAN &&
                    existing.manualAction == incoming.manualAction &&
                    existing.safTreeUris == incoming.safTreeUris &&
                    existing.explicitCandidates.isEmpty() &&
                    incoming.explicitCandidates.isEmpty()
            }
        }

        // 1. Cari batch non-manual dengan tipe yang sama persis terlebih dahulu
        val exactTypeMatch = pendingQueue.firstOrNull { existing ->
            existing.type != ScanType.MANUAL_SCAN && existing.type == incoming.type
        }
        if (exactTypeMatch != null) {
            return exactTypeMatch
        }

        if (!incoming.allowCrossTypeCoalescing) {
            return null
        }

        // 2. Aturan E.4, E.5, E.6: Penggabungan antara MEDIASTORE_FAST dan FULL_RECONCILIATION
        if (incoming.type == ScanType.FULL_RECONCILIATION) {
            val fastCandidate = pendingQueue.firstOrNull { existing ->
                existing.type == ScanType.MEDIASTORE_FAST && existing.allowCrossTypeCoalescing
            }
            if (fastCandidate != null) {
                return fastCandidate
            }
        } else if (incoming.type == ScanType.MEDIASTORE_FAST) {
            val fullCandidate = pendingQueue.firstOrNull { existing ->
                existing.type == ScanType.FULL_RECONCILIATION && existing.allowCrossTypeCoalescing
            }
            if (fullCandidate != null) {
                return fullCandidate
            }
        }

        return null
    }

    private fun mergeIntoBatchLocked(
        target: MutablePendingBatch,
        incoming: ScanRequest,
        waiter: CompletableDeferred<ScanExecutionResult>
    ) {
        target.mergedRequestCount++
        if (target.mergedRequestIds.size < MAX_TRACKED_MERGED_IDS) {
            target.mergedRequestIds.add(incoming.requestId)
        }
        target.allSources.add(incoming.source)
        target.mergedTypes.add(incoming.type)
        target.lastTimestampMillis = maxOf(target.lastTimestampMillis, incoming.timestampMillis)

        // Union URI MediaStore yang berubah tanpa saling menimpa (Aturan E.2 & E.6)
        for (uri in incoming.changedUris) {
            if (target.changedUris.size >= MAX_TRACKED_URIS_PER_BATCH) break
            target.changedUris.add(uri)
        }

        // Union folder SAF yang perlu diperiksa (Aturan E.3)
        for (treeUri in incoming.safTreeUris) {
            if (target.safTreeUris.size >= MAX_TRACKED_SAF_FOLDERS_PER_BATCH) break
            target.safTreeUris.add(treeUri)
        }

        if (incoming.scanAllSafFolders) {
            target.scanAllSafFolders = true
        }

        // Upgrade tipe ke cakupan yang lebih luas (Aturan E.4 & E.5: FAST -> FULL_RECONCILIATION)
        if (incoming.type == ScanType.FULL_RECONCILIATION && target.type == ScanType.MEDIASTORE_FAST) {
            target.type = ScanType.FULL_RECONCILIATION
            target.scanAllSafFolders = true
        }

        // Ambil prioritas tertinggi dari permintaan yang digabungkan
        if (incoming.priority.baseScore > target.priority.baseScore) {
            target.priority = incoming.priority
            target.primarySource = incoming.source
        }

        target.recentWindowMs = maxOf(target.recentWindowMs, incoming.recentWindowMs)
        target.sinceTimestampMillis = minOf(target.sinceTimestampMillis, incoming.sinceTimestampMillis)
        target.includeAllUnbackedUp = target.includeAllUnbackedUp || incoming.includeAllUnbackedUp
        target.collectionLimitPerCategory = maxOf(target.collectionLimitPerCategory, incoming.collectionLimitPerCategory)

        if (incoming.explicitCandidates.isNotEmpty() && target.explicitCandidates.size < MAX_TRACKED_URIS_PER_BATCH) {
            target.explicitCandidates.addAll(
                incoming.explicitCandidates.take(MAX_TRACKED_URIS_PER_BATCH - target.explicitCandidates.size)
            )
        }
        if (incoming.reason.isNotBlank() && target.reasons.size < 16) {
            target.reasons.add(incoming.reason)
        }
        target.waiters.add(waiter)
    }

    private fun createNewBatchLocked(
        request: ScanRequest,
        waiter: CompletableDeferred<ScanExecutionResult>
    ): MutablePendingBatch {
        val batchId = batchIdGenerator.incrementAndGet()
        return MutablePendingBatch(
            batchId = batchId,
            primaryRequestId = request.requestId,
            primarySource = request.source,
            type = request.type,
            priority = request.priority,
            firstTimestampMillis = request.timestampMillis,
            lastTimestampMillis = request.timestampMillis,
            scanAllSafFolders = request.scanAllSafFolders,
            recentWindowMs = request.recentWindowMs,
            sinceTimestampMillis = request.sinceTimestampMillis,
            includeAllUnbackedUp = request.includeAllUnbackedUp,
            collectionLimitPerCategory = request.collectionLimitPerCategory,
            manualAction = request.manualAction,
            allowCrossTypeCoalescing = request.allowCrossTypeCoalescing
        ).also { batch ->
            batch.changedUris.addAll(request.changedUris)
            batch.safTreeUris.addAll(request.safTreeUris)
            if (request.explicitCandidates.isNotEmpty()) {
                batch.explicitCandidates.addAll(request.explicitCandidates.take(MAX_TRACKED_URIS_PER_BATCH))
            }
            if (request.reason.isNotBlank()) {
                batch.reasons.add(request.reason)
            }
            batch.waiters.add(waiter)
        }
    }

    /**
     * Aturan E.9 & E.10: Batasi ukuran antrean di memori agar tidak tumbuh tanpa batas.
     * Permintaan MANUAL_SCAN tidak pernah dibuang; jika kapasitas penuh, dua batch non-manual
     * berprioritas terendah digabungkan menjadi satu batch FULL_RECONCILIATION.
     */
    private fun enforceQueueCapacityLocked(incoming: ScanRequest) {
        if (pendingQueue.size < MAX_PENDING_QUEUE_SIZE) return
        val nonManualIndices = pendingQueue.indices.filter { pendingQueue[it].type != ScanType.MANUAL_SCAN }
        if (nonManualIndices.size >= 2) {
            val firstIdx = nonManualIndices[0]
            val secondIdx = nonManualIndices[1]
            val target = pendingQueue[firstIdx]
            val absorbed = pendingQueue.removeAt(secondIdx)
            target.type = ScanType.FULL_RECONCILIATION
            target.scanAllSafFolders = true
            target.includeAllUnbackedUp = true
            target.mergedRequestCount += absorbed.mergedRequestCount
            for (id in absorbed.mergedRequestIds) {
                if (target.mergedRequestIds.size < MAX_TRACKED_MERGED_IDS) target.mergedRequestIds.add(id)
            }
            for (u in absorbed.changedUris) {
                if (target.changedUris.size < MAX_TRACKED_URIS_PER_BATCH) target.changedUris.add(u)
            }
            for (s in absorbed.safTreeUris) {
                if (target.safTreeUris.size < MAX_TRACKED_SAF_FOLDERS_PER_BATCH) target.safTreeUris.add(s)
            }
            if (absorbed.priority.baseScore > target.priority.baseScore) {
                target.priority = absorbed.priority
            }
            target.waiters.addAll(absorbed.waiters)
        } else if (incoming.type != ScanType.MANUAL_SCAN && nonManualIndices.isNotEmpty()) {
            // Gabungkan ke satu-satunya batch non-manual yang tersedia
            val target = pendingQueue[nonManualIndices[0]]
            target.type = ScanType.FULL_RECONCILIATION
            target.scanAllSafFolders = true
        }
    }

    /**
     * Memilih batch berikutnya dari [pendingQueue] berdasarkan skor prioritas efektif
     * (Prioritas Dasar + Boost Anti-Starvation), lalu menaikkan `deferCount` pada batch lain yang masih menunggu.
     */
    private fun pollNextBatchByPriorityLocked(): Pair<CoalescedScanBatch, List<CompletableDeferred<ScanExecutionResult>>>? {
        if (pendingQueue.isEmpty()) return null
        val now = System.currentTimeMillis()
        var bestIndex = 0
        var bestScore = pendingQueue[0].effectivePriorityScore(now)

        for (i in 1 until pendingQueue.size) {
            val candidate = pendingQueue[i]
            val score = candidate.effectivePriorityScore(now)
            if (score > bestScore ||
                (score == bestScore && candidate.firstTimestampMillis < pendingQueue[bestIndex].firstTimestampMillis)
            ) {
                bestScore = score
                bestIndex = i
            }
        }

        val selected = pendingQueue.removeAt(bestIndex)
        // Anti-starvation: seluruh item yang dilewati mendapat kenaikan deferCount
        for (remaining in pendingQueue) {
            remaining.deferCount++
        }
        return selected.toImmutableSnapshot() to selected.waiters.toList()
    }

    private fun ensureConsumerLoopRunning() {
        if (consumerRunning.compareAndSet(false, true)) {
            coordinatorScope.launch {
                try {
                    runConsumerLoop()
                } finally {
                    consumerRunning.set(false)
                    // Jika masih ada item yang baru saja masuk saat loop berhenti, nyalakan kembali
                    val hasMore = queueMutex.withLock { pendingQueue.isNotEmpty() }
                    if (hasMore && coordinatorScope.isActive) {
                        ensureConsumerLoopRunning()
                        wakeUpChannel.trySend(Unit)
                    }
                }
            }
        }
    }

    private suspend fun runConsumerLoop() {
        while (coordinatorScope.isActive) {
            val hasPending = queueMutex.withLock { pendingQueue.isNotEmpty() }
            if (!hasPending) {
                wakeUpChannel.receiveCatching()
            }
            if (coalesceWindowMs > 0L) {
                delay(coalesceWindowMs)
            }

            while (coordinatorScope.isActive) {
                val polled = queueMutex.withLock { pollNextBatchByPriorityLocked() } ?: break
                val (batch, waiters) = polled
                executeSingleBatch(batch, waiters)
            }
        }
    }

    private suspend fun executeSingleBatch(
        batch: CoalescedScanBatch,
        waiters: List<CompletableDeferred<ScanExecutionResult>>
    ) {
        executionMutex.withLock {
            val activeCount = activeHeavyScans.incrementAndGet()
            val maxObserved = maxActiveHeavyScansObserved.updateAndGet { prev -> maxOf(prev, activeCount) }
            val startElapsed = SystemClock.elapsedRealtime()
            val scanId = if (context != null) {
                SystemDiagnosticTracker.beginScanSession(
                    context = context,
                    triggerSource = batch.primarySource.name,
                    scanType = batch.type.name,
                    parentScanId = null,
                    targetSummary = "batch=${batch.batchId},merged=${batch.mergedRequestCount},uris=${batch.changedUris.size},saf=${batch.safTreeUris.size}"
                )
            } else {
                localScanIdGenerator.incrementAndGet()
            }
            currentRunningScanId = scanId
            currentRunningBatch = batch
            totalScansStarted.incrementAndGet()

            val pendingNow = pendingQueueSize()
            recordCoordinatorEvent(
                event = "SCAN_STARTED",
                requestId = batch.primaryRequestId,
                scanId = scanId,
                source = batch.primarySource,
                type = batch.type,
                priority = batch.priority,
                mergedCount = batch.mergedRequestCount,
                uriCount = batch.changedUris.size,
                safFolderCount = batch.safTreeUris.size,
                pendingRequests = pendingNow,
                activeScans = activeCount,
                maxActiveScans = maxObserved,
                status = "STARTED",
                details = "batch_id=${batch.batchId}, request_ids=${batch.mergedRequestIds}, defer_count=${batch.deferCount}"
            )

            var scanStatus = "SUCCESS"
            var errorMessage: String? = null
            var result: ScanExecutionResult? = null

            val job = coroutineContext[Job]
            activeExecutionJob = job

            try {
                val execContext = ActiveScanExecutionContext(
                    activeScanId = scanId,
                    activeBatchId = batch.batchId,
                    activeType = batch.type
                )
                val rawResult = withContext(execContext) {
                    executor(batch, scanId)
                }
                val durationMs = (SystemClock.elapsedRealtime() - startElapsed).coerceAtLeast(0L)
                val finalResult = rawResult.copy(
                    scanId = scanId,
                    batchId = batch.batchId,
                    primaryRequestId = batch.primaryRequestId,
                    mergedRequestIds = batch.mergedRequestIds,
                    mergedRequestCount = batch.mergedRequestCount,
                    executedType = batch.type,
                    primarySource = batch.primarySource,
                    priority = batch.priority,
                    changedUrisProcessed = if (rawResult.changedUrisProcessed.isNotEmpty()) rawResult.changedUrisProcessed else batch.changedUris,
                    safFoldersProcessed = if (rawResult.safFoldersProcessed.isNotEmpty()) rawResult.safFoldersProcessed else batch.safTreeUris,
                    durationMs = durationMs
                )
                result = finalResult
                totalScansFinished.incrementAndGet()
                for (waiter in waiters) {
                    waiter.complete(finalResult)
                }
            } catch (ce: CancellationException) {
                scanStatus = "CANCELLED"
                errorMessage = ce.message ?: "Scan cancelled"
                totalScansCancelled.incrementAndGet()
                for (waiter in waiters) {
                    waiter.cancel(ce)
                }
            } catch (t: Throwable) {
                scanStatus = "FAILED"
                errorMessage = "${t.javaClass.simpleName}: ${t.message ?: "Unknown scan failure"}"
                totalScansFailed.incrementAndGet()
                for (waiter in waiters) {
                    waiter.completeExceptionally(t)
                }
            } finally {
                val durationMs = (SystemClock.elapsedRealtime() - startElapsed).coerceAtLeast(0L)
                activeExecutionJob = null
                currentRunningBatch = null
                currentRunningScanId = 0L
                val remainingActive = activeHeavyScans.decrementAndGet().coerceAtLeast(0)
                val pendingAfter = pendingQueueSize()

                if (context != null) {
                    SystemDiagnosticTracker.endScanSession(
                        context = context,
                        scanId = scanId,
                        status = scanStatus,
                        errorReason = errorMessage,
                        entriesExamined = result?.entriesExamined ?: 0,
                        filesFound = result?.filesFound ?: 0,
                        newCandidates = result?.enqueuedCount ?: 0,
                        skippedKnown = result?.skippedKnown ?: 0,
                        foldersTraversed = result?.foldersTraversed ?: 0,
                        maxSafDepth = result?.maxSafDepth ?: 0
                    )
                }

                val finishEventName = when (scanStatus) {
                    "CANCELLED" -> "SCAN_CANCELLED"
                    "FAILED" -> "SCAN_FAILED"
                    else -> "SCAN_FINISHED"
                }
                recordCoordinatorEvent(
                    event = finishEventName,
                    requestId = batch.primaryRequestId,
                    scanId = scanId,
                    source = batch.primarySource,
                    type = batch.type,
                    priority = batch.priority,
                    mergedCount = batch.mergedRequestCount,
                    uriCount = batch.changedUris.size,
                    safFolderCount = batch.safTreeUris.size,
                    pendingRequests = pendingAfter,
                    activeScans = remainingActive,
                    maxActiveScans = maxActiveHeavyScansObserved.get(),
                    durationMs = durationMs,
                    status = scanStatus,
                    details = if (errorMessage != null) {
                        "error=$errorMessage"
                    } else {
                        "enqueued=${result?.enqueuedCount ?: 0}, found=${result?.filesFound ?: 0}, examined=${result?.entriesExamined ?: 0}, " +
                            "ms_rows=${result?.mediaStoreRowsExamined ?: 0}, ms_new=${result?.mediaStoreNewRows ?: 0}, ms_skip=${result?.mediaStoreSkippedKnown ?: 0}, " +
                            "saf_dirs=${result?.safDirectoriesExamined ?: 0}, saf_entries=${result?.safDocumentEntriesExamined ?: 0}, " +
                            "saf_new=${result?.safNewDocuments ?: 0}, saf_unchanged=${result?.safUnchangedDocuments ?: 0}, " +
                            "saf_meta_na=${result?.safMetadataUnavailable ?: 0}, saf_perm_err=${result?.safPermissionErrors ?: 0}, " +
                            "saf_trunc=${result?.safTraversalTruncation ?: 0}, db_lookups=${result?.databaseLookupCount ?: 0}"
                    }
                )
            }
        }
    }

    /**
     * Membatalkan pemindaian yang sedang berjalan dan/atau antrean yang masih menunggu melalui lifecycle yang sah
     * (misalnya saat Auto Backup dimatikan oleh pengguna).
     * Seluruh status aktif dijamin kembali ke 0 melalui blok `finally`.
     */
    suspend fun cancelActiveAndPendingScans(reason: String = "Cancelled by lifecycle") {
        val cancelledWaiters = mutableListOf<Pair<MutablePendingBatch, List<CompletableDeferred<ScanExecutionResult>>>>()
        queueMutex.withLock {
            for (batch in pendingQueue) {
                cancelledWaiters.add(batch to batch.waiters.toList())
            }
            pendingQueue.clear()
        }
        val cancelEx = CancellationException(reason)
        for ((batch, waiters) in cancelledWaiters) {
            totalScansCancelled.incrementAndGet()
            recordCoordinatorEvent(
                event = "SCAN_CANCELLED",
                requestId = batch.primaryRequestId,
                scanId = 0L,
                source = batch.primarySource,
                type = batch.type,
                priority = batch.priority,
                mergedCount = batch.mergedRequestCount,
                uriCount = batch.changedUris.size,
                safFolderCount = batch.safTreeUris.size,
                pendingRequests = 0,
                status = "CANCELLED",
                details = "Pending batch_${batch.batchId} dibatalkan: $reason"
            )
            for (w in waiters) {
                w.cancel(cancelEx)
            }
        }
        activeExecutionJob?.cancel(cancelEx)
    }

    fun cancelActiveAndPendingScansAsync(reason: String = "Cancelled by lifecycle") {
        coordinatorScope.launch {
            cancelActiveAndPendingScans(reason)
        }
    }

    fun isRunning(): Boolean = activeHeavyScans.get() > 0

    fun isScanRunning(): Boolean = isRunning()

    fun pendingQueueSize(): Int = synchronized(pendingQueue) { pendingQueue.size }

    fun getPendingCount(): Int = pendingQueueSize()

    fun isIdle(): Boolean = activeHeavyScans.get() == 0 && pendingQueueSize() == 0

    fun resetMetricsForTesting() {
        synchronized(coordinatorHistoryLock) {
            recordedCoordinatorEvents.clear()
        }
        maxActiveHeavyScansObserved.set(0)
        totalRequestsSubmitted.set(0)
        totalRequestsMerged.set(0)
        totalBatchesQueued.set(0)
        totalScansStarted.set(0)
        totalScansFinished.set(0)
        totalScansFailed.set(0)
        totalScansCancelled.set(0)
        recursiveCallsPrevented.set(0)
    }

    private fun recordCoordinatorEvent(
        event: String,
        requestId: Long,
        scanId: Long,
        source: ScanTriggerSource,
        type: ScanType,
        priority: ScanPriority,
        mergedCount: Int,
        uriCount: Int,
        safFolderCount: Int,
        pendingRequests: Int,
        activeScans: Int = activeHeavyScans.get().coerceAtLeast(0),
        maxActiveScans: Int = maxActiveHeavyScansObserved.get().coerceAtLeast(0),
        durationMs: Long = 0L,
        status: String = "OK",
        details: String = ""
    ) {
        val safeDetails = SystemDiagnosticTracker.maskSafUrisAndSecrets(details)
        val diagEvent = CoordinatorDiagnosticEvent(
            event = event,
            requestId = requestId,
            scanId = scanId,
            source = source,
            type = type,
            priority = priority,
            mergedCount = mergedCount,
            uriCount = uriCount,
            safFolderCount = safFolderCount,
            pendingRequests = pendingRequests,
            activeScans = activeScans,
            maxActiveScans = maxActiveScans,
            durationMs = durationMs,
            status = status,
            details = safeDetails
        )
        synchronized(coordinatorHistoryLock) {
            recordedCoordinatorEvents.add(0, diagEvent)
            while (recordedCoordinatorEvents.size > 60) {
                recordedCoordinatorEvents.removeAt(recordedCoordinatorEvents.lastIndex)
            }
        }
        if (context != null) {
            SystemDiagnosticTracker.record(
                context = context,
                eventType = event,
                componentName = "ScanCoordinator",
                status = status,
                details = diagEvent.toFormattedLogString()
            )
            if (event == "SCAN_FAILED") {
                val appCtx = context.applicationContext
                coordinatorScope.launch {
                    runCatching {
                        com.example.ServiceLocator.getInstance(appCtx).logger.log(
                            level = "WARN",
                            category = ActivityLogger.CATEGORY_BACKGROUND_SCAN,
                            title = "[SCAN_COORDINATOR] $event ($type)",
                            message = diagEvent.toFormattedLogString()
                        )
                    }
                }
            }
        }
    }
}
