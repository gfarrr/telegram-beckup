package com.example

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.provider.MediaStore
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.example.backup.BackupAndRestoreOrchestrator
import com.example.backup.IntegrityChecker
import com.example.backup.MediaDetectionAndScanner
import com.example.data.db.BackupDatabase
import com.example.data.db.BackupItemEntity
import com.example.data.db.JobStatus
import com.example.data.prefs.AppPreferencesRepository
import com.example.data.prefs.NetworkPolicyMode
import com.example.data.prefs.UploadSpeedMode
import com.example.logging.ActivityLogger
import com.example.network.NetworkPolicyManager
import com.example.network.PairingStepResult
import com.example.network.TelegramChatInfo
import com.example.network.TelegramPairingManager
import com.example.security.SecureTokenStore
import com.example.worker.BackupForegroundService
import com.example.worker.BackupSyncWorker
import com.example.worker.BootRecoveryReceiver
import com.example.worker.SystemDiagnosticTracker
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
class AutoRecoveryNotificationTest {

    private lateinit var context: Context
    private lateinit var db: BackupDatabase
    private lateinit var tokenStore: SecureTokenStore
    private lateinit var prefs: AppPreferencesRepository
    private lateinit var fakeBackupClient: Stage5FakeTelegramBackupClient
    private lateinit var fakeLoggingClient: Stage5FakeTelegramLoggingClient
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
        BackupForegroundService.resetDiagnosticsForTesting()
        BackupSyncWorker.resetSchedulerTrackingForTesting(context)
        SystemDiagnosticTracker.clearAll()

        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val shadowCm = shadowOf(cm)
        val activeNetwork = cm.activeNetwork
        if (activeNetwork != null) {
            val caps = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance()
            shadowOf(caps).apply {
                addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            }
            shadowCm.setNetworkCapabilities(activeNetwork, caps)
        }

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        shadowOf(nm).setNotificationsEnabled(true)

