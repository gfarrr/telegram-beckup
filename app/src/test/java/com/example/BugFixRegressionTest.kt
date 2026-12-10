package com.example

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.backup.BackupAndRestoreOrchestrator
import com.example.backup.MediaCandidateSummary
import com.example.backup.ProgressiveMediaPartSlot
import com.example.backup.ProgressiveMediaSession
import com.example.backup.ProgressiveTelegramDataSource
import com.example.data.db.BackupCategory
import com.example.data.db.BackupDao
import com.example.data.db.BackupDatabase
import com.example.data.db.BackupItemEntity
import com.example.data.db.BackupPartEntity
import com.example.data.db.CollectionBackupBadgeState
import com.example.data.db.JobStatus
import com.example.data.db.collectionBadgeState
import com.example.data.prefs.AppPreferencesRepository
import com.example.logging.ActivityLogger
import com.example.network.NetworkPolicyManager
import com.example.network.TelegramBackupClient
import com.example.network.TelegramLoggingClient
import com.example.security.SecureTokenStore
import com.example.ui.CollectionTab
import com.example.ui.MainBackupViewModel
import com.example.ui.SortOption
import java.io.File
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
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class BugFixRegressionTest {

    private lateinit var context: Context
    private lateinit var database: BackupDatabase
    private lateinit var dao: BackupDao
    private lateinit var preferences: AppPreferencesRepository
    private lateinit var tokenStore: SecureTokenStore
    private lateinit var logger: ActivityLogger
    private lateinit var orchestrator: BackupAndRestoreOrchestrator
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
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
        orchestrator = BackupAndRestoreOrchestrator(
            context = context,
            dao = dao,
            tokenStore = tokenStore,
            preferences = preferences,
            networkPolicyManager = NetworkPolicyManager(context),
            backupClient = TelegramBackupClient(),
            logger = logger
        )
        tempDir = File(context.cacheDir, "bugfix_regression_test_${System.nanoTime()}").apply {
            mkdirs()
        }
    }

    @After
    fun tearDown() {
        database.close()
        tempDir.deleteRecursively()
    }

    @Test
    fun `resolveEffectiveBackupAndParts finds completed backup parts via fallback for synthetic and duplicate items`() = runBlocking {
        val completedItem = BackupItemEntity(
            id = "real_completed_1",
            sourceUri = "deleted_local://photo_1.jpg",
            displayName = "IMG_20250101_120000.jpg",
            mimeType = "image/jpeg",
            category = BackupCategory.PHOTO.name,
            sizeBytes = 250_000L,
            sha256 = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789",
            status = JobStatus.COMPLETED.name,
            totalParts = 2,
            uploadedParts = 2,
            uploadedBytes = 250_000L,
            botId = 100L,
            targetChatId = 200L,
            createdAt = 1_700_000_000_000L,
            updatedAt = 1_700_000_001_000L,
            backedUpAt = 1_700_000_002_000L
        )
        dao.upsertItem(completedItem)
        dao.insertPart(
            BackupPartEntity(
                itemId = completedItem.id,
                partIndex = 1,
                totalParts = 2,
                partSizeBytes = 150_000L,
                partSha256 = "hash_p1",
                telegramFileId = "tg_file_1",
                telegramFileUniqueId = "uniq_1",
                telegramMessageId = 10L,
                botId = 100L,
                chatId = 200L,
                uploadedAt = 1_700_000_001_000L
            )
        )
        dao.insertPart(
            BackupPartEntity(
                itemId = completedItem.id,
                partIndex = 2,
                totalParts = 2,
                partSizeBytes = 100_000L,
                partSha256 = "hash_p2",
                telegramFileId = "tg_file_2",
                telegramFileUniqueId = "uniq_2",
                telegramMessageId = 12L,
                botId = 100L,
                chatId = 200L,
                uploadedAt = 1_700_000_002_000L
            )
        )

        // Simulasikan item sintetis "device_..." (misal muncul setelah galeri dipindai sebelum sync)
        val syntheticDeviceItem = BackupItemEntity(
            id = "device_content_999",
            sourceUri = "content://media/external/images/media/999",
            displayName = "IMG_20250101_120000.jpg",
            mimeType = "image/jpeg",
            category = BackupCategory.PHOTO.name,
            sizeBytes = 250_000L,
            sha256 = "",
            status = JobStatus.NOT_BACKED_UP.name,
            totalParts = 0,
            uploadedParts = 0,
            uploadedBytes = 0L,
            botId = 0L,
            targetChatId = 0L,
            createdAt = 1_700_000_000_000L,
            updatedAt = 1_700_000_000_000L,
            backedUpAt = null
        )

        val (resolvedItem, resolvedParts) = orchestrator.resolveEffectiveBackupAndParts(syntheticDeviceItem)
        assertEquals("real_completed_1", resolvedItem.id)
        assertEquals(JobStatus.COMPLETED.name, resolvedItem.status)
        assertEquals(2, resolvedParts.size)
        assertEquals(listOf(1, 2), resolvedParts.map { it.partIndex })
    }

    @Test
    fun `deduplicateQueueItemsIfNeeded and mergeFilterAndSortCollectionItems always preserve COMPLETED backup over unbacked duplicate`() = runBlocking {
        val sharedUri = "content://media/external/images/media/42"
        val completedItem = BackupItemEntity(
            id = "item_completed",
            sourceUri = sharedUri,
            displayName = "holiday.jpg",
            mimeType = "image/jpeg",
            category = BackupCategory.PHOTO.name,
            sizeBytes = 100_000L,
            sha256 = "1111111111111111111111111111111111111111111111111111111111111111",
            status = JobStatus.COMPLETED.name,
            totalParts = 1,
            uploadedParts = 1,
            uploadedBytes = 100_000L,
            botId = 1L,
            targetChatId = 2L,
            createdAt = 1_700_000_000_000L,
            updatedAt = 1_700_000_000_000L,
            backedUpAt = 1_700_000_010_000L
        )
        val unbackedDuplicate = BackupItemEntity(
            id = "item_unbacked_bigger",
            sourceUri = sharedUri,
            displayName = "holiday.jpg",
            mimeType = "image/jpeg",
            category = BackupCategory.PHOTO.name,
            sizeBytes = 200_000L, // lebih besar namun belum di-backup
            sha256 = "",
            status = JobStatus.NOT_BACKED_UP.name,
            totalParts = 0,
            uploadedParts = 0,
            uploadedBytes = 0L,
            botId = 0L,
            targetChatId = 0L,
            createdAt = 1_700_000_005_000L,
            updatedAt = 1_700_000_005_000L,
            backedUpAt = null
        )
        dao.upsertItem(completedItem)
        dao.upsertItem(unbackedDuplicate)
        dao.insertPart(
            BackupPartEntity(
                itemId = completedItem.id,
                partIndex = 1,
                totalParts = 1,
                partSizeBytes = 100_000L,
                partSha256 = "p_hash",
                telegramFileId = "tg_holiday",
                telegramFileUniqueId = "uniq_holiday",
                telegramMessageId = 99L,
                botId = 1L,
                chatId = 2L,
                uploadedAt = 1_700_000_010_000L
            )
        )

        val deletedCount = orchestrator.deduplicateQueueItemsIfNeeded()
        assertEquals(1, deletedCount)

        val remainingItem = dao.getItemById(completedItem.id)
        assertNotNull(remainingItem)
        assertEquals(JobStatus.COMPLETED.name, remainingItem!!.status)
        assertEquals(1, dao.getPartsForItem(completedItem.id).size)

        // Uji mergeFilterAndSortCollectionItems: COMPLETED harus tetap menang melawan kandidat galeri dengan nama sama walau ukuran lebih besar
        val merged = MainBackupViewModel.mergeFilterAndSortCollectionItems(
            dbItems = listOf(completedItem),
            deviceCandidates = listOf(
                MediaCandidateSummary(
                    uri = Uri.parse("content://media/external/images/media/42"),
                    displayName = "holiday.jpg",
                    sizeBytes = 200_000L,
                    mimeType = "image/jpeg",
                    dateAddedMillis = 1_700_000_005_000L
                )
            ),
            deletedHiddenUris = emptySet(),
            deletedLocalOnlyUris = emptySet(),
            tab = CollectionTab.ALL,
            query = "",
            sort = SortOption.NEWEST
        )
        assertEquals(1, merged.size)
        assertEquals(CollectionBackupBadgeState.SUDAH_BACKUP, merged.first().collectionBadgeState)
    }

    @Test
    fun `isOriginalLocalFilePresent distinguishes missing local file from local file available`() {
        val existingFile = File(tempDir, "present.jpg").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val deletedLocalSchemeItem = BackupItemEntity(
            id = "cloud_only_1",
            sourceUri = "deleted_local://present.jpg",
            displayName = "present.jpg",
            mimeType = "image/jpeg",
            category = BackupCategory.PHOTO.name,
            sizeBytes = 4L,
            sha256 = "abc",
            status = JobStatus.COMPLETED.name,
            totalParts = 1,
            uploadedParts = 1,
            uploadedBytes = 4L,
            botId = 1L,
            targetChatId = 2L,
            createdAt = 1L,
            updatedAt = 1L,
            backedUpAt = 2L
        )
        val missingFileItem = deletedLocalSchemeItem.copy(
            id = "cloud_only_2",
            sourceUri = Uri.fromFile(File(tempDir, "does_not_exist.jpg")).toString()
        )
        val presentFileItem = deletedLocalSchemeItem.copy(
            id = "local_and_cloud_3",
            sourceUri = Uri.fromFile(existingFile).toString()
        )

        assertFalse(orchestrator.isOriginalLocalFilePresent(deletedLocalSchemeItem))
        assertFalse(orchestrator.isOriginalLocalFilePresent(missingFileItem))
        assertTrue(orchestrator.isOriginalLocalFilePresent(presentFileItem))
    }

    @OptIn(UnstableApi::class)
    @Test
    fun `ProgressiveTelegramDataSource reads across multi-part slots zero-copy, emits seek hints, and transitions to assembled file`() {
        val part1Bytes = ByteArray(100) { idx -> (idx % 127).toByte() }
        val part2Bytes = ByteArray(80) { idx -> ((idx + 50) % 127).toByte() }
        val part1File = File(tempDir, "part_001.bin").apply { writeBytes(part1Bytes) }
        val part2File = File(tempDir, "part_002.bin").apply { writeBytes(part2Bytes) }
        val assembledFile = File(tempDir, "assembled_final.mp4")

        val seekHintOffsets = mutableListOf<Long>()
        val slot1 = ProgressiveMediaPartSlot(
            partIndex = 1,
            startOffset = 0L,
            partSizeBytes = 100L,
            file = part1File
        ).apply {
            downloadedBytes = 100L
            isCompleted = true
        }
        val slot2 = ProgressiveMediaPartSlot(
            partIndex = 2,
            startOffset = 100L,
            partSizeBytes = 80L,
            file = part2File
        )

        val session = ProgressiveMediaSession(
            itemId = "stream_test_1",
            totalBytes = 180L,
            slots = listOf(slot1, slot2),
            onSeekByteOffsetRequested = { offset -> seekHintOffsets.add(offset) }
        )

        // Request seek hint ke bagian 2 yang belum selesai -> harus memicu callback tepat sekali untuk part 2
        session.requestSeekHint(130L)
        session.requestSeekHint(140L)
        assertEquals(listOf(130L), seekHintOffsets)

        // Tandai part 2 selesai sehingga seluruh stream siap dibaca via ProgressiveTelegramDataSource
        slot2.downloadedBytes = 80L
        slot2.isCompleted = true

        val factory = ProgressiveTelegramDataSource.Factory(DefaultDataSource.Factory(context)) { id ->
            if (id == "stream_test_1") session else null
        }
        val ds = factory.createDataSource()
        val streamUri = ProgressiveTelegramDataSource.buildStreamUri("stream_test_1")

        // Baca rentang lintas batas part_001 -> part_002 (offset 80..139, 60 byte) tanpa snapshot copy
        val totalLen = ds.open(DataSpec.Builder().setUri(streamUri).setPosition(80L).setLength(60L).build())
        assertEquals(60L, totalLen)
        val crossBuffer = ByteArray(60)
        var totalRead = 0
        while (totalRead < 60) {
            val r = ds.read(crossBuffer, totalRead, 60 - totalRead)
            assertTrue(r > 0)
            totalRead += r
        }
        assertEquals(60, totalRead)
        val expectedCross = part1Bytes.sliceArray(80 until 100) + part2Bytes.sliceArray(0 until 40)
        assertArrayEquals(expectedCross, crossBuffer)
        ds.close()

        // Setelah file akhir selesai dirakit (onAssembledComplete), pembacaan membaca langsung dari assembledFile
        assembledFile.writeBytes(part1Bytes + part2Bytes)
        session.onAssembledComplete(assembledFile)

        val openedRemaining = ds.open(DataSpec.Builder().setUri(streamUri).setPosition(0L).build())
        assertEquals(180L, openedRemaining)
        val fullRead = ByteArray(180)
        var offset = 0
        while (offset < 180) {
            val r = ds.read(fullRead, offset, 180 - offset)
            if (r == C.RESULT_END_OF_INPUT) break
            offset += r
        }
        assertEquals(180, offset)
        assertArrayEquals(part1Bytes + part2Bytes, fullRead)
        ds.close()
    }
}
