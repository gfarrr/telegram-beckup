package com.example

import android.app.Application
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.example.backup.BackupAndRestoreOrchestrator
import com.example.backup.DeleteCollectionMode
import com.example.backup.MediaDetectionAndScanner
import com.example.backup.ProgressiveMediaPartSlot
import com.example.backup.ProgressiveMediaSession
import com.example.backup.ScanPriority
import com.example.backup.ScanRequest
import com.example.backup.ScanTriggerSource
import com.example.backup.ScanType
import com.example.data.db.BackupCategory
import com.example.data.db.BackupDatabase
import com.example.data.db.BackupItemEntity
import com.example.data.db.BackupPartEntity
import com.example.data.db.JobStatus
import com.example.data.prefs.AppPreferencesRepository
import com.example.data.prefs.BackupSettingsState
import com.example.data.prefs.NetworkPolicyMode
import com.example.data.prefs.UploadSpeedMode
import com.example.logging.ActivityLogger
import com.example.network.NetworkPolicyManager
import com.example.network.PairingStepResult
import com.example.network.TelegramBackupClient
import com.example.network.TelegramPairingManager
import com.example.security.SecureTokenStore
import com.example.ui.CollectionTab
import com.example.ui.InAppMediaPreviewState
import com.example.ui.MainBackupViewModel
import com.example.ui.SortOption
import com.example.ui.screens.BatchDeleteCollectionItemsDialog
import com.example.ui.screens.CollectionScreen
import com.example.ui.screens.DeleteCollectionItemDialog
import com.example.ui.screens.InAppVideoPlayerWithControls
import com.example.ui.theme.TelegramAutoBackupTheme
import com.example.worker.BackupForegroundService
import com.example.worker.BackupSyncWorker
import com.example.worker.SystemDiagnosticTracker
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Stage8AnrAndMultiSelectTest {

    @get:Rule
    val composeTestRule = createComposeRule()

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
    private val managedViewModelStores = mutableListOf<androidx.lifecycle.ViewModelStore>()

    private fun createManagedViewModel(): MainBackupViewModel {
        val store = androidx.lifecycle.ViewModelStore()
        managedViewModelStores.add(store)
        return androidx.lifecycle.ViewModelProvider(
            store,
            object : androidx.lifecycle.ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
                    return MainBackupViewModel(context as Application) as T
                }
            }
        )[MainBackupViewModel::class.java]
    }

    private val validToken = "123456789:AAH_stage8_regression_token_1234567"
    private val chatId = 987654321L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("collection_sync_cache", Context.MODE_PRIVATE).edit().clear().commit()
        BackupSyncWorker.getWorkManagerSafe(context)
        BackupSyncWorker.resetSchedulerStateForTesting(context)
        BackupForegroundService.clearRecordedNotifications()
        SystemDiagnosticTracker.clearAll()

        tempRootDir = File(context.cacheDir, "stage8_test_${System.nanoTime()}").apply { mkdirs() }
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
            prefs.setCategoryEnabled(photos = true, videos = true, documents = true)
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
        managedViewModelStores.forEach { store ->
            runCatching { store.clear() }
        }
        managedViewModelStores.clear()
        runBlocking { delay(60L) }
        scanner.stopContinuousBackgroundWatch()
        BackupSyncWorker.resetSchedulerStateForTesting(context)
        ServiceLocator.clearTestOverrides()
        BackupForegroundService.clearRecordedNotifications()
        context.getSharedPreferences("collection_sync_cache", Context.MODE_PRIVATE).edit().clear().commit()
        db.close()
        tokenStore.clearBackupBotConfig()
        tokenStore.clearLoggingBotConfig()
        tempRootDir.deleteRecursively()
    }

    // =========================================================================
    // 1. ANR FIXES & PERFORMANCE ISOLATION
    // =========================================================================

    @Test
    fun `anr 1 - workerInternalDataStore updates do NOT trigger spurious settingsFlow emissions`() = runBlocking {
        val emissions = mutableListOf<BackupSettingsState>()
        val collectJob = launch {
            prefs.settingsFlow.collect { emissions.add(it) }
        }
        delay(80L)
        val baselineCount = emissions.size
        assertTrue(baselineCount >= 1)

        // Internal worker state mutations must go to workerInternalDataStore without waking UI collectors
        prefs.setPersistedDirtyMediaEvent(true)
        prefs.updatePersistedPendingMediaUris(setOf("content://media/external/images/media/9911"))
        prefs.saveMediaStoreCheckpoint(
            com.example.data.prefs.MediaStoreVolumeCheckpoint(
                volumeName = "external_primary",
                mediaStoreVersion = "v1",
                lastGenerationAdded = 42L,
                lastGenerationModified = 42L,
                lastDateAddedSec = 1_700_000_000L,
                lastDateModifiedSec = 1_700_000_000L,
                lastMaxMediaId = 9911L,
                initialBaselineEstablished = true
            )
        )
        delay(120L)

        assertEquals(baselineCount, emissions.size)
        collectJob.cancel()
    }

    @Test
    fun `anr 2 - MediaObserver runs on background thread and coalesces rapid media change bursts`() = runBlocking {
        Stage3FakeMediaStoreProvider.addMediaRow(
            id = 8101L,
            displayName = "screenshot_in_app.png",
            mimeType = "image/png",
            sizeBytes = 2048L,
            dateAddedSec = 1_700_000_100L,
            generationAdded = 10L,
            isPending = 0,
            createDiskFile = true
        )

        val beforeTick = scanner.deviceMediaChangeTick.value
        val observerLooper = scanner.getObserverLooperForTesting()
        org.junit.Assert.assertNotEquals(
            "MediaObserver must run on a background HandlerThread, not the Main Looper",
            android.os.Looper.getMainLooper(),
            observerLooper
        )

        repeat(10) { idx ->
            scanner.notifyMediaStoreChanged(Uri.parse("content://media/external/images/media/${8101 + idx}"))
        }

        val deadline = System.currentTimeMillis() + 3_000L
        while (scanner.deviceMediaChangeTick.value <= beforeTick && System.currentTimeMillis() < deadline) {
            org.robolectric.Shadows.shadowOf(observerLooper).idleFor(50, TimeUnit.MILLISECONDS)
            delay(25L)
        }
        assertTrue("Expected deviceMediaChangeTick to advance via background HandlerThread", scanner.deviceMediaChangeTick.value > beforeTick)
    }

    @Test
    fun `anr 3 - ViewModel onAppResumedFromBackground immediately marks deleted local photos as Cloud Only`() = runBlocking {
        val photoId = 8201L
        Stage3FakeMediaStoreProvider.addMediaRow(
            id = photoId,
            displayName = "deleted_externally.jpg",
            mimeType = "image/jpeg",
            sizeBytes = 4096L,
            dateAddedSec = 1_700_000_200L,
            generationAdded = 20L,
            isPending = 0,
            createDiskFile = true
        )

        val sourceUri = "content://media/external/images/media/$photoId"
        val item = BackupItemEntity(
            id = "item_deleted_externally",
            sourceUri = sourceUri,
            displayName = "deleted_externally.jpg",
            mimeType = "image/jpeg",
            category = BackupCategory.PHOTO.name,
            sizeBytes = 4096L,
            sha256 = "sha_8201",
            status = JobStatus.COMPLETED.name,
            totalParts = 1,
            uploadedParts = 1,
            uploadedBytes = 4096L,
            botId = 101L,
            targetChatId = chatId,
            createdAt = 1_700_000_200_000L,
            updatedAt = 1_700_000_200_000L,
            backedUpAt = 1_700_000_205_000L
        )
        db.backupDao().upsertItem(item)

        val vm = createManagedViewModel()
        delay(200L)
        vm.onAppResumedFromBackground()
        delay(250L)
        assertFalse(item.id in vm.missingLocalItemIds.value)

        // User exits app, deletes the photo externally, then returns to app
        Stage3FakeMediaStoreProvider.removeMediaRow(photoId, deleteDiskFile = true)
        vm.onAppResumedFromBackground()

        val deadline = System.currentTimeMillis() + 3_000L
        while (item.id !in vm.missingLocalItemIds.value && System.currentTimeMillis() < deadline) {
            delay(40L)
        }
        assertTrue("Deleted photo should be flagged as missing locally (Cloud Only)", item.id in vm.missingLocalItemIds.value)
    }

    // =========================================================================
    // 2. MULTI-SELECT BATCH DELETION (ORCHESTRATOR + COMPOSE UI)
    // =========================================================================

    @Test
    fun `batch delete DELETE_FROM_COLLECTION_AND_DEVICE removes DB rows, local files, and marks hidden URIs`() = runBlocking {
        val localFile1 = File(tempRootDir, "batch_photo.jpg").apply { writeBytes(ByteArray(512) { 1 }) }
        val localFile2 = File(tempRootDir, "batch_song.mp3").apply { writeBytes(ByteArray(1024) { 2 }) }
        val item1 = createSampleItem("b1", Uri.fromFile(localFile1).toString(), "batch_photo.jpg", "image/jpeg", BackupCategory.PHOTO.name, JobStatus.COMPLETED, 512L)
        val item2 = createSampleItem("b2", Uri.fromFile(localFile2).toString(), "batch_song.mp3", "audio/mpeg", BackupCategory.MUSIC.name, JobStatus.QUEUED, 1024L)
        val untouched = createSampleItem("b3", "file://${File(tempRootDir, "keep.pdf").apply { writeText("keep") }.absolutePath}", "keep.pdf", "application/pdf", BackupCategory.FILE.name, JobStatus.COMPLETED, 4L)

        db.backupDao().upsertItemsBatch(listOf(item1, item2, untouched))
        db.backupDao().insertPartsBatch(
            listOf(
                BackupPartEntity(item1.id, 1, 1, 512L, "sha_b1", "tg_1", "u_1", 2001L, 101L, chatId, 1000L)
            )
        )

        val result = orchestrator.deleteMultipleCollectionItems(
            targets = listOf(item1, item2),
            mode = DeleteCollectionMode.DELETE_FROM_COLLECTION_AND_DEVICE
        ).getOrThrow()

        assertEquals(2, result.processedCount)
        assertEquals(2, result.deletedFromCollectionCount)
        assertFalse(localFile1.exists())
        assertFalse(localFile2.exists())
        assertTrue(db.backupDao().getItemById(item1.id) == null)
        assertTrue(db.backupDao().getItemById(item2.id) == null)
        assertTrue(db.backupDao().getItemById(untouched.id) != null)
        val hiddenUris = prefs.getSnapshot().deletedHiddenUris
        assertTrue(item1.sourceUri in hiddenUris)
        assertTrue(item2.sourceUri in hiddenUris)
    }

    @Test
    fun `batch delete DELETE_LOCAL_ONLY_KEEP_COVER removes local files for backed up items only and preserves covers`() = runBlocking {
        val localBackedUp = File(tempRootDir, "vid_backed_up.mp4").apply { writeBytes(ByteArray(2048) { 3 }) }
        val localNotBackedUp = File(tempRootDir, "doc_queued.pdf").apply { writeBytes(ByteArray(256) { 4 }) }
        val backedUpItem = createSampleItem("loc1", Uri.fromFile(localBackedUp).toString(), "vid_backed_up.mp4", "video/mp4", BackupCategory.VIDEO.name, JobStatus.COMPLETED, 2048L)
        val queuedItem = createSampleItem("loc2", Uri.fromFile(localNotBackedUp).toString(), "doc_queued.pdf", "application/pdf", BackupCategory.FILE.name, JobStatus.QUEUED, 256L)

        val coverFile = File(File(context.filesDir, "collection_covers").apply { mkdirs() }, "cover_id_${backedUpItem.id}.jpg").apply {
            writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()))
        }
        db.backupDao().upsertItemsBatch(listOf(backedUpItem, queuedItem))

        val result = orchestrator.deleteMultipleCollectionItems(
            targets = listOf(backedUpItem, queuedItem),
            mode = DeleteCollectionMode.DELETE_LOCAL_ONLY_KEEP_COVER
        ).getOrThrow()

        assertEquals(1, result.localOnlyDeletedCount)
        assertEquals(1, result.skippedCount)
        assertFalse(localBackedUp.exists())
        assertTrue(localNotBackedUp.exists())
        assertTrue(coverFile.exists())

        val updatedBackedUp = db.backupDao().getItemById(backedUpItem.id)!!
        assertEquals("deleted_local://${backedUpItem.id}", updatedBackedUp.sourceUri)
        assertTrue(backedUpItem.sourceUri in prefs.getSnapshot().deletedLocalOnlyUris)
    }

    @Test
    fun `CollectionScreen multi-select bar supports Select All and triggers BatchDeleteCollectionItemsDialog`() {
        val items = listOf(
            createSampleItem("ui_1", "file:///tmp/photo_1.jpg", "photo_1.jpg", "image/jpeg", BackupCategory.PHOTO.name, JobStatus.COMPLETED, 100L),
            createSampleItem("ui_2", "file:///tmp/video_2.mp4", "video_2.mp4", "video/mp4", BackupCategory.VIDEO.name, JobStatus.COMPLETED, 200L),
            createSampleItem("ui_3", "file:///tmp/music_3.mp3", "music_3.mp3", "audio/mpeg", BackupCategory.MUSIC.name, JobStatus.QUEUED, 300L)
        )
        var confirmedMode: DeleteCollectionMode? = null
        var confirmedCount = 0

        composeTestRule.setContent {
            var selectedTab by remember { mutableStateOf(CollectionTab.ALL) }
            var multiSelectMode by remember { mutableStateOf(true) }
            var selectedIds by remember { mutableStateOf(setOf("ui_1")) }
            var dialogItems by remember { mutableStateOf<List<BackupItemEntity>>(emptyList()) }

            TelegramAutoBackupTheme {
                CollectionScreen(
                    items = items,
                    selectedTab = selectedTab,
                    searchQuery = "",
                    sortOption = SortOption.NEWEST,
                    onSelectTab = { selectedTab = it },
                    onSearchQueryChange = {},
                    onSortOptionChange = {},
                    onItemClick = {},
                    onRestoreClick = {},
                    onPickFilesToBackup = {},
                    isMultiSelectMode = multiSelectMode,
                    selectedItemIds = selectedIds,
                    onEnterMultiSelect = {
                        multiSelectMode = true
                        selectedIds = selectedIds + it.id
                    },
                    onToggleItemSelection = { item ->
                        selectedIds = if (item.id in selectedIds) selectedIds - item.id else selectedIds + item.id
                    },
                    onSelectAllClick = { visible ->
                        val visibleIds = visible.mapTo(LinkedHashSet()) { it.id }
                        selectedIds = if (visibleIds.all { it in selectedIds }) selectedIds - visibleIds else selectedIds + visibleIds
                    },
                    onExitMultiSelect = {
                        multiSelectMode = false
                        selectedIds = emptySet()
                    },
                    onBatchDeleteClick = {
                        dialogItems = items.filter { it.id in selectedIds }
                    }
                )

                if (dialogItems.isNotEmpty()) {
                    BatchDeleteCollectionItemsDialog(
                        items = dialogItems,
                        onConfirmDelete = { mode ->
                            confirmedMode = mode
                            confirmedCount = dialogItems.size
                            dialogItems = emptyList()
                            multiSelectMode = false
                        },
                        onDismiss = { dialogItems = emptyList() }
                    )
                }
            }
        }

        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("collection_selection_action_bar").assertIsDisplayed()
        composeTestRule.onNodeWithTag("text_selected_count").assertTextContains("1 dipilih")

        // Tap "Pilih Semua"
        composeTestRule.onNodeWithTag("btn_select_all_collection").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("text_selected_count").assertTextContains("3 dipilih")

        // Open batch delete confirmation dialog
        composeTestRule.onNodeWithTag("btn_batch_delete_collection").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("batch_delete_collection_dialog").assertIsDisplayed()
        composeTestRule.onNodeWithTag("btn_confirm_batch_delete_local_keep_cover").assertIsDisplayed()
        composeTestRule.onNodeWithTag("btn_confirm_batch_delete_everywhere").performClick()
        composeTestRule.waitForIdle()

        assertEquals(DeleteCollectionMode.DELETE_FROM_COLLECTION_AND_DEVICE, confirmedMode)
        assertEquals(3, confirmedCount)
    }

    // =========================================================================
    // 3. LONG-RUNNING BACKGROUND AUTO-BACKUP RELIABILITY
    // =========================================================================

    @Test
    fun `bg 1 - immediate media scan pass does NOT chain duplicate BLOCKED work onto armed WORK_MEDIA_EVENT`() = runBlocking {
        val wm = WorkManager.getInstance(context)
        BackupSyncWorker.scheduleMediaContentTriggerWork(
            context = context,
            autoBackupEnabled = true,
            policyMode = NetworkPolicyMode.WIFI_AND_CELLULAR,
            triggerSource = "ArmTriggerFirst"
        )
        val beforeInfos = wm.getWorkInfosForUniqueWork(BackupSyncWorker.WORK_MEDIA_EVENT).get(5, TimeUnit.SECONDS)
        assertEquals(1, beforeInfos.size)
        assertEquals(WorkInfo.State.ENQUEUED, beforeInfos.first().state)
        val armedId = beforeInfos.first().id

        // Execute immediate scan (isContentUriTriggerWork = false) — must NOT replace or append onto WORK_MEDIA_EVENT
        val res = BackupSyncWorker.executeMediaEventWorkerPass(
            context = context,
            workId = "immediate-scan-1",
            runAttemptCount = 0,
            triggeredUris = emptyList(),
            triggerSource = "IS_PENDING_FOLLOWUP",
            pendingWriteAttempt = 0,
            isContentUriTriggerWork = false
        )
        assertEquals(ListenableWorker.Result.success(), res)

        val afterInfos = wm.getWorkInfosForUniqueWork(BackupSyncWorker.WORK_MEDIA_EVENT).get(5, TimeUnit.SECONDS)
        assertEquals(1, afterInfos.size)
        assertEquals(armedId, afterInfos.first().id)
        assertEquals(WorkInfo.State.ENQUEUED, afterInfos.first().state)
    }

    @Test
    fun `bg 2 - pending-write follow-up scheduling preserves waiting ENQUEUED work instead of self-cancelling`() = runBlocking {
        val wm = WorkManager.getInstance(context)
        BackupSyncWorker.schedulePendingWriteFollowUpWork(
            context = context,
            attempt = 0,
            triggerSource = "IS_PENDING_FOLLOWUP"
        )
        val afterFirstSchedule = wm.getWorkInfosForUniqueWork(BackupSyncWorker.WORK_MEDIA_IMMEDIATE_SCAN).get(5, TimeUnit.SECONDS)
        assertEquals(1, afterFirstSchedule.size)
        assertEquals(WorkInfo.State.ENQUEUED, afterFirstSchedule.first().state)
        val firstId = afterFirstSchedule.first().id

        // Attempt 1 with an already ENQUEUED follow-up should NOT clobber or cancel the waiting follow-up
        BackupSyncWorker.schedulePendingWriteFollowUpWork(
            context = context,
            attempt = 1,
            triggerSource = "IS_PENDING_FOLLOWUP"
        )
        val afterSecondSchedule = wm.getWorkInfosForUniqueWork(BackupSyncWorker.WORK_MEDIA_IMMEDIATE_SCAN).get(5, TimeUnit.SECONDS)
        assertEquals(1, afterSecondSchedule.size)
        assertEquals(firstId, afterSecondSchedule.first().id)
        assertEquals(WorkInfo.State.ENQUEUED, afterSecondSchedule.first().state)
    }

    @Test
    fun `bg 3 - permanent trigger failure recovers instead of killing WORK_MEDIA_EVENT chain`() = runBlocking {
        val wm = WorkManager.getInstance(context)
        BackupSyncWorker.scheduleMediaContentTriggerWork(
            context = context,
            autoBackupEnabled = true,
            policyMode = NetworkPolicyMode.WIFI_AND_CELLULAR,
            triggerSource = "InitialArm"
        )

        BackupSyncWorker.simulatedWorkerFailureProvider = { uniqueWorkName, _ ->
            if (uniqueWorkName == BackupSyncWorker.WORK_MEDIA_EVENT) {
                IllegalStateException("Simulated exhausted trigger failure")
            } else null
        }

        val passResult = BackupSyncWorker.executeMediaEventWorkerPass(
            context = context,
            workId = "trigger-exhausted",
            runAttemptCount = BackupSyncWorker.MAX_TRANSIENT_RETRY_ATTEMPTS,
            triggeredUris = listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI),
            triggerSource = "CONTENT_URI_TRIGGER",
            isContentUriTriggerWork = true
        )

        // Must recover cleanly (Result.success + RECOVERED log) and re-arm WORK_MEDIA_EVENT as ENQUEUED
        assertEquals(ListenableWorker.Result.success(), passResult)
        assertFalse(SystemDiagnosticTracker.schedulingFailed)

        val rearmedInfos = wm.getWorkInfosForUniqueWork(BackupSyncWorker.WORK_MEDIA_EVENT).get(5, TimeUnit.SECONDS)
        assertEquals(1, rearmedInfos.size)
        assertEquals(WorkInfo.State.ENQUEUED, rearmedInfos.first().state)
    }

    @Test
    fun `bg 4 - PeriodicReconciliationWorker self-heals a cancelled WORK_MEDIA_EVENT trigger`() = runBlocking {
        val wm = WorkManager.getInstance(context)
        wm.cancelUniqueWork(BackupSyncWorker.WORK_MEDIA_EVENT).result.get(5, TimeUnit.SECONDS)

        val res = BackupSyncWorker.executePeriodicReconciliationWorkerPass(
            context = context,
            workId = "periodic-self-heal-1",
            runAttemptCount = 0,
            triggerSource = "PERIODIC_30M"
        )
        assertEquals(ListenableWorker.Result.success(), res)

        val infos = wm.getWorkInfosForUniqueWork(BackupSyncWorker.WORK_MEDIA_EVENT).get(5, TimeUnit.SECONDS)
        assertEquals(1, infos.size)
        assertEquals(WorkInfo.State.ENQUEUED, infos.first().state)
    }

    @Test
    fun `bg 5 - executePendingRecoveryWorkerPass schedules delayed WORK_PENDING_RECOVERY when RETRY_WAIT remains`() = runBlocking {
        val retryItem = createSampleItem(
            id = "retry_wait_bg",
            sourceUri = "file://${File(tempRootDir, "missing_retry.jpg").absolutePath}",
            displayName = "missing_retry.jpg",
            mimeType = "image/jpeg",
            category = BackupCategory.PHOTO.name,
            status = JobStatus.RETRY_WAIT,
            sizeBytes = 512L
        ).copy(
            retryCount = 1,
            nextRetryAt = System.currentTimeMillis() + 15_000L
        )
        db.backupDao().upsertItem(retryItem)

        val res = BackupSyncWorker.executePendingRecoveryWorkerPass(
            context = context,
            workId = "pending-recovery-retry-wait",
            runAttemptCount = 0,
            triggerSource = "PENDING_RECOVERY_QUEUE"
        )
        assertEquals(ListenableWorker.Result.success(), res)

        val wm = WorkManager.getInstance(context)
        val scheduled = wm.getWorkInfosForUniqueWork(BackupSyncWorker.WORK_PENDING_RECOVERY).get(5, TimeUnit.SECONDS)
        assertEquals(1, scheduled.size)
        assertEquals(WorkInfo.State.ENQUEUED, scheduled.first().state)
    }

    @Test
    fun `bg 6 - background triggerQueueProcessing delegates to WorkManager without failing FGS start`() = runBlocking {
        // Simulate background / app-closed process importance (IMPORTANCE_CACHED)
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val cachedProc = android.app.ActivityManager.RunningAppProcessInfo(
            context.packageName,
            android.os.Process.myPid(),
            emptyArray()
        ).apply {
            importance = android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED
        }
        org.robolectric.Shadows.shadowOf(am).setProcesses(listOf(cachedProc))
        assertFalse(BackupForegroundService.isAppProcessInForeground(context))

        val queuedFile = File(tempRootDir, "bg_queued_photo.jpg").apply { writeBytes(ByteArray(1024) { 9 }) }
        db.backupDao().upsertItem(
            createSampleItem(
                id = "bg_q1",
                sourceUri = Uri.fromFile(queuedFile).toString(),
                displayName = "bg_queued_photo.jpg",
                mimeType = "image/jpeg",
                category = BackupCategory.PHOTO.name,
                status = JobStatus.QUEUED,
                sizeBytes = 1024L
            )
        )

        orchestrator.triggerQueueProcessing(isManualTrigger = false)
        val wm = WorkManager.getInstance(context)
        val deadline = System.currentTimeMillis() + 3_000L
        var infos = emptyList<WorkInfo>()
        val validWorkStates = setOf(
            WorkInfo.State.ENQUEUED,
            WorkInfo.State.RUNNING,
            WorkInfo.State.SUCCEEDED
        )
        while (System.currentTimeMillis() < deadline) {
            infos = wm.getWorkInfosForUniqueWork(BackupSyncWorker.WORK_PENDING_RECOVERY).get(5, TimeUnit.SECONDS)
            if (infos.any { it.state in validWorkStates }) break
            delay(40L)
        }

        // In background state, must NOT burn FGS quota or record SERVICE_START_FAILED
        assertEquals(0, SystemDiagnosticTracker.serviceStartFailedCount.get())
        assertFalse(SystemDiagnosticTracker.schedulingFailed)
        assertEquals(1, infos.size)
        assertTrue(
            "Expected WORK_PENDING_RECOVERY to be scheduled or running immediately, was ${infos.first().state}",
            infos.first().state in validWorkStates
        )
    }

    @Test
    fun `bg 7 - incremental scanner checkpoint never blindly advances past uncommitted MediaStore generations`() = runBlocking {
        Stage3FakeMediaStoreProvider.addMediaRow(
            id = 6001L,
            displayName = "baseline_6001.jpg",
            mimeType = "image/jpeg",
            sizeBytes = 4096L,
            dateAddedSec = 1_700_000_000L,
            generationAdded = 100L,
            isPending = 0,
            createDiskFile = true
        )
        scanner.customMediaStoreGenerationProvider = { 100L }

        val firstScan = scanner.scanCoordinator.submitScanAndAwait(
            ScanRequest(
                type = ScanType.FULL_RECONCILIATION,
                source = ScanTriggerSource.MANUAL,
                priority = ScanPriority.MANUAL_SCAN
            )
        )
        assertEquals("SUCCESS", firstScan.status)
        val afterFirst = prefs.getMediaStoreCheckpoint("external_primary")
        assertEquals(100L, afterFirst.lastGenerationAdded)

        // Another app increments OS MediaStore volume generation to 150 while writing a hidden IS_PENDING=1 file
        scanner.customMediaStoreGenerationProvider = { 150L }
        val secondScan = scanner.scanCoordinator.submitScanAndAwait(
            ScanRequest(
                type = ScanType.MEDIASTORE_FAST,
                source = ScanTriggerSource.CONTENT_OBSERVER,
                priority = ScanPriority.NEW_FILE_EVENT,
                changedUris = setOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI.toString())
            )
        )
        assertEquals("SUCCESS", secondScan.status)
        val afterHiddenPending = prefs.getMediaStoreCheckpoint("external_primary")
        // Checkpoint MUST remain at 100L rather than blindly jumping to 150L
        assertEquals(100L, afterHiddenPending.lastGenerationAdded)

        // When the hidden file finishes committing at generation 125 (< 150), fast scan MUST still discover it
        Stage3FakeMediaStoreProvider.addMediaRow(
            id = 6002L,
            displayName = "late_commit_6002.jpg",
            mimeType = "image/jpeg",
            sizeBytes = 8192L,
            dateAddedSec = 1_700_000_050L,
            generationAdded = 125L,
            isPending = 0,
            createDiskFile = true
        )
        val thirdScan = scanner.scanCoordinator.submitScanAndAwait(
            ScanRequest(
                type = ScanType.MEDIASTORE_FAST,
                source = ScanTriggerSource.CONTENT_OBSERVER,
                priority = ScanPriority.NEW_FILE_EVENT,
                changedUris = setOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI.toString())
            )
        )
        assertEquals(1, thirdScan.enqueuedCount)
        assertEquals(125L, prefs.getMediaStoreCheckpoint("external_primary").lastGenerationAdded)
    }

    @Test
    fun `bg 8 - CancellationException during WORK_MEDIA_EVENT still re-arms WORK_MEDIA_EVENT and queues fallback scan`() = runBlocking {
        val wm = WorkManager.getInstance(context)
        BackupSyncWorker.scheduleMediaContentTriggerWork(
            context = context,
            autoBackupEnabled = true,
            policyMode = NetworkPolicyMode.WIFI_AND_CELLULAR,
            triggerSource = "InitialArm"
        )
        val initialWorkId = wm.getWorkInfosForUniqueWork(BackupSyncWorker.WORK_MEDIA_EVENT)
            .get(5, TimeUnit.SECONDS).first().id.toString()

        BackupSyncWorker.simulatedWorkerFailureProvider = { uniqueWorkName, _ ->
            if (uniqueWorkName == BackupSyncWorker.WORK_MEDIA_EVENT) {
                kotlinx.coroutines.CancellationException("Simulated OS Doze cancellation")
            } else null
        }

        val res = BackupSyncWorker.executeMediaEventWorkerPass(
            context = context,
            workId = initialWorkId,
            runAttemptCount = 0,
            triggeredUris = listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI),
            triggerSource = "CONTENT_URI_TRIGGER",
            isContentUriTriggerWork = true,
            runUploadsInline = false
        )
        assertEquals(ListenableWorker.Result.success(), res)

        val rearmedInfos = wm.getWorkInfosForUniqueWork(BackupSyncWorker.WORK_MEDIA_EVENT).get(5, TimeUnit.SECONDS)
        assertEquals(1, rearmedInfos.size)
        assertEquals(WorkInfo.State.ENQUEUED, rearmedInfos.first().state)
        assertTrue(
            "Interrupted trigger scan must also fall back to WORK_MEDIA_IMMEDIATE_SCAN",
            wm.getWorkInfosForUniqueWork(BackupSyncWorker.WORK_MEDIA_IMMEDIATE_SCAN)
                .get(5, TimeUnit.SECONDS)
                .any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING }
        )
    }

    @Test
    fun `bg 9 - PeriodicReconciliationWorker self-heals stranded QUEUED items when WORK_PENDING_RECOVERY previously failed or went missing`() = runBlocking {
        val wm = WorkManager.getInstance(context)
        val strandedFile = File(tempRootDir, "stranded_photo.jpg").apply { writeBytes(ByteArray(1024) { 7 }) }
        db.backupDao().upsertItem(
            createSampleItem(
                id = "stranded_q1",
                sourceUri = Uri.fromFile(strandedFile).toString(),
                displayName = "stranded_photo.jpg",
                mimeType = "image/jpeg",
                category = BackupCategory.PHOTO.name,
                status = JobStatus.QUEUED,
                sizeBytes = 1024L
            )
        )
        wm.cancelUniqueWork(BackupSyncWorker.WORK_PENDING_RECOVERY).result.get(5, TimeUnit.SECONDS)
        wm.cancelUniqueWork(BackupSyncWorker.WORK_MEDIA_EVENT).result.get(5, TimeUnit.SECONDS)

        val res = BackupSyncWorker.executePeriodicReconciliationWorkerPass(
            context = context,
            workId = "periodic-self-heal-queue",
            runAttemptCount = 0,
            triggerSource = "PERIODIC_30M",
            runUploadsInline = false
        )
        assertEquals(ListenableWorker.Result.success(), res)

        val recoveryInfos = wm.getWorkInfosForUniqueWork(BackupSyncWorker.WORK_PENDING_RECOVERY).get(5, TimeUnit.SECONDS)
        assertEquals(1, recoveryInfos.size)
        assertTrue(
            "Expected expedited WORK_PENDING_RECOVERY to be scheduled or running immediately, was ${recoveryInfos.first().state}",
            recoveryInfos.first().state in setOf(
                WorkInfo.State.ENQUEUED,
                WorkInfo.State.RUNNING,
                WorkInfo.State.SUCCEEDED
            )
        )

        val mediaTriggerInfos = wm.getWorkInfosForUniqueWork(BackupSyncWorker.WORK_MEDIA_EVENT).get(5, TimeUnit.SECONDS)
        assertEquals(1, mediaTriggerInfos.size)
        assertEquals(WorkInfo.State.ENQUEUED, mediaTriggerInfos.first().state)
    }

    @Test
    fun `bg 10 - BackupSyncWorker schedules delayed cooldown recovery instead of stranding QUEUED items after transient retries exhaust`() = runBlocking {
        val queuedFile = File(tempRootDir, "exhausted_queued.jpg").apply { writeBytes(ByteArray(1024) { 5 }) }
        db.backupDao().upsertItem(
            createSampleItem(
                id = "exhausted_q1",
                sourceUri = Uri.fromFile(queuedFile).toString(),
                displayName = "exhausted_queued.jpg",
                mimeType = "image/jpeg",
                category = BackupCategory.PHOTO.name,
                status = JobStatus.QUEUED,
                sizeBytes = 1024L
            )
        )

        BackupSyncWorker.simulatedWorkerFailureProvider = { uniqueWorkName, _ ->
            if (uniqueWorkName == BackupSyncWorker.WORK_PENDING_RECOVERY) {
                java.io.IOException("Simulated transient network drop after max retries")
            } else null
        }

        val res = BackupSyncWorker.executePendingRecoveryWorkerPass(
            context = context,
            workId = "sync-exhausted-test",
            runAttemptCount = BackupSyncWorker.MAX_TRANSIENT_RETRY_ATTEMPTS,
            triggerSource = "PENDING_RECOVERY_QUEUE"
        )
        assertEquals(ListenableWorker.Result.success(), res)

        val wm = WorkManager.getInstance(context)
        val scheduled = wm.getWorkInfosForUniqueWork(BackupSyncWorker.WORK_PENDING_RECOVERY).get(5, TimeUnit.SECONDS)
        assertEquals(1, scheduled.size)
        assertEquals(WorkInfo.State.ENQUEUED, scheduled.first().state)
    }

    @Test
    fun `bg 11 - secondary MicroSD volume keeps independent checkpoint below primary high watermark`() = runBlocking {
        scanner.customSecondaryVolumeNamesProvider = { listOf("sdcard_9016") }
        scanner.customMediaStoreGenerationProvider = { 0L }

        // Primary volume already at high ID 9000 & high generation 9000
        Stage3FakeMediaStoreProvider.addMediaRow(
            id = 9000L,
            displayName = "primary_9000.jpg",
            mimeType = "image/jpeg",
            sizeBytes = 4096L,
            dateAddedSec = 1_710_000_000L,
            generationAdded = 9000L,
            isPending = 0,
            createDiskFile = true,
            volumeName = "external"
        )

        val scan1 = scanner.scanCoordinator.submitScanAndAwait(
            ScanRequest(
                type = ScanType.FULL_RECONCILIATION,
                source = ScanTriggerSource.MANUAL,
                priority = ScanPriority.MANUAL_SCAN
            )
        )
        assertEquals("SUCCESS", scan1.status)
        assertEquals(9000L, prefs.getMediaStoreCheckpoint("external_primary").lastMaxMediaId)

        // New photo added to MicroSD with much lower independent ID (12) and generation (12) than primary (9000)
        Stage3FakeMediaStoreProvider.addMediaRow(
            id = 12L,
            displayName = "microsd_shot_12.jpg",
            mimeType = "image/jpeg",
            sizeBytes = 6144L,
            dateAddedSec = 1_710_000_100L,
            generationAdded = 12L,
            isPending = 0,
            createDiskFile = true,
            volumeName = "sdcard_9016"
        )

        val scan2 = scanner.scanCoordinator.submitScanAndAwait(
            ScanRequest(
                type = ScanType.MEDIASTORE_FAST,
                source = ScanTriggerSource.WORK_MANAGER,
                priority = ScanPriority.NEW_FILE_EVENT,
                changedUris = setOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI.toString())
            )
        )
        assertEquals("SUCCESS", scan2.status)
        val sdItem = db.backupDao().getAllItemsSnapshot().firstOrNull { it.displayName == "microsd_shot_12.jpg" }
        assertNotNull("New MicroSD file with low ID must NOT be skipped by primary checkpoint", sdItem)
        assertEquals(12L, prefs.getMediaStoreCheckpoint("sdcard_9016").lastMaxMediaId)
        assertEquals(9000L, prefs.getMediaStoreCheckpoint("external_primary").lastMaxMediaId)
    }

    @Test
    fun `preview speed 1 - downloadFileById uses parallel HTTP Range segments for 1MiB plus files and matches exact bytes`() = runBlocking {
        val payloadSize = 2 * 1024 * 1024 // 2 MiB -> 4 parallel segments
        val expectedBytes = ByteArray(payloadSize) { idx -> ((idx * 37 + 13) and 0xFF).toByte() }
        val activeRangeRequests = AtomicInteger(0)
        val maxConcurrentRangeRequests = AtomicInteger(0)
        val totalRangeResponses = AtomicInteger(0)

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val executor = Executors.newCachedThreadPool()
        server.executor = executor
        server.createContext("/bot/") { exchange ->
            val json = """{"ok":true,"result":{"file_id":"f1","file_size":$payloadSize,"file_path":"videos/sample.mp4"}}"""
            val bytes = json.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.createContext("/file/") { exchange ->
            val active = activeRangeRequests.incrementAndGet()
            maxConcurrentRangeRequests.updateAndGet { prev -> maxOf(prev, active) }
            try {
                Thread.sleep(60L)
                val rangeHeader = exchange.requestHeaders.getFirst("Range")
                if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                    totalRangeResponses.incrementAndGet()
                    val spec = rangeHeader.removePrefix("bytes=").trim()
                    val dash = spec.indexOf('-')
                    val start = spec.substring(0, dash).toInt()
                    val end = spec.substring(dash + 1).toInt()
                    val len = (end - start) + 1
                    exchange.responseHeaders.add("Accept-Ranges", "bytes")
                    exchange.responseHeaders.add("Content-Range", "bytes $start-$end/$payloadSize")
                    exchange.sendResponseHeaders(206, len.toLong())
                    exchange.responseBody.use { out ->
                        out.write(expectedBytes, start, len)
                    }
                } else {
                    exchange.sendResponseHeaders(200, payloadSize.toLong())
                    exchange.responseBody.use { out ->
                        out.write(expectedBytes)
                    }
                }
            } finally {
                activeRangeRequests.decrementAndGet()
            }
        }
        server.start()
        val port = server.address.port

        val localClient = object : TelegramBackupClient() {
            override fun buildBotUrl(token: String, method: String): String =
                "http://127.0.0.1:$port/bot/$method"

            override fun buildFileDownloadUrl(token: String, filePath: String): String =
                "http://127.0.0.1:$port/file/$filePath"
        }

        val destFile = File(tempRootDir, "segmented_preview.mp4")
        val reportedProgress = mutableListOf<Long>()
        try {
            val res = localClient.downloadFileById(
                token = validToken,
                fileId = "f1",
                destinationFile = destFile,
                onProgressBytes = { reported -> reportedProgress.add(reported) }
            )
            assertTrue("Segmented download must succeed: $res", res is com.example.network.TelegramApiResult.Success)
            assertTrue("Should open >= 2 parallel HTTP Range connections", totalRangeResponses.get() >= 2)
            assertTrue("Peak concurrency should reach >= 2", maxConcurrentRangeRequests.get() >= 2)
            assertTrue(expectedBytes.contentEquals(destFile.readBytes()))
            assertEquals(payloadSize.toLong(), reportedProgress.lastOrNull())
            assertTrue(reportedProgress.zipWithNext().all { (a, b) -> b >= a })
            val leftoverSegs = tempRootDir.listFiles()?.filter { it.name.contains(".seg_") }.orEmpty()
            assertTrue("No temporary .seg_ files should remain", leftoverSegs.isEmpty())
        } finally {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    @Test
    fun `preview speed 2 - downloadFileById gracefully handles 200 OK server without Range support`() = runBlocking {
        val payloadSize = 1_400_000
        val expectedBytes = ByteArray(payloadSize) { idx -> ((idx * 19 + 5) and 0xFF).toByte() }
        val fileHits = AtomicInteger(0)

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/bot/") { exchange ->
            val json = """{"ok":true,"result":{"file_id":"f200","file_size":$payloadSize,"file_path":"audio/track.flac"}}"""
            val bytes = json.toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.createContext("/file/") { exchange ->
            fileHits.incrementAndGet()
            // Ignore Range header and respond 200 OK full body
            exchange.sendResponseHeaders(200, payloadSize.toLong())
            exchange.responseBody.use { it.write(expectedBytes) }
        }
        server.start()
        val port = server.address.port

        val localClient = object : TelegramBackupClient() {
            override fun buildBotUrl(token: String, method: String): String =
                "http://127.0.0.1:$port/bot/$method"

            override fun buildFileDownloadUrl(token: String, filePath: String): String =
                "http://127.0.0.1:$port/file/$filePath"
        }

        val destFile = File(tempRootDir, "fallback_200.flac")
        try {
            val res = localClient.downloadFileById(
                token = validToken,
                fileId = "f200",
                destinationFile = destFile
            )
            assertTrue(res is com.example.network.TelegramApiResult.Success)
            assertEquals("200 OK fallback must complete in a single request", 1, fileHits.get())
            assertTrue(expectedBytes.contentEquals(destFile.readBytes()))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `preview speed 3 - active interactive preview blocks background cover downloads and activates upload yield`() = runBlocking {
        val videoData = ByteArray(1024 * 64) { 7 }
        val videoSha = com.example.backup.IntegrityChecker.computeFileSha256(
            File(tempRootDir, "src_vid_tmp.mp4").apply { writeBytes(videoData) }
        )
        val photoData = ByteArray(1024 * 16) { 3 }
        val photoSha = com.example.backup.IntegrityChecker.computeFileSha256(
            File(tempRootDir, "src_img_tmp.jpg").apply { writeBytes(photoData) }
        )

        val videoItem = createSampleItem(
            id = "cloud_video_preview",
            sourceUri = "deleted_local://video_preview.mp4",
            displayName = "video_preview.mp4",
            mimeType = "video/mp4",
            category = BackupCategory.VIDEO.name,
            status = JobStatus.COMPLETED,
            sizeBytes = videoData.size.toLong()
        ).copy(sha256 = videoSha)

        val otherCloudPhoto = createSampleItem(
            id = "cloud_bg_photo",
            sourceUri = "deleted_local://bg_photo.jpg",
            displayName = "bg_photo.jpg",
            mimeType = "image/jpeg",
            category = BackupCategory.PHOTO.name,
            status = JobStatus.COMPLETED,
            sizeBytes = photoData.size.toLong()
        ).copy(sha256 = photoSha)

        db.backupDao().upsertItem(videoItem)
        db.backupDao().upsertItem(otherCloudPhoto)
        db.backupDao().insertPart(
            BackupPartEntity(
                itemId = videoItem.id,
                partIndex = 1,
                totalParts = 1,
                partSizeBytes = videoData.size.toLong(),
                partSha256 = videoSha,
                telegramFileId = "tg_vid_1",
                telegramFileUniqueId = "u_vid_1",
                telegramMessageId = 7001L,
                botId = 101L,
                chatId = chatId,
                uploadedAt = System.currentTimeMillis()
            )
        )
        db.backupDao().insertPart(
            BackupPartEntity(
                itemId = otherCloudPhoto.id,
                partIndex = 1,
                totalParts = 1,
                partSizeBytes = photoData.size.toLong(),
                partSha256 = photoSha,
                telegramFileId = "tg_photo_bg",
                telegramFileUniqueId = "u_photo_bg",
                telegramMessageId = 7002L,
                botId = 101L,
                chatId = chatId,
                uploadedAt = System.currentTimeMillis()
            )
        )

        val previewStartedGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releasePreviewGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val coverDownloadAttempted = AtomicInteger(0)

        val gatedBackupClient = object : TelegramBackupClient() {
            override suspend fun downloadFileById(
                token: String,
                fileId: String,
                destinationFile: File,
                onProgressBytes: (Long) -> Unit
            ): com.example.network.TelegramApiResult<File> {
                return when (fileId) {
                    "tg_vid_1" -> {
                        previewStartedGate.complete(Unit)
                        releasePreviewGate.await()
                        destinationFile.parentFile?.mkdirs()
                        destinationFile.writeBytes(videoData)
                        onProgressBytes(videoData.size.toLong())
                        com.example.network.TelegramApiResult.Success(destinationFile)
                    }
                    "tg_photo_bg" -> {
                        coverDownloadAttempted.incrementAndGet()
                        destinationFile.parentFile?.mkdirs()
                        destinationFile.writeBytes(photoData)
                        onProgressBytes(photoData.size.toLong())
                        com.example.network.TelegramApiResult.Success(destinationFile)
                    }
                    else -> com.example.network.TelegramApiResult.Error(404, 404, "Not found", false)
                }
            }
        }
        val gatedOrchestrator = BackupAndRestoreOrchestrator(
            context = context,
            dao = db.backupDao(),
            tokenStore = tokenStore,
            preferences = prefs,
            networkPolicyManager = NetworkPolicyManager(context),
            backupClient = gatedBackupClient,
            logger = logger,
            delayProvider = { _ -> }
        )

        val previewDeferred = async {
            gatedOrchestrator.prepareItemForPreviewOrOpen(videoItem, isUserInteractive = true)
        }
        previewStartedGate.await()

        assertTrue("backgroundUploadYieldActive should be true during active preview download", gatedBackupClient.backgroundUploadYieldActive)

        val coverWhilePreviewing = gatedOrchestrator.ensureCollectionCoverAndPreview(otherCloudPhoto)
        assertEquals(null, coverWhilePreviewing)
        assertEquals("Background cover fetch MUST NOT run while user is watching preview", 0, coverDownloadAttempted.get())

        releasePreviewGate.complete(Unit)
        val previewRes = previewDeferred.await()
        assertTrue(previewRes.isSuccess)
        assertFalse("backgroundUploadYieldActive should reset cleanly after preview finishes", gatedBackupClient.backgroundUploadYieldActive)
    }

    @Test
    fun `delete speed and cleanup 1 - deleteCollectionItem removes primary and alias DB rows BEFORE slow Telegram deleteMessage completes`() = runBlocking {
        val aliasFile = File(tempRootDir, "dup_photo.jpg").apply { writeBytes(ByteArray(2048) { 5 }) }
        val aliasUri = Uri.fromFile(aliasFile).toString()

        val primaryItem = createSampleItem(
            id = "del_primary",
            sourceUri = "deleted_local://del_primary",
            displayName = "dup_photo.jpg",
            mimeType = "image/jpeg",
            category = BackupCategory.PHOTO.name,
            status = JobStatus.COMPLETED,
            sizeBytes = 2048L
        ).copy(sha256 = "sha_same_dup")

        val aliasItem = createSampleItem(
            id = "del_alias",
            sourceUri = aliasUri,
            displayName = "dup_photo.jpg",
            mimeType = "image/jpeg",
            category = BackupCategory.PHOTO.name,
            status = JobStatus.COMPLETED,
            sizeBytes = 2048L
        ).copy(sha256 = "sha_same_dup")

        db.backupDao().upsertItemsBatch(listOf(primaryItem, aliasItem))
        db.backupDao().insertPartsBatch(
            listOf(
                BackupPartEntity(primaryItem.id, 1, 1, 2048L, "sha_same_dup", "tg_p1", "u_p1", 8101L, 101L, chatId, 1000L),
                BackupPartEntity(aliasItem.id, 1, 1, 2048L, "sha_same_dup", "tg_p2", "u_p2", 8102L, 101L, chatId, 1000L)
            )
        )

        val deleteNetworkStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releaseDeleteNetwork = kotlinx.coroutines.CompletableDeferred<Unit>()
        val deletedMessageIds = java.util.Collections.synchronizedList(mutableListOf<Long>())

        val slowDeleteClient = object : TelegramBackupClient() {
            override suspend fun deleteMessage(
                token: String,
                chatId: Long,
                messageId: Long
            ): com.example.network.TelegramApiResult<Boolean> {
                deleteNetworkStarted.complete(Unit)
                releaseDeleteNetwork.await()
                deletedMessageIds.add(messageId)
                return com.example.network.TelegramApiResult.Success(true)
            }
        }

        val slowDeleteOrchestrator = BackupAndRestoreOrchestrator(
            context = context,
            dao = db.backupDao(),
            tokenStore = tokenStore,
            preferences = prefs,
            networkPolicyManager = NetworkPolicyManager(context),
            backupClient = slowDeleteClient,
            logger = logger,
            delayProvider = { _ -> }
        )

        val deleteDeferred = async {
            slowDeleteOrchestrator.deleteCollectionItem(
                targetItem = primaryItem,
                mode = DeleteCollectionMode.DELETE_FROM_COLLECTION_AND_DEVICE
            )
        }

        // Wait until the first Telegram deleteMessage network request is in flight (blocked)
        deleteNetworkStarted.await()

        // Both primary AND alias DB rows, hidden URIs, and local alias file MUST already be gone before Telegram responds
        assertEquals(null, db.backupDao().getItemById(primaryItem.id))
        assertEquals(null, db.backupDao().getItemById(aliasItem.id))
        assertFalse(aliasFile.exists())
        val hiddenUris = prefs.getSnapshot().deletedHiddenUris
        assertTrue(primaryItem.sourceUri in hiddenUris)
        assertTrue(aliasUri in hiddenUris)

        releaseDeleteNetwork.complete(Unit)
        val outcome = deleteDeferred.await().getOrThrow()
        assertTrue(outcome.deletedFromCollection)
        assertEquals(2, outcome.telegramMessagesDeleted)
        assertTrue(deletedMessageIds.containsAll(listOf(8101L, 8102L)))
    }

    @Test
    fun `delete speed and cleanup 2 - single and batch delete dialogs display simplified 3-option labels`() {
        val item1 = createSampleItem("dlg_1", "file:///tmp/dlg_1.jpg", "dlg_1.jpg", "image/jpeg", BackupCategory.PHOTO.name, JobStatus.COMPLETED, 1024L)
        val item2 = createSampleItem("dlg_2", "file:///tmp/dlg_2.mp4", "dlg_2.mp4", "video/mp4", BackupCategory.VIDEO.name, JobStatus.COMPLETED, 2048L)

        var singleSelectedMode: DeleteCollectionMode? = null
        var showSingle by mutableStateOf(true)
        var showBatch by mutableStateOf(false)
        var batchDismissed = false

        composeTestRule.setContent {
            TelegramAutoBackupTheme {
                if (showSingle) {
                    DeleteCollectionItemDialog(
                        item = item1,
                        isCloudOnly = false,
                        onConfirmDelete = {
                            singleSelectedMode = it
                            showSingle = false
                            showBatch = true
                        },
                        onDismiss = { showSingle = false }
                    )
                }
                if (showBatch) {
                    BatchDeleteCollectionItemsDialog(
                        items = listOf(item1, item2),
                        onConfirmDelete = { showBatch = false },
                        onDismiss = {
                            batchDismissed = true
                            showBatch = false
                        }
                    )
                }
            }
        }

        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("delete_collection_item_dialog").assertIsDisplayed()
        composeTestRule.onNodeWithTag("btn_confirm_delete_everywhere").assertTextContains("Hapus Permanen (Semua)")
        composeTestRule.onNodeWithTag("btn_confirm_delete_local_keep_cover").assertTextContains("Hapus di HP Saja (Cloud Aman)")
        composeTestRule.onNodeWithTag("btn_cancel_delete").assertTextContains("Batal")

        composeTestRule.onNodeWithTag("btn_confirm_delete_local_keep_cover").performClick()
        composeTestRule.waitForIdle()
        assertEquals(DeleteCollectionMode.DELETE_LOCAL_ONLY_KEEP_COVER, singleSelectedMode)

        composeTestRule.onNodeWithTag("batch_delete_collection_dialog").assertIsDisplayed()
        composeTestRule.onNodeWithTag("btn_confirm_batch_delete_everywhere").assertTextContains("Hapus Permanen (2 File)")
        composeTestRule.onNodeWithTag("btn_confirm_batch_delete_local_keep_cover").assertTextContains("Hapus di HP Saja (Cloud Aman)")
        composeTestRule.onNodeWithTag("btn_cancel_batch_delete").assertTextContains("Batal")

        composeTestRule.onNodeWithTag("btn_cancel_batch_delete").performClick()
        composeTestRule.waitForIdle()
        assertTrue(batchDismissed)
    }

    @Test
    fun `preview smooth 1 - sliding-window micro-chunk download reports smooth frequent steps without quarter-file stalls`() = runBlocking {
        val payloadSize = 3 * 1024 * 1024 // 3 MiB
        val expectedBytes = ByteArray(payloadSize) { idx -> ((idx * 41 + 9) and 0xFF).toByte() }
        val rangeSizes = java.util.Collections.synchronizedList(mutableListOf<Int>())

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val executor = Executors.newCachedThreadPool()
        server.executor = executor
        server.createContext("/bot/") { exchange ->
            val json = """{"ok":true,"result":{"file_id":"fsmooth","file_size":$payloadSize,"file_path":"videos/smooth.mp4"}}"""
            val bytes = json.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.createContext("/file/") { exchange ->
            val rangeHeader = exchange.requestHeaders.getFirst("Range")
            if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                val spec = rangeHeader.removePrefix("bytes=").trim()
                val dash = spec.indexOf('-')
                val start = spec.substring(0, dash).toInt()
                val end = spec.substring(dash + 1).toInt()
                val len = (end - start) + 1
                rangeSizes.add(len)
                exchange.responseHeaders.add("Accept-Ranges", "bytes")
                exchange.responseHeaders.add("Content-Range", "bytes $start-$end/$payloadSize")
                exchange.sendResponseHeaders(206, len.toLong())
                exchange.responseBody.use { out -> out.write(expectedBytes, start, len) }
            } else {
                exchange.sendResponseHeaders(200, payloadSize.toLong())
                exchange.responseBody.use { out -> out.write(expectedBytes) }
            }
        }
        server.start()
        val port = server.address.port

        val localClient = object : TelegramBackupClient() {
            override fun buildBotUrl(token: String, method: String): String =
                "http://127.0.0.1:$port/bot/$method"

            override fun buildFileDownloadUrl(token: String, filePath: String): String =
                "http://127.0.0.1:$port/file/$filePath"
        }

        val destFile = File(tempRootDir, "smooth_microchunk.mp4")
        val reportedProgress = mutableListOf<Long>()
        try {
            val res = localClient.downloadFileById(
                token = validToken,
                fileId = "fsmooth",
                destinationFile = destFile,
                onProgressBytes = { reported -> reportedProgress.add(reported) }
            )
            assertTrue(res is com.example.network.TelegramApiResult.Success)
            assertTrue(expectedBytes.contentEquals(destFile.readBytes()))
            assertTrue("Expected micro-chunk progress callbacks (>= 6), got ${reportedProgress.size}", reportedProgress.size >= 6)
            assertTrue("Progress must be strictly non-decreasing", reportedProgress.zipWithNext().all { (a, b) -> b >= a })
            val maxJump = reportedProgress.zipWithNext().maxOfOrNull { (a, b) -> b - a } ?: 0L
            assertTrue("Max step between progress emissions should be <= 600 KiB, was $maxJump", maxJump <= 600L * 1024L)
            assertTrue("All Range chunks should be <= 512 KiB for smooth streaming", rangeSizes.all { it <= 512 * 1024 })
        } finally {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    @Test
    fun `preview smooth 2 - multi-part video focuses 100pct bandwidth sequentially on Part 1 before Part 2`() = runBlocking {
        val part1Data = ByteArray(128 * 1024) { 11 }
        val part2Data = ByteArray(128 * 1024) { 22 }
        val fullData = part1Data + part2Data
        val fullSha = com.example.backup.IntegrityChecker.computeFileSha256(
            File(tempRootDir, "src_multipart_full.mp4").apply { writeBytes(fullData) }
        )
        val p1Sha = com.example.backup.IntegrityChecker.computeFileSha256(
            File(tempRootDir, "src_p1.mp4").apply { writeBytes(part1Data) }
        )
        val p2Sha = com.example.backup.IntegrityChecker.computeFileSha256(
            File(tempRootDir, "src_p2.mp4").apply { writeBytes(part2Data) }
        )

        val videoItem = createSampleItem(
            id = "multipart_seq_video",
            sourceUri = "deleted_local://multipart_seq_video.mp4",
            displayName = "multipart_seq_video.mp4",
            mimeType = "video/mp4",
            category = BackupCategory.VIDEO.name,
            status = JobStatus.COMPLETED,
            sizeBytes = fullData.size.toLong()
        ).copy(sha256 = fullSha, totalParts = 2, uploadedParts = 2)

        db.backupDao().upsertItem(videoItem)
        db.backupDao().insertPartsBatch(
            listOf(
                BackupPartEntity(videoItem.id, 1, 2, part1Data.size.toLong(), p1Sha, "tg_seq_1", "u_seq_1", 9001L, 101L, chatId, 1000L),
                BackupPartEntity(videoItem.id, 2, 2, part2Data.size.toLong(), p2Sha, "tg_seq_2", "u_seq_2", 9002L, 101L, chatId, 1000L)
            )
        )

        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        val seqClient = object : TelegramBackupClient() {
            override suspend fun downloadFileById(
                token: String,
                fileId: String,
                destinationFile: File,
                onProgressBytes: (Long) -> Unit
            ): com.example.network.TelegramApiResult<File> {
                events.add("start:$fileId")
                val data = if (fileId == "tg_seq_1") part1Data else part2Data
                destinationFile.parentFile?.mkdirs()
                destinationFile.writeBytes(data)
                onProgressBytes(data.size.toLong())
                events.add("end:$fileId")
                return com.example.network.TelegramApiResult.Success(destinationFile)
            }
        }
        val seqOrchestrator = BackupAndRestoreOrchestrator(
            context = context,
            dao = db.backupDao(),
            tokenStore = tokenStore,
            preferences = prefs,
            networkPolicyManager = NetworkPolicyManager(context),
            backupClient = seqClient,
            logger = logger,
            delayProvider = { _ -> }
        )

        val prep = seqOrchestrator.prepareItemForPreviewOrOpen(videoItem, isUserInteractive = true).getOrThrow()
        assertTrue(fullData.contentEquals(prep.localCacheFile!!.readBytes()))
        assertEquals(listOf("start:tg_seq_1", "end:tg_seq_1", "start:tg_seq_2", "end:tg_seq_2"), events)
    }

    @Test
    fun `preview smooth 3 - completed video seek forward and backward does not flash Buffering overlay or trigger network seek`() {
        val dummyFile = File(tempRootDir, "completed_seek_test.mp4").apply { writeBytes(ByteArray(1024) { 1 }) }
        val previewState = InAppMediaPreviewState(
            item = createSampleItem("seek_ui_1", Uri.fromFile(dummyFile).toString(), "completed_seek_test.mp4", "video/mp4", BackupCategory.VIDEO.name, JobStatus.COMPLETED, 1024L),
            mediaUri = Uri.fromFile(dummyFile),
            isVideo = true,
            isAudio = false,
            isLoading = false,
            isBuffering = false,
            bufferedFraction = 1f,
            bufferedDurationSeconds = 120,
            requiredBufferSeconds = 10,
            isCompleted = true
        )
        var seekCallbackInvoked = false

        composeTestRule.setContent {
            TelegramAutoBackupTheme {
                InAppVideoPlayerWithControls(
                    state = previewState,
                    initialDurationMs = 120_000L,
                    onSeekRequestToFraction = { seekCallbackInvoked = true }
                )
            }
        }

        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("video_inline_buffering_indicator").assertDoesNotExist()
        composeTestRule.onNodeWithTag("video_buffered_progress_bar").assertIsDisplayed()

        composeTestRule.onNodeWithTag("btn_video_forward_10s").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("video_inline_buffering_indicator").assertDoesNotExist()

        composeTestRule.onNodeWithTag("btn_video_rewind_10s").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("video_inline_buffering_indicator").assertDoesNotExist()
        assertFalse("Completed local/cached preview seek should NOT emit network seek request", seekCallbackInvoked)
    }

    @Test
    fun `preview resume 1 - closing unfinished cloud preview preserves completed parts and resumes only remaining parts`() = runBlocking {
        val part1 = ByteArray(100 * 1024) { 1 }
        val part2 = ByteArray(100 * 1024) { 2 }
        val part3 = ByteArray(100 * 1024) { 3 }
        val full = part1 + part2 + part3
        val fullSha = com.example.backup.IntegrityChecker.computeFileSha256(
            File(tempRootDir, "resume_full.mp4").apply { writeBytes(full) }
        )
        val sha1 = com.example.backup.IntegrityChecker.computeFileSha256(File(tempRootDir, "r1.bin").apply { writeBytes(part1) })
        val sha2 = com.example.backup.IntegrityChecker.computeFileSha256(File(tempRootDir, "r2.bin").apply { writeBytes(part2) })
        val sha3 = com.example.backup.IntegrityChecker.computeFileSha256(File(tempRootDir, "r3.bin").apply { writeBytes(part3) })

        val item = createSampleItem(
            id = "resume_video_item",
            sourceUri = "deleted_local://resume_video.mp4",
            displayName = "resume_video.mp4",
            mimeType = "video/mp4",
            category = BackupCategory.VIDEO.name,
            status = JobStatus.COMPLETED,
            sizeBytes = full.size.toLong()
        ).copy(sha256 = fullSha, totalParts = 3, uploadedParts = 3)

        db.backupDao().upsertItem(item)
        db.backupDao().insertPartsBatch(
            listOf(
                BackupPartEntity(item.id, 1, 3, part1.size.toLong(), sha1, "tg_res_1", "u_1", 9101L, 101L, chatId, 1000L),
                BackupPartEntity(item.id, 2, 3, part2.size.toLong(), sha2, "tg_res_2", "u_2", 9102L, 101L, chatId, 1000L),
                BackupPartEntity(item.id, 3, 3, part3.size.toLong(), sha3, "tg_res_3", "u_3", 9103L, 101L, chatId, 1000L)
            )
        )

        val downloadedFileIds = java.util.Collections.synchronizedList(mutableListOf<String>())
        val part3EnteredGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releasePart3Gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        var failPart3FirstTime = true

        val resumeClient = object : TelegramBackupClient() {
            override suspend fun downloadFileById(
                token: String,
                fileId: String,
                destinationFile: File,
                onProgressBytes: (Long) -> Unit
            ): com.example.network.TelegramApiResult<File> {
                downloadedFileIds.add(fileId)
                destinationFile.parentFile?.mkdirs()
                return when (fileId) {
                    "tg_res_1" -> {
                        destinationFile.writeBytes(part1)
                        onProgressBytes(part1.size.toLong())
                        com.example.network.TelegramApiResult.Success(destinationFile)
                    }
                    "tg_res_2" -> {
                        destinationFile.writeBytes(part2)
                        onProgressBytes(part2.size.toLong())
                        com.example.network.TelegramApiResult.Success(destinationFile)
                    }
                    "tg_res_3" -> {
                        if (failPart3FirstTime) {
                            failPart3FirstTime = false
                            // Write partial unfinished data to simulate mid-part close
                            destinationFile.writeBytes(ByteArray(16 * 1024) { 9 })
                            onProgressBytes(16L * 1024L)
                            part3EnteredGate.complete(Unit)
                            releasePart3Gate.await()
                            com.example.network.TelegramApiResult.Error(0, -1, "Ditutup sementara", true)
                        } else {
                            destinationFile.writeBytes(part3)
                            onProgressBytes(part3.size.toLong())
                            com.example.network.TelegramApiResult.Success(destinationFile)
                        }
                    }
                    else -> com.example.network.TelegramApiResult.Error(404, 404, "Missing", false)
                }
            }
        }

        val resumeOrchestrator = BackupAndRestoreOrchestrator(
            context = context,
            dao = db.backupDao(),
            tokenStore = tokenStore,
            preferences = prefs,
            networkPolicyManager = NetworkPolicyManager(context),
            backupClient = resumeClient,
            logger = logger,
            delayProvider = { _ -> }
        )

        val firstAttempt = async {
            resumeOrchestrator.prepareItemForPreviewOrOpen(item, isUserInteractive = true)
        }
        part3EnteredGate.await()
        releasePart3Gate.complete(Unit)
        val firstRes = firstAttempt.await()
        assertTrue("First attempt intentionally failed mid-Part-3", firstRes.isFailure)

        // Completed parts 1 & 2 MUST remain cached in preview_staging/<id>
        val stagingDir = File(context.cacheDir, "preview_staging/${item.id}")
        assertTrue(File(stagingDir, "part_001.bin").exists())
        assertTrue(File(stagingDir, "part_001.ok").exists())
        assertTrue(File(stagingDir, "part_002.bin").exists())
        assertTrue(File(stagingDir, "part_002.ok").exists())

        downloadedFileIds.clear()
        val secondRes = resumeOrchestrator.prepareItemForPreviewOrOpen(item, isUserInteractive = true).getOrThrow()
        assertTrue("Reassembled full video must match byte-for-byte", full.contentEquals(secondRes.localCacheFile!!.readBytes()))
        assertEquals("Reopen MUST download ONLY the unfinished Part 3", listOf("tg_res_3"), downloadedFileIds)
        assertFalse("Staging dir should clean up once assembled", stagingDir.exists())
    }

    @Test
    fun `preview bandwidth 1 - background auto-backup pauses completely while preview streams and resumes after`() = runBlocking {
        val videoData = ByteArray(128 * 1024) { 4 }
        val videoSha = com.example.backup.IntegrityChecker.computeFileSha256(
            File(tempRootDir, "src_pvid.mp4").apply { writeBytes(videoData) }
        )
        val cloudVideo = createSampleItem(
            id = "cloud_vid_yield",
            sourceUri = "deleted_local://cloud_vid_yield.mp4",
            displayName = "cloud_vid_yield.mp4",
            mimeType = "video/mp4",
            category = BackupCategory.VIDEO.name,
            status = JobStatus.COMPLETED,
            sizeBytes = videoData.size.toLong()
        ).copy(sha256 = videoSha)

        val localUploadFile = File(tempRootDir, "bg_upload_waiting.jpg").apply {
            writeBytes(ByteArray(4096) { 8 })
        }
        val localUploadItem = createSampleItem(
            id = "bg_upload_queued",
            sourceUri = Uri.fromFile(localUploadFile).toString(),
            displayName = "bg_upload_waiting.jpg",
            mimeType = "image/jpeg",
            category = BackupCategory.PHOTO.name,
            status = JobStatus.QUEUED,
            sizeBytes = localUploadFile.length()
        )
        db.backupDao().upsertItemsBatch(listOf(cloudVideo, localUploadItem))
        db.backupDao().insertPart(
            BackupPartEntity(cloudVideo.id, 1, 1, videoData.size.toLong(), videoSha, "tg_pv_yield", "u_pv", 9201L, 101L, chatId, 1000L)
        )

        val previewStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releasePreview = kotlinx.coroutines.CompletableDeferred<Unit>()
        val uploadAttemptWhilePreviewing = AtomicInteger(0)
        val uploadSucceededAfterPreview = AtomicInteger(0)

        val coordinatedClient = object : TelegramBackupClient() {
            override suspend fun downloadFileById(
                token: String,
                fileId: String,
                destinationFile: File,
                onProgressBytes: (Long) -> Unit
            ): com.example.network.TelegramApiResult<File> {
                previewStarted.complete(Unit)
                releasePreview.await()
                destinationFile.parentFile?.mkdirs()
                destinationFile.writeBytes(videoData)
                onProgressBytes(videoData.size.toLong())
                return com.example.network.TelegramApiResult.Success(destinationFile)
            }

            override suspend fun sendDocumentFile(
                token: String,
                chatId: Long,
                file: File,
                uploadFileName: String,
                mimeType: String,
                caption: String,
                onProgressBytes: (Long) -> Unit
            ): com.example.network.TelegramApiResult<com.example.network.TelegramDocumentReceipt> {
                if (backgroundUploadYieldActive) {
                    uploadAttemptWhilePreviewing.incrementAndGet()
                }
                uploadSucceededAfterPreview.incrementAndGet()
                onProgressBytes(file.length())
                return com.example.network.TelegramApiResult.Success(
                    com.example.network.TelegramDocumentReceipt(
                        messageId = 9999L,
                        fileId = "tg_up_done",
                        fileUniqueId = "u_up_done",
                        fileName = uploadFileName,
                        fileSize = file.length(),
                        mimeType = mimeType
                    )
                )
            }
        }

        val coordinatedOrchestrator = BackupAndRestoreOrchestrator(
            context = context,
            dao = db.backupDao(),
            tokenStore = tokenStore,
            preferences = prefs,
            networkPolicyManager = NetworkPolicyManager(context),
            backupClient = coordinatedClient,
            logger = logger,
            delayProvider = { _ -> }
        )

        val previewJob = async {
            coordinatedOrchestrator.prepareItemForPreviewOrOpen(cloudVideo, isUserInteractive = true)
        }
        previewStarted.await()
        assertTrue(coordinatedClient.backgroundUploadYieldActive)

        val queueJob = async {
            coordinatedOrchestrator.processPendingQueue(isManualTrigger = false)
        }
        delay(200L)
        assertEquals("Background upload MUST NOT run while preview is actively streaming", 0, uploadAttemptWhilePreviewing.get())
        assertEquals("Background upload MUST remain paused before starting sendDocumentFile", 0, uploadSucceededAfterPreview.get())

        releasePreview.complete(Unit)
        assertTrue(previewJob.await().isSuccess)
        queueJob.await()
        assertEquals(0, uploadAttemptWhilePreviewing.get())
        assertEquals("Background upload should automatically resume once preview download completes", 1, uploadSucceededAfterPreview.get())
    }

    @Test
    fun `preview vbr seekmap calibration accurately maps skewed bytes to playable time and rejects unbuffered taps`() {
        val totalBytes = 100L * 1024L * 1024L // 100 MB VBR video
        val durationUs = 1_000_000_000L // 1000 seconds
        // Skewed VBR curve: first 56 MB only reaches 400s (40% of time); remaining 600s spans 56 MB..100 MB
        val vbrSeekMap = object : androidx.media3.extractor.SeekMap {
            override fun isSeekable(): Boolean = true
            override fun getDurationUs(): Long = durationUs
            override fun getSeekPoints(timeUs: Long): androidx.media3.extractor.SeekMap.SeekPoints {
                val t = timeUs.coerceIn(0L, durationUs)
                val pos = if (t <= 400_000_000L) {
                    (56.0 * 1024.0 * 1024.0 * (t.toDouble() / 400_000_000.0)).toLong()
                } else {
                    (56.0 * 1024.0 * 1024.0 + 44.0 * 1024.0 * 1024.0 * ((t - 400_000_000L).toDouble() / 600_000_000.0)).toLong()
                }
                val sp = androidx.media3.extractor.SeekPoint(t, pos)
                return androidx.media3.extractor.SeekMap.SeekPoints(sp, sp)
            }
        }

        val slotDir = File(tempRootDir, "vbr_slots").apply { mkdirs() }
        val p1 = com.example.backup.ProgressiveMediaPartSlot(1, 0L, 56L * 1024L * 1024L, File(slotDir, "p1.bin"))
        val p2 = com.example.backup.ProgressiveMediaPartSlot(2, 56L * 1024L * 1024L, 44L * 1024L * 1024L, File(slotDir, "p2.bin"))
        p1.downloadedBytes = 56L * 1024L * 1024L
        p1.isCompleted = true

        val session = com.example.backup.ProgressiveMediaSession("vbr_1", totalBytes, listOf(p1, p2))
        session.updateSeekMap(vbrSeekMap)

        val calibratedFraction = session.calibratedBufferedFraction()
        assertTrue(
            "With skewed VBR SeekMap, 56% raw bytes should calibrate to ~0.39-0.40 playable time, was $calibratedFraction",
            calibratedFraction in 0.37f..0.41f
        )
        assertTrue(
            "Seeking inside calibrated gray bar (0.38) MUST be reported as already buffered on disk",
            session.isTimeFractionBuffered(0.38f)
        )
        assertFalse(
            "Seeking at 0.48 (above calibrated 0.40, even though < 0.56 raw bytes) MUST be detected as undownloaded",
            session.isTimeFractionBuffered(0.48f)
        )
    }

    @Test
    fun `file splitter materializeSinglePart fast-seeks multi-part offsets accurately via FileChannel`() = runBlocking {
        val partSize = 1024L * 1024L
        val fullBytes = ByteArray((partSize * 3 + 12345).toInt()) { idx -> ((idx * 17 + 5) and 0xFF).toByte() }
        val srcFile = File(tempRootDir, "seek_split_src.bin").apply { writeBytes(fullBytes) }
        val specs = com.example.backup.FileSplitter.calculateParts(fullBytes.size.toLong(), partSize)
        assertEquals(4, specs.size)

        val spec3 = specs[2]
        val mat3 = com.example.backup.FileSplitter.materializeSinglePart(
            context = context,
            sourceUri = Uri.fromFile(srcFile),
            itemId = "split_seek_item",
            originalFileName = "seek_split_src.bin",
            spec = spec3
        )
        assertEquals(spec3.lengthBytes, mat3.sizeBytes)
        val expectedSlice = fullBytes.copyOfRange(spec3.offsetBytes.toInt(), (spec3.offsetBytes + spec3.lengthBytes).toInt())
        assertTrue(expectedSlice.contentEquals(mat3.file.readBytes()))
        mat3.file.delete()
        Unit
    }

    @Test
    fun `microsd secondary volume video URI is not falsely marked as Cloud Only during startup or resume`() = runBlocking {
        val sdVideoId = 9501L
        Stage3FakeMediaStoreProvider.addMediaRow(
            id = sdVideoId,
            displayName = "THE_AMAZING_MICROSD.mp4",
            mimeType = "video/mp4",
            sizeBytes = 16_384L,
            dateAddedSec = 1_700_000_500L,
            generationAdded = 50L,
            isPending = 0,
            createDiskFile = true
        )

        val sdVolumeUri = "content://media/1a2b-3c4d/video/media/$sdVideoId"
        val item = createSampleItem(
            id = "item_microsd_vid",
            sourceUri = sdVolumeUri,
            displayName = "THE_AMAZING_MICROSD.mp4",
            mimeType = "video/mp4",
            category = BackupCategory.VIDEO.name,
            status = JobStatus.COMPLETED,
            sizeBytes = 16_384L
        )
        db.backupDao().upsertItem(item)

        val vm = createManagedViewModel()
        delay(250L)
        assertFalse(
            "MicroSD video should NOT be marked Cloud Only at startup",
            item.id in vm.missingLocalItemIds.value
        )

        vm.onAppResumedFromBackground()
        delay(250L)
        assertFalse(
            "MicroSD video should NOT be marked Cloud Only after app resume",
            item.id in vm.missingLocalItemIds.value
        )
    }

    @Test
    fun `already backed up SAF microsd folder file stays visible in collection scan and never flips to Cloud Only`() = runBlocking {
        val treeRootId = "1A2B-3C4D:Movies"
        val docId = "1A2B-3C4D:Movies/vid_microsd_saf.mp4"
        val treeUri = android.provider.DocumentsContract.buildTreeDocumentUri(
            Stage3FakeSafDocumentsProvider.AUTHORITY,
            treeRootId
        )
        val docUri = android.provider.DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)

        Stage3FakeSafDocumentsProvider.addFile(
            parentDocId = treeRootId,
            docId = docId,
            displayName = "vid_microsd_saf.mp4",
            mimeType = "video/mp4",
            sizeBytes = 12_288L,
            lastModified = 1_700_000_600_000L,
            omitCursorSize = false,
            hideDescriptorStatSize = true,
            createDiskBacking = true
        )
        db.backupDao().insertMonitoredFolder(
            com.example.data.db.MonitoredFolderEntity(
                treeUri = treeUri.toString(),
                displayName = "MicroSD Movies",
                addedAt = 1_700_000_100_000L,
                enabled = true
            )
        )

        val safItem = createSampleItem(
            id = "item_saf_microsd",
            sourceUri = docUri.toString(),
            displayName = "vid_microsd_saf.mp4",
            mimeType = "video/mp4",
            category = BackupCategory.VIDEO.name,
            status = JobStatus.COMPLETED,
            sizeBytes = 12_288L
        )
        db.backupDao().upsertItem(safItem)

        assertTrue(
            "SAF document on MicroSD with hideDescriptorStatSize must still report original local file present",
            orchestrator.isOriginalLocalFilePresent(safItem)
        )

        val scanned = scanner.requestManualCollectionScan(
            limitPerCategory = 5_000,
            source = ScanTriggerSource.MANUAL
        )
        assertTrue(
            "Manual collection scan must include already-backed-up SAF MicroSD files",
            scanned.any { it.uri.toString() == docUri.toString() || it.displayName == "vid_microsd_saf.mp4" }
        )

        val vm = createManagedViewModel()
        delay(250L)
        vm.onAppResumedFromBackground()
        delay(250L)
        assertFalse(
            "Backed-up MicroSD SAF file must never appear as Cloud Only",
            safItem.id in vm.missingLocalItemIds.value
        )
    }

    @Test
    fun `stale picker URI is rescued by live MediaStore name and size until actual deletion`() = runBlocking {
        val realId = 9502L
        Stage3FakeMediaStoreProvider.addMediaRow(
            id = realId,
            displayName = "CIRCUS_PILOT.mp4",
            mimeType = "video/mp4",
            sizeBytes = 8_192L,
            dateAddedSec = 1_700_000_700L,
            generationAdded = 60L,
            isPending = 0,
            createDiskFile = true
        )

        val stalePickerUri = "content://media/picker/0/com.android.providers.media.photopicker/media/999888"
        val item = createSampleItem(
            id = "item_stale_picker",
            sourceUri = stalePickerUri,
            displayName = "CIRCUS_PILOT.mp4",
            mimeType = "video/mp4",
            category = BackupCategory.VIDEO.name,
            status = JobStatus.COMPLETED,
            sizeBytes = 8_192L
        )
        db.backupDao().upsertItem(item)

        val vm = createManagedViewModel()
        delay(250L)
        vm.onAppResumedFromBackground()
        delay(250L)
        assertFalse(
            "File with stale picker URI but matching live MediaStore file must NOT be marked Cloud Only",
            item.id in vm.missingLocalItemIds.value
        )

        // Now genuinely delete the file from the device
        Stage3FakeMediaStoreProvider.removeMediaRow(realId, deleteDiskFile = true)
        vm.onAppResumedFromBackground()
        val deadline = System.currentTimeMillis() + 3_000L
        while (item.id !in vm.missingLocalItemIds.value && System.currentTimeMillis() < deadline) {
            delay(40L)
        }
        assertTrue(
            "Deleted file must be marked Cloud Only once actually removed",
            item.id in vm.missingLocalItemIds.value
        )
    }

    @Test
    fun `sendDocumentFile recovers from transient HTTP 502 Bad Gateway HTML responses and sanitizes persistent 502 error`() = runBlocking {
        val attemptCount = AtomicInteger(0)
        val connectionHeaders = java.util.Collections.synchronizedList(mutableListOf<String>())
        val always502 = java.util.concurrent.atomic.AtomicBoolean(false)

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/") { exchange ->
            // Consume request body cleanly before replying
            runCatching { exchange.requestBody.use { it.readBytes() } }
            val currentAttempt = attemptCount.incrementAndGet()
            connectionHeaders.add(exchange.requestHeaders.getFirst("Connection").orEmpty())
            if (always502.get() || currentAttempt <= 2) {
                val htmlBody = "<html><head><title>502 Bad Gateway</title></head><body><h1>502 Bad Gateway</h1></body></html>".toByteArray()
                exchange.responseHeaders.add("Content-Type", "text/html")
                exchange.sendResponseHeaders(502, htmlBody.size.toLong())
                exchange.responseBody.use { it.write(htmlBody) }
            } else {
                val okJson = """
                    {"ok":true,"result":{"message_id":777,"chat":{"id":987654321,"type":"private"},"document":{"file_id":"tg_doc_502_ok","file_unique_id":"uniq_502_ok","file_name":"photo.jpg","mime_type":"image/jpeg","file_size":1024}}}
                """.trimIndent().toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, okJson.size.toLong())
                exchange.responseBody.use { it.write(okJson) }
            }
        }
        server.start()

        try {
            val port = server.address.port
            val client = object : TelegramBackupClient() {
                override fun buildBotUrl(token: String, method: String): String {
                    return "http://127.0.0.1:$port/bot${token.trim()}/$method"
                }
            }
            val payloadFile = File(tempRootDir, "test_502_upload.jpg").apply {
                writeBytes(ByteArray(2048) { (it % 120).toByte() })
            }
            val reportedProgress = java.util.Collections.synchronizedList(mutableListOf<Long>())

            val successResult = client.sendDocumentFile(
                token = validToken,
                chatId = chatId,
                file = payloadFile,
                uploadFileName = "test_502_upload.jpg",
                mimeType = "image/jpeg",
                caption = "Test 502 recovery",
                onProgressBytes = { reportedProgress.add(it) }
            )
            assertTrue("Expected transient HTTP 502 on first 2 attempts to recover on attempt 3", successResult is com.example.network.TelegramApiResult.Success)
            assertEquals(3, attemptCount.get())
            assertTrue("Progress should reset to 0 before inline retry", reportedProgress.any { it == 0L })
            assertTrue("Retries after 502 must force Connection: close", connectionHeaders.drop(1).all { it.equals("close", ignoreCase = true) })

            // Now verify persistent 502 returns a clean sanitized retryable error (no raw HTML markup)
            attemptCount.set(0)
            always502.set(true)
            val persistentResult = client.sendDocumentFile(
                token = validToken,
                chatId = chatId,
                file = payloadFile,
                uploadFileName = "test_502_upload.jpg",
                mimeType = "image/jpeg",
                caption = "Test persistent 502"
            )
            assertTrue(persistentResult is com.example.network.TelegramApiResult.Error)
            val err = persistentResult as com.example.network.TelegramApiResult.Error
            assertEquals(502, err.httpCode)
            assertTrue("HTTP 502 error must stay retryable", err.isRetryable)
            assertFalse("Error message must not expose raw HTML tags", err.description.contains("<html", ignoreCase = true))
            assertTrue("Error message must explain gateway issue in Indonesian", err.description.contains("502", ignoreCase = true))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `resume after external file add and delete transitions Lokal+Cloud to Cloud Only cleanly without scan storm`() = runBlocking {
        Stage3FakeMediaStoreProvider.addMediaRow(
            id = 9601L,
            displayName = "IMG_EXT_DELETE.jpg",
            mimeType = "image/jpeg",
            sizeBytes = 4_096L,
            dateAddedSec = 1_700_001_000L,
            generationAdded = 70L,
            isPending = 0,
            createDiskFile = true
        )
        Stage3FakeMediaStoreProvider.addMediaRow(
            id = 9602L,
            displayName = "IMG_EXT_KEEP.jpg",
            mimeType = "image/jpeg",
            sizeBytes = 4_096L,
            dateAddedSec = 1_700_001_010L,
            generationAdded = 71L,
            isPending = 0,
            createDiskFile = true
        )

        val itemToDelete = createSampleItem(
            id = "item_ext_delete",
            sourceUri = "content://media/external/images/media/9601",
            displayName = "IMG_EXT_DELETE.jpg",
            mimeType = "image/jpeg",
            category = BackupCategory.PHOTO.name,
            status = JobStatus.COMPLETED,
            sizeBytes = 4_096L
        )
        val itemToKeep = createSampleItem(
            id = "item_ext_keep",
            sourceUri = "content://media/external/images/media/9602",
            displayName = "IMG_EXT_KEEP.jpg",
            mimeType = "image/jpeg",
            category = BackupCategory.PHOTO.name,
            status = JobStatus.COMPLETED,
            sizeBytes = 4_096L
        )
        db.backupDao().upsertItem(itemToDelete)
        db.backupDao().upsertItem(itemToKeep)

        val vmStore = androidx.lifecycle.ViewModelStore()
        val vm = androidx.lifecycle.ViewModelProvider(
            vmStore,
            object : androidx.lifecycle.ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
                    return MainBackupViewModel(context as Application) as T
                }
            }
        )[MainBackupViewModel::class.java]
        try {
            delay(250L)
            assertFalse(itemToDelete.id in vm.missingLocalItemIds.value)
            assertFalse(itemToKeep.id in vm.missingLocalItemIds.value)

            // Simulate user adding a new file and deleting IMG_EXT_DELETE.jpg outside the app
            Stage3FakeMediaStoreProvider.removeMediaRow(9601L, deleteDiskFile = true)
            Stage3FakeMediaStoreProvider.addMediaRow(
                id = 9603L,
                displayName = "IMG_EXT_ADDED.jpg",
                mimeType = "image/jpeg",
                sizeBytes = 5_120L,
                dateAddedSec = 1_700_001_200L,
                generationAdded = 72L,
                isPending = 0,
                createDiskFile = true
            )
            scanner.notifyMediaStoreChanged(Uri.parse("content://media/external/images/media/9603"))

            // Return to app while observer tick & forced refresh may race
            vm.onAppResumedFromBackground()
            vm.refreshDeviceGalleryItems(force = true)

            val deadline = System.currentTimeMillis() + 4_000L
            while ((itemToDelete.id !in vm.missingLocalItemIds.value ||
                    vm.deviceMediaCandidates.value.none { it.displayName == "IMG_EXT_ADDED.jpg" }) &&
                System.currentTimeMillis() < deadline
            ) {
                delay(40L)
            }

            assertTrue(
                "Externally deleted file must transition cleanly from Lokal+Cloud to Cloud Only",
                itemToDelete.id in vm.missingLocalItemIds.value
            )
            assertFalse(
                "Existing local file must stay Lokal+Cloud",
                itemToKeep.id in vm.missingLocalItemIds.value
            )
            assertTrue(
                "Externally added file must appear in collection device candidates",
                vm.deviceMediaCandidates.value.any { it.displayName == "IMG_EXT_ADDED.jpg" }
            )

            // Also ensure enqueueSelectedUris executes off Main Thread and persists the added file cleanly
            val newFileUri = Uri.parse("content://media/external/images/media/9603")
            vm.enqueueSelectedUris(listOf(newFileUri))
            val enqueueDeadline = System.currentTimeMillis() + 3_000L
            while (db.backupDao().getAllItemsSnapshot().none { it.displayName == "IMG_EXT_ADDED.jpg" } &&
                System.currentTimeMillis() < enqueueDeadline
            ) {
                delay(40L)
            }
            assertTrue(
                "Added external file must be enqueued cleanly via Dispatchers.IO",
                db.backupDao().getAllItemsSnapshot().any { it.displayName == "IMG_EXT_ADDED.jpg" }
            )
        } finally {
            vmStore.clear()
        }
    }

    @Test
    fun `MicroSD local file with stale sourceUri still opens locally without forcing Telegram download`() = runBlocking {
        val sdVol = "9c33-6bbd"
        val liveSdId = 9701L
        val fileName = "microsd_local_photo.jpg"
        val fileSize = 6_144L
        Stage3FakeMediaStoreProvider.addMediaRow(
            id = liveSdId,
            displayName = fileName,
            mimeType = "image/jpeg",
            sizeBytes = fileSize,
            dateAddedSec = 1_700_000_800L,
            generationAdded = 70L,
            isPending = 0,
            createDiskFile = true,
            volumeName = sdVol
        )

        orchestrator.externalVolumeNamesProvider = { setOf("external_primary", sdVol) }
        try {
            val staleSdPathItem = createSampleItem(
                id = "item_microsd_stale",
                sourceUri = "file:///storage/9C33-6BBD/DCIM/$fileName",
                displayName = fileName,
                mimeType = "image/jpeg",
                category = BackupCategory.PHOTO.name,
                status = JobStatus.COMPLETED,
                sizeBytes = fileSize
            )
            db.backupDao().upsertItem(staleSdPathItem)

            assertTrue(
                "MicroSD file present on removable volume must report local present",
                orchestrator.isOriginalLocalFilePresent(staleSdPathItem)
            )

            // No Telegram bot token is configured in tokenStore, so any fallback to cloud download would fail!
            val prepResult = orchestrator.prepareItemForPreviewOrOpen(staleSdPathItem, isUserInteractive = true)
            assertTrue(
                "MicroSD local file must open directly without downloading from Telegram: ${prepResult.exceptionOrNull()}",
                prepResult.isSuccess
            )
            val prepared = prepResult.getOrThrow()
            assertFalse("MicroSD file must NOT be marked as streamed from Telegram", prepared.isStreamedFromTelegram)
            assertEquals("content", prepared.uri.scheme)
            assertTrue(
                "Resolved URI should point to live MicroSD MediaStore entry ($liveSdId): ${prepared.uri}",
                prepared.uri.toString().contains(sdVol) && prepared.uri.toString().endsWith("/$liveSdId")
            )
            assertEquals(
                "Room sourceUri should heal to live readable MicroSD URI",
                prepared.uri.toString(),
                db.backupDao().getItemById(staleSdPathItem.id)?.sourceUri
            )

            // Deleting the file from the MicroSD volume must transition local presence to false
            Stage3FakeMediaStoreProvider.removeMediaRow(liveSdId, deleteDiskFile = true)
            assertFalse(
                "Deleted MicroSD file must report local absent",
                orchestrator.isOriginalLocalFilePresent(db.backupDao().getItemById(staleSdPathItem.id)!!)
            )
        } finally {
            orchestrator.externalVolumeNamesProvider = null
        }
    }

    @Test
    fun `progressive session sparse byte-range unblocks tail moov read immediately before linear completion`() {
        val totalLen = 2L * 1024L * 1024L
        val partFile = File(tempRootDir, "sparse_mp4_part_001.bin").apply { delete() }
        val slot = ProgressiveMediaPartSlot(
            partIndex = 1,
            startOffset = 0L,
            partSizeBytes = totalLen,
            file = partFile
        )
        val seekRequests = java.util.Collections.synchronizedList(mutableListOf<Long>())
        val session = ProgressiveMediaSession(
            itemId = "vid_moov_tail",
            totalBytes = totalLen,
            slots = listOf(slot),
            onSeekByteOffsetRequested = { offset -> seekRequests.add(offset) }
        )

        // Write chunk 0 [0, 256 KB) and tail chunk [1.5 MB, 2.0 MB) sparsely on disk
        val tailStart = 1536L * 1024L
        java.io.RandomAccessFile(partFile, "rw").use { raf ->
            raf.seek(0L)
            raf.write(ByteArray(256 * 1024) { 0x11 })
            raf.seek(tailStart)
            raf.write(ByteArray(512 * 1024) { 0x22 })
        }
        session.onPartRangeFlushed(1, 0L, 256L * 1024L)
        session.onPartRangeFlushed(1, tailStart, totalLen)

        // Grey seekbar stays strictly contiguous from byte 0 (256 KB), not inflated to 100%!
        assertEquals(256L * 1024L, session.currentContiguousAvailableBytes())
        assertTrue("Head offset 0 must be buffered", session.isOffsetBuffered(0L))
        assertTrue("Tail moov offset must be buffered immediately", session.isOffsetBuffered(tailStart + 64L))
        assertFalse("Unwritten middle hole must NOT report buffered", session.isOffsetBuffered(512L * 1024L))

        val target = session.awaitReadableTarget(tailStart + 64L)
        assertNotNull("Tail moov read target must return immediately without blocking", target)
        assertEquals(tailStart + 64L, target!!.fileOffset)

        // Single-part seek hints must also fire across different buckets within the same part
        session.requestSeekHint(512L * 1024L)
        session.requestSeekHint(900L * 1024L)
        assertEquals(listOf(512L * 1024L, 900L * 1024L), seekRequests)
    }

    @Test
    fun `downloadFileByIdStreaming fetches tail moov range in parallel before middle sequential chunks complete`() = runBlocking {
        val fileSize = 1_600_000
        val payload = ByteArray(fileSize) { idx -> (idx % 251).toByte() }
        val rangeRequests = java.util.Collections.synchronizedList(mutableListOf<String>())
        val tailFlushedGate = kotlinx.coroutines.CompletableDeferred<LongRange>()
        val allowMiddleChunks = kotlinx.coroutines.CompletableDeferred<Unit>()
        val tailStartExpected = 1_048_576L // Chunk 0..3 = 4 * 256 KiB = 1 MiB, last chunk >= 1 MiB

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            if (path.contains("getFile")) {
                val json = """{"ok":true,"result":{"file_id":"f_mp4","file_path":"vid.mp4","file_size":$fileSize}}""".toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, json.size.toLong())
                exchange.responseBody.use { it.write(json) }
                return@createContext
            }
            val rangeHdr = exchange.requestHeaders.getFirst("Range").orEmpty()
            rangeRequests.add(rangeHdr)
            val nums = rangeHdr.removePrefix("bytes=").split("-")
            val start = nums[0].toInt()
            val end = nums[1].toInt().coerceAtMost(fileSize - 1)
            // Delay chunk 1 (middle sequential chunk) briefly until tail chunk has arrived so test proves parallel tail arrival!
            if (start == 256 * 1024 && !allowMiddleChunks.isCompleted) {
                runCatching { kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeoutOrNull(1500L) { allowMiddleChunks.await() } } }
            }
            val slice = payload.copyOfRange(start, end + 1)
            exchange.responseHeaders.add("Content-Range", "bytes $start-$end/$fileSize")
            exchange.sendResponseHeaders(206, slice.size.toLong())
            exchange.responseBody.use { it.write(slice) }
        }
        server.start()
        val baseUrl = "http://127.0.0.1:${server.address.port}"
        try {
            val client = object : TelegramBackupClient() {
                override fun buildBotUrl(token: String, method: String): String = "$baseUrl/bot$token/$method"
                override fun buildFileDownloadUrl(token: String, filePath: String): String = "$baseUrl/file/$filePath"
            }
            val outFile = File(tempRootDir, "stream_tail_test.mp4")
            val dlJob = async {
                client.downloadFileByIdStreaming(
                    token = "tok",
                    fileId = "f_mp4",
                    destinationFile = outFile,
                    prefetchTailForHeader = true,
                    onRangeFlushed = { s, e ->
                        if (s >= tailStartExpected && !tailFlushedGate.isCompleted) {
                            tailFlushedGate.complete(s until e)
                        }
                    }
                )
            }

            val tailRange = kotlinx.coroutines.withTimeout(3_000L) { tailFlushedGate.await() }
            assertEquals("Tail chunk must reach EOF for moov atom", fileSize.toLong(), tailRange.last + 1L)
            assertTrue("Streaming download must still be finishing middle chunks when tail moov arrives", dlJob.isActive)
            allowMiddleChunks.complete(Unit)

            val result = dlJob.await()
            assertTrue(result is com.example.network.TelegramApiResult.Success)
            assertTrue("Final assembled streaming MP4 must match byte-for-byte", payload.contentEquals(outFile.readBytes()))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `video buffering UI distinguishes initial loading from plain mid-playback spinner and removes fake 10s label`() {
        val streamUri = Uri.parse("tgstream://preview/vid_buf_test")
        val videoItem = createSampleItem(
            id = "vid_buf_test",
            sourceUri = "deleted_local://screen_rec.mp4",
            displayName = "screen_rec.mp4",
            mimeType = "video/mp4",
            category = BackupCategory.VIDEO.name,
            status = JobStatus.COMPLETED,
            sizeBytes = 18_490_000L
        )

        var hasStartedPlayback by mutableStateOf(false)
        val bufferingState = InAppMediaPreviewState(
            item = videoItem,
            mediaUri = streamUri,
            isVideo = true,
            isAudio = false,
            isLoading = false,
            isBuffering = true,
            bufferedBytes = 8_875_200L,
            bufferedFraction = 0.48f,
            bufferedDurationSeconds = 10,
            requiredBufferSeconds = 10,
            isCompleted = false
        )

        composeTestRule.setContent {
            TelegramAutoBackupTheme {
                androidx.compose.runtime.key(hasStartedPlayback) {
                    InAppVideoPlayerWithControls(
                        state = bufferingState,
                        initialDurationMs = 0L,
                        initialHasPlaybackStarted = hasStartedPlayback
                    )
                }
            }
        }

        // 1. Initial buffering: shows initial loading card with real %, NO fake "10/10 dtk", NO mid-playback plain spinner
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("video_inline_buffering_indicator").assertIsDisplayed()
        composeTestRule.onNodeWithTag("video_mid_buffering_spinner").assertDoesNotExist()
        composeTestRule.onNodeWithText("10/10", substring = true).assertDoesNotExist()
        composeTestRule.onNodeWithText("Memuat vidio (48%)", substring = true).assertIsDisplayed()
        composeTestRule.onNodeWithTag("text_video_play_state").assertTextContains("Memuat (48%)", substring = true)

        // 2. Mid-playback rebuffering (after playback started): ONLY plain spinner, NO initial card & NO buffering text!
        composeTestRule.runOnUiThread {
            hasStartedPlayback = true
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("video_mid_buffering_spinner").assertIsDisplayed()
        composeTestRule.onNodeWithTag("video_inline_buffering_indicator").assertDoesNotExist()
        composeTestRule.onNodeWithText("Buffering vidio", substring = true).assertDoesNotExist()
        composeTestRule.onNodeWithText("10/10", substring = true).assertDoesNotExist()
    }

    @Test
    fun `batch missing local verification flags cloud-only items rapidly and preloads from startup cache`() = runBlocking {
        // Seed 50 live local files + 100 deleted Cloud-Only MediaStore items
        val items = ArrayList<BackupItemEntity>(150)
        for (i in 1..50) {
            val mediaId = 9800L + i
            Stage3FakeMediaStoreProvider.addMediaRow(
                id = mediaId,
                displayName = "LOCAL_$i.jpg",
                mimeType = "image/jpeg",
                sizeBytes = 4_096L,
                dateAddedSec = 1_700_000_000L + i,
                generationAdded = i.toLong(),
                isPending = 0,
                createDiskFile = true
            )
            items.add(
                createSampleItem(
                    id = "local_ok_$i",
                    sourceUri = "content://media/external/images/media/$mediaId",
                    displayName = "LOCAL_$i.jpg",
                    mimeType = "image/jpeg",
                    category = BackupCategory.PHOTO.name,
                    status = JobStatus.COMPLETED,
                    sizeBytes = 4_096L
                )
            )
        }
        val expectedMissingIds = HashSet<String>(100)
        for (i in 1..100) {
            val missingMediaId = 99000L + i
            val id = "cloud_only_$i"
            expectedMissingIds.add(id)
            items.add(
                createSampleItem(
                    id = id,
                    sourceUri = "content://media/external/images/media/$missingMediaId",
                    displayName = "CLOUD_$i.jpg",
                    mimeType = "image/jpeg",
                    category = BackupCategory.PHOTO.name,
                    status = JobStatus.COMPLETED,
                    sizeBytes = 8_192L
                )
            )
        }
        db.backupDao().upsertItemsBatch(items)

        val vm1 = createManagedViewModel()
        val startMs = System.currentTimeMillis()
        val deadline = startMs + 3_000L
        while (vm1.missingLocalItemIds.value.size < expectedMissingIds.size && System.currentTimeMillis() < deadline) {
            delay(20L)
        }
        assertEquals(
            "All 100 missing MediaStore items must be flagged Cloud Only immediately in batch",
            expectedMissingIds,
            vm1.missingLocalItemIds.value
        )

        // Second ViewModel instance (simulating app relaunch) must preload cached Cloud-Only IDs immediately
        val vm2 = createManagedViewModel()
        val cacheDeadline = System.currentTimeMillis() + 500L
        while (vm2.missingLocalItemIds.value.isEmpty() && System.currentTimeMillis() < cacheDeadline) {
            delay(10L)
        }
        assertEquals(
            "Startup cache must immediately restore all Cloud-Only IDs on relaunch",
            expectedMissingIds,
            vm2.missingLocalItemIds.value
        )
    }

    private fun createSampleItem(
        id: String,
        sourceUri: String,
        displayName: String,
        mimeType: String,
        category: String,
        status: JobStatus,
        sizeBytes: Long
    ): BackupItemEntity {
        val now = System.currentTimeMillis()
        return BackupItemEntity(
            id = id,
            sourceUri = sourceUri,
            displayName = displayName,
            mimeType = mimeType,
            category = category,
            sizeBytes = sizeBytes,
            sha256 = "sha_$id",
            status = status.name,
            totalParts = 1,
            uploadedParts = if (status == JobStatus.COMPLETED) 1 else 0,
            uploadedBytes = if (status == JobStatus.COMPLETED) sizeBytes else 0L,
            botId = 101L,
            targetChatId = chatId,
            createdAt = now,
            updatedAt = now,
            backedUpAt = if (status == JobStatus.COMPLETED) now else null
        )
    }
}
