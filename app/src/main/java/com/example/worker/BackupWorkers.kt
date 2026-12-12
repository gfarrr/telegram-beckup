package com.example.worker

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.MainActivity
import com.example.R
import com.example.ServiceLocator
import com.example.data.prefs.NetworkPolicyMode
import com.example.security.SecureTokenStore
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Mode ikon notifikasi sesuai aktivitas nyata:
 * - STANDBY_SCAN_BOX: Ikon blok kotak / logo aplikasi saat hanya memindai atau siaga.
 * - UPLOADING_ANIMATED_UP: Ikon animasi bergerak mengarah ke atas saat sedang melakukan upload.
 * - DOWNLOADING_ANIMATED_DOWN: Ikon animasi bergerak mengarah ke bawah saat sedang melakukan unduhan.
 * - COMPLETED_BOX: Ikon blok kotak saat seluruh antrean selesai.
 */
enum class NotificationIconMode {
    STANDBY_SCAN_BOX,
    UPLOADING_ANIMATED_UP,
    DOWNLOADING_ANIMATED_DOWN,
    COMPLETED_BOX;

    fun resolveSmallIconResId(): Int = when (this) {
        STANDBY_SCAN_BOX -> R.drawable.ic_notification_standby_box
        UPLOADING_ANIMATED_UP -> android.R.drawable.stat_sys_upload
        DOWNLOADING_ANIMATED_DOWN -> android.R.drawable.stat_sys_download
        COMPLETED_BOX -> R.drawable.ic_notification_standby_box
    }
}

enum class ForegroundStartStatus {
    IDLE,
    RUNNING_FOREGROUND,
    DELEGATED_TO_WORKMANAGER,
    FAILED_START_FOREGROUND_SERVICE,
    FAILED_START_FOREGROUND_PROMOTION,
    STOPPED_ON_TIMEOUT,
    STOPPED_NORMALLY
}

/**
 * Tahap 5 — Status eksplisit siklus hidup Foreground Service transfer.
 */
enum class ServiceLifecycleState {
    IDLE,
    STARTING,
    FOREGROUND_ACTIVE,
    TRANSFER_RUNNING,
    TRANSFER_PAUSED,
    RECOVERING,
    STOPPING,
    STOPPED,
    ERROR
}

data class ForegroundServiceDiagnosticEvent(
    val status: ForegroundStartStatus,
    val action: String,
    val reason: String,
    val exceptionClass: String? = null,
    val timestampMillis: Long = System.currentTimeMillis()
)

/**
 * Pelacak diagnostik background persisten dan real-time (Tahap 1 — System Diagnostics & Forensic Monitoring):
 * Mencatat [MEMORY], [PROCESS_EXIT], [SERVICE_LIFECYCLE], [SCAN_REQUESTED], [SCAN_START], [SCAN_FINISH],
 * [SCAN_FAILED], [SCAN_CANCELLED], [SCAN_CONCURRENCY], [PERFORMANCE], dan [ANR_DIAGNOSTICS]
 * tanpa mengubah perilaku operasional maupun skema database, serta tanpa membocorkan token/URI pribadi.
 */
object SystemDiagnosticTracker {
    val recordedEvents = java.util.concurrent.CopyOnWriteArrayList<com.example.data.db.SystemDiagnosticEntity>()
    private val seenRecordedEventTypes = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val eventsListLock = Any()
    private val diagnosticScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val recentDiagnosticSignatures = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val diagnosticInsertCounter = java.util.concurrent.atomic.AtomicInteger(0)
    private val clearGeneration = java.util.concurrent.atomic.AtomicLong(0L)

    val processSessionId: String = "ps_${System.currentTimeMillis().toString(36)}_${android.os.Process.myPid()}"
    val currentPid: Int
        get() = android.os.Process.myPid()

    private val scanIdGenerator = java.util.concurrent.atomic.AtomicLong(0L)
    private val activeScansMap = java.util.concurrent.ConcurrentHashMap<Long, ActiveScanSession>()
    private val activeScanCounter = java.util.concurrent.atomic.AtomicInteger(0)
    val maxConcurrentScansObserved = java.util.concurrent.atomic.AtomicInteger(0)
    val overlapEventsDetected = java.util.concurrent.atomic.AtomicInteger(0)
    val lastRecordedProcessExits = java.util.concurrent.CopyOnWriteArrayList<ProcessExitDiagnosticRecord>()

    @Volatile
    var lastDetectedAbnormalProcessKillAtMs: Long = 0L
        internal set

    // Stage 4: Scheduler Consolidation Instrumentation
    data class SchedulerDiagnosticRecord(
        val eventType: String,
        val uniqueWorkName: String,
        val workId: String,
        val schedulerType: String,
        val triggerSource: String,
        val workState: String,
        val existingWorkPolicy: String = "KEEP",
        val runAttemptCount: Int = 0,
        val durationMs: Long = 0L,
        val resultStatus: String = "",
        val errorClass: String? = null,
        val errorReason: String = "NONE",
        val constraintsSummary: String = "NONE",
        val timestampMillis: Long = System.currentTimeMillis()
    ) {
        val workName: String get() = uniqueWorkName
        val executionState: String get() = workState
        val retryAttempt: Int get() = runAttemptCount
        val result: String get() = resultStatus

        fun toForensicLogLine(): String {
            val errPart = if (!errorClass.isNullOrBlank() || (errorReason.isNotBlank() && errorReason != "NONE")) {
                " | error=${errorClass ?: "ERR"}:$errorReason"
            } else {
                ""
            }
            return "[$eventType] uniqueWork=$uniqueWorkName | workId=$workId | scheduler=$schedulerType | " +
                "source=$triggerSource | policy=$existingWorkPolicy | state=$workState | attempt=$runAttemptCount | " +
                "durationMs=$durationMs | result=$resultStatus | constraints=$constraintsSummary | ts=$timestampMillis$errPart"
        }
    }

    val recordedSchedulerEvents = java.util.concurrent.CopyOnWriteArrayList<SchedulerDiagnosticRecord>()
    val schedulerRegisteredCount = java.util.concurrent.atomic.AtomicInteger(0)
    val schedulerUpdatedCount = java.util.concurrent.atomic.AtomicInteger(0)
    val schedulerTriggeredCount = java.util.concurrent.atomic.AtomicInteger(0)
    val schedulerStartedCount = java.util.concurrent.atomic.AtomicInteger(0)
    val schedulerFinishedCount = java.util.concurrent.atomic.AtomicInteger(0)
    val schedulerFailedCount = java.util.concurrent.atomic.AtomicInteger(0)
    val schedulerCancelledCount = java.util.concurrent.atomic.AtomicInteger(0)
    val schedulerRecoveredCount = java.util.concurrent.atomic.AtomicInteger(0)
    val schedulerDuplicatePreventedCount = java.util.concurrent.atomic.AtomicInteger(0)

    // Stage 5: Foreground Service Lifecycle Instrumentation
    data class ServiceLifecycleDiagnosticRecord(
        val eventType: String,
        val timestampMillis: Long = System.currentTimeMillis(),
        val processSessionId: String = SystemDiagnosticTracker.processSessionId,
        val pid: Int = SystemDiagnosticTracker.currentPid,
        val startId: Int = -1,
        val triggerSource: String = "UNKNOWN",
        val transferId: String = "NONE",
        val maskedFileId: String = "NONE",
        val activeJobsCount: Int = 0,
        val pendingJobsCount: Int = 0,
        val dbStatus: String = "IDLE",
        val serviceDurationMs: Long = 0L,
        val stopReason: String = "NONE",
        val errorClass: String? = null,
        val serviceStatus: String = "ACTIVE"
    ) {
        val timestamp: Long get() = timestampMillis
        val processSession: String get() = processSessionId

        fun toForensicLogLine(): String {
            val safeErrorClass = errorClass?.takeIf { it.isNotBlank() } ?: "NONE"
            return "[SERVICE_LIFECYCLE] event=$eventType | ts=$timestampMillis | process_session=$processSessionId | " +
                "pid=$pid | start_id=$startId | trigger=$triggerSource | transfer_id=$transferId | " +
                "file_id=$maskedFileId | masked_file_id=$maskedFileId | active_jobs=$activeJobsCount | " +
                "pending_jobs=$pendingJobsCount | db_status=$dbStatus | duration_ms=$serviceDurationMs | " +
                "service_duration_ms=$serviceDurationMs | service_status=$serviceStatus | " +
                "stop_reason=$stopReason | error_class=$safeErrorClass"
        }
    }

    val recordedServiceLifecycleEvents = java.util.concurrent.CopyOnWriteArrayList<ServiceLifecycleDiagnosticRecord>()
    val serviceRequestedCount = java.util.concurrent.atomic.AtomicInteger(0)
    val serviceCreatedCount = java.util.concurrent.atomic.AtomicInteger(0)
    val serviceForegroundCount = java.util.concurrent.atomic.AtomicInteger(0)
    val serviceTransferStartedCount = java.util.concurrent.atomic.AtomicInteger(0)
    val serviceTransferFinishedCount = java.util.concurrent.atomic.AtomicInteger(0)
    val serviceIdleCount = java.util.concurrent.atomic.AtomicInteger(0)
    val serviceStopRequestedCount = java.util.concurrent.atomic.AtomicInteger(0)
    val serviceStoppedCount = java.util.concurrent.atomic.AtomicInteger(0)
    val serviceRestartedCount = java.util.concurrent.atomic.AtomicInteger(0)
    val serviceRecoveryStartedCount = java.util.concurrent.atomic.AtomicInteger(0)
    val serviceRecoveryFinishedCount = java.util.concurrent.atomic.AtomicInteger(0)
    val serviceStartFailedCount = java.util.concurrent.atomic.AtomicInteger(0)
    val serviceTimeoutCount = java.util.concurrent.atomic.AtomicInteger(0)
    val serviceInterruptedCount = java.util.concurrent.atomic.AtomicInteger(0)
    val memoryTrimEventsCount = java.util.concurrent.atomic.AtomicInteger(0)

    private val DIAGNOSTIC_URI_REDACT_REGEX = Regex("""(?:content|file)://[^\s|,;\]]+""")
    private val EXIT_SUBREASON_REGEX = Regex("""subreason=([^\s,)]+)""", RegexOption.IGNORE_CASE)

    /**
     * Tahap 6 — Rekaman profil eksekusi CPU vs Wall-Clock vs I/O Wait beserta delta RAM (Sebelum vs Sesudah).
     */
    data class CpuAndMemoryProfileRecord(
        val operationName: String,
        val componentName: String,
        val startTimeMillis: Long,
        val finishTimeMillis: Long,
        val wallDurationMs: Long,
        val threadCpuDurationMs: Long,
        val processCpuDurationMs: Long,
        val ioWaitDurationMs: Long,
        val itemsProcessed: Int,
        val resultStatus: String,
        val beforeMemory: MemorySnapshotReport,
        val afterMemory: MemorySnapshotReport
    ) {
        val javaHeapDeltaBytes: Long
            get() = afterMemory.javaHeapUsedBytes - beforeMemory.javaHeapUsedBytes
        val nativeHeapDeltaBytes: Long
            get() = afterMemory.nativeHeapAllocatedBytes - beforeMemory.nativeHeapAllocatedBytes
        val totalPssDeltaKb: Int
            get() = if (beforeMemory.totalPssKb >= 0 && afterMemory.totalPssKb >= 0) {
                afterMemory.totalPssKb - beforeMemory.totalPssKb
            } else {
                0
            }

        fun toForensicLogLine(): String {
            return "[STAGE6_PROFILE] op=$operationName | component=$componentName | status=$resultStatus | " +
                "items=$itemsProcessed | start_ts=$startTimeMillis | finish_ts=$finishTimeMillis | " +
                "wall_ms=$wallDurationMs | thread_cpu_ms=$threadCpuDurationMs | proc_cpu_ms=$processCpuDurationMs | " +
                "io_wait_ms=$ioWaitDurationMs | java_before_kb=${beforeMemory.javaHeapUsedBytes / 1024} | " +
                "java_after_kb=${afterMemory.javaHeapUsedBytes / 1024} | java_delta_kb=${javaHeapDeltaBytes / 1024} | " +
                "peak_java_kb=${afterMemory.peakJavaHeapBytes / 1024} | native_alloc_kb=${afterMemory.nativeHeapAllocatedBytes / 1024} | " +
                "total_pss_kb=${afterMemory.totalPssKb} | dalvik_pss_kb=${afterMemory.dalvikPssKb} | " +
                "native_pss_kb=${afterMemory.nativePssKb} | other_pss_kb=${afterMemory.otherPssKb}"
        }
    }

    val recordedProfileRecords = java.util.concurrent.CopyOnWriteArrayList<CpuAndMemoryProfileRecord>()

    data class ActiveScanSession(
        val scanId: Long,
        val parentScanId: Long?,
        val type: String,
        val source: String,
        val startTimeMillis: Long,
        val startElapsedRealtime: Long,
        val targetSummary: String = ""
    )

    data class ProcessExitDiagnosticRecord(
        val pid: Int,
        val processName: String,
        val reasonCode: Int,
        val reasonName: String,
        val subReason: String,
        val status: Int,
        val importance: Int,
        val pssKb: Long,
        val rssKb: Long,
        val timestampMillis: Long,
        val description: String
    ) {
        fun toFormattedLogLine(): String {
            val pssStr = if (pssKb > 0L) "${pssKb / 1024}MB(${pssKb}KB)" else "NOT_AVAILABLE"
            val rssStr = if (rssKb > 0L) "${rssKb / 1024}MB(${rssKb}KB)" else "NOT_AVAILABLE"
            return "[PROCESS_EXIT] exit_ts=$timestampMillis pid=$pid process=$processName reason=$reasonName($reasonCode) subreason=$subReason status=$status importance=$importance last_pss=$pssStr last_rss=$rssStr desc=$description"
        }
    }

    private val noisyEventsExcludedFromTelegramLog = setOf(
        "SAF_SCAN_STARTED",
        "SAF_SCAN_COMPLETED",
        "SCAN_COORDINATOR",
        "SCAN_STARTED",
        "SCAN_COMPLETED",
        "SCAN_REQUESTED",
        "SCAN_MERGED",
        "SCAN_QUEUED",
        "SCAN_START",
        "SCAN_FINISH",
        "SCAN_FINISHED",
        "SCAN_FAILED",
        "SCAN_CANCELLED",
        "SCAN_RECURSIVE_PREVENTED",
        "SCAN_CONCURRENCY",
        "SCAN_DURATION",
        "SCAN_DUPLICATE_TRIGGER",
        "SCHEDULER_REGISTERED",
        "SCHEDULER_UPDATED",
        "SCHEDULER_TRIGGERED",
        "SCHEDULER_STARTED",
        "SCHEDULER_FINISHED",
        "SCHEDULER_CANCELLED",
        "SCHEDULER_RECOVERED",
        "SCHEDULER_DUPLICATE_PREVENTED",
        "MEMORY_USAGE",
        "MEMORY",
        "PROCESS_EXIT",
        "SERVICE_LIFECYCLE",
        "SERVICE_REQUESTED",
        "SERVICE_CREATED",
        "SERVICE_CREATE",
        "SERVICE_START_COMMAND",
        "SERVICE_FOREGROUND",
        "SERVICE_FOREGROUND_ENTER",
        "SERVICE_TRANSFER_STARTED",
        "SERVICE_TRANSFER_FINISHED",
        "SERVICE_IDLE",
        "SERVICE_TASK_REMOVED",
        "SERVICE_DESTROY",
        "SERVICE_RECOVERY_STARTED",
        "SERVICE_RECOVERY_FINISHED",
        "SERVICE_TIMEOUT",
        "SERVICE_INTERRUPTED",
        "PERFORMANCE",
        "ANR_DIAGNOSTICS",
        "ACTIVE_WORKERS",
        "ACTIVE_COROUTINES",
        "BACKGROUND_SERVICE_STATE",
        "WORKER_RESTARTED",
        "SERVICE_RESTARTED",
        "PROCESS_RECOVERY",
        "ANR_RELATED_WARNING",
        "FILE_DISCOVERED",
        "FILE_SKIPPED",
        "FILE_ENQUEUED",
        "AUTO_QUEUE_TRIGGERED",
        "AUTO_UPLOAD_STARTED",
        "AUTO_UPLOAD_RETRY_SCHEDULED",
        "AUTO_UPLOAD_COMPLETED",
        "WORK_SCHEDULED",
        "SERVICE_START_REQUESTED",
        "SERVICE_STARTED",
        "SERVICE_STOPPED",
        "SERVICE_STOP_REQUESTED",
        "SERVICE_ON_DESTROY",
        "PROCESS_RESTART_RECOVERY",
        "STANDBY_NOTIFICATION_RESTORED",
        "OBSERVER_REGISTERED",
        "OBSERVER_EVENT_RECEIVED",
        "RECONCILIATION_STARTED",
        "RECONCILIATION_COMPLETED",
        "STANDBY_HEARTBEAT"
    )

    private val highFrequencyBoundedEventTypes = setOf(
        "FILE_DISCOVERED",
        "FILE_SKIPPED",
        "FILE_ENQUEUED",
        "MEMORY_USAGE",
        "MEMORY",
        "PERFORMANCE",
        "ACTIVE_COROUTINES",
        "ACTIVE_WORKERS",
        "SCAN_DURATION",
        "SCAN_REQUESTED",
        "SCAN_START",
        "SCAN_FINISH",
        "SCAN_STARTED",
        "SCAN_COMPLETED",
        "SCAN_COORDINATOR",
        "SCAN_CONCURRENCY",
        "SCAN_QUEUED",
        "SCAN_MERGED",
        "SAF_SCAN_STARTED",
        "SAF_SCAN_COMPLETED",
        "RECONCILIATION_STARTED",
        "RECONCILIATION_COMPLETED",
        "OBSERVER_REGISTERED",
        "OBSERVER_EVENT_RECEIVED",
        "SCHEDULER_REGISTERED",
        "SCHEDULER_UPDATED",
        "SCHEDULER_TRIGGERED",
        "SCHEDULER_STARTED",
        "SCHEDULER_FINISHED",
        "SCHEDULER_DUPLICATE_PREVENTED",
        "SERVICE_REQUESTED",
        "SERVICE_CREATED",
        "SERVICE_CREATE",
        "SERVICE_START_COMMAND",
        "SERVICE_FOREGROUND",
        "SERVICE_FOREGROUND_ENTER",
        "SERVICE_TRANSFER_STARTED",
        "SERVICE_TRANSFER_FINISHED",
        "SERVICE_IDLE",
        "SERVICE_STOP_REQUESTED",
        "SERVICE_STOPPED",
        "SERVICE_DESTROY",
        "BACKGROUND_SERVICE_STATE",
        "WORK_SCHEDULED",
        "WORKER_RESTARTED",
        "AUTO_UPLOAD_STARTED",
        "AUTO_UPLOAD_COMPLETED"
    )

    private val persistedDiagnosticCooldowns = java.util.concurrent.ConcurrentHashMap<String, Long>()

    @Volatile var lastObserverEventTimestamp: Long = 0L
    @Volatile var lastScanTimestamp: Long = 0L
    @Volatile var lastReconciliationTimestamp: Long = 0L
    @Volatile var totalFilesDiscovered: Int = 0
    @Volatile var totalFilesEnqueued: Int = 0
    @Volatile var totalFilesSkipped: Int = 0
    @Volatile var lastFailureReason: String? = null
    @Volatile var schedulingFailed: Boolean = false

    // Metrik forensik RAM, ANR, Pemindaian & Konkurensi
    @Volatile var baselineJavaHeapBytes: Long = 0L
    @Volatile var lastJavaHeapUsedBytes: Long = 0L
    @Volatile var lastJavaHeapMaxBytes: Long = 0L
    @Volatile var lastJavaHeapFreeBytes: Long = 0L
    @Volatile var peakJavaHeapUsedBytes: Long = 0L
    @Volatile var lastNativeHeapAllocatedBytes: Long = 0L
    @Volatile var lastNativeHeapSizeBytes: Long = 0L
    @Volatile var lastNativeHeapFreeBytes: Long = 0L
    @Volatile var peakNativeHeapAllocatedBytes: Long = 0L
    @Volatile var lastTotalPssKb: Int = -1
    @Volatile var lastDalvikPssKb: Int = -1
    @Volatile var lastNativePssKb: Int = -1
    @Volatile var lastOtherPssKb: Int = -1
    @Volatile var lastTotalPrivateDirtyKb: Int = -1
    @Volatile var lastMemoryGrowthBytes: Long = 0L
    @Volatile var lastScanDurationMs: Long = 0L
    @Volatile var duplicateScanTriggersSuppressed: Int = 0
    @Volatile var activeWorkersCount: Int = 0
    @Volatile var activeCoroutinesCount: Int = 0
    @Volatile var anrWarningsCount: Int = 0

    data class MemorySnapshotReport(
        val stage: String,
        val javaHeapUsedBytes: Long,
        val javaHeapMaxBytes: Long,
        val nativeHeapAllocatedBytes: Long,
        val peakJavaHeapBytes: Long,
        val memoryGrowthBytes: Long,
        val javaHeapFreeBytes: Long = (javaHeapMaxBytes - javaHeapUsedBytes).coerceAtLeast(0L),
        val nativeHeapSizeBytes: Long = 0L,
        val nativeHeapFreeBytes: Long = 0L,
        val totalPssKb: Int = -1,
        val dalvikPssKb: Int = -1,
        val nativePssKb: Int = -1,
        val otherPssKb: Int = -1,
        val totalPrivateDirtyKb: Int = -1,
        val processSessionId: String = SystemDiagnosticTracker.processSessionId,
        val pid: Int = SystemDiagnosticTracker.currentPid,
        val timestampMillis: Long = System.currentTimeMillis()
    ) {
        val javaHeapUsedMb: Long
            get() = javaHeapUsedBytes / (1024 * 1024)
        val javaHeapMaxMb: Long
            get() = (javaHeapMaxBytes / (1024 * 1024)).coerceAtLeast(1L)

        fun toForensicLogString(componentName: String): String {
            fun fmtKb(kb: Int): String = if (kb >= 0) "${kb / 1024}MB(${kb}KB)" else "NOT_AVAILABLE"
            fun fmtBytes(bytes: Long): String = if (bytes >= 0L) "${bytes / (1024 * 1024)}MB(${bytes / 1024}KB)" else "NOT_AVAILABLE"
            return "[MEMORY] stage=$stage | component=$componentName | process_session=$processSessionId | pid=$pid | " +
                "TOTAL_PSS=${fmtKb(totalPssKb)} | DALVIK_PSS=${fmtKb(dalvikPssKb)} | NATIVE_PSS=${fmtKb(nativePssKb)} | " +
                "OTHER_PSS=${fmtKb(otherPssKb)} | TOTAL_PRIVATE_DIRTY=${fmtKb(totalPrivateDirtyKb)} | " +
                "JAVA_HEAP_USED=${fmtBytes(javaHeapUsedBytes)} | JAVA_HEAP_MAX=${fmtBytes(javaHeapMaxBytes)} | " +
                "JAVA_HEAP_FREE=${fmtBytes(javaHeapFreeBytes)} | NATIVE_HEAP_ALLOCATED=${fmtBytes(nativeHeapAllocatedBytes)} | " +
                "NATIVE_HEAP_SIZE=${fmtBytes(nativeHeapSizeBytes)} | NATIVE_HEAP_FREE=${fmtBytes(nativeHeapFreeBytes)} | " +
                "PEAK_JAVA_HEAP=${fmtBytes(peakJavaHeapBytes)} | javaUsed=${javaHeapUsedMb}MB/${javaHeapMaxMb}MB | " +
                "native=${nativeHeapAllocatedBytes / (1024 * 1024)}MB | peak=${peakJavaHeapBytes / (1024 * 1024)}MB | " +
                "growth=${memoryGrowthBytes / 1024}KB | ts=$timestampMillis"
        }
    }

    /**
     * Menyaring token rahasia dan menyamarkan URI pribadi (SAF / MediaStore / file) menggunakan hash pendek
     * agar tidak membocorkan nama folder atau path pribadi pengguna di dalam log diagnosis.
     */
    fun maskSafUrisAndSecrets(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val secretCleaned = SecureTokenStore.redactSecrets(raw)
        if (!secretCleaned.contains("://")) return secretCleaned
        return secretCleaned.replace(DIAGNOSTIC_URI_REDACT_REGEX) { match ->
            val uriStr = match.value
            val hashSuffix = runCatching {
                val digest = java.security.MessageDigest.getInstance("SHA-256").digest(uriStr.toByteArray(Charsets.UTF_8))
                com.example.backup.IntegrityChecker.bytesToHex(digest, 4)
            }.getOrDefault("redacted")
            val scheme = uriStr.substringBefore("://", "uri")
            "$scheme://[REDACTED_URI:$hashSuffix]"
        }
    }

    fun currentActiveWorkersCount(): Int = activeWorkersCount.coerceAtLeast(0)

    fun currentActiveScansCount(): Int = activeScanCounter.get().coerceAtLeast(0)

    @Volatile
    private var lastPssSampleAtMs: Long = 0L

    fun getActiveScansSnapshot(): List<ActiveScanSession> = activeScansMap.values.sortedBy { it.scanId }

    fun captureMemorySnapshot(stage: String, includeDetailedPss: Boolean = false): MemorySnapshotReport {
        val runtime = Runtime.getRuntime()
        val usedJava = (runtime.totalMemory() - runtime.freeMemory()).coerceAtLeast(0L)
        val maxJava = runtime.maxMemory().coerceAtLeast(usedJava)
        val freeJava = (maxJava - usedJava).coerceAtLeast(0L)
        val nativeAlloc = runCatching { android.os.Debug.getNativeHeapAllocatedSize() }.getOrDefault(-1L)
        val nativeSize = runCatching { android.os.Debug.getNativeHeapSize() }.getOrDefault(-1L)
        val nativeFree = runCatching { android.os.Debug.getNativeHeapFreeSize() }.getOrDefault(-1L)

        var totalPss = lastTotalPssKb
        var dalvikPss = lastDalvikPssKb
        var nativePss = lastNativePssKb
        var otherPss = lastOtherPssKb
        var totalPrivateDirty = lastTotalPrivateDirtyKb
        val isRobolectric = Build.FINGERPRINT.equals("robolectric", ignoreCase = true)
        val isMainThreadOnDevice = android.os.Looper.myLooper() == android.os.Looper.getMainLooper() && !isRobolectric
        val nowMs = System.currentTimeMillis()
        // Debug.getMemoryInfo melakukan IPC mahal; hanya panggil saat diminta eksplisit, Robolectric, atau tiap >= 5 menit.
        val pssIntervalDue = isRobolectric || includeDetailedPss || totalPss <= 0 || (nowMs - lastPssSampleAtMs) >= 300_000L
        if (isMainThreadOnDevice) {
            if (pssIntervalDue) {
                lastPssSampleAtMs = nowMs
                diagnosticScope.launch {
                    runCatching {
                        val memInfo = android.os.Debug.MemoryInfo()
                        android.os.Debug.getMemoryInfo(memInfo)
                        lastTotalPssKb = memInfo.totalPss
                        lastDalvikPssKb = memInfo.dalvikPss
                        lastNativePssKb = memInfo.nativePss
                        lastOtherPssKb = memInfo.otherPss
                        lastTotalPrivateDirtyKb = memInfo.totalPrivateDirty
                    }
                }
            }
        } else if (pssIntervalDue) {
            lastPssSampleAtMs = nowMs
            runCatching {
                val memInfo = android.os.Debug.MemoryInfo()
                android.os.Debug.getMemoryInfo(memInfo)
                totalPss = memInfo.totalPss
                dalvikPss = memInfo.dalvikPss
                nativePss = memInfo.nativePss
                otherPss = memInfo.otherPss
                totalPrivateDirty = memInfo.totalPrivateDirty
                lastTotalPssKb = totalPss
                lastDalvikPssKb = dalvikPss
                lastNativePssKb = nativePss
                lastOtherPssKb = otherPss
                lastTotalPrivateDirtyKb = totalPrivateDirty
            }
        }

        if (baselineJavaHeapBytes <= 0L) {
            baselineJavaHeapBytes = usedJava
        }
        lastJavaHeapUsedBytes = usedJava
        lastJavaHeapMaxBytes = maxJava
        lastJavaHeapFreeBytes = freeJava
        if (usedJava > peakJavaHeapUsedBytes) {
            peakJavaHeapUsedBytes = usedJava
        }
        val safeNativeAlloc = nativeAlloc.coerceAtLeast(0L)
        lastNativeHeapAllocatedBytes = safeNativeAlloc
        lastNativeHeapSizeBytes = nativeSize.coerceAtLeast(0L)
        lastNativeHeapFreeBytes = nativeFree.coerceAtLeast(0L)
        if (safeNativeAlloc > peakNativeHeapAllocatedBytes) {
            peakNativeHeapAllocatedBytes = safeNativeAlloc
        }

        val growth = usedJava - baselineJavaHeapBytes
        lastMemoryGrowthBytes = growth
        return MemorySnapshotReport(
            stage = stage,
            javaHeapUsedBytes = usedJava,
            javaHeapMaxBytes = maxJava,
            nativeHeapAllocatedBytes = safeNativeAlloc,
            peakJavaHeapBytes = peakJavaHeapUsedBytes,
            memoryGrowthBytes = growth,
            javaHeapFreeBytes = freeJava,
            nativeHeapSizeBytes = nativeSize,
            nativeHeapFreeBytes = nativeFree,
            totalPssKb = totalPss,
            dalvikPssKb = dalvikPss,
            nativePssKb = nativePss,
            otherPssKb = otherPss,
            totalPrivateDirtyKb = totalPrivateDirty,
            processSessionId = processSessionId,
            pid = currentPid
        )
    }

    fun recordMemorySnapshot(
        context: Context?,
        stage: String,
        componentName: String = "MemoryMonitor"
    ): MemorySnapshotReport {
        val snap = captureMemorySnapshot(stage, includeDetailedPss = false)
        val detailsLine = snap.toForensicLogString(componentName)
        record(
            context = context,
            eventType = "MEMORY_USAGE",
            componentName = componentName,
            status = "OK",
            details = detailsLine
        )
        return snap
    }

    fun recordMemoryTrimEvent(
        context: Context?,
        level: Int,
        componentName: String = "ServiceLocator"
    ): MemorySnapshotReport {
        val trimCount = memoryTrimEventsCount.incrementAndGet()
        val snap = captureMemorySnapshot("TRIM_MEMORY_LEVEL_$level", includeDetailedPss = true)
        val detailsLine = "${snap.toForensicLogString(componentName)} | trim_level=$level | trim_count=$trimCount"
        record(
            context = context,
            eventType = "MEMORY_USAGE",
            componentName = componentName,
            status = "TRIM_MEMORY_$level",
            details = detailsLine
        )
        return snap
    }

    /**
     * Mengukur waktu eksekusi CPU (Thread CPU & Process CPU), Wall-clock, I/O wait, serta delta memori RAM
     * sebelum dan sesudah suatu operasi untuk profil performa Tahap 6.
     */
    suspend fun <T> profileSuspendOperation(
        context: Context?,
        operationName: String,
        componentName: String = "Stage6Profiler",
        itemsCountExtractor: ((T) -> Int)? = null,
        block: suspend () -> T
    ): Pair<T, CpuAndMemoryProfileRecord> {
        val beforeMem = captureMemorySnapshot("${operationName}_BEFORE")
        val startWallMillis = System.currentTimeMillis()
        val startElapsed = SystemClock.elapsedRealtime()
        val startThreadCpuNs = runCatching { android.os.Debug.threadCpuTimeNanos() }.getOrDefault(-1L)
        val startThreadCpuMs = runCatching { SystemClock.currentThreadTimeMillis() }.getOrDefault(0L)
        val startProcCpuMs = runCatching { android.os.Process.getElapsedCpuTime() }.getOrDefault(0L)
        var status = "SUCCESS"
        var itemsProcessed = 0
        try {
            val result = block()
            itemsProcessed = itemsCountExtractor?.invoke(result) ?: 0
            val finishWallMillis = System.currentTimeMillis()
            val wallDurationMs = (SystemClock.elapsedRealtime() - startElapsed).coerceAtLeast(0L)
            val threadCpuMs = if (startThreadCpuNs >= 0L) {
                val endNs = runCatching { android.os.Debug.threadCpuTimeNanos() }.getOrDefault(startThreadCpuNs)
                ((endNs - startThreadCpuNs) / 1_000_000L).coerceAtLeast(0L)
            } else {
                (runCatching { SystemClock.currentThreadTimeMillis() }.getOrDefault(startThreadCpuMs) - startThreadCpuMs).coerceAtLeast(0L)
            }
            val procCpuMs = (runCatching { android.os.Process.getElapsedCpuTime() }.getOrDefault(startProcCpuMs) - startProcCpuMs).coerceAtLeast(0L)
            val effectiveCpuMs = maxOf(threadCpuMs, procCpuMs).coerceAtMost(wallDurationMs.coerceAtLeast(threadCpuMs))
            val ioWaitMs = (wallDurationMs - effectiveCpuMs).coerceAtLeast(0L)
            val afterMem = captureMemorySnapshot("${operationName}_AFTER")
            val profile = CpuAndMemoryProfileRecord(
                operationName = operationName,
                componentName = componentName,
                startTimeMillis = startWallMillis,
                finishTimeMillis = finishWallMillis,
                wallDurationMs = wallDurationMs,
                threadCpuDurationMs = threadCpuMs,
                processCpuDurationMs = procCpuMs,
                ioWaitDurationMs = ioWaitMs,
                itemsProcessed = itemsProcessed,
                resultStatus = status,
                beforeMemory = beforeMem,
                afterMemory = afterMem
            )
            synchronized(eventsListLock) {
                recordedProfileRecords.add(0, profile)
                while (recordedProfileRecords.size > 40) {
                    recordedProfileRecords.removeAt(recordedProfileRecords.lastIndex)
                }
            }
            record(
                context = context,
                eventType = "PERFORMANCE",
                componentName = componentName,
                status = status,
                details = profile.toForensicLogLine()
            )
            return result to profile
        } catch (t: Throwable) {
            status = "FAILED:${t.javaClass.simpleName}"
            val finishWallMillis = System.currentTimeMillis()
            val wallDurationMs = (SystemClock.elapsedRealtime() - startElapsed).coerceAtLeast(0L)
            val threadCpuMs = (runCatching { SystemClock.currentThreadTimeMillis() }.getOrDefault(startThreadCpuMs) - startThreadCpuMs).coerceAtLeast(0L)
            val procCpuMs = (runCatching { android.os.Process.getElapsedCpuTime() }.getOrDefault(startProcCpuMs) - startProcCpuMs).coerceAtLeast(0L)
            val afterMem = captureMemorySnapshot("${operationName}_FAILED")
            val profile = CpuAndMemoryProfileRecord(
                operationName = operationName,
                componentName = componentName,
                startTimeMillis = startWallMillis,
                finishTimeMillis = finishWallMillis,
                wallDurationMs = wallDurationMs,
                threadCpuDurationMs = threadCpuMs,
                processCpuDurationMs = procCpuMs,
                ioWaitDurationMs = (wallDurationMs - threadCpuMs).coerceAtLeast(0L),
                itemsProcessed = itemsProcessed,
                resultStatus = status,
                beforeMemory = beforeMem,
                afterMemory = afterMem
            )
            synchronized(eventsListLock) {
                recordedProfileRecords.add(0, profile)
                while (recordedProfileRecords.size > 40) {
                    recordedProfileRecords.removeAt(recordedProfileRecords.lastIndex)
                }
            }
            record(
                context = context,
                eventType = "PERFORMANCE",
                componentName = componentName,
                status = status,
                details = profile.toForensicLogLine(),
                exceptionClass = t.javaClass.simpleName
            )
            throw t
        }
    }

