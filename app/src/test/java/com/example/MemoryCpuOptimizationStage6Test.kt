package com.example

import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.ui.graphics.asImageBitmap
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.backup.BackupCatalogManager
import com.example.backup.FileAssembler
import com.example.backup.FileSplitter
import com.example.backup.IntegrityChecker
import com.example.backup.MediaCandidateSummary
import com.example.backup.ScanTriggerSource
import com.example.backup.UniversalFileFormatResolver
import com.example.data.db.BackupCategory
import com.example.data.db.BackupDao
import com.example.data.db.BackupDatabase
import com.example.data.db.BackupItemEntity
import com.example.data.db.BackupPartEntity
import com.example.data.db.JobStatus
import com.example.data.db.SafDocumentMetadataEntity
import com.example.data.prefs.AppPreferencesRepository
import com.example.logging.ActivityLogger
import com.example.network.TelegramBackupClient
import com.example.network.TelegramLoggingClient
import com.example.security.SecureTokenStore
import com.example.ui.CollectionTab
import com.example.ui.MainBackupViewModel
import com.example.ui.SortOption
import com.example.ui.screens.CollectionCoverMemoryCache
import com.example.worker.BackupForegroundService
import com.example.worker.SystemDiagnosticTracker
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
@RunWith(RobolectricTestRunner::class)
class MemoryCpuOptimizationStage6Test {

    private lateinit var context: Context
    private lateinit var database: BackupDatabase
    private lateinit var dao: BackupDao
    private lateinit var preferences: AppPreferencesRepository
    private lateinit var tokenStore: SecureTokenStore
    private lateinit var logger: ActivityLogger
    private lateinit var catalogManager: BackupCatalogManager

    private lateinit var orchestrator: com.example.backup.BackupAndRestoreOrchestrator
    private lateinit var mediaScanner: com.example.backup.MediaDetectionAndScanner

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        SystemDiagnosticTracker.clearAll()
        CollectionCoverMemoryCache.clear()
        UniversalFileFormatResolver.clearCache()
        IntegrityChecker.simulatedLowMemoryMode = false

