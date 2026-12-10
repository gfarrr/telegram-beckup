package com.example

import android.app.NotificationManager
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.example.backup.BackupAndRestoreOrchestrator
import com.example.backup.MediaDetectionAndScanner
import com.example.backup.IntegrityChecker
import com.example.backup.ScanPriority
import com.example.backup.ScanRequest
import com.example.backup.ScanTriggerSource
import com.example.backup.ScanType
import com.example.data.db.BackupCategory
import com.example.data.db.BackupDatabase
import com.example.data.db.BackupItemEntity
import com.example.data.db.JobStatus
import com.example.data.prefs.AppPreferencesRepository
import com.example.data.prefs.MediaStoreVolumeCheckpoint
import com.example.data.prefs.NetworkPolicyMode
import com.example.data.prefs.UploadSpeedMode
import com.example.logging.ActivityLogger
import com.example.network.NetworkPolicyManager
import com.example.network.PairingStepResult
import com.example.network.TelegramApiResult
import com.example.network.TelegramBackupClient
import com.example.network.TelegramDocumentReceipt
import com.example.network.TelegramPairingManager
import com.example.security.BotConfigStatus
import com.example.security.SecureTokenStore
import com.example.worker.BackupForegroundService
import com.example.worker.BackupSyncWorker
import com.example.worker.SystemDiagnosticTracker
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BackgroundAutoBackupRegressionTest {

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
    private lateinit var tempRootDir: File

    private val validToken = "123456789:AAH_bg_regression_token_1234567890"
    private val chatId = 987654321L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        BackupSyncWorker.getWorkManagerSafe(context)
        BackupSyncWorker.resetSchedulerStateForTesting(context)
        BackupForegroundService.clearRecordedNotifications()
        SystemDiagnosticTracker.clearAll()

        tempRootDir = File(context.cacheDir, "bg_regression_${System.nanoTime()}").apply { mkdirs() }
        Stage3FakeMediaStoreProvider.reset(tempRootDir)
        Stage3FakeSafDocumentsProvider.reset(tempRootDir)
        Robolectric.setupContentProvider(Stage3FakeMediaStoreProvider::class.java, "media")
        Robolectric.setupContentProvider(Stage3FakeSafDocumentsProvider::class.java, Stage3FakeSafDocumentsProvider.AUTHORITY)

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
            prefs.setCategoryEnabled(photos = true, videos = false, documents = false)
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
        scanner = MediaDetectionAndScanner(
            context = context,
            dao = db.backupDao(),
            preferences = prefs,
            orchestrator = orchestrator,
            logger = logger
        )
        scanner.customMediaStoreVersionProvider = { "v1" }
        scanner.customMediaStoreGenerationProvider = null
        ServiceLocator.setTestOverrides(
            dao = db.backupDao(),
            preferences = prefs,
            orchestrator = orchestrator,
            mediaScanner = scanner
        )

        runBlocking {
            val res = pairing.verifyConfiguredTarget(validToken, chatId.toString(), isForBackupBot = true)
            assertTrue(res is PairingStepResult.TargetVerifiedSuccess)
        }
    }

    @After
    fun tearDown() {
        scanner.stopContinuousBackgroundWatch()
        BackupSyncWorker.resetSchedulerStateForTesting(context)
        ServiceLocator.clearTestOverrides()
        BackupForegroundService.clearRecordedNotifications()
        db.close()
        tokenStore.clearBackupBotConfig()
        tokenStore.clearLoggingBotConfig()
        tempRootDir.deleteRecursively()
    }

    @Test
    fun `test 1 - enqueueMediaEventScan uses separate unique work without being dropped by armed ContentUriTrigger and cancels both when disabled`() {
        val wm = WorkManager.getInstance(context)
        BackupSyncWorker.ensurePersistentSchedulesRegistered(
            context = context,
            autoBackupEnabled = true,
            policyMode = NetworkPolicyMode.WIFI_AND_CELLULAR,
            triggerSource = "RegressionTest"
        )

        val uriTriggerWorks = wm.getWorkInfosForUniqueWork(BackupSyncWorker.WORK_MEDIA_EVENT)
            .get(5, TimeUnit.SECONDS)
        assertEquals(1, uriTriggerWorks.size)
        assertEquals(WorkInfo.State.ENQUEUED, uriTriggerWorks.first().state)

        // Immediate media event scan MUST enqueue on WORK_MEDIA_IMMEDIATE_SCAN even while WORK_MEDIA_EVENT is ENQUEUED
        BackupSyncWorker.enqueueMediaEventScan(
            context = context,
            changedUris = listOf(Uri.parse("content://media/external/images/media/7001")),
            triggerSource = "ImmediateEventTest"
        )

        val immediateWorks = wm.getWorkInfosForUniqueWork(BackupSyncWorker.WORK_MEDIA_IMMEDIATE_SCAN)
            .get(5, TimeUnit.SECONDS)
        assertEquals(1, immediateWorks.size)
        assertEquals(WorkInfo.State.ENQUEUED, immediateWorks.first().state)

        // Disabling autoBackup must cancel both WORK_MEDIA_EVENT and WORK_MEDIA_IMMEDIATE_SCAN
        BackupSyncWorker.scheduleOrUpdatePeriodicWork(
            context = context,
            autoBackupEnabled = false,
            policyMode = NetworkPolicyMode.WIFI_AND_CELLULAR,
            triggerSource = "DisableTest"
        )
        val afterDisableTrigger = wm.getWorkInfosForUniqueWork(BackupSyncWorker.WORK_MEDIA_EVENT)
            .get(5, TimeUnit.SECONDS)
        val afterDisableImmediate = wm.getWorkInfosForUniqueWork(BackupSyncWorker.WORK_MEDIA_IMMEDIATE_SCAN)
            .get(5, TimeUnit.SECONDS)
        assertTrue(afterDisableTrigger.isEmpty() || afterDisableTrigger.all { it.state == WorkInfo.State.CANCELLED })
        assertTrue(afterDisableImmediate.isEmpty() || afterDisableImmediate.all { it.state == WorkInfo.State.CANCELLED })
    }

    @Test
    fun `test 2 - IS_PENDING file in background schedules bounded follow-up, preserves watermark, uploads on second pass, and leaves no sticky ongoing standby notification`() = runBlocking {
        // Older committed baseline photo
        Stage3FakeMediaStoreProvider.addMediaRow(
            id = 5000L,
            displayName = "baseline_5000.jpg",
            mimeType = "image/jpeg",
            sizeBytes = 4096L,
            dateAddedSec = 1_700_000_000L,
            generationAdded = 50L,
            isPending = 0,
            createDiskFile = true
        )
        // New photo captured while IS_PENDING = 1
        Stage3FakeMediaStoreProvider.addMediaRow(
            id = 5001L,
            displayName = "camera_capture_5001.jpg",
            mimeType = "image/jpeg",
            sizeBytes = 0L,
            dateAddedSec = 1_700_000_010L,
            generationAdded = 51L,
            isPending = 1,
            createDiskFile = true
        )

        // First background media event worker pass hits IS_PENDING = 1
        val pass1 = BackupSyncWorker.executeMediaEventWorkerPass(
            context = context,
            workId = "bg-pass-1",
            runAttemptCount = 0,
            triggeredUris = listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI),
            triggerSource = "CONTENT_URI_TRIGGER"
        )
        assertEquals(ListenableWorker.Result.success(), pass1)

        // Watermark must stop at 5000 / gen 50 so 5001 is NOT skipped when it commits
        val checkpointAfterPending = prefs.getMediaStoreCheckpoint("external_primary")
        assertEquals(5000L, checkpointAfterPending.lastMaxMediaId)
        assertEquals(50L, checkpointAfterPending.lastGenerationAdded)

        // Bounded IS_PENDING follow-up work must be scheduled on WORK_MEDIA_IMMEDIATE_SCAN
        val wm = WorkManager.getInstance(context)
        val followUps = wm.getWorkInfosForUniqueWork(BackupSyncWorker.WORK_MEDIA_IMMEDIATE_SCAN)
            .get(5, TimeUnit.SECONDS)
        assertEquals(1, followUps.size)
        assertEquals(WorkInfo.State.ENQUEUED, followUps.first().state)

        // Camera finishes writing IS_PENDING -> 0
        Stage3FakeMediaStoreProvider.updatePendingFlag(id = 5001L, isPending = 0, newSizeBytes = 12_288L)

        // Simulated follow-up execution (attempt = 0 -> finished upload)
        val pass2 = BackupSyncWorker.executeMediaEventWorkerPass(
            context = context,
            workId = "bg-pass-2",
            runAttemptCount = 0,
            triggeredUris = emptyList(),
            triggerSource = "IS_PENDING_FOLLOWUP",
            pendingWriteAttempt = 0
        )
        assertEquals(ListenableWorker.Result.success(), pass2)

        val recoveryResult = BackupSyncWorker.executePendingRecoveryWorkerPass(
            context = context,
            workId = "bg-upload-pass",
            runAttemptCount = 0,
            triggerSource = "BACKGROUND_UPLOAD"
        )
        assertEquals(ListenableWorker.Result.success(), recoveryResult)

        // Both photos must now be COMPLETED in DB without opening MainActivity
        val item5000 = db.backupDao().findAnyByUri("content://media/external/images/media/5000")
        val item5001 = db.backupDao().findAnyByUri("content://media/external/images/media/5001")
        assertNotNull(item5000)
        assertNotNull(item5001)
        assertEquals(JobStatus.COMPLETED.name, item5000?.status)
        assertEquals(JobStatus.COMPLETED.name, item5001?.status)

        // Standby notification (4109) must NOT remain stuck active after idle completion
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val activeIds = shadowOf(nm).allNotifications.map { it.extras }
        assertFalse(BackupForegroundService.isStandbyNotificationActiveInSystem(context))
        assertTrue(activeIds.isNotEmpty() || !BackupForegroundService.isServiceCurrentlyForeground)
        assertFalse(BackupForegroundService.isServiceCurrentlyForeground)
    }

    @Test
    fun `test 3 - unbaselined device with 2300 existing photos detects newest newly added photos first without truncation`() = runBlocking {
        // 2,300 old photos already in MediaStore with initialBaselineEstablished = false
        for (i in 1..2300) {
            val id = i.toLong()
            Stage3FakeMediaStoreProvider.addMediaRow(
                id = id,
                displayName = "archive_photo_$i.jpg",
                mimeType = "image/jpeg",
                sizeBytes = 2048L,
                dateAddedSec = 1_690_000_000L + i,
                generationAdded = id,
                isPending = 0,
                createDiskFile = false
            )
        }
        // 3 brand new photos taken at the very top (IDs 2301..2303)
        for (i in 2301..2303) {
            val id = i.toLong()
            Stage3FakeMediaStoreProvider.addMediaRow(
                id = id,
                displayName = "brand_new_shot_$i.jpg",
                mimeType = "image/jpeg",
                sizeBytes = 6144L,
                dateAddedSec = 1_710_000_000L + i,
                generationAdded = id,
                isPending = 0,
                createDiskFile = true
            )
        }

        val result = scanner.scanCoordinator.submitScanAndAwait(
            ScanRequest(
                type = ScanType.MEDIASTORE_FAST,
                source = ScanTriggerSource.WORK_MANAGER,
                priority = ScanPriority.NEW_FILE_EVENT,
                changedUris = setOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI.toString())
            )
        )

        assertEquals("SUCCESS", result.status)
        for (i in 2301..2303) {
            val queued = db.backupDao().findAnyByUri("content://media/external/images/media/$i")
            assertNotNull("Brand new item $i must NOT be truncated behind 2300 old photos", queued)
        }
        val checkpoint = prefs.getMediaStoreCheckpoint("external_primary")
        assertTrue("Initial baseline must be established after scanning top window", checkpoint.initialBaselineEstablished)
        assertEquals(2303L, checkpoint.lastMaxMediaId)
    }

    @Test
    fun `test 4 - transient bot health downgrade when verified earlier self-heals automatically during background pass`() = runBlocking {
        // Simulate temporary network hiccup earlier that set lastCheckOk = false while keeping verifiedAt > 0
        tokenStore.updateBotHealthStatus(
            isBackupBot = true,
            isOk = false,
            errorMessage = "Temporary timeout",
            explicitStatus = BotConfigStatus.GAGAL
        )
        assertFalse(orchestrator.isBackupBotReadyForAutoDispatch())
        assertTrue(orchestrator.canAttemptAutoDispatchOrSelfHeal())

        Stage3FakeMediaStoreProvider.addMediaRow(
            id = 8801L,
            displayName = "bg_self_heal_8801.jpg",
            mimeType = "image/jpeg",
            sizeBytes = 5120L,
            dateAddedSec = 1_710_000_500L,
            generationAdded = 88L,
            isPending = 0,
            createDiskFile = true
        )

        val workerRes = BackupSyncWorker.executeMediaEventWorkerPass(
            context = context,
            workId = "self-heal-worker",
            runAttemptCount = 0,
            triggeredUris = listOf(Uri.parse("content://media/external/images/media/8801")),
            triggerSource = "BACKGROUND_SELF_HEAL_TEST"
        )
        assertEquals(ListenableWorker.Result.success(), workerRes)

        val item = db.backupDao().findAnyByUri("content://media/external/images/media/8801")
        assertNotNull(item)
        assertEquals(JobStatus.COMPLETED.name, item?.status)
        assertTrue(orchestrator.isBackupBotReadyForAutoDispatch())
    }

    @Test
    fun `test 5 - screenshot or queued file whose stream size differs from stale metadata resyncs automatically and completes upload`() = runBlocking {
        // Case A: Screenshot recorded with stale smaller sizeBytes (2048) while actual stream on disk is larger (8192)
        Stage3FakeMediaStoreProvider.addMediaRow(
            id = 9101L,
            displayName = "Screenshot_20260401_bigger.png",
            mimeType = "image/png",
            sizeBytes = 8192L,
            dateAddedSec = 1_710_100_000L,
            generationAdded = 91L,
            isPending = 0,
            createDiskFile = true
        )
        val uriLarger = "content://media/external/images/media/9101"
        val itemLarger = BackupItemEntity(
            id = "item-screenshot-larger",
            sourceUri = uriLarger,
            displayName = "Screenshot_20260401_bigger.png",
            mimeType = "image/png",
            category = BackupCategory.PHOTO.name,
            sizeBytes = 2048L, // stale smaller size
            sha256 = "0000000000000000000000000000000000000000000000000000000000000001",
            status = JobStatus.QUEUED.name,
            totalParts = 1,
            uploadedParts = 0,
            uploadedBytes = 0L,
            botId = 101L,
            targetChatId = chatId,
            createdAt = System.currentTimeMillis(),
            updatedAt = System.currentTimeMillis(),
            backedUpAt = null
        )
        db.backupDao().upsertItem(itemLarger)

        // Case B: Downloaded/edited photo recorded with stale larger sizeBytes (12288) while actual stream is smaller (6144)
        Stage3FakeMediaStoreProvider.addMediaRow(
            id = 9102L,
            displayName = "Screenshot_20260401_smaller.png",
            mimeType = "image/png",
            sizeBytes = 6144L,
            dateAddedSec = 1_710_100_010L,
            generationAdded = 92L,
            isPending = 0,
            createDiskFile = true
        )
        val uriSmaller = "content://media/external/images/media/9102"
        val itemSmaller = BackupItemEntity(
            id = "item-screenshot-smaller",
            sourceUri = uriSmaller,
            displayName = "Screenshot_20260401_smaller.png",
            mimeType = "image/png",
            category = BackupCategory.PHOTO.name,
            sizeBytes = 12288L, // stale larger size
            sha256 = "0000000000000000000000000000000000000000000000000000000000000002",
            status = JobStatus.QUEUED.name,
            totalParts = 1,
            uploadedParts = 0,
            uploadedBytes = 0L,
            botId = 101L,
            targetChatId = chatId,
            createdAt = System.currentTimeMillis(),
            updatedAt = System.currentTimeMillis(),
            backedUpAt = null
        )
        db.backupDao().upsertItem(itemSmaller)

        orchestrator.processPendingQueue(isManualTrigger = false)

        val expectedLargerSha = IntegrityChecker.computeSha256AndSize(context, Uri.parse(uriLarger)).first
        val expectedSmallerSha = IntegrityChecker.computeSha256AndSize(context, Uri.parse(uriSmaller)).first

        val finishedLarger = db.backupDao().getItemById("item-screenshot-larger")
        assertNotNull(finishedLarger)
        assertEquals(JobStatus.COMPLETED.name, finishedLarger?.status)
        assertEquals(8192L, finishedLarger?.sizeBytes)
        assertEquals(8192L, finishedLarger?.uploadedBytes)
        assertEquals(expectedLargerSha, finishedLarger?.sha256)

        val finishedSmaller = db.backupDao().getItemById("item-screenshot-smaller")
        assertNotNull(finishedSmaller)
        assertEquals(JobStatus.COMPLETED.name, finishedSmaller?.status)
        assertEquals(6144L, finishedSmaller?.sizeBytes)
        assertEquals(6144L, finishedSmaller?.uploadedBytes)
        assertEquals(expectedSmallerSha, finishedSmaller?.sha256)
    }

    @Test
    fun `test 6 - queued file deleted while offline immediately stops as FAILED_PERMANENT without looping FileNotFoundException`() = runBlocking {
        Stage3FakeMediaStoreProvider.addMediaRow(
            id = 9201L,
            displayName = "deleted_offline_photo.jpg",
            mimeType = "image/jpeg",
            sizeBytes = 4096L,
            dateAddedSec = 1_710_200_000L,
            generationAdded = 93L,
            isPending = 0,
            createDiskFile = true
        )
        val uriStr = "content://media/external/images/media/9201"
        val item = BackupItemEntity(
            id = "item-deleted-offline",
            sourceUri = uriStr,
            displayName = "deleted_offline_photo.jpg",
            mimeType = "image/jpeg",
            category = BackupCategory.PHOTO.name,
            sizeBytes = 4096L,
            sha256 = "abc123",
            status = JobStatus.QUEUED.name,
            totalParts = 1,
            uploadedParts = 0,
            uploadedBytes = 0L,
            botId = 101L,
            targetChatId = chatId,
            createdAt = System.currentTimeMillis(),
            updatedAt = System.currentTimeMillis(),
            backedUpAt = null
        )
        db.backupDao().upsertItem(item)

        // Simulate user deleting the photo while device was offline before queue executes
        Stage3FakeMediaStoreProvider.removeMediaRow(9201L, deleteDiskFile = true)

        orchestrator.processPendingQueue(isManualTrigger = false)

        val updated = db.backupDao().getItemById("item-deleted-offline")
        assertNotNull(updated)
        assertEquals(JobStatus.FAILED_PERMANENT.name, updated?.status)
        assertTrue(updated?.errorPermanent == true)
        assertTrue(db.backupDao().getPendingItemsForWorker().none { it.id == "item-deleted-offline" })

        // Subsequent queue pass must keep it out of retries
        orchestrator.processPendingQueue(isManualTrigger = false)
        val afterSecondPass = db.backupDao().getItemById("item-deleted-offline")
        assertEquals(JobStatus.FAILED_PERMANENT.name, afterSecondPass?.status)
    }

    @Test
    fun `test 7 - persistent transient sendDocument exception increments retryCount and stops auto-retrying after maxRetryAttempts`() = runBlocking {
        val maxRetries = prefs.getSnapshot().uploadSpeedMode.maxRetryAttempts

        val failingClient = object : TelegramBackupClient() {
            override suspend fun getMe(token: String) = fakeBackupClient.getMe(token)
            override suspend fun getWebhookInfo(token: String) = fakeBackupClient.getWebhookInfo(token)
            override suspend fun getChat(token: String, chatId: Long) = fakeBackupClient.getChat(token, chatId)
            override suspend fun getBotMemberPermissions(token: String, chatId: Long, botUserId: Long) =
                fakeBackupClient.getBotMemberPermissions(token, chatId, botUserId)
            override suspend fun sendDocumentFile(
                token: String,
                chatId: Long,
                file: File,
                uploadFileName: String,
                mimeType: String,
                caption: String,
                onProgressBytes: (Long) -> Unit
            ): TelegramApiResult<TelegramDocumentReceipt> {
                throw java.io.IOException("Simulated transient connection reset")
            }
        }
        val failingOrchestrator = BackupAndRestoreOrchestrator(
            context = context,
            dao = db.backupDao(),
            tokenStore = tokenStore,
            preferences = prefs,
            networkPolicyManager = NetworkPolicyManager(context),
            backupClient = failingClient,
            logger = logger,
            delayProvider = { _ -> }
        )

        Stage3FakeMediaStoreProvider.addMediaRow(
            id = 9301L,
            displayName = "flaky_upload.jpg",
            mimeType = "image/jpeg",
            sizeBytes = 4096L,
            dateAddedSec = 1_710_300_000L,
            generationAdded = 94L,
            isPending = 0,
            createDiskFile = true
        )
        val item = BackupItemEntity(
            id = "item-transient-bounded",
            sourceUri = "content://media/external/images/media/9301",
            displayName = "flaky_upload.jpg",
            mimeType = "image/jpeg",
            category = BackupCategory.PHOTO.name,
            sizeBytes = 4096L,
            sha256 = "",
            status = JobStatus.QUEUED.name,
            totalParts = 1,
            uploadedParts = 0,
            uploadedBytes = 0L,
            botId = 101L,
            targetChatId = chatId,
            createdAt = System.currentTimeMillis(),
            updatedAt = System.currentTimeMillis(),
            backedUpAt = null,
            retryCount = (maxRetries - 2).coerceAtLeast(0)
        )
        db.backupDao().upsertItem(item)

        // Penultimate attempt -> retryCount = maxRetries - 1, status RETRY_WAIT
        failingOrchestrator.executeSingleBackupJob("item-transient-bounded", isManualTrigger = false)
        val afterPass1 = db.backupDao().getItemById("item-transient-bounded")
        assertNotNull(afterPass1)
        assertEquals(maxRetries - 1, afterPass1?.retryCount)
        assertEquals(JobStatus.RETRY_WAIT.name, afterPass1?.status)

        // Final attempt -> retryCount = maxRetries, transitions to FAILED_RETRYABLE
        failingOrchestrator.executeSingleBackupJob("item-transient-bounded", isManualTrigger = false)
        val afterPass2 = db.backupDao().getItemById("item-transient-bounded")
        assertNotNull(afterPass2)
        assertEquals(maxRetries, afterPass2?.retryCount)
        assertEquals(JobStatus.FAILED_RETRYABLE.name, afterPass2?.status)

        // Automatic background queue must NOT keep auto-retrying item once retryCount >= maxRetryAttempts
        failingOrchestrator.processPendingQueue(isManualTrigger = false)
        val afterWorkerPass = db.backupDao().getItemById("item-transient-bounded")
        assertEquals(maxRetries, afterWorkerPass?.retryCount)
        assertEquals(JobStatus.FAILED_RETRYABLE.name, afterWorkerPass?.status)
    }

    @Test
    fun `test 8 - incremental scan with 1200 modified older rows prioritizes newest photo first without truncation and updates lastReconciliationAt`() = runBlocking {
        prefs.saveMediaStoreCheckpoint(
            MediaStoreVolumeCheckpoint(
                volumeName = "external_primary",
                mediaStoreVersion = "v1",
                lastGenerationAdded = 100L,
                lastGenerationModified = 100L,
                lastDateAddedSec = 1_690_000_000L,
                lastDateModifiedSec = 1_690_000_000L,
                lastMaxMediaId = 100L,
                initialBaselineEstablished = true
            )
        )
        prefs.recordReconciliationTime(0L)
        assertEquals(0L, prefs.getSnapshot().lastReconciliationAt)

        for (i in 1..1200) {
            val id = i.toLong()
            Stage3FakeMediaStoreProvider.addMediaRow(
                id = id,
                displayName = "older_modified_$i.jpg",
                mimeType = "image/jpeg",
                sizeBytes = 2048L,
                dateAddedSec = 1_690_000_000L + i,
                generationAdded = 2000L + i,
                isPending = 0,
                createDiskFile = true
            )
        }
        // Brand-new camera capture at the very top
        Stage3FakeMediaStoreProvider.addMediaRow(
            id = 1201L,
            displayName = "IMG_20261121_221139.jpg",
            mimeType = "image/jpeg",
            sizeBytes = 8192L,
            dateAddedSec = 1_720_000_000L,
            generationAdded = 3500L,
            isPending = 0,
            createDiskFile = true
        )

        val result = scanner.scanCoordinator.submitScanAndAwait(
            ScanRequest(
                type = ScanType.MEDIASTORE_FAST,
                source = ScanTriggerSource.WORK_MANAGER,
                priority = ScanPriority.NEW_FILE_EVENT,
                changedUris = setOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI.toString())
            )
        )
        assertEquals("SUCCESS", result.status)

        val newestQueued = db.backupDao().findAnyByUri("content://media/external/images/media/1201")
        assertNotNull("Newest photo must be detected immediately rather than truncated behind 1200 older modified rows", newestQueued)
        assertTrue(
            "Fast incremental scan must update lastReconciliationAt so background wakeup does not treat state as permanently stale",
            prefs.getSnapshot().lastReconciliationAt > 0L
        )
    }

    @Test
    fun `test 9 - routine OS freezer and idle exit reasons are excluded from genuine kill classification`() {
        val now = System.currentTimeMillis()
        val freezerExit = SystemDiagnosticTracker.ProcessExitDiagnosticRecord(
            pid = 101,
            processName = "com.example",
            reasonCode = 14,
            reasonName = "REASON_FREEZER",
            subReason = "NONE",
            status = 0,
            importance = 400,
            pssKb = 10_000,
            rssKb = 20_000,
            timestampMillis = now,
            description = "frozen while idle"
        )
        val otherExit = freezerExit.copy(pid = 102, reasonCode = 13, reasonName = "REASON_OTHER", description = "cached reclaim")
        val lowMemKill = freezerExit.copy(pid = 103, reasonCode = 3, reasonName = "REASON_LOW_MEMORY", description = "oom kill")
        val userStopKill = freezerExit.copy(pid = 104, reasonCode = 11, reasonName = "REASON_USER_STOPPED", description = "force stop")

        assertFalse(SystemDiagnosticTracker.isGenuineKillExitRecord(freezerExit))
        assertFalse(SystemDiagnosticTracker.isGenuineKillExitRecord(otherExit))
        assertTrue(SystemDiagnosticTracker.isGenuineKillExitRecord(lowMemKill))
        assertTrue(SystemDiagnosticTracker.isGenuineKillExitRecord(userStopKill))
    }

    @Test
    fun `test 10 - empty CONTENT_URI_TRIGGER schedules single delayed recheck for Android 11+ hidden IS_PENDING writes`() = runBlocking {
        val wm = WorkManager.getInstance(context)
        val result = BackupSyncWorker.executeMediaEventWorkerPass(
            context = context,
            workId = "empty-hidden-pending-trigger",
            runAttemptCount = 0,
            triggeredUris = listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI),
            triggerSource = "CONTENT_URI_TRIGGER",
            isContentUriTriggerWork = true,
            runUploadsInline = true
        )
        assertEquals(ListenableWorker.Result.success(), result)

        val immediateFollowUps = wm.getWorkInfosForUniqueWork(BackupSyncWorker.WORK_MEDIA_IMMEDIATE_SCAN)
            .get(5, TimeUnit.SECONDS)
        assertEquals(1, immediateFollowUps.size)
        assertEquals(WorkInfo.State.ENQUEUED, immediateFollowUps.first().state)
        assertTrue(BackupSyncWorker.TAG_IS_PENDING_FOLLOWUP_DELAYED in immediateFollowUps.first().tags)
    }
}