    /**
     * Bagian C: Diagnosis Penyebab Aplikasi Mati (ApplicationExitInfo, Android 11+ / API 30+).
     * Memeriksa alasan berhentinya proses pada sesi sebelumnya tanpa menduplikasi entri yang sudah dicatat.
     */
    fun inspectAndRecordProcessExits(context: Context): List<ProcessExitDiagnosticRecord> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return emptyList()
        }
        return runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
                ?: return@runCatching emptyList()
            val exitInfos = am.getHistoricalProcessExitReasons(context.packageName, 0, 10)
            if (exitInfos.isEmpty()) {
                return@runCatching emptyList()
            }

            val prefs = context.getSharedPreferences("forensic_diag_prefs", Context.MODE_PRIVATE)
            val seenSet = prefs.getStringSet("seen_exit_keys", emptySet())?.toMutableSet() ?: mutableSetOf()
            val newlyRecorded = mutableListOf<ProcessExitDiagnosticRecord>()

            for (info in exitInfos) {
                val reasonName = mapExitReasonToName(info.reason)
                val subReason = extractExitSubReason(info)
                val safeDesc = maskSafUrisAndSecrets(info.description ?: "NONE")
                val rec = ProcessExitDiagnosticRecord(
                    pid = info.pid,
                    processName = info.processName ?: context.packageName,
                    reasonCode = info.reason,
                    reasonName = reasonName,
                    subReason = subReason,
                    status = info.status,
                    importance = info.importance,
                    pssKb = info.pss,
                    rssKb = info.rss,
                    timestampMillis = info.timestamp,
                    description = safeDesc
                )
                synchronized(eventsListLock) {
                    if (lastRecordedProcessExits.none { it.pid == rec.pid && it.timestampMillis == rec.timestampMillis && it.reasonCode == rec.reasonCode }) {
                        lastRecordedProcessExits.add(rec)
                        while (lastRecordedProcessExits.size > 25) {
                            lastRecordedProcessExits.removeAt(0)
                        }
                    }
                }
                val uniqueKey = "${rec.pid}_${rec.timestampMillis}_${rec.reasonCode}"
                if (uniqueKey !in seenSet) {
                    seenSet.add(uniqueKey)
                    newlyRecorded.add(rec)
                    val formatted = rec.toFormattedLogLine()
                    record(
                        context = context,
                        eventType = "PROCESS_EXIT",
                        componentName = "ProcessExitMonitor",
                        status = reasonName,
                        details = formatted
                    )
                    val isGenuineKill = isGenuineKillExitRecord(rec)
                    if (isGenuineKill) {
                        val ageMs = System.currentTimeMillis() - rec.timestampMillis
                        if (ageMs in 0L..(12 * 60 * 60_000L) && rec.timestampMillis > lastDetectedAbnormalProcessKillAtMs) {
                            lastDetectedAbnormalProcessKillAtMs = rec.timestampMillis
                        }
                        if (rec.reasonName != "REASON_USER_STOPPED") {
                            logToActivityLoggerAsync(
                                context = context,
                                level = "WARN",
                                category = com.example.logging.ActivityLogger.CATEGORY_PROCESS_EXIT,
                                title = "[PROCESS_EXIT] ${rec.reasonName} (PID ${rec.pid})",
                                message = formatted
                            )
                        }
                    }
                }
            }
            while (seenSet.size > 100) {
                val first = seenSet.firstOrNull() ?: break
                seenSet.remove(first)
            }
            prefs.edit().putStringSet("seen_exit_keys", seenSet).apply()
            newlyRecorded
        }.getOrElse { err ->
            record(
                context = context,
                eventType = "PROCESS_EXIT",
                componentName = "ProcessExitMonitor",
                status = "ERROR",
                details = "[PROCESS_EXIT] Gagal membaca ApplicationExitInfo: ${err.javaClass.simpleName}: ${err.message}",
                exceptionClass = err.javaClass.simpleName
            )
            emptyList()
        }
    }

    fun isGenuineKillExitRecord(rec: ProcessExitDiagnosticRecord): Boolean {
        return rec.reasonName in setOf(
            "REASON_ANR",
            "REASON_LOW_MEMORY",
            "REASON_CRASH",
            "REASON_CRASH_NATIVE",
            "REASON_EXCESSIVE_RESOURCE_USAGE",
            "REASON_SIGNALED",
            "REASON_INITIALIZATION_FAILURE",
            "REASON_USER_STOPPED"
        )
    }

    private fun mapExitReasonToName(reason: Int): String = when (reason) {
        1 -> "REASON_EXIT_SELF"
        2 -> "REASON_SIGNALED"
        3 -> "REASON_LOW_MEMORY"
        4 -> "REASON_CRASH"
        5 -> "REASON_CRASH_NATIVE"
        6 -> "REASON_ANR"
        7 -> "REASON_INITIALIZATION_FAILURE"
        8 -> "REASON_PERMISSION_CHANGE"
        9 -> "REASON_EXCESSIVE_RESOURCE_USAGE"
        10 -> "REASON_USER_REQUESTED"
        11 -> "REASON_USER_STOPPED"
        12 -> "REASON_DEPENDENCY_DIED"
        13 -> "REASON_OTHER"
        14 -> "REASON_FREEZER"
        15 -> "REASON_PACKAGE_STATE_CHANGE"
        16 -> "REASON_PACKAGE_UPDATED"
        else -> "REASON_UNKNOWN"
    }

    private fun extractExitSubReason(info: Any): String {
        return runCatching {
            val method = info.javaClass.getMethod("getSubReason")
            val subCode = method.invoke(info) as? Int
            if (subCode != null) "SUBREASON_$subCode" else "NOT_AVAILABLE"
        }.getOrElse {
            val rawStr = runCatching { info.toString() }.getOrDefault("")
            val match = EXIT_SUBREASON_REGEX.find(rawStr)
            match?.groupValues?.getOrNull(1) ?: "NOT_AVAILABLE"
        }
    }

    /**
     * Bagian D & Tahap 5 (Bagian Q): Diagnosis Siklus Hidup Foreground Service ([SERVICE_LIFECYCLE]).
     */
    fun maskFileOrTransferId(rawId: String?): String {
        if (rawId.isNullOrBlank() || rawId == "NONE") return "NONE"
        val cleaned = maskSafUrisAndSecrets(rawId)
        if (cleaned.length <= 16 && !cleaned.contains('/') && !cleaned.contains(':')) {
            return cleaned
        }
        val hashSuffix = runCatching {
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(rawId.toByteArray(Charsets.UTF_8))
            com.example.backup.IntegrityChecker.bytesToHex(digest, 4)
        }.getOrDefault("masked")
        return "fid_$hashSuffix"
    }

    fun recordServiceLifecycle(
        context: Context?,
        event: String,
        startId: Int = -1,
        trigger: String = "UNKNOWN",
        serviceStatus: String = "ACTIVE",
        stopReason: String = "NONE",
        exceptionClass: String? = null,
        transferId: String = "NONE",
        maskedFileId: String = "NONE",
        activeJobsCount: Int = 0,
        pendingJobsCount: Int = 0,
        dbStatus: String = "IDLE",
        serviceDurationMs: Long = 0L
    ) {
        val now = System.currentTimeMillis()
        val pid = currentPid
        val safeTrigger = maskSafUrisAndSecrets(trigger).ifBlank { "UNKNOWN" }
        val safeStopReason = maskSafUrisAndSecrets(stopReason).ifBlank { "NONE" }
        val safeTransferId = maskFileOrTransferId(transferId)
        val safeMaskedFileId = maskFileOrTransferId(if (maskedFileId == "NONE") transferId else maskedFileId)
        val safeDbStatus = maskSafUrisAndSecrets(dbStatus).ifBlank { "IDLE" }

        when (event) {
            "SERVICE_REQUESTED", "SERVICE_START_REQUESTED" -> serviceRequestedCount.incrementAndGet()
            "SERVICE_CREATED", "SERVICE_CREATE" -> serviceCreatedCount.incrementAndGet()
            "SERVICE_FOREGROUND", "SERVICE_FOREGROUND_ENTER" -> serviceForegroundCount.incrementAndGet()
            "SERVICE_TRANSFER_STARTED" -> serviceTransferStartedCount.incrementAndGet()
            "SERVICE_TRANSFER_FINISHED" -> serviceTransferFinishedCount.incrementAndGet()
            "SERVICE_IDLE" -> serviceIdleCount.incrementAndGet()
            "SERVICE_STOP_REQUESTED" -> serviceStopRequestedCount.incrementAndGet()
            "SERVICE_STOPPED", "SERVICE_DESTROY" -> serviceStoppedCount.incrementAndGet()
            "SERVICE_RESTARTED" -> serviceRestartedCount.incrementAndGet()
            "SERVICE_RECOVERY_STARTED" -> serviceRecoveryStartedCount.incrementAndGet()
            "SERVICE_RECOVERY_FINISHED" -> serviceRecoveryFinishedCount.incrementAndGet()
            "SERVICE_START_FAILED" -> serviceStartFailedCount.incrementAndGet()
            "SERVICE_TIMEOUT" -> serviceTimeoutCount.incrementAndGet()
            "SERVICE_INTERRUPTED" -> serviceInterruptedCount.incrementAndGet()
        }

        val recordEntry = ServiceLifecycleDiagnosticRecord(
            eventType = event,
            timestampMillis = now,
            processSessionId = processSessionId,
            pid = pid,
            startId = startId,
            triggerSource = safeTrigger,
            transferId = safeTransferId,
            maskedFileId = safeMaskedFileId,
            activeJobsCount = activeJobsCount.coerceAtLeast(0),
            pendingJobsCount = pendingJobsCount.coerceAtLeast(0),
            dbStatus = safeDbStatus,
            serviceDurationMs = serviceDurationMs.coerceAtLeast(0L),
            stopReason = safeStopReason,
            errorClass = exceptionClass,
            serviceStatus = serviceStatus
        )
        synchronized(eventsListLock) {
            recordedServiceLifecycleEvents.add(0, recordEntry)
            while (recordedServiceLifecycleEvents.size > 60) {
                recordedServiceLifecycleEvents.removeAt(recordedServiceLifecycleEvents.lastIndex)
            }
        }

        val line = recordEntry.toForensicLogLine()
        record(
            context = context,
            eventType = event,
            componentName = "BackupForegroundService",
            status = serviceStatus,
            details = line,
            exceptionClass = exceptionClass
        )
        if (event in setOf("SERVICE_START_FAILED", "SERVICE_TIMEOUT", "SERVICE_INTERRUPTED")) {
            logToActivityLoggerAsync(
                context = context,
                level = "WARN",
                category = com.example.logging.ActivityLogger.CATEGORY_SERVICE_LIFECYCLE,
                title = "[SERVICE_LIFECYCLE] $event",
                message = line
            )
        }
    }

    /**
     * Bagian E & F: Diagnosis Pemindaian Lengkap & Deteksi Pemindaian Tumpang Tindih (Overlapping Scans).
     */
    fun recordScanRequested(
        context: Context?,
        triggerSource: String,
        scanType: String,
        parentScanId: Long? = null,
        details: String = ""
    ) {
        val now = System.currentTimeMillis()
        val safeDetails = maskSafUrisAndSecrets(details)
        val line = "[SCAN_REQUESTED] source=$triggerSource | type=$scanType | parent_scan_id=${parentScanId ?: "none"} | " +
            "active_scans=${activeScansMap.size} | details=$safeDetails | ts=$now"
        record(
            context = context,
            eventType = "SCAN_REQUESTED",
            componentName = "MediaDetectionAndScanner",
            status = "REQUESTED",
            details = line
        )
    }

    fun beginScanSession(
        context: Context?,
        triggerSource: String,
        scanType: String,
        parentScanId: Long? = null,
        targetSummary: String = ""
    ): Long {
        val scanId = scanIdGenerator.incrementAndGet()
        val now = System.currentTimeMillis()
        val elapsedNow = SystemClock.elapsedRealtime()
        val safeTarget = maskSafUrisAndSecrets(targetSummary)
        val session = ActiveScanSession(
            scanId = scanId,
            parentScanId = parentScanId,
            type = scanType,
            source = triggerSource,
            startTimeMillis = now,
            startElapsedRealtime = elapsedNow,
            targetSummary = safeTarget
        )
        activeScansMap[scanId] = session
        val currentActive = activeScanCounter.incrementAndGet()
        val maxActive = maxConcurrentScansObserved.updateAndGet { prev -> maxOf(prev, currentActive) }
        val activeSnapshot = activeScansMap.values.sortedBy { it.scanId }
        val activeCountAtStart = activeSnapshot.size
        val isOverlap = activeCountAtStart > 1
        if (isOverlap) {
            overlapEventsDetected.incrementAndGet()
        }

        val startLine = "[SCAN_START] scan_id=$scanId | parent_scan_id=${parentScanId ?: "none"} | " +
            "source=$triggerSource | type=$scanType | start_time=$now | active_scans=$activeCountAtStart | " +
            "overlap=$isOverlap | target=${safeTarget.ifBlank { "default" }}"
        record(
            context = context,
            eventType = "SCAN_START",
            componentName = "MediaDetectionAndScanner",
            status = "STARTED",
            details = startLine
        )

        if (isOverlap) {
            val concurrencyLine = "[SCAN_CONCURRENCY] scan_id=$scanId | overlap=true | " +
                "active_count_at_start=$activeCountAtStart | max_active_scans=$maxActive | " +
                "active_scan_ids=${activeSnapshot.map { it.scanId }} | " +
                "active_scan_types=${activeSnapshot.map { it.type }} | " +
                "active_sources=${activeSnapshot.map { it.source }}"
            record(
                context = context,
                eventType = "SCAN_CONCURRENCY",
                componentName = "ScanConcurrencyMonitor",
                status = "OVERLAP_DETECTED",
                details = concurrencyLine
            )
            logToActivityLoggerAsync(
                context = context,
                level = "WARN",
                category = com.example.logging.ActivityLogger.CATEGORY_SCAN_CONCURRENCY,
                title = "[SCAN_CONCURRENCY] Overlap Detected ($activeCountAtStart aktif)",
                message = concurrencyLine
            )
        }
        return scanId
    }

    fun endScanSession(
        context: Context?,
        scanId: Long,
        status: String,
        errorReason: String? = null,
        entriesExamined: Int = 0,
        filesFound: Int = 0,
        newCandidates: Int = 0,
        skippedKnown: Int = 0,
        foldersTraversed: Int = 0,
        maxSafDepth: Int = 0
    ) {
        val removed = activeScansMap.remove(scanId)
        val remainingActive = activeScanCounter.updateAndGet { cur -> (cur - 1).coerceAtLeast(0) }
        val finishTime = System.currentTimeMillis()
        val durationMs = if (removed != null) {
            (SystemClock.elapsedRealtime() - removed.startElapsedRealtime).coerceAtLeast(0L)
        } else {
            0L
        }
        lastScanDurationMs = durationMs
        lastScanTimestamp = finishTime

        val upperStatus = status.uppercase()
        val eventTag = when {
            upperStatus.contains("CANCEL") -> "SCAN_CANCELLED"
            upperStatus.contains("FAIL") || errorReason != null -> "SCAN_FAILED"
            else -> "SCAN_FINISH"
        }
        val safeErr = maskSafUrisAndSecrets(errorReason ?: "none")
        val parentIdStr = removed?.parentScanId?.toString() ?: "none"
        val sourceStr = removed?.source ?: "UNKNOWN"
        val typeStr = removed?.type ?: "UNKNOWN"
        val startTimeMillis = removed?.startTimeMillis ?: finishTime
        val finishLine = "[$eventTag] scan_id=$scanId | parent_scan_id=$parentIdStr | " +
            "source=$sourceStr | type=$typeStr | start_time=$startTimeMillis | " +
            "finish_time=$finishTime | duration_ms=$durationMs | status=$upperStatus | " +
            "entries_examined=$entriesExamined | files_found=$filesFound | new_candidates=$newCandidates | " +
            "skipped_known=$skippedKnown | folders_traversed=$foldersTraversed | max_saf_depth=$maxSafDepth | " +
            "active_scans_remaining=$remainingActive | error=$safeErr"

        record(
            context = context,
            eventType = eventTag,
            componentName = "MediaDetectionAndScanner",
            status = upperStatus,
            details = finishLine,
            exceptionClass = if (eventTag == "SCAN_FAILED") errorReason?.take(64) else null
        )
        if (eventTag == "SCAN_FAILED") {
            logToActivityLoggerAsync(
                context = context,
                level = "WARN",
                category = com.example.logging.ActivityLogger.CATEGORY_BACKGROUND_SCAN,
                title = "[$eventTag] #$scanId $typeStr (${durationMs}ms)",
                message = finishLine
            )
        }
    }

    /**
     * Bagian G: Diagnosis ANR & Operasi Lambat ([PERFORMANCE], [ANR_DIAGNOSTICS]) dengan android.os.Trace.
     */
    inline fun <T> traceSyncOperation(
        context: Context?,
        operationName: String,
        componentName: String = "SystemDiagnosticTracker",
        warnThresholdMs: Long = 500L,
        block: () -> T
    ): T {
        val traceLabel = "$componentName.$operationName".take(120)
        val isMainThread = runCatching {
            android.os.Looper.getMainLooper()?.thread === Thread.currentThread()
        }.getOrDefault(false)
        val startElapsed = SystemClock.elapsedRealtime()
        runCatching { android.os.Trace.beginSection(traceLabel) }
        return try {
            block()
        } finally {
            runCatching { android.os.Trace.endSection() }
            val elapsedMs = (SystemClock.elapsedRealtime() - startElapsed).coerceAtLeast(0L)
            recordOperationDuration(
                context = context,
                componentName = componentName,
                operationName = operationName,
                elapsedMs = elapsedMs,
                isMainThread = isMainThread,
                slowThresholdMs = warnThresholdMs
            )
        }
    }

    suspend inline fun <T> traceSuspendOperation(
        context: Context?,
        operationName: String,
        componentName: String = "SystemDiagnosticTracker",
        warnThresholdMs: Long = 1_000L,
        block: suspend () -> T
    ): T {
        val traceLabel = "$componentName.$operationName".take(120)
        val isMainThread = runCatching {
            android.os.Looper.getMainLooper()?.thread === Thread.currentThread()
        }.getOrDefault(false)
        val startElapsed = SystemClock.elapsedRealtime()
        runCatching { android.os.Trace.beginSection(traceLabel) }
        return try {
            block()
        } finally {
            runCatching { android.os.Trace.endSection() }
            val elapsedMs = (SystemClock.elapsedRealtime() - startElapsed).coerceAtLeast(0L)
            recordOperationDuration(
                context = context,
                componentName = componentName,
                operationName = operationName,
                elapsedMs = elapsedMs,
                isMainThread = isMainThread,
                slowThresholdMs = warnThresholdMs
            )
        }
    }

    fun recordOperationDuration(
        context: Context?,
        componentName: String,
        operationName: String,
        elapsedMs: Long,
        isMainThread: Boolean,
        slowThresholdMs: Long = 500L
    ) {
        val isMainThreadViolation = isMainThread && elapsedMs >= 150L
        val isSlowOp = elapsedMs >= slowThresholdMs
        if (!isMainThreadViolation && !isSlowOp) {
            return
        }
        val perfLine = "[PERFORMANCE] component=$componentName | op=${maskSafUrisAndSecrets(operationName)} | " +
            "duration_ms=$elapsedMs | main_thread=$isMainThread | threshold_ms=$slowThresholdMs | " +
            "process_session=$processSessionId | pid=$currentPid"
        record(
            context = context,
            eventType = "PERFORMANCE",
            componentName = componentName,
            status = "SLOW_OP",
            details = perfLine
        )
        recordAnrAuditStatus(
            context = context,
            componentName = componentName,
            operation = operationName,
            elapsedMs = elapsedMs,
            isWarning = isMainThreadViolation || elapsedMs >= 2_500L
        )
        if (isMainThreadViolation) {
            logToActivityLoggerAsync(
                context = context,
                level = "WARN",
                category = com.example.logging.ActivityLogger.CATEGORY_ANR_DIAGNOSTICS,
                title = "[ANR_DIAGNOSTICS] Main Thread Lambat (${elapsedMs}ms)",
                message = perfLine
            )
        }
    }

    fun recordActiveConcurrency(
        @Suppress("UNUSED_PARAMETER") context: Context?,
        activeWorkers: Int,
        activeCoroutines: Int,
        @Suppress("UNUSED_PARAMETER") componentName: String = "ConcurrencyMonitor"
    ) {
        activeWorkersCount = activeWorkers.coerceAtLeast(0)
        activeCoroutinesCount = activeCoroutines.coerceAtLeast(0)
    }

    fun recordAnrAuditStatus(
        context: Context?,
        componentName: String,
        operation: String,
        elapsedMs: Long,
        isWarning: Boolean = false
    ) {
        if (!isWarning) {
            return
        }
        anrWarningsCount++
        val safeOp = maskSafUrisAndSecrets(operation)
        val line = "[ANR_DIAGNOSTICS] component=$componentName | op=$safeOp | elapsedMs=${elapsedMs}ms | mainThreadSafe=false | pid=$currentPid | process_session=$processSessionId"
        record(
            context = context,
            eventType = "ANR_RELATED_WARNING",
            componentName = componentName,
            status = "WARN",
            details = line
        )
    }

    private fun logToActivityLoggerAsync(
        context: Context?,
        level: String,
        category: String,
        title: String,
        message: String
    ) {
        val ctx = context?.applicationContext ?: return
        diagnosticScope.launch {
            runCatching {
                ServiceLocator.getInstance(ctx).logger.log(
                    level = level,
                    category = category,
                    title = title,
                    message = message
                )
            }
        }
    }

    fun recordSchedulerEvent(
        context: Context?,
        eventType: String,
        uniqueWorkName: String,
        workId: String = "N/A",
        schedulerType: String = "WORK_MANAGER",
        triggerSource: String = "SYSTEM",
        workState: String = "ENQUEUED",
        existingWorkPolicy: String = if (eventType == "SCHEDULER_UPDATED") "UPDATE" else "KEEP",
        runAttemptCount: Int = 0,
        durationMs: Long = 0L,
        resultStatus: String = eventType.removePrefix("SCHEDULER_"),
        errorClass: String? = null,
        errorReason: String? = null,
        constraintsSummary: String = "NONE",
        extraDetails: String = ""
    ) {
        when (eventType) {
            "SCHEDULER_REGISTERED" -> schedulerRegisteredCount.incrementAndGet()
            "SCHEDULER_UPDATED" -> schedulerUpdatedCount.incrementAndGet()
            "SCHEDULER_TRIGGERED" -> schedulerTriggeredCount.incrementAndGet()
            "SCHEDULER_STARTED" -> schedulerStartedCount.incrementAndGet()
            "SCHEDULER_FINISHED" -> schedulerFinishedCount.incrementAndGet()
            "SCHEDULER_FAILED" -> schedulerFailedCount.incrementAndGet()
            "SCHEDULER_CANCELLED" -> schedulerCancelledCount.incrementAndGet()
            "SCHEDULER_RECOVERED" -> schedulerRecoveredCount.incrementAndGet()
            "SCHEDULER_DUPLICATE_PREVENTED" -> {
                schedulerDuplicatePreventedCount.incrementAndGet()
                duplicateScanTriggersSuppressed++
            }
        }
        val safeErr = errorReason?.let { maskSafUrisAndSecrets(it) } ?: "NONE"
        val recordEntry = SchedulerDiagnosticRecord(
            eventType = eventType,
            uniqueWorkName = uniqueWorkName,
            workId = workId,
            schedulerType = schedulerType,
            triggerSource = triggerSource,
            workState = workState,
            existingWorkPolicy = existingWorkPolicy,
            runAttemptCount = runAttemptCount,
            durationMs = durationMs,
            resultStatus = resultStatus,
            errorClass = errorClass,
            errorReason = safeErr,
            constraintsSummary = constraintsSummary,
            timestampMillis = System.currentTimeMillis()
        )
        synchronized(eventsListLock) {
            recordedSchedulerEvents.add(0, recordEntry)
            while (recordedSchedulerEvents.size > 60) {
                recordedSchedulerEvents.removeAt(recordedSchedulerEvents.lastIndex)
            }
        }
        val fullDetails = if (extraDetails.isNotBlank()) {
            "${recordEntry.toForensicLogLine()} | extra=${maskSafUrisAndSecrets(extraDetails)}"
        } else {
            recordEntry.toForensicLogLine()
        }
        record(
            context = context,
            eventType = eventType,
            componentName = "$schedulerType:$uniqueWorkName",
            status = resultStatus,
            details = fullDetails,
            exceptionClass = errorClass
        )
    }

    fun clearTransientUploadFailure(itemDisplayName: String? = null) {
        val current = lastFailureReason ?: return
        if (!current.startsWith("AUTO_UPLOAD_FAILED")) return
        val shouldClear = itemDisplayName.isNullOrBlank() ||
            current.contains(itemDisplayName, ignoreCase = true) ||
            current.contains("connection closed", ignoreCase = true) ||
            current.contains("Gangguan jaringan", ignoreCase = true) ||
            current.contains("Auto upload tertunda", ignoreCase = true)
        if (shouldClear) {
            lastFailureReason = null
        }
    }

    fun record(
        context: Context?,
        eventType: String,
        componentName: String,
        status: String,
        details: String,
        exceptionClass: String? = null
    ) {
        val now = System.currentTimeMillis()
        when (eventType) {
            "OBSERVER_EVENT_RECEIVED" -> lastObserverEventTimestamp = now
            "RECONCILIATION_STARTED", "RECONCILIATION_COMPLETED", "SAF_SCAN_STARTED", "SAF_SCAN_COMPLETED", "SCAN_STARTED", "SCAN_COMPLETED", "SCAN_START", "SCAN_FINISH" -> {
                lastReconciliationTimestamp = now
                lastScanTimestamp = now
            }
            "SCAN_DUPLICATE_TRIGGER" -> duplicateScanTriggersSuppressed++
            "FILE_DISCOVERED" -> {
                lastScanTimestamp = now
                totalFilesDiscovered++
            }
            "FILE_SKIPPED" -> totalFilesSkipped++
            "FILE_ENQUEUED" -> totalFilesEnqueued++
            "WORK_SCHEDULED", "SCHEDULER_REGISTERED", "SCHEDULER_UPDATED" -> schedulingFailed = false
        }

        val isNoisyEventType = eventType in noisyEventsExcludedFromTelegramLog
        val safeDetails = maskSafUrisAndSecrets(details)

        if (eventType == "SERVICE_START_FAILED" ||
            eventType == "WORK_FAILED" ||
            eventType == "SCHEDULER_FAILED" ||
            eventType == "SAF_PERMISSION_ERROR" ||
            eventType == "AUTO_UPLOAD_FAILED"
        ) {
            lastFailureReason = "$eventType di $componentName: $safeDetails"
            if ((eventType == "WORK_FAILED" || eventType == "SCHEDULER_FAILED") &&
                !Build.FINGERPRINT.equals("robolectric", ignoreCase = true) &&
                status != "RETRY" &&
                status != "ENQUEUED_RETRY" &&
                status != "RECOVERED"
            ) {
                schedulingFailed = true
            }
        } else if (eventType == "AUTO_UPLOAD_COMPLETED") {
            clearTransientUploadFailure()
        }

        val isLifecycleOrScanSessionEvent = eventType in setOf(
            "SCAN_COORDINATOR",
            "SCAN_REQUESTED",
            "SCAN_MERGED",
            "SCAN_QUEUED",
            "SCAN_STARTED",
            "SCAN_START",
            "SCAN_FINISH",
            "SCAN_FINISHED",
            "SCAN_FAILED",
            "SCAN_CANCELLED",
            "SCAN_RECURSIVE_PREVENTED",
            "SCAN_CONCURRENCY",
            "SCHEDULER_REGISTERED",
            "SCHEDULER_UPDATED",
            "SCHEDULER_TRIGGERED",
            "SCHEDULER_STARTED",
            "SCHEDULER_FINISHED",
            "SCHEDULER_FAILED",
            "SCHEDULER_CANCELLED",
            "SCHEDULER_RECOVERED",
            "SCHEDULER_DUPLICATE_PREVENTED",
            "PROCESS_EXIT",
            "SERVICE_REQUESTED",
            "SERVICE_CREATED",
            "SERVICE_CREATE",
            "SERVICE_START_COMMAND",
            "SERVICE_FOREGROUND",
            "SERVICE_FOREGROUND_ENTER",
            "SERVICE_TRANSFER_STARTED",
            "SERVICE_TRANSFER_FINISHED",
            "SERVICE_IDLE",
            "SERVICE_TASK_REMOVED",
            "SERVICE_STOP_REQUESTED",
            "SERVICE_STOPPED",
            "SERVICE_DESTROY",
            "SERVICE_RESTARTED",
            "SERVICE_RECOVERY_STARTED",
            "SERVICE_RECOVERY_FINISHED",
            "SERVICE_START_FAILED",
            "SERVICE_TIMEOUT",
            "SERVICE_INTERRUPTED"
        )
        val sigKey = "$eventType|$componentName|$status|$safeDetails"
        val prevTime = recentDiagnosticSignatures[sigKey]
        val cooldownWindowMs = when {
            isLifecycleOrScanSessionEvent -> 0L
            isNoisyEventType -> 5_000L
            else -> 10_000L
        }
        val isDuplicateBurst = prevTime != null && cooldownWindowMs > 0L && (now - prevTime) in 0L until cooldownWindowMs
        if (!isDuplicateBurst) {
            recentDiagnosticSignatures[sigKey] = now
        }
        if (recentDiagnosticSignatures.size > 512) {
            recentDiagnosticSignatures.entries.removeIf { (now - it.value) > 60_000L }
        }

        val entity = com.example.data.db.SystemDiagnosticEntity(
            eventType = eventType,
            componentName = componentName,
            status = status,
            details = safeDetails,
            exceptionClass = exceptionClass,
            timestampMillis = now
        )
        if (!isDuplicateBurst || !seenRecordedEventTypes.contains(eventType)) {
            synchronized(eventsListLock) {
                if (eventType in highFrequencyBoundedEventTypes) {
                    var existingSameTypeCount = 0
                    var lastIdx = -1
                    for (i in 0 until recordedEvents.size) {
                        if (recordedEvents[i].eventType == eventType) {
                            existingSameTypeCount++
                            lastIdx = i
                        }
                    }
                    if (existingSameTypeCount >= 8 && lastIdx >= 0) {
                        recordedEvents.removeAt(lastIdx)
                    }
                }
                seenRecordedEventTypes.add(eventType)
                recordedEvents.add(0, entity)
                while (recordedEvents.size > 100) {
                    recordedEvents.removeAt(recordedEvents.lastIndex)
                }
            }
        }
        if (context != null && !isDuplicateBurst && shouldPersistDiagnosticToDatabase(eventType, status, safeDetails, exceptionClass, now)) {
            val generationAtRecord = clearGeneration.get()
            diagnosticScope.launch {
                try {
                    if (clearGeneration.get() != generationAtRecord) return@launch
                    val locator = ServiceLocator.getInstance(context)
                    locator.dao.insertDiagnostic(entity)
                    if (diagnosticInsertCounter.incrementAndGet() % 20 == 0) {
                        runCatching { locator.dao.pruneOldDiagnostics() }
                    }

                    if (isNoisyEventType) {
                        return@launch
                    }

                    val isFailureOrError = status.contains("FAIL", ignoreCase = true) ||
                        status.contains("ERROR", ignoreCase = true) ||
                        eventType.contains("FAIL", ignoreCase = true) ||
                        eventType.contains("ERROR", ignoreCase = true) ||
                        exceptionClass != null
                    if (!isFailureOrError) {
                        return@launch
                    }

                    val logLevel = "ERROR"
                    val logCategory = when {
                        eventType.contains("SERVICE", ignoreCase = true) || eventType.contains("STANDBY", ignoreCase = true) || eventType.contains("HEARTBEAT", ignoreCase = true) -> "STANDBY"
                        eventType.contains("RECOVERY", ignoreCase = true) || eventType.contains("RESTART", ignoreCase = true) || eventType.contains("BOOT", ignoreCase = true) -> "RECOVERY"
                        eventType.contains("OBSERVER", ignoreCase = true) -> "OBSERVER"
                        eventType.contains("WORK", ignoreCase = true) || eventType.contains("SCHEDULE", ignoreCase = true) -> "SCHEDULER"
                        eventType.contains("FILE", ignoreCase = true) || eventType.contains("SAF", ignoreCase = true) || eventType.contains("SCAN", ignoreCase = true) -> "SCANNER"
                        eventType.contains("UPLOAD", ignoreCase = true) -> "BACKUP"
                        else -> "SYSTEM"
                    }
                    val fullMessage = if (!exceptionClass.isNullOrBlank()) {
                        "$safeDetails (Ex: $exceptionClass)"
                    } else {
                        safeDetails
                    }
                    locator.logger.log(
                        level = logLevel,
                        category = logCategory,
                        title = "$eventType • $componentName",
                        message = fullMessage
                    )
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun shouldPersistDiagnosticToDatabase(
        eventType: String,
        status: String,
        details: String,
        exceptionClass: String?,
        nowMillis: Long
    ): Boolean {
        val upperEvent = eventType.uppercase()
        val upperStatus = status.uppercase()

        val isFailureOrAlert = exceptionClass != null ||
            upperEvent in setOf(
                "SERVICE_START_FAILED",
                "SERVICE_TIMEOUT",
                "SERVICE_INTERRUPTED",
                "WORK_FAILED",
                "SCHEDULER_FAILED",
                "SAF_PERMISSION_ERROR",
                "SCAN_FAILED",
                "AUTO_UPLOAD_FAILED",
                "MEDIASTORE_VERSION_RESET",
                "ANR_RELATED_WARNING"
            ) ||
            upperStatus.contains("FAIL") ||
            upperStatus.contains("ERROR") ||
            upperStatus.contains("DENIED") ||
            upperStatus.contains("TIMEOUT") ||
            upperStatus.contains("INTERRUPTED") ||
            upperStatus.contains("OVERLAP_DETECTED") ||
            upperStatus == "SLOW_OP" ||
            upperStatus == "WARN"

        val isImportantMemoryPressure = upperEvent == "MEMORY_USAGE" &&
            (upperStatus.startsWith("TRIM_MEMORY") || upperStatus.contains("LOW_MEMORY"))

        val isAbnormalProcessExit = upperEvent == "PROCESS_EXIT" &&
            upperStatus !in setOf("EMPTY", "NOT_SUPPORTED", "REASON_EXIT_SELF", "REASON_USER_REQUESTED", "REASON_USER_STOPPED")

        val isMeaningfulScanWithFiles = upperEvent in setOf("SCAN_FINISH", "SCAN_COMPLETED") &&
            (
                (details.contains("new_candidates=") && !details.contains("new_candidates=0")) ||
                    (details.contains("enqueued=") && !details.contains("enqueued=0"))
                )

        val shouldPersist = isFailureOrAlert || isImportantMemoryPressure || isAbnormalProcessExit || isMeaningfulScanWithFiles
        if (!shouldPersist) {
            return false
        }

        val dbCooldownMs = when {
            isAbnormalProcessExit -> 5_000L
            isMeaningfulScanWithFiles -> 120_000L
            else -> 60_000L
        }
        val dbKey = "$upperEvent|$upperStatus"
        val prevDbWrite = persistedDiagnosticCooldowns[dbKey]
        if (prevDbWrite != null && (nowMillis - prevDbWrite) in 0L until dbCooldownMs) {
            return false
        }
        persistedDiagnosticCooldowns[dbKey] = nowMillis
        if (persistedDiagnosticCooldowns.size > 128) {
            persistedDiagnosticCooldowns.entries.removeIf { (nowMillis - it.value) > 300_000L }
        }
        return true
    }

    /**
     * Bagian I: Menghasilkan laporan teks lengkap seluruh sistem diagnosis Tahap 1, 2, 3 & 4 untuk inspeksi/ekspor.
     */
    fun buildForensicDiagnosticReport(
        context: Context?,
        persistedDiagnostics: List<com.example.data.db.SystemDiagnosticEntity> = emptyList()
    ): String {
        val sb = StringBuilder(8192)
        val dateFormat = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US)
        val now = System.currentTimeMillis()
        val liveMem = captureMemorySnapshot("DIAGNOSTIC_REPORT_EXPORT", includeDetailedPss = true)
        val coordinator = runCatching {
            if (context != null) {
                val loc = ServiceLocator.getInstance(context)
                if (loc.isMediaScannerInitialized) loc.scanCoordinator else null
            } else null
        }.getOrNull()

        sb.appendLine("========================================================")
        sb.appendLine("TELEGRAM AUTO BACKUP — STAGE 1 FORENSIC DIAGNOSTIC REPORT")
        sb.appendLine("========================================================")
        sb.appendLine("Generated At     : ${dateFormat.format(java.util.Date(now))} ($now)")
        sb.appendLine("Device           : ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, SDK ${Build.VERSION.SDK_INT})")
        sb.appendLine("Process Session  : $processSessionId")
        sb.appendLine("Current PID      : $currentPid")
        sb.appendLine("FGS Active       : ${BackupForegroundService.isServiceCurrentlyForeground} (Status=${BackupForegroundService.lastStartStatus})")
        sb.appendLine("Active Workers   : $activeWorkersCount | Active Coroutines: $activeCoroutinesCount")
        sb.appendLine("Active Scans Now : ${activeScanCounter.get()} | Max Concurrent Scans: ${maxConcurrentScansObserved.get()} | Overlaps Detected: ${overlapEventsDetected.get()}")
        val coord = coordinator
        sb.appendLine(
            "ScanCoordinator  : running=${coord?.isRunning() ?: false} | MaxActiveHeavyScans=${coord?.maxActiveHeavyScansObserved?.get() ?: 0} | " +
                "requested=${coord?.totalRequestsReceived?.get() ?: 0} | merged=${coord?.totalRequestsMerged?.get() ?: 0} | " +
                "queued=${coord?.totalRequestsQueued?.get() ?: 0} | executed=${coord?.totalBatchesExecuted?.get() ?: 0} | " +
                "failed=${coord?.totalScansFailed?.get() ?: 0} | cancelled=${coord?.totalScansCancelled?.get() ?: 0} | " +
                "recursivePrevented=${coord?.totalRecursivePrevented?.get() ?: 0}"
        )
        sb.appendLine(
            "SchedulerStage4  : registered=${schedulerRegisteredCount.get()} | updated=${schedulerUpdatedCount.get()} | " +
                "triggered=${schedulerTriggeredCount.get()} | started=${schedulerStartedCount.get()} | " +
                "finished=${schedulerFinishedCount.get()} | failed=${schedulerFailedCount.get()} | " +
                "cancelled=${schedulerCancelledCount.get()} | recovered=${schedulerRecoveredCount.get()} | " +
                "duplicatePrevented=${schedulerDuplicatePreventedCount.get()}"
        )
        sb.appendLine(
            "ServiceStage5    : state=${BackupForegroundService.currentLifecycleState} | requested=${serviceRequestedCount.get()} | " +
                "created=${serviceCreatedCount.get()} | foreground=${serviceForegroundCount.get()} | " +
                "transferStarted=${serviceTransferStartedCount.get()} | transferFinished=${serviceTransferFinishedCount.get()} | " +
                "idle=${serviceIdleCount.get()} | stopRequested=${serviceStopRequestedCount.get()} | " +
                "stopped=${serviceStoppedCount.get()} | restarted=${serviceRestartedCount.get()} | " +
                "recoveryStarted=${serviceRecoveryStartedCount.get()} | recoveryFinished=${serviceRecoveryFinishedCount.get()} | " +
                "startFailed=${serviceStartFailedCount.get()} | timeout=${serviceTimeoutCount.get()} | " +
                "interrupted=${serviceInterruptedCount.get()}"
        )
        sb.appendLine("Files Discovered : $totalFilesDiscovered | Enqueued: $totalFilesEnqueued | Skipped: $totalFilesSkipped")
        sb.appendLine("ANR Warnings     : $anrWarningsCount | Last Failure: ${lastFailureReason ?: "NONE"}")
        sb.appendLine()
        sb.appendLine("--- [1] LIVE MEMORY SNAPSHOT ---")
        sb.appendLine(liveMem.toForensicLogString("DiagnosticExporter"))
        sb.appendLine()
        sb.appendLine("--- [2] HISTORICAL PROCESS EXIT INFO (Android 11+ / API 30+) ---")
        if (lastRecordedProcessExits.isEmpty() && context != null) {
            runCatching { inspectAndRecordProcessExits(context) }
        }
        if (lastRecordedProcessExits.isEmpty()) {
            sb.appendLine("No historical ApplicationExitInfo records found (or below API 30).")
        } else {
            for (exit in lastRecordedProcessExits) {
                sb.appendLine("${dateFormat.format(java.util.Date(exit.timestampMillis))} | ${exit.toFormattedLogLine()}")
            }
        }
        sb.appendLine()
        sb.appendLine("--- [3] ACTIVE SCAN SESSIONS SNAPSHOT ---")
        val activeScans = getActiveScansSnapshot()
        if (activeScans.isEmpty()) {
            sb.appendLine("No active scans running at export time.")
        } else {
            for (s in activeScans) {
                sb.appendLine("scan_id=${s.scanId} | parent=${s.parentScanId ?: "none"} | type=${s.type} | source=${s.source} | start=${s.startTimeMillis}")
            }
        }
        sb.appendLine()
        sb.appendLine("--- [3.5] STAGE 4 SCHEDULER CONSOLIDATION DIAGNOSTICS ---")
        if (recordedSchedulerEvents.isEmpty()) {
            sb.appendLine("No Stage 4 scheduler events recorded in memory.")
        } else {
            for (schedEv in recordedSchedulerEvents.take(50)) {
                sb.appendLine(schedEv.toForensicLogLine())
            }
        }
        sb.appendLine()
        sb.appendLine("--- [3.6] STAGE 5 FOREGROUND SERVICE LIFECYCLE DIAGNOSTICS ---")
        if (recordedServiceLifecycleEvents.isEmpty()) {
            sb.appendLine("No Stage 5 service lifecycle events recorded in memory.")
        } else {
            for (svcEv in recordedServiceLifecycleEvents.take(50)) {
                sb.appendLine(svcEv.toForensicLogLine())
            }
        }
        sb.appendLine()
        sb.appendLine("--- [4] FORENSIC DIAGNOSTIC EVENTS (NEWEST FIRST) ---")
        val combined = (recordedEvents.toList() + persistedDiagnostics)
            .distinctBy { "${it.timestampMillis}|${it.eventType}|${it.componentName}|${it.details}" }
            .sortedByDescending { it.timestampMillis }
            .take(500)
        for (ev in combined) {
            val ts = dateFormat.format(java.util.Date(ev.timestampMillis))
            val exSuffix = if (!ev.exceptionClass.isNullOrBlank()) " [Ex=${ev.exceptionClass}]" else ""
            sb.appendLine("$ts | [${ev.eventType}] (${ev.status}) @${ev.componentName}: ${ev.details}$exSuffix")
        }
        return sb.toString()
    }

    fun clearAll() {
        clearGeneration.incrementAndGet()
        synchronized(eventsListLock) {
            recordedEvents.clear()
            seenRecordedEventTypes.clear()
            recordedSchedulerEvents.clear()
            recordedServiceLifecycleEvents.clear()
            recordedProfileRecords.clear()
            lastRecordedProcessExits.clear()
        }
        memoryTrimEventsCount.set(0)
        schedulerRegisteredCount.set(0)
        schedulerUpdatedCount.set(0)
        schedulerTriggeredCount.set(0)
        schedulerStartedCount.set(0)
        schedulerFinishedCount.set(0)
        schedulerFailedCount.set(0)
        schedulerCancelledCount.set(0)
        schedulerRecoveredCount.set(0)
        schedulerDuplicatePreventedCount.set(0)
        serviceRequestedCount.set(0)
        serviceCreatedCount.set(0)
        serviceForegroundCount.set(0)
        serviceTransferStartedCount.set(0)
        serviceTransferFinishedCount.set(0)
        serviceIdleCount.set(0)
        serviceStopRequestedCount.set(0)
        serviceStoppedCount.set(0)
        serviceRestartedCount.set(0)
        serviceRecoveryStartedCount.set(0)
        serviceRecoveryFinishedCount.set(0)
        serviceStartFailedCount.set(0)
        serviceTimeoutCount.set(0)
        serviceInterruptedCount.set(0)
        recentDiagnosticSignatures.clear()
        persistedDiagnosticCooldowns.clear()
        activeScansMap.clear()
        activeScanCounter.set(0)
        maxConcurrentScansObserved.set(0)
        overlapEventsDetected.set(0)
        lastObserverEventTimestamp = 0L
        lastScanTimestamp = 0L
        lastReconciliationTimestamp = 0L
        totalFilesDiscovered = 0
        totalFilesEnqueued = 0
        totalFilesSkipped = 0
        lastFailureReason = null
        schedulingFailed = false
        baselineJavaHeapBytes = 0L
        lastJavaHeapUsedBytes = 0L
        lastJavaHeapMaxBytes = 0L
        lastJavaHeapFreeBytes = 0L
        peakJavaHeapUsedBytes = 0L
        lastNativeHeapAllocatedBytes = 0L
        lastNativeHeapSizeBytes = 0L
        lastNativeHeapFreeBytes = 0L
        peakNativeHeapAllocatedBytes = 0L
        lastTotalPssKb = -1
        lastDalvikPssKb = -1
        lastNativePssKb = -1
        lastOtherPssKb = -1
        lastTotalPrivateDirtyKb = -1
        lastMemoryGrowthBytes = 0L
        lastScanDurationMs = 0L
        duplicateScanTriggersSuppressed = 0
        activeWorkersCount = 0
        activeCoroutinesCount = 0
        anrWarningsCount = 0
    }
}


/**
 * Tahap 5 — Foreground Service Lifecycle Optimization:
 * Foreground Service khusus untuk eksekusi transfer aktif (upload & download/restore) dengan tipe `dataSync`.
 *
 * Prinsip arsitektur Tahap 5:
 * 1. Pemisahan Tanggung Jawab: Pemindaian (MediaStore/SAF/Reconciliation) ditangani oleh ContentObserver +
 *    WorkManager + ScanCoordinator. Service ini HANYA menjalankan transfer aktif dari antrean Room.
 * 2. Tidak Hidup Permanen (No Ghost/Idle Service): Service hanya dimulai ketika ada pekerjaan transfer
 *    yang memenuhi syarat (eligible) dan segera berhenti (`STOP_FOREGROUND_REMOVE` + `stopSelfResult(latestStartId)`)
 *    ketika seluruh antrean selesai.
 * 3. Pencegahan Race Condition Start/Stop: Menggunakan `startStopLock`, `latestStartId`, dan pemeriksaan ulang
 *    antrean Room sebelum berhenti sehingga kedatangan file baru tepat saat service akan berhenti tetap diproses.
 * 4. Pemulihan Idempoten Setelah Process Death: Saat dimulai kembali (termasuk `START_STICKY` dengan `intent == null`),
 *    service memulihkan status Room (`UPLOADING`/`DOWNLOADING`/`PARTIAL`/`QUEUED`) tanpa mengunggah ulang chunk yang sudah sukses.
 * 5. Kepatuhan Android 12–16: Memanggil `startForeground` seketika di `onStartCommand`, menangani `onTimeout` Android 15/16
 *    dengan aman dan menyerahkan kelanjutan antrean ke WorkManager tanpa me-restart diri sendiri secara paksa.
 */
class BackupForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var progressObserverJob: Job? = null
    private var queueExecutionJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    suspend fun awaitQueueExecutionForTesting(timeoutMs: Long = 15_000L) {
        kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
            queueExecutionJob?.join()
        }
    }

    override fun onCreate() {
        super.onCreate()
        activeServiceInstance = this
        serviceCreatedAtElapsedMs = SystemClock.elapsedRealtime()
        ensureChannel(this)
        transitionLifecycleState(ServiceLifecycleState.STARTING)
        SystemDiagnosticTracker.recordServiceLifecycle(
            context = applicationContext,
            event = "SERVICE_CREATED",
            startId = 0,
            trigger = "Service.onCreate",
            serviceStatus = ServiceLifecycleState.STARTING.name,
            stopReason = "NONE"
        )
        SystemDiagnosticTracker.recordServiceLifecycle(
            context = applicationContext,
            event = "SERVICE_CREATE",
            startId = 0,
            trigger = "Service.onCreate",
            serviceStatus = "CREATED",
            stopReason = "NONE"
        )
        SystemDiagnosticTracker.recordMemorySnapshot(
            context = applicationContext,
            stage = "FGS_START",
            componentName = "BackupForegroundService"
        )
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        runCatching {
            SystemDiagnosticTracker.recordMemorySnapshot(
                context = applicationContext,
                stage = "FGS_ON_TRIM_MEMORY_$level",
                componentName = "BackupForegroundService"
            )
            ServiceLocator.getInstance(applicationContext).onTrimMemory(level)
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        runCatching {
            SystemDiagnosticTracker.recordMemorySnapshot(
                context = applicationContext,
                stage = "FGS_ON_LOW_MEMORY",
                componentName = "BackupForegroundService"
            )
            ServiceLocator.getInstance(applicationContext).onTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        activeServiceInstance = this
        val mainStartNs = System.nanoTime()
        val isProcessRestart = intent == null || intent.action == null
        val action = intent?.action ?: ACTION_START_QUEUE
        val triggerReason = intent?.getStringExtra(EXTRA_TRIGGER_REASON)
            ?: if (isProcessRestart) "START_STICKY_NULL_INTENT" else action

        synchronized(startStopLock) {
            if (startId > 0) {
                currentStartId = startId
            }
            lastTriggerSource = triggerReason
        }

        SystemDiagnosticTracker.recordServiceLifecycle(
            context = applicationContext,
            event = "SERVICE_START_COMMAND",
            startId = startId,
            trigger = triggerReason,
            serviceStatus = "STARTING",
            stopReason = "NONE"
        )

        if (isProcessRestart) {
            transitionLifecycleState(ServiceLifecycleState.RECOVERING)
            SystemDiagnosticTracker.recordServiceLifecycle(
                context = applicationContext,
                event = "SERVICE_RESTARTED",
                startId = startId,
                trigger = "START_STICKY_NULL_INTENT",
                serviceStatus = ServiceLifecycleState.RECOVERING.name,
                stopReason = "NONE",
                dbStatus = "RECOVERING_FROM_PROCESS_DEATH"
            )
            SystemDiagnosticTracker.record(
                this,
                eventType = "PROCESS_RESTART_RECOVERY",
                componentName = "BackupForegroundService",
                status = "RESTARTED",
                details = "Service dipulihkan otomatis oleh sistem OS via START_STICKY (intent=null, startId=$startId)"
            )
            SystemDiagnosticTracker.record(
                this,
                eventType = "PROCESS_RECOVERY",
                componentName = "BackupForegroundService",
                status = "RECOVERED",
                details = "Proses aplikasi dipulihkan di background"
            )
            val locatorForRestart = ServiceLocator.getInstance(applicationContext)
            if (locatorForRestart.preferences.getOrHydrateCachedSnapshot().autoBackupEnabled) {
                BackupSyncWorker.enqueueMediaEventScan(
                    context = applicationContext,
                    changedUris = emptyList(),
                    triggerSource = "START_STICKY_PROCESS_RESTART"
                )
                postTransientAutoRecoveryNotification(
                    context = applicationContext,
                    triggerSource = "START_STICKY_PROCESS_RESTART",
                    title = "Auto-Recovery Aktif • Aplikasi Hidup Kembali",
                    content = "Sistem memulihkan layanan Auto Backup, memindai file baru & melanjutkan antrean.",
                    bypassCooldown = true
                )
            }
        }

        if (action == ACTION_STOP_SERVICE) {
            val stopReason = intent?.getStringExtra(EXTRA_STOP_REASON) ?: "ACTION_STOP_SERVICE"
            transitionLifecycleState(ServiceLifecycleState.STOPPING)
            recordDiagnostic(
                status = ForegroundStartStatus.STOPPED_NORMALLY,
                action = action,
                reason = "Service dihentikan melalui ACTION_STOP_SERVICE ($stopReason)."
            )
            SystemDiagnosticTracker.recordServiceLifecycle(
                context = applicationContext,
                event = "SERVICE_STOP_REQUESTED",
                startId = startId,
                trigger = action,
                serviceStatus = ServiceLifecycleState.STOPPING.name,
                stopReason = stopReason,
                serviceDurationMs = currentServiceDurationMs()
            )
            SystemDiagnosticTracker.record(
                this,
                eventType = "BACKGROUND_SERVICE_STATE",
                componentName = "BackupForegroundService",
                status = "STOPPED",
                details = "ACTION_STOP_SERVICE: $stopReason"
            )
            SystemDiagnosticTracker.recordMemorySnapshot(
                context = applicationContext,
                stage = "FGS_STOP_NORMAL",
                componentName = "BackupForegroundService"
            )
            stopForegroundCompat(removeNotification = true)
            stopSelfResult(if (startId > 0) startId else currentStartId)
            stopSelf()
            transitionLifecycleState(ServiceLifecycleState.STOPPED)
            SystemDiagnosticTracker.recordServiceLifecycle(
                context = applicationContext,
                event = "SERVICE_STOPPED",
                startId = startId,
                trigger = action,
                serviceStatus = ServiceLifecycleState.STOPPED.name,
                stopReason = stopReason,
                serviceDurationMs = currentServiceDurationMs()
            )
            return START_NOT_STICKY
        }

        val isManualTrigger = intent?.getBooleanExtra(EXTRA_MANUAL_TRIGGER, false) ?: false
        val isStandbyOnly = action == ACTION_START_STANDBY_WATCH
        val wasAlreadyRunningForeground = isServiceCurrentlyForeground && queueExecutionJob?.isActive == true

        if (!wasAlreadyRunningForeground) {
            val initialNotification = buildUploadNotification(
                context = this,
                title = "Menyiapkan Antrean Backup",
                content = "Memeriksa antrean transfer...",
                progressPercent = null,
                isOngoing = true,
                indeterminate = true,
                iconMode = NotificationIconMode.STANDBY_SCAN_BOX
            )

            val promoted = startForegroundCompat(initialNotification, action = action, startId = startId, trigger = triggerReason)
            if (!promoted) {
                transitionLifecycleState(ServiceLifecycleState.ERROR)
                SystemDiagnosticTracker.recordServiceLifecycle(
                    context = applicationContext,
                    event = "SERVICE_START_FAILED",
                    startId = startId,
                    trigger = triggerReason,
                    serviceStatus = ServiceLifecycleState.ERROR.name,
                    stopReason = lastStartErrorReason ?: "PromotionFailed",
                    exceptionClass = "PromotionFailed",
                    serviceDurationMs = currentServiceDurationMs()
                )
                BackupSyncWorker.enqueuePendingRecoveryWork(applicationContext, triggerSource = "FGS_PROMOTION_FAILED")
                stopSelf(startId)
                transitionLifecycleState(ServiceLifecycleState.STOPPED)
                return START_NOT_STICKY
            }
        }

        val locator = ServiceLocator.getInstance(applicationContext)

        if (action == ACTION_PAUSE_ALL_TRANSFERS) {
            transitionLifecycleState(ServiceLifecycleState.TRANSFER_PAUSED)
            serviceScope.launch {
                runCatching {
                    locator.orchestrator.pauseAllActiveTransfers(reason = "Dijeda oleh pengguna melalui notifikasi.")
                }
                stopServiceWhenIdleInternal(
                    startIdToStop = synchronized(startStopLock) { currentStartId },
                    trigger = ACTION_PAUSE_ALL_TRANSFERS,
                    stopReason = "USER_PAUSED_ALL_TRANSFERS",
                    dbStatus = "PAUSED"
                )
            }
            return START_NOT_STICKY
        }

        if (action == ACTION_CANCEL_ALL_TRANSFERS) {
            serviceScope.launch {
                runCatching {
                    locator.orchestrator.cancelAllActiveTransfers(reason = "Dibatalkan oleh pengguna melalui notifikasi.")
                }
                stopServiceWhenIdleInternal(
                    startIdToStop = synchronized(startStopLock) { currentStartId },
                    trigger = ACTION_CANCEL_ALL_TRANSFERS,
                    stopReason = "USER_CANCELLED_ALL_TRANSFERS",
                    dbStatus = "CANCELED"
                )
            }
            return START_NOT_STICKY
        }

        if (action == ACTION_RESUME_ALL_TRANSFERS) {
            serviceScope.launch {
                runCatching {
                    locator.orchestrator.resumeAllPausedTransfers()
                }
            }
        }

        // Jika dipanggil dengan ACTION_START_STANDBY_WATCH tanpa transfer aktif, pastikan penjadwalan WorkManager
        // terdaftar lalu hentikan service jika antrean kosong (Tahap 5: FGS tidak boleh hidup idle sebagai scanner permanen).
        if (isStandbyOnly) {
            val snap = locator.preferences.getCachedSnapshot()
            BackupSyncWorker.ensurePersistentSchedulesRegistered(
                context = applicationContext,
                autoBackupEnabled = snap.autoBackupEnabled,
                policyMode = snap.networkPolicy,
                triggerSource = "STANDBY_ACTION_DELEGATED"
            )
        } else if (locator.isOrchestratorInitialized) {
            locator.orchestrator.requestQueueRerun(isManualTrigger = isManualTrigger)
        }

        if (progressObserverJob?.isActive != true) {
            progressObserverJob = serviceScope.launch {
                locator.orchestrator.activeTransfersMapFlow.collect { activeMap ->
                    if (activeMap.isNotEmpty()) {
                        locator.orchestrator.refreshAndroidTransferProgressNotification(forceUpdate = false)
                    }
                }
            }
        }

        ensureQueueExecutionRunning(
            isManualTrigger = isManualTrigger || action == ACTION_RESUME_ALL_TRANSFERS,
            startId = startId,
            triggerSource = triggerReason,
            isProcessRestart = isProcessRestart,
            scheduleSystemJobsOnStart = !wasAlreadyRunningForeground
        )

        val elapsedMs = (System.nanoTime() - mainStartNs) / 1_000_000L
        SystemDiagnosticTracker.recordAnrAuditStatus(
            context = applicationContext,
            componentName = "BackupForegroundService",
            operation = "onStartCommand($action)",
            elapsedMs = elapsedMs,
            isWarning = elapsedMs > 200L
        )

        val autoEnabled = locator.preferences.getCachedSnapshot().autoBackupEnabled
        return if (autoEnabled || isManualTrigger) {
            START_STICKY
        } else {
            START_NOT_STICKY
        }
    }

    private fun ensureQueueExecutionRunning(
        isManualTrigger: Boolean,
        startId: Int,
        triggerSource: String = "START_QUEUE",
        isProcessRestart: Boolean = false,
        scheduleSystemJobsOnStart: Boolean = false
    ) {
        synchronized(startStopLock) {
            if (startId > 0) {
                currentStartId = startId
            }
            if (isManualTrigger) {
                pendingManualTrigger = true
            }
            rerunQueuePass = true
            lastTriggerSource = triggerSource
            if (queueExecutionJob?.isActive == true) {
                return
            }
        }

        queueExecutionJob = serviceScope.launch {
            val locator = ServiceLocator.getInstance(applicationContext)
            activeServiceWorkersCounter.incrementAndGet()
            SystemDiagnosticTracker.recordActiveConcurrency(
                context = applicationContext,
                activeWorkers = activeServiceWorkersCounter.get(),
                activeCoroutines = locator.orchestrator.currentActiveCoroutinesCount() + 1,
                componentName = "BackupForegroundService"
            )

            if (scheduleSystemJobsOnStart) {
                runCatching {
                    val snap = locator.preferences.getCachedSnapshot()
                    BackupSyncWorker.ensurePersistentSchedulesRegistered(
                        context = applicationContext,
                        autoBackupEnabled = snap.autoBackupEnabled,
                        policyMode = snap.networkPolicy,
                        triggerSource = "FOREGROUND_SERVICE_START"
                    )
                }
            }

            var stopReasonForSession = "QUEUE_COMPLETED_EMPTY"
            var finalDbStatus = "IDLE"
            var passCount = 0

            try {
                while (isActive && passCount < 8) {
                    passCount++
                    val manualNow: Boolean
                    val activeTrigger: String
                    val activeStartIdSnapshot: Int
                    synchronized(startStopLock) {
                        rerunQueuePass = false
                        manualNow = pendingManualTrigger
                        pendingManualTrigger = false
                        activeTrigger = lastTriggerSource
                        activeStartIdSnapshot = currentStartId
                    }

                    val activeWakeLock = acquirePartialWakeLock(
                        applicationContext,
                        "gfar:ForegroundQueueWakeLock",
                        10 * 60_000L
                    )
                    try {
                        locator.orchestrator.runAutoClearPreviewCacheIfDue()
                        val currentSnap = locator.preferences.getSnapshot()
                        if (currentSnap.autoBackupEnabled) {
                            locator.mediaScanner.registerObserversIfNeeded()
                            if (isProcessRestart && passCount == 1) {
                                val hasSafFolders = runCatching {
                                    locator.dao.getEnabledMonitoredFolders().isNotEmpty()
                                }.getOrDefault(false)
                                if (hasSafFolders) {
                                    BackupSyncWorker.enqueueSafReconciliation(
                                        context = applicationContext,
                                        treeUri = null,
                                        triggerSource = "START_STICKY_PROCESS_RESTART"
                                    )
                                }
                            }
                        }

                        // Tahap 1 Pemulihan: periksa dan pulihkan item yang terputus di Room
                        transitionLifecycleState(ServiceLifecycleState.RECOVERING)
                        locator.orchestrator.recoverInterruptedJobsIfNeeded(
                            triggerSource = if (isProcessRestart) "START_STICKY_PROCESS_RESTART" else "FGS_QUEUE_PASS:$activeTrigger"
                        )

                        // Tahap 2 Pemeriksaan Kelayakan Transfer: jika antrean kosong & tidak ada unduhan aktif, segera berhenti!
                        val eligibleNow = locator.orchestrator.hasEligibleTransferWork(isManualTrigger = manualNow)
                        val pendingSnapshot = locator.dao.getPendingItemsForWorker()
                        if (!eligibleNow && !locator.orchestrator.hasActiveTransfersOrDownloads()) {
                            val shouldLoopAgain = synchronized(startStopLock) { rerunQueuePass }
                            if (shouldLoopAgain) {
                                continue
                            }
                            stopReasonForSession = if (pendingSnapshot.isEmpty()) {
                                "QUEUE_EMPTY"
                            } else {
                                "NO_ELIGIBLE_ITEMS_NOW"
                            }
                            finalDbStatus = if (pendingSnapshot.isEmpty()) "EMPTY" else "DEFERRED_TO_WORKMANAGER"
                            break
                        }

                        // Tahap 3 Eksekusi Transfer Aktif (Upload & Download/Restore)
                        val firstCandidate = pendingSnapshot.firstOrNull()
                        transitionLifecycleState(ServiceLifecycleState.TRANSFER_RUNNING)
                        SystemDiagnosticTracker.recordServiceLifecycle(
                            context = applicationContext,
                            event = "SERVICE_TRANSFER_STARTED",
                            startId = activeStartIdSnapshot,
                            trigger = activeTrigger,
                            serviceStatus = ServiceLifecycleState.TRANSFER_RUNNING.name,
                            stopReason = "NONE",
                            transferId = firstCandidate?.id ?: "ACTIVE_BATCH",
                            maskedFileId = firstCandidate?.id ?: "ACTIVE_BATCH",
                            activeJobsCount = locator.orchestrator.activeTransfersMapFlow.value.size.coerceAtLeast(1),
                            pendingJobsCount = pendingSnapshot.size,
                            dbStatus = firstCandidate?.status ?: "TRANSFER_RUNNING",
                            serviceDurationMs = currentServiceDurationMs()
                        )

                        // Catatan penting Tahap 5 (Bagian D):
                        // Pemindaian (MediaStore / SAF) TIDAK dijalankan di dalam Foreground Service transfer.
                        // Service ini murni mengeksekusi antrean transfer yang sudah ada di Room.
                        locator.orchestrator.processPendingQueue(
                            isManualTrigger = manualNow,
                            waitIfAlreadyRunning = true
                        )

                        // Jika masih ada proses download/restore yang sedang berlangsung, tunggu hingga selesai
                        while (isActive && locator.orchestrator.hasActiveTransfersOrDownloads()) {
                            delay(80L)
                        }

                        val remainingAfterPass = locator.dao.getPendingItemsForWorker()
                        SystemDiagnosticTracker.recordServiceLifecycle(
                            context = applicationContext,
                            event = "SERVICE_TRANSFER_FINISHED",
                            startId = activeStartIdSnapshot,
                            trigger = activeTrigger,
                            serviceStatus = ServiceLifecycleState.FOREGROUND_ACTIVE.name,
                            stopReason = "NONE",
                            transferId = firstCandidate?.id ?: "ACTIVE_BATCH",
                            maskedFileId = firstCandidate?.id ?: "ACTIVE_BATCH",
                            activeJobsCount = locator.orchestrator.activeTransfersMapFlow.value.size,
                            pendingJobsCount = remainingAfterPass.size,
                            dbStatus = if (remainingAfterPass.isEmpty()) "COMPLETED_ALL" else "REMAINING_${remainingAfterPass.size}",
                            serviceDurationMs = currentServiceDurationMs()
                        )

                        locator.engineScope.launch(Dispatchers.IO) {
                            runCatching { locator.logger.flushPendingLogsToTelegram() }
                        }
                        val latestSnap = locator.preferences.getSnapshot()
                        if (latestSnap.autoBackupEnabled) {
                            BackupSyncWorker.ensurePersistentSchedulesRegistered(
                                context = applicationContext,
                                autoBackupEnabled = true,
                                policyMode = latestSnap.networkPolicy,
                                triggerSource = "FOREGROUND_SERVICE_QUEUE_END"
                            )
                        }

                        // Tahap 4 Pemeriksaan Ulang Sebelum Stop (Mencegah Start/Stop Race Condition):
                        // Jika ada file baru masuk atau permintaan start baru tepat saat transfer selesai, lanjutkan loop!
                        val nextManualPending = synchronized(startStopLock) { pendingManualTrigger }
                        val hasMoreEligible = locator.orchestrator.hasEligibleTransferWork(isManualTrigger = nextManualPending) ||
                            locator.orchestrator.hasActiveTransfersOrDownloads()
                        val rerunFlag = synchronized(startStopLock) {
                            if (hasMoreEligible) {
                                rerunQueuePass = true
                            }
                            rerunQueuePass
                        }
                        if (!rerunFlag) {
                            stopReasonForSession = "ALL_TRANSFERS_FINISHED"
                            finalDbStatus = if (remainingAfterPass.isEmpty()) "COMPLETED_EMPTY" else "WAITING_CONSTRAINTS"
                            break
                        }
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        stopReasonForSession = "COROUTINE_CANCELLED"
                        finalDbStatus = "INTERRUPTED"
                        throw ce
                    } catch (t: Throwable) {
                        SystemDiagnosticTracker.record(
                            applicationContext,
                            eventType = "WORK_FAILED",
                            componentName = "BackupForegroundService",
                            status = "RECOVERED",
                            details = "Kesalahan dalam putaran antrean: ${t.message ?: t.javaClass.simpleName}",
                            exceptionClass = t.javaClass.simpleName
                        )
                        stopReasonForSession = "ERROR:${t.javaClass.simpleName}"
                        finalDbStatus = "ERROR_RECOVERED"
                    } finally {
                        releaseWakeLockQuietly(activeWakeLock)
                    }
                }
            } finally {
                val remainingWorkers = activeServiceWorkersCounter.decrementAndGet().coerceAtLeast(0)
                SystemDiagnosticTracker.recordActiveConcurrency(
                    context = applicationContext,
                    activeWorkers = remainingWorkers,
                    activeCoroutines = if (locator.isOrchestratorInitialized) locator.orchestrator.currentActiveCoroutinesCount() else 0,
                    componentName = "BackupForegroundService"
                )

                val finalSnap = runCatching { locator.preferences.getSnapshot() }.getOrNull()
                if (finalSnap?.autoBackupEnabled == true) {
                    BackupSyncWorker.ensurePersistentSchedulesRegistered(
                        context = applicationContext,
                        autoBackupEnabled = true,
                        policyMode = finalSnap.networkPolicy,
                        triggerSource = "FOREGROUND_SERVICE_IDLE"
                    )
                    val remainingPending = runCatching { locator.dao.getPendingItemsForWorker().isNotEmpty() }.getOrDefault(false)
                    if (remainingPending) {
                        BackupSyncWorker.enqueuePendingRecoveryWork(
                            context = applicationContext,
                            triggerSource = "FGS_DEFERRED_REMAINING_QUEUE"
                        )
                    }
                }

                if (lastStartStatus != ForegroundStartStatus.STOPPED_ON_TIMEOUT) {
                    stopServiceWhenIdleInternal(
                        startIdToStop = synchronized(startStopLock) { currentStartId.takeIf { it > 0 } ?: startId },
                        trigger = lastTriggerSource,
                        stopReason = stopReasonForSession,
                        dbStatus = finalDbStatus
                    )
                }
            }
        }
    }

    private fun stopServiceWhenIdleInternal(
        startIdToStop: Int,
        trigger: String,
        stopReason: String,
        dbStatus: String
    ) {
        val durationMs = currentServiceDurationMs()
        synchronized(startStopLock) {
            transitionLifecycleState(ServiceLifecycleState.IDLE)
            transitionLifecycleState(ServiceLifecycleState.STOPPING)
            isServiceCurrentlyForeground = false
            if (lastStartStatus != ForegroundStartStatus.STOPPED_ON_TIMEOUT) {
                lastStartStatus = ForegroundStartStatus.STOPPED_NORMALLY
            }
        }
        SystemDiagnosticTracker.recordServiceLifecycle(
            context = applicationContext,
            event = "SERVICE_IDLE",
            startId = startIdToStop,
            trigger = trigger,
            serviceStatus = ServiceLifecycleState.IDLE.name,
            stopReason = stopReason,
            activeJobsCount = 0,
            pendingJobsCount = 0,
            dbStatus = dbStatus,
            serviceDurationMs = durationMs
        )
        SystemDiagnosticTracker.recordServiceLifecycle(
            context = applicationContext,
            event = "SERVICE_STOP_REQUESTED",
            startId = startIdToStop,
            trigger = trigger,
            serviceStatus = ServiceLifecycleState.STOPPING.name,
            stopReason = stopReason,
            activeJobsCount = 0,
            pendingJobsCount = 0,
            dbStatus = dbStatus,
            serviceDurationMs = durationMs
        )
        stopForegroundCompat(removeNotification = true)
        if (startIdToStop > 0) {
            stopSelfResult(startIdToStop)
        } else {
            stopSelf()
        }
        synchronized(startStopLock) {
            transitionLifecycleState(ServiceLifecycleState.STOPPED)
        }
        SystemDiagnosticTracker.recordServiceLifecycle(
            context = applicationContext,
            event = "SERVICE_STOPPED",
            startId = startIdToStop,
            trigger = trigger,
            serviceStatus = ServiceLifecycleState.STOPPED.name,
            stopReason = stopReason,
            activeJobsCount = 0,
            pendingJobsCount = 0,
            dbStatus = dbStatus,
            serviceDurationMs = durationMs
        )
    }

    override fun onTimeout(startId: Int) {
        handleDataSyncTimeout(startId = startId, fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        handleDataSyncTimeout(startId = startId, fgsType = fgsType)
    }

    internal fun handleDataSyncTimeout(startId: Int, fgsType: Int) {
        val reason = "Batas waktu eksekusi Foreground Service dataSync Android 15+ tercapai (startId=$startId, type=$fgsType). Menghentikan service dengan aman dan mengalihkan kelanjutan antrean ke WorkManager."
        val durationMs = currentServiceDurationMs()
        lastDataSyncTimeoutAtMs = SystemClock.elapsedRealtime()
        isServiceCurrentlyForeground = false
        lastStartErrorReason = reason
        transitionLifecycleState(ServiceLifecycleState.STOPPING)
        recordDiagnostic(
            status = ForegroundStartStatus.STOPPED_ON_TIMEOUT,
            action = "onTimeout",
            reason = reason
        )
        SystemDiagnosticTracker.recordServiceLifecycle(
            context = applicationContext,
            event = "SERVICE_TIMEOUT",
            startId = startId,
            trigger = "onTimeout(type=$fgsType)",
            serviceStatus = ServiceLifecycleState.STOPPING.name,
            stopReason = "FGS_DATA_SYNC_TIMEOUT",
            dbStatus = "INTERRUPTING_FOR_TIMEOUT",
            serviceDurationMs = durationMs
        )
        SystemDiagnosticTracker.recordServiceLifecycle(
            context = applicationContext,
            event = "SERVICE_INTERRUPTED",
            startId = startId,
            trigger = "onTimeout(type=$fgsType)",
            serviceStatus = ServiceLifecycleState.STOPPING.name,
            stopReason = "FGS_DATA_SYNC_TIMEOUT",
            dbStatus = "PARTIAL_OR_QUEUED_SAVED",
            serviceDurationMs = durationMs
        )
        SystemDiagnosticTracker.record(
            this,
            eventType = "BACKGROUND_SERVICE_STATE",
            componentName = "BackupForegroundService",
            status = "STOPPED_ON_TIMEOUT",
            details = reason
        )
        runCatching {
            val appCtx = applicationContext
            val locator = ServiceLocator.getInstance(appCtx)
            queueExecutionJob?.cancel()
            progressObserverJob?.cancel()
            if (locator.isOrchestratorInitialized) {
                if (Build.FINGERPRINT.equals("robolectric", ignoreCase = true)) {
                    kotlinx.coroutines.runBlocking(Dispatchers.IO) {
                        runCatching { locator.orchestrator.interruptActiveTransfersOnTimeout(reason) }
                    }
                } else {
                    locator.engineScope.launch {
                        runCatching { locator.orchestrator.interruptActiveTransfersOnTimeout(reason) }
                    }
                }
            }
            locator.engineScope.launch {
                runCatching {
                    locator.logger.log(
                        level = "WARN",
                        category = "SERVICE",
                        title = "Batas Waktu Foreground Service dataSync Tercapai",
                        message = reason
                    )
                }
            }
            val snap = locator.preferences.getCachedSnapshot()
            BackupSyncWorker.ensurePersistentSchedulesRegistered(
                context = appCtx,
                autoBackupEnabled = snap.autoBackupEnabled,
                policyMode = snap.networkPolicy,
                triggerSource = "FGS_TIMEOUT"
            )
            BackupSyncWorker.enqueuePendingRecoveryWork(appCtx, triggerSource = "FGS_TIMEOUT")
            if (snap.autoBackupEnabled) {
                postTransientAutoRecoveryNotification(
                    context = appCtx,
                    triggerSource = "FGS_DATA_SYNC_TIMEOUT",
                    title = "Auto-Recovery • Dialihkan ke Latar Belakang",
                    content = "Batas waktu sesi transfer tercapai; kelanjutan backup otomatis dialihkan aman ke WorkManager.",
                    bypassCooldown = true
                )
            }
            stopForegroundCompat(removeNotification = true)
            stopSelf(startId)
            transitionLifecycleState(ServiceLifecycleState.STOPPED)
            SystemDiagnosticTracker.recordServiceLifecycle(
                context = appCtx,
                event = "SERVICE_STOPPED",
                startId = startId,
                trigger = "onTimeout",
                serviceStatus = ServiceLifecycleState.STOPPED.name,
                stopReason = "STOPPED_ON_TIMEOUT",
                dbStatus = "DELEGATED_TO_WORKMANAGER",
                serviceDurationMs = durationMs
            )
            return
        }
        stopForegroundCompat(removeNotification = true)
        stopSelf(startId)
        transitionLifecycleState(ServiceLifecycleState.STOPPED)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        runCatching {
            val appCtx = applicationContext
            val locator = ServiceLocator.getInstance(appCtx)
            val snap = locator.preferences.getCachedSnapshot()
            val autoEnabled = snap.autoBackupEnabled
            recordDiagnostic(
                status = if (isServiceCurrentlyForeground) ForegroundStartStatus.RUNNING_FOREGROUND else ForegroundStartStatus.DELEGATED_TO_WORKMANAGER,
                action = "onTaskRemoved",
                reason = "Aplikasi dikeluarkan dari Recents (autoBackupEnabled=$autoEnabled). Memastikan jadwal WorkManager tetap aktif."
            )
            SystemDiagnosticTracker.recordServiceLifecycle(
                context = appCtx,
                event = "SERVICE_TASK_REMOVED",
                startId = currentStartId,
                trigger = rootIntent?.action ?: "TASK_REMOVED",
                serviceStatus = if (isServiceCurrentlyForeground) "RUNNING_FOREGROUND" else "DELEGATED_TO_WORKMANAGER",
                stopReason = "USER_SWIPE_RECENTS(autoBackupEnabled=$autoEnabled)",
                serviceDurationMs = currentServiceDurationMs()
            )
            SystemDiagnosticTracker.record(
                appCtx,
                eventType = "BACKGROUND_SERVICE_STATE",
                componentName = "BackupForegroundService",
                status = "TASK_REMOVED",
                details = "Aplikasi di-swipe dari Recents (autoBackupEnabled=$autoEnabled)"
            )
            if (autoEnabled) {
                BackupSyncWorker.ensurePersistentSchedulesRegistered(
                    context = appCtx,
                    autoBackupEnabled = true,
                    policyMode = snap.networkPolicy,
                    triggerSource = "TASK_REMOVED"
                )
                BackupSyncWorker.enqueuePendingRecoveryWork(appCtx, triggerSource = "TASK_REMOVED")
            }
        }
    }

    override fun onDestroy() {
        val wasRunning = isServiceCurrentlyForeground || (queueExecutionJob?.isActive == true)
        stopForegroundCompat(removeNotification = true)
        if (activeServiceInstance === this) {
            activeServiceInstance = null
        }
        progressObserverJob?.cancel()
        queueExecutionJob?.cancel()
        serviceScope.cancel()
        if (wasRunning && currentLifecycleState != ServiceLifecycleState.STOPPED) {
            SystemDiagnosticTracker.recordServiceLifecycle(
                context = applicationContext,
                event = "SERVICE_INTERRUPTED",
                startId = currentStartId,
                trigger = "Service.onDestroy",
                serviceStatus = ServiceLifecycleState.STOPPED.name,
                stopReason = lastStartErrorReason ?: "DESTROYED_WHILE_ACTIVE",
                serviceDurationMs = currentServiceDurationMs()
            )
        }
        transitionLifecycleState(ServiceLifecycleState.STOPPED)
        SystemDiagnosticTracker.recordServiceLifecycle(
            context = applicationContext,
            event = "SERVICE_DESTROY",
            startId = currentStartId,
            trigger = "Service.onDestroy",
            serviceStatus = "DESTROYED",
            stopReason = lastStartErrorReason ?: lastStartStatus.name,
            serviceDurationMs = currentServiceDurationMs()
        )
        SystemDiagnosticTracker.recordServiceLifecycle(
            context = applicationContext,
            event = "SERVICE_STOPPED",
            startId = currentStartId,
            trigger = "Service.onDestroy",
            serviceStatus = ServiceLifecycleState.STOPPED.name,
            stopReason = lastStartErrorReason ?: lastStartStatus.name,
            serviceDurationMs = currentServiceDurationMs()
        )
        SystemDiagnosticTracker.recordMemorySnapshot(
            context = applicationContext,
            stage = "FGS_STOP_NORMAL",
            componentName = "BackupForegroundService"
        )
        SystemDiagnosticTracker.record(
            this,
            eventType = "SERVICE_ON_DESTROY",
            componentName = "BackupForegroundService",
            status = "DESTROYED",
            details = "BackupForegroundService onDestroy dipanggil oleh sistem/stopSelf"
        )
        SystemDiagnosticTracker.record(
            this,
            eventType = "BACKGROUND_SERVICE_STATE",
            componentName = "BackupForegroundService",
            status = "DESTROYED",
            details = "onDestroy"
        )
        runCatching {
            val appCtx = applicationContext
            val snap = ServiceLocator.getInstance(appCtx).preferences.getCachedSnapshot()
            if (snap.autoBackupEnabled) {
                BackupSyncWorker.ensurePersistentSchedulesRegistered(
                    context = appCtx,
                    autoBackupEnabled = true,
                    policyMode = snap.networkPolicy,
                    triggerSource = "FGS_ON_DESTROY"
                )
            }
        }
        super.onDestroy()
    }

    private fun startForegroundCompat(
        notification: Notification,
        action: String = ACTION_START_QUEUE,
        startId: Int = -1,
        trigger: String = action
    ): Boolean {
        return try {
            simulatedStartForegroundPromotionFailure?.let { throw it }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            isServiceCurrentlyForeground = true
            lastStartErrorReason = null
            transitionLifecycleState(ServiceLifecycleState.FOREGROUND_ACTIVE)
            recordDiagnostic(
                status = ForegroundStartStatus.RUNNING_FOREGROUND,
                action = action,
                reason = "Service berhasil dipromosikan ke Foreground (dataSync)."
            )
            SystemDiagnosticTracker.recordServiceLifecycle(
                context = applicationContext,
                event = "SERVICE_FOREGROUND",
                startId = startId,
                trigger = trigger,
                serviceStatus = ServiceLifecycleState.FOREGROUND_ACTIVE.name,
                stopReason = "NONE",
                serviceDurationMs = currentServiceDurationMs()
            )
            SystemDiagnosticTracker.recordServiceLifecycle(
                context = applicationContext,
                event = "SERVICE_FOREGROUND_ENTER",
                startId = startId,
                trigger = trigger,
                serviceStatus = "ACTIVE_FOREGROUND",
                stopReason = "NONE",
                serviceDurationMs = currentServiceDurationMs()
            )
            SystemDiagnosticTracker.record(
                this,
                eventType = "SERVICE_STARTED",
                componentName = "BackupForegroundService",
                status = "STARTED",
                details = "BackupForegroundService berhasil berjalan di foreground (action=$action, startId=$startId)"
            )
            SystemDiagnosticTracker.record(
                this,
                eventType = "BACKGROUND_SERVICE_STATE",
                componentName = "BackupForegroundService",
                status = "ACTIVE_FOREGROUND",
                details = "Service aktif di foreground (action=$action, startId=$startId)"
            )
            true
        } catch (t: Throwable) {
            isServiceCurrentlyForeground = false
            transitionLifecycleState(ServiceLifecycleState.ERROR)
            val safeMsg = "${t.javaClass.simpleName}: ${t.message ?: "Gagal memanggil startForeground"}"
            lastStartErrorReason = safeMsg
            recordDiagnostic(
                status = ForegroundStartStatus.FAILED_START_FOREGROUND_PROMOTION,
                action = action,
                reason = safeMsg,
                exceptionClass = t.javaClass.simpleName
            )
            SystemDiagnosticTracker.recordServiceLifecycle(
                context = applicationContext,
                event = "SERVICE_START_FAILED",
                startId = startId,
                trigger = trigger,
                serviceStatus = ServiceLifecycleState.ERROR.name,
                stopReason = safeMsg,
                exceptionClass = t.javaClass.simpleName,
                serviceDurationMs = currentServiceDurationMs()
            )
            runCatching {
                val appCtx = applicationContext
                ServiceLocator.getInstance(appCtx).engineScope.launch {
                    runCatching {
                        ServiceLocator.getInstance(appCtx).logger.log(
                            level = "WARN",
                            category = "SERVICE",
                            title = "Gagal Memulai Foreground Service (startForeground)",
                            message = "Aksi: $action | Penyebab: $safeMsg. Mengalihkan eksekusi ke WorkManager."
                        )
                    }
                }
            }
            false
        }
    }

    private fun stopForegroundCompat(removeNotification: Boolean = true) {
        isServiceCurrentlyForeground = false
        if (removeNotification) {
            lastNotifiedCompletedCount = -1
            lastNotifiedRemainingCount = -1
            lastNotifiedIconMode = null
        }
        runCatching {
            if (removeNotification) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.cancel(NOTIFICATION_ID)
            } else {
                stopForeground(STOP_FOREGROUND_DETACH)
            }
        }
    }

    data class TransferNotificationSnapshot(
        val notificationId: Int,
        val isCompletion: Boolean,
        val title: String,
        val content: String,
        val completedFilesCount: Int,
        val remainingFilesCount: Int,
        val overallProgressPercent: Int?,
        val iconMode: NotificationIconMode = NotificationIconMode.STANDBY_SCAN_BOX,
        val smallIconResId: Int = iconMode.resolveSmallIconResId(),
        val timestampMillis: Long = System.currentTimeMillis()
    )

    companion object {
        const val CHANNEL_ID = "gfar_telegram_backup_transfer_channel"
        const val RECOVERY_CHANNEL_ID = "gfar_telegram_auto_recovery_channel"
        const val NOTIFICATION_ID = 4109
        const val COMPLETION_NOTIFICATION_ID = 4110
        const val RECOVERY_NOTIFICATION_ID = 4112
        const val TRANSIENT_RECOVERY_TIMEOUT_MS = 8_000L
        const val ROUTINE_RECOVERY_NOTIFY_COOLDOWN_MS = 10 * 60_000L
        const val STANDBY_NOTIFICATION_TITLE = "Telegram Auto Backup Siaga"
        const val STANDBY_NOTIFICATION_CONTENT = "Telegram Auto Backup siaga memantau foto, vidio, musik dan file baru di latar belakang"
        const val ACTION_START_QUEUE = "com.example.worker.action.START_QUEUE"
        const val ACTION_START_STANDBY_WATCH = "com.example.worker.action.START_STANDBY_WATCH"
        const val ACTION_STOP_SERVICE = "com.example.worker.action.STOP_SERVICE"
        const val ACTION_PAUSE_ALL_TRANSFERS = "com.example.worker.action.PAUSE_ALL_TRANSFERS"
        const val ACTION_RESUME_ALL_TRANSFERS = "com.example.worker.action.RESUME_ALL_TRANSFERS"
        const val ACTION_CANCEL_ALL_TRANSFERS = "com.example.worker.action.CANCEL_ALL_TRANSFERS"
        const val EXTRA_MANUAL_TRIGGER = "extra_manual_trigger"
        const val EXTRA_TRIGGER_REASON = "extra_trigger_reason"
        const val EXTRA_STOP_REASON = "extra_stop_reason"
        const val STANDBY_WATCH_INTERVAL_MS = 30_000L
        private const val MIN_PROGRESS_NOTIFY_INTERVAL_MS = 900L
        private val notificationChannelEnsured = java.util.concurrent.atomic.AtomicBoolean(false)

        private fun isMainThreadOnDevice(): Boolean {
            return android.os.Looper.myLooper() == android.os.Looper.getMainLooper() &&
                !Build.FINGERPRINT.equals("robolectric", ignoreCase = true)
        }

        internal val startStopLock = Any()
        private val historyListLock = Any()
        internal val activeServiceWorkersCounter = java.util.concurrent.atomic.AtomicInteger(0)

        private val _lifecycleStateFlow = kotlinx.coroutines.flow.MutableStateFlow(ServiceLifecycleState.IDLE)
        val lifecycleStateFlow: kotlinx.coroutines.flow.StateFlow<ServiceLifecycleState> = _lifecycleStateFlow
        val currentLifecycleState: ServiceLifecycleState
            get() = _lifecycleStateFlow.value

        val stateTransitionHistory = java.util.concurrent.CopyOnWriteArrayList<ServiceLifecycleState>()

        @Volatile
        internal var rerunQueuePass: Boolean = false

        @Volatile
        internal var pendingManualTrigger: Boolean = false

        @Volatile
        internal var lastTriggerSource: String = "START_QUEUE"

        @Volatile
        var currentStartId: Int = -1
            internal set

        @Volatile
        internal var serviceCreatedAtElapsedMs: Long = 0L

        @Volatile
        var isServiceCurrentlyForeground: Boolean = false
            internal set

        @Volatile
        var lastStartStatus: ForegroundStartStatus = ForegroundStartStatus.IDLE
            internal set

        @Volatile
        var lastStartErrorReason: String? = null
            internal set

        @Volatile
        var lastDataSyncTimeoutAtMs: Long = 0L
            internal set

        fun isWithinDataSyncTimeoutCooldown(cooldownMs: Long = 60 * 60_000L): Boolean {
            val lastTimeout = lastDataSyncTimeoutAtMs
            if (lastTimeout <= 0L) return false
            val elapsed = SystemClock.elapsedRealtime() - lastTimeout
            return elapsed in 0L until cooldownMs
        }

        fun isAppProcessInForeground(context: Context): Boolean {
            return runCatching {
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
                    ?: return false
                val myPid = android.os.Process.myPid()
                am.runningAppProcesses?.any { proc ->
                    proc.pid == myPid &&
                        proc.importance <= android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
                } == true
            }.getOrDefault(false)
        }

        @Volatile
        var simulatedStartForegroundServiceFailure: Throwable? = null

        @Volatile
        var simulatedStartForegroundPromotionFailure: Throwable? = null

        val recordedServiceDiagnostics = java.util.concurrent.CopyOnWriteArrayList<ForegroundServiceDiagnosticEvent>()

        @Volatile
        internal var activeServiceInstance: BackupForegroundService? = null

        @Volatile
        private var lastProgressNotifyAtMs: Long = 0L

        @Volatile
        private var lastNotifiedCompletedCount: Int = -1

        @Volatile
        private var lastNotifiedRemainingCount: Int = -1

        @Volatile
        private var lastNotifiedIconMode: NotificationIconMode? = null

        @Volatile
        internal var lastAutoRecoveryNotifyElapsedMs: Long = 0L

        data class AutoRecoveryNotificationEvent(
            val triggerSource: String,
            val title: String,
            val content: String,
            val recoveredCount: Int,
            val pendingCount: Int,
            val timeoutMs: Long,
            val postedToOs: Boolean,
            val timestampMillis: Long = System.currentTimeMillis()
        )

        val recordedNotifications = java.util.concurrent.CopyOnWriteArrayList<TransferNotificationSnapshot>()
        val recordedRecoveryNotifications = java.util.concurrent.CopyOnWriteArrayList<AutoRecoveryNotificationEvent>()

        internal fun transitionLifecycleState(newState: ServiceLifecycleState) {
            synchronized(historyListLock) {
                _lifecycleStateFlow.value = newState
                stateTransitionHistory.add(newState)
                while (stateTransitionHistory.size > 300) {
                    stateTransitionHistory.removeAt(0)
                }
            }
        }

        internal fun currentServiceDurationMs(): Long {
            val createdAt = serviceCreatedAtElapsedMs
            if (createdAt <= 0L) return 0L
            return (SystemClock.elapsedRealtime() - createdAt).coerceAtLeast(0L)
        }

        internal fun recordDiagnostic(
            status: ForegroundStartStatus,
            action: String,
            reason: String,
            exceptionClass: String? = null
        ) {
            lastStartStatus = status
            val event = ForegroundServiceDiagnosticEvent(
                status = status,
                action = action,
                reason = reason,
                exceptionClass = exceptionClass,
                timestampMillis = System.currentTimeMillis()
            )
            synchronized(historyListLock) {
                recordedServiceDiagnostics.add(event)
                while (recordedServiceDiagnostics.size > 200) {
                    recordedServiceDiagnostics.removeAt(0)
                }
            }
            val mappedEventType = when (status) {
                ForegroundStartStatus.RUNNING_FOREGROUND -> "SERVICE_STARTED"
                ForegroundStartStatus.STOPPED_NORMALLY, ForegroundStartStatus.STOPPED_ON_TIMEOUT -> "SERVICE_STOPPED"
                ForegroundStartStatus.FAILED_START_FOREGROUND_SERVICE, ForegroundStartStatus.FAILED_START_FOREGROUND_PROMOTION -> "SERVICE_START_FAILED"
                else -> null
            }
            if (mappedEventType != null) {
                SystemDiagnosticTracker.record(
                    null,
                    eventType = mappedEventType,
                    componentName = "BackupForegroundService",
                    status = status.name,
                    details = "Aksi: $action | $reason",
                    exceptionClass = exceptionClass
                )
            }
        }

        fun clearRecordedNotifications() {
            synchronized(historyListLock) {
                recordedNotifications.clear()
                recordedRecoveryNotifications.clear()
                recordedServiceDiagnostics.clear()
                stateTransitionHistory.clear()
            }
            _lifecycleStateFlow.value = ServiceLifecycleState.IDLE
            currentStartId = -1
            rerunQueuePass = false
            pendingManualTrigger = false
            lastTriggerSource = "START_QUEUE"
            serviceCreatedAtElapsedMs = 0L
            SystemDiagnosticTracker.clearAll()
            lastProgressNotifyAtMs = 0L
            lastNotifiedCompletedCount = -1
            lastNotifiedRemainingCount = -1
            lastNotifiedIconMode = null
            lastAutoRecoveryNotifyElapsedMs = 0L
            isServiceCurrentlyForeground = false
            activeServiceInstance = null
            lastStartStatus = ForegroundStartStatus.IDLE
            lastStartErrorReason = null
            lastDataSyncTimeoutAtMs = 0L
            simulatedStartForegroundServiceFailure = null
            simulatedStartForegroundPromotionFailure = null
            activeServiceWorkersCounter.set(0)
        }

        fun resetDiagnosticsForTesting() {
            clearRecordedNotifications()
        }

        internal fun acquirePartialWakeLock(
            context: Context,
            tag: String,
            timeoutMs: Long
        ): PowerManager.WakeLock? {
            return runCatching {
                val pm = context.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
                    ?: return null
                pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag).apply {
                    setReferenceCounted(false)
                    acquire(timeoutMs)
                }
            }.getOrNull()
        }

        internal fun releaseWakeLockQuietly(wakeLock: PowerManager.WakeLock?) {
            runCatching {
                if (wakeLock?.isHeld == true) {
                    wakeLock.release()
                }
            }
        }

        fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (notificationChannelEnsured.get() && !Build.FINGERPRINT.equals("robolectric", ignoreCase = true)) {
                    return
                }
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
                if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                    val channel = NotificationChannel(
                        CHANNEL_ID,
                        "Transfer & Auto Backup Telegram",
                        NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        description = "Menampilkan progres transfer dan status pencadangan otomatis di latar belakang."
                        setShowBadge(false)
                    }
                    nm.createNotificationChannel(channel)
                }
                if (nm.getNotificationChannel(RECOVERY_CHANNEL_ID) == null) {
                    val recoveryChannel = NotificationChannel(
                        RECOVERY_CHANNEL_ID,
                        "Auto-Recovery & Status Backup",
                        NotificationManager.IMPORTANCE_DEFAULT
                    ).apply {
                        description = "Menampilkan notifikasi sesaat saat aplikasi melakukan auto-recovery di latar belakang."
                        setShowBadge(false)
                        setSound(null, null)
                        enableVibration(false)
                        enableLights(false)
                    }
                    nm.createNotificationChannel(recoveryChannel)
                }
                notificationChannelEnsured.set(true)
            }
        }

        /**
         * Menampilkan notifikasi sesaat (auto-dismiss via setTimeoutAfter) saat aplikasi melakukan auto-recovery
         * atau pengecekan berkala di latar belakang, agar pengguna mengetahui mesin backup tetap hidup.
         */
        fun postTransientAutoRecoveryNotification(
            context: Context,
            triggerSource: String,
            title: String = "Auto-Recovery Aktif • Aplikasi Tetap Hidup",
            content: String,
            recoveredCount: Int = 0,
            pendingCount: Int = 0,
            bypassCooldown: Boolean = false,
            timeoutMs: Long = TRANSIENT_RECOVERY_TIMEOUT_MS
        ): Boolean {
            val appCtx = context.applicationContext
            val locator = ServiceLocator.getInstance(appCtx)
            if (!locator.preferences.getOrHydrateCachedSnapshot().autoBackupEnabled) {
                return false
            }

            val nowElapsed = SystemClock.elapsedRealtime()
            val lastNotifiedElapsed = lastAutoRecoveryNotifyElapsedMs
            if (!bypassCooldown &&
                lastNotifiedElapsed > 0L &&
                (nowElapsed - lastNotifiedElapsed) in 0L until ROUTINE_RECOVERY_NOTIFY_COOLDOWN_MS
            ) {
                return false
            }

            val clampedTimeoutMs = timeoutMs.coerceIn(3_000L, 20_000L)
            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            val canPostToOs = nm != null && nm.areNotificationsEnabled() && (
                Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                    Build.FINGERPRINT.equals("robolectric", ignoreCase = true) ||
                    androidx.core.content.ContextCompat.checkSelfPermission(
                        appCtx,
                        android.Manifest.permission.POST_NOTIFICATIONS
                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                )

            var posted = false
            if (canPostToOs && nm != null) {
                runCatching {
                    ensureChannel(appCtx)
                    val openAppIntent = Intent(appCtx, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    }
                    val pendingIntentFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    } else {
                        PendingIntent.FLAG_UPDATE_CURRENT
                    }
                    val openAppPendingIntent = PendingIntent.getActivity(
                        appCtx,
                        RECOVERY_NOTIFICATION_ID,
                        openAppIntent,
                        pendingIntentFlags
                    )
                    val notification = NotificationCompat.Builder(appCtx, RECOVERY_CHANNEL_ID)
                        .setSmallIcon(NotificationIconMode.STANDBY_SCAN_BOX.resolveSmallIconResId())
                        .setContentTitle(title)
                        .setContentText(content)
                        .setStyle(NotificationCompat.BigTextStyle().bigText(content))
                        .setOngoing(false)
                        .setAutoCancel(true)
                        .setOnlyAlertOnce(true)
                        .setSilent(true)
                        .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                        .setCategory(NotificationCompat.CATEGORY_STATUS)
                        .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                        .setTimeoutAfter(clampedTimeoutMs)
                        .setContentIntent(openAppPendingIntent)
                        .build()

                    nm.notify(RECOVERY_NOTIFICATION_ID, notification)
                    posted = true
                    if (!Build.FINGERPRINT.equals("robolectric", ignoreCase = true)) {
                        locator.engineScope.launch {
                            delay(clampedTimeoutMs + 400L)
                            if (lastAutoRecoveryNotifyElapsedMs == nowElapsed) {
                                runCatching { nm.cancel(RECOVERY_NOTIFICATION_ID) }
                            }
                        }
                    }
                }
            }

            if (posted || Build.FINGERPRINT.equals("robolectric", ignoreCase = true)) {
                lastAutoRecoveryNotifyElapsedMs = nowElapsed
            }

            synchronized(historyListLock) {
                recordedRecoveryNotifications.add(
                    AutoRecoveryNotificationEvent(
                        triggerSource = triggerSource,
                        title = title,
                        content = content,
                        recoveredCount = recoveredCount,
                        pendingCount = pendingCount,
                        timeoutMs = clampedTimeoutMs,
                        postedToOs = posted
                    )
                )
                while (recordedRecoveryNotifications.size > 100) {
                    recordedRecoveryNotifications.removeAt(0)
                }

                recordedNotifications.add(
                    TransferNotificationSnapshot(
                        notificationId = RECOVERY_NOTIFICATION_ID,
                        isCompletion = false,
                        title = title,
                        content = content,
                        completedFilesCount = recoveredCount,
                        remainingFilesCount = pendingCount,
                        overallProgressPercent = null,
                        iconMode = NotificationIconMode.STANDBY_SCAN_BOX,
                        smallIconResId = NotificationIconMode.STANDBY_SCAN_BOX.resolveSmallIconResId()
                    )
                )
                while (recordedNotifications.size > 200) {
                    recordedNotifications.removeAt(0)
                }
            }

            SystemDiagnosticTracker.record(
                appCtx,
                eventType = "PROCESS_RECOVERY",
                componentName = "AutoRecoveryNotifier",
                status = if (posted) "NOTIFIED" else "PERMISSION_SKIPPED",
                details = "Notifikasi sesaat auto-recovery (${clampedTimeoutMs}ms, trigger=$triggerSource, recovered=$recoveredCount, pending=$pendingCount)"
            )
            return posted
        }

        fun buildUploadNotification(
            context: Context,
            title: String,
            content: String,
            progressPercent: Int?,
            isOngoing: Boolean = true,
            indeterminate: Boolean = true,
            iconMode: NotificationIconMode = if (isOngoing) {
                NotificationIconMode.STANDBY_SCAN_BOX
            } else {
                NotificationIconMode.COMPLETED_BOX
            }
        ): Notification {
            ensureChannel(context)
            val openAppIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pendingIntentFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pendingIntent = PendingIntent.getActivity(context, 0, openAppIntent, pendingIntentFlags)

            val smallIcon = iconMode.resolveSmallIconResId()

            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(smallIcon)
                .setContentTitle(title)
                .setContentText(content)
                .setStyle(NotificationCompat.BigTextStyle().bigText(content))
                .setOngoing(isOngoing)
                .setAutoCancel(!isOngoing)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .setContentIntent(pendingIntent)

            if (isOngoing) {
                val dismissIntent = Intent(context.applicationContext, BootRecoveryReceiver::class.java).apply {
                    action = BootRecoveryReceiver.ACTION_NOTIFICATION_DISMISSED
                }
                val dismissPendingIntent = PendingIntent.getBroadcast(
                    context.applicationContext,
                    NOTIFICATION_ID,
                    dismissIntent,
                    pendingIntentFlags
                )
                builder.setDeleteIntent(dismissPendingIntent)

                if (iconMode == NotificationIconMode.UPLOADING_ANIMATED_UP ||
                    iconMode == NotificationIconMode.DOWNLOADING_ANIMATED_DOWN
                ) {
                    val pauseIntent = Intent(context.applicationContext, BackupForegroundService::class.java).apply {
                        action = ACTION_PAUSE_ALL_TRANSFERS
                    }
                    val pausePendingIntent = PendingIntent.getService(
                        context.applicationContext,
                        NOTIFICATION_ID + 1,
                        pauseIntent,
                        pendingIntentFlags
                    )
                    val cancelIntent = Intent(context.applicationContext, BackupForegroundService::class.java).apply {
                        action = ACTION_CANCEL_ALL_TRANSFERS
                    }
                    val cancelPendingIntent = PendingIntent.getService(
                        context.applicationContext,
                        NOTIFICATION_ID + 2,
                        cancelIntent,
                        pendingIntentFlags
                    )
                    builder.addAction(android.R.drawable.ic_media_pause, "Jeda", pausePendingIntent)
                    builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, "Batal", cancelPendingIntent)
                }

                if (progressPercent != null && progressPercent > 0) {
                    builder.setProgress(100, progressPercent.coerceIn(0, 100), false)
                } else if (indeterminate) {
                    builder.setProgress(100, 0, true)
                } else {
                    builder.setProgress(0, 0, false)
                }
            } else {
                builder.setProgress(0, 0, false)
            }
            val built = builder.build()
            if (isOngoing) {
                built.flags = built.flags or Notification.FLAG_ONGOING_EVENT or Notification.FLAG_NO_CLEAR
            }
            return built
        }

        /**
         * Memperbarui notifikasi progres yang sama (NOTIFICATION_ID = 4109) secara ter-throttle
         * agar tidak memicu ANR atau pembuatan notifikasi berulang.
         */
        fun updateProgressNotification(
            context: Context,
            title: String,
            content: String,
            completedFilesCount: Int,
            remainingFilesCount: Int,
            overallProgressPercent: Int?,
            forceUpdate: Boolean = false,
            iconMode: NotificationIconMode = NotificationIconMode.UPLOADING_ANIMATED_UP
        ) {
            val now = System.currentTimeMillis()
            val iconChanged = iconMode != lastNotifiedIconMode
            val countsChanged = completedFilesCount != lastNotifiedCompletedCount ||
                remainingFilesCount != lastNotifiedRemainingCount
            if (!forceUpdate && !countsChanged && !iconChanged && (now - lastProgressNotifyAtMs) < MIN_PROGRESS_NOTIFY_INTERVAL_MS) {
                return
            }
            lastProgressNotifyAtMs = now
            lastNotifiedCompletedCount = completedFilesCount
            lastNotifiedRemainingCount = remainingFilesCount
            lastNotifiedIconMode = iconMode

            val snapshot = TransferNotificationSnapshot(
                notificationId = NOTIFICATION_ID,
                isCompletion = false,
                title = title,
                content = content,
                completedFilesCount = completedFilesCount,
                remainingFilesCount = remainingFilesCount,
                overallProgressPercent = overallProgressPercent,
                iconMode = iconMode,
                smallIconResId = iconMode.resolveSmallIconResId(),
                timestampMillis = now
            )
            synchronized(historyListLock) {
                recordedNotifications.add(snapshot)
                while (recordedNotifications.size > 200) {
                    recordedNotifications.removeAt(0)
                }
            }

            runCatching {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
                if (!nm.areNotificationsEnabled()) return
                val notification = buildUploadNotification(
                    context = context,
                    title = title,
                    content = content,
                    progressPercent = overallProgressPercent,
                    isOngoing = true,
                    iconMode = iconMode
                )
                nm.notify(NOTIFICATION_ID, notification)
            }
        }

        /**
         * Menampilkan notifikasi penyelesaian saat seluruh pekerjaan terkait dalam sesi transfer selesai.
         */
        fun postCompletionNotification(
            context: Context,
            title: String,
            content: String,
            completedFilesCount: Int,
            failedFilesCount: Int = 0
        ) {
            val now = System.currentTimeMillis()
            lastNotifiedCompletedCount = -1
            lastNotifiedRemainingCount = -1
            lastNotifiedIconMode = null
            val snapshot = TransferNotificationSnapshot(
                notificationId = COMPLETION_NOTIFICATION_ID,
                isCompletion = true,
                title = title,
                content = content,
                completedFilesCount = completedFilesCount,
                remainingFilesCount = 0,
                overallProgressPercent = 100,
                iconMode = NotificationIconMode.COMPLETED_BOX,
                smallIconResId = NotificationIconMode.COMPLETED_BOX.resolveSmallIconResId(),
                timestampMillis = now
            )
            synchronized(historyListLock) {
                recordedNotifications.add(snapshot)
                while (recordedNotifications.size > 200) {
                    recordedNotifications.removeAt(0)
                }
            }

            runCatching {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
                if (!isServiceCurrentlyForeground) {
                    nm.cancel(NOTIFICATION_ID)
                }
                if (!nm.areNotificationsEnabled()) return
                val notification = buildUploadNotification(
                    context = context,
                    title = title,
                    content = content,
                    progressPercent = null,
                    isOngoing = false,
                    indeterminate = false,
                    iconMode = NotificationIconMode.COMPLETED_BOX
                )
                nm.notify(COMPLETION_NOTIFICATION_ID, notification)
            }
        }

        /**
         * Menghapus notifikasi penyelesaian unduhan/pratinjau dari bar notifikasi.
         */
        fun dismissCompletionNotification(context: Context) {
            runCatching {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.cancel(COMPLETION_NOTIFICATION_ID)
            }
        }

        /**
         * Memperbarui snapshot notifikasi ke mode Siaga tanpa pernah menyalakan Foreground Service idle.
         */
        fun enterStandbyMonitoringMode(context: Context) {
            val now = System.currentTimeMillis()
            val standbyTitle = STANDBY_NOTIFICATION_TITLE
            val standbyContent = STANDBY_NOTIFICATION_CONTENT
            val snapshot = TransferNotificationSnapshot(
                notificationId = NOTIFICATION_ID,
                isCompletion = false,
                title = standbyTitle,
                content = standbyContent,
                completedFilesCount = 0,
                remainingFilesCount = 0,
                overallProgressPercent = 0,
                iconMode = NotificationIconMode.STANDBY_SCAN_BOX,
                smallIconResId = NotificationIconMode.STANDBY_SCAN_BOX.resolveSmallIconResId(),
                timestampMillis = now
            )
            synchronized(historyListLock) {
                recordedNotifications.add(snapshot)
                while (recordedNotifications.size > 200) {
                    recordedNotifications.removeAt(0)
                }
            }

            runCatching {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
                if (!nm.areNotificationsEnabled()) return
                val standbyNotification = buildUploadNotification(
                    context = context,
                    title = standbyTitle,
                    content = standbyContent,
                    progressPercent = 0,
                    isOngoing = false,
                    indeterminate = false,
                    iconMode = NotificationIconMode.STANDBY_SCAN_BOX
                )
                nm.notify(NOTIFICATION_ID, standbyNotification)
            }
        }

        /**
         * Memeriksa apakah notifikasi transfer (NOTIFICATION_ID = 4109) saat ini masih aktif
         * di NotificationManager sistem operasi.
         */
        fun isStandbyNotificationActiveInSystem(context: Context): Boolean {
            return runCatching {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    nm.activeNotifications.any { it.id == NOTIFICATION_ID }
                } else {
                    recordedNotifications.any { !it.isCompletion && it.notificationId == NOTIFICATION_ID }
                }
            }.getOrDefault(false)
        }

        /**
         * Tahap 5: Memperbarui notifikasi progres jika sedang ada transfer aktif,
         * tetapi TIDAK PERNAH memulai Foreground Service idle saat tidak ada transfer aktif.
         */
        fun ensureStandbyNotificationActive(context: Context, forceRepost: Boolean = false): Boolean {
            val appCtx = context.applicationContext
            val locator = ServiceLocator.getInstance(appCtx)
            val autoEnabled = locator.preferences.getCachedSnapshot().autoBackupEnabled
            if (!autoEnabled) return false

            val hasActiveTransfers = locator.isOrchestratorInitialized &&
                locator.orchestrator.activeTransfersMapFlow.value.isNotEmpty()
            if (hasActiveTransfers) {
                locator.engineScope.launch {
                    runCatching {
                        locator.orchestrator.refreshAndroidTransferProgressNotification(forceUpdate = true)
                    }
                }
                return true
            }
            return isStandbyNotificationActiveInSystem(appCtx)
        }

        /**
         * Memulai Foreground Service khusus saat ada transfer antrean yang memenuhi syarat (eligible).
         * - Jika antrean kosong dan tidak ada download aktif (`checkEligibleWork = true`), service TIDAK dimulai
         *   dan mencatat `SERVICE_IDLE`.
         * - Mengembalikan true HANYA jika panggilan `startForegroundService` berhasil tanpa exception.
         * - Jika ditolak OS di background (Android 12–16), mencatat `SERVICE_START_FAILED` dan mendelegasikan ke WorkManager.
         */
        fun startQueueTransferService(
            context: Context,
            isManualTrigger: Boolean,
            isFromBootBroadcast: Boolean = false,
            triggerReason: String = if (isManualTrigger) "MANUAL_TRANSFER" else "AUTO_QUEUE_TRANSFER",
            checkEligibleWork: Boolean = true
        ): Boolean {
            val appCtx = context.applicationContext
            val locator = ServiceLocator.getInstance(appCtx)

            if (checkEligibleWork && isMainThreadOnDevice()) {
                locator.engineScope.launch {
                    runCatching {
                        startQueueTransferService(
                            context = appCtx,
                            isManualTrigger = isManualTrigger,
                            isFromBootBroadcast = isFromBootBroadcast,
                            triggerReason = triggerReason,
                            checkEligibleWork = true
                        )
                    }
                }
                return true
            }

            val pendingCount: Int
            val activeCount: Int
            val hasWork: Boolean
            if (checkEligibleWork) {
                val activeDownloadsOrUploads = locator.isOrchestratorInitialized &&
                    locator.orchestrator.hasActiveTransfersOrDownloads()
                val pendingList = runCatching {
                    kotlinx.coroutines.runBlocking(Dispatchers.IO) {
                        locator.dao.getPendingItemsForWorker()
                    }
                }.getOrDefault(emptyList())
                pendingCount = pendingList.size
                activeCount = if (locator.isOrchestratorInitialized) {
                    locator.orchestrator.activeTransfersMapFlow.value.size
                } else {
                    0
                }
                val now = System.currentTimeMillis()
                val anyEligiblePending = pendingList.any { item ->
                    when (item.status) {
                        com.example.data.db.JobStatus.PAUSED.name,
                        com.example.data.db.JobStatus.CANCELED.name,
                        com.example.data.db.JobStatus.COMPLETED.name,
                        com.example.data.db.JobStatus.RESTORED.name,
                        com.example.data.db.JobStatus.FAILED_PERMANENT.name -> false
                        com.example.data.db.JobStatus.RETRY_WAIT.name -> isManualTrigger || item.nextRetryAt == null || item.nextRetryAt <= now
                        else -> true
                    }
                }
                hasWork = activeDownloadsOrUploads || anyEligiblePending
                if (!hasWork) {
                    transitionLifecycleState(ServiceLifecycleState.IDLE)
                    SystemDiagnosticTracker.recordServiceLifecycle(
                        context = appCtx,
                        event = "SERVICE_IDLE",
                        startId = currentStartId,
                        trigger = triggerReason,
                        serviceStatus = ServiceLifecycleState.IDLE.name,
                        stopReason = "QUEUE_EMPTY_SKIP_START",
                        activeJobsCount = activeCount,
                        pendingJobsCount = pendingCount,
                        dbStatus = "EMPTY"
                    )
                    return false
                }
            } else {
                pendingCount = 0
                activeCount = 0
            }

            SystemDiagnosticTracker.recordServiceLifecycle(
                context = appCtx,
                event = "SERVICE_REQUESTED",
                startId = currentStartId,
                trigger = triggerReason,
                serviceStatus = ServiceLifecycleState.STARTING.name,
                stopReason = "NONE",
                activeJobsCount = activeCount,
                pendingJobsCount = pendingCount,
                dbStatus = if (pendingCount > 0) "QUEUED_$pendingCount" else "ACTIVE_TRANSFER"
            )
            SystemDiagnosticTracker.record(
                appCtx,
                eventType = "SERVICE_START_REQUESTED",
                componentName = "BackupForegroundService",
                status = "REQUESTED",
                details = "Permintaan memulai transfer antrean (manual=$isManualTrigger, boot=$isFromBootBroadcast, trigger=$triggerReason)"
            )

            if (isFromBootBroadcast && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val msg = "Android 14/15+ melarang memulai Foreground Service dataSync langsung dari BOOT_COMPLETED; mendelegasikan ke WorkManager."
                isServiceCurrentlyForeground = false
                lastStartErrorReason = msg
                transitionLifecycleState(ServiceLifecycleState.IDLE)
                recordDiagnostic(
                    status = ForegroundStartStatus.DELEGATED_TO_WORKMANAGER,
                    action = ACTION_START_QUEUE,
                    reason = msg
                )
                SystemDiagnosticTracker.recordServiceLifecycle(
                    context = appCtx,
                    event = "SERVICE_START_FAILED",
                    startId = currentStartId,
                    trigger = "BOOT_COMPLETED",
                    serviceStatus = "DELEGATED_TO_WORKMANAGER",
                    stopReason = msg,
                    exceptionClass = "BootCompletedFgsRestriction",
                    activeJobsCount = activeCount,
                    pendingJobsCount = pendingCount,
                    dbStatus = "DEFERRED_TO_WORKMANAGER"
                )
                BackupSyncWorker.enqueuePendingRecoveryWork(appCtx, triggerSource = "BOOT_DELEGATED_FGS")
                return false
            }

            return try {
                synchronized(startStopLock) {
                    rerunQueuePass = true
                    if (isManualTrigger) {
                        pendingManualTrigger = true
                    }
                    lastTriggerSource = triggerReason
                    transitionLifecycleState(ServiceLifecycleState.STARTING)
                }
                simulatedStartForegroundServiceFailure?.let { throw it }
                val intent = Intent(appCtx, BackupForegroundService::class.java).apply {
                    action = ACTION_START_QUEUE
                    putExtra(EXTRA_MANUAL_TRIGGER, isManualTrigger)
                    putExtra(EXTRA_TRIGGER_REASON, triggerReason)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    appCtx.startForegroundService(intent)
                } else {
                    appCtx.startService(intent)
                }
                true
            } catch (t: Throwable) {
                isServiceCurrentlyForeground = false
                transitionLifecycleState(ServiceLifecycleState.ERROR)
                val errReason = "${t.javaClass.simpleName}: ${t.message ?: "startForegroundService ditolak sistem"}"
                lastStartErrorReason = errReason
                recordDiagnostic(
                    status = ForegroundStartStatus.FAILED_START_FOREGROUND_SERVICE,
                    action = ACTION_START_QUEUE,
                    reason = errReason,
                    exceptionClass = t.javaClass.simpleName
                )
                SystemDiagnosticTracker.recordServiceLifecycle(
                    context = appCtx,
                    event = "SERVICE_START_FAILED",
                    startId = currentStartId,
                    trigger = triggerReason,
                    serviceStatus = ServiceLifecycleState.ERROR.name,
                    stopReason = errReason,
                    exceptionClass = t.javaClass.simpleName,
                    activeJobsCount = activeCount,
                    pendingJobsCount = pendingCount,
                    dbStatus = "FALLBACK_WORKMANAGER"
                )
                runCatching {
                    ServiceLocator.getInstance(appCtx).engineScope.launch {
                        runCatching {
                            ServiceLocator.getInstance(appCtx).logger.log(
                                level = "WARN",
                                category = "SERVICE",
                                title = "Gagal Memulai Foreground Service Transfer",
                                message = "Penyebab: $errReason. Mengalihkan eksekusi antrean ke WorkManager."
                            )
                        }
                    }
                }
                BackupSyncWorker.enqueuePendingRecoveryWork(appCtx, triggerSource = "FGS_START_REJECTED")
                false
            }
        }

        /**
         * Menyiapkan pemantauan latar belakang terpusat (Tahap 4 & 5):
         * - Mendaftarkan WorkManager Periodic Reconciliation (30 menit) & MediaStore ContentUri Trigger
         * - Mendaftarkan ContentObserver ketika proses aplikasi aktif
         * - TIDAK menyalakan Foreground Service jika tidak ada transfer aktif.
         */
        fun startStandbyWatchService(context: Context): Boolean {
            val appCtx = context.applicationContext
            val locator = ServiceLocator.getInstance(appCtx)
            val snap = locator.preferences.getOrHydrateCachedSnapshot()
            BackupSyncWorker.ensurePersistentSchedulesRegistered(
                context = appCtx,
                autoBackupEnabled = snap.autoBackupEnabled,
                policyMode = snap.networkPolicy,
                triggerSource = "STANDBY_WATCH_SERVICE"
            )
            if (snap.autoBackupEnabled) {
                val isRobolectric = Build.FINGERPRINT.equals("robolectric", ignoreCase = true)
                if (isRobolectric) {
                    locator.mediaScanner.registerObserversIfNeeded()
                } else {
                    locator.engineScope.launch {
                        runCatching { locator.mediaScanner.registerObserversIfNeeded() }
                    }
                }
                recordDiagnostic(
                    status = ForegroundStartStatus.DELEGATED_TO_WORKMANAGER,
                    action = ACTION_START_STANDBY_WATCH,
                    reason = "Pemantauan perubahan file menggunakan ContentObserver (proses hidup) & WorkManager ContentUriTrigger + Periodic 30m tanpa FGS permanen."
                )
            } else {
                BootRecoveryReceiver.cancelKeepAliveAlarm(appCtx)
                MediaTriggerJobService.cancelAllLegacySystemJobs(appCtx)
            }
            return true
        }

        /**
         * Dipanggil oleh `BackupAndRestoreOrchestrator` ketika suatu batch upload atau download selesai.
         * Jika tidak ada lagi pekerjaan transfer yang memenuhi syarat, menghentikan service dengan aman.
         */
        fun notifyTransferQueueDrained(context: Context, reason: String = "Seluruh antrean transfer selesai") {
            val appCtx = context.applicationContext
            val locator = ServiceLocator.getInstance(appCtx)
            if (isMainThreadOnDevice()) {
                locator.engineScope.launch {
                    runCatching { notifyTransferQueueDrained(appCtx, reason) }
                }
                return
            }
            val stillHasActive = locator.isOrchestratorInitialized && locator.orchestrator.hasActiveTransfersOrDownloads()
            if (stillHasActive) return
            val hasMoreEligible = runCatching {
                kotlinx.coroutines.runBlocking(Dispatchers.IO) {
                    locator.orchestrator.hasEligibleTransferWork(isManualTrigger = false)
                }
            }.getOrDefault(false)
            if (hasMoreEligible) return
            if (isServiceCurrentlyForeground || currentLifecycleState in setOf(
                    ServiceLifecycleState.STARTING,
                    ServiceLifecycleState.FOREGROUND_ACTIVE,
                    ServiceLifecycleState.TRANSFER_RUNNING,
                    ServiceLifecycleState.RECOVERING
                )
            ) {
                stopQueueTransferService(appCtx, reason = reason)
            }
        }

        fun stopQueueTransferService(context: Context, reason: String = "Antrean transfer selesai atau dihentikan pengguna") {
            val appCtx = context.applicationContext
            val startIdSnap: Int
            val durationMs = currentServiceDurationMs()
            synchronized(startStopLock) {
                startIdSnap = currentStartId
                rerunQueuePass = false
                pendingManualTrigger = false
                transitionLifecycleState(ServiceLifecycleState.IDLE)
                transitionLifecycleState(ServiceLifecycleState.STOPPING)
                isServiceCurrentlyForeground = false
                lastStartStatus = ForegroundStartStatus.STOPPED_NORMALLY
            }
            SystemDiagnosticTracker.recordServiceLifecycle(
                context = appCtx,
                event = "SERVICE_IDLE",
                startId = startIdSnap,
                trigger = "stopQueueTransferService",
                serviceStatus = ServiceLifecycleState.IDLE.name,
                stopReason = reason,
                activeJobsCount = 0,
                pendingJobsCount = 0,
                dbStatus = "IDLE",
                serviceDurationMs = durationMs
            )
            SystemDiagnosticTracker.recordServiceLifecycle(
                context = appCtx,
                event = "SERVICE_STOP_REQUESTED",
                startId = startIdSnap,
                trigger = "stopQueueTransferService",
                serviceStatus = ServiceLifecycleState.STOPPING.name,
                stopReason = reason,
                activeJobsCount = 0,
                pendingJobsCount = 0,
                dbStatus = "STOPPING",
                serviceDurationMs = durationMs
            )
            SystemDiagnosticTracker.recordMemorySnapshot(
                context = appCtx,
                stage = "FGS_STOP_NORMAL",
                componentName = "BackupForegroundService"
            )
            SystemDiagnosticTracker.record(
                appCtx,
                eventType = "BACKGROUND_SERVICE_STATE",
                componentName = "BackupForegroundService",
                status = "STOP_REQUESTED",
                details = reason
            )
            val liveService = activeServiceInstance
            runCatching {
                liveService?.stopForegroundCompat(removeNotification = true)
                appCtx.stopService(Intent(appCtx, BackupForegroundService::class.java))
                val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.cancel(NOTIFICATION_ID)
            }
            synchronized(startStopLock) {
                transitionLifecycleState(ServiceLifecycleState.STOPPED)
            }
            SystemDiagnosticTracker.recordServiceLifecycle(
                context = appCtx,
                event = "SERVICE_STOPPED",
                startId = startIdSnap,
                trigger = "stopQueueTransferService",
                serviceStatus = ServiceLifecycleState.STOPPED.name,
                stopReason = reason,
                activeJobsCount = 0,
                pendingJobsCount = 0,
                dbStatus = "STOPPED",
                serviceDurationMs = durationMs
            )
        }
    }
}

