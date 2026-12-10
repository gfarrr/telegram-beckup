package com.example

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.backup.BackupAndRestoreOrchestrator
import com.example.backup.ClassifiedUriType
import com.example.backup.CoalescedScanBatch
import com.example.backup.MediaDetectionAndScanner
import com.example.backup.ScanPriority
import com.example.backup.ScanRequest
import com.example.backup.ScanTriggerSource
import com.example.backup.ScanType
import com.example.data.db.BackupCategory
import com.example.data.db.BackupDatabase
import com.example.data.db.BackupItemEntity
import com.example.data.db.JobStatus
import com.example.data.db.MonitoredFolderEntity
import com.example.data.prefs.AppPreferencesRepository
import com.example.data.prefs.NetworkPolicyMode
import com.example.data.prefs.UploadSpeedMode
import com.example.logging.ActivityLogger
import com.example.network.NetworkPolicyManager
import com.example.network.TelegramApiResult
import com.example.network.TelegramBackupClient
import com.example.network.TelegramBotIdentity
import com.example.network.TelegramBotMemberPermissions
import com.example.network.TelegramChatInfo
import com.example.network.TelegramDocumentReceipt
import com.example.network.TelegramIncomingUpdate
import com.example.network.TelegramLoggingClient
import com.example.network.TelegramWebhookInfo
import com.example.security.SecureTokenStore
import com.example.worker.SystemDiagnosticTracker
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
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
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ScannerOptimizationStage3Test {

    private lateinit var context: Context
    private lateinit var db: BackupDatabase
    private lateinit var tokenStore: SecureTokenStore
    private lateinit var prefs: AppPreferencesRepository
    private lateinit var fakeBackupClient: Stage3FakeTelegramBackupClient
    private lateinit var fakeLoggingClient: Stage3FakeTelegramLoggingClient
    private lateinit var logger: ActivityLogger
    private lateinit var orchestrator: BackupAndRestoreOrchestrator
    private lateinit var scanner: MediaDetectionAndScanner
    private lateinit var tempRootDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        tempRootDir = File(context.cacheDir, "stage3_test_${System.nanoTime()}").apply { mkdirs() }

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
            prefs.setMaxConcurrentUploads(1)
            prefs.setUploadSpeedMode(UploadSpeedMode.SEDANG)
            prefs.setChunkSizeMiB(15)
            prefs.setAutoBackupEnabled(true)
            prefs.setCategoryEnabled(photos = true, videos = false, documents = false)
            prefs.setNetworkPolicy(NetworkPolicyMode.WIFI_AND_CELLULAR)
            prefs.resetMediaStoreCheckpoint("external_primary")
            prefs.updatePersistedPendingMediaUris(emptySet())
        }

        fakeBackupClient = Stage3FakeTelegramBackupClient()
        fakeLoggingClient = Stage3FakeTelegramLoggingClient()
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
        SystemDiagnosticTracker.clearAll()
    }

    @After
    fun tearDown() {
        scanner.stopContinuousBackgroundWatch()
        db.close()
        tempRootDir.deleteRecursively()
    }

    private fun createCompletedBackupEntity(
        id: String,
        sourceUri: String,
        displayName: String,
        mimeType: String,
        category: String,
        sizeBytes: Long,
        createdAt: Long
    ): BackupItemEntity = BackupItemEntity(
        id = id,
        sourceUri = sourceUri,
        displayName = displayName,
        mimeType = mimeType,
        category = category,
        sizeBytes = sizeBytes,
        sha256 = "sha256_$id",
        status = JobStatus.COMPLETED.name,
        totalParts = 1,
        uploadedParts = 1,
        uploadedBytes = sizeBytes,
        botId = 101L,
        targetChatId = 1001L,
        createdAt = createdAt,
        updatedAt = createdAt,
        backedUpAt = createdAt
    )

    /**
     * T1. Single MediaStore Item Notification:
     * ContentObserver menerima URI valid content://media/external/images/media/1001.
     * Sistem memproses item tersebut tanpa memindai ulang seluruh folder SAF.
     */
    @Test
    fun t1_singleMediaStoreItemNotification_processesDirectlyWithoutSafRescan() = runBlocking {
        // Tambahkan 1 folder SAF aktif untuk memastikan fast scan item MediaStore TIDAK memindai folder SAF
        val safTreeUri = DocumentsContract.buildTreeDocumentUri(Stage3FakeSafDocumentsProvider.AUTHORITY, "root_folder")
        db.backupDao().insertMonitoredFolder(
            MonitoredFolderEntity(
                treeUri = safTreeUri.toString(),
                displayName = "WorkDocs",
                enabled = true,
                addedAt = System.currentTimeMillis()
            )
        )
        Stage3FakeSafDocumentsProvider.addFile(
            parentDocId = "root_folder",
            docId = "root_folder/doc1.pdf",
            displayName = "doc1.pdf",
            mimeType = "application/pdf",
            sizeBytes = 4096L,
            lastModified = 1_700_000_000_000L
        )

        Stage3FakeMediaStoreProvider.addMediaRow(
            id = 1001L,
            displayName = "camera_shot_1001.jpg",
            mimeType = "image/jpeg",
            sizeBytes = 8192L,
            dateAddedSec = 1_700_000_100L,
            generationAdded = 10L,
            isPending = 0
        )

        val itemUri = Uri.parse("content://media/external/images/media/1001")
        assertEquals(ClassifiedUriType.MEDIASTORE_ITEM, scanner.classifyUri(itemUri))

        val result = scanner.scanCoordinator.submitScanAndAwait(
            ScanRequest(
                type = ScanType.MEDIASTORE_FAST,
                source = ScanTriggerSource.CONTENT_OBSERVER,
                priority = ScanPriority.NEW_FILE_EVENT,
                changedUris = setOf(itemUri.toString())
            )
        )

        assertEquals("SUCCESS", result.status)
        assertEquals(1, result.enqueuedCount)
        assertEquals(1, result.mediaStoreRowsExamined)
        assertEquals(1, result.mediaStoreNewRows)
        assertEquals(0, result.safDirectoriesExamined)
        assertEquals(0, result.safDocumentEntriesExamined)
        assertEquals(0, Stage3FakeSafDocumentsProvider.queryCount.get())

        val queuedItem = db.backupDao().findAnyByUri(itemUri.toString())
        assertNotNull(queuedItem)
        assertEquals("camera_shot_1001.jpg", queuedItem?.displayName)
    }

    /**
     * T2. MediaStore Pending File Completion:
     * File baru awalnya IS_PENDING = 1 -> dilewati & disimpan di daftar pending.
     * Setelah berubah menjadi IS_PENDING = 0 -> terdeteksi dan masuk antrean.
     */
    @Test
    fun t2_mediaStorePendingFileCompletion_skippedWhilePendingThenEnqueuedWhenReady() = runBlocking {
        Stage3FakeMediaStoreProvider.addMediaRow(
            id = 2002L,
            displayName = "burst_pending_2002.jpg",
            mimeType = "image/jpeg",
            sizeBytes = 12_288L,
            dateAddedSec = 1_700_000_200L,
            generationAdded = 20L,
            isPending = 1
        )

        val itemUri = Uri.parse("content://media/external/images/media/2002")

        // Scan 1: IS_PENDING = 1 -> harus dilewati namun dicatat di persistedPendingMediaUris
        val resPending = scanner.scanCoordinator.submitScanAndAwait(
            ScanRequest(
                type = ScanType.MEDIASTORE_FAST,
                source = ScanTriggerSource.CONTENT_OBSERVER,
                priority = ScanPriority.NEW_FILE_EVENT,
                changedUris = setOf(itemUri.toString())
            )
        )
        assertEquals(0, resPending.enqueuedCount)
        assertTrue(itemUri.toString() in prefs.getPersistedPendingMediaUris())

        // Sekarang kamera selesai menulis file: IS_PENDING = 0
        Stage3FakeMediaStoreProvider.updatePendingFlag(id = 2002L, isPending = 0, newSizeBytes = 16_384L)

        // Scan 2: meskipun dipicu lewat collection URI (atau URI item), pending URI yang tersimpan tetap diperiksa ulang
        val resReady = scanner.scanCoordinator.submitScanAndAwait(
            ScanRequest(
                type = ScanType.MEDIASTORE_FAST,
                source = ScanTriggerSource.CONTENT_OBSERVER,
                priority = ScanPriority.NEW_FILE_EVENT,
                changedUris = setOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI.toString())
            )
        )
        assertEquals(1, resReady.enqueuedCount)
        assertFalse(itemUri.toString() in prefs.getPersistedPendingMediaUris())

        val queuedItem = db.backupDao().findAnyByUri(itemUri.toString())
        assertNotNull(queuedItem)
        assertEquals(16_384L, queuedItem?.sizeBytes)
    }

    /**
     * T3. MediaStore Incremental Generation Scan:
     * Simulasikan 1.000 item lama dan 5 item baru.
     * Pemindaian inkremental hanya memproses perubahan baru tanpa memeriksa ulang 1.000 item lama.
     */
    @Test
    fun t3_mediaStoreIncrementalGenerationScan_processesOnlyNewDeltaItems() = runBlocking {
        // Masukkan 1.000 item lama yang sudah COMPLETED di DB dan MediaStore (generation 1..1000)
        val initialBatch = mutableListOf<BackupItemEntity>()
        for (i in 1..1000) {
            val id = i.toLong()
            val uriStr = "content://media/external/images/media/$id"
            Stage3FakeMediaStoreProvider.addMediaRow(
                id = id,
                displayName = "old_photo_$i.jpg",
                mimeType = "image/jpeg",
                sizeBytes = 2048L,
                dateAddedSec = 1_700_000_000L + i,
                generationAdded = id,
                isPending = 0,
                createDiskFile = false
            )
            db.backupDao().upsertItem(
                createCompletedBackupEntity(
                    id = "completed_$i",
                    sourceUri = uriStr,
                    displayName = "old_photo_$i.jpg",
                    mimeType = "image/jpeg",
                    category = BackupCategory.PHOTO.name,
                    sizeBytes = 2048L,
                    createdAt = 1_700_000_000_000L + i * 1000L
                )
            )
        }

        // Simpan checkpoint pada akhir 1.000 item lama
        prefs.saveMediaStoreCheckpoint(
            com.example.data.prefs.MediaStoreVolumeCheckpoint(
                volumeName = "external_primary",
                mediaStoreVersion = "v1",
                lastGenerationAdded = 1000L,
                lastGenerationModified = 1000L,
                lastDateAddedSec = 1_700_001_000L,
                lastDateModifiedSec = 1_700_001_000L,
                lastMaxMediaId = 1000L,
                initialBaselineEstablished = true
            )
        )

        // Tambahkan 5 item baru dengan generation 1001..1005
        for (i in 1001..1005) {
            val id = i.toLong()
            Stage3FakeMediaStoreProvider.addMediaRow(
                id = id,
                displayName = "new_photo_$i.jpg",
                mimeType = "image/jpeg",
                sizeBytes = 4096L,
                dateAddedSec = 1_700_002_000L + i,
                generationAdded = id,
                isPending = 0,
                createDiskFile = true
            )
        }

        val scanResult = scanner.scanCoordinator.submitScanAndAwait(
            ScanRequest(
                type = ScanType.MEDIASTORE_FAST,
                source = ScanTriggerSource.CONTENT_OBSERVER,
                priority = ScanPriority.NEW_FILE_EVENT,
                changedUris = setOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI.toString())
            )
        )

        assertEquals("SUCCESS", scanResult.status)
        assertEquals(5, scanResult.enqueuedCount)
        assertEquals(5, scanResult.mediaStoreRowsExamined)
        assertEquals(5, scanResult.mediaStoreNewRows)

        val updatedCheckpoint = prefs.getMediaStoreCheckpoint("external_primary")
        assertEquals(1005L, updatedCheckpoint.lastGenerationAdded)
        assertEquals(1005L, updatedCheckpoint.lastMaxMediaId)
    }

    /**
     * T4. MediaStore Version Reset Recovery:
     * Simulasikan perubahan MediaStore.getVersion().
     * Sistem mereset checkpoint dengan aman dan melakukan rekonsiliasi penuh tanpa duplikasi upload.
     */
    @Test
    fun t4_mediaStoreVersionResetRecovery_resetsCheckpointAndReconcilesWithoutDuplicates() = runBlocking {
        // 3 file lama sudah COMPLETED, namun generation di checkpoint tinggi (mis. 9999)
        for (i in 1..3) {
            val id = i.toLong()
            val uriStr = "content://media/external/images/media/$id"
            Stage3FakeMediaStoreProvider.addMediaRow(
                id = id,
                displayName = "existing_$i.jpg",
                mimeType = "image/jpeg",
                sizeBytes = 4096L,
                dateAddedSec = 1_700_000_000L + i,
                generationAdded = i.toLong(),
                isPending = 0,
                createDiskFile = true
            )
            db.backupDao().upsertItem(
                createCompletedBackupEntity(
                    id = "existing_done_$i",
                    sourceUri = uriStr,
                    displayName = "existing_$i.jpg",
                    mimeType = "image/jpeg",
                    category = BackupCategory.PHOTO.name,
                    sizeBytes = 4096L,
                    createdAt = 1_700_000_000_000L
                )
            )
        }
        // Tambahkan 2 file baru dengan generation rendah (4 dan 5) setelah database MediaStore perangkat dibangun ulang
        for (i in 4..5) {
            val id = i.toLong()
            Stage3FakeMediaStoreProvider.addMediaRow(
                id = id,
                displayName = "rebuilt_new_$i.jpg",
                mimeType = "image/jpeg",
                sizeBytes = 5120L,
                dateAddedSec = 1_700_000_100L + i,
                generationAdded = id,
                isPending = 0,
                createDiskFile = true
            )
        }

        // Checkpoint lama memiliki versi "v1" dan generation 9999 (lebih tinggi dari 4 & 5)
        prefs.saveMediaStoreCheckpoint(
            com.example.data.prefs.MediaStoreVolumeCheckpoint(
                volumeName = "external_primary",
                mediaStoreVersion = "v1",
                lastGenerationAdded = 9999L,
                lastGenerationModified = 9999L,
                lastDateAddedSec = 1_900_000_000L,
                lastDateModifiedSec = 1_900_000_000L,
                lastMaxMediaId = 9999L,
                initialBaselineEstablished = true
            )
        )

        // Ubah versi MediaStore menjadi "v2_rebuilt"
        scanner.customMediaStoreVersionProvider = { "v2_rebuilt" }

        val result = scanner.scanCoordinator.submitScanAndAwait(
            ScanRequest(
                type = ScanType.MEDIASTORE_FAST,
                source = ScanTriggerSource.CONTENT_OBSERVER,
                priority = ScanPriority.NEW_FILE_EVENT,
                changedUris = setOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI.toString())
            )
        )

        // Hanya 2 file baru yang di-enqueue, 3 file lama dilewati tanpa duplikasi
        assertEquals(2, result.enqueuedCount)
        assertEquals(3, result.mediaStoreSkippedKnown)

        val newCheckpoint = prefs.getMediaStoreCheckpoint("external_primary")
        assertEquals("v2_rebuilt", newCheckpoint.mediaStoreVersion)
        assertEquals(5L, newCheckpoint.lastGenerationAdded)
    }

    /**
     * T5. Large Batch Media Addition:
     * Tambahkan 250 foto baru sekaligus (melebihi batas lama 35/150).
     * Seluruh 250 foto harus ditemukan tanpa ada yang hilang.
     */
    @Test
    fun t5_largeBatchMediaAddition_discoversAll250NewPhotosWithoutTruncationLoss() = runBlocking {
        for (i in 1..250) {
            val id = (3000 + i).toLong()
            Stage3FakeMediaStoreProvider.addMediaRow(
                id = id,
                displayName = "burst_photo_$i.jpg",
                mimeType = "image/jpeg",
                sizeBytes = 2048L + i,
                dateAddedSec = 1_700_050_000L, // Timestamp sama persis untuk seluruh burst!
                generationAdded = (100 + i).toLong(),
                isPending = 0,
                createDiskFile = true
            )
        }

        val result = scanner.scanCoordinator.submitScanAndAwait(
            ScanRequest(
                type = ScanType.MEDIASTORE_FAST,
                source = ScanTriggerSource.CONTENT_OBSERVER,
                priority = ScanPriority.NEW_FILE_EVENT,
                changedUris = setOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI.toString())
            )
        )

        assertEquals(250, result.enqueuedCount)
        assertEquals(250, result.mediaStoreNewRows)
        val totalInDb = db.backupDao().getAllItemsSnapshot().size
        assertEquals(250, totalInDb)
    }

    /**
     * T6. SAF Initial Scan vs Incremental Scan:
     * Scan pertama mengindeks seluruh file di folder SAF.
     * Scan kedua tanpa perubahan harus melewati file yang tidak berubah dan tidak melakukan enqueue ulang.
     */
    @Test
    fun t6_safInitialScanVsIncrementalScan_skipsUnchangedFilesOnSecondScan() = runBlocking {
        val treeUri = DocumentsContract.buildTreeDocumentUri(Stage3FakeSafDocumentsProvider.AUTHORITY, "saf_docs")
        db.backupDao().insertMonitoredFolder(
            MonitoredFolderEntity(
                treeUri = treeUri.toString(),
                displayName = "SafDocs",
                enabled = true,
                addedAt = System.currentTimeMillis()
            )
        )

        for (i in 1..20) {
            Stage3FakeSafDocumentsProvider.addFile(
                parentDocId = "saf_docs",
                docId = "saf_docs/file_$i.txt",
                displayName = "file_$i.txt",
                mimeType = "text/plain",
                sizeBytes = 1024L + i,
                lastModified = 1_700_100_000_000L + i * 1000L
            )
        }

        // Scan 1 (Initial Scan): menemukan 20 dokumen baru dan mengindeksnya di saf_document_metadata
        val firstScan = scanner.scanCoordinator.submitScanAndAwait(
            ScanRequest(
                type = ScanType.SAF_INCREMENTAL,
                source = ScanTriggerSource.SAF_SCANNER,
                priority = ScanPriority.NEW_FILE_EVENT,
                safTreeUris = setOf(treeUri.toString()),
                scanAllSafFolders = false
            )
        )
        assertEquals(20, firstScan.enqueuedCount)
        assertEquals(20, firstScan.safNewDocuments)
        assertEquals(0, firstScan.safUnchangedDocuments)
        assertEquals(20, db.backupDao().countSafMetadataForTree(treeUri.toString()))

        val fdOpensAfterFirstScan = Stage3FakeSafDocumentsProvider.openFdCount.get()

        // Scan 2 (Incremental Scan tanpa perubahan): semua 20 dokumen terdeteksi tidak berubah secara O(1)
        val secondScan = scanner.scanCoordinator.submitScanAndAwait(
            ScanRequest(
                type = ScanType.SAF_INCREMENTAL,
                source = ScanTriggerSource.SAF_SCANNER,
                priority = ScanPriority.NEW_FILE_EVENT,
                safTreeUris = setOf(treeUri.toString()),
                scanAllSafFolders = false
            )
        )
        assertEquals(0, secondScan.enqueuedCount)
        assertEquals(0, secondScan.safNewDocuments)
        assertEquals(20, secondScan.safUnchangedDocuments)
        // Pastikan tidak ada pembukaan FileDescriptor tambahan saat scan kedua untuk file yang tidak berubah
        assertEquals(fdOpensAfterFirstScan, Stage3FakeSafDocumentsProvider.openFdCount.get())
    }

    /**
     * T7. SAF New File in Large Folder:
     * Simulasikan folder SAF berisi 5.000 file lama yang sudah tercatat, lalu tambahkan 5 file baru
     * di posisi akhir (5.001–5.005). Pastikan 5 file baru tetap ditemukan.
     */
    @Test
    fun t7_safNewFileInLargeFolder_discoversNewFilesAtEndOf5000FileFolder() = runBlocking {
        val treeUri = DocumentsContract.buildTreeDocumentUri(Stage3FakeSafDocumentsProvider.AUTHORITY, "large_folder")
        db.backupDao().insertMonitoredFolder(
            MonitoredFolderEntity(
                treeUri = treeUri.toString(),
                displayName = "LargeFolder5000",
                enabled = true,
                addedAt = System.currentTimeMillis(),
                initialScanCompleted = true
            )
        )

        val completedEntities = ArrayList<BackupItemEntity>(5000)
        for (i in 1..5000) {
            val docId = "large_folder/old_$i.dat"
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            Stage3FakeSafDocumentsProvider.addFile(
                parentDocId = "large_folder",
                docId = docId,
                displayName = "old_$i.dat",
                mimeType = "application/octet-stream",
                sizeBytes = 512L,
                lastModified = 1_700_000_000_000L + i,
                createDiskBacking = false
            )
            db.backupDao().upsertItem(
                createCompletedBackupEntity(
                    id = "saf_old_$i",
                    sourceUri = docUri.toString(),
                    displayName = "old_$i.dat",
                    mimeType = "application/octet-stream",
                    category = BackupCategory.FILE.name,
                    sizeBytes = 512L,
                    createdAt = 1_700_000_000_000L + i
                )
            )
        }

        // Tambahkan 5 file baru di posisi paling akhir (5.001..5.005)
        for (i in 5001..5005) {
            val docId = "large_folder/new_$i.dat"
            Stage3FakeSafDocumentsProvider.addFile(
                parentDocId = "large_folder",
                docId = docId,
                displayName = "new_$i.dat",
                mimeType = "application/octet-stream",
                sizeBytes = 2048L + i,
                lastModified = 1_700_500_000_000L + i,
                createDiskBacking = true
            )
        }

        val scanResult = scanner.scanCoordinator.submitScanAndAwait(
            ScanRequest(
                type = ScanType.SAF_INCREMENTAL,
                source = ScanTriggerSource.SAF_SCANNER,
                priority = ScanPriority.NEW_FILE_EVENT,
                safTreeUris = setOf(treeUri.toString()),
                scanAllSafFolders = false
            )
        )

        assertEquals(5005, scanResult.safDocumentEntriesExamined)
        assertEquals(5000, scanResult.safUnchangedDocuments)
        assertEquals(5, scanResult.safNewDocuments)
        assertEquals(5, scanResult.enqueuedCount)

        for (i in 5001..5005) {
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, "large_folder/new_$i.dat")
            val queued = db.backupDao().findAnyByUri(docUri.toString())
            assertNotNull("Expected new_$i.dat at position $i to be enqueued", queued)
        }
    }

    /**
     * T8. SAF Missing COLUMN_LAST_MODIFIED:
     * Simulasikan provider SAF yang mengembalikan COLUMN_LAST_MODIFIED = null atau 0.
     * Pastikan file tidak dianggap berubah terus-menerus pada setiap scan dan tidak diupload berulang.
     */
    @Test
    fun t8_safMissingColumnLastModified_notTreatedAsModifiedOnSubsequentScans() = runBlocking {
        val treeUri = DocumentsContract.buildTreeDocumentUri(Stage3FakeSafDocumentsProvider.AUTHORITY, "nomod_folder")
        db.backupDao().insertMonitoredFolder(
            MonitoredFolderEntity(
                treeUri = treeUri.toString(),
                displayName = "NoModFolder",
                enabled = true,
                addedAt = System.currentTimeMillis()
            )
        )

        val docId = "nomod_folder/report_no_timestamp.pdf"
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        Stage3FakeSafDocumentsProvider.addFile(
            parentDocId = "nomod_folder",
            docId = docId,
            displayName = "report_no_timestamp.pdf",
            mimeType = "application/pdf",
            sizeBytes = 8192L,
            lastModified = null // COLUMN_LAST_MODIFIED = null!
        )

        // Scan 1: file ditemukan & diindeks dengan providerLastModified = -1L, lastModifiedKnown = false
        val scan1 = scanner.scanCoordinator.submitScanAndAwait(
            ScanRequest(
                type = ScanType.SAF_INCREMENTAL,
                source = ScanTriggerSource.SAF_SCANNER,
                priority = ScanPriority.NEW_FILE_EVENT,
                safTreeUris = setOf(treeUri.toString()),
                scanAllSafFolders = false
            )
        )
        assertEquals(1, scan1.enqueuedCount)
        assertTrue(scan1.safMetadataUnavailable >= 1)

        val indexedMeta = db.backupDao().getSafMetadataByUris(listOf(docUri.toString())).firstOrNull()
        assertNotNull(indexedMeta)
        assertEquals(-1L, indexedMeta?.providerLastModified)
        assertFalse(indexedMeta?.lastModifiedKnown ?: true)

        // Tandai item sudah COMPLETED di DB
        val queuedItem = db.backupDao().findAnyByUri(docUri.toString())!!
        db.backupDao().updateStatus(
            id = queuedItem.id,
            status = JobStatus.COMPLETED.name
        )

        // Scan 2: meskipun COLUMN_LAST_MODIFIED = null, file TIDAK boleh dianggap berubah/di-enqueue ulang!
        val scan2 = scanner.scanCoordinator.submitScanAndAwait(
            ScanRequest(
                type = ScanType.SAF_INCREMENTAL,
                source = ScanTriggerSource.SAF_SCANNER,
                priority = ScanPriority.NEW_FILE_EVENT,
                safTreeUris = setOf(treeUri.toString()),
                scanAllSafFolders = false
            )
        )
        assertEquals(0, scan2.enqueuedCount)
        assertEquals(0, scan2.safNewDocuments)
        assertEquals(1, scan2.safUnchangedDocuments)
    }

    /**
     * T9. SAF Missing COLUMN_SIZE:
     * Simulasikan file 2 MB di SAF tanpa COLUMN_SIZE pada cursor (dan tanpa panjang descriptor).
     * Ukuran akhir tidak boleh dianggap 64 KB; sistem menghitung ukuran sebenarnya (2 MB) saat persiapan upload.
     */
    @Test
    fun t9_safMissingColumnSize_resolvesTrue2MbFileSizeNever64Kb() = runBlocking {
        val treeUri = DocumentsContract.buildTreeDocumentUri(Stage3FakeSafDocumentsProvider.AUTHORITY, "nosize_folder")
        db.backupDao().insertMonitoredFolder(
            MonitoredFolderEntity(
                treeUri = treeUri.toString(),
                displayName = "NoSizeFolder",
                enabled = true,
                addedAt = System.currentTimeMillis()
            )
        )

        val twoMegabytes = 2 * 1024 * 1024L // 2.097.152 bytes
        val docId = "nosize_folder/archive_2mb.bin"
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        Stage3FakeSafDocumentsProvider.addFile(
            parentDocId = "nosize_folder",
            docId = docId,
            displayName = "archive_2mb.bin",
            mimeType = "application/octet-stream",
            sizeBytes = twoMegabytes,
            lastModified = 1_700_200_000_000L,
            omitCursorSize = true,
            hideDescriptorStatSize = true
        )

        val scanResult = scanner.scanCoordinator.submitScanAndAwait(
            ScanRequest(
                type = ScanType.SAF_INCREMENTAL,
                source = ScanTriggerSource.SAF_SCANNER,
                priority = ScanPriority.NEW_FILE_EVENT,
                safTreeUris = setOf(treeUri.toString()),
                scanAllSafFolders = false
            )
        )

        assertEquals(1, scanResult.enqueuedCount)
        assertTrue(scanResult.safMetadataUnavailable >= 1)

        val backupItem = db.backupDao().findAnyByUri(docUri.toString())
        assertNotNull(backupItem)
        // Ukuran harus tepat 2 MB (2.097.152 bytes), TIDAK BOLEH 64 KB (65.536 bytes)!
        assertEquals(twoMegabytes, backupItem?.sizeBytes)

        // Indeks metadata SAF juga harus diperbarui dengan ukuran teresolusi 2 MB
        val safMeta = db.backupDao().getSafMetadataByUris(listOf(docUri.toString())).firstOrNull()
        assertNotNull(safMeta)
        assertEquals(twoMegabytes, safMeta?.sizeBytes)
        assertTrue(safMeta?.sizeKnown == true)
    }

    /**
     * T10. SAF Revoked Permission Handling:
     * Simulasikan SecurityException pada 1 folder SAF.
     * Pemindaian tidak crash dan folder SAF lain tetap dipindai.
     */
    @Test
    fun t10_safRevokedPermissionHandling_continuesScanningOtherFoldersWithoutCrash() = runBlocking {
        val revokedTreeUri = DocumentsContract.buildTreeDocumentUri(Stage3FakeSafDocumentsProvider.AUTHORITY, "revoked_folder")
        val healthyTreeUri = DocumentsContract.buildTreeDocumentUri(Stage3FakeSafDocumentsProvider.AUTHORITY, "healthy_folder")

        db.backupDao().insertMonitoredFolder(
            MonitoredFolderEntity(
                treeUri = revokedTreeUri.toString(),
                displayName = "RevokedFolder",
                enabled = true,
                addedAt = System.currentTimeMillis()
            )
        )
        db.backupDao().insertMonitoredFolder(
            MonitoredFolderEntity(
                treeUri = healthyTreeUri.toString(),
                displayName = "HealthyFolder",
                enabled = true,
                addedAt = System.currentTimeMillis()
            )
        )

        scanner.simulatedSecurityExceptionUris.add(revokedTreeUri.toString())

        Stage3FakeSafDocumentsProvider.addFile(
            parentDocId = "healthy_folder",
            docId = "healthy_folder/valid_note.txt",
            displayName = "valid_note.txt",
            mimeType = "text/plain",
            sizeBytes = 2048L,
            lastModified = 1_700_300_000_000L
        )

        val result = scanner.scanCoordinator.submitScanAndAwait(
            ScanRequest(
                type = ScanType.SAF_INCREMENTAL,
                source = ScanTriggerSource.SAF_SCANNER,
                priority = ScanPriority.NEW_FILE_EVENT,
                scanAllSafFolders = true
            )
        )

        assertEquals("SUCCESS", result.status)
        assertEquals(1, result.safPermissionErrors)
        assertEquals(1, result.enqueuedCount)

        val revokedFolderState = db.backupDao().getMonitoredFolderByTreeUri(revokedTreeUri.toString())
        assertNotNull(revokedFolderState?.lastPermissionError)
    }

    /**
     * T11. Database Batch Lookup Verification:
     * Pastikan pemindaian 500 file yang sudah dikenal tidak menghasilkan 500 query database individual.
     */
    @Test
    fun t11_databaseBatchLookupVerification_500KnownFilesUseBatchLookupsNotNPlusOne() = runBlocking {
        val treeUri = DocumentsContract.buildTreeDocumentUri(Stage3FakeSafDocumentsProvider.AUTHORITY, "batch500_folder")
        db.backupDao().insertMonitoredFolder(
            MonitoredFolderEntity(
                treeUri = treeUri.toString(),
                displayName = "Batch500Folder",
                enabled = true,
                addedAt = System.currentTimeMillis(),
                initialScanCompleted = true
            )
        )

        val existingItems = ArrayList<BackupItemEntity>(500)
        for (i in 1..500) {
            val docId = "batch500_folder/known_$i.jpg"
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            Stage3FakeSafDocumentsProvider.addFile(
                parentDocId = "batch500_folder",
                docId = docId,
                displayName = "known_$i.jpg",
                mimeType = "image/jpeg",
                sizeBytes = 4096L,
                lastModified = 1_700_400_000_000L + i,
                createDiskBacking = false
            )
            db.backupDao().upsertItem(
                createCompletedBackupEntity(
                    id = "known_item_$i",
                    sourceUri = docUri.toString(),
                    displayName = "known_$i.jpg",
                    mimeType = "image/jpeg",
                    category = BackupCategory.PHOTO.name,
                    sizeBytes = 4096L,
                    createdAt = 1_700_400_000_000L + i
                )
            )
        }

        val scanResult = scanner.scanCoordinator.submitScanAndAwait(
            ScanRequest(
                type = ScanType.SAF_INCREMENTAL,
                source = ScanTriggerSource.SAF_SCANNER,
                priority = ScanPriority.NEW_FILE_EVENT,
                safTreeUris = setOf(treeUri.toString()),
                scanAllSafFolders = false
            )
        )

        assertEquals(500, scanResult.safDocumentEntriesExamined)
        assertEquals(500, scanResult.safUnchangedDocuments)
        assertEquals(0, scanResult.enqueuedCount)
        assertTrue(
            "Expected batch database lookups (< 15) for 500 known files, but was ${scanResult.databaseLookupCount}",
            scanResult.databaseLookupCount < 15
        )
    }

    /**
     * T12. End-to-End Incremental Scan Integration:
     * ContentObserver / SAF trigger -> ScanCoordinator -> MediaDetectionAndScanner -> BackupAndRestoreOrchestrator.
     */
    @Test
    fun t12_endToEndIncrementalScanIntegration_mediaStoreAndSafFlowThroughCoordinatorToOrchestrator() = runBlocking {
        val treeUri = DocumentsContract.buildTreeDocumentUri(Stage3FakeSafDocumentsProvider.AUTHORITY, "e2e_saf")
        db.backupDao().insertMonitoredFolder(
            MonitoredFolderEntity(
                treeUri = treeUri.toString(),
                displayName = "E2ESaf",
                enabled = true,
                addedAt = System.currentTimeMillis()
            )
        )

        Stage3FakeMediaStoreProvider.addMediaRow(
            id = 9001L,
            displayName = "e2e_camera_9001.jpg",
            mimeType = "image/jpeg",
            sizeBytes = 10_240L,
            dateAddedSec = 1_700_900_001L,
            generationAdded = 901L,
            isPending = 0
        )
        Stage3FakeSafDocumentsProvider.addFile(
            parentDocId = "e2e_saf",
            docId = "e2e_saf/e2e_contract.pdf",
            displayName = "e2e_contract.pdf",
            mimeType = "application/pdf",
            sizeBytes = 20_480L,
            lastModified = 1_700_900_002_000L
        )

        // 1. Trigger via MediaDetectionAndScanner.requestMediaScan (ContentObserver path)
        val msQueued = scanner.requestMediaScan(
            changedUri = Uri.parse("content://media/external/images/media/9001"),
            source = ScanTriggerSource.CONTENT_OBSERVER
        )
        assertEquals(1, msQueued)

        // 2. Trigger via MediaDetectionAndScanner.requestSafScan (SAF trigger path)
        val safQueued = scanner.requestSafScan(
            explicitTreeUri = treeUri,
            source = ScanTriggerSource.SAF_SCANNER
        )
        assertEquals(1, safQueued)

        // Pastikan maxActiveHeavyScansObserved tetap <= 1 dan kedua file masuk antrean BackupAndRestoreOrchestrator
        assertTrue(scanner.scanCoordinator.maxActiveHeavyScansObserved.get() <= 1)
        val allItems = db.backupDao().getAllItemsSnapshot()
        assertEquals(2, allItems.size)
        assertTrue(allItems.any { it.displayName == "e2e_camera_9001.jpg" && it.status == JobStatus.QUEUED.name })
        assertTrue(allItems.any { it.displayName == "e2e_contract.pdf" && it.status == JobStatus.QUEUED.name })
    }
}

