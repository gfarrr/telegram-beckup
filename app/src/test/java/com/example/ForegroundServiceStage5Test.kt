package com.example

import android.app.NotificationManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.example.backup.BackupAndRestoreOrchestrator
import com.example.backup.EnqueueOutcome
import com.example.backup.IntegrityChecker
import com.example.backup.MediaDetectionAndScanner
import com.example.data.db.BackupDatabase
import com.example.data.db.BackupItemEntity
import com.example.data.db.BackupPartEntity
import com.example.data.db.JobStatus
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
import com.example.security.SecureTokenStore
import com.example.worker.BackupForegroundService
import com.example.worker.BackupSyncWorker
import com.example.worker.BootRecoveryReceiver
import com.example.worker.NotificationIconMode
import com.example.worker.ServiceLifecycleState
import com.example.worker.SystemDiagnosticTracker
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ForegroundServiceStage5Test {

    private lateinit var context: Context
    private lateinit var db: BackupDatabase
    private lateinit var tokenStore: SecureTokenStore
    private lateinit var prefs: AppPreferencesRepository
    private lateinit var fakeBackupClient: Stage5FakeTelegramBackupClient
    private lateinit var fakeLoggingClient: Stage5FakeTelegramLoggingClient
    private lateinit var pairing: TelegramPairingManager
    private lateinit var logger: ActivityLogger
    private lateinit var networkPolicyManager: NetworkPolicyManager
    private lateinit var orchestrator: BackupAndRestoreOrchestrator
    private lateinit var scanner: MediaDetectionAndScanner
    private lateinit var tempDir: File

    private val validBackupToken = "111222333:AAH_valid_backup_token_1234567890"
    private val backupChatId = 777888999L

    @Volatile
    private var simulatedNetworkConnected: Boolean = true

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        BackupSyncWorker.getWorkManagerSafe(context)
        BackupForegroundService.resetDiagnosticsForTesting()
        BackupSyncWorker.resetSchedulerTrackingForTesting(context)
        SystemDiagnosticTracker.clearAll()

        // Ensure network is online by default in ShadowConnectivityManager
        setNetworkConnected(connected = true, isWifi = true)

        // Ensure notifications are enabled by default
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        shadowOf(nm).setNotificationsEnabled(true)

        tempDir = File(context.cacheDir, "stage5_fgs_${System.nanoTime()}").apply { mkdirs() }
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
            prefs.setChunkSizeMiB(1)
        }

        fakeBackupClient = Stage5FakeTelegramBackupClient().apply {
            reachableChatIds[backupChatId] = TelegramChatInfo(backupChatId, "private", "BackupVault", "gfar_owner")
        }
        fakeLoggingClient = Stage5FakeTelegramLoggingClient()
        pairing = TelegramPairingManager(tokenStore, fakeBackupClient, fakeLoggingClient)
        logger = ActivityLogger(db.backupDao(), tokenStore, prefs, fakeLoggingClient)
        networkPolicyManager = object : NetworkPolicyManager(context) {
            override fun evaluateUploadAllowed(
                settings: com.example.data.prefs.BackupSettingsState,
                fileSizeBytes: Long,
                isManualTrigger: Boolean
            ): com.example.network.PolicyCheckResult {
                if (!simulatedNetworkConnected) {
                    return com.example.network.PolicyCheckResult.BlockedByNetwork("Tidak ada koneksi internet aktif.")
                }
                return super.evaluateUploadAllowed(settings, fileSizeBytes, isManualTrigger)
            }
        }
        orchestrator = BackupAndRestoreOrchestrator(
            context = context,
            dao = db.backupDao(),
            tokenStore = tokenStore,
            preferences = prefs,
            networkPolicyManager = networkPolicyManager,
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

    private fun setNetworkConnected(connected: Boolean, isWifi: Boolean = true) {
        simulatedNetworkConnected = connected
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val shadowCm = shadowOf(cm)
        val activeNetwork = cm.activeNetwork
        if (!connected || activeNetwork == null) {
            if (activeNetwork != null) {
                shadowCm.setNetworkCapabilities(activeNetwork, null)
            }
        } else {
            val caps = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance()
            shadowOf(caps).apply {
                addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                if (isWifi) {
                    addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                } else {
                    addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                }
            }
            shadowCm.setNetworkCapabilities(activeNetwork, caps)
        }
    }

    private suspend fun createAndEnqueueTestFile(
        name: String,
        sizeBytes: Int = 16_384
    ): BackupItemEntity {
        val file = File(tempDir, name).apply {
            writeBytes(ByteArray(sizeBytes) { idx -> ((idx * 13 + name.hashCode()) % 251).toByte() })
        }
        val outcome = orchestrator.inspectAndEnqueueUri(
            uri = Uri.fromFile(file),
            allowDuplicateOverride = true,
            triggerQueueImmediately = false
        )
        assertTrue("Expected Enqueued outcome but got $outcome", outcome is EnqueueOutcome.Enqueued)
        return (outcome as EnqueueOutcome.Enqueued).item
    }

    // =========================================================================
    // Skenario 1, 2, 3, 8, 9:
    // - 1. Service mulai saat ada antrean upload
    // - 2. Service tidak mulai ketika antrean kosong
    // - 3. Service masuk foreground dengan tipe dataSync & notifikasi valid
    // - 8. Service berhenti otomatis ketika antrean selesai
    // - 9. Service tidak tetap hidup ketika antrean kosong (tanpa standby/polling)
    // =========================================================================

    @Test
    fun test1_2_3_8_9_emptyQueueSkipsStart_nonEmptyQueueStartsForegroundDataSync_uploadsAndStopsCleanly() {
        runBlocking {
            // Skenario 2: Antrean kosong -> startQueueTransferService mengembalikan false dan mencatat SERVICE_IDLE
            val startedWhenEmpty = BackupForegroundService.startQueueTransferService(
                context = context,
                isManualTrigger = false,
                triggerReason = "TEST_EMPTY_QUEUE"
            )
            assertFalse(startedWhenEmpty)
            assertEquals(ServiceLifecycleState.IDLE, BackupForegroundService.currentLifecycleState)
            assertFalse(BackupForegroundService.isServiceCurrentlyForeground)
            assertTrue(SystemDiagnosticTracker.serviceIdleCount.get() >= 1)
            assertEquals(0, SystemDiagnosticTracker.serviceCreatedCount.get())

            // Skenario 1 & 3: Tambah 1 item ke antrean Room, lalu jalankan BackupForegroundService
            val item = createAndEnqueueTestFile("photo_stage5_1.jpg", sizeBytes = 12_000)
            val startedWithQueue = BackupForegroundService.startQueueTransferService(
                context = context,
                isManualTrigger = true,
                triggerReason = "TEST_SINGLE_UPLOAD"
            )
            assertTrue(startedWithQueue)
            assertTrue(SystemDiagnosticTracker.serviceRequestedCount.get() >= 1)

            val controller = Robolectric.buildService(
                BackupForegroundService::class.java,
                Intent(context, BackupForegroundService::class.java).apply {
                    action = BackupForegroundService.ACTION_START_QUEUE
                    putExtra(BackupForegroundService.EXTRA_MANUAL_TRIGGER, true)
                    putExtra(BackupForegroundService.EXTRA_TRIGGER_REASON, "TEST_SINGLE_UPLOAD")
                }
            )
            val service = controller.create().startCommand(0, 1).get()

            // Verifikasi tipe foregroundServiceType dataSync segera saat startCommand
            val shadowService = shadowOf(service)
            assertEquals(
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                service.foregroundServiceType
            )
            assertEquals(BackupForegroundService.NOTIFICATION_ID, shadowService.lastForegroundNotificationId)

            // Tunggu eksekusi transfer selesai
            service.awaitQueueExecutionForTesting()

            // Verifikasi Skenario 4 & 8 & 9:
            // Item selesai diunggah (COMPLETED)
            val updated = db.backupDao().getItemById(item.id)!!
            assertEquals(JobStatus.COMPLETED.name, updated.status)

            // Service otomatis berhenti setelah antrean kosong, tidak tinggal hidup di mode standby
            assertFalse(BackupForegroundService.isServiceCurrentlyForeground)
            assertEquals(ServiceLifecycleState.STOPPED, BackupForegroundService.currentLifecycleState)
            assertTrue(shadowService.isStoppedBySelf)
            assertTrue(shadowService.isForegroundStopped)

            // Pastikan seluruh state machine tercatat dengan benar
            val history = BackupForegroundService.stateTransitionHistory
            assertTrue(history.contains(ServiceLifecycleState.STARTING))
            assertTrue(history.contains(ServiceLifecycleState.FOREGROUND_ACTIVE))
            assertTrue(history.contains(ServiceLifecycleState.RECOVERING))
            assertTrue(history.contains(ServiceLifecycleState.TRANSFER_RUNNING))
            assertTrue(history.contains(ServiceLifecycleState.IDLE))
            assertTrue(history.contains(ServiceLifecycleState.STOPPING))
            assertTrue(history.contains(ServiceLifecycleState.STOPPED))

            // Pastikan tidak ada pemindaian yang dipicu dari dalam BackupForegroundService
            assertEquals(0, SystemDiagnosticTracker.recordedEvents.count { it.eventType == "SCAN_STARTED" })
            controller.destroy()
        }
    }

    // =========================================================================
    // Skenario 4 & 5:
    // - 4. Upload satu file sampai selesai
    // - 5. Download/Restore satu file sampai selesai (termasuk ikon notifikasi download)
    // =========================================================================

    @Test
    fun test4_and_5_singleFileUploadAndDownloadRestoreCompleteWithNotificationsAndCleanStop() {
        runBlocking {
            val item = createAndEnqueueTestFile("document_restore_test.pdf", sizeBytes = 24_576)

            val controller = Robolectric.buildService(
                BackupForegroundService::class.java,
                Intent(context, BackupForegroundService::class.java).apply {
                    action = BackupForegroundService.ACTION_START_QUEUE
                    putExtra(BackupForegroundService.EXTRA_MANUAL_TRIGGER, true)
                }
            )
            val service = controller.create().startCommand(0, 10).get()
            service.awaitQueueExecutionForTesting()

            val uploadedItem = db.backupDao().getItemById(item.id)!!
            assertEquals(JobStatus.COMPLETED.name, uploadedItem.status)
            assertEquals(1, db.backupDao().getPartsForItem(item.id).size)

            // Skenario 5: Download / Restore file yang sudah dicadangkan
            val restoreResult = orchestrator.restoreBackedUpFile(item.id)
            assertTrue("Restore should succeed: ${restoreResult.exceptionOrNull()}", restoreResult.isSuccess)
            val restoredPathLabel = restoreResult.getOrThrow()
            assertTrue(restoredPathLabel.contains("document_restore_test.pdf"))

            val restoredItem = db.backupDao().getItemById(item.id)!!
            assertEquals(JobStatus.RESTORED.name, restoredItem.status)

            // Verifikasi notifikasi unduhan memakai DOWNLOADING_ANIMATED_DOWN dan diakhiri notifikasi selesai
            assertTrue(
                BackupForegroundService.recordedNotifications.any {
                    it.iconMode == NotificationIconMode.DOWNLOADING_ANIMATED_DOWN
                }
            )
            assertTrue(
                BackupForegroundService.recordedNotifications.any {
                    it.isCompletion && it.iconMode == NotificationIconMode.COMPLETED_BOX
                }
            )
            assertFalse(BackupForegroundService.isServiceCurrentlyForeground)
            controller.destroy()
        }
    }

    // =========================================================================
    // Skenario 6, 7, 12:
    // - 6. Beberapa file dalam antrean diproses berurutan hingga habis
    // - 7. Transfer paralel sesuai batas konkurensi
    // - 12. Tidak ada file yang di-upload dua kali secara bersamaan
    // =========================================================================

    @Test
    fun test6_7_12_multipleFilesQueueProcessing_boundedConcurrency_zeroDuplicateConcurrentUpload() {
        runBlocking {
            prefs.setMaxConcurrentUploads(2)
            fakeBackupClient.simulatedUploadDelayMs = 25L

            val item1 = createAndEnqueueTestFile("multi_1.jpg", 10_000)
            val item2 = createAndEnqueueTestFile("multi_2.jpg", 12_000)
            val item3 = createAndEnqueueTestFile("multi_3.jpg", 14_000)
            val item4 = createAndEnqueueTestFile("multi_4.jpg", 16_000)

            // Panggil processPendingQueue dari 3 coroutine secara bersamaan untuk menguji mutex & deduplikasi (Skenario 12)
            val controller = Robolectric.buildService(
                BackupForegroundService::class.java,
                Intent(context, BackupForegroundService::class.java).apply {
                    action = BackupForegroundService.ACTION_START_QUEUE
                    putExtra(BackupForegroundService.EXTRA_MANUAL_TRIGGER, true)
                }
            )
            val service = controller.create().startCommand(0, 20).get()

            val extraCaller1 = async { orchestrator.processPendingQueue(isManualTrigger = true, waitIfAlreadyRunning = true) }
            val extraCaller2 = async { orchestrator.processPendingQueue(isManualTrigger = false, waitIfAlreadyRunning = true) }

            service.awaitQueueExecutionForTesting()
            extraCaller1.await()
            extraCaller2.await()

            // Keempat file harus COMPLETED
            for (id in listOf(item1.id, item2.id, item3.id, item4.id)) {
                assertEquals(JobStatus.COMPLETED.name, db.backupDao().getItemById(id)!!.status)
            }

            // Batas konkurensi maksimal <= 2
            assertTrue(
                "Peak concurrent uploads (${fakeBackupClient.peakConcurrentUploads.get()}) must be <= 2",
                fakeBackupClient.peakConcurrentUploads.get() in 1..2
            )

            // Skenario 12: Setiap file hanya diunggah tepat 1 kali (total 4 dokumen, tidak ada duplikasi)
            assertEquals(4, fakeBackupClient.uploadedDocs.size)
            assertEquals(4, fakeBackupClient.uploadedDocs.map { it.second }.distinct().size)

            assertEquals(ServiceLifecycleState.STOPPED, BackupForegroundService.currentLifecycleState)
            controller.destroy()
        }
    }

    // =========================================================================
    // Skenario 10 & 11:
    // - 10. File baru masuk tepat ketika service hampir berhenti (Start/Stop Race Condition)
    // - 11. Dua permintaan start datang berdekatan + pelacakan startId terbaru
    // =========================================================================

    @Test
    fun test10_and_11_newFileArrivingRightBeforeStopAndBackToBackStartsDoNotLoseWork() {
        runBlocking {
            val item1 = createAndEnqueueTestFile("race_first.jpg", 10_240)
            val lateFile = File(tempDir, "race_second_late.jpg").apply {
                writeBytes(ByteArray(11_264) { (it * 3 % 251).toByte() })
            }

            // Saat item1 selesai diunggah di jaringan, sisipkan item2 tepat sebelum service memeriksa antrean untuk berhenti
            val hookedOnce = java.util.concurrent.atomic.AtomicBoolean(false)
            fakeBackupClient.onAfterUploadHook = {
                if (hookedOnce.compareAndSet(false, true)) {
                    runBlocking {
                        orchestrator.inspectAndEnqueueUri(
                            uri = Uri.fromFile(lateFile),
                            allowDuplicateOverride = true,
                            triggerQueueImmediately = false
                        )
                        // Kirim sinyal start kedua tepat saat batch pertama hampir selesai
                        BackupForegroundService.startQueueTransferService(
                            context = context,
                            isManualTrigger = true,
                            triggerReason = "LATE_ARRIVAL_RACE"
                        )
                    }
                }
            }

            val controller = Robolectric.buildService(
                BackupForegroundService::class.java,
                Intent(context, BackupForegroundService::class.java).apply {
                    action = BackupForegroundService.ACTION_START_QUEUE
                    putExtra(BackupForegroundService.EXTRA_MANUAL_TRIGGER, true)
                }
            )
            val service = controller.create().startCommand(0, 101).get()
            // Skenario 11: Panggilan onStartCommand kedua datang berdekatan dengan startId=102
            service.onStartCommand(
                Intent(context, BackupForegroundService::class.java).apply {
                    action = BackupForegroundService.ACTION_START_QUEUE
                    putExtra(BackupForegroundService.EXTRA_MANUAL_TRIGGER, true)
                    putExtra(BackupForegroundService.EXTRA_TRIGGER_REASON, "SECOND_CONCURRENT_START")
                },
                0,
                102
            )

            service.awaitQueueExecutionForTesting()

            // Pastikan startId terbaru (102) tercatat dan kedua file (termasuk yang masuk saat hampir stop) berhasil COMPLETED
            assertEquals(102, BackupForegroundService.currentStartId)
            val allItems = db.backupDao().getAllItemsSnapshot()
            assertEquals(2, allItems.size)
            assertTrue(allItems.all { it.status == JobStatus.COMPLETED.name })
            assertEquals(2, fakeBackupClient.uploadedDocs.size)
            assertEquals(ServiceLifecycleState.STOPPED, BackupForegroundService.currentLifecycleState)
            controller.destroy()
        }
    }

    // =========================================================================
    // Skenario 13, 14, 15:
    // - 13. Exception terjadi saat transfer -> ditangani dengan aman tanpa crash/hang
    // - 14. Jaringan terputus saat transfer -> status WAITING_NETWORK & service berhenti rapi
    // - 15. Jaringan kembali tersedia -> transfer dilanjutkan sampai COMPLETED
    // =========================================================================

    @Test
    fun test13_14_15_transferExceptionHandling_networkDisconnectDeferral_andResumeOnReconnect() {
        runBlocking {
            val item = createAndEnqueueTestFile("net_resilience.jpg", 15_000)

            // Skenario 13: Kegagalan jaringan sementara (HTTP 502) pada percobaan pertama
            fakeBackupClient.remainingFailuresToSimulate.set(10) // paksa semua retry dalam pass pertama gagal retryable
            val controller1 = Robolectric.buildService(
                BackupForegroundService::class.java,
                Intent(context, BackupForegroundService::class.java).apply {
                    action = BackupForegroundService.ACTION_START_QUEUE
                    putExtra(BackupForegroundService.EXTRA_MANUAL_TRIGGER, false)
                }
            )
            val service1 = controller1.create().startCommand(0, 31).get()
            service1.awaitQueueExecutionForTesting()
            controller1.destroy()

            val afterError = db.backupDao().getItemById(item.id)!!
            assertEquals(JobStatus.RETRY_WAIT.name, afterError.status)
            assertEquals(ServiceLifecycleState.STOPPED, BackupForegroundService.currentLifecycleState)

            // Reset nextRetryAt agar siap dicoba lagi, lalu uji Skenario 14: Jaringan terputus (offline)
            db.backupDao().upsertItem(
                afterError.copy(
                    status = JobStatus.QUEUED.name,
                    nextRetryAt = null,
                    lastError = null,
                    updatedAt = System.currentTimeMillis()
                )
            )
            setNetworkConnected(connected = false)

            val controller2 = Robolectric.buildService(
                BackupForegroundService::class.java,
                Intent(context, BackupForegroundService::class.java).apply {
                    action = BackupForegroundService.ACTION_START_QUEUE
                    putExtra(BackupForegroundService.EXTRA_MANUAL_TRIGGER, false)
                }
            )
            val service2 = controller2.create().startCommand(0, 32).get()
            service2.awaitQueueExecutionForTesting()
            controller2.destroy()

            val afterDisconnect = db.backupDao().getItemById(item.id)!!
            assertEquals(JobStatus.WAITING_NETWORK.name, afterDisconnect.status)
            assertEquals(ServiceLifecycleState.STOPPED, BackupForegroundService.currentLifecycleState)

            // Skenario 15: Jaringan kembali tersedia -> jalankan worker/service pemulihan dan pastikan COMPLETED
            setNetworkConnected(connected = true, isWifi = true)
            fakeBackupClient.remainingFailuresToSimulate.set(0)

            val workerResult = BackupSyncWorker.executePendingRecoveryWorkerPass(
                context = context,
                workId = "net_reconnect_pass",
                runAttemptCount = 0,
                triggerSource = "NETWORK_RECONNECTED"
            )
            assertEquals(androidx.work.ListenableWorker.Result.success(), workerResult)

            val afterReconnect = db.backupDao().getItemById(item.id)!!
            assertEquals(JobStatus.COMPLETED.name, afterReconnect.status)
        }
    }

    // =========================================================================
    // Skenario 16, 17, 18:
    // - 16. Pengguna membatalkan transfer
    // - 17. Pengguna menjeda transfer (Pause)
    // - 18. Pengguna melanjutkan transfer (Resume)
    // =========================================================================

    @Test
    fun test16_17_18_userPauseResumeAndCancelTransfersViaOrchestratorAndNotificationActions() {
        runBlocking {
            val itemPauseResume = createAndEnqueueTestFile("pause_resume_doc.bin", 18_000)
            val itemCancel = createAndEnqueueTestFile("cancel_doc.bin", 18_000)

            // Skenario 17: Pengguna menjeda semua transfer melalui aksi notifikasi ACTION_PAUSE_ALL_TRANSFERS
            val controller = Robolectric.buildService(
                BackupForegroundService::class.java,
                Intent(context, BackupForegroundService::class.java).apply {
                    action = BackupForegroundService.ACTION_PAUSE_ALL_TRANSFERS
                }
            )
            val service = controller.create().startCommand(0, 41).get()
            delay(80L)

            assertEquals(JobStatus.PAUSED.name, db.backupDao().getItemById(itemPauseResume.id)!!.status)
            assertEquals(JobStatus.PAUSED.name, db.backupDao().getItemById(itemCancel.id)!!.status)
            assertTrue(BackupForegroundService.stateTransitionHistory.contains(ServiceLifecycleState.TRANSFER_PAUSED))

            // Skenario 16: Batalkan item kedua (atau via cancelAllActiveTransfers)
            db.backupDao().updateStatus(
                id = itemCancel.id,
                status = JobStatus.CANCELED.name,
                lastError = "Dibatalkan oleh pengguna.",
                permanent = false
            )
            assertEquals(JobStatus.CANCELED.name, db.backupDao().getItemById(itemCancel.id)!!.status)

            // Skenario 18: Lanjutkan transfer yang dijeda (Resume)
            orchestrator.resumeAllPausedTransfers()
            service.awaitQueueExecutionForTesting()
            // Pastikan proses antrean menuntaskan itemPauseResume hingga COMPLETED sementara itemCancel tetap CANCELED
            orchestrator.processPendingQueue(isManualTrigger = true, waitIfAlreadyRunning = true)

            assertEquals(JobStatus.COMPLETED.name, db.backupDao().getItemById(itemPauseResume.id)!!.status)
            assertEquals(JobStatus.CANCELED.name, db.backupDao().getItemById(itemCancel.id)!!.status)
            controller.destroy()
        }
    }

    // =========================================================================
    // Skenario 19, 20, 21, 22, 23, 24, 30:
    // - 19. Process death saat status UPLOADING
    // - 20. Service / worker hidup kembali setelah process death
    // - 21. Chunk yang sudah terverifikasi tidak di-upload ulang
    // - 22. Process death saat status DOWNLOADING -> staging dibersihkan & status dipulihkan
    // - 23. Process death saat status QUEUED
    // - 24. onStartCommand dengan intent null (START_STICKY)
    // - 30. Tidak ada duplikasi file setelah recovery (termasuk jika semua part sudah terunggah sebelum crash)
    // =========================================================================

    @Test
    fun test19_20_21_22_23_24_30_processDeathRecovery_partialChunks_alreadyUploadedParts_downloading_queued_andStickyNullIntent() {
        runBlocking {
            val now = System.currentTimeMillis()
            // Tetapkan chunkSize 5 MiB (minimum coerceIn(5, 19)) dan buat file 2 part (5 MiB + 64 KB)
            prefs.setChunkSizeMiB(5)
            val chunkBytes = prefs.getSnapshot().chunkSizeMiB * 1024 * 1024
            val effectiveBotId = tokenStore.getBackupBotConfig()!!.effectiveBotId

            // 1) Item A: 2 part (5 MiB + 64 KB), terputus saat UPLOADING setelah part 1 selesai diunggah ke Telegram
            val twoPartBytes = ByteArray(chunkBytes + 64_000) { idx -> (idx % 251).toByte() }
            val fileA = File(tempDir, "crash_multipart_a.bin").apply { writeBytes(twoPartBytes) }
            val part1File = File(tempDir, "part1_tmp.bin").apply { writeBytes(twoPartBytes.copyOfRange(0, chunkBytes)) }
            val part1Sha = IntegrityChecker.computeFileSha256(part1File)
            val fullShaA = IntegrityChecker.computeFileSha256(fileA)
            fakeBackupClient.uploadedFilePayloads["tg_part1_already_sent"] = part1File.readBytes()

            val itemA = BackupItemEntity(
                id = "item_a_partial_crash",
                sourceUri = Uri.fromFile(fileA).toString(),
                displayName = fileA.name,
                mimeType = "application/octet-stream",
                category = "FILE",
                sizeBytes = twoPartBytes.size.toLong(),
                sha256 = fullShaA,
                status = JobStatus.UPLOADING.name, // Terputus saat UPLOADING!
                totalParts = 2,
                uploadedParts = 1,
                uploadedBytes = chunkBytes.toLong(),
                botId = effectiveBotId,
                targetChatId = backupChatId,
                createdAt = now - 10_000L,
                updatedAt = now - 5_000L,
                backedUpAt = null
            )
            db.backupDao().upsertItem(itemA)
            db.backupDao().insertPart(
                BackupPartEntity(
                    itemId = itemA.id,
                    partIndex = 1,
                    totalParts = 2,
                    partSizeBytes = chunkBytes.toLong(),
                    partSha256 = part1Sha,
                    telegramMessageId = 9001L,
                    telegramFileId = "tg_part1_already_sent",
                    telegramFileUniqueId = "uniq_part1",
                    botId = effectiveBotId,
                    chatId = backupChatId,
                    uploadedAt = now - 6_000L
                )
            )

            // 2) Item B (Skenario 30): Terputus tepat setelah SEMUA part selesai diunggah tetapi status Room masih UPLOADING
            val fileB = File(tempDir, "crash_already_done_b.jpg").apply {
                writeBytes(ByteArray(8_192) { (it % 199).toByte() })
            }
            val shaB = IntegrityChecker.computeFileSha256(fileB)
            val itemB = BackupItemEntity(
                id = "item_b_all_parts_done",
                sourceUri = Uri.fromFile(fileB).toString(),
                displayName = fileB.name,
                mimeType = "image/jpeg",
                category = "PHOTO",
                sizeBytes = fileB.length(),
                sha256 = shaB,
                status = JobStatus.UPLOADING.name, // Masih UPLOADING saat process death
                totalParts = 1,
                uploadedParts = 1,
                uploadedBytes = fileB.length(),
                botId = 101L,
                targetChatId = backupChatId,
                createdAt = now - 9_000L,
                updatedAt = now - 4_000L,
                backedUpAt = null
            )
            db.backupDao().upsertItem(itemB)
            db.backupDao().insertPart(
                BackupPartEntity(
                    itemId = itemB.id,
                    partIndex = 1,
                    totalParts = 1,
                    partSizeBytes = fileB.length(),
                    partSha256 = shaB,
                    telegramMessageId = 9002L,
                    telegramFileId = "tg_item_b_full",
                    telegramFileUniqueId = "uniq_item_b",
                    botId = 101L,
                    chatId = backupChatId,
                    uploadedAt = now - 4_500L
                )
            )

            // 3) Item C (Skenario 22): Terputus saat DOWNLOADING dengan file sementara di restore_staging
            val stagingDirC = File(context.cacheDir, "restore_staging/item_c_downloading").apply { mkdirs() }
            val tempStagingFile = File(stagingDirC, "partial_download.tmp").apply { writeBytes(ByteArray(1024)) }
            assertTrue(tempStagingFile.exists())
            val itemC = BackupItemEntity(
                id = "item_c_downloading",
                sourceUri = "content://media/external/images/media/99999",
                displayName = "cloud_photo_c.jpg",
                mimeType = "image/jpeg",
                category = "PHOTO",
                sizeBytes = 4096L,
                sha256 = "sha_c",
                status = JobStatus.DOWNLOADING.name,
                totalParts = 1,
                uploadedParts = 1,
                uploadedBytes = 4096L,
                botId = 101L,
                targetChatId = backupChatId,
                createdAt = now - 20_000L,
                updatedAt = now - 3_000L,
                backedUpAt = now - 15_000L
            )
            db.backupDao().upsertItem(itemC)
            db.backupDao().insertPart(
                BackupPartEntity(
                    itemId = itemC.id,
                    partIndex = 1,
                    totalParts = 1,
                    partSizeBytes = 4096L,
                    partSha256 = "sha_c",
                    telegramMessageId = 9003L,
                    telegramFileId = "tg_item_c",
                    telegramFileUniqueId = "uniq_item_c",
                    botId = 101L,
                    chatId = backupChatId,
                    uploadedAt = now - 15_000L
                )
            )

            // 4) Item D (Skenario 23): Status QUEUED saat process death
            val itemD = createAndEnqueueTestFile("queued_before_crash_d.jpg", 6_000)
            assertEquals(JobStatus.QUEUED.name, db.backupDao().getItemById(itemD.id)!!.status)

            fakeBackupClient.uploadedDocs.clear()

            // Skenario 24: Sistem Android me-restart BackupForegroundService dengan intent == null (START_STICKY)
            val controller = Robolectric.buildService(BackupForegroundService::class.java, null)
            val service = controller.create().startCommand(0, 77).get()
            service.awaitQueueExecutionForTesting()

            // Verifikasi event diagnostik recovery tercatat
            assertTrue(SystemDiagnosticTracker.serviceRestartedCount.get() >= 1)
            assertTrue(SystemDiagnosticTracker.serviceRecoveryStartedCount.get() >= 1)
            assertTrue(SystemDiagnosticTracker.serviceRecoveryFinishedCount.get() >= 1)

            // Verifikasi Item A: Melanjutkan HANYA part 2 tanpa mengunggah ulang part 1!
            val finalA = db.backupDao().getItemById(itemA.id)!!
            assertEquals(JobStatus.COMPLETED.name, finalA.status)
            assertEquals(2, db.backupDao().getPartsForItem(itemA.id).size)

            // Verifikasi Item B: Langsung ditandai COMPLETED saat recovery tanpa upload jaringan sama sekali!
            val finalB = db.backupDao().getItemById(itemB.id)!!
            assertEquals(JobStatus.COMPLETED.name, finalB.status)
            assertFalse(
                "Item B was already fully uploaded before crash and must not be re-uploaded",
                fakeBackupClient.uploadedDocs.any { it.second.contains(fileB.name) }
            )

            // Verifikasi Item C: Folder restore_staging dibersihkan dan status kembali COMPLETED (karena cadangan Telegram utuh)
            assertFalse("Staging directory for interrupted download must be cleaned", stagingDirC.exists())
            val finalC = db.backupDao().getItemById(itemC.id)!!
            assertEquals(JobStatus.COMPLETED.name, finalC.status)

            // Verifikasi Item D: Diproses hingga COMPLETED
            val finalD = db.backupDao().getItemById(itemD.id)!!
            assertEquals(JobStatus.COMPLETED.name, finalD.status)

            // Total upload jaringan baru harus tepat 2:
            // - Part 2 dari Item A (1 upload)
            // - Item D (1 upload)
            assertEquals(
                "Expected exactly 2 network uploads (Part 2 of Item A + Item D), got ${fakeBackupClient.uploadedDocs}",
                2,
                fakeBackupClient.uploadedDocs.size
            )

            assertEquals(ServiceLifecycleState.STOPPED, BackupForegroundService.currentLifecycleState)
            controller.destroy()
        }
    }

    // =========================================================================
    // Skenario 25:
    // - 25. onTimeout dipanggil oleh sistem Android 15/16 (batas waktu dataSync)
    // =========================================================================

    @Test
    fun test25_android15And16OnTimeoutStopsActiveTransfers_savesPartialOrQueued_delegatesToWorkManager_andStopsService() {
        runBlocking {
            val item = createAndEnqueueTestFile("timeout_test_file.bin", 16_384)
            db.backupDao().updateStatus(
                id = item.id,
                status = JobStatus.UPLOADING.name,
                updatedAt = System.currentTimeMillis(),
                lastError = null,
                permanent = false
            )

            val controller = Robolectric.buildService(
                BackupForegroundService::class.java,
                Intent(context, BackupForegroundService::class.java).apply {
                    action = BackupForegroundService.ACTION_START_QUEUE
                }
            )
            val service = controller.create().get()

            // Panggil onTimeout(startId, fgsType) seperti pada Android 15/16
            service.onTimeout(55, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

            // Verifikasi SERVICE_TIMEOUT, SERVICE_INTERRUPTED, dan SERVICE_STOPPED tercatat
            assertTrue(SystemDiagnosticTracker.serviceTimeoutCount.get() >= 1)
            assertTrue(SystemDiagnosticTracker.serviceInterruptedCount.get() >= 1)
            assertEquals(ServiceLifecycleState.STOPPED, BackupForegroundService.currentLifecycleState)
            assertFalse(BackupForegroundService.isServiceCurrentlyForeground)

            // Verifikasi status item di Room disimpan dengan aman ke QUEUED/PARTIAL (bukan tertinggal di UPLOADING)
            val updatedItem = db.backupDao().getItemById(item.id)!!
            assertEquals(JobStatus.QUEUED.name, updatedItem.status)

            // Verifikasi kelanjutan antrean didelegasikan ke WorkManager (WORK_PENDING_RECOVERY)
            val wm = WorkManager.getInstance(context)
            val pendingInfos = wm.getWorkInfosForUniqueWork(BackupSyncWorker.WORK_PENDING_RECOVERY)
                .get(5, TimeUnit.SECONDS)
            assertTrue(pendingInfos.isNotEmpty())
            assertTrue(
                pendingInfos.any {
                    it.state == WorkInfo.State.ENQUEUED ||
                        it.state == WorkInfo.State.RUNNING ||
                        it.state == WorkInfo.State.SUCCEEDED
                }
            )
            controller.destroy()
        }
    }

    // =========================================================================
    // Skenario 26, 27, 28, 29:
    // - 26. Perangkat reboot (BOOT_COMPLETED) -> tidak langsung start FGS di Android 14/15+, gunakan WorkManager
    // - 27. Notifikasi tidak diizinkan (POST_NOTIFICATIONS denied) -> transfer tetap berjalan aman tanpa crash
    // - 28. Service gagal masuk foreground (ForegroundServiceStartNotAllowedException) -> fallback ke WorkManager
    // - 29. Sinyal low memory (onTrimMemory / onLowMemory) diterima saat service berjalan
    // =========================================================================

    @Test
    fun test26_27_28_29_bootRecoveryDelegation_deniedNotificationResilience_fgsStartRejectionFallback_andLowMemoryHandling() {
        runBlocking {
            // Skenario 26: Perangkat reboot (ACTION_BOOT_COMPLETED) pada SDK 36 (Android 16)
            val itemBoot = createAndEnqueueTestFile("boot_pending_item.jpg", 8_192)
            val receiver = BootRecoveryReceiver()
            receiver.onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))

            // Pastikan BootRecoveryReceiver tidak menyalakan BackupForegroundService secara langsung dari BOOT_COMPLETED,
            // melainkan menjadwalkan WorkManager (WORK_PERIODIC_RECONCILIATION & WORK_PENDING_RECOVERY)
            assertFalse(BackupForegroundService.isServiceCurrentlyForeground)
            val wm = WorkManager.getInstance(context)
            val bootRecoveryWork = wm.getWorkInfosForUniqueWork(BackupSyncWorker.WORK_PENDING_RECOVERY)
                .get(5, TimeUnit.SECONDS)
            assertTrue(bootRecoveryWork.isNotEmpty())

            // Selain itu jika startQueueTransferService dipanggil dengan isFromBootBroadcast = true pada Android 14+, harus ditolak & didelegasikan ke WorkManager
            val directBootFgsStart = BackupForegroundService.startQueueTransferService(
                context = context,
                isManualTrigger = false,
                isFromBootBroadcast = true,
                triggerReason = "BOOT_COMPLETED_DIRECT_TEST"
            )
            assertFalse(directBootFgsStart)
            assertTrue(SystemDiagnosticTracker.serviceStartFailedCount.get() >= 1)

            // Skenario 28: Simulasikan ForegroundServiceStartNotAllowedException saat aplikasi di background
            BackupForegroundService.simulatedStartForegroundServiceFailure =
                IllegalStateException("ForegroundServiceStartNotAllowedException: App is in background")
            val fgsStartedWhenRejected = BackupForegroundService.startQueueTransferService(
                context = context,
                isManualTrigger = false,
                triggerReason = "BG_REJECTED_TEST"
            )
            assertFalse(fgsStartedWhenRejected)
            assertEquals(ServiceLifecycleState.ERROR, BackupForegroundService.currentLifecycleState)
            assertTrue(
                SystemDiagnosticTracker.recordedServiceLifecycleEvents.any {
                    it.eventType == "SERVICE_START_FAILED" && it.errorClass == "IllegalStateException"
                }
            )
            BackupForegroundService.simulatedStartForegroundServiceFailure = null

            // Skenario 27 & 29: Izin notifikasi ditolak (areNotificationsEnabled = false) + sinyal onTrimMemory/onLowMemory saat service berjalan
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            shadowOf(nm).setNotificationsEnabled(false)

            val controller = Robolectric.buildService(
                BackupForegroundService::class.java,
                Intent(context, BackupForegroundService::class.java).apply {
                    action = BackupForegroundService.ACTION_START_QUEUE
                    putExtra(BackupForegroundService.EXTRA_MANUAL_TRIGGER, true)
                }
            )
            val service = controller.create().startCommand(0, 88).get()

            // Kirim sinyal tekanan memori saat service sedang aktif
            @Suppress("DEPRECATION")
            service.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
            service.onLowMemory()

            service.awaitQueueExecutionForTesting()

            // Meskipun izin notifikasi ditolak dan ada tekanan memori, transfer tetap selesai hingga COMPLETED tanpa crash
            val completedBootItem = db.backupDao().getItemById(itemBoot.id)!!
            assertEquals(JobStatus.COMPLETED.name, completedBootItem.status)
            assertTrue(
                SystemDiagnosticTracker.recordedEvents.any {
                    it.eventType == "MEMORY_USAGE" && it.details.contains("FGS_ON_TRIM_MEMORY")
                }
            )

            // Verifikasi format log forensik [SERVICE_LIFECYCLE] memenuhi standar Bagian Q dan memasking fileId panjang
            val sampleLog = SystemDiagnosticTracker.recordedServiceLifecycleEvents.firstOrNull()
            assertNotNull(sampleLog)
            val formattedLine = sampleLog!!.toForensicLogLine()
            assertTrue(formattedLine.startsWith("[SERVICE_LIFECYCLE]"))
            assertTrue(formattedLine.contains("process_session="))
            assertTrue(formattedLine.contains("pid="))
            assertTrue(formattedLine.contains("start_id="))
            assertTrue(formattedLine.contains("trigger="))
            assertTrue(formattedLine.contains("transfer_id="))
            assertTrue(formattedLine.contains("file_id="))
            assertTrue(formattedLine.contains("active_jobs="))
            assertTrue(formattedLine.contains("pending_jobs="))
            assertTrue(formattedLine.contains("db_status="))
            assertTrue(formattedLine.contains("duration_ms="))
            assertTrue(formattedLine.contains("stop_reason="))
            assertTrue(formattedLine.contains("error_class="))

            controller.destroy()
        }
    }
}