        tempDir = File(context.cacheDir, "auto_recovery_test_${System.nanoTime()}").apply { mkdirs() }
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
        }

        fakeBackupClient = Stage5FakeTelegramBackupClient().apply {
            reachableChatIds[backupChatId] = TelegramChatInfo(backupChatId, "private", "BackupVault", "gfar_owner")
        }
        fakeLoggingClient = Stage5FakeTelegramLoggingClient()
        val pairing = TelegramPairingManager(tokenStore, fakeBackupClient, fakeLoggingClient)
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

        ServiceLocator.setTestOverrides(
            dao = db.backupDao(),
            preferences = prefs,
            orchestrator = orchestrator,
            mediaScanner = scanner
        )

        runBlocking {
            val res = pairing.verifyConfiguredTarget(validBackupToken, backupChatId.toString(), isForBackupBot = true)
            assertTrue(res is PairingStepResult.TargetVerifiedSuccess)
        }
    }

    @After
    fun tearDown() {
        scanner.stopContinuousBackgroundWatch()
        ServiceLocator.clearTestOverrides()
        BackupForegroundService.resetDiagnosticsForTesting()
        BackupSyncWorker.resetSchedulerTrackingForTesting(context)
        db.close()
        tokenStore.clearBackupBotConfig()
        tokenStore.clearLoggingBotConfig()
        tempDir.deleteRecursively()
    }

    @Test
    fun transientAutoRecoveryNotification_postsSilentlyWithTimeout_andRespectsCooldownAndPermissions() {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val firstPosted = BackupForegroundService.postTransientAutoRecoveryNotification(
            context = context,
            triggerSource = "PERIODIC_30M",
            content = "Aplikasi tetap hidup & memantau antrean.",
            recoveredCount = 0,
            pendingCount = 2,
            bypassCooldown = false
        )
        assertTrue(firstPosted)

        val shadowNm = shadowOf(nm)
        val postedNotification = shadowNm.getNotification(BackupForegroundService.RECOVERY_NOTIFICATION_ID)
        assertNotNull("Transient recovery notification must be posted", postedNotification)
        assertEquals(
            BackupForegroundService.TRANSIENT_RECOVERY_TIMEOUT_MS,
            postedNotification.timeoutAfter
        )
        assertEquals(0, postedNotification.flags and Notification.FLAG_ONGOING_EVENT)
        assertTrue((postedNotification.flags and Notification.FLAG_AUTO_CANCEL) != 0)
        assertNotNull(nm.getNotificationChannel(BackupForegroundService.RECOVERY_CHANNEL_ID))

        // Routine call immediately after must be suppressed by cooldown
        val secondRoutinePosted = BackupForegroundService.postTransientAutoRecoveryNotification(
            context = context,
            triggerSource = "PERIODIC_30M",
            content = "Pengecekan berulang dalam cooldown.",
            bypassCooldown = false
        )
        assertFalse("Routine notification within cooldown must be throttled", secondRoutinePosted)

        // Critical recovery (bypassCooldown = true) must post even inside cooldown window
        val bypassPosted = BackupForegroundService.postTransientAutoRecoveryNotification(
            context = context,
            triggerSource = "START_STICKY_PROCESS_RESTART",
            content = "Proses hidup kembali di latar belakang.",
            recoveredCount = 1,
            bypassCooldown = true
        )
        assertTrue("Critical recovery notification must bypass cooldown", bypassPosted)

        // When OS notifications are disabled, must return false cleanly without crashing
        shadowNm.setNotificationsEnabled(false)
        val disabledPosted = BackupForegroundService.postTransientAutoRecoveryNotification(
            context = context,
            triggerSource = "OS_PERM_TEST",
            content = "Izin dimatikan",
            bypassCooldown = true
        )
        assertFalse(disabledPosted)

        // When Auto Backup is OFF, must not post
        shadowNm.setNotificationsEnabled(true)
        runBlocking { prefs.setAutoBackupEnabled(false) }
        val autoOffPosted = BackupForegroundService.postTransientAutoRecoveryNotification(
            context = context,
            triggerSource = "AUTO_OFF_TEST",
            content = "Auto backup nonaktif",
            bypassCooldown = true
        )
        assertFalse(autoOffPosted)
    }

    @Test
    fun periodicReconciliation_autoHealsStaleFailedRetryableItems_andPostsTransientRecoveryNotification() = runBlocking {
        val file = File(tempDir, "stale_retryable_photo.jpg").apply {
            writeBytes(ByteArray(10_240) { (it % 211).toByte() })
        }
        val sha = IntegrityChecker.computeFileSha256(file)
        val botCfg = tokenStore.getBackupBotConfig()!!
        val oldUpdatedAt = System.currentTimeMillis() - 40 * 60_000L

        val staleFailedItem = BackupItemEntity(
            id = "stale_failed_item_1",
            sourceUri = Uri.fromFile(file).toString(),
            displayName = file.name,
            mimeType = "image/jpeg",
            category = "PHOTO",
            sizeBytes = file.length(),
            sha256 = sha,
            status = JobStatus.FAILED_RETRYABLE.name,
            retryCount = UploadSpeedMode.CEPAT.maxRetryAttempts,
            nextRetryAt = null,
            lastError = "Timeout malam hari",
            errorPermanent = false,
            totalParts = 1,
            uploadedParts = 0,
            uploadedBytes = 0L,
            botId = botCfg.effectiveBotId,
            targetChatId = botCfg.verifiedChatId,
            createdAt = oldUpdatedAt - 60_000L,
            updatedAt = oldUpdatedAt,
            backedUpAt = null
        )
        db.backupDao().upsertItem(staleFailedItem)

        val result = BackupSyncWorker.executePeriodicReconciliationWorkerPass(
            context = context,
            workId = "periodic-auto-heal-test",
            runAttemptCount = 0,
            triggerSource = "PERIODIC_30M",
            runUploadsInline = true
        )
        assertEquals(ListenableWorker.Result.success(), result)

        val healedItem = db.backupDao().getItemById(staleFailedItem.id)!!
        assertEquals(
            "Stale FAILED_RETRYABLE item must automatically recover and complete upload",
            JobStatus.COMPLETED.name,
            healedItem.status
        )

        assertTrue(
            "Periodic reconciliation recovery pass must emit transient recovery notification",
            BackupForegroundService.recordedRecoveryNotifications.any {
                it.triggerSource == "PERIODIC_30M" && it.recoveredCount >= 1 && it.postedToOs
            }
        )
    }

    @Test
    fun stickyServiceRestartAndBootReceiver_emitTransientRecoveryNotification() = runBlocking {
        val controller = Robolectric.buildService(BackupForegroundService::class.java, null)
        val service = controller.create().startCommand(0, 91).get()
        service.awaitQueueExecutionForTesting()
        controller.destroy()

        assertTrue(
            "START_STICKY null-intent restart must post transient recovery notification",
            BackupForegroundService.recordedRecoveryNotifications.any {
                it.triggerSource == "START_STICKY_PROCESS_RESTART" && it.postedToOs
            }
        )

        BackupForegroundService.clearRecordedNotifications()
        val receiver = BootRecoveryReceiver()
        receiver.onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        delay(80L)

        assertTrue(
            "BootRecoveryReceiver must post transient recovery notification when autoBackupEnabled=true",
            BackupForegroundService.recordedRecoveryNotifications.any {
                it.triggerSource.contains("BOOT_COMPLETED") && it.postedToOs
            }
        )
    }

    @Test
    fun mediaEventPass_runsInlineUploadImmediatelyAndInvokesForegroundHookWithoutSecondHop() = runBlocking {
        Stage3FakeMediaStoreProvider.reset(tempDir)
        Robolectric.setupContentProvider(Stage3FakeMediaStoreProvider::class.java, "media")
        prefs.setCategoryEnabled(photos = true, videos = false, documents = false)
        prefs.resetMediaStoreCheckpoint("external_primary")
        scanner.customMediaStoreVersionProvider = { "v_fast_1" }

        Stage3FakeMediaStoreProvider.addMediaRow(
            id = 9100L,
            displayName = "fast_capture_9100.jpg",
            mimeType = "image/jpeg",
            sizeBytes = 6144L,
            dateAddedSec = System.currentTimeMillis() / 1000L,
            generationAdded = 91L,
            isPending = 0,
            createDiskFile = true
        )

        var foregroundHookCalled = false
        val result = BackupSyncWorker.executeMediaEventWorkerPass(
            context = context,
            workId = "fast-inline-media-trigger",
            runAttemptCount = 0,
            triggeredUris = listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI),
            triggerSource = "CONTENT_URI_TRIGGER",
            isContentUriTriggerWork = true,
            runUploadsInline = true,
            onBeforeInlineUpload = {
                foregroundHookCalled = true
            }
        )
        assertEquals(ListenableWorker.Result.success(), result)
        assertTrue("Foreground upload promotion hook must run before inline upload", foregroundHookCalled)

        val item = db.backupDao().findAnyByUri("content://media/external/images/media/9100")
        assertNotNull("Newly captured media must be detected and inserted", item)
        assertEquals(
            "MediaContentTriggerWorker must upload new file inline immediately without waiting for deferred recovery job",
            JobStatus.COMPLETED.name,
            item?.status
        )
        assertTrue(
            "Upload completion notification must be posted right after inline upload",
            BackupForegroundService.recordedNotifications.any { it.isCompletion }
        )

        val wm = WorkManager.getInstance(context)
        val pendingRecovery = wm.getWorkInfosForUniqueWork(BackupSyncWorker.WORK_PENDING_RECOVERY)
            .get(5, TimeUnit.SECONDS)
        assertTrue(
            "No redundant WORK_PENDING_RECOVERY needed once inline upload drained runnable items",
            pendingRecovery.isEmpty() || pendingRecovery.none { it.state == WorkInfo.State.ENQUEUED }
        )
    }

    @Test
    fun immediateMediaScan_preemptsDelayedPendingFollowUp_andExpeditedGuardsBatteryChargingConstraints() = runBlocking {
        val wm = WorkManager.getInstance(context)

        // 1. Delayed IS_PENDING follow-up exists on WORK_MEDIA_IMMEDIATE_SCAN
        BackupSyncWorker.schedulePendingWriteFollowUpWork(
            context = context,
            attempt = 0,
            triggerSource = "IS_PENDING_FOLLOWUP"
        )
        val delayedInfos = wm.getWorkInfosForUniqueWork(BackupSyncWorker.WORK_MEDIA_IMMEDIATE_SCAN)
            .get(5, TimeUnit.SECONDS)
        assertEquals(1, delayedInfos.size)
        val delayedId = delayedInfos.first().id
        assertTrue(BackupSyncWorker.TAG_IS_PENDING_FOLLOWUP_DELAYED in delayedInfos.first().tags)

        // 2. A fresh file arrives -> enqueueMediaEventScan must replace the delayed timer with immediate expedited scan
        BackupSyncWorker.enqueueMediaEventScan(
            context = context,
            changedUris = listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI),
            triggerSource = "NEW_FILE_IMMEDIATE"
        )
        val immediateInfos = wm.getWorkInfosForUniqueWork(BackupSyncWorker.WORK_MEDIA_IMMEDIATE_SCAN)
            .get(5, TimeUnit.SECONDS)
        assertEquals(1, immediateInfos.size)
        assertEquals(WorkInfo.State.ENQUEUED, immediateInfos.first().state)
        assertNotEquals(
            "Immediate media scan must replace delayed IS_PENDING timer rather than waiting behind it",
            delayedId,
            immediateInfos.first().id
        )
        assertFalse(BackupSyncWorker.TAG_IS_PENDING_FOLLOWUP_DELAYED in immediateInfos.first().tags)

        // 3. When pauseOnLowBattery or requireCharging is enabled, enqueuePendingRecoveryWork must NOT crash WorkManager expedited validation
        prefs.setConstraints(requireCharging = true, pauseOnLowBattery = true)
        BackupSyncWorker.enqueuePendingRecoveryWork(
            context = context,
            triggerSource = "CONSTRAINT_SAFETY_CHECK"
        )
        val recoveryInfos = wm.getWorkInfosForUniqueWork(BackupSyncWorker.WORK_PENDING_RECOVERY)
            .get(5, TimeUnit.SECONDS)
        assertTrue(
            "WORK_PENDING_RECOVERY must enqueue cleanly without expedited IllegalArgumentException",
            recoveryInfos.any { it.state == WorkInfo.State.ENQUEUED }
        )
        assertTrue(recoveryInfos.first().constraints.requiresBatteryNotLow())
        assertTrue(recoveryInfos.first().constraints.requiresCharging())
        prefs.setConstraints(requireCharging = false, pauseOnLowBattery = false)
    }

    @Test
    fun stickyRestartEnqueuesMediaScan_andRecoveryPassUploadsMissedMedia_whileIdlePassesSuppressEmptyNotification() = runBlocking {
        // 1. Empty Room queue + START_STICKY process restart must enqueue WORK_MEDIA_IMMEDIATE_SCAN
        val controller = Robolectric.buildService(BackupForegroundService::class.java, null)
        val service = controller.create().startCommand(0, 105).get()
        service.awaitQueueExecutionForTesting()
        controller.destroy()

        val wm = WorkManager.getInstance(context)
        val mediaScanInfos = wm.getWorkInfosForUniqueWork(BackupSyncWorker.WORK_MEDIA_IMMEDIATE_SCAN)
            .get(5, TimeUnit.SECONDS)
        assertTrue(
            "START_STICKY restart must schedule immediate MediaStore scan even when queue was empty",
            mediaScanInfos.any {
                it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING
            }
        )

        // 2. Empty queue + no new files -> recovery & periodic passes must NOT post misleading idle Auto-Recovery notification
        Stage3FakeMediaStoreProvider.reset(tempDir)
        Robolectric.setupContentProvider(Stage3FakeMediaStoreProvider::class.java, "media")
        prefs.setCategoryEnabled(photos = true, videos = false, documents = false)
        prefs.resetMediaStoreCheckpoint("external_primary")
        scanner.customMediaStoreVersionProvider = { "v_rec_1" }

        BackupForegroundService.clearRecordedNotifications()
        val emptyRecoveryResult = BackupSyncWorker.executePendingRecoveryWorkerPass(
            context = context,
            workId = "empty-recovery-check",
            runAttemptCount = 0,
            triggerSource = "FGS_TIMEOUT"
        )
        assertEquals(ListenableWorker.Result.success(), emptyRecoveryResult)
        assertFalse(
            "Idle recovery pass with 0 discovered/recovered/pending files must not post Auto-Recovery notification",
            BackupForegroundService.recordedRecoveryNotifications.any { it.postedToOs }
        )

        BackupForegroundService.clearRecordedNotifications()
        val emptyPeriodicResult = BackupSyncWorker.executePeriodicReconciliationWorkerPass(
            context = context,
            workId = "empty-periodic-check",
            runAttemptCount = 0,
            triggerSource = "PERIODIC_30M",
            runUploadsInline = true
        )
        assertEquals(ListenableWorker.Result.success(), emptyPeriodicResult)
        assertFalse(
            "Idle periodic pass with 0 discovered/recovered/pending files must not post Auto-Recovery notification",
            BackupForegroundService.recordedRecoveryNotifications.any { it.postedToOs }
        )

        // 3. New media added while process asleep -> FGS_TIMEOUT recovery pass must discover & back it up immediately
        Stage3FakeMediaStoreProvider.addMediaRow(
            id = 9205L,
            displayName = "missed_while_killed_9205.jpg",
            mimeType = "image/jpeg",
            sizeBytes = 8192L,
            dateAddedSec = System.currentTimeMillis() / 1000L,
            generationAdded = 92L,
            isPending = 0,
            createDiskFile = true
        )
        BackupForegroundService.clearRecordedNotifications()
        val recoveryWithNewMedia = BackupSyncWorker.executePendingRecoveryWorkerPass(
            context = context,
            workId = "fgs-timeout-discovery-test",
            runAttemptCount = 0,
            triggerSource = "FGS_TIMEOUT"
        )
        assertEquals(ListenableWorker.Result.success(), recoveryWithNewMedia)

        val discovered = db.backupDao().findAnyByUri("content://media/external/images/media/9205")
        assertNotNull("Recovery pass (FGS_TIMEOUT) must scan MediaStore and enqueue missed media", discovered)
        assertEquals(
            "Recovery pass must complete upload for newly discovered file",
            JobStatus.COMPLETED.name,
            discovered?.status
        )
    }

    @Test
    fun scannerAndInitialForegroundNotifications_neverShowUploadArrowOrUploadActionsBeforeRealUpload() {
        runBlocking {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            val mediaFgNotif = com.example.worker.MediaContentTriggerWorker.buildForegroundNotification(context)
            assertEquals(R.drawable.ic_notification_standby_box, mediaFgNotif.smallIcon.resId)
            assertNotEquals(android.R.drawable.stat_sys_upload, mediaFgNotif.smallIcon.resId)
            assertTrue(
                "Scanner foreground notification must not display Pause/Cancel upload actions",
                mediaFgNotif.actions.isNullOrEmpty()
            )

            val syncFgNotif = BackupSyncWorker.buildForegroundNotification(context)
            assertEquals(R.drawable.ic_notification_standby_box, syncFgNotif.smallIcon.resId)
            assertNotEquals(android.R.drawable.stat_sys_upload, syncFgNotif.smallIcon.resId)
            assertTrue(
                "Queue prep foreground notification must not display Pause/Cancel upload actions before transfer starts",
                syncFgNotif.actions.isNullOrEmpty()
            )

            // Starting BackupForegroundService with empty queue must not post an upload arrow notification
            val controller = Robolectric.buildService(
                BackupForegroundService::class.java,
                Intent(context, BackupForegroundService::class.java).apply {
                    action = BackupForegroundService.ACTION_START_QUEUE
                }
            )
            val service = controller.create().startCommand(0, 201).get()
            val postedOnStart = shadowOf(nm).getNotification(BackupForegroundService.NOTIFICATION_ID)
            if (postedOnStart != null) {
                assertEquals(R.drawable.ic_notification_standby_box, postedOnStart.smallIcon.resId)
                assertNotEquals(android.R.drawable.stat_sys_upload, postedOnStart.smallIcon.resId)
            }
            service.awaitQueueExecutionForTesting()
            controller.destroy()
        }
    }

    @Test
    fun completedTransferImmediatelyClearsOngoingProgressNotification_leavingOnlyCompletionNotification() {
        runBlocking {
            val uploadFile = File(tempDir, "instant_clear_photo.jpg").apply {
                writeBytes(ByteArray(12_288) { (it % 233).toByte() })
            }
            val enqueueRes = orchestrator.inspectAndEnqueueUri(
                uri = Uri.fromFile(uploadFile),
                allowDuplicateOverride = true,
                triggerQueueImmediately = false
            )
            assertTrue(enqueueRes is com.example.backup.EnqueueOutcome.Enqueued)

            val controller = Robolectric.buildService(
                BackupForegroundService::class.java,
                Intent(context, BackupForegroundService::class.java).apply {
                    action = BackupForegroundService.ACTION_START_QUEUE
                    putExtra(BackupForegroundService.EXTRA_MANUAL_TRIGGER, true)
                }
            )
            val service = controller.create().startCommand(0, 202).get()
            service.awaitQueueExecutionForTesting()

            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val shadowService = shadowOf(service)
            assertTrue("Foreground service must detach notification immediately", shadowService.isForegroundStopped)
            assertFalse(BackupForegroundService.isServiceCurrentlyForeground)
            assertFalse(
                "Ongoing transfer notification (4109) must be cleared immediately after Transfer Selesai",
                BackupForegroundService.isStandbyNotificationActiveInSystem(context)
            )
            assertTrue(
                "No active ongoing progress notification (4109) should remain in NotificationManager",
                nm.activeNotifications.none { it.id == BackupForegroundService.NOTIFICATION_ID }
            )
            assertNotNull(
                "Completion notification (4110) must be posted",
                shadowOf(nm).getNotification(BackupForegroundService.COMPLETION_NOTIFICATION_ID)
            )
            controller.destroy()
        }
    }

    @Test
    fun concurrentSchedulerAndDiagnosticRecording_neverThrowsArrayIndexOutOfBoundsOrFalseEnqueueFailure() {
        runBlocking {
            SystemDiagnosticTracker.clearAll()
            BackupForegroundService.clearRecordedNotifications()

            val workers = 16
            val iterationsPerWorker = 40

            val jobs = (0 until workers).map { workerIdx ->
                async(Dispatchers.Default) {
                    repeat(iterationsPerWorker) { iter ->
                        val step = workerIdx * iterationsPerWorker + iter
                        SystemDiagnosticTracker.recordSchedulerEvent(
                            context = context,
                            eventType = if (step % 3 == 0) "SCHEDULER_DUPLICATE_PREVENTED" else "SCHEDULER_REGISTERED",
                            uniqueWorkName = BackupSyncWorker.WORK_PENDING_RECOVERY,
                            workId = "work-$workerIdx-$iter",
                            schedulerType = "WORK_MANAGER",
                            triggerSource = "CONCURRENT_STRESS_TEST_$workerIdx",
                            workState = "ENQUEUED",
                            resultStatus = "ENQUEUED_KEEP",
                            constraintsSummary = "network=CONNECTED,policy=KEEP"
                        )
                        SystemDiagnosticTracker.recordServiceLifecycle(
                            context = context,
                            event = "SERVICE_TRANSFER_STARTED",
                            trigger = "STRESS_$workerIdx",
                            activeJobsCount = (iter % 5) + 1,
                            pendingJobsCount = iterationsPerWorker - iter
                        )
                        BackupForegroundService.transitionLifecycleState(
                            if (iter % 2 == 0) com.example.worker.ServiceLifecycleState.TRANSFER_RUNNING
                            else com.example.worker.ServiceLifecycleState.FOREGROUND_ACTIVE
                        )
                        BackupForegroundService.updateProgressNotification(
                            context = context,
                            title = "Mengunggah $workerIdx-$iter",
                            content = "Progres pengujian konkuren",
                            completedFilesCount = iter,
                            remainingFilesCount = iterationsPerWorker - iter,
                            overallProgressPercent = ((iter + 1) * 100) / iterationsPerWorker,
                            forceUpdate = true
                        )
                        if (iter % 5 == 0) {
                            BackupSyncWorker.enqueuePendingRecoveryWork(
                                context = context,
                                triggerSource = "BACKGROUND_WORK_MANAGER_DELEGATE"
                            )
                        }
                    }
                }
            }

            jobs.awaitAll()

            assertTrue(
                "recordedSchedulerEvents must remain bounded at <= 60 (actual=${SystemDiagnosticTracker.recordedSchedulerEvents.size})",
                SystemDiagnosticTracker.recordedSchedulerEvents.size <= 60
            )
            assertTrue(
                "recordedServiceLifecycleEvents must remain bounded at <= 60 (actual=${SystemDiagnosticTracker.recordedServiceLifecycleEvents.size})",
                SystemDiagnosticTracker.recordedServiceLifecycleEvents.size <= 60
            )
            assertTrue(
                "recordedNotifications must remain bounded at <= 200 (actual=${BackupForegroundService.recordedNotifications.size})",
                BackupForegroundService.recordedNotifications.size <= 200
            )
            assertTrue(
                "stateTransitionHistory must remain bounded at <= 300 (actual=${BackupForegroundService.stateTransitionHistory.size})",
                BackupForegroundService.stateTransitionHistory.size <= 300
            )
            assertEquals(
                "Concurrent recording and enqueueing must produce zero SCHEDULER_FAILED events",
                0,
                SystemDiagnosticTracker.schedulerFailedCount.get()
            )
            assertFalse(
                "lastFailureReason must not contain ENQUEUE_FAILED or ArrayIndexOutOfBoundsException: ${SystemDiagnosticTracker.lastFailureReason}",
                SystemDiagnosticTracker.lastFailureReason?.contains("ArrayIndexOutOfBoundsException") == true ||
                    SystemDiagnosticTracker.lastFailureReason?.contains("SCHEDULER_FAILED") == true
            )
        }
    }
}
