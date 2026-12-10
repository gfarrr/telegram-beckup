package com.example

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.backup.BackupAndRestoreOrchestrator
import com.example.backup.MediaDetectionAndScanner
import com.example.data.db.ActivityLogEntity
import com.example.data.db.BackupCategory
import com.example.data.db.BackupDatabase
import com.example.data.db.BackupItemEntity
import com.example.data.db.JobStatus
import com.example.data.db.SystemDiagnosticEntity
import com.example.data.prefs.AppPreferencesRepository
import com.example.data.prefs.NetworkPolicyMode
import com.example.data.prefs.UploadSpeedMode
import com.example.logging.ActivityLogger
import com.example.network.NetworkPolicyManager
import com.example.security.SecureTokenStore
import com.example.ui.MainBackupViewModel
import com.example.ui.screens.ActivityAndQueueScreen
import com.example.ui.theme.TelegramAutoBackupTheme
import com.example.worker.BackupSyncWorker
import com.example.worker.SystemDiagnosticTracker
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ActivityClearHistoryTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var context: Context
    private lateinit var db: BackupDatabase
    private lateinit var prefs: AppPreferencesRepository
    private lateinit var tokenStore: SecureTokenStore
    private lateinit var logger: ActivityLogger
    private lateinit var orchestrator: BackupAndRestoreOrchestrator
    private lateinit var scanner: MediaDetectionAndScanner
    private lateinit var tempRootDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        BackupSyncWorker.getWorkManagerSafe(context)
        BackupSyncWorker.resetSchedulerStateForTesting(context)
        SystemDiagnosticTracker.clearAll()

        tempRootDir = File(context.cacheDir, "activity_clear_test_${System.nanoTime()}").apply { mkdirs() }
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
            prefs.setNetworkPolicy(NetworkPolicyMode.WIFI_AND_CELLULAR)
            prefs.setUploadSpeedMode(UploadSpeedMode.CEPAT)
        }
        val fakeBackupClient = Stage3FakeTelegramBackupClient()
        val fakeLoggingClient = Stage3FakeTelegramLoggingClient()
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
        ServiceLocator.setTestOverrides(
            dao = db.backupDao(),
            preferences = prefs,
            orchestrator = orchestrator,
            mediaScanner = scanner
        )
    }

    @After
    fun tearDown() {
        scanner.stopContinuousBackgroundWatch()
        BackupSyncWorker.resetSchedulerStateForTesting(context)
        ServiceLocator.clearTestOverrides()
        SystemDiagnosticTracker.clearAll()
        db.close()
        tempRootDir.deleteRecursively()
    }

    @Test
    fun `filterItemsForTransferActivity bounds completed history and respects clear watermark`() {
        val baseTs = 1_700_000_000_000L
        val completed = (1..140).map { idx ->
            sampleItem(
                id = "c_$idx",
                status = JobStatus.COMPLETED,
                updatedAt = baseTs + idx * 1_000L,
                backedUpAt = baseTs + idx * 1_000L
            )
        }
        val queued = sampleItem(id = "q_1", status = JobStatus.QUEUED, updatedAt = baseTs)
        val failed = sampleItem(id = "f_1", status = JobStatus.FAILED, updatedAt = baseTs + 50_000L)

        val initialFiltered = MainBackupViewModel.filterItemsForTransferActivity(
            items = completed + queued + failed
        )
        val filteredCompleted = initialFiltered.filter { it.status == JobStatus.COMPLETED.name }
        assertEquals(100, filteredCompleted.size)
        assertTrue(filteredCompleted.any { it.id == "c_140" })
        assertFalse(filteredCompleted.any { it.id == "c_1" })
        assertTrue(initialFiltered.any { it.id == "q_1" })
        assertTrue(initialFiltered.any { it.id == "f_1" })

        val clearedAt = baseTs + 140_000L
        val newCompleted = sampleItem(
            id = "c_141",
            status = JobStatus.COMPLETED,
            updatedAt = clearedAt + 5_000L,
            backedUpAt = clearedAt + 5_000L
        )
        val afterClear = MainBackupViewModel.filterItemsForTransferActivity(
            items = completed + queued + failed + newCompleted,
            clearedBeforeMillis = clearedAt
        )
        assertTrue(afterClear.any { it.id == "q_1" })
        assertTrue(afterClear.any { it.id == "c_141" })
        assertFalse(afterClear.any { it.id == "c_140" })
        assertFalse(afterClear.any { it.id == "f_1" })
    }

    @Test
    fun `clearTransferActivityHistory clears finished and failed items while preserving cloud Koleksi`() = runBlocking {
        val now = System.currentTimeMillis()
        val completed1 = sampleItem("comp_1", JobStatus.COMPLETED, now - 10_000L, now - 10_000L)
        val completed2 = sampleItem("comp_2", JobStatus.RESTORED, now - 5_000L, now - 5_000L)
        val failedDead = sampleItem("fail_1", JobStatus.FAILED, now - 3_000L, null)
        val queued = sampleItem("queue_1", JobStatus.QUEUED, now - 1_000L, null)

        db.backupDao().upsertItemsBatch(listOf(completed1, completed2, failedDead, queued))

        val vm = MainBackupViewModel(context as Application)
        val collectorJob = launch { vm.activityTransferItems.collect {} }

        awaitCondition(3_000L) { vm.activityTransferItems.value.size == 4 }
        assertEquals(4, vm.activityTransferItems.value.size)

        vm.clearTransferActivityHistory(onlyFailed = false)

        awaitCondition(3_000L) { vm.activityTransferItems.value.size == 1 }

        assertEquals(listOf("queue_1"), vm.activityTransferItems.value.map { it.id })
        // Cloud Koleksi must still contain both completed/restored records!
        val catalogItems = db.backupDao().observeCatalogItems().first()
        assertEquals(setOf("comp_1", "comp_2"), catalogItems.map { it.id }.toSet())
        // Dead failed row was removed from DB cleanly
        assertEquals(null, db.backupDao().getItemById("fail_1"))

        // A new completed item after clear must appear again
        val futureTs = System.currentTimeMillis() + 5_000L
        val newCompleted = sampleItem("comp_new", JobStatus.COMPLETED, futureTs, futureTs)
        db.backupDao().upsertItem(newCompleted)
        awaitCondition(3_000L) { vm.activityTransferItems.value.any { it.id == "comp_new" } }
        assertTrue(vm.activityTransferItems.value.any { it.id == "comp_new" })

        collectorJob.cancel()
    }

    @Test
    fun `clearLocalLogs and clearAllDiagnostics clear persisted and in-memory records cleanly`() = runBlocking {
        db.backupDao().insertLog(
            ActivityLogEntity(
                level = "INFO",
                category = "BACKUP",
                title = "Upload Selesai",
                message = "Berhasil mengunggah file",
                createdAt = System.currentTimeMillis()
            )
        )
        SystemDiagnosticTracker.record(
            context = context,
            eventType = "WORK_SCHEDULED",
            componentName = "Test",
            status = "OK",
            details = "Scheduled"
        )
        db.backupDao().insertDiagnostic(
            SystemDiagnosticEntity(
                eventType = "WORK_SCHEDULED",
                componentName = "Test",
                status = "OK",
                details = "Scheduled",
                timestampMillis = System.currentTimeMillis()
            )
        )

        val vm = MainBackupViewModel(context as Application)
        val logJob = launch { vm.recentLogs.collect {} }
        val diagJob = launch { vm.systemDiagnostics.collect {} }

        awaitCondition(3_000L) { vm.recentLogs.value.isNotEmpty() && vm.systemDiagnostics.value.isNotEmpty() }
        assertTrue(vm.recentLogs.value.isNotEmpty())
        assertTrue(vm.systemDiagnostics.value.isNotEmpty())

        vm.clearLocalLogs()
        vm.clearAllDiagnostics()

        awaitCondition(3_000L) { vm.recentLogs.value.isEmpty() && vm.systemDiagnostics.value.isEmpty() }

        assertTrue(vm.recentLogs.value.isEmpty())
        assertTrue(vm.systemDiagnostics.value.isEmpty())
        assertTrue(SystemDiagnosticTracker.recordedEvents.isEmpty())

        logJob.cancel()
        diagJob.cancel()
    }

    @Test
    fun `ActivityAndQueueScreen exposes clear actions on Aktivitas, Log, and Diagnostik tabs`() {
        val now = System.currentTimeMillis()
        val completed = sampleItem("ui_comp_1", JobStatus.COMPLETED, now, now)
        val failed = sampleItem("ui_fail_1", JobStatus.FAILED, now, null)
        var clearedAll = 0
        var clearedFailedOnly = 0
        var dismissedId: String? = null
        var clearedLogs = 0
        var clearedDiag = 0

        composeTestRule.setContent {
            TelegramAutoBackupTheme(themeMode = "DARK") {
                ActivityAndQueueScreen(
                    allItems = listOf(completed, failed),
                    logs = listOf(
                        ActivityLogEntity(
                            id = 1L,
                            level = "INFO",
                            category = "BACKUP",
                            title = "Log 1",
                            message = "Detail 1",
                            createdAt = now
                        )
                    ),
                    systemDiagnostics = listOf(
                        SystemDiagnosticEntity(
                            id = 1L,
                            eventType = "WORK_SCHEDULED",
                            componentName = "Worker",
                            status = "OK",
                            details = "Ready",
                            timestampMillis = now
                        )
                    ),
                    onRetryJob = {},
                    onCancelJob = {},
                    onFlushLogsToTelegram = {},
                    onClearLogs = { clearedLogs++ },
                    onClearDiagnostics = { clearedDiag++ },
                    onClearActivityHistory = { onlyFailed ->
                        if (onlyFailed) clearedFailedOnly++ else clearedAll++
                    },
                    onDismissActivityItem = { dismissedId = it.id },
                    onItemClick = {}
                )
            }
        }

        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("btn_clear_activity_history").assertIsDisplayed().performClick()
        assertEquals(1, clearedAll)

        composeTestRule.onNodeWithTag("transfer_filter_failed").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("btn_clear_activity_history").assertIsDisplayed().performClick()
        assertEquals(1, clearedFailedOnly)

        composeTestRule.onNodeWithTag("btn_dismiss_ui_fail_1").performScrollTo().assertIsDisplayed().performClick()
        assertEquals("ui_fail_1", dismissedId)

        composeTestRule.onNodeWithTag("activity_subtab_1").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("btn_clear_logs").assertIsDisplayed().performClick()
        assertEquals(1, clearedLogs)

        composeTestRule.onNodeWithTag("activity_subtab_2").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("btn_clear_diagnostics").assertIsDisplayed().performClick()
        assertEquals(1, clearedDiag)
    }

    private suspend fun awaitCondition(timeoutMs: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            delay(25L)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private fun sampleItem(
        id: String,
        status: JobStatus,
        updatedAt: Long,
        backedUpAt: Long? = null
    ): BackupItemEntity = BackupItemEntity(
        id = id,
        sourceUri = "content://media/external/images/media/$id",
        displayName = "$id.jpg",
        mimeType = "image/jpeg",
        category = BackupCategory.PHOTO.name,
        sizeBytes = 2_048L,
        sha256 = "sha_$id",
        status = status.name,
        totalParts = 1,
        uploadedParts = if (status == JobStatus.COMPLETED || status == JobStatus.RESTORED) 1 else 0,
        uploadedBytes = if (status == JobStatus.COMPLETED || status == JobStatus.RESTORED) 2_048L else 0L,
        botId = 101L,
        targetChatId = 999L,
        createdAt = updatedAt - 500L,
        updatedAt = updatedAt,
        backedUpAt = backedUpAt,
        lastError = if (status == JobStatus.FAILED) "File sumber sudah dihapus." else null
    )
}
