package com.example

import android.app.ActivityManager
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import java.io.File
import com.example.backup.BackupAndRestoreOrchestrator
import com.example.backup.BackupCatalogManager
import com.example.backup.IntegrityChecker
import com.example.backup.MediaDetectionAndScanner
import com.example.data.db.BackupDao
import com.example.data.db.BackupDatabase
import com.example.data.prefs.AppPreferencesRepository
import com.example.logging.ActivityLogger
import com.example.network.NetworkPolicyManager
import com.example.network.TelegramBackupClient
import com.example.network.TelegramLoggingClient
import com.example.network.TelegramPairingManager
import com.example.security.SecureTokenStore
import com.example.worker.BackupForegroundService
import com.example.worker.BackupSyncWorker
import com.example.worker.BootRecoveryReceiver
import com.example.worker.MediaTriggerJobService
import com.example.worker.SystemDiagnosticTracker
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

data class DevicePerformanceProfile(
    val isLowEndDevice: Boolean,
    val memoryClassMb: Int,
    val thumbnailMaxDimPx: Int
) {
    companion object {
        fun detect(context: Context): DevicePerformanceProfile {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val memClass = am?.memoryClass ?: 128
            val lowRam = am?.isLowRamDevice == true
            val cpuCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
            val legacyAndroid = Build.VERSION.SDK_INT <= Build.VERSION_CODES.O_MR1
            val isLowEnd = lowRam || memClass <= 128 || cpuCores <= 4 || legacyAndroid
            return DevicePerformanceProfile(
                isLowEndDevice = isLowEnd,
                memoryClassMb = memClass,
                thumbnailMaxDimPx = if (isLowEnd) 192 else 256
            )
        }
    }
}

/**
 * Custom Application agar mesin Auto Backup, ContentObserver, pemulihan antrean,
 * penjadwal latar belakang, dan Coil ImageLoader berhemat RAM langsung siap otomatis
 * tanpa membebani Main Thread.
 */
class TelegramBackupApplication : Application(), ImageLoaderFactory {

    override fun newImageLoader(): ImageLoader {
        val profile = ServiceLocator.getInstance(this).devicePerformanceProfile
        com.example.ui.screens.CollectionCoverMemoryCache.configureForLowEnd(profile.isLowEndDevice)
        val cacheFraction = if (profile.isLowEndDevice) 0.14 else 0.22
        val diskBytes = if (profile.isLowEndDevice) 32L * 1024L * 1024L else 64L * 1024L * 1024L
        return ImageLoader.Builder(this)
            .bitmapConfig(Bitmap.Config.RGB_565)
            .allowRgb565(true)
            .allowHardware(Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && !profile.isLowEndDevice)
            .crossfade(false)
            .bitmapFactoryMaxParallelism(if (profile.isLowEndDevice) 2 else 3)
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(cacheFraction)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(File(cacheDir, "coil_image_cache"))
                    .maxSizeBytes(diskBytes)
                    .build()
            }
            .build()
    }

    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.DEBUG) {
            runCatching {
                android.os.StrictMode.setThreadPolicy(
                    android.os.StrictMode.ThreadPolicy.Builder()
                        .detectDiskReads()
                        .detectDiskWrites()
                        .detectNetwork()
                        .detectCustomSlowCalls()
                        .penaltyLog()
                        .build()
                )
                android.os.StrictMode.setVmPolicy(
                    android.os.StrictMode.VmPolicy.Builder()
                        .detectLeakedSqlLiteObjects()
                        .detectLeakedClosableObjects()
                        .detectActivityLeaks()
                        .penaltyLog()
                        .build()
                )
            }
        }
        if (!Build.FINGERPRINT.equals("robolectric", ignoreCase = true)) {
            val locator = ServiceLocator.getInstance(this)
            locator.engineScope.launch {
                runCatching {
                    SystemDiagnosticTracker.recordMemorySnapshot(
                        context = this@TelegramBackupApplication,
                        stage = "APP_START",
                        componentName = "TelegramBackupApplication"
                    )
                    SystemDiagnosticTracker.inspectAndRecordProcessExits(this@TelegramBackupApplication)
                }
            }
            locator.startBackgroundAutoBackupEngine()
        } else {
            SystemDiagnosticTracker.recordMemorySnapshot(
                context = this,
                stage = "APP_START",
                componentName = "TelegramBackupApplication"
            )
            runCatching {
                SystemDiagnosticTracker.inspectAndRecordProcessExits(this)
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        runCatching {
            val locator = ServiceLocator.getInstance(this)
            if (Build.FINGERPRINT.equals("robolectric", ignoreCase = true)) {
                locator.onTrimMemory(level)
            } else {
                locator.engineScope.launch {
                    runCatching { locator.onTrimMemory(level) }
                }
            }
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        runCatching {
            val locator = ServiceLocator.getInstance(this)
            if (Build.FINGERPRINT.equals("robolectric", ignoreCase = true)) {
                locator.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
            } else {
                locator.engineScope.launch {
                    runCatching { locator.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE) }
                }
            }
        }
    }
}

