package com.example

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.example.backup.BackupMediaMetadataHelper
import com.example.data.db.BackupCategory
import com.example.data.db.BackupItemEntity
import com.example.data.db.JobStatus
import com.example.network.TelegramApiResult
import com.example.network.TelegramBackupClient
import com.example.ui.InAppMediaPreviewState
import com.example.ui.screens.InAppMusicPlayerView
import com.example.ui.screens.InstrumentalGapKind
import com.example.ui.screens.advanceMonotonicLyricClockMs
import com.example.ui.screens.advanceSmoothLyricExactClockMs
import com.example.ui.screens.buildFeatheredGradientColors
import com.example.ui.screens.buildFeatheredPixelGradientSpec
import com.example.ui.screens.computeSyllableScaleFactor
import com.example.ui.screens.computeSyllableWipeProgress
import com.example.ui.screens.computeSyllableWipeProgressExact
import com.example.ui.screens.groupElrcTokensByWord
import com.example.ui.screens.isInstrumentalCueText
import com.example.ui.screens.resolveElrcLineTokens
import com.example.ui.screens.resolveLyricPlaybackPhase
import com.example.ui.theme.LiquidElectricCyan
import com.example.ui.theme.TelegramAutoBackupTheme
import com.example.worker.SystemDiagnosticTracker
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Stage7BugFixAndMediaTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var context: Context
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        tempDir = File(context.cacheDir, "stage7_bugfix_media_${System.nanoTime()}").apply { mkdirs() }
        SystemDiagnosticTracker.lastFailureReason = null
    }

    @After
    fun tearDown() {
        SystemDiagnosticTracker.lastFailureReason = null
        tempDir.deleteRecursively()
    }

    @Test
    fun `sendDocumentFile retries transparently once on connection closed IOException and succeeds`() = runBlocking {
        val attempts = AtomicInteger(0)
        val clientWithTransientSocketReset = object : TelegramBackupClient() {
            override val httpClient: OkHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    val sink = Buffer()
                    req.body?.writeTo(sink)
                    assertTrue(sink.size > 0L)

                    val attempt = attempts.incrementAndGet()
                    if (attempt == 1) {
                        throw IOException("connection closed")
                    }

                    val jsonBody = """
                        {
                          "ok": true,
                          "result": {
                            "message_id": 888,
                            "document": {
                              "file_id": "tg_doc_recovered_1",
                              "file_unique_id": "uniq_recovered_1",
                              "file_name": "Screenshot_20261115_211538.jpg",
                              "file_size": 1024,
                              "mime_type": "image/jpeg"
                            }
                          }
                        }
                    """.trimIndent()
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(jsonBody.toResponseBody("application/json".toMediaType()))
                        .build()
                }
                .build()
        }

        val uploadFile = File(tempDir, "Screenshot_20261115_211538.jpg").apply {
            writeBytes(ByteArray(1024) { (it % 251).toByte() })
        }
        val progressEvents = mutableListOf<Long>()

        val res = clientWithTransientSocketReset.sendDocumentFile(
            token = "123456:TEST_TOKEN_ABC",
            chatId = 999999L,
            file = uploadFile,
            uploadFileName = uploadFile.name,
            mimeType = "image/jpeg",
            caption = "Screenshot",
            onProgressBytes = { progressEvents.add(it) }
        )

        assertEquals(2, attempts.get())
        assertTrue(res is TelegramApiResult.Success)
        val receipt = (res as TelegramApiResult.Success).data
        assertEquals(888L, receipt.messageId)
        assertEquals("tg_doc_recovered_1", receipt.fileId)
        assertTrue(progressEvents.contains(0L))
        assertTrue(progressEvents.last() == 1024L)
    }

    @Test
    fun `SystemDiagnosticTracker ignores scheduled retry noise and clears transient failure on AUTO_UPLOAD_COMPLETED`() {
        SystemDiagnosticTracker.lastFailureReason = null

        SystemDiagnosticTracker.record(
            context = context,
            eventType = "AUTO_UPLOAD_RETRY_SCHEDULED",
            componentName = "BackupOrchestrator",
            status = "HTTP_-1",
            details = "Auto upload dijadwalkan ulang untuk Screenshot_20261115_211538.jpg: connection closed"
        )
        assertNull(SystemDiagnosticTracker.lastFailureReason)

        SystemDiagnosticTracker.record(
            context = context,
            eventType = "AUTO_UPLOAD_FAILED",
            componentName = "BackupOrchestrator",
            status = "HTTP_-1",
            details = "Auto upload gagal untuk Screenshot_20261115_211538.jpg: Gangguan jaringan saat menghubungi Telegram: connection closed"
        )
        assertNotNull(SystemDiagnosticTracker.lastFailureReason)

        SystemDiagnosticTracker.record(
            context = context,
            eventType = "AUTO_UPLOAD_COMPLETED",
            componentName = "BackupOrchestrator",
            status = "SUCCESS",
            details = "Backup otomatis berhasil untuk Screenshot_20261115_211538.jpg"
        )
        assertNull(SystemDiagnosticTracker.lastFailureReason)
    }

    @Test
    fun `BackupMediaMetadataHelper parses synced LRC and plain lyrics accurately`() {
        val lrcRaw = """
            [ar:Test Artist]
            [ti:Sample Song]
            [offset:500]
            [00:10.50][00:45.00] Chorus line together
            [00:05.00] Opening verse line
        """.trimIndent()

        val parsed = BackupMediaMetadataHelper.parseLyricsLines(lrcRaw)
        assertEquals(3, parsed.size)
        assertEquals(4500L, parsed[0].timestampMs)
        assertEquals("Opening verse line", parsed[0].text)
        assertEquals(10000L, parsed[1].timestampMs)
        assertEquals("Chorus line together", parsed[1].text)
        assertEquals(44500L, parsed[2].timestampMs)
        assertEquals("Chorus line together", parsed[2].text)

        val plainParsed = BackupMediaMetadataHelper.parseLyricsLines("Baris satu\n\nBaris dua")
        assertEquals(2, plainParsed.size)
        assertNull(plainParsed[0].timestampMs)
        assertEquals("Baris satu", plainParsed[0].text)
        assertEquals("Baris dua", plainParsed[1].text)
    }

    @Test
    fun `BackupMediaMetadataHelper extracts sidecar LRC and embedded ID3v2 MP4 FLAC and OGG lyrics`() {
        // 1. Sidecar .lrc
        val mp3File = File(tempDir, "lagu_tes.mp3").apply { writeBytes(byteArrayOf(0, 1, 2, 3)) }
        val lrcFile = File(tempDir, "lagu_tes.lrc").apply {
            writeText("[00:01.00] Lirik dari sidecar LRC", StandardCharsets.UTF_8)
        }
        val sidecarLyrics = BackupMediaMetadataHelper.extractAudioLyrics(
            context = context,
            localFile = mp3File,
            mediaUri = null,
            displayName = mp3File.name
        )
        assertEquals("[00:01.00] Lirik dari sidecar LRC", sidecarLyrics)
        lrcFile.delete()

        // 2. Embedded ID3v2.3 USLT
        val usltText = "Halo dunia dari tag ID3v2 USLT"
        val usltBytes = byteArrayOf(0x03, 'e'.code.toByte(), 'n'.code.toByte(), 'g'.code.toByte(), 0x00) +
            usltText.toByteArray(StandardCharsets.UTF_8)
        val id3Stream = ByteArrayOutputStream().apply {
            val frameTotalSize = 10 + usltBytes.size
            write("ID3".toByteArray(StandardCharsets.US_ASCII))
            write(byteArrayOf(0x03, 0x00, 0x00)) // v2.3, no flags
            write(encodeSynchsafeInt(frameTotalSize))
            write("USLT".toByteArray(StandardCharsets.US_ASCII))
            write(encodeIntBE(usltBytes.size))
            write(byteArrayOf(0x00, 0x00))
            write(usltBytes)
        }.toByteArray()
        assertEquals(
            usltText,
            BackupMediaMetadataHelper.extractEmbeddedLyricsFromStream(BufferedInputStream(ByteArrayInputStream(id3Stream)))
        )

        // 3. Embedded MP4/M4A (ftyp -> mdat skipped -> moov -> udta -> meta -> ilst -> ©lyr -> data)
        val mp4LyricText = "Lirik M4A dari atom ilst"
        val dataBox = buildMp4Box(
            "data",
            byteArrayOf(0, 0, 0, 1, 0, 0, 0, 0) + mp4LyricText.toByteArray(StandardCharsets.UTF_8)
        )
        val lyrBox = buildMp4Box("\u00A9lyr", dataBox)
        val ilstBox = buildMp4Box("ilst", lyrBox)
        val metaBox = buildMp4Box("meta", byteArrayOf(0, 0, 0, 0) + ilstBox)
        val udtaBox = buildMp4Box("udta", metaBox)
        val moovBox = buildMp4Box("moov", udtaBox)
        val ftypBox = buildMp4Box("ftyp", "M4A ".toByteArray(StandardCharsets.ISO_8859_1) + ByteArray(8))
        val mdatBox = buildMp4Box("mdat", ByteArray(4096))
        val mp4Stream = ftypBox + mdatBox + moovBox
        assertEquals(
            mp4LyricText,
            BackupMediaMetadataHelper.extractEmbeddedLyricsFromStream(BufferedInputStream(ByteArrayInputStream(mp4Stream)))
        )

        // 4. Embedded FLAC Vorbis Comment LYRICS
        val vorbisPayload = buildVorbisCommentPayload("encoder", listOf("LYRICS=Baris lirik FLAC pertama"))
        val flacBytes = ByteArrayOutputStream().apply {
            write("fLaC".toByteArray(StandardCharsets.US_ASCII))
            // Block 0: STREAMINFO (34 bytes), not last
            write(byteArrayOf(0x00, 0x00, 0x00, 34))
            write(ByteArray(34))
            // Block 4: VORBIS_COMMENT, last block (0x84)
            write(0x84)
            write((vorbisPayload.size ushr 16) and 0xFF)
            write((vorbisPayload.size ushr 8) and 0xFF)
            write(vorbisPayload.size and 0xFF)
            write(vorbisPayload)
        }.toByteArray()
        assertEquals(
            "Baris lirik FLAC pertama",
            BackupMediaMetadataHelper.extractEmbeddedLyricsFromStream(BufferedInputStream(ByteArrayInputStream(flacBytes)))
        )
    }

    @Test
    fun `InAppMusicPlayerView renders lyrics toggle and panel only when lyrics exist and toggles cleanly`() {
        val baseItem = BackupItemEntity(
            id = "music_item_1",
            sourceUri = "content://media/external/audio/media/500",
            displayName = "melody.mp3",
            mimeType = "audio/mpeg",
            category = BackupCategory.MUSIC.name,
            sizeBytes = 3_500_000L,
            sha256 = "hash_music_1",
            status = JobStatus.COMPLETED.name,
            totalParts = 1,
            uploadedParts = 1,
            uploadedBytes = 3_500_000L,
            botId = 1L,
            targetChatId = 2L,
            createdAt = 1_700_000_000_000L,
            updatedAt = 1_700_000_000_000L,
            backedUpAt = 1_700_000_000_000L
        )

        // State 1: Lagu DENGAN lirik -> tombol kecil & panel lirik muncul, dapat disembunyikan & dimunculkan lagi
        composeTestRule.setContent {
            TelegramAutoBackupTheme {
                InAppMusicPlayerView(
                    state = InAppMediaPreviewState(
                        item = baseItem,
                        isAudio = true,
                        audioTitle = "Melodi Senja",
                        audioArtist = "Musisi Uji",
                        audioLyrics = "[00:01.00] Langit sore berwarna jingga\n[00:04.00] Nada mengalun perlahan"
                    )
                )
            }
        }

        composeTestRule.onNodeWithTag("btn_toggle_music_lyrics").assertIsDisplayed()
        composeTestRule.onNodeWithTag("music_lyrics_panel").assertIsDisplayed()
        composeTestRule.onNodeWithText("Langit sore berwarna jingga").assertIsDisplayed()

        // Klik tombol kecil untuk menyembunyikan lirik
        composeTestRule.onNodeWithTag("btn_toggle_music_lyrics").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("music_lyrics_panel").assertDoesNotExist()

        // Klik lagi untuk memunculkan lirik kembali
        composeTestRule.onNodeWithTag("btn_toggle_music_lyrics").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("music_lyrics_panel").assertIsDisplayed()
    }

    @Test
    fun `InAppMusicPlayerView hides lyrics toggle and panel when lyrics are absent`() {
        val baseItem = BackupItemEntity(
            id = "music_item_no_lyrics",
            sourceUri = "content://media/external/audio/media/501",
            displayName = "instrumental.mp3",
            mimeType = "audio/mpeg",
            category = BackupCategory.MUSIC.name,
            sizeBytes = 2_000_000L,
            sha256 = "hash_music_2",
            status = JobStatus.COMPLETED.name,
            totalParts = 1,
            uploadedParts = 1,
            uploadedBytes = 2_000_000L,
            botId = 1L,
            targetChatId = 2L,
            createdAt = 1_700_000_000_000L,
            updatedAt = 1_700_000_000_000L,
            backedUpAt = 1_700_000_000_000L
        )

        composeTestRule.setContent {
            TelegramAutoBackupTheme {
                InAppMusicPlayerView(
                    state = InAppMediaPreviewState(
                        item = baseItem,
                        isAudio = true,
                        audioTitle = "Instrumental",
                        audioLyrics = null
                    )
                )
            }
        }

        composeTestRule.onNodeWithTag("in_app_music_player").assertIsDisplayed()
        composeTestRule.onNodeWithTag("btn_toggle_music_lyrics").assertDoesNotExist()
        composeTestRule.onNodeWithTag("music_lyrics_panel").assertDoesNotExist()
    }

    @Test
    fun `BackupMediaMetadataHelper parses Enhanced LRC inline word tags without leaking angle bracket timestamps`() {
        val elrcRaw = """
            [00:22.726]<00:22.726>Humingang <00:24.163><00:24.163>ma<00:24.429><00:24.429>la<00:25.082><00:25.082>lim<00:25.388>
            <00:26.436>Pumikit <00:27.291><00:27.291>na<00:27.639><00:27.639>mu<00:27.942><00:27.942>na<00:28.837>
        """.trimIndent()

        val lines = BackupMediaMetadataHelper.parseLyricsLines(elrcRaw)
        assertEquals(2, lines.size)

        val line1 = lines[0]
        assertEquals(22_726L, line1.timestampMs)
        assertEquals("Humingang malalim", line1.text)
        assertTrue(!line1.text.contains("<") && !line1.text.contains(">"))
        assertEquals(4, line1.segments.size)
        assertEquals("Humingang ", line1.segments[0].text)
        assertEquals(22_726L, line1.segments[0].startMs)
        assertEquals(24_163L, line1.segments[0].endMs)
        assertEquals("ma", line1.segments[1].text)
        assertEquals(24_163L, line1.segments[1].startMs)
        assertEquals("la", line1.segments[2].text)
        assertEquals("lim", line1.segments[3].text)
        assertEquals(25_388L, line1.segments[3].endMs)

        val line2 = lines[1]
        assertEquals(26_436L, line2.timestampMs)
        assertEquals("Pumikit namuna", line2.text)
        assertTrue(!line2.text.contains("<") && !line2.text.contains(">"))
        assertEquals("Pumikit ", line2.segments[0].text)
        assertEquals("na", line2.segments[1].text)
        assertEquals("mu", line2.segments[2].text)
        assertEquals("na", line2.segments[3].text)
        assertEquals(28_837L, line2.segments[3].endMs)
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp")
    fun `InAppMusicPlayerView renders Enhanced LRC lines cleanly without raw angle bracket timestamps`() {
        val baseItem = BackupItemEntity(
            id = "music_elrc_1",
            sourceUri = "content://media/external/audio/media/502",
            displayName = "Multo - Cup of Joe.flac",
            mimeType = "audio/flac",
            category = BackupCategory.MUSIC.name,
            sizeBytes = 49_510_000L,
            sha256 = "hash_elrc_1",
            status = JobStatus.COMPLETED.name,
            totalParts = 1,
            uploadedParts = 1,
            uploadedBytes = 49_510_000L,
            botId = 1L,
            targetChatId = 2L,
            createdAt = 1_700_000_000_000L,
            updatedAt = 1_700_000_000_000L,
            backedUpAt = 1_700_000_000_000L
        )

        composeTestRule.setContent {
            TelegramAutoBackupTheme {
                InAppMusicPlayerView(
                    state = InAppMediaPreviewState(
                        item = baseItem,
                        isAudio = true,
                        audioTitle = "Multo",
                        audioArtist = "Cup of Joe",
                        audioLyrics = "[00:22.726]<00:22.726>Humingang <00:24.163><00:24.163>ma<00:24.429><00:24.429>la<00:25.082><00:25.082>lim<00:25.388>"
                    )
                )
            }
        }

        composeTestRule.onNodeWithTag("music_lyrics_panel").assertIsDisplayed()
        composeTestRule.onNodeWithText("Humingang malalim").assertIsDisplayed()
        composeTestRule.onNodeWithText("<00:22.726>", substring = true).assertDoesNotExist()
    }

    @Test
    fun `BackupMediaMetadataHelper extracts embedded album artwork from FLAC picture block`() {
        val sampleBmp = android.graphics.Bitmap.createBitmap(32, 32, android.graphics.Bitmap.Config.ARGB_8888)
        sampleBmp.eraseColor(android.graphics.Color.CYAN)
        val pngBytes = ByteArrayOutputStream().apply {
            sampleBmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, this)
        }.toByteArray()

        val picBlock = ByteArrayOutputStream().apply {
            write(encodeIntBE(3)) // Front Cover
            val mime = "image/png".toByteArray(StandardCharsets.US_ASCII)
            write(encodeIntBE(mime.size))
            write(mime)
            write(encodeIntBE(0)) // Empty description
            write(encodeIntBE(32))
            write(encodeIntBE(32))
            write(encodeIntBE(32))
            write(encodeIntBE(0))
            write(encodeIntBE(pngBytes.size))
            write(pngBytes)
        }.toByteArray()

        val flacFile = File(tempDir, "cover_track.flac").apply {
            writeBytes(
                ByteArrayOutputStream().apply {
                    write("fLaC".toByteArray(StandardCharsets.US_ASCII))
                    // STREAMINFO block (not last)
                    write(byteArrayOf(0x00, 0x00, 0x00, 34))
                    write(ByteArray(34))
                    // PICTURE block (type 6, last block -> 0x86)
                    write(0x86)
                    write((picBlock.size ushr 16) and 0xFF)
                    write((picBlock.size ushr 8) and 0xFF)
                    write(picBlock.size and 0xFF)
                    write(picBlock)
                }.toByteArray()
            )
        }

        val extracted = BackupMediaMetadataHelper.extractAudioArtworkBitmap(
            context = context,
            sourceUri = null,
            localFile = flacFile,
            maxDim = 128
        )
        assertNotNull(extracted)
        assertTrue((extracted?.width ?: 0) > 0 && (extracted?.height ?: 0) > 0)
    }

    @Test
    fun `Cloud-Only collection items appear immediately via mergeFilterAndSortCollectionItems and isOriginalLocalFilePresent fails fast`() {
        val orchestrator = ServiceLocator.getInstance(context).orchestrator
        val existingFile = File(tempDir, "present_photo.jpg").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val deletedFile = File(tempDir, "deleted_photo.jpg")

        val items = (1..320).map { idx ->
            val isMissing = idx > 10
            val uri = when {
                idx == 1 -> android.net.Uri.fromFile(existingFile).toString()
                idx % 2 == 0 -> android.net.Uri.fromFile(File(tempDir, "missing_$idx.jpg")).toString()
                else -> "content://media/external/file/${9_000_000 + idx}"
            }
            BackupItemEntity(
                id = "cloud_item_$idx",
                sourceUri = uri,
                displayName = "cloud_file_$idx.${if (idx % 3 == 0) "mp3" else if (idx % 3 == 1) "mp4" else "jpg"}",
                mimeType = "application/octet-stream",
                category = when (idx % 3) {
                    0 -> BackupCategory.MUSIC.name
                    1 -> BackupCategory.VIDEO.name
                    else -> BackupCategory.PHOTO.name
                },
                sizeBytes = 250_000L + idx,
                sha256 = "sha_cloud_$idx",
                status = JobStatus.COMPLETED.name,
                totalParts = 1,
                uploadedParts = 1,
                uploadedBytes = 250_000L + idx,
                botId = 1L,
                targetChatId = 2L,
                createdAt = 1_700_000_000_000L + idx,
                updatedAt = 1_700_000_000_000L + idx,
                backedUpAt = 1_700_000_000_000L + idx
            ).also { item ->
                if (idx == 2) {
                    assertTrue(!orchestrator.isOriginalLocalFilePresent(item.copy(sourceUri = android.net.Uri.fromFile(deletedFile).toString())))
                }
            }
        }

        // Walaupun deviceCandidates kosong (belum selesai scan perangkat), seluruh 320 item DB (termasuk Cloud-Only) langsung tampil
        val merged = com.example.ui.MainBackupViewModel.mergeFilterAndSortCollectionItems(
            dbItems = items,
            deviceCandidates = emptyList(),
            tab = com.example.ui.CollectionTab.ALL,
            query = "",
            sort = com.example.ui.SortOption.NEWEST
        )
        assertEquals(320, merged.size)
        assertTrue(orchestrator.isOriginalLocalFilePresent(items.first()))
        assertTrue(!orchestrator.isOriginalLocalFilePresent(items[1]))
        assertTrue(!orchestrator.isOriginalLocalFilePresent(items.last()))
    }

    @Test
    @Suppress("DEPRECATION")
    fun `speed optimization removes stream sleep cap in default mode, ignores UI_HIDDEN buffer shrink, and enables parallel multi-part transfers`() = runBlocking {
        // 1. Default SEDANG dan CEPAT wajib tanpa streamPacingDelayMs (Thread.sleep per blok I/O)
        assertEquals(0L, com.example.data.prefs.UploadSpeedMode.SEDANG.streamPacingDelayMs)
        assertEquals(0L, com.example.data.prefs.UploadSpeedMode.CEPAT.streamPacingDelayMs)
        assertTrue(com.example.data.prefs.UploadSpeedMode.SEDANG.ioBufferSizeBytes >= 512 * 1024)
        assertTrue(com.example.data.prefs.UploadSpeedMode.CEPAT.ioBufferSizeBytes >= 1024 * 1024)

        // 2. SharedTelegramHttp menggunakan HTTP/1.1 agar setiap stream paralel mendapat koneksi TCP terpisah
        assertEquals(listOf(Protocol.HTTP_1_1), com.example.network.SharedTelegramHttp.client.protocols)
        assertEquals(listOf(Protocol.HTTP_1_1), com.example.network.SharedTelegramHttp.downloadClient.protocols)

        // 3. TRIM_MEMORY_UI_HIDDEN (level 20 saat pindah aplikasi) tidak boleh menciutkan buffer ke 64 KB
        com.example.backup.IntegrityChecker.simulatedLowMemoryMode = false
        com.example.backup.IntegrityChecker.onTrimMemorySignal(0)
        assertEquals(1024 * 1024, com.example.backup.IntegrityChecker.resolveAdaptiveBufferSize(1024 * 1024))
        com.example.backup.IntegrityChecker.onTrimMemorySignal(android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        assertEquals(512 * 1024, com.example.backup.IntegrityChecker.resolveAdaptiveBufferSize(512 * 1024))

        // 4. Multi-part download & upload berjalan paralel lintas bagian (> 1 in-flight part sekaligus)
        val db = androidx.room.Room.inMemoryDatabaseBuilder(
            context,
            com.example.data.db.BackupDatabase::class.java
        ).allowMainThreadQueries().build()
        val prefs = com.example.data.prefs.AppPreferencesRepository(context)
        prefs.setChunkSizeMiB(5)
        prefs.setUploadSpeedMode(com.example.data.prefs.UploadSpeedMode.SEDANG)
        prefs.setNetworkPolicy(com.example.data.prefs.NetworkPolicyMode.WIFI_AND_CELLULAR)
        val tokenStore = com.example.security.SecureTokenStore(context)
        val nowMs = System.currentTimeMillis()
        tokenStore.saveBackupBotConfig(
            com.example.security.VerifiedBotConfig(
                token = "123456:PARALLEL_TEST_TOKEN_ABCDEF",
                botId = 1001L,
                botUsername = "parallel_test_bot",
                botFirstName = "Parallel Test Bot",
                verifiedChatId = -100999L,
                verifiedChatTitle = "ParallelChat",
                verifiedUserId = 1001L,
                verifiedAt = nowMs,
                lastCheckedAt = nowMs,
                lastCheckOk = true,
                verificationStatus = com.example.security.BotConfigStatus.BERHASIL.name,
                ownerIdentityPaired = true
            )
        )

        val concurrentDownloadsNow = AtomicInteger(0)
        val maxConcurrentDownloads = AtomicInteger(0)
        val concurrentUploadsNow = AtomicInteger(0)
        val maxConcurrentUploads = AtomicInteger(0)
        val cloudPayloads = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
        val uploadSeq = AtomicInteger(0)

        val parallelFakeClient = object : TelegramBackupClient() {
            override suspend fun sendDocumentFile(
                token: String,
                chatId: Long,
                file: File,
                uploadFileName: String,
                mimeType: String,
                caption: String,
                onProgressBytes: (Long) -> Unit
            ): TelegramApiResult<com.example.network.TelegramDocumentReceipt> {
                val active = concurrentUploadsNow.incrementAndGet()
                maxConcurrentUploads.updateAndGet { prev -> maxOf(prev, active) }
                try {
                    kotlinx.coroutines.delay(45L)
                    val seq = uploadSeq.incrementAndGet()
                    val fId = "parallel_file_$seq"
                    cloudPayloads[fId] = file.readBytes()
                    onProgressBytes(file.length())
                    return TelegramApiResult.Success(
                        com.example.network.TelegramDocumentReceipt(
                            messageId = 5000L + seq,
                            fileId = fId,
                            fileUniqueId = "u_$seq",
                            fileName = uploadFileName,
                            fileSize = file.length(),
                            mimeType = mimeType
                        )
                    )
                } finally {
                    concurrentUploadsNow.decrementAndGet()
                }
            }

            override suspend fun downloadFileById(
                token: String,
                fileId: String,
                destinationFile: File,
                onProgressBytes: (Long) -> Unit
            ): TelegramApiResult<File> {
                val active = concurrentDownloadsNow.incrementAndGet()
                maxConcurrentDownloads.updateAndGet { prev -> maxOf(prev, active) }
                try {
                    kotlinx.coroutines.delay(50L)
                    val data = cloudPayloads[fileId]
                        ?: return TelegramApiResult.Error(404, 404, "Missing fake payload", false)
                    destinationFile.parentFile?.mkdirs()
                    destinationFile.writeBytes(data)
                    onProgressBytes(data.size.toLong())
                    return TelegramApiResult.Success(destinationFile)
                } finally {
                    concurrentDownloadsNow.decrementAndGet()
                }
            }
        }

        val logger = com.example.logging.ActivityLogger(db.backupDao(), tokenStore, prefs, com.example.network.TelegramLoggingClient())
        val orchestrator = com.example.backup.BackupAndRestoreOrchestrator(
            context = context,
            dao = db.backupDao(),
            tokenStore = tokenStore,
            preferences = prefs,
            networkPolicyManager = com.example.network.NetworkPolicyManager(context),
            backupClient = parallelFakeClient,
            logger = logger,
            delayProvider = { _ -> }
        )

        val largeBytes = ByteArray(11 * 1024 * 1024) { ((it * 31) % 251).toByte() } // 3 bagian @ 5 MiB
        val largeFile = File(tempDir, "parallel_test_video.bin").apply { writeBytes(largeBytes) }
        val enqueue = orchestrator.inspectAndEnqueueUri(
            uri = android.net.Uri.fromFile(largeFile),
            allowDuplicateOverride = true,
            triggerQueueImmediately = false
        ) as com.example.backup.EnqueueOutcome.Enqueued

        orchestrator.processPendingQueue(isManualTrigger = true, waitIfAlreadyRunning = true)
        val completed = db.backupDao().getItemById(enqueue.item.id)!!
        assertEquals(JobStatus.COMPLETED.name, completed.status)
        assertEquals(3, completed.totalParts)
        assertEquals(2, maxConcurrentUploads.get())

        val restoreResult = orchestrator.restoreBackedUpFile(completed.id)
        assertTrue(restoreResult.isSuccess)
        assertTrue("Multi-part restore must download parts concurrently", maxConcurrentDownloads.get() >= 2)
        db.close()
    }

    @Test
    fun `ELRC token resolution, word grouping, gradient wipe progress, subtle scale-up, and 60fps clock interpolation behave smoothly`() {
        val elrcRaw = """
            [00:00.00]<00:00.00>Hu<00:00.40>mi<00:00.80>ngang <00:01.40>ma<00:01.80>la<00:02.20>lim<00:02.80>
            [00:03.20]<00:03.20>Lagu <00:03.70>indah
        """.trimIndent()
        val lines = BackupMediaMetadataHelper.parseLyricsLines(elrcRaw)
        assertEquals(2, lines.size)

        val line1Tokens = resolveElrcLineTokens(lines[0], lines[1].timestampMs)
        assertEquals(6, line1Tokens.size)
        assertEquals("Hu", line1Tokens[0].text)
        assertEquals(0L, line1Tokens[0].startMs)
        assertEquals(400L, line1Tokens[0].endMs)

        val line2Tokens = resolveElrcLineTokens(lines[1], null)
        assertEquals(2, line2Tokens.size)
        // Last token without explicit endMs gets bounded fallback duration
        assertEquals(3_700L, line2Tokens[1].startMs)
        assertTrue(line2Tokens[1].endMs >= 3_800L)

        // Word grouping keeps multi-syllable words ("Humingang " & "malalim") together without mid-word breaks
        val groups1 = groupElrcTokensByWord(line1Tokens)
        assertEquals(2, groups1.size)
        assertEquals(listOf("Hu", "mi", "ngang "), groups1[0].map { it.text })
        assertEquals(listOf("ma", "la", "lim"), groups1[1].map { it.text })

        // Smooth left-to-right gradient wipe tracks token timestamp duration
        assertEquals(0f, computeSyllableWipeProgress(1_400L, 1_800L, 1_350L), 0.001f)
        assertEquals(0.5f, computeSyllableWipeProgress(1_400L, 1_800L, 1_600L), 0.001f)
        assertEquals(1f, computeSyllableWipeProgress(1_400L, 1_800L, 1_800L), 0.001f)

        // Subtle scale-up lifts during token duration and eases back to 1f smoothly
        assertEquals(1f, computeSyllableScaleFactor(1_400L, 1_800L, 1_300L), 0.0001f)
        val midScale = computeSyllableScaleFactor(1_400L, 1_800L, 1_600L)
        assertTrue("Active syllable should subtly scale up (~1.05x), was $midScale", midScale in 1.045f..1.06f)
        val settledScale = computeSyllableScaleFactor(1_400L, 1_800L, 2_000L)
        assertEquals(1f, settledScale, 0.0001f)

        // 60fps withFrameNanos interpolation advances smoothly between ExoPlayer ticks and never jitters backward
        val (frame16Ms, reset16) = advanceMonotonicLyricClockMs(
            exoPosMs = 1_000L,
            anchorExoPosMs = 1_000L,
            anchorFrameNanos = 1_000_000_000L,
            currentFrameNanos = 1_016_666_667L,
            currentDisplayedMs = 1_000L,
            playbackSpeed = 1.0f,
            isExoActivelyPlaying = true
        )
        assertTrue("16.6ms vsync should interpolate forward (~1016ms), got $frame16Ms", frame16Ms in 1_015L..1_017L)
        assertTrue(!reset16)

        // Slightly lagging ExoPlayer reading must NOT pull clock backward
        val (lagHeldMs, _) = advanceMonotonicLyricClockMs(
            exoPosMs = 1_012L,
            anchorExoPosMs = 1_000L,
            anchorFrameNanos = 1_000_000_000L,
            currentFrameNanos = 1_020_000_000L,
            currentDisplayedMs = frame16Ms,
            playbackSpeed = 1.0f,
            isExoActivelyPlaying = true
        )
        assertTrue("Monotonic clock must never flicker backward", lagHeldMs >= frame16Ms)

        // Large seek jump (> 200ms) snaps instantaneously
        val (seekSnappedMs, resetSeek) = advanceMonotonicLyricClockMs(
            exoPosMs = 15_000L,
            anchorExoPosMs = 1_012L,
            anchorFrameNanos = 1_020_000_000L,
            currentFrameNanos = 1_036_000_000L,
            currentDisplayedMs = lagHeldMs,
            playbackSpeed = 1.0f,
            isExoActivelyPlaying = true
        )
        assertEquals(15_000L, seekSnappedMs)
        assertTrue(resetSeek)

        // Sub-millisecond phase-locked clock never stalls during 120ms AudioTrack HAL interval and catches up smoothly
        var smoothClock = 24_000.0
        val stepDeltas = ArrayList<Double>()
        repeat(7) {
            val next = advanceSmoothLyricExactClockMs(
                exoPosMs = 24_000L, // HAL frozen for ~116ms
                prevExactMs = smoothClock,
                frameDeltaNanos = 16_666_667L,
                playbackSpeed = 1.0f,
                isExoActivelyPlaying = true
            )
            stepDeltas.add(next - smoothClock)
            smoothClock = next
        }
        assertTrue("Every frame during HAL wait must advance smoothly (> 10ms/frame)", stepDeltas.all { it > 10.0 })
        assertTrue("Smooth clock should advance past old 65ms clamp without freezing ($smoothClock)", smoothClock > 24_100.0)
        // When HAL finally ticks to 24_120L, phase-lock glides smoothly without a big jump
        val catchup = advanceSmoothLyricExactClockMs(
            exoPosMs = 24_120L,
            prevExactMs = smoothClock,
            frameDeltaNanos = 16_666_667L,
            playbackSpeed = 1.0f,
            isExoActivelyPlaying = true
        )
        assertTrue("Catchup step must stay smooth (< 25ms), was ${catchup - smoothClock}", (catchup - smoothClock) in 12.0..25.0)
        val exactWipe = computeSyllableWipeProgressExact(1_400L, 1_800L, 1_550.5)
        assertEquals(0.37625f, exactWipe, 0.0001f)

        // Wide feathered pixel gradient keeps 60–80px feathering zone and 7 cubic-smoothstep cyan stops
        val upcomingColor = androidx.compose.ui.graphics.Color.White.copy(alpha = 0.46f)
        val pxStartSpec = buildFeatheredPixelGradientSpec(
            wipeProgress = 0f,
            tokenWidthPx = 140f,
            featherWidthPx = 72f,
            activeColor = LiquidElectricCyan,
            upcomingColor = upcomingColor
        )
        assertEquals(-72f, pxStartSpec.startX, 0.01f)
        assertEquals(0f, pxStartSpec.endX, 0.01f)
        assertEquals(7, pxStartSpec.colorStops.size)
        assertEquals(LiquidElectricCyan, pxStartSpec.colorStops.first().second)

        val pxMidSpec = buildFeatheredPixelGradientSpec(
            wipeProgress = 0.5f,
            tokenWidthPx = 140f,
            featherWidthPx = 999f, // coerced to max 80px
            activeColor = LiquidElectricCyan,
            upcomingColor = upcomingColor
        )
        assertEquals(80f, pxMidSpec.endX - pxMidSpec.startX, 0.01f)
        assertTrue(pxMidSpec.colorStops[0].second.red < pxMidSpec.colorStops[3].second.red &&
            pxMidSpec.colorStops[3].second.red < pxMidSpec.colorStops[6].second.red)

        val pxEndSpec = buildFeatheredPixelGradientSpec(
            wipeProgress = 1f,
            tokenWidthPx = 140f,
            featherWidthPx = 12f, // coerced to min 60px
            activeColor = LiquidElectricCyan,
            upcomingColor = upcomingColor
        )
        assertEquals(60f, pxEndSpec.endX - pxEndSpec.startX, 0.01f)
        assertTrue(pxEndSpec.startX >= 140f)

        // Wide feathered fallback gradient stops transition smoothly across the full span with zero sharp hard-cut steps
        val earlyStops = buildFeatheredGradientColors(
            wipeProgress = 0.05f,
            activeColor = LiquidElectricCyan,
            upcomingColor = upcomingColor
        )
        assertEquals(9, earlyStops.size)
        // Even at 5% wipe progress, left edge eases softly rather than snapping straight to 100% cyan
        assertTrue("Early left edge red/alpha should bloom softly near upcoming", earlyStops.first().second.alpha < 0.7f)

        val midStops = buildFeatheredGradientColors(
            wipeProgress = 0.50f,
            activeColor = LiquidElectricCyan,
            upcomingColor = upcomingColor
        )
        assertEquals(0f, midStops.first().first, 0.0001f)
        assertEquals(1f, midStops.last().first, 0.0001f)
        // Wide transition span spans multiple interior stops smoothly decreasing cyan intensity (red channel rises from 0 to 1)
        assertTrue(midStops[0].second.red < midStops[4].second.red && midStops[4].second.red < midStops[8].second.red)
        // Active bright cyan matches Play button accent color
        assertEquals(LiquidElectricCyan, midStops.first().second)

        // Standalone space tokens between words are preserved verbatim during ELRC parsing & word grouping
        val spacedElrc = BackupMediaMetadataHelper.parseLyricsLines("[00:00.00]<00:00.00>Satu<00:00.40> <00:00.50>dua")
        val spacedTokens = resolveElrcLineTokens(spacedElrc.first(), null)
        assertEquals(listOf("Satu", " ", "dua"), spacedTokens.map { it.text })
        val spacedGroups = groupElrcTokensByWord(spacedTokens)
        assertEquals(3, spacedGroups.size)
        assertEquals(listOf(" "), spacedGroups[1].map { it.text })
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp")
    fun `InAppMusicPlayerView renders active ELRC line with FlowRow syllable tokens and preserves full-line semantics`() {
        val baseItem = BackupItemEntity(
            id = "music_elrc_flowrow_1",
            sourceUri = "content://media/external/audio/media/503",
            displayName = "Humingang Malalim.flac",
            mimeType = "audio/flac",
            category = BackupCategory.MUSIC.name,
            sizeBytes = 12_000_000L,
            sha256 = "hash_elrc_flow_1",
            status = JobStatus.COMPLETED.name,
            totalParts = 1,
            uploadedParts = 1,
            uploadedBytes = 12_000_000L,
            botId = 1L,
            targetChatId = 2L,
            createdAt = 1_700_000_000_000L,
            updatedAt = 1_700_000_000_000L,
            backedUpAt = 1_700_000_000_000L
        )

        composeTestRule.setContent {
            TelegramAutoBackupTheme {
                InAppMusicPlayerView(
                    state = InAppMediaPreviewState(
                        item = baseItem,
                        isAudio = true,
                        audioTitle = "Multo",
                        audioArtist = "Cup of Joe",
                        // Line 0 starts at 00:00.00 so it is immediately the active ELRC line at pos = 0ms
                        audioLyrics = "[00:00.00]<00:00.00>Hu<00:00.40><00:00.40>mi<00:00.80><00:00.80>ngang <00:01.20><00:01.20>ma<00:01.60><00:01.60>la<00:02.00><00:02.00>lim<00:02.60>\n[00:04.00]<00:04.00>Baris berikutnya"
                    )
                )
            }
        }

        composeTestRule.onNodeWithTag("music_lyrics_panel").assertIsDisplayed()
        composeTestRule.onNodeWithTag("elrc_active_line_flow_row", useUnmergedTree = true).assertIsDisplayed()
        composeTestRule.onNodeWithTag("elrc_syllable_token_0", useUnmergedTree = true).assertTextEquals("Hu")
        composeTestRule.onNodeWithTag("elrc_syllable_token_1", useUnmergedTree = true).assertTextEquals("mi")
        composeTestRule.onNodeWithTag("elrc_syllable_token_2", useUnmergedTree = true).assertTextEquals("ngang ")
        composeTestRule.onNodeWithTag("elrc_syllable_token_3", useUnmergedTree = true).assertTextEquals("ma")
        composeTestRule.onNodeWithText("Humingang malalim").assertIsDisplayed()
        composeTestRule.onNodeWithText("Baris berikutnya").assertIsDisplayed()
    }

    @Test
    fun `resolveLyricPlaybackPhase detects intro, interlude with empty marker or long gap, cue line, and outro without freezing old lyric`() {
        val rawWithGap = """
            [00:12.00]<00:12.00>Bait <00:13.00>pertama<00:14.20>
            [00:14.50]
            [00:26.00]Bait kedua setelah jeda musik panjang
            [00:40.00]Bait terakhir selesai lebih awal
        """.trimIndent()

        val lines = BackupMediaMetadataHelper.parseLyricsLines(rawWithGap)
        assertEquals(3, lines.size)
        assertEquals(14_500L, lines[0].explicitEndMs)

        // 1. Intro (00:05.00 < 00:12.00)
        val introPhase = resolveLyricPlaybackPhase(lines, posMs = 5_000L, durationMs = 60_000L)
        assertEquals(-1, introPhase.activeLineIndex)
        assertEquals(InstrumentalGapKind.INTRO, introPhase.instrumentalGap)
        assertEquals(0, introPhase.gapInsertBeforeLineIndex)

        // 2. Actively singing line 0 (00:13.20)
        val singingLine0 = resolveLyricPlaybackPhase(lines, posMs = 13_200L, durationMs = 60_000L)
        assertEquals(0, singingLine0.activeLineIndex)
        assertEquals(null, singingLine0.instrumentalGap)

        // 3. Interlude between line 0 (ends ~14.2s) and line 1 (starts 26.0s) at 19.0s: previous line de-highlights!
        val interludePhase = resolveLyricPlaybackPhase(lines, posMs = 19_000L, durationMs = 60_000L)
        assertEquals(-1, interludePhase.activeLineIndex)
        assertEquals(InstrumentalGapKind.INTERLUDE, interludePhase.instrumentalGap)
        assertEquals(1, interludePhase.gapInsertBeforeLineIndex)
        assertTrue(interludePhase.remainingGapMs in 6_500L..7_500L)

        // 4. Long pause in plain LRC without explicit end marker (26s -> 40s, around 35s should enter interlude)
        val plainInterlude = resolveLyricPlaybackPhase(lines, posMs = 35_000L, durationMs = 60_000L)
        assertEquals(-1, plainInterlude.activeLineIndex)
        assertEquals(InstrumentalGapKind.INTERLUDE, plainInterlude.instrumentalGap)
        assertEquals(2, plainInterlude.gapInsertBeforeLineIndex)

        // 5. Outro after final line finishes (~43s) until song end (60s)
        val outroPhase = resolveLyricPlaybackPhase(lines, posMs = 50_000L, durationMs = 60_000L)
        assertEquals(-1, outroPhase.activeLineIndex)
        assertEquals(InstrumentalGapKind.OUTRO, outroPhase.instrumentalGap)
        assertEquals(3, outroPhase.gapInsertBeforeLineIndex)

        // 6. Explicit cue text recognition
        assertTrue(isInstrumentalCueText("♪"))
        assertTrue(isInstrumentalCueText("[Instrumental]"))
        assertTrue(isInstrumentalCueText("..."))
        assertTrue(!isInstrumentalCueText("Halo dunia"))

        // 7. Held long notes (nada panjang) without closing timestamp stay highlighted instead of jumping to instrumental
        val longNoteLines = BackupMediaMetadataHelper.parseLyricsLines(
            "[00:20.00]Selamanya\n[00:26.50]Berikutnya\n[00:30.00]<00:30.00>Kau<00:30.60>lah\n[00:36.00]Akhir"
        )
        val plainHeld = resolveLyricPlaybackPhase(longNoteLines, posMs = 24_800L, durationMs = 45_000L)
        assertEquals(0, plainHeld.activeLineIndex)
        assertEquals(null, plainHeld.instrumentalGap)

        val elrcHeld = resolveLyricPlaybackPhase(longNoteLines, posMs = 34_200L, durationMs = 45_000L)
        assertEquals(2, elrcHeld.activeLineIndex)
        assertEquals(null, elrcHeld.instrumentalGap)

        // 8. Exact millisecond boundary handoff between intro/instrumental and vocal line (zero delay, zero overlap)
        val rightBeforeVocal = resolveLyricPlaybackPhase(lines, posMs = 11_999L, durationMs = 60_000L)
        assertEquals(-1, rightBeforeVocal.activeLineIndex)
        assertEquals(InstrumentalGapKind.INTRO, rightBeforeVocal.instrumentalGap)

        val exactVocalStart = resolveLyricPlaybackPhase(lines, posMs = 12_000L, durationMs = 60_000L)
        assertEquals(0, exactVocalStart.activeLineIndex)
        assertEquals(null, exactVocalStart.instrumentalGap)
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp")
    fun `InAppMusicPlayerView renders animated instrumental indicator during intro silent gap before first lyric`() {
        val baseItem = BackupItemEntity(
            id = "music_intro_gap_1",
            sourceUri = "content://media/external/audio/media/504",
            displayName = "Intro Wave Song.mp3",
            mimeType = "audio/mpeg",
            category = BackupCategory.MUSIC.name,
            sizeBytes = 6_000_000L,
            sha256 = "hash_intro_gap_1",
            status = JobStatus.COMPLETED.name,
            totalParts = 1,
            uploadedParts = 1,
            uploadedBytes = 6_000_000L,
            botId = 1L,
            targetChatId = 2L,
            createdAt = 1_700_000_000_000L,
            updatedAt = 1_700_000_000_000L,
            backedUpAt = 1_700_000_000_000L
        )

        composeTestRule.setContent {
            TelegramAutoBackupTheme {
                InAppMusicPlayerView(
                    state = InAppMediaPreviewState(
                        item = baseItem,
                        isAudio = true,
                        audioTitle = "Instrumental Intro",
                        audioArtist = "Band Test",
                        audioLyrics = "[00:12.00]<00:12.00>Lirik <00:13.00>pertama\n[00:16.00]Lirik kedua",
                        bufferedFraction = 0.7f
                    )
                )
            }
        }

        composeTestRule.onNodeWithTag("music_lyrics_panel").assertIsDisplayed()
        composeTestRule.onNodeWithTag("music_lyrics_instrumental_indicator", useUnmergedTree = true).assertIsDisplayed()
        composeTestRule.onNodeWithText("Intro • Musik", useUnmergedTree = true).assertIsDisplayed()
        composeTestRule.onNodeWithTag("slider_music_seek").assertIsDisplayed()
        composeTestRule.onNodeWithTag("music_buffered_progress_bar", useUnmergedTree = true).assertIsDisplayed()
    }

    private fun encodeSynchsafeInt(value: Int): ByteArray = byteArrayOf(
        ((value ushr 21) and 0x7F).toByte(),
        ((value ushr 14) and 0x7F).toByte(),
        ((value ushr 7) and 0x7F).toByte(),
        (value and 0x7F).toByte()
    )

    private fun encodeIntBE(value: Int): ByteArray = byteArrayOf(
        ((value ushr 24) and 0xFF).toByte(),
        ((value ushr 16) and 0xFF).toByte(),
        ((value ushr 8) and 0xFF).toByte(),
        (value and 0xFF).toByte()
    )

    private fun encodeIntLE(value: Int): ByteArray = byteArrayOf(
        (value and 0xFF).toByte(),
        ((value ushr 8) and 0xFF).toByte(),
        ((value ushr 16) and 0xFF).toByte(),
        ((value ushr 24) and 0xFF).toByte()
    )

    private fun buildMp4Box(type: String, payload: ByteArray): ByteArray {
        val totalSize = 8 + payload.size
        return encodeIntBE(totalSize) + type.toByteArray(StandardCharsets.ISO_8859_1) + payload
    }

    private fun buildVorbisCommentPayload(vendor: String, comments: List<String>): ByteArray {
        val out = ByteArrayOutputStream()
        val vendorBytes = vendor.toByteArray(StandardCharsets.UTF_8)
        out.write(encodeIntLE(vendorBytes.size))
        out.write(vendorBytes)
        out.write(encodeIntLE(comments.size))
        for (comment in comments) {
            val cb = comment.toByteArray(StandardCharsets.UTF_8)
            out.write(encodeIntLE(cb.size))
            out.write(cb)
        }
        return out.toByteArray()
    }
}