/**
 * Kompatibilitas JobService legacy:
 * Pada Tahap 4 (Background Scheduler Consolidation), seluruh penjadwalan persisten
 * (MediaStore ContentUriTrigger, Periodic Reconciliation 30 menit, SAF Reconciliation, dan Pending Queue Recovery)
 * telah dikonsolidasikan sepenuhnya ke WorkManager agar tidak ada duplikasi pemindaian
 * atau rolling heartbeat 45 detik yang membangunkan proses aplikasi terus-menerus.
 *
 * Jika terdapat job lama yang masih tersisa dari versi sebelumnya, kelas ini membatalkan
 * seluruh job JobScheduler manual dan mendelegasikannya ke WorkManager secara aman.
 */
class MediaTriggerJobService : JobService() {

    override fun onStartJob(params: JobParameters?): Boolean {
        val appCtx = applicationContext
        val jobId = params?.jobId ?: JOB_ID_MEDIA_CONTENT_TRIGGER
        val triggeredUris = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            params?.triggeredContentUris?.toList().orEmpty()
        } else {
            emptyList()
        }

        cancelAllLegacySystemJobs(appCtx)
        SystemDiagnosticTracker.recordSchedulerEvent(
            context = appCtx,
            eventType = "SCHEDULER_DUPLICATE_PREVENTED",
            uniqueWorkName = "LEGACY_JOB_$jobId",
            workId = jobId.toString(),
            schedulerType = "LEGACY_JOB_SCHEDULER",
            triggerSource = "MediaTriggerJobService.onStartJob",
            workState = "CANCELLED",
            resultStatus = "MIGRATED_TO_WORK_MANAGER",
            extraDetails = "Legacy JobId=$jobId dibatalkan dan didelegasikan ke WorkManager (triggeredUris=${triggeredUris.size})"
        )