internal class Stage5FakeTelegramBackupClient : TelegramBackupClient() {
    val reachableChatIds = ConcurrentHashMap<Long, TelegramChatInfo>()
    val uploadedDocs = CopyOnWriteArrayList<Pair<Long, String>>()
    val uploadedFilePayloads = ConcurrentHashMap<String, ByteArray>()
    private val uploadSeq = AtomicInteger(0)
    private val currentConcurrent = AtomicInteger(0)
    val peakConcurrentUploads = AtomicInteger(0)
    val remainingFailuresToSimulate = AtomicInteger(0)

    @Volatile
    var simulatedUploadDelayMs: Long = 0L

    @Volatile
    var onAfterUploadHook: (() -> Unit)? = null

    override suspend fun getMe(token: String): TelegramApiResult<TelegramBotIdentity> =
        TelegramApiResult.Success(TelegramBotIdentity(101L, true, "BackupBot", "gfar_backup_bot"))

    override suspend fun getWebhookInfo(token: String): TelegramApiResult<TelegramWebhookInfo> =
        TelegramApiResult.Success(TelegramWebhookInfo("", false, 0))

    override suspend fun getChat(token: String, chatId: Long): TelegramApiResult<TelegramChatInfo> {
        val info = reachableChatIds[chatId] ?: TelegramChatInfo(chatId, "private", "BackupVault", "gfar_owner")
        return TelegramApiResult.Success(info)
    }

