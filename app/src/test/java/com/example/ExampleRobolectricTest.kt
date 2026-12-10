package com.example

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.backup.BackupAndRestoreOrchestrator
import com.example.backup.CoalescedScanBatch
import com.example.backup.DeleteCollectionMode
import com.example.backup.EnqueueOutcome
import com.example.backup.ManualScanAction
import com.example.backup.MediaDetectionAndScanner
import com.example.backup.ScanCoordinator
import com.example.backup.ScanExecutionResult
import com.example.backup.ScanPriority
import com.example.backup.ScanRequest
import com.example.backup.ScanTriggerSource
import com.example.backup.ScanType
import com.example.data.db.BackupDatabase
import com.example.data.db.CollectionBackupBadgeState
import com.example.data.db.JobStatus
import com.example.data.db.collectionBadgeState
import com.example.data.prefs.AppPreferencesRepository
import com.example.data.prefs.NetworkPolicyMode
import com.example.data.prefs.UploadSpeedMode
import com.example.logging.ActivityLogger
import com.example.network.NetworkPolicyManager
import com.example.network.PairingStepResult
import com.example.network.TelegramApiResult
import com.example.network.TelegramBackupClient
import com.example.network.TelegramBotIdentity
import com.example.network.TelegramBotMemberPermissions
import com.example.network.TelegramChatInfo
import com.example.network.TelegramDocumentReceipt
import com.example.network.TelegramIncomingUpdate
import com.example.network.TelegramLoggingClient
import com.example.network.TelegramPairingManager
import com.example.network.TelegramWebhookInfo
import com.example.security.BotConfigStatus
import com.example.security.SecureTokenStore
import com.example.worker.BackupForegroundService
import com.example.worker.BackupSyncWorker
import com.example.worker.BootRecoveryReceiver
import com.example.worker.SystemDiagnosticTracker
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var context: Context
    private lateinit var db: BackupDatabase
    private lateinit var tokenStore: SecureTokenStore
    private lateinit var prefs: AppPreferencesRepository
    private lateinit var fakeBackupClient: FakeTelegramBackupClient
    private lateinit var fakeLoggingClient: FakeTelegramLoggingClient
    private lateinit var pairing: TelegramPairingManager
    private lateinit var logger: ActivityLogger
    private lateinit var orchestrator: BackupAndRestoreOrchestrator
    private lateinit var scanner: MediaDetectionAndScanner

    private val validBackupToken = "111222333:AAH_valid_backup_token_1234567890"
    private val validLogToken = "999888777:AAH_valid_logging_token_0987654321"
    private val backupChatId = 777888999L
    private val logGroupId = -1001234567890L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, BackupDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        tokenStore = SecureTokenStore(context).apply {
            clearBackupBotConfig()
            clearLoggingBotConfig()
        }
        prefs = AppPreferencesRepository(context)
        runBlocking {
            prefs.setMaxConcurrentUploads(1)
            prefs.setUploadSpeedMode(UploadSpeedMode.SEDANG)
            prefs.setChunkSizeMiB(15)
            prefs.setAutoBackupEnabled(true)
            prefs.setNetworkPolicy(NetworkPolicyMode.WIFI_AND_CELLULAR)
        }
        fakeBackupClient = FakeTelegramBackupClient()
        fakeLoggingClient = FakeTelegramLoggingClient()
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
    }

    @After
    fun tearDown() {
        scanner.stopContinuousBackgroundWatch()
        db.close()
        tokenStore.clearBackupBotConfig()
        tokenStore.clearLoggingBotConfig()
    }

    private suspend fun verifyBackupBotReady() {
        fakeBackupClient.reachableChatIds[backupChatId] =
            TelegramChatInfo(backupChatId, "private", "", "gfar_owner")
        val res = pairing.verifyConfiguredTarget(validBackupToken, backupChatId.toString(), isForBackupBot = true)
        assertTrue(res is PairingStepResult.TargetVerifiedSuccess)
    }

    private suspend fun verifyLoggingBotReady() {
        fakeLoggingClient.reachableChatIds[logGroupId] =
            TelegramChatInfo(logGroupId, "supergroup", "Grup Log Backup", "")
        fakeLoggingClient.memberPermissions[logGroupId] =
            TelegramBotMemberPermissions("administrator", canSendMessages = true, canSendDocuments = true)
        val res = pairing.verifyConfiguredTarget(validLogToken, logGroupId.toString(), isForBackupBot = false)
        assertTrue(res is PairingStepResult.TargetVerifiedSuccess)
    }

    @Test
    fun `app name and unknown extension file enqueue`() = runBlocking {
        assertEquals("Telegram Auto Backup", context.getString(R.string.app_name))
        val tempDir = File(context.cacheDir, "robo_univ_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val file1 = File(tempDir, "encrypted_vault.xcustom99").apply {
                writeBytes(ByteArray(4096) { (it % 251).toByte() })
            }
            val outcome1 = orchestrator.inspectAndEnqueueUri(
                uri = Uri.fromFile(file1),
                allowDuplicateOverride = true,
                triggerQueueImmediately = false
            )
            assertTrue(outcome1 is EnqueueOutcome.Enqueued)
            val item1 = (outcome1 as EnqueueOutcome.Enqueued).item
            assertEquals("encrypted_vault.xcustom99", item1.displayName)
            assertEquals(4096L, item1.sizeBytes)
            assertEquals("FILE", item1.category)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `bot security and target verification audit`() = runBlocking {
        // 1. Valid token with empty target ID -> BELUM_DIKONFIGURASI
        val resEmpty = pairing.verifyConfiguredTarget(validBackupToken, "", isForBackupBot = true)
        assertTrue(resEmpty is PairingStepResult.ValidationFailed)
        assertEquals(BotConfigStatus.BELUM_DIKONFIGURASI, (resEmpty as PairingStepResult.ValidationFailed).status)

        // 2. Malformed token -> GAGAL
        val resMalformed = pairing.verifyConfiguredTarget("invalid_token", "987654321", isForBackupBot = true)
        assertTrue(resMalformed is PairingStepResult.ValidationFailed)
        assertEquals(BotConfigStatus.GAGAL, (resMalformed as PairingStepResult.ValidationFailed).status)

        // 3. Unreachable target ID -> GAGAL
        fakeBackupClient.reachableChatIds.clear()
        val resUnreachable = pairing.verifyConfiguredTarget(validBackupToken, "555666777", isForBackupBot = true)
        assertTrue(resUnreachable is PairingStepResult.ValidationFailed)
        assertEquals(BotConfigStatus.GAGAL, (resUnreachable as PairingStepResult.ValidationFailed).status)

        // 4. Logging bot without group send permission -> GAGAL
        fakeLoggingClient.reachableChatIds[logGroupId] = TelegramChatInfo(logGroupId, "supergroup", "Grup Log", "")
        fakeLoggingClient.memberPermissions[logGroupId] =
            TelegramBotMemberPermissions("restricted", canSendMessages = false, canSendDocuments = false)
        val resNoPerm = pairing.verifyConfiguredTarget(validLogToken, logGroupId.toString(), isForBackupBot = false)
        assertTrue(resNoPerm is PairingStepResult.ValidationFailed)
        assertEquals(BotConfigStatus.GAGAL, (resNoPerm as PairingStepResult.ValidationFailed).status)

        // 5. Changing target ID invalidates dispatch until re-verified
        verifyBackupBotReady()
        assertTrue(tokenStore.getBackupBotConfig()!!.isReadyForDispatch)
        tokenStore.markTargetChangedRequiresVerification(
            isBackupBot = true,
            newToken = validBackupToken,
            newTargetChatId = 111222333L
        )
        assertFalse(tokenStore.getBackupBotConfig()!!.isReadyForDispatch)
    }

    @Test
    fun `multi-chunk upload, speed modes, concurrency 1 to 5, and restore verification`() = runBlocking {
        verifyBackupBotReady()
        verifyLoggingBotReady()
        val tempDir = File(context.cacheDir, "robo_transfer_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            // Speed hierarchy check: Lambat > Sedang > Cepat delay, Cepat > Sedang > Lambat buffer
            assertTrue(UploadSpeedMode.CEPAT.interChunkDelayMs < UploadSpeedMode.SEDANG.interChunkDelayMs)
            assertTrue(UploadSpeedMode.SEDANG.interChunkDelayMs < UploadSpeedMode.LAMBAT.interChunkDelayMs)
            assertTrue(UploadSpeedMode.CEPAT.ioBufferSizeBytes > UploadSpeedMode.SEDANG.ioBufferSizeBytes)

            // Multi-part upload + restore (min chunkSizeMiB = 5 MiB)
            prefs.setChunkSizeMiB(5)
            prefs.setUploadSpeedMode(UploadSpeedMode.CEPAT)
            val multiFile = File(tempDir, "archive_2parts.bin").apply {
                writeBytes(ByteArray(5 * 1024 * 1024 + 256_000) { ((it * 19) % 251).toByte() })
            }
            val enq = orchestrator.inspectAndEnqueueUri(
                uri = Uri.fromFile(multiFile),
                allowDuplicateOverride = true,
                triggerQueueImmediately = false
            ) as EnqueueOutcome.Enqueued
            orchestrator.processPendingQueue(isManualTrigger = true, waitIfAlreadyRunning = true)

            val completed = db.backupDao().getItemById(enq.item.id)!!
            assertEquals(JobStatus.COMPLETED.name, completed.status)
            assertEquals(2, completed.totalParts)
            assertEquals(CollectionBackupBadgeState.SUDAH_BACKUP, completed.collectionBadgeState)

            // Restore and verify SHA-256
            val restoreRes = orchestrator.restoreBackedUpFile(completed.id)
            assertTrue(restoreRes.isSuccess)

            // Concurrency 3 verification
            com.example.backup.IntegrityChecker.onTrimMemorySignal(0)
            prefs.setMaxConcurrentUploads(3)
            orchestrator.resetConcurrencyMetrics()
            fakeBackupClient.simulatedUploadDelayMs = 60L
            for (i in 1..4) {
                val f = File(tempDir, "conc_$i.jpg").apply { writeBytes(ByteArray(4096) { (it + i).toByte() }) }
                orchestrator.inspectAndEnqueueUri(Uri.fromFile(f), allowDuplicateOverride = true, triggerQueueImmediately = false)
            }
            orchestrator.processPendingQueue(isManualTrigger = true, waitIfAlreadyRunning = true)
            assertTrue(orchestrator.maxObservedConcurrentUploads in 1..3)
        } finally {
            fakeBackupClient.simulatedUploadDelayMs = 0L
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `camera high-res deduplication, SAF scan, and background stability scenarios`() = runBlocking {
        verifyBackupBotReady()
        val tempDir = File(context.cacheDir, "robo_bg_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            // 1. Camera thumbnail rejection & low-res vs full-res replacement
            val thumbFile = File(tempDir, "IMG_20261031_140500_thumb.jpg").apply {
                writeBytes(ByteArray(12_000) { idx -> (idx % 199).toByte() })
            }
            val outThumb = orchestrator.inspectAndEnqueueUri(
                uri = Uri.fromFile(thumbFile),
                allowDuplicateOverride = false,
                triggerQueueImmediately = false,
                isAutoBackgroundScan = true
            )
            assertTrue(outThumb is EnqueueOutcome.Rejected)

            val sub1 = File(tempDir, "sub1").apply { mkdirs() }
            val sub2 = File(tempDir, "sub2").apply { mkdirs() }
            val lowResFile = File(sub1, "IMG_20261031_140500.jpg").apply {
                writeBytes(ByteArray(32_000) { idx -> (idx % 199).toByte() })
            }
            val highResFile = File(sub2, "IMG_20261031_140500.jpg").apply {
                writeBytes(ByteArray(640_000) { idx -> ((idx * 7) % 251).toByte() })
            }
            val outLow = orchestrator.inspectAndEnqueueUri(
                uri = Uri.fromFile(lowResFile),
                allowDuplicateOverride = false,
                triggerQueueImmediately = false,
                preferredCreatedAtMillis = 1760000000000L,
                isAutoBackgroundScan = true
            ) as EnqueueOutcome.Enqueued

            val outHigh = orchestrator.inspectAndEnqueueUri(
                uri = Uri.fromFile(highResFile),
                allowDuplicateOverride = false,
                triggerQueueImmediately = false,
                preferredCreatedAtMillis = 1760000001000L,
                isAutoBackgroundScan = true
            ) as EnqueueOutcome.Enqueued

            // Low-res duplicate is replaced/removed and high-res (640 KB) is retained
            assertEquals(640_000L, db.backupDao().getItemById(outHigh.item.id)!!.sizeBytes)

            // 2. Delete local only keeps collection cover
            orchestrator.processPendingQueue(isManualTrigger = true, waitIfAlreadyRunning = true)
            val completedItem = db.backupDao().getItemById(outHigh.item.id)!!
            val delRes = orchestrator.deleteCollectionItem(
                targetItem = completedItem,
                mode = DeleteCollectionMode.DELETE_LOCAL_ONLY_KEEP_COVER
            )
            assertTrue(delRes.isSuccess)
            assertNotNull(db.backupDao().getItemById(outHigh.item.id))

            // 3. Standby 24/7 notification & memory trim resilience
            BackupForegroundService.enterStandbyMonitoringMode(context)
            orchestrator.onTrimMemory(40)
            SystemDiagnosticTracker.recordMemorySnapshot(context, "RoboTest", "TRIM_VERIFIED")
            assertTrue(SystemDiagnosticTracker.recordedEvents.isNotEmpty())

            // 4. Boot receiver & worker recovery
            val receiver = BootRecoveryReceiver()
            receiver.onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `stage 1 forensic diagnostics ram, service lifecycle, scan overlap, and saf uri masking`() = runBlocking {
        SystemDiagnosticTracker.clearAll()

        // 1. RAM Snapshot verification (PSS, Java Heap, Native Heap, Peak Java Heap, PID, Session)
        val memSnap = SystemDiagnosticTracker.captureMemorySnapshot("APP_START")
        val memLogLine = memSnap.toForensicLogString("TelegramBackupApplication")
        assertTrue(memLogLine.contains("[MEMORY]"))
        assertTrue(memLogLine.contains("process_session=${SystemDiagnosticTracker.processSessionId}"))
        assertTrue(memLogLine.contains("pid=${SystemDiagnosticTracker.currentPid}"))
        assertTrue(memLogLine.contains("JAVA_HEAP_USED="))
        assertTrue(memLogLine.contains("JAVA_HEAP_MAX="))
        assertTrue(memLogLine.contains("JAVA_HEAP_FREE="))
        assertTrue(memLogLine.contains("PEAK_JAVA_HEAP="))
        assertTrue(memLogLine.contains("NATIVE_HEAP_ALLOCATED="))
        assertTrue(memLogLine.contains("TOTAL_PSS="))
        assertTrue(memSnap.javaHeapUsedBytes > 0L)
        assertTrue(memSnap.peakJavaHeapBytes >= memSnap.javaHeapUsedBytes)

        SystemDiagnosticTracker.recordMemorySnapshot(context, "APP_START", "TelegramBackupApplication")
        assertTrue(SystemDiagnosticTracker.recordedEvents.any { it.eventType == "MEMORY_USAGE" })

        // 2. Process Exit Diagnostics (API 30+)
        val exits = SystemDiagnosticTracker.inspectAndRecordProcessExits(context)
        assertNotNull(exits)

        // 3. Foreground Service Lifecycle events
        SystemDiagnosticTracker.recordServiceLifecycle(
            context = context,
            event = "SERVICE_CREATE",
            startId = 0,
            trigger = "Service.onCreate",
            serviceStatus = "CREATED",
            stopReason = "NONE"
        )
        SystemDiagnosticTracker.recordServiceLifecycle(
            context = context,
            event = "SERVICE_START_COMMAND",
            startId = 1,
            trigger = "START_STICKY_NULL_INTENT",
            serviceStatus = "STARTING",
            stopReason = "NONE"
        )
        SystemDiagnosticTracker.recordServiceLifecycle(
            context = context,
            event = "SERVICE_RESTARTED",
            startId = 1,
            trigger = "START_STICKY_NULL_INTENT",
            serviceStatus = "RESTARTED",
            stopReason = "NONE"
        )
        SystemDiagnosticTracker.recordServiceLifecycle(
            context = context,
            event = "SERVICE_DESTROY",
            startId = 1,
            trigger = "Service.onDestroy",
            serviceStatus = "DESTROYED",
            stopReason = "STOPPED_NORMALLY"
        )
        assertTrue(SystemDiagnosticTracker.recordedEvents.any { it.eventType == "SERVICE_CREATE" })
        assertTrue(SystemDiagnosticTracker.recordedEvents.any { it.eventType == "SERVICE_RESTARTED" })
        assertTrue(SystemDiagnosticTracker.recordedEvents.any { it.eventType == "SERVICE_DESTROY" })

        // 4. Scan Session & Overlapping Scan Detection (try/finally safety)
        assertEquals(0, SystemDiagnosticTracker.currentActiveScansCount())
        val scan1 = SystemDiagnosticTracker.beginScanSession(
            context = context,
            triggerSource = "WATCHDOG",
            scanType = "MEDIASTORE_FULL",
            parentScanId = null
        )
        assertEquals(1, SystemDiagnosticTracker.currentActiveScansCount())

        // Start overlapping second scan
        val scan2 = SystemDiagnosticTracker.beginScanSession(
            context = context,
            triggerSource = "CONTENT_OBSERVER",
            scanType = "MEDIASTORE_FAST",
            parentScanId = scan1
        )
        assertEquals(2, SystemDiagnosticTracker.currentActiveScansCount())
        assertTrue(SystemDiagnosticTracker.maxConcurrentScansObserved.get() >= 2)
        assertTrue(SystemDiagnosticTracker.overlapEventsDetected.get() >= 1)
        assertTrue(
            SystemDiagnosticTracker.recordedEvents.any {
                it.eventType == "SCAN_CONCURRENCY" && it.status == "OVERLAP_DETECTED" && it.details.contains("overlap=true")
            }
        )

        // End both scans (one normal, one failed) and verify counter returns to 0
        SystemDiagnosticTracker.endScanSession(
            context = context,
            scanId = scan2,
            status = "SUCCESS",
            entriesExamined = 25,
            filesFound = 4,
            newCandidates = 2,
            skippedKnown = 21
        )
        assertEquals(1, SystemDiagnosticTracker.currentActiveScansCount())

        SystemDiagnosticTracker.endScanSession(
            context = context,
            scanId = scan1,
            status = "FAILED",
            errorReason = "Simulated IO error",
            entriesExamined = 100,
            filesFound = 10,
            newCandidates = 0,
            skippedKnown = 90,
            foldersTraversed = 3,
            maxSafDepth = 2
        )
        assertEquals(0, SystemDiagnosticTracker.currentActiveScansCount())
        assertTrue(SystemDiagnosticTracker.recordedEvents.any { it.eventType == "SCAN_FINISH" })
        assertTrue(SystemDiagnosticTracker.recordedEvents.any { it.eventType == "SCAN_FAILED" })

        // 5. SAF URI & Token Masking
        val rawSafLog = "Memindai content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FRahasiaPribadi/document/primary%3ADCIM%2FRahasiaPribadi%2Ffoto.jpg dengan token $validBackupToken"
        val masked = SystemDiagnosticTracker.maskSafUrisAndSecrets(rawSafLog)
        assertFalse(masked.contains("RahasiaPribadi"))
        assertFalse(masked.contains(validBackupToken))
        assertTrue(masked.contains("content://[REDACTED_URI:"))

        // 6. Local diagnostic categories are NOT forwarded to Telegram group
        verifyLoggingBotReady()
        fakeLoggingClient.sentMessages.clear()
        logger.log("INFO", ActivityLogger.CATEGORY_MEMORY, "[MEMORY] APP_START", "Snapshot")
        logger.log("WARN", ActivityLogger.CATEGORY_SCAN_CONCURRENCY, "[SCAN_CONCURRENCY] Overlap", "Overlap=true")
        logger.log("INFO", ActivityLogger.CATEGORY_SERVICE_LIFECYCLE, "[SERVICE_LIFECYCLE] Start", "FGS")
        logger.flushPendingLogsToTelegram()
        assertTrue(fakeLoggingClient.sentMessages.isEmpty())

        // 7. Forensic Report Builder
        val fullReport = SystemDiagnosticTracker.buildForensicDiagnosticReport(context)
        assertTrue(fullReport.contains("TELEGRAM AUTO BACKUP — STAGE 1 FORENSIC DIAGNOSTIC REPORT"))
        assertTrue(fullReport.contains("LIVE MEMORY SNAPSHOT"))
        assertTrue(fullReport.contains("FORENSIC DIAGNOSTIC EVENTS"))
    }

    @Test
    fun stage2ScanCoordinatorCoalescingPriorityAndSingleActiveScan() = runBlocking {
        SystemDiagnosticTracker.clearAll()
        db.backupDao().clearAllDiagnostics()

        val executedBatches = CopyOnWriteArrayList<CoalescedScanBatch>()
        val activeCounter = AtomicInteger(0)
        val maxActiveObserved = AtomicInteger(0)
        var simulatedScanDurationMs = 45L
        var failNextExecution = false

        val testScope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default
        )

        val coordinator = ScanCoordinator(
            context = context,
            scope = testScope,
            executor = { batch ->
                val cur = activeCounter.incrementAndGet()
                maxActiveObserved.updateAndGet { prev -> maxOf(prev, cur) }
                try {
                    if (simulatedScanDurationMs > 0L) {
                        delay(simulatedScanDurationMs)
                    }
                    if (failNextExecution) {
                        failNextExecution = false
                        throw IllegalStateException("Simulated scan I/O failure")
                    }
                    executedBatches.add(batch)
                    ScanExecutionResult(
                        enqueuedCount = batch.changedUris.size + batch.safTreeUris.size + 1,
                        entriesExamined = 10,
                        filesFound = 5,
                        skippedKnown = 2,
                        foldersTraversed = batch.safTreeUris.size
                    )
                } finally {
                    activeCounter.decrementAndGet()
                }
            }
        )

        // Scenario 1: Single scan execution
        val r1 = coordinator.submitScanAndAwait(
            ScanRequest(
                type = ScanType.MEDIASTORE_FAST,
                source = ScanTriggerSource.CONTENT_OBSERVER,
                priority = ScanPriority.NEW_FILE_EVENT,
                changedUris = setOf("content://media/external/images/media/101")
            )
        )
        assertEquals(2, r1.enqueuedCount)
        assertEquals(1, executedBatches.size)
        assertEquals(ScanType.MEDIASTORE_FAST, executedBatches.last().type)

        // Scenarios 2, 3, 7, 8, 16:
        // While 1 scan is active, multiple MEDIASTORE_FAST requests with duplicate & distinct URIs arrive
        // and coalesce into a single pending batch without losing any URI, and all callers receive the result.
        executedBatches.clear()
        simulatedScanDurationMs = 80L
        val firstActiveDeferred = kotlinx.coroutines.CompletableDeferred<ScanExecutionResult>()
        val jobActive = testScope.launch {
            val res = coordinator.submitScanAndAwait(
                ScanRequest(
                    type = ScanType.MEDIASTORE_FAST,
                    source = ScanTriggerSource.CONTENT_OBSERVER,
                    priority = ScanPriority.NEW_FILE_EVENT,
                    changedUris = setOf("content://media/external/images/media/1")
                )
            )
            firstActiveDeferred.complete(res)
        }
        delay(15L) // Wait until first scan is actively running

        val dDuplicate1 = testScope.async {
            coordinator.submitScanAndAwait(
                ScanRequest(
                    type = ScanType.MEDIASTORE_FAST,
                    source = ScanTriggerSource.CONTENT_OBSERVER,
                    priority = ScanPriority.NEW_FILE_EVENT,
                    changedUris = setOf("content://media/external/images/media/201")
                )
            )
        }
        val dDuplicate2 = testScope.async {
            coordinator.submitScanAndAwait(
                ScanRequest(
                    type = ScanType.MEDIASTORE_FAST,
                    source = ScanTriggerSource.WATCHDOG,
                    priority = ScanPriority.SCHEDULED_RECONCILIATION,
                    changedUris = setOf(
                        "content://media/external/images/media/201",
                        "content://media/external/video/media/202"
                    )
                )
            )
        }

        firstActiveDeferred.await()
        val resMerged1 = dDuplicate1.await()
        val resMerged2 = dDuplicate2.await()
        jobActive.join()

        assertEquals(2, executedBatches.size) // 1 active + 1 coalesced batch
        val coalescedFast = executedBatches[1]
        assertEquals(ScanType.MEDIASTORE_FAST, coalescedFast.type)
        assertEquals(
            setOf(
                "content://media/external/images/media/201",
                "content://media/external/video/media/202"
            ),
            coalescedFast.changedUris
        )
        assertTrue(coalescedFast.mergedCount >= 2)
        // Both coalesced callers receive the exact same ScanExecutionResult
        assertEquals(resMerged1.enqueuedCount, resMerged2.enqueuedCount)
        assertEquals(3, resMerged1.enqueuedCount)

        // Scenario 4: Two SAF_INCREMENTAL on different SAF folders merge into union safTreeUris without losing either
        executedBatches.clear()
        val activeBlocker1 = testScope.async {
            coordinator.submitScanAndAwait(
                ScanRequest(
                    type = ScanType.MEDIASTORE_FAST,
                    source = ScanTriggerSource.FOREGROUND_SERVICE,
                    priority = ScanPriority.SCHEDULED_RECONCILIATION
                )
            )
        }
        delay(15L)
        val saf1 = testScope.async {
            coordinator.submitScanAndAwait(
                ScanRequest(
                    type = ScanType.SAF_INCREMENTAL,
                    source = ScanTriggerSource.SAF_SCANNER,
                    priority = ScanPriority.NEW_FILE_EVENT,
                    safTreeUris = setOf("content://com.android.externalstorage.documents/tree/primary%3ADocuments")
                )
            )
        }
        val saf2 = testScope.async {
            coordinator.submitScanAndAwait(
                ScanRequest(
                    type = ScanType.SAF_INCREMENTAL,
                    source = ScanTriggerSource.SAF_SCANNER,
                    priority = ScanPriority.NEW_FILE_EVENT,
                    safTreeUris = setOf("content://com.android.externalstorage.documents/tree/primary%3ADownload")
                )
            )
        }
        activeBlocker1.await()
        val safRes1 = saf1.await()
        val safRes2 = saf2.await()
        assertEquals(2, executedBatches.size)
        val mergedSafBatch = executedBatches[1]
        assertEquals(ScanType.SAF_INCREMENTAL, mergedSafBatch.type)
        assertEquals(
            setOf(
                "content://com.android.externalstorage.documents/tree/primary%3ADocuments",
                "content://com.android.externalstorage.documents/tree/primary%3ADownload"
            ),
            mergedSafBatch.safTreeUris
        )
        assertEquals(safRes1.enqueuedCount, safRes2.enqueuedCount)

        // Scenario 5 & 6:
        // (5) MEDIASTORE_FAST + FULL_RECONCILIATION -> upgraded to FULL_RECONCILIATION while preserving changedUris
        // (6) FULL_RECONCILIATION + MEDIASTORE_FAST -> stays FULL_RECONCILIATION while preserving changedUris
        executedBatches.clear()
        val activeBlocker2 = testScope.async {
            coordinator.submitScanAndAwait(
                ScanRequest(
                    type = ScanType.SAF_INCREMENTAL,
                    source = ScanTriggerSource.SAF_SCANNER,
                    priority = ScanPriority.NEW_FILE_EVENT
                )
            )
        }
        delay(15L)
        val fastBeforeFull = testScope.async {
            coordinator.submitScanAndAwait(
                ScanRequest(
                    type = ScanType.MEDIASTORE_FAST,
                    source = ScanTriggerSource.CONTENT_OBSERVER,
                    priority = ScanPriority.NEW_FILE_EVENT,
                    changedUris = setOf("content://media/external/images/media/501")
                )
            )
        }
        val fullAfterFast = testScope.async {
            coordinator.submitScanAndAwait(
                ScanRequest(
                    type = ScanType.FULL_RECONCILIATION,
                    source = ScanTriggerSource.WORK_MANAGER,
                    priority = ScanPriority.SCHEDULED_RECONCILIATION,
                    includeAllUnbackedUp = true,
                    sinceTimestampMillis = 0L
                )
            )
        }
        val fastAfterFull = testScope.async {
            coordinator.submitScanAndAwait(
                ScanRequest(
                    type = ScanType.MEDIASTORE_FAST,
                    source = ScanTriggerSource.JOB_SCHEDULER,
                    priority = ScanPriority.NEW_FILE_EVENT,
                    changedUris = setOf("content://media/external/images/media/502")
                )
            )
        }
        activeBlocker2.await()
        fastBeforeFull.await()
        fullAfterFast.await()
        fastAfterFull.await()

        assertEquals(2, executedBatches.size)
        val upgradedBatch = executedBatches[1]
        assertEquals(ScanType.FULL_RECONCILIATION, upgradedBatch.type)
        assertTrue(upgradedBatch.includeAllUnbackedUp)
        assertEquals(0L, upgradedBatch.sinceTimestampMillis)
        assertEquals(
            setOf(
                "content://media/external/images/media/501",
                "content://media/external/images/media/502"
            ),
            upgradedBatch.changedUris
        )
        // Priority is also preserved as max (NEW_FILE_EVENT = 300 > SCHEDULED_RECONCILIATION = 100)
        assertEquals(ScanPriority.NEW_FILE_EVENT, upgradedBatch.priority)

        // Scenario 9 & 10: Priority ordering & MANUAL_SCAN is never lost when background scans are running
        executedBatches.clear()
        val activeBlocker3 = testScope.async {
            coordinator.submitScanAndAwait(
                ScanRequest(
                    type = ScanType.MEDIASTORE_FAST,
                    source = ScanTriggerSource.CONTENT_OBSERVER,
                    priority = ScanPriority.NEW_FILE_EVENT
                )
            )
        }
        delay(15L)
        // Queue low-priority scheduled reconciliation first, then recovery SAF, then high-priority MANUAL_SCAN
        val scheduledDeferred = testScope.async {
            coordinator.submitScanAndAwait(
                ScanRequest(
                    type = ScanType.FULL_RECONCILIATION,
                    source = ScanTriggerSource.ALARM_MANAGER,
                    priority = ScanPriority.SCHEDULED_RECONCILIATION
                )
            )
        }
        val safRecoveryDeferred = testScope.async {
            coordinator.submitScanAndAwait(
                ScanRequest(
                    type = ScanType.SAF_INCREMENTAL,
                    source = ScanTriggerSource.RECOVERY,
                    priority = ScanPriority.RECOVERY_SCAN,
                    safTreeUris = setOf("content://com.android.externalstorage.documents/tree/primary%3ADCIM")
                )
            )
        }
        val manualDeferred = testScope.async {
            coordinator.submitScanAndAwait(
                ScanRequest(
                    type = ScanType.MANUAL_SCAN,
                    source = ScanTriggerSource.MANUAL,
                    priority = ScanPriority.MANUAL_SCAN,
                    manualAction = ManualScanAction.OLD_FILES_PREVIEW
                )
            )
        }
        activeBlocker3.await()
        manualDeferred.await()
        safRecoveryDeferred.await()
        scheduledDeferred.await()

        // First executed was activeBlocker3, then MANUAL_SCAN (400), then SAF_INCREMENTAL (RECOVERY 200), then FULL_RECONCILIATION (100)
        assertEquals(4, executedBatches.size)
        assertEquals(ScanType.MANUAL_SCAN, executedBatches[1].type)
        assertEquals(ScanType.SAF_INCREMENTAL, executedBatches[2].type)
        assertEquals(ScanType.FULL_RECONCILIATION, executedBatches[3].type)

        // Scenario 12: Error during scan -> SCAN_FAILED recorded, isRunning resets to false, next scan runs
        failNextExecution = true
        var caughtExpectedFailure = false
        try {
            coordinator.submitScanAndAwait(
                ScanRequest(
                    type = ScanType.MEDIASTORE_FAST,
                    source = ScanTriggerSource.WATCHDOG,
                    priority = ScanPriority.SCHEDULED_RECONCILIATION
                )
            )
        } catch (_: IllegalStateException) {
            caughtExpectedFailure = true
        }
        assertTrue(caughtExpectedFailure)
        assertFalse(coordinator.isScanRunning())
        assertTrue(coordinator.totalFailedCount.get() >= 1)

        // Subsequent scan must execute normally after error
        val recoveryAfterFail = coordinator.submitScanAndAwait(
            ScanRequest(
                type = ScanType.MEDIASTORE_FAST,
                source = ScanTriggerSource.RECOVERY,
                priority = ScanPriority.RECOVERY_SCAN,
                changedUris = setOf("content://media/external/images/media/999")
            )
        )
        assertEquals(2, recoveryAfterFail.enqueuedCount)

        // Scenario 13: Cancelled scan -> SCAN_CANCELLED recorded, isRunning resets to false, next scan runs
        simulatedScanDurationMs = 300L
        val cancelledDeferred = testScope.async {
            coordinator.submitScanAndAwait(
                ScanRequest(
                    type = ScanType.FULL_RECONCILIATION,
                    source = ScanTriggerSource.WORK_MANAGER,
                    priority = ScanPriority.SCHEDULED_RECONCILIATION
                )
            )
        }
        var waitStartMs = 0L
        while (!coordinator.isScanRunning() && waitStartMs < 200L) {
            delay(5L)
            waitStartMs += 5L
        }
        assertTrue(coordinator.isScanRunning())
        coordinator.cancelActiveAndPendingScans("Unit test cancellation")
        runCatching { cancelledDeferred.await() }
        var waitStopMs = 0L
        while (coordinator.isScanRunning() && waitStopMs < 200L) {
            delay(5L)
            waitStopMs += 5L
        }
        assertFalse(coordinator.isScanRunning())
        assertTrue(coordinator.totalCancelledCount.get() >= 1)

        simulatedScanDurationMs = 20L
        val afterCancelRes = coordinator.submitScanAndAwait(
            ScanRequest(
                type = ScanType.MEDIASTORE_FAST,
                source = ScanTriggerSource.MANUAL,
                priority = ScanPriority.MANUAL_SCAN
            )
        )
        assertEquals(1, afterCancelRes.enqueuedCount)

        // Scenario 14: Concurrent storm from ContentObserver + Watchdog + WorkManager + JobScheduler +
        // AlarmManager + ForegroundService + SAF + Manual -> maximum_active_heavy_scans == 1
        simulatedScanDurationMs = 15L
        val stormRequests = listOf(
            ScanRequest(type = ScanType.MEDIASTORE_FAST, source = ScanTriggerSource.CONTENT_OBSERVER, priority = ScanPriority.NEW_FILE_EVENT, changedUris = setOf("content://media/1")),
            ScanRequest(type = ScanType.MEDIASTORE_FAST, source = ScanTriggerSource.CONTENT_OBSERVER, priority = ScanPriority.NEW_FILE_EVENT, changedUris = setOf("content://media/2")),
            ScanRequest(type = ScanType.MEDIASTORE_FAST, source = ScanTriggerSource.WATCHDOG, priority = ScanPriority.SCHEDULED_RECONCILIATION),
            ScanRequest(type = ScanType.FULL_RECONCILIATION, source = ScanTriggerSource.WORK_MANAGER, priority = ScanPriority.SCHEDULED_RECONCILIATION, includeAllUnbackedUp = true),
            ScanRequest(type = ScanType.MEDIASTORE_FAST, source = ScanTriggerSource.JOB_SCHEDULER, priority = ScanPriority.NEW_FILE_EVENT, changedUris = setOf("content://media/3")),
            ScanRequest(type = ScanType.FULL_RECONCILIATION, source = ScanTriggerSource.ALARM_MANAGER, priority = ScanPriority.SCHEDULED_RECONCILIATION),
            ScanRequest(type = ScanType.MEDIASTORE_FAST, source = ScanTriggerSource.FOREGROUND_SERVICE, priority = ScanPriority.SCHEDULED_RECONCILIATION),
            ScanRequest(type = ScanType.SAF_INCREMENTAL, source = ScanTriggerSource.SAF_SCANNER, priority = ScanPriority.NEW_FILE_EVENT, safTreeUris = setOf("content://saf/folderA")),
            ScanRequest(type = ScanType.SAF_INCREMENTAL, source = ScanTriggerSource.SAF_SCANNER, priority = ScanPriority.NEW_FILE_EVENT, safTreeUris = setOf("content://saf/folderB")),
            ScanRequest(type = ScanType.MANUAL_SCAN, source = ScanTriggerSource.MANUAL, priority = ScanPriority.MANUAL_SCAN, manualAction = ManualScanAction.COLLECTION_SCAN)
        )
        val stormJobs = stormRequests.map { req ->
            testScope.async { coordinator.submitScanAndAwait(req) }
        }
        for (job in stormJobs) {
            job.await()
        }

        assertEquals(1, maxActiveObserved.get())
        assertEquals(1, coordinator.maxActiveHeavyScansObserved.get())
        assertFalse(coordinator.isScanRunning())
        assertEquals(0, coordinator.getPendingCount())
    }

    @Test
    fun stage2MediaDetectionAndScannerIntegrationRecursionGuardAndSingleSession() = runBlocking {
        SystemDiagnosticTracker.clearAll()
        db.backupDao().clearAllDiagnostics()
        prefs.setAutoBackupEnabled(true)

        val scanCoordinator = scanner.scanCoordinator

        // Verify recursion guard inside ActiveScanExecutionContext
        val recursiveResult = kotlinx.coroutines.withContext(
            com.example.backup.ActiveScanExecutionContext(
                batchId = "batch_test_recursion",
                scanType = ScanType.FULL_RECONCILIATION
            )
        ) {
            scanCoordinator.submitScanAndAwait(
                ScanRequest(
                    type = ScanType.MEDIASTORE_FAST,
                    source = ScanTriggerSource.INTERNAL_FALLBACK,
                    priority = ScanPriority.NEW_FILE_EVENT
                )
            )
        }
        assertEquals(0, recursiveResult.enqueuedCount)
        assertTrue(scanCoordinator.totalRecursivePrevented.get() >= 1)

        // Verify real MediaDetectionAndScanner public request methods route through ScanCoordinator
        // and never exceed 1 concurrent scan session in SystemDiagnosticTracker
        SystemDiagnosticTracker.clearAll()
        val parallelRealScans = listOf(
            async(kotlinx.coroutines.Dispatchers.IO) {
                scanner.requestMediaScan(
                    changedUri = Uri.parse("content://media/external/images/media/777"),
                    source = ScanTriggerSource.CONTENT_OBSERVER
                )
            },
            async(kotlinx.coroutines.Dispatchers.IO) {
                scanner.requestFullReconciliation(
                    source = ScanTriggerSource.WORK_MANAGER,
                    sinceTimestampMillis = 0L,
                    includeAllUnbackedUp = true
                )
            },
            async(kotlinx.coroutines.Dispatchers.IO) {
                scanner.requestSafScan(
                    explicitTreeUri = null,
                    source = ScanTriggerSource.SAF_SCANNER
                )
            },
            async(kotlinx.coroutines.Dispatchers.IO) {
                scanner.requestManualOldFilesPreview(source = ScanTriggerSource.MANUAL)
            },
            async(kotlinx.coroutines.Dispatchers.IO) {
                scanner.requestManualCollectionScan(source = ScanTriggerSource.MANUAL)
            }
        )
        for (deferred in parallelRealScans) {
            deferred.await()
        }

        assertTrue(
            "Expected maxConcurrentScansObserved <= 1 but was ${SystemDiagnosticTracker.maxConcurrentScansObserved.get()}",
            SystemDiagnosticTracker.maxConcurrentScansObserved.get() <= 1
        )
        assertTrue(
            "Expected scanCoordinator.maxActiveHeavyScansObserved <= 1 but was ${scanCoordinator.maxActiveHeavyScansObserved.get()}",
            scanCoordinator.maxActiveHeavyScansObserved.get() <= 1
        )
        assertEquals(0, SystemDiagnosticTracker.currentActiveScansCount())
        assertFalse(scanCoordinator.isScanRunning())

        // Verify upload queue is unaffected while scan runs
        val sampleFile = File(context.cacheDir, "stage2_coexistence.jpg").apply {
            writeBytes(ByteArray(2048) { (it % 97).toByte() })
        }
        val enqueueOutcome = orchestrator.inspectAndEnqueueUri(
            uri = Uri.fromFile(sampleFile),
            allowDuplicateOverride = true,
            triggerQueueImmediately = false
        )
        assertTrue(enqueueOutcome is EnqueueOutcome.Enqueued)
        sampleFile.delete()

        // Verify Forensic Diagnostic Report includes Stage 2 ScanCoordinator metrics
        val report = SystemDiagnosticTracker.buildForensicDiagnosticReport(context)
        assertTrue(report.contains("ScanCoordinator  :"))
        assertTrue(report.contains("MaxActiveHeavyScans="))
    }
}

private class FakeTelegramBackupClient : TelegramBackupClient() {
    var shouldFailGetMe = false
    var shouldFailNextUploadRetryable = false
    var simulatedUploadDelayMs: Long = 0L
    var simulatedDownloadDelayMs: Long = 0L
    val uploadSeq = AtomicInteger(0)
    val downloadCount = AtomicInteger(0)
    var botIdentity = TelegramBotIdentity(101L, true, "BackupBot", "gfar_backup_bot")
    val reachableChatIds = ConcurrentHashMap<Long, TelegramChatInfo>()
    val memberPermissions = ConcurrentHashMap<Long, TelegramBotMemberPermissions>()
    val sentMessages = CopyOnWriteArrayList<Pair<Long, String>>()
    val uploadedDocs = CopyOnWriteArrayList<Pair<Long, String>>()
    val deletedMessages = CopyOnWriteArrayList<Pair<Long, Long>>()
    val uploadedFilePayloads = ConcurrentHashMap<String, ByteArray>()
    var incomingUpdates = emptyList<TelegramIncomingUpdate>()

    override suspend fun getMe(token: String): TelegramApiResult<TelegramBotIdentity> {
        if (shouldFailGetMe) return TelegramApiResult.Error(401, 401, "Unauthorized", isRetryable = false)
        return TelegramApiResult.Success(botIdentity)
    }

    override suspend fun getWebhookInfo(token: String): TelegramApiResult<TelegramWebhookInfo> =
        TelegramApiResult.Success(TelegramWebhookInfo("", false, 0))

    override suspend fun getChat(token: String, chatId: Long): TelegramApiResult<TelegramChatInfo> {
        val chat = reachableChatIds[chatId]
            ?: return TelegramApiResult.Error(400, 400, "Bad Request: chat not found", isRetryable = false)
        return TelegramApiResult.Success(chat)
    }

    override suspend fun getBotMemberPermissions(
        token: String,
        chatId: Long,
        botUserId: Long
    ): TelegramApiResult<TelegramBotMemberPermissions> {
        val perms = memberPermissions[chatId]
            ?: TelegramBotMemberPermissions("member", canSendMessages = true, canSendDocuments = true)
        return TelegramApiResult.Success(perms)
    }

    override suspend fun sendMessage(token: String, chatId: Long, text: String): TelegramApiResult<Long> {
        if (!reachableChatIds.containsKey(chatId)) {
            return TelegramApiResult.Error(400, 400, "Chat not reachable", isRetryable = false)
        }
        sentMessages.add(chatId to text)
        return TelegramApiResult.Success(1001L + sentMessages.size)
    }

    override suspend fun deleteMessage(token: String, chatId: Long, messageId: Long): TelegramApiResult<Boolean> {
        deletedMessages.add(chatId to messageId)
        return TelegramApiResult.Success(true)
    }

    override suspend fun getUpdates(
        token: String,
        offset: Long?,
        timeoutSeconds: Int
    ): TelegramApiResult<List<TelegramIncomingUpdate>> = TelegramApiResult.Success(incomingUpdates)

    override suspend fun sendDocumentFile(
        token: String,
        chatId: Long,
        file: File,
        uploadFileName: String,
        mimeType: String,
        caption: String,
        onProgressBytes: (Long) -> Unit
    ): TelegramApiResult<TelegramDocumentReceipt> {
        if (simulatedUploadDelayMs > 0L) delay(simulatedUploadDelayMs)
        if (shouldFailNextUploadRetryable) {
            return TelegramApiResult.Error(502, 502, "Bad Gateway temporary error", isRetryable = true)
        }
        onProgressBytes((file.length() / 2L).coerceAtLeast(1L))
        onProgressBytes(file.length())
        val seq = uploadSeq.incrementAndGet()
        uploadedDocs.add(chatId to uploadFileName)
        val generatedFileId = "file_id_$seq"
        uploadedFilePayloads[generatedFileId] = file.readBytes()
        return TelegramApiResult.Success(
            TelegramDocumentReceipt(
                messageId = 2000L + seq,
                fileId = generatedFileId,
                fileUniqueId = "uniq_$seq",
                fileName = uploadFileName,
                fileSize = file.length(),
                mimeType = mimeType
            )
        )
    }

    override suspend fun downloadFileById(
        token: String,
        fileId: String,
        destinationFile: File,
        onProgressBytes: (Long) -> Unit
    ): TelegramApiResult<File> {
        downloadCount.incrementAndGet()
        if (simulatedDownloadDelayMs > 0L) delay(simulatedDownloadDelayMs)
        val payload = uploadedFilePayloads[fileId]
            ?: return TelegramApiResult.Error(404, 404, "File not found in fake cloud", isRetryable = false)
        destinationFile.parentFile?.mkdirs()
        destinationFile.writeBytes(payload)
        onProgressBytes(payload.size.toLong())
        return TelegramApiResult.Success(destinationFile)
    }
}

private class FakeTelegramLoggingClient : TelegramLoggingClient() {
    var botIdentity = TelegramBotIdentity(202L, true, "LoggingBot", "gfar_log_bot")
    val reachableChatIds = ConcurrentHashMap<Long, TelegramChatInfo>()
    val memberPermissions = ConcurrentHashMap<Long, TelegramBotMemberPermissions>()
    val sentMessages = CopyOnWriteArrayList<Pair<Long, String>>()

    override suspend fun getMe(token: String): TelegramApiResult<TelegramBotIdentity> =
        TelegramApiResult.Success(botIdentity)

    override suspend fun getWebhookInfo(token: String): TelegramApiResult<TelegramWebhookInfo> =
        TelegramApiResult.Success(TelegramWebhookInfo("", false, 0))

    override suspend fun getChat(token: String, chatId: Long): TelegramApiResult<TelegramChatInfo> {
        val chat = reachableChatIds[chatId]
            ?: return TelegramApiResult.Error(400, 400, "Bad Request: group chat not found", isRetryable = false)
        return TelegramApiResult.Success(chat)
    }

    override suspend fun getBotMemberPermissions(
        token: String,
        chatId: Long,
        botUserId: Long
    ): TelegramApiResult<TelegramBotMemberPermissions> {
        val perms = memberPermissions[chatId]
            ?: return TelegramApiResult.Error(403, 403, "Forbidden: bot is not a member of the group", isRetryable = false)
        return TelegramApiResult.Success(perms)
    }

    override suspend fun sendMessage(token: String, chatId: Long, text: String): TelegramApiResult<Long> {
        val perms = memberPermissions[chatId]
        if (perms != null && !perms.canSendMessages) {
            return TelegramApiResult.Error(403, 403, "Forbidden: no permission to send messages", isRetryable = false)
        }
        sentMessages.add(chatId to text)
        return TelegramApiResult.Success(3000L + sentMessages.size)
    }
}