/**
 * Penyedia dependensi terpusat (Constructor Injection) yang ringan, thread-safe,
 * menggunakan inisialisasi lazy agar pemanggilan ServiceLocator.getInstance(context)
 * di Main Thread selesai dalam 0 ms tanpa memicu I/O disk, Room SQLite, atau Android Keystore.
 */
class ServiceLocator private constructor(context: Context) {

    private val appContext = context.applicationContext
    val devicePerformanceProfile: DevicePerformanceProfile by lazy(LazyThreadSafetyMode.PUBLICATION) {
        DevicePerformanceProfile.detect(appContext)
    }
    val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val engineStarted = AtomicBoolean(false)
    private val networkCallbackRegistered = AtomicBoolean(false)

    @Volatile
    var isDatabaseInitialized: Boolean = false
        private set

    @Volatile
    var isOrchestratorInitialized: Boolean = false
        private set

    @Volatile
    var isMediaScannerInitialized: Boolean = false
        private set

    @Volatile
    var isTokenStoreInitialized: Boolean = false
        private set

    @Volatile
    var isMusicEngineInitialized: Boolean = false
        private set

    val database: BackupDatabase by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        BackupDatabase.getInstance(appContext).also {
            isDatabaseInitialized = true
        }
    }

    private val defaultDao: BackupDao by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        database.backupDao()
    }

    val dao: BackupDao
        get() = testDaoOverride ?: defaultDao

    private val defaultPreferences: AppPreferencesRepository by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        AppPreferencesRepository(appContext)
    }

    val preferences: AppPreferencesRepository
        get() = testPreferencesOverride ?: defaultPreferences

    val tokenStore: SecureTokenStore by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        SecureTokenStore(appContext).also {
            isTokenStoreInitialized = true
        }
    }

    val networkPolicyManager: NetworkPolicyManager by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        NetworkPolicyManager(appContext)
    }

    val backupClient: TelegramBackupClient by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        TelegramBackupClient()
    }

    val loggingClient: TelegramLoggingClient by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        TelegramLoggingClient()
    }

    val pairingManager: TelegramPairingManager by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        TelegramPairingManager(
            tokenStore = tokenStore,
            backupClient = backupClient,
            loggingClient = loggingClient
        )
    }

    val logger: ActivityLogger by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        ActivityLogger(
            dao = defaultDao,
            tokenStore = tokenStore,
            preferences = defaultPreferences,
            loggingClient = loggingClient
        )
    }

    @Volatile
    private var scheduledCatalogSaveJob: kotlinx.coroutines.Job? = null

    val catalogManager: BackupCatalogManager by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        BackupCatalogManager(
            context = appContext,
            dao = defaultDao,
            tokenStore = tokenStore,
            preferences = defaultPreferences,
            backupClient = backupClient,
            logger = logger
        )
    }

    private val defaultOrchestrator: BackupAndRestoreOrchestrator by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        BackupAndRestoreOrchestrator(
            context = appContext,
            dao = defaultDao,
            tokenStore = tokenStore,
            preferences = defaultPreferences,
            networkPolicyManager = networkPolicyManager,
            backupClient = backupClient,
            logger = logger
        ).also { orch ->
            isOrchestratorInitialized = true
            orch.onBackupItemCompleted = {
                if (Build.FINGERPRINT.equals("robolectric", ignoreCase = true)) {
                    catalogManager.savePersistentCatalogLocally()
                } else {
                    val cur = scheduledCatalogSaveJob
                    if (cur == null || !cur.isActive) {
                        scheduledCatalogSaveJob = engineScope.launch {
                            kotlinx.coroutines.delay(4_000L)
                            runCatching { catalogManager.savePersistentCatalogLocally() }
                        }
                    }
                }
            }
        }
    }

    val orchestrator: BackupAndRestoreOrchestrator
        get() = testOrchestratorOverride?.also { isOrchestratorInitialized = true } ?: defaultOrchestrator

    private val defaultMediaScanner: MediaDetectionAndScanner by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        MediaDetectionAndScanner(
            context = appContext,
            dao = defaultDao,
            preferences = defaultPreferences,
            orchestrator = defaultOrchestrator,
            logger = logger
        ).also {
            isMediaScannerInitialized = true
        }
    }

    val mediaScanner: MediaDetectionAndScanner
        get() = testMediaScannerOverride?.also { isMediaScannerInitialized = true } ?: defaultMediaScanner

    val scanCoordinator: com.example.backup.ScanCoordinator
        get() = mediaScanner.scanCoordinator

    val musicEngine: com.example.media.BackgroundMusicEngine by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        com.example.media.BackgroundMusicEngine(
            context = appContext,
            orchestratorProvider = { orchestrator },
            engineScope = engineScope,
            isOnlineProvider = { networkPolicyManager.getActiveNetworkSnapshot().isConnected }
        ).also {
            isMusicEngineInitialized = true
        }
    }

    /**
     * Menangani tekanan memori OS (onTrimMemory / onLowMemory) agar aplikasi tidak di-kill oleh LMKD
     * saat berada di background atau saat memproses banyak file.
     */
    fun onTrimMemory(level: Int) {
        IntegrityChecker.onTrimMemorySignal(level)
        com.example.ui.screens.CollectionCoverMemoryCache.trimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        ) {
            com.example.backup.UniversalFileFormatResolver.clearCache()
        }
        runCatching {
            coil.Coil.imageLoader(appContext).memoryCache?.trimMemory(level)
        }
        if (isMediaScannerInitialized) {
            mediaScanner.trimTransientMemoryCaches()
        }
        if (isOrchestratorInitialized) {
            orchestrator.onTrimMemory(level)
        }
        SystemDiagnosticTracker.recordMemoryTrimEvent(
            context = appContext,
            level = level,
            componentName = "ServiceLocator"
        )
    }

    /**
     * Menghidupkan mesin pemantau & pencadangan otomatis di latar belakang pada Dispatchers.IO:
     * 1. Memulihkan item yang sebelumnya tertunda/terputus saat proses backup (UPLOADING/PARTIAL/QUEUED).
     * 2. Mendaftarkan ContentObserver & pemantau perubahan untuk mendeteksi file baru dan file belum di-backup.
     * 3. Mendaftarkan pemantau perubahan jaringan (sekali saja) agar antrean otomatis lanjut saat internet/Wi-Fi tersambung.
     * 4. Menjadwalkan WorkManager periodik & ContentUriTrigger MediaStore tingkat OS.
     */
    fun startBackgroundAutoBackupEngine(
        triggerRecoveryScan: Boolean = BackupForegroundService.isAppProcessInForeground(appContext)
    ) {
        if (!engineStarted.compareAndSet(false, true)) {
            // Jika mesin sudah hidup, pastikan observer tetap aktif di background thread tanpa menyalakan FGS idle
            engineScope.launch {
                runCatching {
                    val settings = preferences.getSnapshot()
                    if (settings.autoBackupEnabled) {
                        mediaScanner.registerObserversIfNeeded()
                        mediaScanner.startContinuousBackgroundWatch()
                        if (triggerRecoveryScan &&
                            orchestrator.hasEligibleTransferWork(isManualTrigger = false)
                        ) {
                            orchestrator.triggerQueueProcessing(isManualTrigger = false)
                        }
                    }
                }
            }
            return
        }

        engineScope.launch {
            runCatching {
                if (networkCallbackRegistered.compareAndSet(false, true)) {
                    networkPolicyManager.registerNetworkChangeCallback {
                        engineScope.launch {
                            runCatching {
                                dao.resetUnforwardedLogRetries()
                                logger.flushPendingLogsToTelegram()
                                val snap = preferences.getSnapshot()
                                if (snap.autoBackupEnabled &&
                                    orchestrator.hasRunnablePendingItems(isManualTrigger = false)
                                ) {
                                    orchestrator.triggerQueueProcessing(isManualTrigger = false)
                                }
                            }
                        }
                    }
                }
                dao.purgeRoutineNoisyDiagnostics()
                dao.pruneOldDiagnostics()
                dao.pruneOldLogs()
                dao.resetUnforwardedLogRetries()
                logger.flushPendingLogsToTelegram()
                catalogManager.autoRestorePersistentCatalogIfEmpty()
                orchestrator.deduplicateQueueItemsIfNeeded()
                val recoveredCount = orchestrator.recoverInterruptedJobsIfNeeded(
                    triggerSource = if (triggerRecoveryScan) "ENGINE_START_FG" else "ENGINE_START_BG"
                )
                val settings = preferences.getSnapshot()
                BackupSyncWorker.ensurePersistentSchedulesRegistered(
                    context = appContext,
                    autoBackupEnabled = settings.autoBackupEnabled,
                    policyMode = settings.networkPolicy,
                    triggerSource = "ServiceLocator.startBackgroundAutoBackupEngine"
                )
                if (settings.autoBackupEnabled) {
                    mediaScanner.registerObserversIfNeeded()
                    mediaScanner.startContinuousBackgroundWatch()
                    if (triggerRecoveryScan) {
                        mediaScanner.requestMediaScan(
                            source = com.example.backup.ScanTriggerSource.RECOVERY
                        )
                        if (orchestrator.hasEligibleTransferWork(isManualTrigger = false)) {
                            orchestrator.triggerQueueProcessing(isManualTrigger = false)
                        }
                    } else {
                        val hasPendingRunnable = recoveredCount > 0 ||
                            orchestrator.hasRunnablePendingItems(isManualTrigger = false)
                        val staleReconcile = settings.lastReconciliationAt <= 0L ||
                            (System.currentTimeMillis() - settings.lastReconciliationAt) >= 15 * 60_000L
                        val newlyDetectedExits = runCatching {
                            SystemDiagnosticTracker.inspectAndRecordProcessExits(appContext)
                        }.getOrDefault(emptyList())
                        val nowKillCheckMs = System.currentTimeMillis()
                        val newlyDetectedGenuineKill = newlyDetectedExits.any { rec ->
                            SystemDiagnosticTracker.isGenuineKillExitRecord(rec) &&
                                (nowKillCheckMs - rec.timestampMillis) in 0L..(12 * 60 * 60_000L)
                        }
                        val hasDirtyEvents = BackupSyncWorker.hasPendingDirtyEvents(appContext)
                        val hasSafFolders = runCatching {
                            dao.getEnabledMonitoredFolders().isNotEmpty()
                        }.getOrDefault(false)
                        val shouldRunRecoveryScan = staleReconcile || hasPendingRunnable || newlyDetectedGenuineKill || hasDirtyEvents
                        if (shouldRunRecoveryScan) {
                            BackupSyncWorker.enqueueMediaEventScan(
                                context = appContext,
                                changedUris = emptyList(),
                                triggerSource = "BG_ENGINE_COLD_RECOVERY"
                            )
                            if (hasSafFolders) {
                                BackupSyncWorker.enqueueSafReconciliation(
                                    context = appContext,
                                    treeUri = null,
                                    triggerSource = "BG_ENGINE_COLD_RECOVERY"
                                )
                            }
                        }
                        if (hasPendingRunnable) {
                            BackupSyncWorker.enqueuePendingRecoveryWork(
                                context = appContext,
                                policyMode = settings.networkPolicy,
                                triggerSource = "BG_ENGINE_COLD_RECOVERY"
                            )
                        }
                        if (!BackupForegroundService.isAppProcessInForeground(appContext) &&
                            (recoveredCount > 0 || hasPendingRunnable || newlyDetectedGenuineKill)
                        ) {
                            val pendingCount = runCatching { dao.getPendingItemsForWorker().size }.getOrDefault(0)
                            val detailMsg = when {
                                recoveredCount > 0 ->
                                    "Aplikasi bangkit di latar belakang, memulihkan $recoveredCount antrean & memindai file baru ($pendingCount menunggu)."
                                hasPendingRunnable ->
                                    "Aplikasi aktif kembali di latar belakang, memindai file baru & melanjutkan $pendingCount antrean backup."
                                else ->
                                    "Auto-Recovery memulihkan pemantau & memindai file baru yang terlewat di latar belakang."
                            }
                            BackupForegroundService.postTransientAutoRecoveryNotification(
                                context = appContext,
                                triggerSource = "BG_ENGINE_COLD_RECOVERY",
                                title = "Auto-Recovery Aktif • Aplikasi Tetap Hidup",
                                content = detailMsg,
                                recoveredCount = recoveredCount,
                                pendingCount = pendingCount,
                                bypassCooldown = recoveredCount > 0 || newlyDetectedGenuineKill
                            )
                        }
                    }
                    logger.flushPendingLogsToTelegram()
                }
            }
        }
    }

    /**
     * Dipanggil saat MainActivity berpindah ke background (onStop) menggunakan shared engineScope
     * tanpa membuat CoroutineScope baru dan tanpa menyalakan Foreground Service jika tidak ada transfer aktif.
     */
    fun onAppMovedToBackground() {
        engineScope.launch {
            runCatching {
                val snap = preferences.getSnapshot()
                if (snap.autoBackupEnabled) {
                    BackupSyncWorker.ensurePersistentSchedulesRegistered(
                        context = appContext,
                        autoBackupEnabled = true,
                        policyMode = snap.networkPolicy,
                        triggerSource = "ServiceLocator.onAppMovedToBackground"
                    )
                    mediaScanner.registerObserversIfNeeded()
                    mediaScanner.startContinuousBackgroundWatch()
                    if (orchestrator.hasEligibleTransferWork(isManualTrigger = false)) {
                        orchestrator.triggerQueueProcessing(isManualTrigger = false)
                    }
                }
            }
        }
    }

    companion object {
        @Volatile
        private var INSTANCE: ServiceLocator? = null

        @Volatile
        internal var testDaoOverride: BackupDao? = null

        @Volatile
        internal var testPreferencesOverride: AppPreferencesRepository? = null

        @Volatile
        internal var testOrchestratorOverride: BackupAndRestoreOrchestrator? = null

        @Volatile
        internal var testMediaScannerOverride: MediaDetectionAndScanner? = null

        fun setTestOverrides(
            dao: BackupDao? = null,
            preferences: AppPreferencesRepository? = null,
            orchestrator: BackupAndRestoreOrchestrator? = null,
            mediaScanner: MediaDetectionAndScanner? = null
        ) {
            testDaoOverride = dao
            testPreferencesOverride = preferences
            testOrchestratorOverride = orchestrator
            testMediaScannerOverride = mediaScanner
            INSTANCE?.apply {
                if (dao != null) isDatabaseInitialized = true
                if (orchestrator != null) isOrchestratorInitialized = true
                if (mediaScanner != null) isMediaScannerInitialized = true
            }
        }

        fun clearTestOverrides() {
            testDaoOverride = null
            testPreferencesOverride = null
            testOrchestratorOverride = null
            testMediaScannerOverride = null
        }

        fun getInstance(context: Context): ServiceLocator {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: ServiceLocator(context).also { INSTANCE = it }
            }
        }
    }
}

