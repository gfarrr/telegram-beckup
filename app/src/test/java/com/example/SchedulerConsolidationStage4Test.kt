package com.example

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.example.backup.BackupAndRestoreOrchestrator
import com.example.backup.MediaDetectionAndScanner
import com.example.backup.ScanTriggerSource
import com.example.backup.ScanType
import com.example.data.db.BackupDatabase
import com.example.data.db.BackupItemEntity
import com.example.data.db.JobStatus
import com.example.data.db.MonitoredFolderEntity
import com.example.data.prefs.AppPreferencesRepository
import com.example.data.prefs.NetworkPolicyMode
import com.example.data.prefs.UploadSpeedMode
import com.example.logging.ActivityLogger
import com.example.network.NetworkPolicyManager
import com.example.network.PairingStepResult
import com.example.network.TelegramChatInfo
import com.example.network.TelegramPairingManager
import com.example.security.SecureTokenStore
import com.example.worker.BackupSyncWorker
import com.example.worker.BootRecoveryReceiver
import com.example.worker.MediaTriggerJobService
import com.example.worker.SystemDiagnosticTracker
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SchedulerConsolidationStage4Test {

    private lateinit var context: Context
    private lateinit var db: BackupDatabase
    private lateinit var tokenStore: SecureTokenStore
    private lateinit var prefs: AppPreferencesRepository
    private lateinit var fakeBackupClient: Stage3FakeTelegramBackupClient
    private lateinit var fakeLoggingClient: Stage3FakeTelegramLoggingClient
    private lateinit var pairing: TelegramPairingManager
    private lateinit var logger: ActivityLogger
    private lateinit var orchestrator: BackupAndRestoreOrchestrator
    private lateinit var scanner: MediaDetectionAndScanner
    private lateinit var tempDir: File

    private val validBackupToken = "111222333:AAH_valid_backup_token_1234567890"
    private val backupChatId = 777888999L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        BackupSyncWorker.getWorkManagerSafe(context)

        SystemDiagnosticTracker.clearAll()
        BackupSyncWorker.resetSchedulerTrackingForTesting(context)

        tempDir = File(context.cacheDir, "stage4_sched_${System.nanoTime()}").apply { mkdirs() }
        db = Room.inMemoryDatabaseBuilder(context, BackupDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        tokenStore = SecureTokenStore(context).apply {
            clearBackupBotConfig()
            clearLoggingBotConfig()
        }
        prefs = AppPreferencesRepository(context)
        runBlocking {
            prefs.setAutoBackupEnabled(true)
            prefs.setNetworkPolicy(NetworkPolicyMode.WIFI_AND_CELLULAR)
            prefs.setUploadSpeedMode(UploadSpeedMode.CEPAT)
            prefs.setMaxConcurrentUploads(1)
            prefs.resetMediaStoreCheckpoint("external_primary")
            prefs.updatePersistedPendingMediaUris(emptySet())
            prefs.setPersistedDirtyMediaEvent(false)
            prefs.updatePersistedDirtySafTrees(emptySet())
        }
        fakeBackupClient = Stage3FakeTelegramBackupClient()
        fakeLoggingClient = Stage3FakeTelegramLoggingClient()
        pairing = TelegramPairingManager(tokenStore, fakeBackupClient, fakeLoggingClient)
        logger = ActivityLogger(db.backupDao(), tokenStore, prefs, fakeLoggingClient)
        orchestrator = BackupAndRestoreOrchestrator(
            context = context,
            dao = db.backupDao(),
            tokenStore = tokenStore,
            preferences = prefs,
            networkPolicyManager = NetworkPolicyManager(context),
            backupClient = fakeBackupClient,
            logger = logger,
            delayProvider = { _ -> }
        )
        scanner = MediaDetectionAndScanner(context, db.backupDao(), prefs, orchestrator, logger)

        runBlocking {
            val res = pairing.verifyConfiguredTarget(validBackupToken, backupChatId.toString(), isForBackupBot = true)
            assertTrue(res is PairingStepResult.TargetVerifiedSuccess)
        }
    }

    @After
    fun tearDown() {
        scanner.stopContinuousBackgroundWatch()
        BackupSyncWorker.resetSchedulerTrackingForTesting(context)
        db.close()
        tokenStore.clearBackupBotConfig()
        tokenStore.clearLoggingBotConfig()
        tempDir.deleteRecursively()
    }

    // =========================================================================
    // 1, 2, 3. App start registration, idempotent repeated initialization (KEEP),
    //          and config update (UPDATE)
    // =========================================================================

    @Test
    fun `test 1 to 3 - app start registers unique works, repeated initialization uses KEEP without resetting timer, and config change uses UPDATE`() {
        val wm = WorkManager.getInstance(context)

        // 1. Periodic work not yet present -> registers with KEEP
        BackupSyncWorker.ensurePersistentSchedulesRegistered(
            context = context,
            autoBackupEnabled = true,
            policyMode = NetworkPolicyMode.WIFI_AND_CELLULAR,
            triggerSource = "TestAppStart1"
        )

        val periodicInfos1 = wm.getWorkInfosForUniqueWork(BackupSyncWorker.WORK_PERIODIC_RECONCILIATION)
            .get(5, TimeUnit.SECONDS)
        assertEquals(1, periodicInfos1.size)
        val firstPeriodicWorkId = periodicInfos1.first().id
        assertEquals(WorkInfo.State.ENQUEUED, periodicInfos1.first().state)
        assertEquals(30L, BackupSyncWorker.PERIODIC_RECONCILIATION_INTERVAL_MINUTES)

        val mediaTriggerInfos1 = wm.getWorkInfosForUniqueWork(BackupSyncWorker.WORK_MEDIA_EVENT)
            .get(5, TimeUnit.SECONDS)
        assertEquals(1, mediaTriggerInfos1.size)

        assertTrue(SystemDiagnosticTracker.schedulerRegisteredCount.get() >= 2)
        assertTrue(
            SystemDiagnosticTracker.recordedSchedulerEvents.any {
                it.eventType == "SCHEDULER_REGISTERED" &&
                    it.workName == BackupSyncWorker.WORK_PERIODIC_RECONCILIATION &&
                    it.existingWorkPolicy == "KEEP"
            }
        )

        // 2. Repeated initialization with same config -> idempotent KEEP, preserves exact workId & timer
        val prevDuplicateCount = SystemDiagnosticTracker.schedulerDuplicatePreventedCount.get()
        BackupSyncWorker.ensurePersistentSchedulesRegistered(
            context = context,
            autoBackupEnabled = true,
            policyMode = NetworkPolicyMode.WIFI_AND_CELLULAR,
            triggerSource = "TestAppStartRepeated"
        )

        val periodicInfos2 = wm.getWorkInfosForUniqueWork(BackupSyncWorker.WORK_PERIODIC_RECONCILIATION)
            .get(5, TimeUnit.SECONDS)
        assertEquals(1, periodicInfos2.size)
        assertEquals(
            "Periodic workId must not be replaced on repeated initialization",
            firstPeriodicWorkId,
            periodicInfos2.first().id
        )
        assertTrue(SystemDiagnosticTracker.schedulerDuplicatePreventedCount.get() > prevDuplicateCount)
        assertTrue(
            SystemDiagnosticTracker.recordedSchedulerEvents.any {
                it.eventType == "SCHEDULER_DUPLICATE_PREVENTED" &&
                    it.workName == BackupSyncWorker.WORK_PERIODIC_RECONCILIATION
            }
        )

        // 3. Config change (e.g. WIFI_AND_CELLULAR -> WIFI_ONLY) -> triggers SCHEDULER_UPDATED with UPDATE policy
        val prevUpdatedCount = SystemDiagnosticTracker.schedulerUpdatedCount.get()
        BackupSyncWorker.scheduleOrUpdatePeriodicWork(
            context = context,
            autoBackupEnabled = true,
            policyMode = NetworkPolicyMode.WIFI_ONLY,
            forceUpdate = true,
            triggerSource = "TestPolicyChange"
        )
        assertTrue(SystemDiagnosticTracker.schedulerUpdatedCount.get() > prevUpdatedCount)
        assertTrue(
            SystemDiagnosticTracker.recordedSchedulerEvents.any {
                it.eventType == "SCHEDULER_UPDATED" &&
                    it.workName == BackupSyncWorker.WORK_PERIODIC_RECONCILIATION &&
                    it.existingWorkPolicy == "UPDATE"
            }
        )
    }

    // =========================================================================
    // 4, 5, 6. Simultaneous events, burst MediaStore events, and event arriving
    //          while worker is RUNNING under KEEP (dirty state drain)
    // =========================================================================

    @Test
    fun `test 4 to 6 - burst MediaStore and SAF events coalesce and dirty events arriving during worker execution are drained without loss`() = runBlocking {
        // 4 & 5. Burst of 10 MediaStore events and 5 SAF events arriving simultaneously
        for (i in 1..10) {
            BackupSyncWorker.markMediaEventDirty(
                context = context,
                changedUris = listOf(Uri.parse("content://media/external/images/media/${1000 + i}")),
                triggerSource = "BurstTest_$i"
            )
            BackupSyncWorker.scheduleImmediateWork(
                context = context,
                policyMode = NetworkPolicyMode.WIFI_AND_CELLULAR,
                triggerSource = "BurstUpload_$i"
            )
        }
        val wm = WorkManager.getInstance(context)
        val pendingRecoveryWorks = wm.getWorkInfosForUniqueWork(BackupSyncWorker.WORK_PENDING_RECOVERY)
            .get(5, TimeUnit.SECONDS)
        assertEquals(
            "Burst of 10 scheduleImmediateWork calls must coalesce into 1 unique work",
            1,
            pendingRecoveryWorks.size
        )
        assertTrue(BackupSyncWorker.hasDirtyMediaEventPending())

        // 6. Simulate new dirty event arriving WHILE MediaContentTriggerWorker is actively executing
        var injectedMidExecutionEvent = false
        val locator = ServiceLocator.getInstance(context)
        val initialScanCount = locator.mediaScanner.scanCoordinator.totalScansFinished.get()

        val workerJob = launch {
            // While worker pass starts, inject another dirty event after 10ms
            launch {
                delay(5L)
                if (!injectedMidExecutionEvent) {
                    injectedMidExecutionEvent = true
                    BackupSyncWorker.markMediaEventDirty(
                        context = context,
                        changedUris = listOf(Uri.parse("content://media/external/images/media/9999")),
                        triggerSource = "MidWorkerExecutionEvent"
                    )
                }
            }
            val result = BackupSyncWorker.executeMediaEventWorkerPass(
                context = context,
                workId = "test-media-worker-id",
                runAttemptCount = 0,
                initialUris = listOf(Uri.parse("content://media/external/images/media/1001"))
            )
            assertEquals(ListenableWorker.Result.success(), result)
        }
        workerJob.join()

        // Dirty state must be completely drained after worker finishes
        assertFalse(
            "All dirty MediaStore events must be drained before worker completion",
            BackupSyncWorker.hasDirtyMediaEventPending()
        )
        assertFalse(prefs.getPersistedDirtyMediaEvent())
        assertTrue(locator.mediaScanner.scanCoordinator.totalScansFinished.get() > initialScanCount)
        assertTrue(locator.mediaScanner.scanCoordinator.maxActiveHeavyScansObserved.get() <= 1)
    }

    // =========================================================================
    // 7 & 8. Transient failure vs permanent failure, and worker cancellation
    // =========================================================================

    @Test
    fun `test 7 and 8 - transient vs permanent error classification and autoBackup OFF cancels all unique works`() {
        // 7. Transient errors -> true (Result.retry()), Permanent errors -> false (Result.failure())
        assertTrue(BackupSyncWorker.isTransientWorkerError(IOException("Network socket reset")))
        assertTrue(BackupSyncWorker.isTransientWorkerError(SocketTimeoutException("Read timed out")))
        assertTrue(BackupSyncWorker.isTransientWorkerError(IllegalStateException("SQLite database is locked temporarily")))

        assertFalse(BackupSyncWorker.isTransientWorkerError(SecurityException("Permission denied for URI")))
        assertFalse(BackupSyncWorker.isTransientWorkerError(IllegalArgumentException("Invalid URI format")))

        // 8. Disabling autoBackup cancels all 4 unique works and records SCHEDULER_CANCELLED
        BackupSyncWorker.ensurePersistentSchedulesRegistered(
            context = context,
            autoBackupEnabled = true,
            policyMode = NetworkPolicyMode.WIFI_AND_CELLULAR,
            triggerSource = "EnableBeforeCancel"
        )
        BackupSyncWorker.scheduleSafReconciliationWork(
            context = context,
            dirtyTreeUris = setOf("content://com.android.externalstorage.documents/tree/primary%3ADocs"),
            triggerSource = "SafBeforeCancel"
        )
        BackupSyncWorker.scheduleImmediateWork(
            context = context,
            policyMode = NetworkPolicyMode.WIFI_AND_CELLULAR,
            triggerSource = "UploadBeforeCancel"
        )

        val prevCancelCount = SystemDiagnosticTracker.schedulerCancelledCount.get()
        BackupSyncWorker.ensurePersistentSchedulesRegistered(
            context = context,
            autoBackupEnabled = false,
            policyMode = NetworkPolicyMode.WIFI_AND_CELLULAR,
            triggerSource = "UserDisabledAutoBackup"
        )

        assertTrue(SystemDiagnosticTracker.schedulerCancelledCount.get() > prevCancelCount)
        val wm = WorkManager.getInstance(context)
        for (workName in listOf(
            BackupSyncWorker.WORK_PERIODIC_RECONCILIATION,
            BackupSyncWorker.WORK_MEDIA_EVENT,
            BackupSyncWorker.WORK_SAF_RECONCILIATION,
            BackupSyncWorker.WORK_PENDING_RECOVERY
        )) {
            val infos = wm.getWorkInfosForUniqueWork(workName).get(5, TimeUnit.SECONDS)
            assertTrue(
                "Work $workName should be cancelled when autoBackupEnabled=false",
                infos.isEmpty() || infos.all { it.state == WorkInfo.State.CANCELLED }
            )
        }
    }

    // =========================================================================
    // 9 & 10. Device reboot (BootRecoveryReceiver) and Process Death recovery
    // =========================================================================

    @Test
    fun `test 9 and 10 - BootRecoveryReceiver restores WorkManager schedules without direct heavy scan or AlarmManager heartbeat, and process death drains persisted dirty state`() = runBlocking {
        // Persist dirty SAF & Media events simulating process death before worker ran
        val safFolderDir = File(tempDir, "saf_boot_folder").apply { mkdirs() }
        File(safFolderDir, "survived_reboot.pdf").writeBytes(ByteArray(2048) { 0x33 })
        val safTreeUriStr = Uri.fromFile(safFolderDir).toString()

        val locator = ServiceLocator.getInstance(context)
        locator.dao.insertMonitoredFolder(
            MonitoredFolderEntity(
                treeUri = safTreeUriStr,
                displayName = "SAF Boot Folder",
                enabled = true,
                addedAt = System.currentTimeMillis()
            )
        )

        prefs.setPersistedDirtyMediaEvent(true)
        prefs.updatePersistedDirtySafTrees(setOf(safTreeUriStr))

        val scansBeforeBootBroadcast = locator.mediaScanner.scanCoordinator.totalScansFinished.get()

        // 9. Trigger BootRecoveryReceiver with ACTION_BOOT_COMPLETED
        val receiver = BootRecoveryReceiver()
        receiver.onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        delay(100L) // allow async goAsync coroutine to finish

        // Verify BootRecoveryReceiver did NOT schedule any AlarmManager heartbeat
        assertFalse(
            "BootRecoveryReceiver must NOT schedule AlarmManager keep-alive alarm",
            BootRecoveryReceiver.hasActiveKeepAliveAlarm(context)
        )
        // Verify BootRecoveryReceiver did NOT schedule any legacy JobScheduler jobs
        assertFalse(
            "BootRecoveryReceiver must NOT schedule legacy JobScheduler jobs",
            MediaTriggerJobService.hasAnyLegacyPendingJobs(context)
        )
        // Verify BootRecoveryReceiver registered WorkManager schedules and recorded SCHEDULER_RECOVERED
        assertTrue(SystemDiagnosticTracker.schedulerRecoveredCount.get() >= 1)
        assertTrue(
            SystemDiagnosticTracker.recordedSchedulerEvents.any {
                it.eventType == "SCHEDULER_RECOVERED" &&
                    it.workName == BackupSyncWorker.WORK_PENDING_RECOVERY
            }
        )
        // Verify BootRecoveryReceiver did not run heavy full scan directly inside BroadcastReceiver
        assertEquals(
            "BroadcastReceiver must not run direct heavy scan on main/receiver thread",
            scansBeforeBootBroadcast,
            locator.mediaScanner.scanCoordinator.totalScansFinished.get()
        )

        // 10. Execute PeriodicReconciliationWorker & SafReconciliationWorker passes to verify persisted dirty state recovery
        val safWorkResult = BackupSyncWorker.executeSafReconciliationWorkerPass(
            context = context,
            workId = "saf-recovery-pass",
            runAttemptCount = 0
        )
        assertEquals(ListenableWorker.Result.success(), safWorkResult)
        assertTrue(
            "Persisted dirty SAF trees must be cleared after SafReconciliationWorker completes",
            prefs.getPersistedDirtySafTrees().isEmpty()
        )

        val periodicResult = BackupSyncWorker.executePeriodicReconciliationWorkerPass(
            context = context,
            workId = "periodic-recovery-pass",
            runAttemptCount = 0
        )
        assertEquals(ListenableWorker.Result.success(), periodicResult)
        assertFalse(
            "Persisted dirty media flag must be cleared after reconciliation",
            prefs.getPersistedDirtyMediaEvent()
        )
    }

    // =========================================================================
    // 11, 12, 13. Offline local scan vs online upload separation, SAF revoked
    //             permission resilience, and SAF periodic fallback
    // =========================================================================

    @Test
    fun `test 11 to 13 - offline local scanning works without network while upload worker requires network, SAF periodic fallback detects files, and revoked SAF permission does not crash`() = runBlocking {
        // 11. Verify network constraints separation:
        // - WORK_PERIODIC_RECONCILIATION, WORK_MEDIA_EVENT, WORK_SAF_RECONCILIATION have NetworkType.NOT_REQUIRED
        // - WORK_PENDING_RECOVERY has NetworkType.CONNECTED (or UNMETERED for WIFI_ONLY)
        assertEquals(
            NetworkType.CONNECTED,
            BackupSyncWorker.resolveRequiredNetworkType(NetworkPolicyMode.WIFI_AND_CELLULAR)
        )
        assertEquals(
            NetworkType.UNMETERED,
            BackupSyncWorker.resolveRequiredNetworkType(NetworkPolicyMode.WIFI_ONLY)
        )

        BackupSyncWorker.ensurePersistentSchedulesRegistered(
            context = context,
            autoBackupEnabled = true,
            policyMode = NetworkPolicyMode.WIFI_ONLY,
            triggerSource = "ConstraintCheck"
        )
        BackupSyncWorker.scheduleSafReconciliationWork(
            context = context,
            dirtyTreeUris = setOf("content://saf/tree/1"),
            triggerSource = "SafConstraintCheck"
        )
        BackupSyncWorker.scheduleImmediateWork(
            context = context,
            policyMode = NetworkPolicyMode.WIFI_ONLY,
            triggerSource = "UploadConstraintCheck"
        )

        val wm = WorkManager.getInstance(context)
        val periodicWorkInfo = wm.getWorkInfosForUniqueWork(BackupSyncWorker.WORK_PERIODIC_RECONCILIATION)
            .get(5, TimeUnit.SECONDS).first()
        assertEquals(
            "Periodic local scan must NOT require network connection",
            NetworkType.NOT_REQUIRED,
            periodicWorkInfo.constraints.requiredNetworkType
        )

        val safWorkInfo = wm.getWorkInfosForUniqueWork(BackupSyncWorker.WORK_SAF_RECONCILIATION)
            .get(5, TimeUnit.SECONDS).first()
        assertEquals(
            "SAF reconciliation local scan must NOT require network connection",
            NetworkType.NOT_REQUIRED,
            safWorkInfo.constraints.requiredNetworkType
        )

        val uploadWorkInfo = wm.getWorkInfosForUniqueWork(BackupSyncWorker.WORK_PENDING_RECOVERY)
            .get(5, TimeUnit.SECONDS).first()
        assertEquals(
            "Upload worker must require UNMETERED network when policy is WIFI_ONLY",
            NetworkType.UNMETERED,
            uploadWorkInfo.constraints.requiredNetworkType
        )

        // 12 & 13. SAF fallback periodic reconciliation + revoked SAF permission resilience
        val locator = ServiceLocator.getInstance(context)
        val validSafDir = File(tempDir, "valid_saf_periodic").apply { mkdirs() }
        File(validSafDir, "offline_detected_doc.txt").writeBytes(ByteArray(3072) { 0x41 })

        // Add one valid SAF folder and one inaccessible/revoked SAF content URI
        locator.dao.insertMonitoredFolder(
            MonitoredFolderEntity(
                treeUri = Uri.fromFile(validSafDir).toString(),
                displayName = "Valid SAF Folder",
                enabled = true,
                addedAt = System.currentTimeMillis()
            )
        )
        locator.dao.insertMonitoredFolder(
            MonitoredFolderEntity(
                treeUri = "content://com.android.externalstorage.documents/tree/primary%3ARevokedFolder",
                displayName = "Revoked SAF Folder",
                enabled = true,
                addedAt = System.currentTimeMillis()
            )
        )

        val safResult = BackupSyncWorker.executeSafReconciliationWorkerPass(
            context = context,
            workId = "saf-offline-and-revoked-test",
            runAttemptCount = 0
        )
        assertEquals(
            "SafReconciliationWorker must succeed gracefully even if one folder has revoked permission",
            ListenableWorker.Result.success(),
            safResult
        )
    }

    // =========================================================================
    // 14, 15, 16. Zero duplicate schedulers, ScanCoordinator integration, and
    //             complete Stage 4 diagnostic telemetry verification
    // =========================================================================

    @Test
    fun `test 14 to 16 - legacy AlarmManager and JobScheduler heartbeats are retired and all scheduler events record complete telemetry`() = runBlocking {
        // Attempt to call legacy entry points
        BootRecoveryReceiver.scheduleKeepAliveAlarm(context, delayMs = 60_000L)
        MediaTriggerJobService.scheduleAllSystemJobs(context, autoBackupEnabled = true)

        // Verify neither AlarmManager nor JobScheduler has any active/pending heartbeat
        assertFalse(
            "Keep-alive AlarmManager heartbeat must be retired and inactive",
            BootRecoveryReceiver.hasActiveKeepAliveAlarm(context)
        )
        assertFalse(
            "Legacy JobScheduler scanning jobs (4111-4115) must be retired and inactive",
            MediaTriggerJobService.hasAnyLegacyPendingJobs(context)
        )

        // Verify MediaDetectionAndScanner.startContinuousBackgroundWatch registers observers and WorkManager
        // without starting a 45-second watchdog coroutine loop
        scanner.startContinuousBackgroundWatch()
        assertTrue(scanner.isObserverRegistered())

        // Verify observer onChange routes through ScanCoordinator and marks dirty state without 4-pass follow-up storm
        val shadowResolver = shadowOf(context.contentResolver)
        val observers = shadowResolver.getContentObservers( android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI )
        assertTrue(observers.isNotEmpty())
        observers.first().onChange(false, Uri.parse("content://media/external/images/media/555"))
        delay(50L)

        // Verify Stage 4 scheduler diagnostic events have all 11 required fields populated
        val events = SystemDiagnosticTracker.recordedSchedulerEvents
        assertTrue("Scheduler diagnostic events must be recorded", events.isNotEmpty())
        val sampleEvent = events.first()
        assertTrue(sampleEvent.schedulerType.isNotBlank())
        assertTrue(sampleEvent.workName.isNotBlank())
        assertTrue(sampleEvent.workId.isNotBlank())
        assertTrue(sampleEvent.triggerSource.isNotBlank())
        assertTrue(sampleEvent.existingWorkPolicy.isNotBlank())
        assertTrue(sampleEvent.constraintsSummary.isNotBlank())
        assertTrue(sampleEvent.executionState.isNotBlank())
        assertTrue(sampleEvent.retryAttempt >= 0)
        assertTrue(sampleEvent.durationMs >= 0L)
        assertTrue(sampleEvent.result.isNotBlank())
        assertNotNull(sampleEvent.errorReason)

        // Verify Forensic Diagnostic Report includes Stage 4 Scheduler Consolidation section
        val report = SystemDiagnosticTracker.buildForensicDiagnosticReport(context)
        assertTrue(report.contains("STAGE 4 SCHEDULER CONSOLIDATION DIAGNOSTICS"))
        assertTrue(report.contains("SCHEDULER_REGISTERED"))
        assertTrue(report.contains("SCHEDULER_DUPLICATE_PREVENTED"))
    }
}