        val snap = ServiceLocator.getInstance(appCtx).preferences.getCachedSnapshot()
        if (snap.autoBackupEnabled) {
            BackupSyncWorker.ensurePersistentSchedulesRegistered(
                context = appCtx,
                autoBackupEnabled = true,
                policyMode = snap.networkPolicy,
                triggerSource = "LEGACY_JOB_MIGRATION"
            )
            if (triggeredUris.isNotEmpty()) {
                BackupSyncWorker.enqueueMediaEventScan(
                    context = appCtx,
                    changedUris = triggeredUris,
                    triggerSource = "LEGACY_JOB_SCHEDULER"
                )
            }
        }
        jobFinished(params, false)
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        cancelAllLegacySystemJobs(applicationContext)
        return false
    }

    companion object {
        const val JOB_ID_MEDIA_CONTENT_TRIGGER = 4111
        const val JOB_ID_PERSISTED_BOOT_HEARTBEAT = 4112
        const val JOB_ID_IMMEDIATE_ONE_SHOT = 4113
        const val JOB_ID_ROLLING_HEARTBEAT = 4115

        private val LEGACY_JOB_IDS = intArrayOf(
            JOB_ID_MEDIA_CONTENT_TRIGGER,
            JOB_ID_PERSISTED_BOOT_HEARTBEAT,
            JOB_ID_IMMEDIATE_ONE_SHOT,
            JOB_ID_ROLLING_HEARTBEAT
        )

        fun cancelAllLegacySystemJobs(context: Context): Int {
            return runCatching {
                val appCtx = context.applicationContext
                val scheduler = appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return 0
                var cancelled = 0
                val pendingIds = scheduler.allPendingJobs.map { it.id }.toSet()
                for (id in LEGACY_JOB_IDS) {
                    if (id in pendingIds) {
                        scheduler.cancel(id)
                        cancelled++
                    } else {
                        scheduler.cancel(id)
                    }
                }
                if (cancelled > 0) {
                    SystemDiagnosticTracker.recordSchedulerEvent(
                        context = appCtx,
                        eventType = "SCHEDULER_CANCELLED",
                        uniqueWorkName = "LEGACY_JOB_SCHEDULER_ALL",
                        workId = LEGACY_JOB_IDS.joinToString(","),
                        schedulerType = "LEGACY_JOB_SCHEDULER",
                        triggerSource = "cancelAllLegacySystemJobs",
                        workState = "CANCELLED",
                        resultStatus = "CANCELLED",
                        extraDetails = "Membatalkan $cancelled job JobScheduler duplikat"
                    )
                }
                cancelled
            }.getOrDefault(0)
        }

        fun hasAnyLegacyPendingJobs(context: Context): Boolean {
            return runCatching {
                val appCtx = context.applicationContext
                val scheduler = appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return false
                scheduler.allPendingJobs.any { it.id in LEGACY_JOB_IDS }
            }.getOrDefault(false)
        }

        fun scheduleAllSystemJobs(
            context: Context,
            autoBackupEnabled: Boolean,
            forceReschedule: Boolean = false
        ) {
            val appCtx = context.applicationContext
            cancelAllLegacySystemJobs(appCtx)
            BootRecoveryReceiver.cancelKeepAliveAlarm(appCtx)
            SystemDiagnosticTracker.recordSchedulerEvent(
                context = appCtx,
                eventType = "SCHEDULER_DUPLICATE_PREVENTED",
                uniqueWorkName = "LEGACY_JOB_SCHEDULER_SUITE",
                workId = "4111,4112,4113,4115",
                schedulerType = "LEGACY_JOB_SCHEDULER",
                triggerSource = "scheduleAllSystemJobs(force=$forceReschedule)",
                workState = "SUPPRESSED",
                resultStatus = "DELEGATED_TO_WORK_MANAGER",
                extraDetails = "JobScheduler manual dinonaktifkan pada Tahap 4; menggunakan WorkManager sebagai pengelola utama"
            )
            val snap = ServiceLocator.getInstance(appCtx).preferences.getCachedSnapshot()
            BackupSyncWorker.ensurePersistentSchedulesRegistered(
                context = appCtx,
                autoBackupEnabled = autoBackupEnabled,
                policyMode = snap.networkPolicy,
                forceUpdate = false,
                triggerSource = "MediaTriggerJobService.scheduleAllSystemJobs"
            )
        }

        fun scheduleRollingHeartbeatJob(
            context: Context,
            autoBackupEnabled: Boolean = true,
            delayMs: Long = 45_000L,
            forceReschedule: Boolean = false
        ) {
            val appCtx = context.applicationContext
            cancelAllLegacySystemJobs(appCtx)
            SystemDiagnosticTracker.recordSchedulerEvent(
                context = appCtx,
                eventType = "SCHEDULER_DUPLICATE_PREVENTED",
                uniqueWorkName = "JOB_ID_ROLLING_HEARTBEAT",
                workId = JOB_ID_ROLLING_HEARTBEAT.toString(),
                schedulerType = "LEGACY_JOB_SCHEDULER",
                triggerSource = "scheduleRollingHeartbeatJob(delayMs=$delayMs)",
                workState = "SUPPRESSED",
                resultStatus = "HEARTBEAT_DISABLED",
                extraDetails = "Rolling heartbeat 45 detik dinonaktifkan pada Tahap 4"
            )
        }

        fun scheduleImmediateOneShotJob(context: Context) {
            val appCtx = context.applicationContext
            cancelAllLegacySystemJobs(appCtx)
            SystemDiagnosticTracker.recordSchedulerEvent(
                context = appCtx,
                eventType = "SCHEDULER_DUPLICATE_PREVENTED",
                uniqueWorkName = "JOB_ID_IMMEDIATE_ONE_SHOT",
                workId = JOB_ID_IMMEDIATE_ONE_SHOT.toString(),
                schedulerType = "LEGACY_JOB_SCHEDULER",
                triggerSource = "scheduleImmediateOneShotJob",
                workState = "SUPPRESSED",
                resultStatus = "DELEGATED_TO_WORK_MANAGER"
            )
            BackupSyncWorker.enqueuePendingRecoveryWork(appCtx, triggerSource = "LEGACY_IMMEDIATE_ONE_SHOT")
        }

        fun scheduleMediaTriggerJob(
            context: Context,
            autoBackupEnabled: Boolean = true,
            forceReschedule: Boolean = false
        ) {
            val appCtx = context.applicationContext
            cancelAllLegacySystemJobs(appCtx)
            SystemDiagnosticTracker.recordSchedulerEvent(
                context = appCtx,
                eventType = "SCHEDULER_DUPLICATE_PREVENTED",
                uniqueWorkName = "JOB_ID_MEDIA_CONTENT_TRIGGER",
                workId = JOB_ID_MEDIA_CONTENT_TRIGGER.toString(),
                schedulerType = "LEGACY_JOB_SCHEDULER",
                triggerSource = "scheduleMediaTriggerJob(force=$forceReschedule)",
                workState = "SUPPRESSED",
                resultStatus = "DELEGATED_TO_WORK_MANAGER"
            )
            if (autoBackupEnabled) {
                val snap = ServiceLocator.getInstance(appCtx).preferences.getCachedSnapshot()
                BackupSyncWorker.scheduleMediaContentTriggerWork(
                    context = appCtx,
                    autoBackupEnabled = true,
                    policyMode = snap.networkPolicy,
                    rearmAfterTriggerCompletion = false
                )
            }
        }

        fun schedulePersistedBootHeartbeatJob(context: Context, autoBackupEnabled: Boolean) {
            val appCtx = context.applicationContext
            cancelAllLegacySystemJobs(appCtx)
            SystemDiagnosticTracker.recordSchedulerEvent(
                context = appCtx,
                eventType = "SCHEDULER_DUPLICATE_PREVENTED",
                uniqueWorkName = "JOB_ID_PERSISTED_BOOT_HEARTBEAT",
                workId = JOB_ID_PERSISTED_BOOT_HEARTBEAT.toString(),
                schedulerType = "LEGACY_JOB_SCHEDULER",
                triggerSource = "schedulePersistedBootHeartbeatJob",
                workState = "SUPPRESSED",
                resultStatus = "DELEGATED_TO_WORK_MANAGER"
            )
        }
    }
}

