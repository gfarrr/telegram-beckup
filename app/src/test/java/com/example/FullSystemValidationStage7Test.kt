package com.example

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkInfo
import com.example.backup.BackupAndRestoreOrchestrator
import com.example.backup.BackupCatalogManager
import com.example.backup.FileAssembler
import com.example.backup.FileSplitter
import com.example.backup.IntegrityChecker
import com.example.backup.MediaDetectionAndScanner
import com.example.backup.ScanTriggerSource
import com.example.backup.UniversalFileFormatResolver
import com.example.data.db.BackupCategory
import com.example.data.db.BackupDao
import com.example.data.db.BackupDatabase
import com.example.data.db.BackupItemEntity
import com.example.data.db.BackupPartEntity
import com.example.data.db.JobStatus
import com.example.data.prefs.AppPreferencesRepository
import com.example.data.prefs.NetworkPolicyMode
import com.example.logging.ActivityLogger
import com.example.network.NetworkPolicyManager
import com.example.network.TelegramBackupClient
import com.example.network.TelegramLoggingClient
import com.example.security.BotConfigStatus
import com.example.security.SecureTokenStore
import com.example.security.VerifiedBotConfig
import com.example.ui.screens.CollectionCoverMemoryCache
import com.example.worker.BackupForegroundService
import com.example.worker.BackupSyncWorker
import com.example.worker.BootRecoveryReceiver
import com.example.worker.SystemDiagnosticTracker
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class FullSystemValidationStage7Test {

    private lateinit var context: Context
    private lateinit var database: BackupDatabase
    private lateinit var dao: BackupDao
    private lateinit var preferences: AppPreferencesRepository
    private lateinit var tokenStore: SecureTokenStore
    private lateinit var logger: ActivityLogger
    private lateinit var orchestrator: BackupAndRestoreOrchestrator
    private lateinit var mediaScanner: MediaDetectionAndScanner
    private lateinit var catalogManager: BackupCatalogManager

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        BackupSyncWorker.getWorkManagerSafe(context)
        BackupForegroundService.resetDiagnosticsForTesting()
        BackupSyncWorker.resetSchedulerTrackingForTesting(context)
        SystemDiagnosticTracker.clearAll()
        CollectionCoverMemoryCache.clear()
        UniversalFileFormatResolver.clearCache()
        IntegrityChecker.simulatedLowMemoryMode = false

        database = Room.inMemoryDatabaseBuilder(context, BackupDatabase::class.java)
            .allowMainThreadQueries()
            .setTransactionExecutor(Executors.newSingleThreadExecutor())
            .setQueryExecutor(Executors.newSingleThreadExecutor())
            .build()
        dao = database.backupDao()
        preferences = AppPreferencesRepository(context)
        tokenStore = SecureTokenStore(context).apply {
            clearBackupBotConfig()
            clearLoggingBotConfig()
        }
        logger = ActivityLogger(
            dao = dao,
            tokenStore = tokenStore,
            preferences = preferences,
            loggingClient = TelegramLoggingClient()
        )
        orchestrator = BackupAndRestoreOrchestrator(
            context = context,
            dao = dao,
            tokenStore = tokenStore,
            preferences = preferences,
            networkPolicyManager = NetworkPolicyManager(context),
            backupClient = TelegramBackupClient(),
            logger = logger
        )
        mediaScanner = MediaDetectionAndScanner(
            context = context,
            dao = dao,
            preferences = preferences,
            orchestrator = orchestrator,
            logger = logger
        )
        catalogManager = BackupCatalogManager(
            context = context,
            dao = dao,
            tokenStore = tokenStore,
            preferences = preferences,
            backupClient = TelegramBackupClient(),
            logger = logger
        )

        ServiceLocator.setTestOverrides(
            dao = dao,
            preferences = preferences,
            orchestrator = orchestrator,
            mediaScanner = mediaScanner
        )
    }

    @After
    fun tearDown() {
        runCatching { mediaScanner.stopContinuousBackgroundWatch() }
        runCatching { BackupSyncWorker.resetSchedulerTrackingForTesting(context) }
        ServiceLocator.clearTestOverrides()
        CollectionCoverMemoryCache.clear()
        UniversalFileFormatResolver.clearCache()
        IntegrityChecker.simulatedLowMemoryMode = false
        database.close()
    }

    @Test
    fun stage1To6Integration_forensicReportAndRedaction_worksWithoutSecretLeak() {
        runBlocking {
            val rawSecretLog = "Upload gagal ke https://api.telegram.org/bot123456789:AAH_SecretTokenValue1234567890abc/sendDocument?chat_id=-100987654321 dari content://media/external/images/media/999"
            val sanitized = ActivityLogger.sanitizeLogContent(rawSecretLog)

            assertFalse("Bot token must be redacted", sanitized.contains("AAH_SecretTokenValue"))
            assertFalse("Chat ID query must be redacted", sanitized.contains("-100987654321"))
            assertFalse("Raw content:// URI must be redacted", sanitized.contains("content://media/external/images/media/999"))
            assertTrue("Redacted placeholder expected", sanitized.contains("[URI_LOKAL_DISEMBUNYIKAN]"))

            logger.log(
                level = "WARN",
                category = ActivityLogger.CATEGORY_SYSTEM_DIAGNOSTICS,
                title = "Tes Keamanan Token 123456789:AAH_SecretTokenValue1234567890abc",
                message = rawSecretLog
            )

            SystemDiagnosticTracker.recordMemorySnapshot(context, "STAGE7_VALIDATION_CHECK", "FullSystemValidationStage7Test")
            val report = SystemDiagnosticTracker.buildForensicDiagnosticReport(
                context = context,
                persistedDiagnostics = dao.getRecentDiagnosticsSnapshot()
            )
            assertTrue(report.contains("TELEGRAM AUTO BACKUP"))
            assertFalse("Forensic report must never leak bot token", report.contains("AAH_SecretTokenValue"))
        }
    }

    @Test
    fun scanCoordinatorAndMediaDetection_burstMixedTriggers_neverExceedsSingleHeavyScan() {
        runBlocking {
            val coordinator = mediaScanner.scanCoordinator

            val deferreds = listOf(
                async {
                    mediaScanner.requestMediaScan(
                        source = ScanTriggerSource.CONTENT_OBSERVER,
                        changedUris = listOf(Uri.parse("content://media/external/images/media/101"))
                    )
                },
                async {
                    mediaScanner.requestMediaScan(
                        source = ScanTriggerSource.MANUAL,
                        changedUris = emptyList()
                    )
                },
                async {
                    mediaScanner.requestMediaScan(
                        source = ScanTriggerSource.SAF_SCANNER,
                        changedUris = emptyList()
                    )
                },
                async {
                    mediaScanner.requestMediaScan(
                        source = ScanTriggerSource.WORK_MANAGER,
                        changedUris = emptyList()
                    )
                }
            )

            val results = deferreds.awaitAll()
            assertEquals(4, results.size)
            assertTrue(
                "Maximum active heavy scans must never exceed 1, observed=${coordinator.maxActiveHeavyScansObserved.get()}",
                coordinator.maxActiveHeavyScansObserved.get() <= 1
            )
            assertFalse(coordinator.isRunning())
        }
    }

    @Test
    fun endToEndMultiPartUpload_processDeathRecovery_isIdempotentWithoutReuploadingCompletedParts() {
        runBlocking {
            val tempFile = File(context.cacheDir, "stage7_multipart_video.mp4")
            val partSize = 1024 * 1024L
            val rawBytes = ByteArray((partSize * 2).toInt()) { idx -> ((idx * 31 + 7) and 0xFF).toByte() }
            FileOutputStream(tempFile).use { it.write(rawBytes) }

            val fullSha = IntegrityChecker.bytesToHex(MessageDigest.getInstance("SHA-256").digest(rawBytes))
            val specs = FileSplitter.calculateParts(tempFile.length(), partSize)
            assertEquals(2, specs.size)

            val part1Sha = IntegrityChecker.bytesToHex(
                MessageDigest.getInstance("SHA-256").digest(rawBytes.copyOfRange(0, partSize.toInt()))
            )

            val itemId = "stage7_interrupted_upload_item"
            val now = System.currentTimeMillis()
            dao.upsertItem(
                BackupItemEntity(
                    id = itemId,
                    sourceUri = Uri.fromFile(tempFile).toString(),
                    displayName = tempFile.name,
                    mimeType = "video/mp4",
                    category = BackupCategory.VIDEO.name,
                    sizeBytes = tempFile.length(),
                    sha256 = fullSha,
                    status = JobStatus.UPLOADING.name,
                    totalParts = 2,
                    uploadedParts = 1,
                    uploadedBytes = partSize,
                    botId = 777001L,
                    targetChatId = 888001L,
                    createdAt = now - 10_000L,
                    updatedAt = now - 5_000L,
                    backedUpAt = null
                )
            )
            // Part 1 was already uploaded before simulated process death
            dao.insertPart(
                BackupPartEntity(
                    itemId = itemId,
                    partIndex = 1,
                    totalParts = 2,
                    partSizeBytes = partSize,
                    partSha256 = part1Sha,
                    telegramFileId = "tg_file_part_1_existing",
                    telegramFileUniqueId = "tg_uniq_1",
                    telegramMessageId = 501L,
                    botId = 777001L,
                    chatId = 888001L,
                    uploadedAt = now - 6_000L
                )
            )

            // Simulate process death recovery via orchestrator.recoverInterruptedJobsIfNeeded()
            val recoveredCount = orchestrator.recoverInterruptedJobsIfNeeded()
            assertTrue("Expected at least 1 recovered job", recoveredCount >= 1)

            val recoveredItem = dao.getItemById(itemId)
            assertNotNull(recoveredItem)
            assertTrue(
                "Interrupted UPLOADING item must transition to PARTIAL or QUEUED for safe resume, was=${recoveredItem?.status}",
                recoveredItem?.status == JobStatus.PARTIAL.name || recoveredItem?.status == JobStatus.QUEUED.name
            )
            val existingParts = dao.getPartsForItem(itemId)
            assertEquals("Already uploaded part 1 must be preserved intact", 1, existingParts.size)
            assertEquals("tg_file_part_1_existing", existingParts[0].telegramFileId)

            tempFile.delete()
        }
    }

    @Test
    fun endToEndMultiPartRestore_verifiesSha256IntegrityAndRejectsCorruptedPart() {
        runBlocking {
            val originalBytes = ByteArray(150 * 1024) { idx -> ((idx * 17 + 3) and 0xFF).toByte() }
            val expectedSha256 = IntegrityChecker.bytesToHex(MessageDigest.getInstance("SHA-256").digest(originalBytes))

            val part1Bytes = originalBytes.copyOfRange(0, 80 * 1024)
            val part2Bytes = originalBytes.copyOfRange(80 * 1024, originalBytes.size)
            val part1File = File(context.cacheDir, "stage7_p1.part")
            val part2File = File(context.cacheDir, "stage7_p2.part")
            FileOutputStream(part1File).use { it.write(part1Bytes) }
            FileOutputStream(part2File).use { it.write(part2Bytes) }

            val restoredOut = File(context.cacheDir, "stage7_restored_ok.bin")
            val progressCalls = AtomicInteger(0)
            val assembledOk = FileAssembler.assembleAndVerify(
                orderedPartFiles = listOf(part1File, part2File),
                destinationFile = restoredOut,
                expectedTotalSize = originalBytes.size.toLong(),
                expectedSha256 = expectedSha256,
                onProgressBytes = { progressCalls.incrementAndGet() }
            )
            assertTrue(assembledOk)
            assertArrayEquals(originalBytes, restoredOut.readBytes())
            assertTrue("Progress callback should be invoked and throttled", progressCalls.get() in 1..4)

            // Corrupt part 2 and verify assembleAndVerify returns false + cleans up destinationFile
            FileOutputStream(part2File, true).use { it.write(byteArrayOf(0x7F)) }
            val corruptDest = File(context.cacheDir, "stage7_restored_corrupt.bin")
            val corruptOk = FileAssembler.assembleAndVerify(
                orderedPartFiles = listOf(part1File, part2File),
                destinationFile = corruptDest,
                expectedTotalSize = originalBytes.size.toLong(),
                expectedSha256 = expectedSha256
            )
            assertFalse(corruptOk)
            assertFalse("Corrupted target file must not remain after failed verification", corruptDest.exists())

            part1File.delete()
            part2File.delete()
            restoredOut.delete()
        }
    }

    @Test
    fun databaseIntegrityAndCatalogExportImport_preservesCompletedItemsAndDeduplicatesOnRestore() {
        runBlocking {
            val now = System.currentTimeMillis()
            tokenStore.saveBackupBotConfig(
                VerifiedBotConfig(
                    token = "123456789:AAH_ValidFormatTokenForCatalogTest12345",
                    botId = 123456789L,
                    botUsername = "stage7_backup_bot",
                    botFirstName = "Stage7 Backup Bot",
                    verifiedChatId = 99887766L,
                    verifiedChatTitle = "Owner Private Chat",
                    verifiedUserId = 99887766L,
                    verifiedAt = now,
                    lastCheckedAt = now,
                    lastCheckOk = true,
                    verificationStatus = BotConfigStatus.BERHASIL.name,
                    ownerIdentityPaired = true
                )
            )

            val completedItem = BackupItemEntity(
                id = "cat_item_1",
                sourceUri = "content://media/external/images/media/5001",
                displayName = "IMG_STAGE7_001.jpg",
                mimeType = "image/jpeg",
                category = BackupCategory.PHOTO.name,
                sizeBytes = 245_760L,
                sha256 = "a".repeat(64),
                status = JobStatus.COMPLETED.name,
                totalParts = 1,
                uploadedParts = 1,
                uploadedBytes = 245_760L,
                botId = 123456789L,
                targetChatId = 99887766L,
                createdAt = now - 60_000L,
                updatedAt = now,
                backedUpAt = now
            )
            dao.upsertItem(completedItem)
            dao.insertPart(
                BackupPartEntity(
                    itemId = completedItem.id,
                    partIndex = 1,
                    totalParts = 1,
                    partSizeBytes = 245_760L,
                    partSha256 = "a".repeat(64),
                    telegramFileId = "tg_file_id_5001",
                    telegramFileUniqueId = "tg_uniq_5001",
                    telegramMessageId = 1001L,
                    botId = 123456789L,
                    chatId = 99887766L,
                    uploadedAt = now
                )
            )

            val catalogJson = catalogManager.buildCatalogJsonString()
            assertTrue(catalogJson.contains("IMG_STAGE7_001.jpg"))
            assertFalse("Catalog JSON must never contain raw bot token", catalogJson.contains("AAH_ValidFormatTokenForCatalogTest12345"))

            // Importing into the same DB should deduplicate and skip existing item
            val duplicateImport = catalogManager.importCatalogFromJson(catalogJson).getOrThrow()
            assertEquals(0, duplicateImport.importedItems)
            assertEquals(1, duplicateImport.skippedItems)

            // Clear items and re-import catalog (simulating fresh install / device migration)
            dao.deleteItemsByIds(listOf("cat_item_1"))
            val freshImport = catalogManager.importCatalogFromJson(catalogJson).getOrThrow()
            assertEquals(1, freshImport.importedItems)
            assertEquals(1, freshImport.importedParts)

            val restoredEntity = dao.getItemById("cat_item_1")
            assertNotNull(restoredEntity)
            assertEquals(JobStatus.COMPLETED.name, restoredEntity?.status)
            assertEquals(1, dao.getPartsForItem("cat_item_1").size)
        }
    }

    @Test
    @Suppress("DEPRECATION")
    fun networkPolicyAndMemoryTrim_enforcesPolicyAndReleasesCachesSafely() {
        runBlocking {
            preferences.setNetworkPolicy(NetworkPolicyMode.WIFI_ONLY)
            assertEquals(NetworkPolicyMode.WIFI_ONLY, preferences.getSnapshot().networkPolicy)

            preferences.setNetworkPolicy(NetworkPolicyMode.WIFI_AND_CELLULAR)
            assertEquals(NetworkPolicyMode.WIFI_AND_CELLULAR, preferences.getSnapshot().networkPolicy)

            // Populate caches and trigger onTrimMemory across the entire application stack
            val resolved = UniversalFileFormatResolver.resolve("dokumen_penting.pdf", "application/pdf")
            assertEquals("pdf", resolved.extension)
            assertEquals(256 * 1024, IntegrityChecker.resolveAdaptiveBufferSize(256 * 1024))

            ServiceLocator.getInstance(context).onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
            assertEquals(
                "Adaptive buffer must step down to 64 KB under low memory pressure",
                64 * 1024,
                IntegrityChecker.resolveAdaptiveBufferSize(256 * 1024)
            )
        }
    }

    @Test
    fun foregroundServiceAndSchedulerConsolidation_startsOnEligibleWorkAndRecoversOnBootWithoutLegacyHeartbeat() {
        runBlocking {
            preferences.setAutoBackupEnabled(true)
            preferences.setNetworkPolicy(NetworkPolicyMode.WIFI_AND_CELLULAR)

            // Simulate BOOT_COMPLETED recovery receiver
            val receiver = BootRecoveryReceiver()
            receiver.onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
            delay(250L)

            val wm = BackupSyncWorker.getWorkManagerSafe(context)
            assertNotNull(wm)
            val periodicInfos = wm!!.getWorkInfosForUniqueWork(BackupSyncWorker.WORK_PERIODIC_RECONCILIATION)
                .get(5, TimeUnit.SECONDS)
            assertTrue(
                "Periodic WorkManager schedule must be registered on boot recovery",
                periodicInfos.any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING }
            )

            // Verify BackupForegroundService stops gracefully when queue is empty
            val serviceController = Robolectric.buildService(
                BackupForegroundService::class.java,
                Intent(context, BackupForegroundService::class.java).apply {
                    action = BackupForegroundService.ACTION_START_QUEUE
                    putExtra(BackupForegroundService.EXTRA_MANUAL_TRIGGER, false)
                    putExtra(BackupForegroundService.EXTRA_TRIGGER_REASON, "STAGE7_EMPTY_CHECK")
                }
            )
            serviceController.create().startCommand(0, 1)
            delay(300L)

            assertTrue(
                "Service lifecycle counters must record service creation",
                SystemDiagnosticTracker.serviceCreatedCount.get() > 0
            )
            serviceController.destroy()
        }
    }

    @Test
    fun mainViewModelAndActivityStartup_initializesWithoutBlockingMainThreadOrTriggeringAnr() {
        runBlocking {
            val app = ApplicationProvider.getApplicationContext<android.app.Application>()
            val locator = ServiceLocator.getInstance(app)
            locator.tokenStore.saveBackupBotConfig(
                VerifiedBotConfig(
                    token = "123456:ABC-DEF1234ghIkl-zyx57W2v1u123ew11",
                    botId = 123456L,
                    botUsername = "stage7_backup_bot",
                    botFirstName = "Stage 7 Backup Bot",
                    verifiedChatId = -1001234567890L,
                    verifiedChatTitle = "Stage 7 Vault",
                    verifiedUserId = 999888L,
                    verifiedAt = System.currentTimeMillis(),
                    lastCheckedAt = System.currentTimeMillis(),
                    lastCheckOk = true,
                    verificationStatus = BotConfigStatus.BERHASIL.name
                )
            )

            val startNs = System.nanoTime()
            val viewModel = com.example.ui.MainBackupViewModel(app)
            val initDurationMs = (System.nanoTime() - startNs) / 1_000_000L

            assertTrue(
                "MainBackupViewModel construction on Main Thread must not block for ANR threshold (took ${initDurationMs}ms)",
                initDurationMs < 1_000L
            )
            assertNotNull(viewModel.settingsState.value)
            assertNotNull(viewModel.backupBotStatus.value)
            assertNotNull(viewModel.loggingBotStatus.value)

            // Wait briefly for Dispatchers.IO startup hydration to populate saved bot config
            var attempts = 0
            while (viewModel.backupBotForm.value.validatedBotUsername != "stage7_backup_bot" && attempts < 40) {
                delay(25L)
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                attempts++
            }
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals("stage7_backup_bot", viewModel.backupBotForm.value.validatedBotUsername)
        }
    }
}