    override suspend fun getBotMemberPermissions(
        token: String,
        chatId: Long,
        botUserId: Long
    ): TelegramApiResult<TelegramBotMemberPermissions> =
        TelegramApiResult.Success(TelegramBotMemberPermissions("member", canSendMessages = true, canSendDocuments = true))

    override suspend fun sendMessage(token: String, chatId: Long, text: String): TelegramApiResult<Long> =
        TelegramApiResult.Success(1001L)

    override suspend fun deleteMessage(token: String, chatId: Long, messageId: Long): TelegramApiResult<Boolean> =
        TelegramApiResult.Success(true)

    override suspend fun getUpdates(
        token: String,
        offset: Long?,
        timeoutSeconds: Int
    ): TelegramApiResult<List<TelegramIncomingUpdate>> = TelegramApiResult.Success(emptyList())

    override suspend fun sendDocumentFile(
        token: String,
        chatId: Long,
        file: File,
        uploadFileName: String,
        mimeType: String,
        caption: String,
        onProgressBytes: (Long) -> Unit
    ): TelegramApiResult<TelegramDocumentReceipt> {
        val concurrentNow = currentConcurrent.incrementAndGet()
        peakConcurrentUploads.updateAndGet { prev -> maxOf(prev, concurrentNow) }
        try {
            if (simulatedUploadDelayMs > 0L) {
                delay(simulatedUploadDelayMs)
            }
            if (remainingFailuresToSimulate.getAndDecrement() > 0) {
                return TelegramApiResult.Error(502, 502, "Simulated Bad Gateway 502", isRetryable = true)
            }
            onProgressBytes((file.length() / 2L).coerceAtLeast(1L))
            onProgressBytes(file.length())
            val seq = uploadSeq.incrementAndGet()
            uploadedDocs.add(chatId to uploadFileName)
            val generatedFileId = "stage5_file_id_$seq"
            uploadedFilePayloads[generatedFileId] = file.readBytes()
            onAfterUploadHook?.invoke()
            return TelegramApiResult.Success(
                TelegramDocumentReceipt(
                    messageId = 5000L + seq,
                    fileId = generatedFileId,
                    fileUniqueId = "stage5_uniq_$seq",
                    fileName = uploadFileName,
                    fileSize = file.length(),
                    mimeType = mimeType
                )
            )
        } finally {
            currentConcurrent.decrementAndGet()
        }
    }