/**
 * Worker 1 (`WORK_MEDIA_EVENT`):
 * Menangani deteksi perubahan MediaStore berbasis `ContentUriTrigger` (dan one-time media event).
 * - TIDAK memerlukan constraint jaringan (pemindaian lokal & penyisipan ke Room berjalan meskipun offline).
 * - Hanya menjalankan incremental MediaStore scan (`requestMediaScan`) melalui `ScanCoordinator`
 *   serta menguras (drain) dirty state yang masuk selama worker sedang aktif di bawah `ExistingWorkPolicy.KEEP`.
 * - Jika ada kandidat baru yang masuk antrean Room, memicu `WORK_PENDING_RECOVERY` (`BackupSyncWorker`)
 *   yang memiliki constraint jaringan sesuai kebijakan pengguna.
 */
class MediaContentTriggerWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val notification = buildForegroundNotification(applicationContext)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                BackupForegroundService.NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            ForegroundInfo(BackupForegroundService.NOTIFICATION_ID, notification)
        }
    }

    companion object {
        internal fun buildForegroundNotification(context: Context): Notification {
            return BackupForegroundService.buildUploadNotification(
                context = context,
                title = "Memeriksa File Baru",
                content = "Memeriksa file terbaru untuk Auto Backup...",
                progressPercent = null,
                iconMode = NotificationIconMode.STANDBY_SCAN_BOX
            )
        }
    }

    override suspend fun doWork(): Result {
        val triggeredUris = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            triggeredContentUris.toList()
        } else {
            emptyList()
        }
        val inputUris = inputData.getStringArray(BackupSyncWorker.KEY_CHANGED_URIS)
            ?.mapNotNull { raw -> runCatching { android.net.Uri.parse(raw) }.getOrNull() }
            .orEmpty()
        val combinedUris = (triggeredUris + inputUris).distinct()
        val triggerSrc = inputData.getString(BackupSyncWorker.KEY_TRIGGER_SOURCE) ?: "CONTENT_URI_TRIGGER"
        val pendingAttempt = inputData.getInt(BackupSyncWorker.KEY_PENDING_WRITE_ATTEMPT, -1)
        val isTriggerWork = BackupSyncWorker.WORK_MEDIA_EVENT in tags &&
            BackupSyncWorker.WORK_MEDIA_IMMEDIATE_SCAN !in tags

        return BackupSyncWorker.executeMediaEventWorkerPass(
            context = applicationContext,
            workId = id.toString(),
            runAttemptCount = runAttemptCount,
            triggeredUris = combinedUris,
            triggerSource = triggerSrc,
            pendingWriteAttempt = pendingAttempt,
            isContentUriTriggerWork = isTriggerWork,
            runUploadsInline = true,
            onBeforeInlineUpload = {
                if (!BackupForegroundService.isWithinDataSyncTimeoutCooldown()) {
                    runCatching { setForeground(getForegroundInfo()) }
                }
            }
        )
    }
}

/**
 * Worker 2 (`WORK_PERIODIC_RECONCILIATION`):
 * Menjalankan rekonsiliasi inkremental berkala (setiap 30 menit) untuk MediaStore dan SAF.
 * - TIDAK memerlukan constraint jaringan agar deteksi file yang terlewat saat proses mati/doze
 *   tetap masuk ke antrean Room meskipun perangkat sedang offline.
 * - Hanya memicu worker upload (`WORK_PENDING_RECOVERY`) apabila ditemukan item yang menunggu diunggah.
 */
class PeriodicReconciliationWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val triggerSrc = inputData.getString(BackupSyncWorker.KEY_TRIGGER_SOURCE) ?: "PERIODIC_30M"
        return BackupSyncWorker.executePeriodicReconciliationWorkerPass(
            context = applicationContext,
            workId = id.toString(),
            runAttemptCount = runAttemptCount,
            triggerSource = triggerSrc,
            runUploadsInline = true
        )
    }
}

/**
 * Worker 3 (`WORK_SAF_RECONCILIATION`):
 * Menjalankan rekonsiliasi inkremental khusus folder SAF melalui `ScanCoordinator`.
 * - TIDAK memerlukan constraint jaringan (operasi metadata dokumen lokal).
 * - Menguras seluruh dirty SAF tree URI yang masuk saat worker sedang berjalan dengan `ExistingWorkPolicy.KEEP`.
 */
class SafReconciliationWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val notification = BackupForegroundService.buildUploadNotification(
            context = applicationContext,
            title = "Memeriksa Folder Terpantau",
            content = "Menyelaraskan perubahan folder SAF...",
            progressPercent = null,
            iconMode = NotificationIconMode.STANDBY_SCAN_BOX
        )
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                BackupForegroundService.NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            ForegroundInfo(BackupForegroundService.NOTIFICATION_ID, notification)
        }
    }

    override suspend fun doWork(): Result {
        val explicitTreeUri = inputData.getString(BackupSyncWorker.KEY_SAF_TREE_URI)
            ?.takeIf { it.isNotBlank() }
            ?.let { raw -> runCatching { android.net.Uri.parse(raw) }.getOrNull() }
        val triggerSrc = inputData.getString(BackupSyncWorker.KEY_TRIGGER_SOURCE) ?: "SAF_RECONCILIATION"
        return BackupSyncWorker.executeSafReconciliationWorkerPass(
            context = applicationContext,
            workId = id.toString(),
            runAttemptCount = runAttemptCount,
            explicitTreeUri = explicitTreeUri,
            triggerSource = triggerSrc
        )
    }
}

/**
 * Worker 4 (`WORK_PENDING_RECOVERY` / `UNIQUE_IMMEDIATE_WORK`):
 * Pengelola utama pemulihan antrean & eksekusi upload di background menggunakan WorkManager.
 * Memisahkan proses pemindaian lokal (tanpa syarat internet) dari proses pengunggahan ke Telegram
 * (mengikuti `NetworkPolicyMode` pengguna).
 */
class BackupSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val notification = buildForegroundNotification(applicationContext)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                BackupForegroundService.NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            ForegroundInfo(BackupForegroundService.NOTIFICATION_ID, notification)
        }
    }

    override suspend fun doWork(): Result {
        val triggerSrc = inputData.getString(KEY_TRIGGER_SOURCE) ?: "PENDING_RECOVERY_QUEUE"
        val locator = ServiceLocator.getInstance(applicationContext)
        val snap = runCatching { locator.preferences.getSnapshot() }.getOrElse { locator.preferences.getCachedSnapshot() }
        val hasEligibleTransfer = snap.autoBackupEnabled &&
            runCatching { locator.orchestrator.hasEligibleTransferWork(isManualTrigger = false) }.getOrDefault(false)
        val netAllowed = if (hasEligibleTransfer) {
            runCatching {
                locator.networkPolicyManager.evaluateUploadAllowed(
                    settings = snap,
                    fileSizeBytes = 0L,
                    isManualTrigger = false
                ) is com.example.network.PolicyCheckResult.Allowed
            }.getOrDefault(false)
        } else {
            false
        }
        if (hasEligibleTransfer && netAllowed && !BackupForegroundService.isWithinDataSyncTimeoutCooldown()) {
            runCatching { setForeground(getForegroundInfo()) }.onFailure { err ->
                BackupForegroundService.recordDiagnostic(
                    status = ForegroundStartStatus.DELEGATED_TO_WORKMANAGER,
                    action = "BackupSyncWorker.setForeground",
                    reason = "Worker berjalan di latar belakang standar (${err.javaClass.simpleName}: ${err.message})",
                    exceptionClass = err.javaClass.simpleName
                )
            }
        }
        return executePendingRecoveryWorkerPass(
            context = applicationContext,
            workId = id.toString(),
            runAttemptCount = runAttemptCount,
            triggerSource = triggerSrc
        )
    }

    companion object {
        internal fun buildForegroundNotification(context: Context): Notification {
            return BackupForegroundService.buildUploadNotification(
                context = context,
                title = "Memproses Antrean Backup",
                content = "Memeriksa & menyiapkan antrean Auto Backup...",
                progressPercent = null,
                iconMode = NotificationIconMode.STANDBY_SCAN_BOX
            )
        }

        // Nama Unique Work Kanonis (Tahap 4 — Background Scheduler Consolidation)
        const val WORK_MEDIA_EVENT = "gfar_telegram_media_content_trigger"
        const val WORK_MEDIA_IMMEDIATE_SCAN = "gfar_telegram_media_immediate_scan"
        const val WORK_PERIODIC_RECONCILIATION = "gfar_telegram_periodic_reconcile"
        const val WORK_SAF_RECONCILIATION = "gfar_telegram_saf_reconcile"
        const val WORK_PENDING_RECOVERY = "gfar_telegram_immediate_queue"
        const val TAG_IS_PENDING_FOLLOWUP_DELAYED = "gfar_telegram_is_pending_followup_delayed"

        // Alias kompatibilitas dengan kode yang sudah ada
        const val UNIQUE_MEDIA_TRIGGER_WORK = WORK_MEDIA_EVENT
        const val UNIQUE_PERIODIC_WORK = WORK_PERIODIC_RECONCILIATION
        const val UNIQUE_IMMEDIATE_WORK = WORK_PENDING_RECOVERY

        // Interval rekonsiliasi berkala >= 15 menit (30 menit sesuai desain Tahap 4)
        const val PERIODIC_RECONCILIATION_INTERVAL_MINUTES = 30L
        const val PERIODIC_RECONCILIATION_FLEX_MINUTES = 10L
        const val MAX_TRANSIENT_RETRY_ATTEMPTS = 5
        private const val MAX_DIRTY_DRAIN_ITERATIONS = 3
        private const val MAX_PENDING_WRITE_FOLLOWUP_ATTEMPTS = 5

        const val KEY_TRIGGER_SOURCE = "key_trigger_source"
        const val KEY_CHANGED_URIS = "key_changed_uris"
        const val KEY_SAF_TREE_URI = "key_saf_tree_uri"
        const val KEY_PENDING_WRITE_ATTEMPT = "key_pending_write_attempt"

        // Dirty-state atomik untuk menangani event baru yang datang saat worker sedang RUNNING dengan kebijakan KEEP
        private val dirtyMediaEventFlag = java.util.concurrent.atomic.AtomicBoolean(false)
        private val dirtyQueueRerunFlag = java.util.concurrent.atomic.AtomicBoolean(false)
        private val dirtyMediaEventGeneration = java.util.concurrent.atomic.AtomicLong(0L)
        private val pendingDirtyMediaUris = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        private val pendingDirtySafTreeUris = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        private val activeWorkerNames = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

        @Volatile
        private var lastRegisteredPeriodicConfigSignature: String? = null

        @Volatile
        var simulatedWorkerFailureProvider: ((uniqueWorkName: String, runAttemptCount: Int) -> Throwable?)? = null

        fun resetSchedulerStateForTesting(context: Context? = null) {
            dirtyMediaEventFlag.set(false)
            dirtyQueueRerunFlag.set(false)
            dirtyMediaEventGeneration.set(0L)
            pendingDirtyMediaUris.clear()
            pendingDirtySafTreeUris.clear()
            activeWorkerNames.clear()
            lastRegisteredPeriodicConfigSignature = null
            simulatedWorkerFailureProvider = null
            if (context != null) {
                runCatching {
                    val wm = getWorkManagerSafe(context)
                    wm.cancelUniqueWork(WORK_MEDIA_EVENT).result.get(2, java.util.concurrent.TimeUnit.SECONDS)
                    wm.cancelUniqueWork(WORK_MEDIA_IMMEDIATE_SCAN).result.get(2, java.util.concurrent.TimeUnit.SECONDS)
                    wm.cancelUniqueWork(WORK_PERIODIC_RECONCILIATION).result.get(2, java.util.concurrent.TimeUnit.SECONDS)
                    wm.cancelUniqueWork(WORK_SAF_RECONCILIATION).result.get(2, java.util.concurrent.TimeUnit.SECONDS)
                    wm.cancelUniqueWork(WORK_PENDING_RECOVERY).result.get(2, java.util.concurrent.TimeUnit.SECONDS)
                    wm.cancelAllWork().result.get(2, java.util.concurrent.TimeUnit.SECONDS)
                    wm.pruneWork().result.get(2, java.util.concurrent.TimeUnit.SECONDS)
                }
                runCatching {
                    context.applicationContext
                        .getSharedPreferences("backup_worker_deep_sweep_prefs", Context.MODE_PRIVATE)
                        .edit()
                        .clear()
                        .apply()
                }
                MediaTriggerJobService.cancelAllLegacySystemJobs(context)
                BootRecoveryReceiver.cancelKeepAliveAlarm(context)
            }
        }

        fun getWorkManagerSafe(context: Context): WorkManager {
            val appCtx = context.applicationContext
            return try {
                WorkManager.getInstance(appCtx)
            } catch (_: Throwable) {
                runCatching {
                    val config = androidx.work.Configuration.Builder()
                        .setMinimumLoggingLevel(android.util.Log.INFO)
                        .build()
                    WorkManager.initialize(appCtx, config)
                }
                WorkManager.getInstance(appCtx)
            }
        }

        fun resetSchedulerTrackingForTesting(context: Context? = null) {
            resetSchedulerStateForTesting(context)
        }

        fun hasDirtyMediaEventPending(): Boolean {
            return dirtyMediaEventFlag.get() || pendingDirtyMediaUris.isNotEmpty()
        }

        fun isWorkerCurrentlyActiveInMemory(uniqueWorkName: String): Boolean {
            return uniqueWorkName in activeWorkerNames
        }

        fun isAnyWorkerRunningInMemory(): Boolean {
            return activeWorkerNames.isNotEmpty()
        }

        /**
         * Menandai perubahan MediaStore baru secara atomik & persisten agar jika worker sedang berjalan
         * di bawah `ExistingWorkPolicy.KEEP`, event baru tidak hilang dan langsung dikuras (drain)
         * sebelum worker selesai atau pada rekonsiliasi berikutnya.
         */
        fun markMediaEventDirty(
            context: Context,
            changedUris: Collection<android.net.Uri> = emptyList(),
            triggerSource: String = "CONTENT_OBSERVER"
        ) {
            val appCtx = context.applicationContext
            dirtyMediaEventFlag.set(true)
            dirtyMediaEventGeneration.incrementAndGet()
            for (uri in changedUris) {
                val s = uri.toString()
                if (s.isNotBlank() && pendingDirtyMediaUris.size < 500) {
                    pendingDirtyMediaUris.add(s)
                }
            }
            val locator = ServiceLocator.getInstance(appCtx)
            val snapshotUris = pendingDirtyMediaUris.toSet()
            locator.engineScope.launch {
                runCatching {
                    locator.preferences.setPersistedDirtyMediaEvent(true)
                    if (snapshotUris.isNotEmpty()) {
                        val existing = locator.preferences.getPersistedPendingMediaUris()
                        locator.preferences.updatePersistedPendingMediaUris(existing + snapshotUris)
                    }
                }
            }
            SystemDiagnosticTracker.recordSchedulerEvent(
                context = appCtx,
                eventType = "SCHEDULER_TRIGGERED",
                uniqueWorkName = WORK_MEDIA_EVENT,
                workId = "dirty_gen_${dirtyMediaEventGeneration.get()}",
                schedulerType = "DIRTY_STATE_TRACKER",
                triggerSource = triggerSource,
                workState = if (isWorkerCurrentlyActiveInMemory(WORK_MEDIA_EVENT)) "RUNNING_DIRTY_MARKED" else "DIRTY_MARKED",
                resultStatus = "DIRTY_RECORDED",
                extraDetails = "changedUris=${changedUris.size} pendingTotal=${pendingDirtyMediaUris.size}"
            )
        }

        fun markSafEventDirty(
            context: Context,
            treeUris: Collection<android.net.Uri> = emptyList(),
            triggerSource: String = "SAF_EVENT"
        ) {
            val appCtx = context.applicationContext
            for (uri in treeUris) {
                val s = uri.toString()
                if (s.isNotBlank() && pendingDirtySafTreeUris.size < 200) {
                    pendingDirtySafTreeUris.add(s)
                }
            }
            if (treeUris.isEmpty()) {
                pendingDirtySafTreeUris.add("__ALL_ENABLED_SAF__")
            }
            val snapshotTrees = pendingDirtySafTreeUris.toSet()
            val locator = ServiceLocator.getInstance(appCtx)
            locator.engineScope.launch {
                runCatching {
                    val existing = locator.preferences.getPersistedDirtySafTrees()
                    locator.preferences.updatePersistedDirtySafTrees(existing + snapshotTrees)
                }
            }
            SystemDiagnosticTracker.recordSchedulerEvent(
                context = appCtx,
                eventType = "SCHEDULER_TRIGGERED",
                uniqueWorkName = WORK_SAF_RECONCILIATION,
                workId = "saf_dirty_${snapshotTrees.size}",
                schedulerType = "DIRTY_STATE_TRACKER",
                triggerSource = triggerSource,
                workState = if (isWorkerCurrentlyActiveInMemory(WORK_SAF_RECONCILIATION)) "RUNNING_DIRTY_MARKED" else "DIRTY_MARKED",
                resultStatus = "DIRTY_RECORDED",
                extraDetails = "safTrees=${snapshotTrees.size}"
            )
        }

        suspend fun hasPendingDirtyEvents(context: Context): Boolean {
            if (dirtyMediaEventFlag.get() || pendingDirtyMediaUris.isNotEmpty() || pendingDirtySafTreeUris.isNotEmpty()) {
                return true
            }
            val prefs = ServiceLocator.getInstance(context.applicationContext).preferences
            return prefs.getPersistedDirtyMediaEvent() ||
                prefs.getPersistedPendingMediaUris().isNotEmpty() ||
                prefs.getPersistedDirtySafTrees().isNotEmpty()
        }

        private suspend fun takeAndClearDirtyMediaBatch(
            context: Context,
            initialUris: List<android.net.Uri> = emptyList()
        ): Pair<Boolean, List<android.net.Uri>> {
            val appCtx = context.applicationContext
            val prefs = ServiceLocator.getInstance(appCtx).preferences
            val wasDirtyInMem = dirtyMediaEventFlag.getAndSet(false)
            val memUris = mutableListOf<String>()
            val iterator = pendingDirtyMediaUris.iterator()
            while (iterator.hasNext()) {
                val item = iterator.next()
                memUris.add(item)
                iterator.remove()
            }
            val persistedDirty = runCatching { prefs.getPersistedDirtyMediaEvent() }.getOrDefault(false)
            val persistedUris = runCatching { prefs.getPersistedPendingMediaUris() }.getOrDefault(emptySet())
            if (persistedDirty) {
                runCatching { prefs.setPersistedDirtyMediaEvent(false) }
            }
            if (persistedUris.isNotEmpty()) {
                runCatching { prefs.updatePersistedPendingMediaUris(emptySet()) }
            }
            val mergedUris = LinkedHashSet<android.net.Uri>()
            mergedUris.addAll(initialUris)
            for (raw in memUris) {
                runCatching { android.net.Uri.parse(raw) }.getOrNull()?.let { mergedUris.add(it) }
            }
            for (raw in persistedUris) {
                runCatching { android.net.Uri.parse(raw) }.getOrNull()?.let { mergedUris.add(it) }
            }
            val hadAnyWork = wasDirtyInMem || persistedDirty || mergedUris.isNotEmpty()
            return hadAnyWork to mergedUris.toList()
        }

        private suspend fun takeAndClearDirtySafTrees(
            context: Context,
            explicitTreeUri: android.net.Uri? = null
        ): Set<String> {
            val appCtx = context.applicationContext
            val prefs = ServiceLocator.getInstance(appCtx).preferences
            val taken = LinkedHashSet<String>()
            if (explicitTreeUri != null) {
                taken.add(explicitTreeUri.toString())
            }
            val it = pendingDirtySafTreeUris.iterator()
            while (it.hasNext()) {
                val raw = it.next()
                taken.add(raw)
                it.remove()
            }
            val persisted = runCatching { prefs.getPersistedDirtySafTrees() }.getOrDefault(emptySet())
            if (persisted.isNotEmpty()) {
                taken.addAll(persisted)
                runCatching { prefs.updatePersistedDirtySafTrees(emptySet()) }
            }
            return taken
        }

        /**
         * Mengklasifikasikan kegagalan Worker menjadi TRANSIENT (perlu `Result.retry()` dengan backoff)
         * vs PERMANENT (harus `Result.failure()` dan dicatat jelas tanpa retry tak terbatas).
         */
        fun isTransientWorkerError(t: Throwable): Boolean {
            if (t is kotlinx.coroutines.CancellationException) return true
            if (t is java.io.IOException ||
                t is java.net.SocketTimeoutException ||
                t is java.net.UnknownHostException ||
                t is java.net.ConnectException ||
                t is android.database.sqlite.SQLiteDatabaseLockedException ||
                t is android.database.sqlite.SQLiteException
            ) {
                return true
            }
            if (t is SecurityException || t is IllegalArgumentException) {
                return false
            }
            val msg = (t.message ?: "").lowercase()
            if (msg.contains("security") ||
                msg.contains("permission") ||
                msg.contains("revoked") ||
                msg.contains("permanent") ||
                msg.contains("unauthorized") ||
                msg.contains("bot not configured") ||
                msg.contains("invalid token")
            ) {
                return false
            }
            return true
        }

        /**
         * Eksekusi inti Worker 1 (`WORK_MEDIA_EVENT` / `MediaContentTriggerWorker`):
         * Menjalankan incremental MediaStore scan dan menguras dirty state yang masuk saat worker aktif.
         */
        suspend fun executeMediaEventWorkerPass(
            context: Context,
            workId: String = "manual_media_event",
            runAttemptCount: Int = 0,
            triggeredUris: List<android.net.Uri> = emptyList(),
            initialUris: List<android.net.Uri> = triggeredUris,
            triggerSource: String = "CONTENT_URI_TRIGGER",
            pendingWriteAttempt: Int = -1,
            isContentUriTriggerWork: Boolean = (
                pendingWriteAttempt < 0 &&
                    triggerSource != "IS_PENDING_FOLLOWUP" &&
                    !triggerSource.contains("IMMEDIATE", ignoreCase = true) &&
                    !triggerSource.contains("DIRTY_FOLLOW_UP", ignoreCase = true)
                ),
            runUploadsInline: Boolean = Build.FINGERPRINT.equals("robolectric", ignoreCase = true),
            onBeforeInlineUpload: (suspend () -> Unit)? = null
        ): Result {
            val appCtx = context.applicationContext
            val startMs = SystemClock.elapsedRealtime()
            val locator = ServiceLocator.getInstance(appCtx)
            val settings = locator.preferences.getSnapshot()
            val trackedWorkName = if (isContentUriTriggerWork) WORK_MEDIA_EVENT else WORK_MEDIA_IMMEDIATE_SCAN

            if (!settings.autoBackupEnabled) {
                SystemDiagnosticTracker.recordSchedulerEvent(
                    context = appCtx,
                    eventType = "SCHEDULER_CANCELLED",
                    uniqueWorkName = trackedWorkName,
                    workId = workId,
                    schedulerType = "WORK_MANAGER",
                    triggerSource = triggerSource,
                    workState = "CANCELLED_AUTO_BACKUP_OFF",
                    runAttemptCount = runAttemptCount,
                    resultStatus = "SKIPPED_DISABLED",
                    constraintsSummary = "contentUriTrigger=$isContentUriTriggerWork,network=NOT_REQUIRED"
                )
                return Result.success()
            }

            activeWorkerNames.add(trackedWorkName)
            val activeWorkers = BackupForegroundService.activeServiceWorkersCounter.incrementAndGet()
            SystemDiagnosticTracker.recordActiveConcurrency(
                context = appCtx,
                activeWorkers = activeWorkers,
                activeCoroutines = if (locator.isOrchestratorInitialized) locator.orchestrator.currentActiveCoroutinesCount() + 1 else 1,
                componentName = "MediaContentTriggerWorker"
            )
            SystemDiagnosticTracker.record(
                appCtx,
                eventType = "OBSERVER_EVENT_RECEIVED",
                componentName = "MediaContentTriggerWorker",
                status = "TRIGGERED",
                details = "Pemicu MediaStore mendeteksi ${triggeredUris.size} URI terpicu (source=$triggerSource, trigger=$isContentUriTriggerWork)"
            )
            SystemDiagnosticTracker.recordSchedulerEvent(
                context = appCtx,
                eventType = "SCHEDULER_STARTED",
                uniqueWorkName = trackedWorkName,
                workId = workId,
                schedulerType = "WORK_MANAGER",
                triggerSource = triggerSource,
                workState = "RUNNING",
                runAttemptCount = runAttemptCount,
                resultStatus = "RUNNING",
                constraintsSummary = "contentUriTrigger=$isContentUriTriggerWork,network=NOT_REQUIRED"
            )

            var willReturnRetry = false
            var wasCancelled = false
            return try {
                simulatedWorkerFailureProvider?.invoke(trackedWorkName, runAttemptCount)?.let { throw it }

                locator.mediaScanner.registerObserversIfNeeded()
                var totalNewlyQueued = 0
                var drainPass = 0
                var initialUrisForPass = initialUris.ifEmpty { triggeredUris }

                val nowEventMs = System.currentTimeMillis()
                val lastReconcileAt = settings.lastReconciliationAt
                val dynamicWindowMs = if (lastReconcileAt in 1 until nowEventMs) {
                    ((nowEventMs - lastReconcileAt) + 15 * 60_000L).coerceIn(30 * 60_000L, 24 * 60 * 60_000L)
                } else {
                    6 * 60 * 60_000L
                }

                do {
                    val (_, batchUris) = takeAndClearDirtyMediaBatch(appCtx, initialUrisForPass)
                    initialUrisForPass = emptyList()
                    val newlyQueued = locator.mediaScanner.requestMediaScan(
                        source = com.example.backup.ScanTriggerSource.WORK_MANAGER,
                        changedUris = batchUris,
                        recentWindowMs = dynamicWindowMs
                    )
                    totalNewlyQueued += newlyQueued
                    drainPass++
                } while (
                    drainPass < MAX_DIRTY_DRAIN_ITERATIONS &&
                    (dirtyMediaEventFlag.get() || pendingDirtyMediaUris.isNotEmpty())
                )

                val hasPendingItems = totalNewlyQueued > 0 || locator.dao.getPendingItemsForWorker().isNotEmpty()
                if (hasPendingItems) {
                    var inlineUploadStartMs = 0L
                    var netAllowedForCatchUp = false
                    var ranForegroundInlineHook = false
                    if (runUploadsInline) {
                        val netAllowed = locator.networkPolicyManager.evaluateUploadAllowed(
                            settings = settings,
                            fileSizeBytes = 0L,
                            isManualTrigger = false
                        ) is com.example.network.PolicyCheckResult.Allowed
                        netAllowedForCatchUp = netAllowed
                        val hasRunnableNow = totalNewlyQueued > 0 ||
                            locator.orchestrator.hasRunnablePendingItems(isManualTrigger = false)
                        if (netAllowed && hasRunnableNow && locator.orchestrator.canAttemptAutoDispatchOrSelfHeal()) {
                            inlineUploadStartMs = SystemClock.elapsedRealtime()
                            if (onBeforeInlineUpload != null) {
                                ranForegroundInlineHook = true
                                runCatching { onBeforeInlineUpload.invoke() }
                            }
                            if (Build.FINGERPRINT.equals("robolectric", ignoreCase = true)) {
                                locator.orchestrator.processPendingQueue(
                                    isManualTrigger = false,
                                    waitIfAlreadyRunning = true
                                )
                            } else {
                                kotlinx.coroutines.withTimeoutOrNull(4 * 60_000L) {
                                    locator.orchestrator.processPendingQueue(
                                        isManualTrigger = false,
                                        waitIfAlreadyRunning = true
                                    )
                                }
                            }
                        }
                    }
                    // Tutup celah buta selama upload inline berlangsung:
                    // Bila worker dipromosikan menjadi Foreground (SystemForegroundService menahan NOTIFICATION_ID = 4109
                    // sampai doWork() selesai), delegasikan catch-up scan ke WORK_MEDIA_IMMEDIATE_SCAN agar worker upload
                    // langsung selesai dan notifikasi proses upload segera hilang setelah Transfer Selesai.
                    val catchUpNeeded = isContentUriTriggerWork &&
                        inlineUploadStartMs > 0L &&
                        ((SystemClock.elapsedRealtime() - inlineUploadStartMs) >= 1_500L ||
                            dirtyMediaEventFlag.get() ||
                            pendingDirtyMediaUris.isNotEmpty())
                    if (catchUpNeeded) {
                        if (ranForegroundInlineHook && !Build.FINGERPRINT.equals("robolectric", ignoreCase = true)) {
                            enqueueMediaEventScan(
                                context = appCtx,
                                changedUris = emptyList(),
                                triggerSource = "POST_INLINE_UPLOAD_CATCHUP"
                            )
                        } else {
                            val (_, catchUpUris) = takeAndClearDirtyMediaBatch(appCtx)
                            val catchUpQueued = locator.mediaScanner.requestMediaScan(
                                source = com.example.backup.ScanTriggerSource.WORK_MANAGER,
                                changedUris = catchUpUris,
                                recentWindowMs = 30 * 60_000L
                            )
                            totalNewlyQueued += catchUpQueued
                            if (catchUpQueued > 0 && runUploadsInline && netAllowedForCatchUp &&
                                locator.orchestrator.canAttemptAutoDispatchOrSelfHeal()
                            ) {
                                if (Build.FINGERPRINT.equals("robolectric", ignoreCase = true)) {
                                    locator.orchestrator.processPendingQueue(
                                        isManualTrigger = false,
                                        waitIfAlreadyRunning = true
                                    )
                                } else {
                                    kotlinx.coroutines.withTimeoutOrNull(2 * 60_000L) {
                                        locator.orchestrator.processPendingQueue(
                                            isManualTrigger = false,
                                            waitIfAlreadyRunning = true
                                        )
                                    }
                                }
                            }
                        }
                    }
                    val hasRunnable = locator.orchestrator.hasRunnablePendingItems(isManualTrigger = false)
                    if (hasRunnable) {
                        enqueuePendingRecoveryWork(
                            context = appCtx,
                            triggerSource = "MEDIA_EVENT_NEW_ITEMS(queued=$totalNewlyQueued)"
                        )
                    }
                    scheduleDelayedRetryRecoveryIfNeeded(
                        context = appCtx,
                        fromWorkerWorkId = null,
                        triggerSource = "MEDIA_EVENT_RETRY_WAIT"
                    )
                }
                if (locator.mediaScanner.pendingWriteUris.isNotEmpty() ||
                    locator.preferences.getPersistedPendingMediaUris().isNotEmpty()
                ) {
                    val nextAttempt = if (pendingWriteAttempt >= 0) pendingWriteAttempt + 1 else 0
                    schedulePendingWriteFollowUpWork(
                        context = appCtx,
                        attempt = nextAttempt,
                        triggerSource = "MEDIA_EVENT_IS_PENDING(attempt=$nextAttempt)"
                    )
                } else if (isContentUriTriggerWork &&
                    pendingWriteAttempt < 0 &&
                    totalNewlyQueued == 0 &&
                    triggeredUris.isNotEmpty()
                ) {
                    // Pada Android 11+, baris IS_PENDING=1 milik kamera disembunyikan dari query pihak ketiga;
                    // lakukan satu pemeriksaan ulang singkat 2 detik kemudian setelah kamera selesai menulis.
                    schedulePendingWriteFollowUpWork(
                        context = appCtx,
                        attempt = 0,
                        triggerSource = "CONTENT_TRIGGER_EMPTY_RECHECK"
                    )
                }

                val durationMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)
                SystemDiagnosticTracker.recordSchedulerEvent(
                    context = appCtx,
                    eventType = "SCHEDULER_FINISHED",
                    uniqueWorkName = trackedWorkName,
                    workId = workId,
                    schedulerType = "WORK_MANAGER",
                    triggerSource = triggerSource,
                    workState = "SUCCEEDED",
                    runAttemptCount = runAttemptCount,
                    durationMs = durationMs,
                    resultStatus = "SUCCESS",
                    constraintsSummary = "contentUriTrigger=$isContentUriTriggerWork,network=NOT_REQUIRED",
                    extraDetails = "enqueued=$totalNewlyQueued drainPasses=$drainPass inline=$runUploadsInline"
                )
                Result.success()
            } catch (t: Throwable) {
                val durationMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)
                val isCancelled = t is CancellationException
                if (isCancelled) {
                    wasCancelled = true
                }
                val isTransient = !isCancelled &&
                    isTransientWorkerError(t) &&
                    runAttemptCount < MAX_TRANSIENT_RETRY_ATTEMPTS
                willReturnRetry = isTransient && !isContentUriTriggerWork
                val outcomeLabel = when {
                    isCancelled -> "CANCELLED"
                    willReturnRetry -> "RETRY"
                    else -> "FAILURE"
                }
                if (isTransient || isCancelled || isContentUriTriggerWork) {
                    markMediaEventDirty(
                        appCtx,
                        triggeredUris,
                        if (isCancelled) "CANCEL_RECOVERY:$triggerSource" else "RETRY_RECOVERY:$triggerSource"
                    )
                }
                SystemDiagnosticTracker.record(
                    appCtx,
                    eventType = "WORK_FAILED",
                    componentName = "MediaContentTriggerWorker",
                    status = outcomeLabel,
                    details = t.message ?: "Kegagalan MediaContentTriggerWorker",
                    exceptionClass = t.javaClass.simpleName
                )
                SystemDiagnosticTracker.recordSchedulerEvent(
                    context = appCtx,
                    eventType = "SCHEDULER_FAILED",
                    uniqueWorkName = trackedWorkName,
                    workId = workId,
                    schedulerType = "WORK_MANAGER",
                    triggerSource = triggerSource,
                    workState = when {
                        isCancelled -> "CANCELLED_RECOVERING"
                        willReturnRetry -> "ENQUEUED_RETRY"
                        isContentUriTriggerWork -> "RECOVERED"
                        else -> "FAILED_PERMANENT"
                    },
                    runAttemptCount = runAttemptCount,
                    durationMs = durationMs,
                    resultStatus = if (isContentUriTriggerWork) "RECOVERED" else outcomeLabel,
                    errorClass = t.javaClass.simpleName,
                    errorReason = t.message ?: "Worker error",
                    constraintsSummary = "contentUriTrigger=$isContentUriTriggerWork,network=NOT_REQUIRED"
                )
                SystemDiagnosticTracker.recordMemorySnapshot(
                    context = appCtx,
                    stage = "BACKGROUND_WORK_FAILED_MEDIA_TRIGGER",
                    componentName = "MediaContentTriggerWorker"
                )
                withContext(NonCancellable) {
                    if (runCatching { locator.orchestrator.hasRunnablePendingItems(isManualTrigger = false) }.getOrDefault(false)) {
                        enqueuePendingRecoveryWork(appCtx, triggerSource = "MEDIA_EVENT_ERROR_FALLBACK")
                    }
                    // Jika trigger MediaStore gagal sementara atau dibatalkan OS, pindahkan pemindaian ke WORK_MEDIA_IMMEDIATE_SCAN
                    // agar listener ContentUriTrigger tetap bisa langsung di-rearm bersih.
                    if (isContentUriTriggerWork && (isCancelled || isTransientWorkerError(t))) {
                        enqueueMediaEventScan(
                            context = appCtx,
                            changedUris = triggeredUris,
                            triggerSource = if (isCancelled) "CANCELLED_TRIGGER_FALLBACK" else "TRANSIENT_TRIGGER_FALLBACK"
                        )
                    }
                }
                when {
                    willReturnRetry -> Result.retry()
                    isContentUriTriggerWork -> Result.success()
                    isCancelled -> Result.retry()
                    else -> Result.failure()
                }
            } finally {
                withContext(NonCancellable) {
                    activeWorkerNames.remove(trackedWorkName)
                    val remWorkers = BackupForegroundService.activeServiceWorkersCounter.decrementAndGet().coerceAtLeast(0)
                    if (!BackupForegroundService.isServiceCurrentlyForeground &&
                        (!locator.isOrchestratorInitialized || !locator.orchestrator.hasActiveTransfersOrDownloads())
                    ) {
                        runCatching {
                            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                            nm?.cancel(BackupForegroundService.NOTIFICATION_ID)
                        }
                    }
                    SystemDiagnosticTracker.recordActiveConcurrency(
                        context = appCtx,
                        activeWorkers = remWorkers,
                        activeCoroutines = if (locator.isOrchestratorInitialized) locator.orchestrator.currentActiveCoroutinesCount() else 0,
                        componentName = "MediaContentTriggerWorker"
                    )
                    val latest = runCatching { locator.preferences.getSnapshot() }
                        .getOrElse { locator.preferences.getOrHydrateCachedSnapshot() }
                    if (latest.autoBackupEnabled) {
                        val shouldRearmTrigger = isContentUriTriggerWork && (!willReturnRetry || wasCancelled)
                        scheduleMediaContentTriggerWork(
                            context = appCtx,
                            autoBackupEnabled = true,
                            policyMode = latest.networkPolicy,
                            rearmAfterTriggerCompletion = shouldRearmTrigger,
                            forceReplace = wasCancelled && isContentUriTriggerWork,
                            triggerSource = when {
                                wasCancelled && isContentUriTriggerWork -> "MEDIA_TRIGGER_CANCEL_REARM"
                                shouldRearmTrigger -> "MEDIA_TRIGGER_REARM"
                                else -> "MEDIA_WORKER_VERIFY_TRIGGER"
                            },
                            currentWorkId = workId
                        )
                        if (!willReturnRetry &&
                            !isContentUriTriggerWork &&
                            (dirtyMediaEventFlag.get() || pendingDirtyMediaUris.isNotEmpty())
                        ) {
                            enqueueMediaEventScan(
                                context = appCtx,
                                changedUris = emptyList(),
                                triggerSource = "DIRTY_FOLLOW_UP_AFTER_MEDIA_WORKER"
                            )
                        }
                    }
                }
            }
        }

        /**
         * Eksekusi inti Worker 2 (`WORK_PERIODIC_RECONCILIATION` / `PeriodicReconciliationWorker`):
         * Menjalankan rekonsiliasi inkremental MediaStore + SAF secara berkala tanpa constraint jaringan.
         */
        suspend fun executePeriodicReconciliationWorkerPass(
            context: Context,
            workId: String = "manual_periodic_reconcile",
            runAttemptCount: Int = 0,
            triggerSource: String = "PERIODIC_30M",
            runUploadsInline: Boolean = Build.FINGERPRINT.equals("robolectric", ignoreCase = true)
        ): Result {
            val appCtx = context.applicationContext
            val startMs = SystemClock.elapsedRealtime()
            val locator = ServiceLocator.getInstance(appCtx)
            val settings = locator.preferences.getSnapshot()

            if (!settings.autoBackupEnabled) {
                SystemDiagnosticTracker.recordSchedulerEvent(
                    context = appCtx,
                    eventType = "SCHEDULER_CANCELLED",
                    uniqueWorkName = WORK_PERIODIC_RECONCILIATION,
                    workId = workId,
                    schedulerType = "WORK_MANAGER",
                    triggerSource = triggerSource,
                    workState = "CANCELLED_AUTO_BACKUP_OFF",
                    runAttemptCount = runAttemptCount,
                    resultStatus = "SKIPPED_DISABLED",
                    constraintsSummary = "interval=${PERIODIC_RECONCILIATION_INTERVAL_MINUTES}m,network=NOT_REQUIRED"
                )
                return Result.success()
            }

            activeWorkerNames.add(WORK_PERIODIC_RECONCILIATION)
            val activeWorkers = BackupForegroundService.activeServiceWorkersCounter.incrementAndGet()
            SystemDiagnosticTracker.recordActiveConcurrency(
                context = appCtx,
                activeWorkers = activeWorkers,
                activeCoroutines = if (locator.isOrchestratorInitialized) locator.orchestrator.currentActiveCoroutinesCount() + 1 else 1,
                componentName = "PeriodicReconciliationWorker"
            )
            SystemDiagnosticTracker.recordSchedulerEvent(
                context = appCtx,
                eventType = "SCHEDULER_STARTED",
                uniqueWorkName = WORK_PERIODIC_RECONCILIATION,
                workId = workId,
                schedulerType = "WORK_MANAGER",
                triggerSource = triggerSource,
                workState = "RUNNING",
                runAttemptCount = runAttemptCount,
                resultStatus = "RUNNING",
                constraintsSummary = "interval=${PERIODIC_RECONCILIATION_INTERVAL_MINUTES}m,network=NOT_REQUIRED"
            )

            var wasCancelled = false
            return try {
                simulatedWorkerFailureProvider?.invoke(WORK_PERIODIC_RECONCILIATION, runAttemptCount)?.let { throw it }

                locator.mediaScanner.registerObserversIfNeeded()
                val recoveredInterrupted = locator.orchestrator.recoverInterruptedJobsIfNeeded(
                    triggerSource = triggerSource
                )

                val netAllowed = locator.networkPolicyManager.evaluateUploadAllowed(
                    settings = settings,
                    fileSizeBytes = 0L,
                    isManualTrigger = false
                ) is com.example.network.PolicyCheckResult.Allowed

                // Pulihkan item FAILED_RETRYABLE lama (>25 menit) ke QUEUED jika jaringan saat ini siap & batas pengaman belum terlampaui
                var recoveredRetryableCount = 0
                if (netAllowed && locator.orchestrator.canAttemptAutoDispatchOrSelfHeal()) {
                    val nowCheckMs = System.currentTimeMillis()
                    val staleCutoffMs = nowCheckMs - 25 * 60_000L
                    val softMaxRetries = settings.uploadSpeedMode.maxRetryAttempts + 4
                    val pendingForHeal = locator.dao.getPendingItemsForWorker()
                    for (item in pendingForHeal) {
                        if ((item.status == com.example.data.db.JobStatus.FAILED_RETRYABLE.name ||
                                item.status == com.example.data.db.JobStatus.FAILED.name) &&
                            item.retryCount < softMaxRetries &&
                            item.updatedAt <= staleCutoffMs
                        ) {
                            locator.dao.upsertItem(
                                item.copy(
                                    status = com.example.data.db.JobStatus.QUEUED.name,
                                    nextRetryAt = null,
                                    lastError = "Dijadwalkan ulang otomatis oleh pemulihan berkala",
                                    errorPermanent = false,
                                    updatedAt = nowCheckMs
                                )
                            )
                            recoveredRetryableCount++
                        }
                    }
                }

                val hadPersistedDirty = hasPendingDirtyEvents(appCtx)
                val nowScanMs = System.currentTimeMillis()
                val lastReconcileAt = settings.lastReconciliationAt
                val deepSweepPrefs = appCtx.getSharedPreferences("backup_worker_deep_sweep_prefs", Context.MODE_PRIVATE)
                val lastDeepSweepAt = deepSweepPrefs.getLong("last_deep_sweep_at_ms", 0L)
                val deepSweepDue = lastReconcileAt <= 0L ||
                    lastDeepSweepAt <= 0L ||
                    (nowScanMs - lastDeepSweepAt) >= 2 * 60 * 60_000L ||
                    hadPersistedDirty
                // Jendela pemindaian adaptif: mencakup seluruh jeda sejak rekonsiliasi terakhir agar file saat Doze tidak terlewat
                val dynamicWindowMs = if (lastReconcileAt in 1 until nowScanMs) {
                    ((nowScanMs - lastReconcileAt) + 15 * 60_000L).coerceIn(30 * 60_000L, 24 * 60 * 60_000L)
                } else {
                    6 * 60 * 60_000L
                }

                val (_, dirtyUris) = takeAndClearDirtyMediaBatch(appCtx)
                val fastQueued = locator.mediaScanner.requestMediaScan(
                    source = com.example.backup.ScanTriggerSource.WORK_MANAGER,
                    changedUris = dirtyUris,
                    recentWindowMs = dynamicWindowMs
                )

                // Jalankan full 20-page sweep setiap 2 jam / saat ada dirty event, dan jaring pengaman 2 jam terakhir
                // (independen dari checkpoint) setiap 30 menit agar tidak ada file baru yang bisa tertahan lama.
                takeAndClearDirtySafTrees(appCtx)
                val safQueued = 0
                val reconcileQueued = if (deepSweepDue) {
                    deepSweepPrefs.edit().putLong("last_deep_sweep_at_ms", nowScanMs).apply()
                    locator.mediaScanner.requestFullReconciliation(
                        source = com.example.backup.ScanTriggerSource.WORK_MANAGER,
                        sinceTimestampMillis = 0L,
                        includeAllUnbackedUp = true
                    )
                } else {
                    locator.mediaScanner.requestFullReconciliation(
                        source = com.example.backup.ScanTriggerSource.WORK_MANAGER,
                        sinceTimestampMillis = (nowScanMs - 2 * 60 * 60_000L).coerceAtLeast(0L),
                        includeAllUnbackedUp = false
                    )
                }

                val totalEnqueued = fastQueued + safQueued + reconcileQueued
                val hasPending = totalEnqueued > 0 || locator.dao.getPendingItemsForWorker().isNotEmpty()
                if (hasPending) {
                    if (runUploadsInline && netAllowed && locator.orchestrator.canAttemptAutoDispatchOrSelfHeal()) {
                        if (Build.FINGERPRINT.equals("robolectric", ignoreCase = true)) {
                            locator.orchestrator.processPendingQueue(
                                isManualTrigger = false,
                                waitIfAlreadyRunning = true
                            )
                        } else {
                            // Batasi inline upload agar worker periodik tetap selesai aman dalam kuota 10 menit WorkManager;
                            // sisa antrean otomatis dilanjutkan oleh WORK_PENDING_RECOVERY.
                            kotlinx.coroutines.withTimeoutOrNull(4 * 60_000L) {
                                locator.orchestrator.processPendingQueue(
                                    isManualTrigger = false,
                                    waitIfAlreadyRunning = true
                                )
                            }
                        }
                    }
                    if (locator.orchestrator.hasRunnablePendingItems(isManualTrigger = false)) {
                        enqueuePendingRecoveryWork(
                            context = appCtx,
                            triggerSource = "PERIODIC_RECONCILIATION(enqueued=$totalEnqueued)"
                        )
                    }
                    scheduleDelayedRetryRecoveryIfNeeded(
                        context = appCtx,
                        fromWorkerWorkId = null,
                        triggerSource = "PERIODIC_RECONCILIATION_RETRY_WAIT"
                    )
                }
                if (locator.mediaScanner.pendingWriteUris.isNotEmpty() ||
                    locator.preferences.getPersistedPendingMediaUris().isNotEmpty()
                ) {
                    schedulePendingWriteFollowUpWork(
                        context = appCtx,
                        attempt = 0,
                        triggerSource = "PERIODIC_RECONCILIATION_IS_PENDING"
                    )
                }

                val shouldNotifyInBackground = Build.FINGERPRINT.equals("robolectric", ignoreCase = true) ||
                    !BackupForegroundService.isAppProcessInForeground(appCtx)
                val remainingQueue = locator.dao.getPendingItemsForWorker().size
                val totalRecoveredNow = recoveredInterrupted + recoveredRetryableCount
                if (shouldNotifyInBackground &&
                    (totalRecoveredNow > 0 || totalEnqueued > 0 || remainingQueue > 0)
                ) {
                    val summaryContent = when {
                        totalRecoveredNow > 0 || totalEnqueued > 0 ->
                            "Memulihkan $totalRecoveredNow job & mendeteksi $totalEnqueued file baru ($remainingQueue antrean aktif). Aplikasi tetap hidup."
                        else ->
                            "Auto-Recovery aktif memantau & memproses $remainingQueue antrean cadangan di latar belakang."
                    }
                    BackupForegroundService.postTransientAutoRecoveryNotification(
                        context = appCtx,
                        triggerSource = triggerSource,
                        title = "Auto-Recovery Aktif • Aplikasi Tetap Hidup",
                        content = summaryContent,
                        recoveredCount = totalRecoveredNow,
                        pendingCount = remainingQueue,
                        bypassCooldown = totalRecoveredNow > 0
                    )
                }

                val durationMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)
                SystemDiagnosticTracker.recordSchedulerEvent(
                    context = appCtx,
                    eventType = "SCHEDULER_FINISHED",
                    uniqueWorkName = WORK_PERIODIC_RECONCILIATION,
                    workId = workId,
                    schedulerType = "WORK_MANAGER",
                    triggerSource = triggerSource,
                    workState = "SUCCEEDED",
                    runAttemptCount = runAttemptCount,
                    durationMs = durationMs,
                    resultStatus = "SUCCESS",
                    constraintsSummary = "interval=${PERIODIC_RECONCILIATION_INTERVAL_MINUTES}m,network=NOT_REQUIRED",
                    extraDetails = "fast=$fastQueued saf=$safQueued reconcile=$reconcileQueued recovered=$recoveredInterrupted+$recoveredRetryableCount deep=$deepSweepDue winMs=$dynamicWindowMs inline=$runUploadsInline"
                )
                Result.success()
            } catch (t: Throwable) {
                val durationMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)
                val isCancelled = t is CancellationException
                if (isCancelled) {
                    wasCancelled = true
                    markMediaEventDirty(appCtx, emptyList(), "PERIODIC_CANCEL_RECOVERY")
                }
                val isTransient = !isCancelled && isTransientWorkerError(t) && runAttemptCount < MAX_TRANSIENT_RETRY_ATTEMPTS
                val outcomeLabel = when {
                    isCancelled -> "CANCELLED"
                    isTransient -> "RETRY"
                    else -> "FAILURE"
                }
                SystemDiagnosticTracker.record(
                    appCtx,
                    eventType = "WORK_FAILED",
                    componentName = "PeriodicReconciliationWorker",
                    status = outcomeLabel,
                    details = t.message ?: "Kegagalan PeriodicReconciliationWorker",
                    exceptionClass = t.javaClass.simpleName
                )
                SystemDiagnosticTracker.recordSchedulerEvent(
                    context = appCtx,
                    eventType = "SCHEDULER_FAILED",
                    uniqueWorkName = WORK_PERIODIC_RECONCILIATION,
                    workId = workId,
                    schedulerType = "WORK_MANAGER",
                    triggerSource = triggerSource,
                    workState = if (isTransient || isCancelled) "ENQUEUED_RETRY" else "FAILED_PERMANENT",
                    runAttemptCount = runAttemptCount,
                    durationMs = durationMs,
                    resultStatus = outcomeLabel,
                    errorClass = t.javaClass.simpleName,
                    errorReason = t.message ?: "Periodic reconciliation error",
                    constraintsSummary = "interval=${PERIODIC_RECONCILIATION_INTERVAL_MINUTES}m,network=NOT_REQUIRED"
                )
                if (isTransient || isCancelled) Result.retry() else Result.failure()
            } finally {
                withContext(NonCancellable) {
                    activeWorkerNames.remove(WORK_PERIODIC_RECONCILIATION)
                    val remWorkers = BackupForegroundService.activeServiceWorkersCounter.decrementAndGet().coerceAtLeast(0)
                    SystemDiagnosticTracker.recordActiveConcurrency(
                        context = appCtx,
                        activeWorkers = remWorkers,
                        activeCoroutines = if (locator.isOrchestratorInitialized) locator.orchestrator.currentActiveCoroutinesCount() else 0,
                        componentName = "PeriodicReconciliationWorker"
                    )
                    // Self-heal: pastikan listener WORK_MEDIA_EVENT ContentUriTrigger dan antrean WORK_PENDING_RECOVERY
                    // dipulihkan otomatis apabila pernah mati/dibatalkan/terhenti OS.
                    val latest = runCatching { locator.preferences.getSnapshot() }
                        .getOrElse { locator.preferences.getOrHydrateCachedSnapshot() }
                    if (latest.autoBackupEnabled) {
                        scheduleMediaContentTriggerWork(
                            context = appCtx,
                            autoBackupEnabled = true,
                            policyMode = latest.networkPolicy,
                            rearmAfterTriggerCompletion = false,
                            forceReplace = false,
                            triggerSource = if (wasCancelled) "PeriodicReconciliationWorker.cancelSelfHeal" else "PeriodicReconciliationWorker.selfHeal"
                        )
                        val hasRunnable = runCatching {
                            locator.orchestrator.hasRunnablePendingItems(isManualTrigger = false)
                        }.getOrDefault(false)
                        if (hasRunnable) {
                            val wm = getWorkManagerSafe(appCtx)
                            val existingRecovery = runCatching {
                                wm.getWorkInfosForUniqueWork(WORK_PENDING_RECOVERY).get()
                            }.getOrDefault(emptyList())
                            val hasActiveOrEnqueued = existingRecovery.any {
                                it.state == androidx.work.WorkInfo.State.ENQUEUED ||
                                    it.state == androidx.work.WorkInfo.State.RUNNING
                            }
                            if (!hasActiveOrEnqueued) {
                                enqueuePendingRecoveryWork(
                                    context = appCtx,
                                    policyMode = latest.networkPolicy,
                                    triggerSource = "PeriodicReconciliationWorker.selfHealQueue"
                                )
                            }
                        }
                        scheduleDelayedRetryRecoveryIfNeeded(
                            context = appCtx,
                            fromWorkerWorkId = null,
                            triggerSource = "PeriodicReconciliationWorker.selfHealRetryWait"
                        )
                    }
                }
            }
        }

        /**
         * Eksekusi inti Worker 3 (`WORK_SAF_RECONCILIATION` / `SafReconciliationWorker`):
         * Menjalankan incremental SAF scan melalui `ScanCoordinator` dan menguras dirty SAF trees.
         */
        suspend fun executeSafReconciliationWorkerPass(
            context: Context,
            workId: String = "manual_saf_reconcile",
            runAttemptCount: Int = 0,
            explicitTreeUri: android.net.Uri? = null,
            triggerSource: String = "SAF_RECONCILIATION"
        ): Result {
            val appCtx = context.applicationContext
            val startMs = SystemClock.elapsedRealtime()
            val locator = ServiceLocator.getInstance(appCtx)
            val settings = locator.preferences.getSnapshot()

            if (!settings.autoBackupEnabled) {
                SystemDiagnosticTracker.recordSchedulerEvent(
                    context = appCtx,
                    eventType = "SCHEDULER_CANCELLED",
                    uniqueWorkName = WORK_SAF_RECONCILIATION,
                    workId = workId,
                    schedulerType = "WORK_MANAGER",
                    triggerSource = triggerSource,
                    workState = "CANCELLED_AUTO_BACKUP_OFF",
                    runAttemptCount = runAttemptCount,
                    resultStatus = "SKIPPED_DISABLED",
                    constraintsSummary = "network=NOT_REQUIRED"
                )
                return Result.success()
            }

            activeWorkerNames.add(WORK_SAF_RECONCILIATION)
            val activeWorkers = BackupForegroundService.activeServiceWorkersCounter.incrementAndGet()
            SystemDiagnosticTracker.recordActiveConcurrency(
                context = appCtx,
                activeWorkers = activeWorkers,
                activeCoroutines = if (locator.isOrchestratorInitialized) locator.orchestrator.currentActiveCoroutinesCount() + 1 else 1,
                componentName = "SafReconciliationWorker"
            )
            SystemDiagnosticTracker.recordSchedulerEvent(
                context = appCtx,
                eventType = "SCHEDULER_STARTED",
                uniqueWorkName = WORK_SAF_RECONCILIATION,
                workId = workId,
                schedulerType = "WORK_MANAGER",
                triggerSource = triggerSource,
                workState = "RUNNING",
                runAttemptCount = runAttemptCount,
                resultStatus = "RUNNING",
                constraintsSummary = "network=NOT_REQUIRED"
            )

            return try {
                simulatedWorkerFailureProvider?.invoke(WORK_SAF_RECONCILIATION, runAttemptCount)?.let { throw it }

                var totalSafQueued = 0
                var drainPass = 0
                var currentExplicitUri = explicitTreeUri

                do {
                    val dirtyTrees = takeAndClearDirtySafTrees(appCtx, currentExplicitUri)
                    currentExplicitUri = null
                    if (dirtyTrees.isEmpty() || "__ALL_ENABLED_SAF__" in dirtyTrees) {
                        totalSafQueued += locator.mediaScanner.requestSafScan(
                            explicitTreeUri = null,
                            source = com.example.backup.ScanTriggerSource.WORK_MANAGER
                        )
                    } else {
                        for (rawTree in dirtyTrees) {
                            val parsed = runCatching { android.net.Uri.parse(rawTree) }.getOrNull()
                            totalSafQueued += locator.mediaScanner.requestSafScan(
                                explicitTreeUri = parsed,
                                source = com.example.backup.ScanTriggerSource.WORK_MANAGER
                            )
                        }
                    }
                    drainPass++
                } while (drainPass < MAX_DIRTY_DRAIN_ITERATIONS && pendingDirtySafTreeUris.isNotEmpty())

                if (totalSafQueued > 0 || locator.dao.getPendingItemsForWorker().isNotEmpty()) {
                    val netAllowed = locator.networkPolicyManager.evaluateUploadAllowed(
                        settings = settings,
                        fileSizeBytes = 0L,
                        isManualTrigger = false
                    ) is com.example.network.PolicyCheckResult.Allowed
                    if (netAllowed && locator.orchestrator.canAttemptAutoDispatchOrSelfHeal()) {
                        locator.orchestrator.processPendingQueue(
                            isManualTrigger = false,
                            waitIfAlreadyRunning = true
                        )
                    }
                    if (locator.orchestrator.hasRunnablePendingItems(isManualTrigger = false)) {
                        enqueuePendingRecoveryWork(
                            context = appCtx,
                            triggerSource = "SAF_RECONCILIATION(queued=$totalSafQueued)"
                        )
                    }
                }

                val durationMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)
                SystemDiagnosticTracker.recordSchedulerEvent(
                    context = appCtx,
                    eventType = "SCHEDULER_FINISHED",
                    uniqueWorkName = WORK_SAF_RECONCILIATION,
                    workId = workId,
                    schedulerType = "WORK_MANAGER",
                    triggerSource = triggerSource,
                    workState = "SUCCEEDED",
                    runAttemptCount = runAttemptCount,
                    durationMs = durationMs,
                    resultStatus = "SUCCESS",
                    constraintsSummary = "network=NOT_REQUIRED",
                    extraDetails = "safQueued=$totalSafQueued drainPasses=$drainPass"
                )
                Result.success()
            } catch (t: Throwable) {
                val durationMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)
                val isCancelled = t is CancellationException
                if (isCancelled) {
                    markSafEventDirty(appCtx, listOfNotNull(explicitTreeUri), "SAF_CANCEL_RECOVERY:$triggerSource")
                }
                val isTransient = isTransientWorkerError(t) && runAttemptCount < MAX_TRANSIENT_RETRY_ATTEMPTS
                val outcomeLabel = if (isCancelled) "CANCELLED" else if (isTransient) "RETRY" else "FAILURE"
                SystemDiagnosticTracker.record(
                    appCtx,
                    eventType = "WORK_FAILED",
                    componentName = "SafReconciliationWorker",
                    status = outcomeLabel,
                    details = t.message ?: "Kegagalan SafReconciliationWorker",
                    exceptionClass = t.javaClass.simpleName
                )
                SystemDiagnosticTracker.recordSchedulerEvent(
                    context = appCtx,
                    eventType = "SCHEDULER_FAILED",
                    uniqueWorkName = WORK_SAF_RECONCILIATION,
                    workId = workId,
                    schedulerType = "WORK_MANAGER",
                    triggerSource = triggerSource,
                    workState = if (isTransient) "ENQUEUED_RETRY" else "FAILED_PERMANENT",
                    runAttemptCount = runAttemptCount,
                    durationMs = durationMs,
                    resultStatus = outcomeLabel,
                    errorClass = t.javaClass.simpleName,
                    errorReason = t.message ?: "SAF worker error",
                    constraintsSummary = "network=NOT_REQUIRED"
                )
                if (isTransient) Result.retry() else Result.failure()
            } finally {
                withContext(NonCancellable) {
                    activeWorkerNames.remove(WORK_SAF_RECONCILIATION)
                    val remWorkers = BackupForegroundService.activeServiceWorkersCounter.decrementAndGet().coerceAtLeast(0)
                    SystemDiagnosticTracker.recordActiveConcurrency(
                        context = appCtx,
                        activeWorkers = remWorkers,
                        activeCoroutines = if (locator.isOrchestratorInitialized) locator.orchestrator.currentActiveCoroutinesCount() else 0,
                        componentName = "SafReconciliationWorker"
                    )
                }
            }
        }

        /**
         * Eksekusi inti Worker 4 (`WORK_PENDING_RECOVERY` / `BackupSyncWorker`):
         * Memulihkan pekerjaan yang terputus, menguras dirty scan jika ada, dan mengunggah
         * antrean Room ke Telegram sesuai kebijakan jaringan.
         */
        suspend fun executePendingRecoveryWorkerPass(
            context: Context,
            workId: String = "manual_pending_recovery",
            runAttemptCount: Int = 0,
            triggerSource: String = "PENDING_RECOVERY_QUEUE"
        ): Result {
            val appCtx = context.applicationContext
            val startMs = SystemClock.elapsedRealtime()
            val locator = ServiceLocator.getInstance(appCtx)
            val settings = locator.preferences.getSnapshot()

            if (!settings.autoBackupEnabled) {
                locator.logger.flushPendingLogsToTelegram()
                SystemDiagnosticTracker.recordSchedulerEvent(
                    context = appCtx,
                    eventType = "SCHEDULER_CANCELLED",
                    uniqueWorkName = WORK_PENDING_RECOVERY,
                    workId = workId,
                    schedulerType = "WORK_MANAGER",
                    triggerSource = triggerSource,
                    workState = "CANCELLED_AUTO_BACKUP_OFF",
                    runAttemptCount = runAttemptCount,
                    resultStatus = "SKIPPED_DISABLED",
                    constraintsSummary = "network=${settings.networkPolicy.name}"
                )
                return Result.success()
            }

            activeWorkerNames.add(WORK_PENDING_RECOVERY)
            val activeWorkers = BackupForegroundService.activeServiceWorkersCounter.incrementAndGet()
            SystemDiagnosticTracker.recordActiveConcurrency(
                context = appCtx,
                activeWorkers = activeWorkers,
                activeCoroutines = if (locator.isOrchestratorInitialized) locator.orchestrator.currentActiveCoroutinesCount() + 1 else 1,
                componentName = "BackupSyncWorker"
            )
            SystemDiagnosticTracker.recordSchedulerEvent(
                context = appCtx,
                eventType = "SCHEDULER_STARTED",
                uniqueWorkName = WORK_PENDING_RECOVERY,
                workId = workId,
                schedulerType = "WORK_MANAGER",
                triggerSource = triggerSource,
                workState = "RUNNING",
                runAttemptCount = runAttemptCount,
                resultStatus = "RUNNING",
                constraintsSummary = "network=${settings.networkPolicy.name}"
            )

            ensurePersistentSchedulesRegistered(
                context = appCtx,
                autoBackupEnabled = true,
                policyMode = settings.networkPolicy,
                forceUpdate = false,
                triggerSource = "BackupSyncWorker.doWork"
            )

            val wakeLock = BackupForegroundService.acquirePartialWakeLock(
                context = appCtx,
                tag = "gfar:BackupSyncWorkerWakeLock",
                timeoutMs = 5 * 60_000L
            )
            var willReturnRetry = false
            var wasCancelled = false
            var shouldRecoverWithCooldown = false
            return try {
                simulatedWorkerFailureProvider?.invoke(WORK_PENDING_RECOVERY, runAttemptCount)?.let { throw it }

                locator.mediaScanner.registerObserversIfNeeded()
                val recoveredInterrupted = locator.orchestrator.recoverInterruptedJobsIfNeeded(
                    triggerSource = triggerSource
                )
                val nowScanMs = System.currentTimeMillis()
                val lastReconcileAt = settings.lastReconciliationAt
                val dynamicWindowMs = if (lastReconcileAt in 1 until nowScanMs) {
                    ((nowScanMs - lastReconcileAt) + 15 * 60_000L).coerceIn(30 * 60_000L, 24 * 60 * 60_000L)
                } else {
                    6 * 60 * 60_000L
                }

                val isRecoveryTrigger = recoveredInterrupted > 0 ||
                    triggerSource.contains("BOOT", ignoreCase = true) ||
                    triggerSource.contains("RECOVERY", ignoreCase = true) ||
                    triggerSource.contains("FGS_", ignoreCase = true) ||
                    triggerSource.contains("TASK_REMOVED", ignoreCase = true) ||
                    triggerSource.contains("BACKUP_SYNC_", ignoreCase = true) ||
                    triggerSource.contains("TIMEOUT", ignoreCase = true)
                val staleReconcile = lastReconcileAt <= 0L ||
                    (nowScanMs - lastReconcileAt) >= 15 * 60_000L
                val hasSafFolders = runCatching {
                    locator.dao.getEnabledMonitoredFolders().isNotEmpty()
                }.getOrDefault(false)
                val initialNetAllowed = locator.networkPolicyManager.evaluateUploadAllowed(
                    settings = settings,
                    fileSizeBytes = 0L,
                    isManualTrigger = false
                ) is com.example.network.PolicyCheckResult.Allowed

                // Pulihkan hanya item FAILED_RETRYABLE/FAILED lama (>= 25 menit) agar batas retry normal tetap dihormati
                var healedStaleRetryable = 0
                if (initialNetAllowed && locator.orchestrator.canAttemptAutoDispatchOrSelfHeal()) {
                    val staleCutoffMs = nowScanMs - 25 * 60_000L
                    val softMaxRetries = settings.uploadSpeedMode.maxRetryAttempts + 4
                    val pendingForHeal = locator.dao.getPendingItemsForWorker()
                    for (item in pendingForHeal) {
                        if ((item.status == com.example.data.db.JobStatus.FAILED_RETRYABLE.name ||
                                item.status == com.example.data.db.JobStatus.FAILED.name) &&
                            item.retryCount < softMaxRetries &&
                            item.updatedAt <= staleCutoffMs
                        ) {
                            locator.dao.upsertItem(
                                item.copy(
                                    status = com.example.data.db.JobStatus.QUEUED.name,
                                    nextRetryAt = null,
                                    lastError = "Dijadwalkan ulang otomatis oleh pemulihan antrean",
                                    errorPermanent = false,
                                    updatedAt = nowScanMs
                                )
                            )
                            healedStaleRetryable++
                        }
                    }
                }
                val isInBackgroundOrTest = Build.FINGERPRINT.equals("robolectric", ignoreCase = true) ||
                    !BackupForegroundService.isAppProcessInForeground(appCtx)

                var totalScannedInPass = 0
                var drainPass = 0
                var lastNetAllowed = initialNetAllowed
                do {
                    dirtyQueueRerunFlag.set(false)
                    // Jika ada dirty media/SAF event atau pemicu pemulihan/timeout/reconcile tertunda,
                    // pindai MediaStore & SAF secara inkremental terlebih dahulu agar file baru tidak terlewat
                    val (hadDirtyMedia, dirtyUris) = takeAndClearDirtyMediaBatch(appCtx)
                    if (hadDirtyMedia ||
                        (drainPass == 0 && (isRecoveryTrigger || staleReconcile))
                    ) {
                        totalScannedInPass += locator.mediaScanner.requestMediaScan(
                            source = com.example.backup.ScanTriggerSource.WORK_MANAGER,
                            changedUris = dirtyUris,
                            recentWindowMs = dynamicWindowMs
                        )
                    }
                    val dirtySaf = takeAndClearDirtySafTrees(appCtx)
                    if (dirtySaf.isNotEmpty() || (drainPass == 0 && hasSafFolders && (isRecoveryTrigger || staleReconcile))) {
                        totalScannedInPass += locator.mediaScanner.requestSafScan(
                            explicitTreeUri = null,
                            source = com.example.backup.ScanTriggerSource.WORK_MANAGER
                        )
                    }

                    // Pemrosesan upload hanya dijalankan apabila kebijakan jaringan mengizinkan
                    val netAllowed = locator.networkPolicyManager.evaluateUploadAllowed(
                        settings = settings,
                        fileSizeBytes = 0L,
                        isManualTrigger = false
                    ) is com.example.network.PolicyCheckResult.Allowed
                    lastNetAllowed = netAllowed
                    if (netAllowed) {
                        locator.orchestrator.processPendingQueue(
                            isManualTrigger = false,
                            waitIfAlreadyRunning = true
                        )
                        locator.engineScope.launch(Dispatchers.IO) {
                            runCatching { locator.logger.flushPendingLogsToTelegram() }
                        }
                    }
                    drainPass++
                } while (
                    drainPass < MAX_DIRTY_DRAIN_ITERATIONS &&
                    (dirtyQueueRerunFlag.get() || dirtyMediaEventFlag.get() || pendingDirtyMediaUris.isNotEmpty() || pendingDirtySafTreeUris.isNotEmpty())
                )

                if (locator.mediaScanner.pendingWriteUris.isNotEmpty() ||
                    locator.preferences.getPersistedPendingMediaUris().isNotEmpty()
                ) {
                    schedulePendingWriteFollowUpWork(
                        context = appCtx,
                        attempt = 0,
                        triggerSource = "PENDING_RECOVERY_IS_PENDING"
                    )
                }
                scheduleDelayedRetryRecoveryIfNeeded(
                    context = appCtx,
                    fromWorkerWorkId = workId,
                    triggerSource = "PENDING_RECOVERY_RETRY_WAIT"
                )

                val remainingPending = locator.dao.getPendingItemsForWorker().size
                val totalRecoveredInPass = recoveredInterrupted + healedStaleRetryable
                if (isRecoveryTrigger && isInBackgroundOrTest &&
                    (totalRecoveredInPass > 0 || remainingPending > 0 || totalScannedInPass > 0)
                ) {
                    val recoveryMsg = when {
                        totalRecoveredInPass > 0 ->
                            "Memulihkan $totalRecoveredInPass proses backup terputus ($remainingPending antrean aktif)."
                        remainingPending > 0 ->
                            "Melanjutkan $remainingPending file dalam antrean backup otomatis."
                        else ->
                            "Menemukan & memproses $totalScannedInPass file baru saat pemulihan latar belakang."
                    }
                    BackupForegroundService.postTransientAutoRecoveryNotification(
                        context = appCtx,
                        triggerSource = triggerSource,
                        title = "Auto-Recovery Aktif • Aplikasi Tetap Hidup",
                        content = recoveryMsg,
                        recoveredCount = totalRecoveredInPass,
                        pendingCount = remainingPending,
                        bypassCooldown = totalRecoveredInPass > 0
                    )
                }

                val durationMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)
                SystemDiagnosticTracker.recordSchedulerEvent(
                    context = appCtx,
                    eventType = "SCHEDULER_FINISHED",
                    uniqueWorkName = WORK_PENDING_RECOVERY,
                    workId = workId,
                    schedulerType = "WORK_MANAGER",
                    triggerSource = triggerSource,
                    workState = "SUCCEEDED",
                    runAttemptCount = runAttemptCount,
                    durationMs = durationMs,
                    resultStatus = "SUCCESS",
                    constraintsSummary = "network=${settings.networkPolicy.name}(allowed=$lastNetAllowed)"
                )
                Result.success()
            } catch (t: Throwable) {
                val durationMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)
                val isCancelled = t is CancellationException
                if (isCancelled) {
                    wasCancelled = true
                }
                val isTransientError = isTransientWorkerError(t)
                val canRetryNow = !isCancelled && isTransientError && runAttemptCount < MAX_TRANSIENT_RETRY_ATTEMPTS
                willReturnRetry = canRetryNow
                val exhaustedTransient = !isCancelled && isTransientError && runAttemptCount >= MAX_TRANSIENT_RETRY_ATTEMPTS
                shouldRecoverWithCooldown = isCancelled || exhaustedTransient
                val outcomeLabel = when {
                    isCancelled -> "CANCELLED"
                    canRetryNow -> "RETRY"
                    exhaustedTransient -> "COOLDOWN_RECOVERY"
                    else -> "FAILURE"
                }
                withContext(NonCancellable) {
                    runCatching { locator.orchestrator.recoverInterruptedJobsIfNeeded() }
                }
                SystemDiagnosticTracker.record(
                    appCtx,
                    eventType = "WORK_FAILED",
                    componentName = "BackupSyncWorker",
                    status = outcomeLabel,
                    details = t.message ?: "Kegagalan BackupSyncWorker",
                    exceptionClass = t.javaClass.simpleName
                )
                SystemDiagnosticTracker.recordSchedulerEvent(
                    context = appCtx,
                    eventType = "SCHEDULER_FAILED",
                    uniqueWorkName = WORK_PENDING_RECOVERY,
                    workId = workId,
                    schedulerType = "WORK_MANAGER",
                    triggerSource = triggerSource,
                    workState = when {
                        canRetryNow -> "ENQUEUED_RETRY"
                        shouldRecoverWithCooldown -> "ENQUEUED_COOLDOWN_RECOVERY"
                        else -> "FAILED_PERMANENT"
                    },
                    runAttemptCount = runAttemptCount,
                    durationMs = durationMs,
                    resultStatus = outcomeLabel,
                    errorClass = t.javaClass.simpleName,
                    errorReason = t.message ?: "BackupSyncWorker error",
                    constraintsSummary = "network=${settings.networkPolicy.name}"
                )
                SystemDiagnosticTracker.recordMemorySnapshot(
                    context = appCtx,
                    stage = "BACKGROUND_WORK_FAILED_SYNC_WORKER",
                    componentName = "BackupSyncWorker"
                )
                when {
                    canRetryNow -> Result.retry()
                    shouldRecoverWithCooldown -> Result.success()
                    else -> Result.failure()
                }
            } finally {
                withContext(NonCancellable) {
                    activeWorkerNames.remove(WORK_PENDING_RECOVERY)
                    val remWorkers = BackupForegroundService.activeServiceWorkersCounter.decrementAndGet().coerceAtLeast(0)
                    if (!BackupForegroundService.isServiceCurrentlyForeground &&
                        (!locator.isOrchestratorInitialized || !locator.orchestrator.hasActiveTransfersOrDownloads())
                    ) {
                        runCatching {
                            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                            nm?.cancel(BackupForegroundService.NOTIFICATION_ID)
                        }
                    }
                    SystemDiagnosticTracker.recordActiveConcurrency(
                        context = appCtx,
                        activeWorkers = remWorkers,
                        activeCoroutines = if (locator.isOrchestratorInitialized) locator.orchestrator.currentActiveCoroutinesCount() else 0,
                        componentName = "BackupSyncWorker"
                    )
                    if (!willReturnRetry) {
                        scheduleDelayedRetryRecoveryIfNeeded(
                            context = appCtx,
                            fromWorkerWorkId = workId,
                            triggerSource = "BACKUP_SYNC_RETRY_WAIT"
                        )
                        if (shouldRecoverWithCooldown || wasCancelled) {
                            scheduleCooldownPendingRecoveryIfNeeded(
                                context = appCtx,
                                fromWorkerWorkId = workId,
                                delayMs = if (wasCancelled) 30_000L else 120_000L,
                                triggerSource = if (wasCancelled) "BACKUP_SYNC_CANCEL_RECOVERY" else "BACKUP_SYNC_EXHAUSTED_COOLDOWN"
                            )
                        }
                    }
                    BackupForegroundService.releaseWakeLockQuietly(wakeLock)
                }
            }
        }

        /**
         * Mengembalikan kebijakan pendaftaran untuk `WORK_MEDIA_EVENT`:
         * - `KEEP` saat dipanggil untuk memastikan trigger aktif (mencegah pembatalan worker yang sedang berjalan/menunggu).
         * - `APPEND_OR_REPLACE` hanya saat re-arm tepat setelah `MediaContentTriggerWorker` selesai mengeksekusi trigger.
         */
        fun resolveMediaTriggerWorkPolicy(rearmAfterTriggerCompletion: Boolean): ExistingWorkPolicy {
            return if (rearmAfterTriggerCompletion) {
                ExistingWorkPolicy.APPEND_OR_REPLACE
            } else {
                ExistingWorkPolicy.KEEP
            }
        }

        /**
         * Mengembalikan kebijakan pendaftaran untuk `WORK_PENDING_RECOVERY` (`UNIQUE_IMMEDIATE_WORK`):
         * Selalu `KEEP` agar pekerjaan upload yang sedang aktif tidak pernah membatalkan dirinya sendiri.
         */
        fun resolveImmediateQueueWorkPolicy(): ExistingWorkPolicy = ExistingWorkPolicy.KEEP

        fun resolveSafReconciliationWorkPolicy(): ExistingWorkPolicy = ExistingWorkPolicy.KEEP

        fun resolveRequiredNetworkType(policyMode: NetworkPolicyMode): NetworkType {
            return resolveNetworkTypeForPolicy(policyMode)
        }

        fun resolveNetworkTypeForPolicy(policyMode: NetworkPolicyMode): NetworkType {
            return when (policyMode) {
                NetworkPolicyMode.WIFI_ONLY -> NetworkType.UNMETERED
                NetworkPolicyMode.CELLULAR_ONLY -> NetworkType.METERED
                NetworkPolicyMode.WIFI_AND_CELLULAR -> NetworkType.CONNECTED
            }
        }

        /**
         * Memastikan seluruh jadwal persisten WorkManager (`WORK_PERIODIC_RECONCILIATION` 30 menit &
         * `WORK_MEDIA_EVENT` ContentUriTrigger) terdaftar secara idempoten tanpa mereset timer periodik
         * atau membatalkan worker yang sedang aktif.
         */
        fun ensurePersistentSchedulesRegistered(
            context: Context,
            autoBackupEnabled: Boolean = true,
            policyMode: NetworkPolicyMode = NetworkPolicyMode.WIFI_AND_CELLULAR,
            forceUpdate: Boolean = false,
            triggerSource: String = "SYSTEM_INIT"
        ) {
            scheduleOrUpdatePeriodicWork(
                context = context,
                autoBackupEnabled = autoBackupEnabled,
                policyMode = policyMode,
                forceUpdate = forceUpdate,
                triggerSource = triggerSource
            )
        }

        fun scheduleOrUpdatePeriodicWork(
            context: Context,
            autoBackupEnabled: Boolean,
            policyMode: NetworkPolicyMode,
            forceUpdate: Boolean = false,
            triggerSource: String = "scheduleOrUpdatePeriodicWork"
        ) {
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper() &&
                !Build.FINGERPRINT.equals("robolectric", ignoreCase = true)
            ) {
                val appCtx = context.applicationContext
                ServiceLocator.getInstance(appCtx).engineScope.launch(Dispatchers.IO) {
                    scheduleOrUpdatePeriodicWork(
                        context = appCtx,
                        autoBackupEnabled = autoBackupEnabled,
                        policyMode = policyMode,
                        forceUpdate = forceUpdate,
                        triggerSource = triggerSource
                    )
                }
                return
            }
            runCatching {
                val appCtx = context.applicationContext
                val workManager = getWorkManagerSafe(appCtx)
                MediaTriggerJobService.cancelAllLegacySystemJobs(appCtx)
                BootRecoveryReceiver.cancelKeepAliveAlarm(appCtx)

                if (!autoBackupEnabled) {
                    lastRegisteredPeriodicConfigSignature = null
                    workManager.cancelUniqueWork(WORK_PERIODIC_RECONCILIATION)
                    workManager.cancelUniqueWork(WORK_PENDING_RECOVERY)
                    workManager.cancelUniqueWork(WORK_MEDIA_EVENT)
                    workManager.cancelUniqueWork(WORK_MEDIA_IMMEDIATE_SCAN)
                    workManager.cancelUniqueWork(WORK_SAF_RECONCILIATION)
                    BackupForegroundService.stopQueueTransferService(appCtx)

                    SystemDiagnosticTracker.record(
                        appCtx,
                        eventType = "WORK_CANCELLED",
                        componentName = "WorkManager",
                        status = "CANCELLED",
                        details = "Semua pekerjaan WorkManager dibatalkan karena Auto Backup OFF"
                    )
                    SystemDiagnosticTracker.recordSchedulerEvent(
                        context = appCtx,
                        eventType = "SCHEDULER_CANCELLED",
                        uniqueWorkName = "ALL_UNIQUE_WORKS",
                        workId = "ALL",
                        schedulerType = "WORK_MANAGER",
                        triggerSource = triggerSource,
                        workState = "CANCELLED",
                        resultStatus = "CANCELLED",
                        constraintsSummary = "autoBackupEnabled=false"
                    )
                    return@runCatching
                }

                val snap = ServiceLocator.getInstance(appCtx).preferences.getOrHydrateCachedSnapshot()
                // Periodic Reconciliation TIDAK menggunakan network constraint agar pemindaian lokal tetap jalan saat offline
                val periodicConstraints = Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.NOT_REQUIRED)
                    .setRequiresBatteryNotLow(snap.pauseOnLowBattery)
                    .setRequiresCharging(snap.requireCharging)
                    .build()

                val configSignature = "interval=${PERIODIC_RECONCILIATION_INTERVAL_MINUTES}m|batt=${snap.pauseOnLowBattery}|chg=${snap.requireCharging}"
                val existingInfos = runCatching {
                    workManager.getWorkInfosForUniqueWork(WORK_PERIODIC_RECONCILIATION).get()
                }.getOrDefault(emptyList())
                val activePeriodicInfo = existingInfos.firstOrNull {
                    it.state == androidx.work.WorkInfo.State.ENQUEUED ||
                        it.state == androidx.work.WorkInfo.State.RUNNING ||
                        it.state == androidx.work.WorkInfo.State.BLOCKED
                }

                if (activePeriodicInfo != null && !forceUpdate &&
                    (lastRegisteredPeriodicConfigSignature == null || lastRegisteredPeriodicConfigSignature == configSignature)
                ) {
                    lastRegisteredPeriodicConfigSignature = configSignature
                    SystemDiagnosticTracker.recordSchedulerEvent(
                        context = appCtx,
                        eventType = "SCHEDULER_DUPLICATE_PREVENTED",
                        uniqueWorkName = WORK_PERIODIC_RECONCILIATION,
                        workId = activePeriodicInfo.id.toString(),
                        schedulerType = "WORK_MANAGER",
                        triggerSource = triggerSource,
                        workState = activePeriodicInfo.state.name,
                        runAttemptCount = activePeriodicInfo.runAttemptCount,
                        resultStatus = "SKIPPED_ALREADY_ACTIVE_KEEP",
                        constraintsSummary = configSignature
                    )
                } else {
                    val periodicRequest = PeriodicWorkRequestBuilder<PeriodicReconciliationWorker>(
                        PERIODIC_RECONCILIATION_INTERVAL_MINUTES,
                        TimeUnit.MINUTES,
                        PERIODIC_RECONCILIATION_FLEX_MINUTES,
                        TimeUnit.MINUTES
                    )
                        .setConstraints(periodicConstraints)
                        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                        .addTag(WORK_PERIODIC_RECONCILIATION)
                        .build()

                    val isUpdate = activePeriodicInfo != null &&
                        (forceUpdate || (lastRegisteredPeriodicConfigSignature != null && lastRegisteredPeriodicConfigSignature != configSignature))
                    val periodicPolicy = if (isUpdate) {
                        ExistingPeriodicWorkPolicy.UPDATE
                    } else {
                        ExistingPeriodicWorkPolicy.KEEP
                    }

                    workManager.enqueueUniquePeriodicWork(
                        WORK_PERIODIC_RECONCILIATION,
                        periodicPolicy,
                        periodicRequest
                    )
                    lastRegisteredPeriodicConfigSignature = configSignature

                    runCatching {
                        SystemDiagnosticTracker.record(
                            appCtx,
                            eventType = "WORK_SCHEDULED",
                            componentName = "WorkManager",
                            status = if (isUpdate) "UPDATED" else "SCHEDULED",
                            details = "WORK_PERIODIC_RECONCILIATION dijadwalkan setiap $PERIODIC_RECONCILIATION_INTERVAL_MINUTES menit (policy=$periodicPolicy)"
                        )
                        SystemDiagnosticTracker.recordSchedulerEvent(
                            context = appCtx,
                            eventType = if (isUpdate) "SCHEDULER_UPDATED" else "SCHEDULER_REGISTERED",
                            uniqueWorkName = WORK_PERIODIC_RECONCILIATION,
                            workId = (activePeriodicInfo?.id ?: periodicRequest.id).toString(),
                            schedulerType = "WORK_MANAGER",
                            triggerSource = triggerSource,
                            workState = activePeriodicInfo?.state?.name ?: "ENQUEUED",
                            runAttemptCount = activePeriodicInfo?.runAttemptCount ?: 0,
                            resultStatus = if (isUpdate) "UPDATED" else "REGISTERED",
                            constraintsSummary = configSignature
                        )
                    }
                }

                scheduleMediaContentTriggerWork(
                    context = appCtx,
                    autoBackupEnabled = true,
                    policyMode = policyMode,
                    rearmAfterTriggerCompletion = false,
                    triggerSource = triggerSource
                )
            }.onFailure { err ->
                runCatching {
                    SystemDiagnosticTracker.record(
                        context,
                        eventType = "WORK_FAILED",
                        componentName = "WorkManager",
                        status = "FAILED",
                        details = err.message ?: "Gagal menjadwalkan pekerjaan periodik",
                        exceptionClass = err.javaClass.simpleName
                    )
                    SystemDiagnosticTracker.recordSchedulerEvent(
                        context = context,
                        eventType = "SCHEDULER_FAILED",
                        uniqueWorkName = WORK_PERIODIC_RECONCILIATION,
                        schedulerType = "WORK_MANAGER",
                        triggerSource = triggerSource,
                        workState = "FAILED",
                        resultStatus = "REGISTRATION_FAILED",
                        errorClass = err.javaClass.simpleName,
                        errorReason = err.message
                    )
                }
            }
        }

        /**
         * Mendaftarkan ContentUriTrigger tingkat sistem operasi Android (WorkManager) menggunakan
         * `MediaContentTriggerWorker` (`WORK_MEDIA_EVENT`) dan `ExistingWorkPolicy.KEEP`
         * agar tidak pernah membatalkan worker yang sedang aktif.
         */
        fun scheduleMediaContentTriggerWork(
            context: Context,
            autoBackupEnabled: Boolean = true,
            policyMode: NetworkPolicyMode = NetworkPolicyMode.WIFI_AND_CELLULAR,
            rearmAfterTriggerCompletion: Boolean = false,
            triggerSource: String = "scheduleMediaContentTriggerWork",
            currentWorkId: String? = null,
            forceReplace: Boolean = false
        ) {
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper() &&
                !Build.FINGERPRINT.equals("robolectric", ignoreCase = true)
            ) {
                val appCtx = context.applicationContext
                ServiceLocator.getInstance(appCtx).engineScope.launch(Dispatchers.IO) {
                    scheduleMediaContentTriggerWork(
                        context = appCtx,
                        autoBackupEnabled = autoBackupEnabled,
                        policyMode = policyMode,
                        rearmAfterTriggerCompletion = rearmAfterTriggerCompletion,
                        triggerSource = triggerSource,
                        currentWorkId = currentWorkId,
                        forceReplace = forceReplace
                    )
                }
                return
            }
            runCatching {
                val appCtx = context.applicationContext
                val workManager = getWorkManagerSafe(appCtx)
                if (!autoBackupEnabled) {
                    workManager.cancelUniqueWork(WORK_MEDIA_EVENT)
                    SystemDiagnosticTracker.record(
                        appCtx,
                        eventType = "WORK_CANCELLED",
                        componentName = "WorkManager",
                        status = "CANCELLED",
                        details = "WORK_MEDIA_EVENT dibatalkan"
                    )
                    SystemDiagnosticTracker.recordSchedulerEvent(
                        context = appCtx,
                        eventType = "SCHEDULER_CANCELLED",
                        uniqueWorkName = WORK_MEDIA_EVENT,
                        schedulerType = "WORK_MANAGER",
                        triggerSource = triggerSource,
                        workState = "CANCELLED",
                        resultStatus = "CANCELLED"
                    )
                    return@runCatching
                }

                val existingInfos = runCatching {
                    workManager.getWorkInfosForUniqueWork(WORK_MEDIA_EVENT).get()
                }.getOrDefault(emptyList())
                val alreadyEnqueuedOther = existingInfos.firstOrNull {
                    it.state == androidx.work.WorkInfo.State.ENQUEUED &&
                        (currentWorkId == null || it.id.toString() != currentWorkId)
                }
                val runningOther = existingInfos.firstOrNull {
                    it.state == androidx.work.WorkInfo.State.RUNNING &&
                        (currentWorkId == null || it.id.toString() != currentWorkId)
                }
                val hasAnyLiveOrRunning = existingInfos.any {
                    it.state == androidx.work.WorkInfo.State.ENQUEUED ||
                        it.state == androidx.work.WorkInfo.State.RUNNING
                }
                val activeInfo = alreadyEnqueuedOther ?: runningOther ?: existingInfos.firstOrNull {
                    hasAnyLiveOrRunning && it.state == androidx.work.WorkInfo.State.BLOCKED
                }

                if ((!forceReplace && !rearmAfterTriggerCompletion && activeInfo != null) ||
                    (rearmAfterTriggerCompletion && alreadyEnqueuedOther != null)
                ) {
                    val skippedInfo = alreadyEnqueuedOther ?: activeInfo!!
                    SystemDiagnosticTracker.recordSchedulerEvent(
                        context = appCtx,
                        eventType = "SCHEDULER_DUPLICATE_PREVENTED",
                        uniqueWorkName = WORK_MEDIA_EVENT,
                        workId = skippedInfo.id.toString(),
                        schedulerType = "WORK_MANAGER",
                        triggerSource = triggerSource,
                        workState = skippedInfo.state.name,
                        runAttemptCount = skippedInfo.runAttemptCount,
                        resultStatus = "SKIPPED_ALREADY_ACTIVE_KEEP",
                        constraintsSummary = "contentUriTrigger=MediaStore,network=NOT_REQUIRED"
                    )
                    return@runCatching
                }

                val constraintBuilder = Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.NOT_REQUIRED)
                    .addContentUriTrigger(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true)
                    .addContentUriTrigger(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true)
                    .addContentUriTrigger(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, true)
                    .addContentUriTrigger(MediaStore.Files.getContentUri("external"), true)
                    .setTriggerContentUpdateDelay(1, TimeUnit.SECONDS)
                    .setTriggerContentMaxDelay(3, TimeUnit.SECONDS)

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    constraintBuilder.addContentUriTrigger(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        true
                    )
                }

                val triggerRequest = OneTimeWorkRequestBuilder<MediaContentTriggerWorker>()
                    .setConstraints(constraintBuilder.build())
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
                    .addTag(WORK_MEDIA_EVENT)
                    .build()

                val hasRunningSelf = existingInfos.any {
                    it.state == androidx.work.WorkInfo.State.RUNNING &&
                        (currentWorkId == null || it.id.toString() == currentWorkId)
                }
                val hasOrphanBlocked = !hasAnyLiveOrRunning && existingInfos.any {
                    it.state == androidx.work.WorkInfo.State.BLOCKED
                }
                val policy = when {
                    forceReplace -> ExistingWorkPolicy.REPLACE
                    rearmAfterTriggerCompletion && hasRunningSelf -> ExistingWorkPolicy.APPEND_OR_REPLACE
                    rearmAfterTriggerCompletion -> ExistingWorkPolicy.REPLACE
                    hasOrphanBlocked -> ExistingWorkPolicy.REPLACE
                    else -> resolveMediaTriggerWorkPolicy(false)
                }
                workManager.enqueueUniqueWork(
                    WORK_MEDIA_EVENT,
                    policy,
                    triggerRequest
                )

                runCatching {
                    SystemDiagnosticTracker.record(
                        appCtx,
                        eventType = "WORK_SCHEDULED",
                        componentName = "WorkManager",
                        status = "SCHEDULED",
                        details = "WORK_MEDIA_EVENT dijadwalkan (policy=$policy, rearm=$rearmAfterTriggerCompletion)"
                    )
                    SystemDiagnosticTracker.recordSchedulerEvent(
                        context = appCtx,
                        eventType = if (rearmAfterTriggerCompletion) "SCHEDULER_UPDATED" else "SCHEDULER_REGISTERED",
                        uniqueWorkName = WORK_MEDIA_EVENT,
                        workId = triggerRequest.id.toString(),
                        schedulerType = "WORK_MANAGER",
                        triggerSource = triggerSource,
                        workState = "ENQUEUED",
                        existingWorkPolicy = policy.name,
                        resultStatus = if (rearmAfterTriggerCompletion) "REARMED" else "REGISTERED",
                        constraintsSummary = "contentUriTrigger=MediaStore,network=NOT_REQUIRED,policy=$policy"
                    )
                }
            }.onFailure { err ->
                runCatching {
                    SystemDiagnosticTracker.record(
                        context,
                        eventType = "WORK_FAILED",
                        componentName = "WorkManager",
                        status = "FAILED",
                        details = err.message ?: "Gagal menjadwalkan trigger work",
                        exceptionClass = err.javaClass.simpleName
                    )
                    SystemDiagnosticTracker.recordSchedulerEvent(
                        context = context,
                        eventType = "SCHEDULER_FAILED",
                        uniqueWorkName = WORK_MEDIA_EVENT,
                        schedulerType = "WORK_MANAGER",
                        triggerSource = triggerSource,
                        workState = "FAILED",
                        resultStatus = "REGISTRATION_FAILED",
                        errorClass = err.javaClass.simpleName,
                        errorReason = err.message
                    )
                }
            }
        }

        /**
         * Menjadwalkan pemindaian MediaStore one-time (`WORK_MEDIA_IMMEDIATE_SCAN`) dengan kebijakan `KEEP`
         * serta menandai dirty-state agar tidak bertabrakan dengan listener persisten `WORK_MEDIA_EVENT`.
         */
        fun enqueueMediaEventScan(
            context: Context,
            changedUris: Collection<android.net.Uri> = emptyList(),
            triggerSource: String = "MEDIA_EVENT"
        ) {
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper() &&
                !Build.FINGERPRINT.equals("robolectric", ignoreCase = true)
            ) {
                val appCtx = context.applicationContext
                markMediaEventDirty(appCtx, changedUris, triggerSource)
                ServiceLocator.getInstance(appCtx).engineScope.launch(Dispatchers.IO) {
                    enqueueMediaEventScan(appCtx, changedUris, triggerSource)
                }
                return
            }
            runCatching {
                val appCtx = context.applicationContext
                val snap = ServiceLocator.getInstance(appCtx).preferences.getOrHydrateCachedSnapshot()
                if (!snap.autoBackupEnabled) return@runCatching
                markMediaEventDirty(appCtx, changedUris, triggerSource)
                val wm = getWorkManagerSafe(appCtx)
                val existing = runCatching { wm.getWorkInfosForUniqueWork(WORK_MEDIA_IMMEDIATE_SCAN).get() }.getOrDefault(emptyList())
                val runningNowInfo = existing.firstOrNull {
                    it.state == androidx.work.WorkInfo.State.RUNNING
                }
                val immediateEnqueuedInfo = existing.firstOrNull {
                    it.state == androidx.work.WorkInfo.State.ENQUEUED &&
                        TAG_IS_PENDING_FOLLOWUP_DELAYED !in it.tags
                }
                val delayedFollowUpOnly = existing.any {
                    it.state == androidx.work.WorkInfo.State.ENQUEUED &&
                        TAG_IS_PENDING_FOLLOWUP_DELAYED in it.tags
                }
                val coalesceTarget = runningNowInfo ?: immediateEnqueuedInfo
                if (coalesceTarget != null || isWorkerCurrentlyActiveInMemory(WORK_MEDIA_IMMEDIATE_SCAN)) {
                    SystemDiagnosticTracker.recordSchedulerEvent(
                        context = appCtx,
                        eventType = "SCHEDULER_DUPLICATE_PREVENTED",
                        uniqueWorkName = WORK_MEDIA_IMMEDIATE_SCAN,
                        workId = coalesceTarget?.id?.toString() ?: "ACTIVE_IN_MEMORY",
                        schedulerType = "WORK_MANAGER",
                        triggerSource = triggerSource,
                        workState = coalesceTarget?.state?.name ?: "RUNNING",
                        resultStatus = "COALESCED_INTO_IMMEDIATE_WORKER_VIA_DIRTY_FLAG",
                        constraintsSummary = "policy=KEEP,dirtyFlag=true"
                    )
                    return@runCatching
                }

                val data = androidx.work.Data.Builder()
                    .putString(KEY_TRIGGER_SOURCE, triggerSource)
                    .putStringArray(KEY_CHANGED_URIS, changedUris.map { it.toString() }.toTypedArray())
                    .build()

                val request = OneTimeWorkRequestBuilder<MediaContentTriggerWorker>()
                    .setInputData(data)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.NOT_REQUIRED).build())
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
                    .addTag(WORK_MEDIA_IMMEDIATE_SCAN)
                    .build()

                val effectivePolicy = if (delayedFollowUpOnly) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
                wm.enqueueUniqueWork(WORK_MEDIA_IMMEDIATE_SCAN, effectivePolicy, request)
                SystemDiagnosticTracker.recordSchedulerEvent(
                    context = appCtx,
                    eventType = "SCHEDULER_REGISTERED",
                    uniqueWorkName = WORK_MEDIA_IMMEDIATE_SCAN,
                    workId = request.id.toString(),
                    schedulerType = "WORK_MANAGER",
                    triggerSource = triggerSource,
                    workState = "ENQUEUED",
                    existingWorkPolicy = effectivePolicy.name,
                    resultStatus = if (delayedFollowUpOnly) "REPLACED_DELAYED_FOLLOWUP" else "ENQUEUED",
                    constraintsSummary = "network=NOT_REQUIRED,expedited=false,policy=$effectivePolicy"
                )
            }
        }

        /**
         * Menjadwalkan pengecekan ulang terbatas via WorkManager untuk file `IS_PENDING = 1`
         * agar tidak tertahan apabila proses aplikasi berhenti sebelum penulisan kamera/unduhan selesai.
         * Maksimal 3 kali (`6s -> 18s -> 45s`) tanpa loop permanen.
         */
        fun schedulePendingWriteFollowUpWork(
            context: Context,
            attempt: Int = 0,
            triggerSource: String = "IS_PENDING_FOLLOWUP"
        ) {
            if (attempt < 0 || attempt >= MAX_PENDING_WRITE_FOLLOWUP_ATTEMPTS) return
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper() &&
                !Build.FINGERPRINT.equals("robolectric", ignoreCase = true)
            ) {
                val appCtx = context.applicationContext
                ServiceLocator.getInstance(appCtx).engineScope.launch(Dispatchers.IO) {
                    schedulePendingWriteFollowUpWork(appCtx, attempt, triggerSource)
                }
                return
            }
            runCatching {
                val appCtx = context.applicationContext
                val locator = ServiceLocator.getInstance(appCtx)
                val snap = locator.preferences.getOrHydrateCachedSnapshot()
                if (!snap.autoBackupEnabled) return@runCatching

                val delayMs = when (attempt) {
                    0 -> 2_000L
                    1 -> 5_000L
                    2 -> 12_000L
                    3 -> 30_000L
                    else -> 60_000L
                }
                val wm = getWorkManagerSafe(appCtx)
                val existing = runCatching {
                    wm.getWorkInfosForUniqueWork(WORK_MEDIA_IMMEDIATE_SCAN).get()
                }.getOrDefault(emptyList())
                val hasWaitingEnqueued = existing.any { it.state == androidx.work.WorkInfo.State.ENQUEUED }
                if (attempt > 0 && hasWaitingEnqueued) {
                    return@runCatching
                }

                val data = androidx.work.Data.Builder()
                    .putString(KEY_TRIGGER_SOURCE, triggerSource)
                    .putInt(KEY_PENDING_WRITE_ATTEMPT, attempt)
                    .build()

                val request = OneTimeWorkRequestBuilder<MediaContentTriggerWorker>()
                    .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                    .setInputData(data)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.NOT_REQUIRED).build())
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
                    .addTag(WORK_MEDIA_IMMEDIATE_SCAN)
                    .addTag(TAG_IS_PENDING_FOLLOWUP_DELAYED)
                    .build()

                val isActiveNow = isWorkerCurrentlyActiveInMemory(WORK_MEDIA_IMMEDIATE_SCAN) ||
                    existing.any { it.state == androidx.work.WorkInfo.State.RUNNING }
                val policy = when {
                    isActiveNow -> ExistingWorkPolicy.APPEND_OR_REPLACE
                    attempt > 0 -> ExistingWorkPolicy.REPLACE
                    else -> ExistingWorkPolicy.KEEP
                }
                wm.enqueueUniqueWork(WORK_MEDIA_IMMEDIATE_SCAN, policy, request)
                SystemDiagnosticTracker.recordSchedulerEvent(
                    context = appCtx,
                    eventType = if (attempt > 0) "SCHEDULER_UPDATED" else "SCHEDULER_REGISTERED",
                    uniqueWorkName = WORK_MEDIA_IMMEDIATE_SCAN,
                    workId = request.id.toString(),
                    schedulerType = "WORK_MANAGER",
                    triggerSource = triggerSource,
                    workState = "ENQUEUED",
                    existingWorkPolicy = policy.name,
                    resultStatus = "ENQUEUED_IS_PENDING_FOLLOWUP",
                    constraintsSummary = "network=NOT_REQUIRED,delayMs=$delayMs,attempt=$attempt,policy=$policy"
                )
            }
        }

        /**
         * Menjadwalkan rekonsiliasi inkremental SAF (`WORK_SAF_RECONCILIATION`) dengan kebijakan `KEEP`
         * serta mencatat dirty SAF tree URI agar folder baru/berubah tidak pernah hilang saat worker aktif.
         */
        fun scheduleSafReconciliationWork(
            context: Context,
            dirtyTreeUris: Set<String> = emptySet(),
            triggerSource: String = "SAF_RECONCILIATION"
        ) {
            val firstUri = dirtyTreeUris.firstOrNull()?.let { runCatching { android.net.Uri.parse(it) }.getOrNull() }
            if (dirtyTreeUris.size > 1) {
                markSafEventDirty(
                    context = context,
                    treeUris = dirtyTreeUris.mapNotNull { runCatching { android.net.Uri.parse(it) }.getOrNull() },
                    triggerSource = triggerSource
                )
            }
            enqueueSafReconciliation(
                context = context,
                treeUri = firstUri,
                triggerSource = triggerSource
            )
        }

        fun enqueueSafReconciliation(
            context: Context,
            treeUri: android.net.Uri? = null,
            triggerSource: String = "SAF_RECONCILIATION"
        ) {
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper() &&
                !Build.FINGERPRINT.equals("robolectric", ignoreCase = true)
            ) {
                val appCtx = context.applicationContext
                markSafEventDirty(appCtx, listOfNotNull(treeUri), triggerSource)
                ServiceLocator.getInstance(appCtx).engineScope.launch(Dispatchers.IO) {
                    enqueueSafReconciliation(appCtx, treeUri, triggerSource)
                }
                return
            }
            runCatching {
                val appCtx = context.applicationContext
                markSafEventDirty(appCtx, listOfNotNull(treeUri), triggerSource)
                val wm = getWorkManagerSafe(appCtx)
                val existing = runCatching { wm.getWorkInfosForUniqueWork(WORK_SAF_RECONCILIATION).get() }.getOrDefault(emptyList())
                val runningInfo = existing.firstOrNull {
                    it.state == androidx.work.WorkInfo.State.RUNNING ||
                        it.state == androidx.work.WorkInfo.State.ENQUEUED
                }
                if (runningInfo != null || isWorkerCurrentlyActiveInMemory(WORK_SAF_RECONCILIATION)) {
                    SystemDiagnosticTracker.recordSchedulerEvent(
                        context = appCtx,
                        eventType = "SCHEDULER_DUPLICATE_PREVENTED",
                        uniqueWorkName = WORK_SAF_RECONCILIATION,
                        workId = runningInfo?.id?.toString() ?: "ACTIVE_IN_MEMORY",
                        schedulerType = "WORK_MANAGER",
                        triggerSource = triggerSource,
                        workState = runningInfo?.state?.name ?: "RUNNING",
                        resultStatus = "COALESCED_INTO_SAF_WORKER_VIA_DIRTY_FLAG",
                        constraintsSummary = "policy=KEEP,dirtySafTrees=${pendingDirtySafTreeUris.size}"
                    )
                    return@runCatching
                }

                val data = androidx.work.Data.Builder()
                    .putString(KEY_TRIGGER_SOURCE, triggerSource)
                    .putString(KEY_SAF_TREE_URI, treeUri?.toString() ?: "")
                    .build()

                val request = OneTimeWorkRequestBuilder<SafReconciliationWorker>()
                    .setInputData(data)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.NOT_REQUIRED).build())
                    .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 20, TimeUnit.SECONDS)
                    .addTag(WORK_SAF_RECONCILIATION)
                    .build()

                wm.enqueueUniqueWork(
                    WORK_SAF_RECONCILIATION,
                    resolveSafReconciliationWorkPolicy(),
                    request
                )
                SystemDiagnosticTracker.recordSchedulerEvent(
                    context = appCtx,
                    eventType = "SCHEDULER_REGISTERED",
                    uniqueWorkName = WORK_SAF_RECONCILIATION,
                    workId = request.id.toString(),
                    schedulerType = "WORK_MANAGER",
                    triggerSource = triggerSource,
                    workState = "ENQUEUED",
                    resultStatus = "ENQUEUED_KEEP",
                    constraintsSummary = "network=NOT_REQUIRED,policy=KEEP"
                )
            }
        }

        /**
         * Menjadwalkan worker pemulihan & pemrosesan antrean upload (`WORK_PENDING_RECOVERY`)
         * dengan constraint jaringan sesuai `NetworkPolicyMode` dan kebijakan `ExistingWorkPolicy.KEEP`.
         */
        fun scheduleImmediateWork(
            context: Context,
            policyMode: NetworkPolicyMode? = null,
            triggerSource: String = "PENDING_RECOVERY"
        ) {
            enqueuePendingRecoveryWork(
                context = context,
                policyMode = policyMode,
                triggerSource = triggerSource
            )
        }

        fun enqueuePendingRecoveryWork(
            context: Context,
            policyMode: NetworkPolicyMode? = null,
            triggerSource: String = "PENDING_RECOVERY"
        ) {
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper() &&
                !Build.FINGERPRINT.equals("robolectric", ignoreCase = true)
            ) {
                val appCtx = context.applicationContext
                ServiceLocator.getInstance(appCtx).engineScope.launch(Dispatchers.IO) {
                    enqueuePendingRecoveryWork(appCtx, policyMode, triggerSource)
                }
                return
            }
            runCatching {
                val appCtx = context.applicationContext
                val locator = ServiceLocator.getInstance(appCtx)
                if (locator.isOrchestratorInitialized) {
                    locator.orchestrator.requestQueueRerun(isManualTrigger = false)
                }
                val snap = locator.preferences.getOrHydrateCachedSnapshot()
                if (!snap.autoBackupEnabled) return@runCatching

                val wm = getWorkManagerSafe(appCtx)
                val existing = runCatching { wm.getWorkInfosForUniqueWork(WORK_PENDING_RECOVERY).get() }.getOrDefault(emptyList())
                val activeInfo = existing.firstOrNull {
                    it.state == androidx.work.WorkInfo.State.RUNNING ||
                        it.state == androidx.work.WorkInfo.State.ENQUEUED
                }
                val networkType = resolveNetworkTypeForPolicy(policyMode ?: snap.networkPolicy)
                val constraintsSummary = "network=${networkType.name},policy=KEEP"

                if (activeInfo != null || isWorkerCurrentlyActiveInMemory(WORK_PENDING_RECOVERY)) {
                    dirtyQueueRerunFlag.set(true)
                    SystemDiagnosticTracker.recordSchedulerEvent(
                        context = appCtx,
                        eventType = "SCHEDULER_DUPLICATE_PREVENTED",
                        uniqueWorkName = WORK_PENDING_RECOVERY,
                        workId = activeInfo?.id?.toString() ?: "ACTIVE_IN_MEMORY",
                        schedulerType = "WORK_MANAGER",
                        triggerSource = triggerSource,
                        workState = activeInfo?.state?.name ?: "RUNNING",
                        runAttemptCount = activeInfo?.runAttemptCount ?: 0,
                        resultStatus = "SKIPPED_ALREADY_ENQUEUED_KEEP",
                        constraintsSummary = constraintsSummary
                    )
                    return@runCatching
                }

                val constraints = Constraints.Builder()
                    .setRequiredNetworkType(networkType)
                    .setRequiresBatteryNotLow(snap.pauseOnLowBattery)
                    .setRequiresCharging(snap.requireCharging)
                    .build()

                val data = androidx.work.Data.Builder()
                    .putString(KEY_TRIGGER_SOURCE, triggerSource)
                    .build()

                val canUseExpedited = !snap.pauseOnLowBattery && !snap.requireCharging
                val oneTimeBuilder = OneTimeWorkRequestBuilder<BackupSyncWorker>()
                    .setConstraints(constraints)
                    .setInputData(data)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
                    .addTag(WORK_PENDING_RECOVERY)
                if (canUseExpedited) {
                    oneTimeBuilder.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                }
                val oneTime = oneTimeBuilder.build()

                val hasOrphanBlocked = existing.any { it.state == androidx.work.WorkInfo.State.BLOCKED }
                val effectivePolicy = if (hasOrphanBlocked) {
                    ExistingWorkPolicy.REPLACE
                } else {
                    resolveImmediateQueueWorkPolicy()
                }
                wm.enqueueUniqueWork(
                    WORK_PENDING_RECOVERY,
                    effectivePolicy,
                    oneTime
                )

                runCatching {
                    SystemDiagnosticTracker.record(
                        appCtx,
                        eventType = "WORK_SCHEDULED",
                        componentName = "WorkManager",
                        status = "ENQUEUED",
                        details = "WORK_PENDING_RECOVERY didaftarkan untuk eksekusi antrean (source=$triggerSource)"
                    )
                    SystemDiagnosticTracker.recordSchedulerEvent(
                        context = appCtx,
                        eventType = "SCHEDULER_REGISTERED",
                        uniqueWorkName = WORK_PENDING_RECOVERY,
                        workId = oneTime.id.toString(),
                        schedulerType = "WORK_MANAGER",
                        triggerSource = triggerSource,
                        workState = "ENQUEUED",
                        resultStatus = "ENQUEUED_KEEP",
                        constraintsSummary = constraintsSummary
                    )
                }
            }.onFailure { err ->
                runCatching {
                    SystemDiagnosticTracker.record(
                        context,
                        eventType = "WORK_FAILED",
                        componentName = "WorkManager",
                        status = "FAILED",
                        details = err.message ?: "Gagal enqueue WORK_PENDING_RECOVERY",
                        exceptionClass = err.javaClass.simpleName
                    )
                    SystemDiagnosticTracker.recordSchedulerEvent(
                        context = context,
                        eventType = "SCHEDULER_FAILED",
                        uniqueWorkName = WORK_PENDING_RECOVERY,
                        schedulerType = "WORK_MANAGER",
                        triggerSource = triggerSource,
                        workState = "FAILED",
                        resultStatus = "ENQUEUE_FAILED",
                        errorClass = err.javaClass.simpleName,
                        errorReason = err.message
                    )
                }
            }
        }

        suspend fun scheduleDelayedRetryRecoveryIfNeeded(
            context: Context,
            fromWorkerWorkId: String? = null,
            triggerSource: String = "RETRY_WAIT_DELAYED"
        ) {
            runCatching {
                val appCtx = context.applicationContext
                val locator = ServiceLocator.getInstance(appCtx)
                val snap = locator.preferences.getSnapshot()
                if (!snap.autoBackupEnabled) return
                val now = System.currentTimeMillis()
                val pending = locator.dao.getPendingItemsForWorker()
                val nextRetryTime = pending.mapNotNull { item ->
                    if (item.status == com.example.data.db.JobStatus.RETRY_WAIT.name) {
                        item.nextRetryAt ?: (now + 10_000L)
                    } else null
                }.minOrNull() ?: return
                val delayMs = (nextRetryTime - now).coerceIn(5_000L, 180_000L)
                val wm = getWorkManagerSafe(appCtx)
                val existing = runCatching { wm.getWorkInfosForUniqueWork(WORK_PENDING_RECOVERY).get() }.getOrDefault(emptyList())
                val hasWaitingOther = existing.any {
                    (it.state == androidx.work.WorkInfo.State.ENQUEUED || it.state == androidx.work.WorkInfo.State.BLOCKED) &&
                        (fromWorkerWorkId == null || it.id.toString() != fromWorkerWorkId)
                }
                if (hasWaitingOther) return

                val networkType = resolveNetworkTypeForPolicy(snap.networkPolicy)
                val constraints = Constraints.Builder()
                    .setRequiredNetworkType(networkType)
                    .setRequiresBatteryNotLow(snap.pauseOnLowBattery)
                    .setRequiresCharging(snap.requireCharging)
                    .build()

                val data = androidx.work.Data.Builder()
                    .putString(KEY_TRIGGER_SOURCE, triggerSource)
                    .build()

                val request = OneTimeWorkRequestBuilder<BackupSyncWorker>()
                    .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                    .setConstraints(constraints)
                    .setInputData(data)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
                    .addTag(WORK_PENDING_RECOVERY)
                    .build()

                val isSelfRunning = fromWorkerWorkId != null && existing.any {
                    it.id.toString() == fromWorkerWorkId && it.state == androidx.work.WorkInfo.State.RUNNING
                }
                val policy = if (isSelfRunning) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP
                wm.enqueueUniqueWork(WORK_PENDING_RECOVERY, policy, request)
                SystemDiagnosticTracker.recordSchedulerEvent(
                    context = appCtx,
                    eventType = "SCHEDULER_REGISTERED",
                    uniqueWorkName = WORK_PENDING_RECOVERY,
                    workId = request.id.toString(),
                    schedulerType = "WORK_MANAGER",
                    triggerSource = triggerSource,
                    workState = "ENQUEUED",
                    existingWorkPolicy = policy.name,
                    resultStatus = "ENQUEUED_DELAYED_RETRY",
                    constraintsSummary = "network=${networkType.name},delayMs=$delayMs,policy=$policy"
                )
            }
        }

        suspend fun scheduleCooldownPendingRecoveryIfNeeded(
            context: Context,
            fromWorkerWorkId: String? = null,
            delayMs: Long = 120_000L,
            triggerSource: String = "BACKUP_SYNC_COOLDOWN_RECOVERY"
        ) {
            runCatching {
                val appCtx = context.applicationContext
                val locator = ServiceLocator.getInstance(appCtx)
                val snap = locator.preferences.getSnapshot()
                if (!snap.autoBackupEnabled) return
                if (!locator.orchestrator.hasRunnablePendingItems(isManualTrigger = false)) return

                val wm = getWorkManagerSafe(appCtx)
                val existing = runCatching { wm.getWorkInfosForUniqueWork(WORK_PENDING_RECOVERY).get() }.getOrDefault(emptyList())
                val hasWaitingOther = existing.any {
                    (it.state == androidx.work.WorkInfo.State.ENQUEUED || it.state == androidx.work.WorkInfo.State.BLOCKED) &&
                        (fromWorkerWorkId == null || it.id.toString() != fromWorkerWorkId)
                }
                if (hasWaitingOther) return

                val clampedDelayMs = delayMs.coerceIn(15_000L, 15 * 60_000L)
                val networkType = resolveNetworkTypeForPolicy(snap.networkPolicy)
                val constraints = Constraints.Builder()
                    .setRequiredNetworkType(networkType)
                    .setRequiresBatteryNotLow(snap.pauseOnLowBattery)
                    .setRequiresCharging(snap.requireCharging)
                    .build()

                val data = androidx.work.Data.Builder()
                    .putString(KEY_TRIGGER_SOURCE, triggerSource)
                    .build()

                val request = OneTimeWorkRequestBuilder<BackupSyncWorker>()
                    .setInitialDelay(clampedDelayMs, TimeUnit.MILLISECONDS)
                    .setConstraints(constraints)
                    .setInputData(data)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
                    .addTag(WORK_PENDING_RECOVERY)
                    .build()

                val isSelfRunning = fromWorkerWorkId != null && existing.any {
                    it.id.toString() == fromWorkerWorkId && it.state == androidx.work.WorkInfo.State.RUNNING
                }
                val policy = if (isSelfRunning) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE
                wm.enqueueUniqueWork(WORK_PENDING_RECOVERY, policy, request)
                SystemDiagnosticTracker.recordSchedulerEvent(
                    context = appCtx,
                    eventType = "SCHEDULER_REGISTERED",
                    uniqueWorkName = WORK_PENDING_RECOVERY,
                    workId = request.id.toString(),
                    schedulerType = "WORK_MANAGER",
                    triggerSource = triggerSource,
                    workState = "ENQUEUED",
                    existingWorkPolicy = policy.name,
                    resultStatus = "ENQUEUED_COOLDOWN_RECOVERY",
                    constraintsSummary = "network=${networkType.name},delayMs=$clampedDelayMs,policy=$policy"
                )
            }
        }

        fun enqueueImmediateQueuePass(context: Context) {
            enqueuePendingRecoveryWork(context, triggerSource = "enqueueImmediateQueuePass")
        }
    }
}