class Stage3FakeMediaStoreProvider : ContentProvider() {

    data class FakeMediaRow(
        val id: Long,
        val displayName: String,
        val mimeType: String,
        var sizeBytes: Long,
        val dateAddedSec: Long,
        val dateModifiedSec: Long,
        val generationAdded: Long,
        val generationModified: Long,
        var isPending: Int,
        val diskPath: String?,
        val volumeName: String = "external"
    )

    companion object {
        private val rows = ConcurrentHashMap<Long, FakeMediaRow>()
        private var backingDir: File? = null

        fun reset(rootDir: File) {
            rows.clear()
            backingDir = File(rootDir, "mediastore_files").apply { mkdirs() }
        }

        fun addMediaRow(
            id: Long,
            displayName: String,
            mimeType: String,
            sizeBytes: Long,
            dateAddedSec: Long,
            generationAdded: Long,
            isPending: Int = 0,
            createDiskFile: Boolean = true,
            volumeName: String = "external"
        ) {
            val filePath = if (createDiskFile) {
                val f = File(backingDir, "${id}_$displayName")
                if (sizeBytes > 0L && isPending == 0) {
                    f.writeBytes(ByteArray(sizeBytes.toInt()) { ((it + id.toInt()) % 127).toByte() })
                } else {
                    f.writeBytes(ByteArray(0))
                }
                f.absolutePath
            } else {
                null
            }
            rows[id] = FakeMediaRow(
                id = id,
                displayName = displayName,
                mimeType = mimeType,
                sizeBytes = if (isPending == 1) 0L else sizeBytes,
                dateAddedSec = dateAddedSec,
                dateModifiedSec = dateAddedSec,
                generationAdded = generationAdded,
                generationModified = generationAdded,
                isPending = isPending,
                diskPath = filePath,
                volumeName = volumeName
            )
        }

        fun updatePendingFlag(id: Long, isPending: Int, newSizeBytes: Long) {
            val existing = rows[id] ?: return
            existing.isPending = isPending
            existing.sizeBytes = newSizeBytes
            if (isPending == 0 && existing.diskPath != null && newSizeBytes > 0L) {
                File(existing.diskPath).writeBytes(ByteArray(newSizeBytes.toInt()) { ((it + id.toInt()) % 127).toByte() })
            }
        }

        fun removeMediaRow(id: Long, deleteDiskFile: Boolean = true) {
            val removed = rows.remove(id)
            if (deleteDiskFile && removed?.diskPath != null) {
                File(removed.diskPath).delete()
            }
        }
    }

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val cols = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.IS_PENDING,
            MediaStore.MediaColumns.DATE_TAKEN,
            MediaStore.MediaColumns.IS_TRASHED,
            MediaStore.MediaColumns.GENERATION_ADDED,
            MediaStore.MediaColumns.GENERATION_MODIFIED
        )
        val cursor = MatrixCursor(cols)
        val uriStr = uri.toString()
        if (!uriStr.contains("images", ignoreCase = true) && uri.lastPathSegment?.all { it.isDigit() } != true) {
            return cursor
        }

        val lastSeg = uri.lastPathSegment
        val queryVol = uri.pathSegments.firstOrNull() ?: "external"
        val targetRows = if (lastSeg != null && lastSeg.all { it.isDigit() }) {
            val id = lastSeg.toLong()
            listOfNotNull(rows[id])
        } else {
            var filtered = rows.values.filter { row ->
                row.volumeName.equals(queryVol, ignoreCase = true) ||
                    (queryVol.equals("external_primary", ignoreCase = true) && row.volumeName.equals("external", ignoreCase = true)) ||
                    (queryVol.equals("external", ignoreCase = true) && row.volumeName.equals("external_primary", ignoreCase = true))
            }
            if (selection != null && selectionArgs != null &&
                selection.contains(MediaStore.MediaColumns.GENERATION_ADDED) &&
                selectionArgs.size >= 3
            ) {
                val minGenAdded = selectionArgs[0].toLongOrNull() ?: 0L
                val minGenMod = selectionArgs[1].toLongOrNull() ?: 0L
                val minId = selectionArgs[2].toLongOrNull() ?: 0L
                filtered = filtered.filter {
                    it.generationAdded > minGenAdded || it.generationModified > minGenMod || it.id > minId
                }
            }
            if (sortOrder?.contains("DESC", ignoreCase = true) == true) {
                filtered.sortedWith(compareByDescending<FakeMediaRow> { it.dateAddedSec }.thenByDescending { it.id })
            } else {
                filtered.sortedWith(compareBy<FakeMediaRow> { it.dateAddedSec }.thenBy { it.id })
            }
        }

        for (r in targetRows) {
            cursor.addRow(
                arrayOf<Any?>(
                    r.id,
                    r.displayName,
                    r.sizeBytes,
                    r.mimeType,
                    r.dateAddedSec,
                    r.dateModifiedSec,
                    r.diskPath,
                    r.isPending,
                    r.dateAddedSec * 1000L,
                    0,
                    r.generationAdded,
                    r.generationModified
                )
            )
        }
        return cursor
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val id = uri.lastPathSegment?.toLongOrNull() ?: throw FileNotFoundException("Invalid URI $uri")
        val row = rows[id] ?: throw FileNotFoundException("Missing media row $id")
        val path = row.diskPath ?: throw FileNotFoundException("No disk file for $id")
        return ParcelFileDescriptor.open(File(path), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor? {
        val pfd = openFile(uri, mode) ?: return null
        return AssetFileDescriptor(pfd, 0, AssetFileDescriptor.UNKNOWN_LENGTH)
    }

    override fun getType(uri: Uri): String? {
        val id = uri.lastPathSegment?.toLongOrNull() ?: return "image/jpeg"
        return rows[id]?.mimeType ?: "image/jpeg"
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}

class Stage3FakeSafDocumentsProvider : ContentProvider() {

    data class FakeSafDoc(
        val parentDocId: String,
        val docId: String,
        val displayName: String,
        val mimeType: String,
        val sizeBytes: Long,
        val lastModified: Long?,
        val omitCursorSize: Boolean,
        val hideDescriptorStatSize: Boolean,
        val backingFile: File?
    )

    companion object {
        const val AUTHORITY = "com.example.stage3.saf.documents"
        private val childrenByParent = ConcurrentHashMap<String, CopyOnWriteArrayList<FakeSafDoc>>()
        private val docsById = ConcurrentHashMap<String, FakeSafDoc>()
        private var safBackingDir: File? = null
        val queryCount = AtomicInteger(0)
        val openFdCount = AtomicInteger(0)

        fun reset(rootDir: File) {
            childrenByParent.clear()
            docsById.clear()
            queryCount.set(0)
            openFdCount.set(0)
            safBackingDir = File(rootDir, "saf_files").apply { mkdirs() }
        }

        fun addFile(
            parentDocId: String,
            docId: String,
            displayName: String,
            mimeType: String,
            sizeBytes: Long,
            lastModified: Long?,
            omitCursorSize: Boolean = false,
            hideDescriptorStatSize: Boolean = false,
            createDiskBacking: Boolean = true
        ) {
            val diskFile = if (createDiskBacking) {
                val safeName = docId.replace('/', '_')
                File(safBackingDir, safeName).apply {
                    writeBytes(ByteArray(sizeBytes.toInt()) { ((it + displayName.hashCode()) % 121).toByte() })
                }
            } else {
                null
            }
            val doc = FakeSafDoc(
                parentDocId = parentDocId,
                docId = docId,
                displayName = displayName,
                mimeType = mimeType,
                sizeBytes = sizeBytes,
                lastModified = lastModified,
                omitCursorSize = omitCursorSize,
                hideDescriptorStatSize = hideDescriptorStatSize,
                backingFile = diskFile
            )
            childrenByParent.computeIfAbsent(parentDocId) { CopyOnWriteArrayList() }.add(doc)
            docsById[docId] = doc
        }
    }

    override fun attachInfo(context: Context?, info: ProviderInfo?) {
        super.attachInfo(context, info)
    }

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        queryCount.incrementAndGet()
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        val cursor = MatrixCursor(cols)
        val segments = uri.pathSegments
        val childrenIdx = segments.indexOf("children")
        if (childrenIdx > 0) {
            val parentDocId = segments[childrenIdx - 1]
            val children = childrenByParent[parentDocId].orEmpty()
            for (doc in children) {
                cursor.addRow(
                    arrayOf<Any?>(
                        doc.docId,
                        doc.displayName,
                        doc.mimeType,
                        if (doc.omitCursorSize) null else doc.sizeBytes,
                        doc.lastModified
                    )
                )
            }
            return cursor
        }

        val docId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
        val single = if (docId != null) docsById[docId] else null
        if (single != null) {
            cursor.addRow(
                arrayOf<Any?>(
                    single.docId,
                    single.displayName,
                    single.mimeType,
                    if (single.omitCursorSize) null else single.sizeBytes,
                    single.lastModified
                )
            )
        }
        return cursor
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        openFdCount.incrementAndGet()
        val docId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
            ?: throw FileNotFoundException("Cannot extract documentId from $uri")
        val doc = docsById[docId] ?: throw FileNotFoundException("Missing SAF doc $docId")
        val file = doc.backingFile ?: throw FileNotFoundException("No backing file for $docId")
        val basePfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        if (doc.hideDescriptorStatSize) {
            return object : ParcelFileDescriptor(basePfd) {
                override fun getStatSize(): Long = -1L
            }
        }
        return basePfd
    }

    override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor? {
        val docId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull() ?: return null
        val doc = docsById[docId] ?: return null
        val pfd = openFile(uri, mode) ?: return null
        return if (doc.hideDescriptorStatSize) {
            object : AssetFileDescriptor(pfd, 0, AssetFileDescriptor.UNKNOWN_LENGTH) {
                override fun getLength(): Long = AssetFileDescriptor.UNKNOWN_LENGTH
            }
        } else {
            AssetFileDescriptor(pfd, 0, doc.sizeBytes)
        }
    }

    override fun getType(uri: Uri): String? {
        val docId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull() ?: return "application/octet-stream"
        return docsById[docId]?.mimeType ?: "application/octet-stream"
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}

internal class Stage3FakeTelegramBackupClient : TelegramBackupClient() {
    override suspend fun getMe(token: String): TelegramApiResult<TelegramBotIdentity> =
        TelegramApiResult.Success(TelegramBotIdentity(101L, true, "BackupBot", "gfar_backup_bot"))

    override suspend fun getWebhookInfo(token: String): TelegramApiResult<TelegramWebhookInfo> =
        TelegramApiResult.Success(TelegramWebhookInfo("", false, 0))

    override suspend fun getChat(token: String, chatId: Long): TelegramApiResult<TelegramChatInfo> =
        TelegramApiResult.Success(TelegramChatInfo(chatId, "private", "BackupChat", "backup_user"))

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
        onProgressBytes(file.length())
        return TelegramApiResult.Success(
            TelegramDocumentReceipt(
                messageId = 2001L,
                fileId = "file_id_${uploadFileName.hashCode()}",
                fileUniqueId = "uniq_${uploadFileName.hashCode()}",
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
    ): TelegramApiResult<File> = TelegramApiResult.Success(destinationFile)
}

internal class Stage3FakeTelegramLoggingClient : TelegramLoggingClient() {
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
        TelegramApiResult.Success(3001L)
}