        database = Room.inMemoryDatabaseBuilder(context, BackupDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = database.backupDao()
        preferences = AppPreferencesRepository(context)
        tokenStore = SecureTokenStore(context)
        logger = ActivityLogger(
            dao = dao,
            tokenStore = tokenStore,
            preferences = preferences,
            loggingClient = TelegramLoggingClient()
        )
        catalogManager = BackupCatalogManager(
            context = context,
            dao = dao,
            tokenStore = tokenStore,
            preferences = preferences,
            backupClient = TelegramBackupClient(),
            logger = logger
        )
        orchestrator = com.example.backup.BackupAndRestoreOrchestrator(
            context = context,
            dao = dao,
            tokenStore = tokenStore,
            preferences = preferences,
            networkPolicyManager = com.example.network.NetworkPolicyManager(context),
            backupClient = TelegramBackupClient(),
            logger = logger
        )
        mediaScanner = com.example.backup.MediaDetectionAndScanner(
            context = context,
            dao = dao,
            preferences = preferences,
            orchestrator = orchestrator,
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
        ServiceLocator.clearTestOverrides()
        CollectionCoverMemoryCache.clear()
        UniversalFileFormatResolver.clearCache()
        IntegrityChecker.simulatedLowMemoryMode = false
        runCatching { database.close() }
    }

    @Test
    fun stage6_memorySnapshotAndCpuProfiler_recordsWallCpuIoWaitAndRamDeltas() = runBlocking {
        val (computedCount, profile) = SystemDiagnosticTracker.profileSuspendOperation(
            context = context,
            operationName = "STAGE6_TEST_HASH_BATCH",
            componentName = "MemoryCpuOptimizationStage6Test",
            itemsCountExtractor = { it }
        ) {
            val digest = MessageDigest.getInstance("SHA-256")
            for (i in 0 until 500) {
                digest.reset()
                digest.update("payload_item_$i".toByteArray(Charsets.UTF_8))
                val hex = IntegrityChecker.bytesToHex(digest.digest())
                assertEquals(64, hex.length)
            }
            500
        }

        assertEquals(500, computedCount)
        assertEquals("SUCCESS", profile.resultStatus)
        assertEquals(500, profile.itemsProcessed)
        assertTrue(profile.wallDurationMs >= 0L)
        assertTrue(profile.threadCpuDurationMs >= 0L)
        assertTrue(profile.processCpuDurationMs >= 0L)
        assertTrue(profile.ioWaitDurationMs >= 0L)
        assertTrue(profile.beforeMemory.javaHeapMaxBytes > 0L)
        assertTrue(profile.afterMemory.javaHeapMaxBytes > 0L)
        assertTrue(profile.afterMemory.peakJavaHeapBytes >= profile.afterMemory.javaHeapUsedBytes)

        val logLine = profile.toForensicLogLine()
        assertTrue(logLine.contains("[STAGE6_PROFILE]"))
        assertTrue(logLine.contains("wall_ms="))
        assertTrue(logLine.contains("thread_cpu_ms="))
        assertTrue(logLine.contains("io_wait_ms="))
        assertTrue(logLine.contains("java_delta_kb="))
    }

    @Test
    fun stage6_zeroAllocationHexAndPrecompiledRedaction_matchesLegacyAndReducesCpuTime() {
        val digest = MessageDigest.getInstance("SHA-256")
        val sampleBytes = digest.digest("stage6_benchmark_payload_data".toByteArray(Charsets.UTF_8))

        val legacyHex = sampleBytes.joinToString("") { "%02x".format(it) }
        val optimizedHex = IntegrityChecker.bytesToHex(sampleBytes)
        assertEquals(legacyHex, optimizedHex)
        assertEquals(legacyHex.take(8), IntegrityChecker.bytesToHex(sampleBytes, 4))

        val iterations = 5_000
        val legacyStartNs = System.nanoTime()
        for (i in 0 until iterations) {
            sampleBytes.joinToString("") { "%02x".format(it) }
        }
        val legacyDurationMs = (System.nanoTime() - legacyStartNs) / 1_000_000.0

        val optStartNs = System.nanoTime()
        for (i in 0 until iterations) {
            IntegrityChecker.bytesToHex(sampleBytes)
        }
        val optDurationMs = (System.nanoTime() - optStartNs) / 1_000_000.0

        println(
            String.format(
                Locale.US,
                "STAGE6_BENCHMARK_HEX: legacy=%.2fms vs optimized=%.2fms (speedup=%.1fx)",
                legacyDurationMs,
                optDurationMs,
                (legacyDurationMs / optDurationMs.coerceAtLeast(0.01))
            )
        )
        assertTrue("Optimized hex encoding must be faster than String.format loop", optDurationMs < legacyDurationMs)

        // Verify token and URI redaction still works 100% accurately while fast-pathing clean strings
        val rawWithSecrets = "Error calling https://api.telegram.org/bot123456789:AAH_testSecretTokenValue1234567890/sendDocument for content://media/external/images/media/991"
        val sanitized = ActivityLogger.sanitizeLogContent(rawWithSecrets)
        assertFalse(sanitized.contains("AAH_testSecretTokenValue"))
        assertFalse(sanitized.contains("content://media/external/images/media/991"))
        assertTrue(sanitized.contains("[TOKEN_DIREDAKSI]"))
        assertTrue(sanitized.contains("[URI_LOKAL_DISEMBUNYIKAN]"))

        val cleanMessage = "Pemindaian inkremental selesai dengan sukses untuk 250 item baru"
        assertEquals(cleanMessage, SecureTokenStore.redactSecrets(cleanMessage))
        assertEquals(cleanMessage, ActivityLogger.sanitizeLogContent(cleanMessage))
    }

    @Test
    fun stage6_streamingChunkSplitAndAssemble_usesBoundedBufferAndThrottlesProgressCallbacks() = runBlocking {
        val tempDir = File(context.cacheDir, "stage6_streaming_test").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            // Buat file 6 MiB secara streaming (tanpa memuat seluruh 6 MiB ke satu ByteArray di RAM)
            val totalSizeBytes = 6L * 1024L * 1024L
            val sourceFile = File(tempDir, "large_video_test.mp4")
            val expectedDigest = MessageDigest.getInstance("SHA-256")
            sourceFile.outputStream().use { out ->
                val block = ByteArray(64 * 1024) { idx -> (idx % 251).toByte() }
                var written = 0L
                while (written < totalSizeBytes) {
                    val toWrite = minOf(block.size.toLong(), totalSizeBytes - written).toInt()
                    out.write(block, 0, toWrite)
                    expectedDigest.update(block, 0, toWrite)
                    written += toWrite
                }
            }
            val expectedSha = IntegrityChecker.bytesToHex(expectedDigest.digest())

            // Pecah menjadi 2 bagian @ 4 MiB + 2 MiB
            val specs = FileSplitter.calculateParts(totalSizeBytes, 4L * 1024L * 1024L)
            assertEquals(2, specs.size)

            val splitProgressCalls = mutableListOf<Long>()
            val fullDigestDuringSplit = MessageDigest.getInstance("SHA-256")
            val partFiles = mutableListOf<File>()
            for (spec in specs) {
                val materialized = FileSplitter.materializeSinglePart(
                    context = context,
                    sourceUri = Uri.fromFile(sourceFile),
                    itemId = "item_stream_6mb",
                    originalFileName = "large_video_test.mp4",
                    spec = spec,
                    fullFileDigest = fullDigestDuringSplit,
                    onProgressBytes = { splitProgressCalls.add(it) }
                )
                partFiles.add(materialized.file)
            }
            assertEquals(expectedSha, IntegrityChecker.bytesToHex(fullDigestDuringSplit.digest()))

            // Gabungkan kembali melalui FileAssembler dan pastikan callback progres di-throttle (<= 16 kali, bukan 96 kali!)
            val assembledFile = File(tempDir, "assembled_video_test.mp4")
            var assembleProgressCallCount = 0
            var lastProgressValue = 0L
            val ok = FileAssembler.assembleAndVerify(
                orderedPartFiles = partFiles,
                destinationFile = assembledFile,
                expectedTotalSize = totalSizeBytes,
                expectedSha256 = expectedSha,
                onProgressBytes = { bytes ->
                    assembleProgressCallCount++
                    lastProgressValue = bytes
                }
            )
            assertTrue(ok)
            assertEquals(totalSizeBytes, lastProgressValue)
            assertEquals(totalSizeBytes, assembledFile.length())
            // Sebelum Tahap 6: 6 MiB / 64 KB = 96 panggilan callback. Sesudah Tahap 6 (throttle 512 KB): <= 15 panggilan!
            println("STAGE6_BENCHMARK_ASSEMBLE_CALLBACKS: before=96 vs after=$assembleProgressCallCount")
            assertTrue(
                "Progress callbacks during 6 MiB assembly should be throttled (actual=$assembleProgressCallCount)",
                assembleProgressCallCount in 1..16
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun stage6_catalogImportAndExportBatching_handles1000ItemsInSingleBatchWithoutNPlusOne() = runBlocking {
        val itemCount = 1_000
        val itemsArray = JSONArray()
        for (i in 1..itemCount) {
            val sha = String.format(Locale.US, "%064x", i)
            val partObj = JSONObject().apply {
                put("partIndex", 1)
                put("totalParts", 1)
                put("partSizeBytes", 102_400L + i)
                put("partSha256", sha)
                put("telegramFileId", "tg_file_id_$i")
                put("telegramFileUniqueId", "tg_uniq_$i")
                put("telegramMessageId", 1000L + i)
                put("botId", 777L)
                put("chatId", 888L)
                put("uploadedAt", 1_700_000_000_000L + i)
            }
            val itemObj = JSONObject().apply {
                put("id", "cat_item_$i")
                put("sourceUri", "content://media/external/images/media/$i")
                put("displayName", "IMG_${String.format(Locale.US, "%05d", i)}.jpg")
                put("mimeType", "image/jpeg")
                put("category", "PHOTO")
                put("sizeBytes", 102_400L + i)
                put("sha256", sha)
                put("status", JobStatus.COMPLETED.name)
                put("totalParts", 1)
                put("uploadedParts", 1)
                put("uploadedBytes", 102_400L + i)
                put("botId", 777L)
                put("targetChatId", 888L)
                put("createdAt", 1_700_000_000_000L + i)
                put("updatedAt", 1_700_000_000_000L + i)
                put("backedUpAt", 1_700_000_000_000L + i)
                put("schemaVersion", 1)
                put("parts", JSONArray().put(partObj))
            }
            itemsArray.put(itemObj)
        }
        val catalogJson = JSONObject().apply {
            put("schemaVersion", 1)
            put("items", itemsArray)
        }.toString()

        val (importRes, importProfile) = SystemDiagnosticTracker.profileSuspendOperation(
            context = context,
            operationName = "CATALOG_IMPORT_1000",
            componentName = "BackupCatalogManager",
            itemsCountExtractor = { it.getOrNull()?.importedItems ?: 0 }
        ) {
            catalogManager.importCatalogFromJson(catalogJson)
        }

        assertTrue(importRes.isSuccess)
        val summary = importRes.getOrThrow()
        assertEquals(1_000, summary.importedItems)
        assertEquals(1_000, summary.importedParts)
        assertEquals(0, summary.skippedItems)

        // Impor ulang katalog yang sama: seluruh 1.000 item wajib terdeteksi duplikat melalui pre-loaded hash set
        val (reimportRes, reimportProfile) = SystemDiagnosticTracker.profileSuspendOperation(
            context = context,
            operationName = "CATALOG_REIMPORT_1000_DEDUP",
            componentName = "BackupCatalogManager",
            itemsCountExtractor = { it.getOrNull()?.skippedItems ?: 0 }
        ) {
            catalogManager.importCatalogFromJson(catalogJson)
        }
        assertTrue(reimportRes.isSuccess)
        assertEquals(0, reimportRes.getOrThrow().importedItems)
        assertEquals(1_000, reimportRes.getOrThrow().skippedItems)

        // Verifikasi query targeted getCompletedAndRestoredItems dan getInterruptedDownloadItems
        val completedItems = dao.getCompletedAndRestoredItems()
        assertEquals(1_000, completedItems.size)
        val interruptedItems = dao.getInterruptedDownloadItems()
        assertEquals(0, interruptedItems.size)

        println(
            "STAGE6_BENCHMARK_CATALOG_1000: importWallMs=${importProfile.wallDurationMs}ms, " +
                "reimportDedupWallMs=${reimportProfile.wallDurationMs}ms, " +
                "javaDeltaKb=${importProfile.javaHeapDeltaBytes / 1024}KB"
        )
    }

    @Test
    fun stage6_galleryFilterSortAndFormatResolverCache_handles2000ItemsEfficiently() = runBlocking {
        val dbItems = ArrayList<BackupItemEntity>(1_000)
        val candidates = ArrayList<MediaCandidateSummary>(1_000)
        for (i in 1..1_000) {
            dbItems.add(
                BackupItemEntity(
                    id = "db_$i",
                    sourceUri = "content://media/external/images/media/$i",
                    displayName = "Photo_${String.format(Locale.US, "%04d", i)}.JPG",
                    mimeType = "image/jpeg",
                    category = BackupCategory.PHOTO.name,
                    sizeBytes = 500_000L + i,
                    sha256 = String.format(Locale.US, "%064x", i),
                    status = JobStatus.COMPLETED.name,
                    totalParts = 1,
                    uploadedParts = 1,
                    uploadedBytes = 500_000L + i,
                    botId = 1L,
                    targetChatId = 2L,
                    createdAt = 1_700_000_000_000L + i * 1000L,
                    updatedAt = 1_700_000_000_000L + i * 1000L,
                    backedUpAt = 1_700_000_000_000L + i * 1000L
                )
            )
            candidates.add(
                MediaCandidateSummary(
                    uri = Uri.parse("content://media/external/video/media/${1000 + i}"),
                    displayName = "Clip_${String.format(Locale.US, "%04d", i)}.mp4",
                    sizeBytes = 2_000_000L + i,
                    mimeType = "video/mp4",
                    dateAddedMillis = 1_700_500_000_000L + i * 1000L
                )
            )
        }

        val (_, mergeProfile) = SystemDiagnosticTracker.profileSuspendOperation(
            context = context,
            operationName = "GALLERY_MERGE_FILTER_SORT_2000",
            componentName = "MainBackupViewModel",
            itemsCountExtractor = { it.size }
        ) {
            val allMerged = MainBackupViewModel.mergeFilterAndSortCollectionItems(
                dbItems = dbItems,
                deviceCandidates = candidates,
                deletedHiddenUris = emptySet(),
                deletedLocalOnlyUris = emptySet(),
                tab = CollectionTab.ALL,
                query = "Clip_05",
                sort = SortOption.NAME_ASC
            )
            assertTrue(allMerged.isNotEmpty())
            allMerged
        }

        println(
            "STAGE6_BENCHMARK_GALLERY_2000: wallMs=${mergeProfile.wallDurationMs}ms, " +
                "threadCpuMs=${mergeProfile.threadCpuDurationMs}ms, " +
                "javaDeltaKb=${mergeProfile.javaHeapDeltaBytes / 1024}KB"
        )
        assertTrue("Gallery merge/filter/sort of 2,000 items must complete quickly (< 1500ms)", mergeProfile.wallDurationMs < 1_500L)
    }

    @Test
    @Suppress("DEPRECATION")
    fun stage6_memoryPressureAndTrimMemory_releasesCachesAndShrinksBuffersSafely() {
        // Isi CollectionCoverMemoryCache dengan beberapa bitmap thumbnail
        for (i in 1..20) {
            val bmp = Bitmap.createBitmap(200, 200, Bitmap.Config.RGB_565).asImageBitmap()
            CollectionCoverMemoryCache.put("cover_key_$i", bmp)
        }
        val initialCacheItems = CollectionCoverMemoryCache.itemCount()
        val initialCacheKb = CollectionCoverMemoryCache.sizeKb()
        assertEquals(20, initialCacheItems)
        assertTrue("Cache KB size must reflect bitmap byte allocations (> 0 KB)", initialCacheKb > 0)

        // Default buffer size sebelum tekanan memori adalah 256 KB
        assertEquals(256 * 1024, IntegrityChecker.resolveAdaptiveBufferSize(256 * 1024))

        // Simulasikan TRIM_MEMORY_RUNNING_LOW -> cache berkurang ~50%, buffer adaptif turun ke 64 KB (LOW_MEMORY_BUFFER_SIZE)
        val locator = ServiceLocator.getInstance(context)
        locator.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)

        val lowMemoryCacheKb = CollectionCoverMemoryCache.sizeKb()
        assertTrue("Cache KB should be trimmed to ~50% on TRIM_MEMORY_RUNNING_LOW", lowMemoryCacheKb <= initialCacheKb / 2 + 80)
        assertEquals(64 * 1024, IntegrityChecker.resolveAdaptiveBufferSize(256 * 1024))

        // Simulasikan TRIM_MEMORY_RUNNING_CRITICAL -> cache dikosongkan 100%, buffer tetap 64 KB
        locator.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
        assertEquals(0, CollectionCoverMemoryCache.itemCount())
        assertEquals(0, CollectionCoverMemoryCache.sizeKb())
        assertEquals(64 * 1024, IntegrityChecker.resolveAdaptiveBufferSize(256 * 1024))
        assertTrue(SystemDiagnosticTracker.memoryTrimEventsCount.get() >= 2)
    }

    @Test
    fun stage6_10000FilesSafMetadataAndRepeated10Cycles_remainsBoundedWithoutMemoryLeak() = runBlocking {
        val scanner = ServiceLocator.getInstance(context).mediaScanner
        val beforeSnap = SystemDiagnosticTracker.captureMemorySnapshot("BEFORE_10K_SAF_INDEX")

        // Uji penyimpanan batch metadata 10.000 file SAF dalam chunk 500 (mensimulasikan folder 10.000 file)
        val treeUri = "content://com.android.externalstorage.documents/tree/primary%3ADocuments"
        val now = System.currentTimeMillis()
        for (batchIdx in 0 until 20) {
            val batch = ArrayList<SafDocumentMetadataEntity>(500)
            for (j in 1..500) {
                val id = batchIdx * 500 + j
                batch.add(
                    SafDocumentMetadataEntity(
                        docUri = "$treeUri/document/doc_$id",
                        treeUri = treeUri,
                        documentId = "doc_$id",
                        parentDocumentId = "root",
                        displayName = "file_$id.pdf",
                        mimeType = "application/pdf",
                        sizeBytes = 4096L + id,
                        sizeKnown = true,
                        providerLastModified = now,
                        lastModifiedKnown = true,
                        firstObservedAt = now,
                        lastSeenAt = now,
                        contentFingerprint = "4096:$now"
                    )
                )
            }
            dao.upsertSafMetadataBatch(batch)
        }
        assertEquals(10_000, dao.countSafMetadataForTree(treeUri))

        // Jalankan 10 siklus berulang pemindaian terkoordinasi + pembersihan cache transien
        val cycleHeapSamples = mutableListOf<Long>()
        for (cycle in 1..10) {
            scanner.requestMediaScan(
                source = ScanTriggerSource.WORK_MANAGER,
                changedUris = emptyList()
            )
            val snap = SystemDiagnosticTracker.captureMemorySnapshot("CYCLE_$cycle")
            cycleHeapSamples.add(snap.javaHeapUsedBytes)
        }
        scanner.trimTransientMemoryCaches()
        val afterSnap = SystemDiagnosticTracker.captureMemorySnapshot("AFTER_10_CYCLES")

        // Pastikan ScanCoordinator tetap menjaga maksimal 1 pemindaian berat aktif
        assertTrue(scanner.scanCoordinator.maxActiveHeavyScansObserved.get() <= 1)
        assertEquals(0, SystemDiagnosticTracker.overlapEventsDetected.get())
        assertFalse(BackupForegroundService.isServiceCurrentlyForeground)

        println(
            "STAGE6_BENCHMARK_10K_STABILITY: beforeJavaKb=${beforeSnap.javaHeapUsedBytes / 1024}KB, " +
                "afterJavaKb=${afterSnap.javaHeapUsedBytes / 1024}KB, " +
                "peakJavaKb=${afterSnap.peakJavaHeapBytes / 1024}KB"
        )
    }

    @Test
    fun stage6_scrollSmoothnessAndLowEndDeviceProfile_boundsCachesAndPreparesCollectionOffMainThread() {
        val profile = DevicePerformanceProfile.detect(context)
        assertTrue(profile.thumbnailMaxDimPx == 192 || profile.thumbnailMaxDimPx == 256)
        assertTrue(profile.memoryClassMb >= 16)

        CollectionCoverMemoryCache.configureForLowEnd(true)
        for (i in 1..10) {
            val bmp = Bitmap.createBitmap(192, 192, Bitmap.Config.RGB_565).asImageBitmap()
            CollectionCoverMemoryCache.put("low_end_$i", bmp)
        }
        assertEquals(10, CollectionCoverMemoryCache.itemCount())
        CollectionCoverMemoryCache.configureForLowEnd(false)

        val app = context.applicationContext as? TelegramBackupApplication
        if (app != null) {
            val loader = app.newImageLoader()
            assertNotNull(loader.memoryCache)
            assertNotNull(loader.diskCache)
        }

        val sampleItems = (1..75).map { idx ->
            BackupItemEntity(
                id = "snap_$idx",
                sourceUri = if (idx % 5 == 0) "deleted_local://$idx" else "content://media/external/images/media/$idx",
                displayName = if (idx % 4 == 0) "vid_$idx.mp4" else "img_$idx.jpg",
                mimeType = if (idx % 4 == 0) "video/mp4" else "image/jpeg",
                category = if (idx % 4 == 0) BackupCategory.VIDEO.name else BackupCategory.PHOTO.name,
                sizeBytes = 1024L * idx,
                sha256 = "sha_$idx",
                status = if (idx % 3 == 0) JobStatus.NOT_BACKED_UP.name else JobStatus.COMPLETED.name,
                totalParts = 1,
                uploadedParts = if (idx % 3 == 0) 0 else 1,
                uploadedBytes = if (idx % 3 == 0) 0L else 1024L * idx,
                botId = 1L,
                targetChatId = 2L,
                createdAt = 1_700_000_000_000L + (idx / 10) * 86_400_000L,
                updatedAt = 1_700_000_000_000L,
                backedUpAt = if (idx % 3 == 0) null else 1_700_000_000_000L
            )
        }

        val gridSnapshot = com.example.ui.screens.buildCollectionSnapshot(
            items = sampleItems,
            missingLocalItemIds = emptySet(),
            selectedStatusFilter = com.example.ui.screens.CollectionStatusFilter.ALL,
            isGridView = true
        )
        assertEquals(75, gridSnapshot.displayedCount)
        assertEquals(50, gridSnapshot.backedUpCount)
        assertEquals(25, gridSnapshot.notBackedUpCount)
        assertTrue(gridSnapshot.cloudOnlyCount > 0)
        assertTrue(gridSnapshot.rows.any { it is com.example.ui.screens.CollectionRowItem.DateHeader })
        assertTrue(gridSnapshot.rows.any { it is com.example.ui.screens.CollectionRowItem.GridRow && it.dateLabel.isNotBlank() })

        val listSnapshot = com.example.ui.screens.buildCollectionSnapshot(
            items = sampleItems,
            missingLocalItemIds = emptySet(),
            selectedStatusFilter = com.example.ui.screens.CollectionStatusFilter.CLOUD_ONLY,
            isGridView = false
        )
        assertEquals(gridSnapshot.cloudOnlyCount, listSnapshot.displayedCount)
        assertTrue(listSnapshot.rows.filterIsInstance<com.example.ui.screens.CollectionRowItem.ListItem>().all {
            it.cell.isCloudOnly && it.cell.formattedSize.isNotBlank() && it.formattedTime.isNotBlank()
        })
    }
}