/**
 * Memulihkan penjadwalan Auto Backup secara bersih melalui WorkManager
 * begitu ponsel menyala kembali (`BOOT_COMPLETED` / `LOCKED_BOOT_COMPLETED` / `MY_PACKAGE_REPLACED`).
 *
 * Aturan Tahap 4 (Background Scheduler Consolidation):
 * 1. TIDAK menjalankan full scan berat secara langsung di dalam `BroadcastReceiver`.
 * 2. TIDAK menjadwalkan `AlarmManager` heartbeat berulang.
 * 3. TIDAK menjadwalkan ulang secara membabi buta; memverifikasi dan memulihkan unique work
 *    WorkManager (`WORK_PERIODIC_RECONCILIATION`, `WORK_MEDIA_EVENT`, dan `WORK_PENDING_RECOVERY`).
 */
class BootRecoveryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val mainStartNs = System.nanoTime()
        val action = intent?.action ?: return
        val supportedActions = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_USER_PRESENT,
            Intent.ACTION_POWER_CONNECTED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON",
            ACTION_KEEP_ALIVE_ALARM,
            ACTION_NOTIFICATION_DISMISSED
        )
        if (action !in supportedActions) return

        val appCtx = context.applicationContext
        val locator = ServiceLocator.getInstance(appCtx)
        val cachedSettings = locator.preferences.getCachedSnapshot()

        // Bersihkan legacy AlarmManager atau JobScheduler jika masih ada
        cancelKeepAliveAlarm(appCtx)
        MediaTriggerJobService.cancelAllLegacySystemJobs(appCtx)

        if (action == ACTION_KEEP_ALIVE_ALARM) {
            SystemDiagnosticTracker.recordSchedulerEvent(
                context = appCtx,
                eventType = "SCHEDULER_DUPLICATE_PREVENTED",
                uniqueWorkName = "LEGACY_KEEP_ALIVE_ALARM",
                workId = KEEP_ALIVE_REQUEST_CODE.toString(),
                schedulerType = "LEGACY_ALARM_MANAGER",
                triggerSource = action,
                workState = "CANCELLED",
                resultStatus = "HEARTBEAT_ALARM_RETIRED"
            )
            return
        }

        if (action == ACTION_NOTIFICATION_DISMISSED) {
            if (cachedSettings.autoBackupEnabled &&
                locator.isOrchestratorInitialized &&
                locator.orchestrator.hasActiveTransfersOrDownloads()
            ) {
                BackupForegroundService.ensureStandbyNotificationActive(appCtx, forceRepost = true)
            }
            return
        }

        BackupForegroundService.recordDiagnostic(
            status = ForegroundStartStatus.DELEGATED_TO_WORKMANAGER,
            action = action,
            reason = "Broadcast sistem ($action) diterima; memulihkan jadwal WorkManager secara idempoten tanpa menjalankan full scan di BroadcastReceiver."
        )
        SystemDiagnosticTracker.record(
            appCtx,
            eventType = "PROCESS_RECOVERY",
            componentName = "BootRecoveryReceiver",
            status = "RECOVERED",
            details = "Broadcast pemulihan diterima: $action"
        )
        SystemDiagnosticTracker.record(
            appCtx,
            eventType = "WORKER_RESTARTED",
            componentName = "BootRecoveryReceiver",
            status = "RESCHEDULED",
            details = "Memverifikasi dan memulihkan jadwal WorkManager dari broadcast: $action"
        )
        SystemDiagnosticTracker.recordSchedulerEvent(
            context = appCtx,
            eventType = "SCHEDULER_RECOVERED",
            uniqueWorkName = BackupSyncWorker.WORK_PERIODIC_RECONCILIATION,
            workId = action,
            schedulerType = "BOOT_RECEIVER",
            triggerSource = action,
            workState = if (cachedSettings.autoBackupEnabled) "RECOVERING" else "DISABLED",
            resultStatus = "RECOVERED",
            constraintsSummary = "autoBackupEnabled=${cachedSettings.autoBackupEnabled}"
        )
        SystemDiagnosticTracker.recordSchedulerEvent(
            context = appCtx,
            eventType = "SCHEDULER_RECOVERED",
            uniqueWorkName = BackupSyncWorker.WORK_PENDING_RECOVERY,
            workId = action,
            schedulerType = "BOOT_RECEIVER",
            triggerSource = action,
            workState = if (cachedSettings.autoBackupEnabled) "RECOVERING" else "DISABLED",
            resultStatus = "RECOVERED",
            constraintsSummary = "autoBackupEnabled=${cachedSettings.autoBackupEnabled}"
        )

        if (Build.FINGERPRINT.equals("robolectric", ignoreCase = true)) {
            BackupSyncWorker.ensurePersistentSchedulesRegistered(
                context = appCtx,
                autoBackupEnabled = cachedSettings.autoBackupEnabled,
                policyMode = cachedSettings.networkPolicy,
                forceUpdate = false,
                triggerSource = "BOOT_RECEIVER:$action"
            )
            if (cachedSettings.autoBackupEnabled) {
                BackupSyncWorker.enqueueMediaEventScan(appCtx, emptyList(), "BOOT_RECOVERY:$action")
                if (runCatching {
                        kotlinx.coroutines.runBlocking { locator.dao.getEnabledMonitoredFolders().isNotEmpty() }
                    }.getOrDefault(false)
                ) {
                    BackupSyncWorker.enqueueSafReconciliation(appCtx, null, "BOOT_RECOVERY:$action")
                }
                BackupSyncWorker.enqueuePendingRecoveryWork(appCtx, triggerSource = "BOOT_RECEIVER:$action")
                val pendingUris = runCatching {
                    kotlinx.coroutines.runBlocking { locator.preferences.getPersistedPendingMediaUris() }
                }.getOrDefault(emptySet())
                if (pendingUris.isNotEmpty()) {
                    BackupSyncWorker.schedulePendingWriteFollowUpWork(
                        context = appCtx,
                        attempt = 0,
                        triggerSource = "BOOT_PENDING_URIS:$action"
                    )
                }
                val isCriticalBootOrUpdate = action != Intent.ACTION_USER_PRESENT &&
                    action != Intent.ACTION_POWER_CONNECTED
                val pendingCount = runCatching {
                    kotlinx.coroutines.runBlocking { locator.dao.getPendingItemsForWorker().size }
                }.getOrDefault(0)
                if (isCriticalBootOrUpdate || pendingCount > 0) {
                    BackupForegroundService.postTransientAutoRecoveryNotification(
                        context = appCtx,
                        triggerSource = "BOOT_RECEIVER:$action",
                        title = "Auto-Recovery Aktif • Aplikasi Tetap Hidup",
                        content = "Pemantau Auto Backup, pemindaian file baru & antrean dipulihkan aktif.",
                        pendingCount = pendingCount,
                        bypassCooldown = isCriticalBootOrUpdate
                    )
                }
            }
            val elapsedMs = (System.nanoTime() - mainStartNs) / 1_000_000L
            SystemDiagnosticTracker.recordAnrAuditStatus(
                context = appCtx,
                componentName = "BootRecoveryReceiver",
                operation = "onReceive($action)",
                elapsedMs = elapsedMs,
                isWarning = elapsedMs > 200L
            )
            return
        }

        val pendingResult = runCatching { goAsync() }.getOrNull()
        locator.engineScope.launch {
            try {
                val settings = locator.preferences.getSnapshot()
                BackupSyncWorker.ensurePersistentSchedulesRegistered(
                    context = appCtx,
                    autoBackupEnabled = settings.autoBackupEnabled,
                    policyMode = settings.networkPolicy,
                    forceUpdate = false,
                    triggerSource = "BOOT_RECEIVER:$action"
                )
                if (settings.autoBackupEnabled) {
                    locator.mediaScanner.registerObserversIfNeeded()
                    val recovered = locator.orchestrator.recoverInterruptedJobsIfNeeded(triggerSource = "BOOT_RECEIVER:$action")
                    BackupSyncWorker.enqueueMediaEventScan(appCtx, emptyList(), "BOOT_RECOVERY:$action")
                    if (runCatching { locator.dao.getEnabledMonitoredFolders().isNotEmpty() }.getOrDefault(false)) {
                        BackupSyncWorker.enqueueSafReconciliation(appCtx, null, "BOOT_RECOVERY:$action")
                    }
                    BackupSyncWorker.enqueuePendingRecoveryWork(appCtx, triggerSource = "BOOT_RECEIVER:$action")
                    if (locator.preferences.getPersistedPendingMediaUris().isNotEmpty()) {
                        BackupSyncWorker.schedulePendingWriteFollowUpWork(
                            context = appCtx,
                            attempt = 0,
                            triggerSource = "BOOT_PENDING_URIS:$action"
                        )
                    }
                    val pendingCount = locator.dao.getPendingItemsForWorker().size
                    val isCriticalBootOrUpdate = action != Intent.ACTION_USER_PRESENT &&
                        action != Intent.ACTION_POWER_CONNECTED
                    if (isCriticalBootOrUpdate || recovered > 0 || pendingCount > 0) {
                        BackupForegroundService.postTransientAutoRecoveryNotification(
                            context = appCtx,
                            triggerSource = "BOOT_RECEIVER:$action",
                            title = "Auto-Recovery Aktif • Aplikasi Tetap Hidup",
                            content = if (recovered > 0 || pendingCount > 0) {
                                "Memulihkan $recovered job terputus & memindai file baru ($pendingCount antrean menunggu)."
                            } else {
                                "Pemantau Auto Backup & pemindaian file baru dipulihkan aktif."
                            },
                            recoveredCount = recovered,
                            pendingCount = pendingCount,
                            bypassCooldown = isCriticalBootOrUpdate || recovered > 0
                        )
                    }
                }
            } finally {
                runCatching { pendingResult?.finish() }
            }
        }
        val elapsedMs = (System.nanoTime() - mainStartNs) / 1_000_000L
        SystemDiagnosticTracker.recordAnrAuditStatus(
            context = appCtx,
            componentName = "BootRecoveryReceiver",
            operation = "onReceive($action)",
            elapsedMs = elapsedMs,
            isWarning = elapsedMs > 200L
        )
    }

    companion object {
        const val ACTION_KEEP_ALIVE_ALARM = "com.example.worker.action.KEEP_ALIVE_ALARM"
        const val ACTION_NOTIFICATION_DISMISSED = "com.example.worker.action.NOTIFICATION_DISMISSED"
        private const val KEEP_ALIVE_REQUEST_CODE = 4114

        /**
         * Pada Tahap 4, AlarmManager heartbeat 60-90 detik telah dipensiunkan sepenuhnya
         * agar tidak menguras baterai atau memicu pemindaian duplikat.
         * Pemanggilan fungsi ini hanya memastikan alarm lama dibatalkan dan mencatat pencegahan duplikasi.
         */
        fun scheduleKeepAliveAlarm(context: Context, delayMs: Long = 90_000L) {
            val appCtx = context.applicationContext
            cancelKeepAliveAlarm(appCtx)
            SystemDiagnosticTracker.recordSchedulerEvent(
                context = appCtx,
                eventType = "SCHEDULER_DUPLICATE_PREVENTED",
                uniqueWorkName = "KEEP_ALIVE_ALARM",
                workId = KEEP_ALIVE_REQUEST_CODE.toString(),
                schedulerType = "LEGACY_ALARM_MANAGER",
                triggerSource = "scheduleKeepAliveAlarm(delayMs=$delayMs)",
                workState = "SUPPRESSED",
                resultStatus = "ALARM_HEARTBEAT_DISABLED",
                extraDetails = "AlarmManager heartbeat dinonaktifkan pada Tahap 4; menggunakan WorkManager"
            )
        }

        fun hasActiveKeepAliveAlarm(context: Context): Boolean {
            return runCatching {
                val appCtx = context.applicationContext
                val intent = Intent(appCtx, BootRecoveryReceiver::class.java).apply {
                    action = ACTION_KEEP_ALIVE_ALARM
                }
                val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
                } else {
                    PendingIntent.FLAG_NO_CREATE
                }
                PendingIntent.getBroadcast(appCtx, KEEP_ALIVE_REQUEST_CODE, intent, flags) != null
            }.getOrDefault(false)
        }

        fun cancelKeepAliveAlarm(context: Context) {
            runCatching {
                val appCtx = context.applicationContext
                val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
                val intent = Intent(appCtx, BootRecoveryReceiver::class.java).apply {
                    action = ACTION_KEEP_ALIVE_ALARM
                }
                val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
                } else {
                    PendingIntent.FLAG_NO_CREATE
                }
                val pi = PendingIntent.getBroadcast(appCtx, KEEP_ALIVE_REQUEST_CODE, intent, flags)
                if (pi != null) {
                    am.cancel(pi)
                    pi.cancel()
                }
            }
        }
    }
}