    override suspend fun downloadFileById(
        token: String,
        fileId: String,
        destinationFile: File,
        onProgressBytes: (Long) -> Unit
    ): TelegramApiResult<File> {
        val payload = uploadedFilePayloads[fileId]
            ?: return TelegramApiResult.Error(404, 404, "Missing payload for $fileId", isRetryable = false)
        destinationFile.parentFile?.mkdirs()
        destinationFile.writeBytes(payload)
        onProgressBytes(payload.size.toLong())
        return TelegramApiResult.Success(destinationFile)
    }
}

internal class Stage5FakeTelegramLoggingClient : TelegramLoggingClient() {
    override suspend fun getMe(token: String): TelegramApiResult<TelegramBotIdentity> =
        TelegramApiResult.Success(TelegramBotIdentity(202L, true, "LoggingBot", "gfar_log_bot"))

    override suspend fun getWebhookInfo(token: String): TelegramApiResult<TelegramWebhookInfo> =
        TelegramApiResult.Success(TelegramWebhookInfo("", false, 0))

    override suspend fun getChat(token: String, chatId: Long): TelegramApiResult<TelegramChatInfo> =
        TelegramApiResult.Success(TelegramChatInfo(chatId, "supergroup", "LogGroup", ""))

    override suspend fun getBotMemberPermissions(
        token: String,
        chatId: Long,
        botUserId: Long
    ): TelegramApiResult<TelegramBotMemberPermissions> =
        TelegramApiResult.Success(TelegramBotMemberPermissions("administrator", canSendMessages = true, canSendDocuments = true))

    override suspend fun sendMessage(token: String, chatId: Long, text: String): TelegramApiResult<Long> =
        TelegramApiResult.Success(6001L)
}
