package com.example

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Looper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.backup.BackupAndRestoreOrchestrator
import com.example.backup.MediaDetectionAndScanner
import com.example.data.db.BackupDatabase
import com.example.data.db.BackupItemEntity
import com.example.data.db.JobStatus
import com.example.data.prefs.AppPreferencesRepository
import com.example.logging.ActivityLogger
import com.example.media.BackgroundMusicEngine
import com.example.media.BackgroundMusicState
import com.example.media.CoverColorExtractor
import com.example.media.MusicPlaybackService
import com.example.network.NetworkPolicyManager
import com.example.security.SecureTokenStore
import com.example.ui.InAppMediaPreviewState
import com.example.ui.MainBackupViewModel
import com.example.ui.screens.BufferedSeekBarWithGrayShadow
import com.example.ui.screens.InAppMusicPlayerView
import com.example.ui.screens.LiquidMusicMiniPlayerBar
import com.example.ui.theme.TelegramAutoBackupTheme
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BackgroundMusicPlayerTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var context: Context
    private lateinit var db: BackupDatabase
    private lateinit var tokenStore: SecureTokenStore
    private lateinit var prefs: AppPreferencesRepository
    private lateinit var fakeBackupClient: Stage3FakeTelegramBackupClient
    private lateinit var fakeLoggingClient: Stage3FakeTelegramLoggingClient
    private lateinit var logger: ActivityLogger
    private lateinit var orchestrator: BackupAndRestoreOrchestrator
    private lateinit var scanner: MediaDetectionAndScanner
    private lateinit var tempDir: File
    private lateinit var testScope: CoroutineScope
    private lateinit var musicEngine: BackgroundMusicEngine

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        tempDir = File(context.cacheDir, "bg_music_player_test_${System.nanoTime()}").apply { mkdirs() }
        db = Room.inMemoryDatabaseBuilder(context, BackupDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        tokenStore = SecureTokenStore(context).apply {
            clearBackupBotConfig()
            clearLoggingBotConfig()
        }
        prefs = AppPreferencesRepository(context)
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
        ServiceLocator.setTestOverrides(
            dao = db.backupDao(),
            preferences = prefs,
            orchestrator = orchestrator,
            mediaScanner = scanner
        )
        testScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        onlineFlag.set(true)
        musicEngine = BackgroundMusicEngine(
            context = context,
            orchestratorProvider = { orchestrator },
            engineScope = testScope,
            isOnlineProvider = { onlineFlag.get() }
        )
    }

    private val onlineFlag = AtomicBoolean(true)

    @After
    fun tearDown() {
        runCatching { musicEngine.stopPlayback() }
        runCatching {
            val locator = ServiceLocator.getInstance(context)
            if (locator.isMusicEngineInitialized) {
                locator.musicEngine.stopPlayback()
            }
        }
        runCatching { scanner.stopContinuousBackgroundWatch() }
        runBlocking {
            runCatching { testScope.coroutineContext[Job]?.cancelAndJoin() }
            delay(150L)
        }
        ServiceLocator.clearTestOverrides()
        runCatching { db.close() }
        tempDir.deleteRecursively()
    }

    private fun createDummyMp3Item(id: String, name: String, createdAt: Long): BackupItemEntity {
        val file = File(tempDir, name).apply {
            // Frame MP3 MPEG-1 Layer III 128kbps 44.1kHz valid (417 byte/frame x 15 frame) agar ExoPlayer
            // tidak melempar UnrecognizedInputFormatException secara asinkron saat tes berlangsung.
            val frameSize = 417
            val frameCount = 15
            val bytes = ByteArray(frameSize * frameCount)
            for (f in 0 until frameCount) {
                val base = f * frameSize
                bytes[base] = 0xFF.toByte()
                bytes[base + 1] = 0xFB.toByte()
                bytes[base + 2] = 0x90.toByte()
                bytes[base + 3] = 0x00.toByte()
            }
            writeBytes(bytes)
        }
        return BackupItemEntity(
            id = id,
            sourceUri = Uri.fromFile(file).toString(),
            displayName = name,
            mimeType = "audio/mpeg",
            category = "MUSIC",
            sizeBytes = file.length(),
            sha256 = "sha_$id",
            status = JobStatus.COMPLETED.name,
            totalParts = 1,
            uploadedParts = 1,
            uploadedBytes = file.length(),
            botId = 1L,
            targetChatId = 2L,
            createdAt = createdAt,
            updatedAt = createdAt,
            backedUpAt = createdAt
        )
    }

    private fun createCloudOnlyMp3Item(id: String, name: String, createdAt: Long): BackupItemEntity {
        return BackupItemEntity(
            id = id,
            sourceUri = "deleted_local://cloud_only_$id",
            displayName = name,
            mimeType = "audio/mpeg",
            category = "MUSIC",
            sizeBytes = 4096L,
            sha256 = "sha_$id",
            status = JobStatus.COMPLETED.name,
            totalParts = 1,
            uploadedParts = 1,
            uploadedBytes = 4096L,
            botId = 1L,
            targetChatId = 2L,
            createdAt = createdAt,
            updatedAt = createdAt,
            backedUpAt = createdAt
        )
    }

    private suspend fun waitUntilReady(itemId: String) {
        withTimeout(6_000L) {
            while (true) {
                shadowOf(Looper.getMainLooper()).idle()
                val snap = musicEngine.musicState.value
                if (snap.activeItem?.id == itemId && snap.previewState?.mediaUri != null && !snap.isPreparing) {
                    break
                }
                delay(20L)
            }
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `manifest declares FOREGROUND_SERVICE_MEDIA_PLAYBACK and MusicPlaybackService with mediaPlayback type`() {
        val pm = context.packageManager
        val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of((PackageManager.GET_PERMISSIONS or PackageManager.GET_SERVICES or PackageManager.GET_ACTIVITIES).toLong())
            )
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(
                context.packageName,
                PackageManager.GET_PERMISSIONS or PackageManager.GET_SERVICES or PackageManager.GET_ACTIVITIES
            )
        }

        val perms = pkgInfo.requestedPermissions?.toList().orEmpty()
        assertTrue(
            "AndroidManifest must request FOREGROUND_SERVICE_MEDIA_PLAYBACK",
            "android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK" in perms
        )

        val serviceInfo = pkgInfo.services?.firstOrNull {
            it.name == MusicPlaybackService::class.java.name
        }
        assertNotNull("MusicPlaybackService must be registered in AndroidManifest", serviceInfo)
        assertTrue(
            "MusicPlaybackService must declare foregroundServiceType mediaPlayback",
            (serviceInfo!!.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK) != 0
        )

        val mainActivityInfo = pkgInfo.activities?.firstOrNull {
            it.name == MainActivity::class.java.name
        }
        assertNotNull(mainActivityInfo)
        assertEquals(
            "MainActivity should use launchMode singleTop for notification re-entry",
            android.content.pm.ActivityInfo.LAUNCH_SINGLE_TOP,
            mainActivityInfo!!.launchMode
        )

        val intent = android.content.Intent("androidx.media3.session.MediaSessionService").apply {
            setPackage(context.packageName)
        }
        val resolved = pm.queryIntentServices(intent, PackageManager.MATCH_ALL)
        assertTrue(
            "MusicPlaybackService must handle androidx.media3.session.MediaSessionService",
            resolved.any { it.serviceInfo.name == MusicPlaybackService::class.java.name }
        )
    }

    @Test
    fun `BackgroundMusicEngine auto-advances through playlist when tracks finish without UI attached`() = runBlocking {
        val track1 = createDummyMp3Item("m1", "01_Morning.mp3", 3_000L)
        val track2 = createDummyMp3Item("m2", "02_Afternoon.mp3", 2_000L)
        val track3 = createDummyMp3Item("m3", "03_Evening.mp3", 1_000L)
        db.backupDao().upsertItem(track1)
        db.backupDao().upsertItem(track2)
        db.backupDao().upsertItem(track3)

        musicEngine.playTrack(track1, listOf(track1, track2, track3))
        waitUntilReady("m1")

        val snap1 = musicEngine.musicState.value
        assertEquals("m1", snap1.activeItem?.id)
        assertEquals(0, snap1.currentIndex)
        assertFalse(snap1.hasPrevious)
        assertTrue(snap1.hasNext)
        assertTrue(musicEngine.serviceLaunchRequests.get() >= 1)
        assertTrue(musicEngine.shouldKeepServiceAliveOnTaskRemoved())

        // Lagu pertama selesai -> otomatis pindah ke lagu ke-2
        musicEngine.onTrackPlaybackEnded()
        waitUntilReady("m2")

        val snap2 = musicEngine.musicState.value
        assertEquals("m2", snap2.activeItem?.id)
        assertEquals(1, snap2.currentIndex)
        assertTrue(snap2.hasPrevious)
        assertTrue(snap2.hasNext)
        assertEquals("2 / 3", snap2.queuePositionLabel)

        // Lagu kedua selesai -> otomatis pindah ke lagu ke-3
        musicEngine.onTrackPlaybackEnded()
        waitUntilReady("m3")

        val snap3 = musicEngine.musicState.value
        assertEquals("m3", snap3.activeItem?.id)
        assertEquals(2, snap3.currentIndex)
        assertTrue(snap3.hasPrevious)
        assertFalse(snap3.hasNext)

        // Lagu terakhir selesai -> berhenti di lagu ke-3 tanpa error
        musicEngine.onTrackPlaybackEnded()
        shadowOf(Looper.getMainLooper()).idle()
        val afterLast = musicEngine.musicState.value
        assertEquals("m3", afterLast.activeItem?.id)
        assertFalse(afterLast.isPlaying)
    }

    @Test
    fun `BackgroundMusicEngine does not auto-advance when autoAdvanceEnabled is false and supports manual prev next stop`() = runBlocking {
        val track1 = createDummyMp3Item("a1", "Alpha.mp3", 2_000L)
        val track2 = createDummyMp3Item("a2", "Beta.mp3", 1_000L)
        db.backupDao().upsertItem(track1)
        db.backupDao().upsertItem(track2)

        musicEngine.playTrack(track1, listOf(track1, track2))
        waitUntilReady("a1")

        musicEngine.setAutoAdvanceEnabled(false)
        musicEngine.onTrackPlaybackEnded()
        delay(60L)
        assertEquals("a1", musicEngine.musicState.value.activeItem?.id)

        assertTrue(musicEngine.skipToNext())
        waitUntilReady("a2")
        assertEquals("a2", musicEngine.musicState.value.activeItem?.id)
        assertFalse(musicEngine.skipToNext())

        assertTrue(musicEngine.skipToPrevious())
        waitUntilReady("a1")
        assertEquals("a1", musicEngine.musicState.value.activeItem?.id)
        assertFalse(musicEngine.skipToPrevious())

        musicEngine.stopPlayback()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(musicEngine.musicState.value.hasActiveSession)
        assertFalse(musicEngine.shouldKeepServiceAliveOnTaskRemoved())
    }

    @Test
    fun `ViewModel closing music preview keeps background music alive and reopens cleanly`() = runBlocking {
        val track1 = createDummyMp3Item("vm_m1", "One.mp3", 3_000L)
        val track2 = createDummyMp3Item("vm_m2", "Two.mp3", 2_000L)
        val video1 = BackupItemEntity(
            id = "vm_v1",
            sourceUri = Uri.fromFile(File(tempDir, "clip.mp4").apply { writeBytes(ByteArray(64)) }).toString(),
            displayName = "clip.mp4",
            mimeType = "video/mp4",
            category = "VIDEO",
            sizeBytes = 64L,
            sha256 = "sha_vm_v1",
            status = JobStatus.COMPLETED.name,
            totalParts = 1,
            uploadedParts = 1,
            uploadedBytes = 64L,
            botId = 1L,
            targetChatId = 2L,
            createdAt = 1_000L,
            updatedAt = 1_000L,
            backedUpAt = 1_000L
        )
        db.backupDao().upsertItem(track1)
        db.backupDao().upsertItem(track2)
        db.backupDao().upsertItem(video1)

        val app = ApplicationProvider.getApplicationContext<Application>()
        val vmStore = androidx.lifecycle.ViewModelStore()
        val viewModel = androidx.lifecycle.ViewModelProvider(
            vmStore,
            androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.getInstance(app)
        )[MainBackupViewModel::class.java]
        try {
            // Tunggu catalog ter-emit dari DB
            withTimeout(4_000L) {
                while (viewModel.filteredCatalogItems.value.size < 3) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(20L)
                }
            }

            viewModel.onCollectionItemPrimaryClick(track1)
            withTimeout(5_000L) {
                while (true) {
                    shadowOf(Looper.getMainLooper()).idle()
                    val modal = viewModel.inAppMediaPreview.value
                    if (modal != null && modal.item.id == "vm_m1" && modal.mediaUri != null) break
                    delay(20L)
                }
            }
            assertEquals(2, viewModel.backgroundMusicState.value.queue.size)
            assertTrue(viewModel.backgroundMusicState.value.hasNext)

            // Menutup dialog hanya menutup UI modal; sesi musik tetap hidup!
            viewModel.closeInAppMediaPreview()
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(viewModel.inAppMediaPreview.value)
            assertTrue(viewModel.backgroundMusicState.value.hasActiveSession)
            assertEquals("vm_m1", viewModel.backgroundMusicState.value.activeItem?.id)

            // Ketuk Mini-Player / Notifikasi membuka dialog lagi
            viewModel.reopenActiveMusicPlayer()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("vm_m1", viewModel.inAppMediaPreview.value?.item?.id)

            // Next track via ViewModel
            viewModel.skipToNextMusicTrack()
            withTimeout(5_000L) {
                while (true) {
                    shadowOf(Looper.getMainLooper()).idle()
                    if (viewModel.inAppMediaPreview.value?.item?.id == "vm_m2") break
                    delay(20L)
                }
            }
            assertEquals("vm_m2", viewModel.backgroundMusicState.value.activeItem?.id)

            // Membuka video menjeda musik agar audio tidak bertabrakan
            viewModel.onCollectionItemPrimaryClick(video1)
            withTimeout(3_000L) {
                while (viewModel.inAppMediaPreview.value?.isVideo != true) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(20L)
                }
            }
            assertTrue(viewModel.inAppMediaPreview.value?.isVideo == true)
            assertFalse(viewModel.backgroundMusicState.value.isPlaying)

            // Hentikan musik & tutup pratinjau sepenuhnya sebelum teardown
            viewModel.closeInAppMediaPreview()
            viewModel.stopBackgroundMusicPlayback()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(viewModel.backgroundMusicState.value.hasActiveSession)
        } finally {
            val vmJob = viewModel.viewModelScope.coroutineContext[Job]
            vmStore.clear()
            kotlinx.coroutines.withTimeoutOrNull(3_000L) {
                while (vmJob != null && !vmJob.isCompleted) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(20L)
                }
            }
        }
    }

    @Test
    fun `InAppMusicPlayerView renders prev next queue chip stop shuffle button and triggers callbacks`() {
        val track = createDummyMp3Item("ui_m1", "Laguku.mp3", 1_000L)
        val prevCount = AtomicInteger(0)
        val nextCount = AtomicInteger(0)
        val toggleAutoCount = AtomicInteger(0)
        val toggleShuffleCount = AtomicInteger(0)
        val stopCount = AtomicInteger(0)

        composeTestRule.setContent {
            TelegramAutoBackupTheme {
                InAppMusicPlayerView(
                    state = InAppMediaPreviewState(
                        item = track,
                        mediaUri = Uri.parse(track.sourceUri),
                        isAudio = true,
                        audioTitle = "Laguku",
                        audioArtist = "Artis Uji",
                        audioDurationMs = 200_000L,
                        isCompleted = true
                    ),
                    sharedPlayer = musicEngine.getOrCreateExoPlayer(),
                    isPlayingOverride = true,
                    hasPreviousTrack = true,
                    hasNextTrack = true,
                    queuePositionLabel = "2 / 5",
                    autoAdvanceEnabled = true,
                    shuffleEnabled = true,
                    onPreviousTrack = { prevCount.incrementAndGet() },
                    onNextTrack = { nextCount.incrementAndGet() },
                    onToggleAutoAdvance = { toggleAutoCount.incrementAndGet() },
                    onToggleShuffle = { toggleShuffleCount.incrementAndGet() },
                    onStopPlayback = { stopCount.incrementAndGet() }
                )
            }
        }

        composeTestRule.onNodeWithTag("chip_music_queue_status")
            .assertIsDisplayed()
            .assertTextContains("Lagu 2 / 5", substring = true)
            .performClick()
        assertEquals(1, toggleAutoCount.get())

        composeTestRule.onNodeWithTag("btn_music_shuffle")
            .assertIsDisplayed()
            .performClick()
        assertEquals(1, toggleShuffleCount.get())

        composeTestRule.onNodeWithTag("btn_music_previous_track")
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()
        assertEquals(1, prevCount.get())

        composeTestRule.onNodeWithTag("btn_music_next_track")
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()
        assertEquals(1, nextCount.get())

        composeTestRule.onNodeWithTag("btn_music_stop_playback")
            .assertIsDisplayed()
            .performClick()
        assertEquals(1, stopCount.get())

        composeTestRule.onNodeWithTag("text_music_time_progress", useUnmergedTree = true)
            .assertTextContains("03:20", substring = true)
        composeTestRule.onNodeWithTag("text_music_play_state", useUnmergedTree = true)
            .assertTextContains("Sedang Memutar", substring = true)
        composeTestRule.onNodeWithTag("btn_music_play_pause")
            .assertIsDisplayed()
        composeTestRule.onNode(
            androidx.compose.ui.test.hasContentDescription("Pause"),
            useUnmergedTree = true
        ).assertIsDisplayed()

        composeTestRule.onNodeWithTag("btn_music_rewind_10s").assertIsDisplayed()
        composeTestRule.onNodeWithTag("btn_music_forward_10s").assertIsDisplayed()
    }

    @Test
    fun `LiquidMusicMiniPlayerBar displays active track and routes controls`() {
        val track = createDummyMp3Item("mini_m1", "Senja_Terindah.mp3", 1_000L)
        val opened = AtomicBoolean(false)
        val toggled = AtomicBoolean(false)
        val nextClicked = AtomicBoolean(false)
        val stopped = AtomicBoolean(false)

        composeTestRule.setContent {
            TelegramAutoBackupTheme {
                LiquidMusicMiniPlayerBar(
                    musicState = BackgroundMusicState(
                        activeItem = track,
                        previewState = InAppMediaPreviewState(
                            item = track,
                            isAudio = true,
                            audioTitle = "Senja Terindah",
                            audioArtist = "Vokal A"
                        ),
                        queue = listOf(track),
                        currentIndex = 0,
                        isPlaying = true,
                        hasNext = false,
                        positionMs = 30_000L,
                        durationMs = 120_000L
                    ),
                    onOpenPlayer = { opened.set(true) },
                    onTogglePlayPause = { toggled.set(true) },
                    onNextTrack = { nextClicked.set(true) },
                    onStopPlayback = { stopped.set(true) }
                )
            }
        }

        composeTestRule.onNodeWithTag("text_mini_player_title", useUnmergedTree = true)
            .assertIsDisplayed()
            .assertTextContains("Senja Terindah", substring = true)
        composeTestRule.onNodeWithTag("text_mini_player_subtitle", useUnmergedTree = true)
            .assertIsDisplayed()
            .assertTextContains("Vokal A", substring = true)

        composeTestRule.onNodeWithTag("btn_mini_player_play_pause").performClick()
        assertTrue(toggled.get())

        composeTestRule.onNodeWithTag("btn_mini_player_next").assertIsNotEnabled()

        composeTestRule.onNodeWithTag("btn_mini_player_stop").performClick()
        assertTrue(stopped.get())

        composeTestRule.onNodeWithTag("music_mini_player_bar").performClick()
        assertTrue(opened.get())
    }

    @Test
    fun `BufferedSeekBarWithGrayShadow stays at zero instead of jumping to end when duration is unknown`() {
        composeTestRule.setContent {
            TelegramAutoBackupTheme {
                BufferedSeekBarWithGrayShadow(
                    currentValue = 24_000f,
                    maxValue = 0f,
                    bufferedFraction = 0.5f,
                    onValueChange = {},
                    onValueChangeFinished = {},
                    sliderTestTag = "slider_unknown_dur",
                    bufferedBarTestTag = "buf_unknown_dur"
                )
            }
        }

        val node = composeTestRule.onNodeWithTag("slider_unknown_dur").fetchSemanticsNode()
        val rangeInfo = node.config[androidx.compose.ui.semantics.SemanticsProperties.ProgressBarRangeInfo]
        assertEquals(0f, rangeInfo.current, 0.001f)
    }

    @Test
    fun `BackgroundMusicEngine shuffle visits all tracks without immediate repeats and skipToPrevious restores history`() = runBlocking {
        val tracks = (1..4).map { idx ->
            createDummyMp3Item("shuf_$idx", "Track_$idx.mp3", 5_000L - idx * 500L).also {
                db.backupDao().upsertItem(it)
            }
        }

        musicEngine.playTrack(tracks.first(), tracks)
        waitUntilReady("shuf_1")

        musicEngine.setShuffleEnabled(true)
        assertTrue(musicEngine.musicState.value.shuffleEnabled)
        assertTrue(musicEngine.musicState.value.hasNext)

        val visitedOrder = mutableListOf(musicEngine.musicState.value.activeItem!!.id)
        repeat(3) {
            assertTrue(musicEngine.skipToNext())
            val nextId = musicEngine.musicState.value.activeItem!!.id
            waitUntilReady(nextId)
            visitedOrder.add(nextId)
        }

        assertEquals(
            "Shuffle must cover all 4 unique tracks in a cycle before repeating",
            4,
            visitedOrder.distinct().size
        )

        // Mundur ke lagu sebelumnya mengikuti riwayat acak secara akurat
        assertTrue(musicEngine.skipToPrevious())
        val expectedBack1 = visitedOrder[visitedOrder.size - 2]
        waitUntilReady(expectedBack1)
        assertEquals(expectedBack1, musicEngine.musicState.value.activeItem?.id)
    }

    @Test
    fun `CoverColorExtractor extracts rich cover palette and notification builds colored actions for Prev PlayPause Next`() {
        val magentaBitmap = android.graphics.Bitmap.createBitmap(48, 48, android.graphics.Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.rgb(190, 28, 120))
        }
        val palette = CoverColorExtractor.extractFromBitmap(magentaBitmap)
        assertTrue(palette.isFromCover)
        assertTrue(android.graphics.Color.alpha(palette.notificationColorArgb) == 255)
        assertTrue(palette.notificationColorArgb != CoverColorExtractor.DefaultPalette.notificationColorArgb)

        val track = createDummyMp3Item("notif_m1", "Cinta_Diam_Diam.flac", 1_000L)
        val playingState = BackgroundMusicState(
            activeItem = track,
            previewState = InAppMediaPreviewState(
                item = track,
                isAudio = true,
                audioTitle = "Cinta Diam-Diam",
                audioArtist = "MW, Brianval",
                coverPalette = palette
            ),
            queue = listOf(track),
            currentIndex = 0,
            isPlaying = true,
            shuffleEnabled = true,
            coverPalette = palette
        )

        val notif = MusicPlaybackService.buildRichMusicNotification(
            context = context,
            state = playingState,
            mediaSession = null,
            coverBitmap = magentaBitmap
        )

        assertTrue(notif.extras.getBoolean(android.app.Notification.EXTRA_COLORIZED, false))
        assertEquals(palette.notificationColorArgb, notif.color)
        assertEquals("Cinta Diam-Diam", notif.extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString())
        assertTrue(
            notif.extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString()?.contains("MW, Brianval") == true
        )
        assertNotNull(notif.actions)
        assertTrue("Notification must include Prev, Play/Pause, Next, Stop actions", notif.actions!!.size >= 4)
        assertEquals(context.getString(R.string.music_previous_track), notif.actions!![0].title.toString())
        assertEquals(context.getString(R.string.music_pause_track), notif.actions!![1].title.toString())
        assertEquals(context.getString(R.string.music_next_track), notif.actions!![2].title.toString())

        val pausedNotif = MusicPlaybackService.buildRichMusicNotification(
            context = context,
            state = playingState.copy(isPlaying = false),
            mediaSession = null,
            coverBitmap = magentaBitmap
        )
        assertEquals(context.getString(R.string.music_play_track), pausedNotif.actions!![1].title.toString())
        magentaBitmap.recycle()
    }

    @Test
    fun `offline sequential auto-advance skips cloud-only tracks seamlessly without flicker`() = runBlocking {
        val local1 = createDummyMp3Item("off_l1", "Local_1.mp3", 4_000L)
        val cloud2 = createCloudOnlyMp3Item("off_c2", "Cloud_2.mp3", 3_000L)
        val cloud3 = createCloudOnlyMp3Item("off_c3", "Cloud_3.mp3", 2_000L)
        val local4 = createDummyMp3Item("off_l4", "Local_4.mp3", 1_000L)
        val queue = listOf(local1, cloud2, cloud3, local4)
        queue.forEach { db.backupDao().upsertItem(it) }

        val observedActiveIds = java.util.Collections.synchronizedList(mutableListOf<String>())
        musicEngine.onMusicStateChangedListener = { st ->
            st.activeItem?.id?.let { observedActiveIds.add(it) }
        }

        onlineFlag.set(false)
        musicEngine.playTrack(local1, queue)
        waitUntilReady("off_l1")

        // Lagu pertama selesai -> langsung lompat melewati off_c2 dan off_c3 menuju off_l4
        musicEngine.onTrackPlaybackEnded()
        waitUntilReady("off_l4")

        val snapAfterSkip = musicEngine.musicState.value
        assertEquals("off_l4", snapAfterSkip.activeItem?.id)
        assertTrue(snapAfterSkip.isPlaying)
        assertFalse(
            "Cloud-only skipped tracks must never flash as activeItem during auto-advance",
            observedActiveIds.any { it == "off_c2" || it == "off_c3" }
        )

        // Lagu terakhir selesai -> berhenti bersih
        musicEngine.onTrackPlaybackEnded()
        withTimeout(3_000L) {
            while (musicEngine.musicState.value.isPlaying) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(20L)
            }
        }
        assertEquals("off_l4", musicEngine.musicState.value.activeItem?.id)
        assertFalse(musicEngine.musicState.value.isPlaying)
    }

    @Test
    fun `offline manual skipToNext and skipToPrevious jump over cloud-only tracks cleanly`() = runBlocking {
        val local1 = createDummyMp3Item("nav_l1", "Nav_1.mp3", 3_000L)
        val cloud2 = createCloudOnlyMp3Item("nav_c2", "Nav_Cloud_2.mp3", 2_000L)
        val local3 = createDummyMp3Item("nav_l3", "Nav_3.mp3", 1_000L)
        val queue = listOf(local1, cloud2, local3)
        queue.forEach { db.backupDao().upsertItem(it) }

        onlineFlag.set(false)
        musicEngine.playTrack(local1, queue)
        waitUntilReady("nav_l1")

        assertTrue(musicEngine.skipToNext())
        waitUntilReady("nav_l3")
        assertEquals("nav_l3", musicEngine.musicState.value.activeItem?.id)

        assertTrue(musicEngine.skipToPrevious())
        waitUntilReady("nav_l1")
        assertEquals("nav_l1", musicEngine.musicState.value.activeItem?.id)
    }

    @Test
    fun `offline shuffle skips cloud-only tracks and stops cleanly when no other offline track exists`() = runBlocking {
        val local1 = createDummyMp3Item("sh_off_l1", "Shuf_L1.mp3", 5_000L)
        val cloud2 = createCloudOnlyMp3Item("sh_off_c2", "Shuf_C2.mp3", 4_000L)
        val cloud3 = createCloudOnlyMp3Item("sh_off_c3", "Shuf_C3.mp3", 3_000L)
        val local4 = createDummyMp3Item("sh_off_l4", "Shuf_L4.mp3", 2_000L)
        val local5 = createDummyMp3Item("sh_off_l5", "Shuf_L5.mp3", 1_000L)
        val mixedQueue = listOf(local1, cloud2, cloud3, local4, local5)
        mixedQueue.forEach { db.backupDao().upsertItem(it) }

        onlineFlag.set(false)
        musicEngine.setShuffleEnabled(true)
        musicEngine.playTrack(local1, mixedQueue)
        waitUntilReady("sh_off_l1")

        val visitedIds = mutableListOf(musicEngine.musicState.value.activeItem!!.id)
        repeat(4) {
            assertTrue(musicEngine.skipToNext())
            withTimeout(5_000L) {
                while (true) {
                    shadowOf(Looper.getMainLooper()).idle()
                    val cur = musicEngine.musicState.value
                    val curId = cur.activeItem?.id
                    if (curId != null && curId != visitedIds.last() && cur.previewState?.mediaUri != null && !cur.isPreparing) {
                        visitedIds.add(curId)
                        break
                    }
                    delay(20L)
                }
            }
        }

        assertTrue(
            "Offline shuffle must only ever pick local/cached tracks",
            visitedIds.all { it in setOf("sh_off_l1", "sh_off_l4", "sh_off_l5") }
        )

        assertTrue(musicEngine.skipToPrevious())
        waitUntilReady(visitedIds[visitedIds.size - 2])
        assertEquals(visitedIds[visitedIds.size - 2], musicEngine.musicState.value.activeItem?.id)

        // Jika dalam mode acak hanya tersisa 1 lagu offline dan sisanya cloud-only, selesai lagu harus berhenti bersih tanpa loop
        val singleLocalQueue = listOf(local1, cloud2, cloud3)
        musicEngine.playTrack(local1, singleLocalQueue)
        waitUntilReady("sh_off_l1")
        musicEngine.onTrackPlaybackEnded()
        withTimeout(3_000L) {
            while (musicEngine.musicState.value.isPlaying) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(20L)
            }
        }
        assertEquals("sh_off_l1", musicEngine.musicState.value.activeItem?.id)
        assertFalse(musicEngine.musicState.value.isPlaying)
    }

    @Test
    fun `playing cloud-only track offline skips to available offline track or halts when none exists while online preserves target`() = runBlocking {
        val local1 = createDummyMp3Item("tap_l1", "Tap_L1.mp3", 3_000L)
        val cloud2 = createCloudOnlyMp3Item("tap_c2", "Tap_Cloud2.mp3", 2_000L)
        val cloud3 = createCloudOnlyMp3Item("tap_c3", "Tap_Cloud3.mp3", 1_000L)
        val queue = listOf(local1, cloud2, cloud3)
        queue.forEach { db.backupDao().upsertItem(it) }

        // Saat offline, mengetuk track terakhir yang hanya di cloud tetap melompat mulus ke tap_l1
        onlineFlag.set(false)
        musicEngine.playTrack(cloud3, queue)
        waitUntilReady("tap_l1")
        assertEquals("tap_l1", musicEngine.musicState.value.activeItem?.id)
        assertTrue(musicEngine.musicState.value.isPlaying)

        // Jika seluruh antrean hanya ada di cloud saat offline, berhenti rapi dengan pesan error offline
        musicEngine.stopPlayback()
        val onlyCloudQueue = listOf(cloud2, cloud3)
        musicEngine.playTrack(cloud2, onlyCloudQueue)
        withTimeout(5_000L) {
            while (true) {
                shadowOf(Looper.getMainLooper()).idle()
                val snap = musicEngine.musicState.value
                if (!snap.isPreparing && snap.errorMessage != null) break
                delay(20L)
            }
        }
        val errSnap = musicEngine.musicState.value
        assertFalse(errSnap.isPlaying)
        assertTrue(errSnap.errorMessage?.contains("offline", ignoreCase = true) == true)

        // Saat online, lagu cloud-only TIDAK di-skip ke tap_l1 melainkan mencoba memuat tap_c2 apa adanya
        musicEngine.stopPlayback()
        onlineFlag.set(true)
        musicEngine.playTrack(cloud2, queue)
        withTimeout(5_000L) {
            while (true) {
                shadowOf(Looper.getMainLooper()).idle()
                val snap = musicEngine.musicState.value
                if (!snap.isPreparing && snap.errorMessage != null) break
                delay(20L)
            }
        }
        assertEquals("tap_c2", musicEngine.musicState.value.activeItem?.id)
    }

    @Test
    fun `BackupExoPlayer audio factory prioritizes AOSP FLAC decoders and disables audio offload`() {
        val vendorInfo = androidx.media3.exoplayer.mediacodec.MediaCodecInfo.newInstance(
            "c2.qti.audio.decoder.flac",
            androidx.media3.common.MimeTypes.AUDIO_FLAC,
            androidx.media3.common.MimeTypes.AUDIO_FLAC,
            null,
            true,
            false,
            true,
            false,
            false
        )
        val googleInfo = androidx.media3.exoplayer.mediacodec.MediaCodecInfo.newInstance(
            "c2.android.flac.decoder",
            androidx.media3.common.MimeTypes.AUDIO_FLAC,
            androidx.media3.common.MimeTypes.AUDIO_FLAC,
            null,
            false,
            true,
            false,
            false,
            false
        )
        val sorted = com.example.media.sortPreferredFlacDecoders(listOf(vendorInfo, googleInfo))
        assertEquals(listOf("c2.android.flac.decoder", "c2.qti.audio.decoder.flac"), sorted.map { it.name })

        val audioPlayer = com.example.media.createBackupExoPlayer(context, itemId = "flac_test", isVideo = false)
        try {
            assertEquals(
                androidx.media3.common.TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED,
                audioPlayer.trackSelectionParameters.audioOffloadPreferences.audioOffloadMode
            )
        } finally {
            audioPlayer.release()
        }
    }

    @Test
    fun `online auto-advance via ExoPlayer STATE_ENDED listener keeps playWhenReady true for next local track`() = runBlocking {
        val local1 = createDummyMp3Item("onl_l1", "Online_Local_1.mp3", 3_000L)
        val local2 = createDummyMp3Item("onl_l2", "Online_Local_2.mp3", 2_000L)
        val local3 = createDummyMp3Item("onl_l3", "Online_Local_3.mp3", 1_000L)
        val queue = listOf(local1, local2, local3)
        queue.forEach { db.backupDao().upsertItem(it) }

        onlineFlag.set(true)
        musicEngine.playTrack(local1, queue)
        waitUntilReady("onl_l1")

        val player = musicEngine.getOrCreateExoPlayer()
        assertTrue(player.playWhenReady)

        // Simulasikan callback STATE_ENDED persis seperti yang dikirim ExoPlayer pada Main thread saat online,
        // lalu simulasikan onPlayWhenReadyChanged(false) yang tertunda apabila ListenerSet flush re-entrant terjadi.
        shadowOf(Looper.getMainLooper()).idle()
        musicEngine.playerListener.onPlaybackStateChanged(androidx.media3.common.Player.STATE_ENDED)
        // Panggil waitUntilReady untuk memastikan mainHandler.post & activePrepJob menyelesaikan lagu ke-2
        waitUntilReady("onl_l2")

        val snap2 = musicEngine.musicState.value
        assertEquals("onl_l2", snap2.activeItem?.id)
        assertTrue("Online auto-advance must keep musicState.isPlaying true", snap2.isPlaying)
        assertTrue("Online auto-advance must keep ExoPlayer.playWhenReady true", player.playWhenReady)

        // Lagu ke-2 selesai -> lanjut otomatis lagi ke lagu ke-3 dengan playWhenReady tetap true
        musicEngine.playerListener.onPlaybackStateChanged(androidx.media3.common.Player.STATE_ENDED)
        waitUntilReady("onl_l3")

        val snap3 = musicEngine.musicState.value
        assertEquals("onl_l3", snap3.activeItem?.id)
        assertTrue("Online auto-advance must keep musicState.isPlaying true on track 3", snap3.isPlaying)
        assertTrue("Online auto-advance must keep ExoPlayer.playWhenReady true on track 3", player.playWhenReady)
    }

    @Test
    fun `CoverColorExtractor prioritizes vibrant focal orange-red over dark teal border and stays neutral on B&W covers`() {
        // 1. Sampul mirip Multo: 65% latar belakang teal gelap + 35% objek oranye-merah menyala di tengah
        val multoLike = android.graphics.Bitmap.createBitmap(64, 64, android.graphics.Bitmap.Config.ARGB_8888)
        for (y in 0 until 64) {
            for (x in 0 until 64) {
                val isCenterGlow = x in 14..49 && y in 14..49
                multoLike.setPixel(
                    x,
                    y,
                    if (isCenterGlow) {
                        android.graphics.Color.rgb(255, 62, 24) // oranye-merah menyala (V=1.0)
                    } else {
                        android.graphics.Color.rgb(10, 38, 46) // teal sangat gelap
                    }
                )
            }
        }
        val multoPalette = CoverColorExtractor.extractFromBitmap(multoLike)
        val multoHsv = FloatArray(3)
        android.graphics.Color.colorToHSV(multoPalette.accentColorArgb, multoHsv)
        assertTrue(
            "Expected warm red/orange accent hue (<40 or >=330) instead of teal, got hue=${multoHsv[0]}",
            multoHsv[0] < 40f || multoHsv[0] >= 330f
        )
        multoLike.recycle()

        // 2. Sampul monokrom putih-hitam (seperti teks hitam di atas kertas putih dengan sedikit aliasing abu-abu)
        val monoCover = android.graphics.Bitmap.createBitmap(64, 64, android.graphics.Bitmap.Config.ARGB_8888)
        for (y in 0 until 64) {
            for (x in 0 until 64) {
                val isInk = (x in 16..48 && y in 24..40 && (x + y) % 3 == 0)
                monoCover.setPixel(
                    x,
                    y,
                    if (isInk) android.graphics.Color.rgb(20, 20, 22)
                    else android.graphics.Color.rgb(248, 248, 250)
                )
            }
        }
        val monoPalette = CoverColorExtractor.extractFromBitmap(monoCover)
        val monoHsv = FloatArray(3)
        android.graphics.Color.colorToHSV(monoPalette.accentColorArgb, monoHsv)
        assertTrue(monoPalette.isFromCover)
        assertTrue(
            "Expected neutral low-saturation monochrome accent instead of strong blue, got sat=${monoHsv[1]}",
            monoHsv[1] < 0.15f
        )
        monoCover.recycle()
    }

    @Test
    fun `CoverColorExtractor resolveForTheme adapts colored and monochrome covers cleanly for Light Theme`() {
        val redBmp = android.graphics.Bitmap.createBitmap(48, 48, android.graphics.Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.rgb(210, 28, 22))
        }
        val redPalette = CoverColorExtractor.extractFromBitmap(redBmp)
        redBmp.recycle()

        val darkUi = CoverColorExtractor.resolveForTheme(
            palette = redPalette,
            isDark = true,
            defaultAccentArgb = 0xFF38BDF8.toInt(),
            defaultPanelTopArgb = 0xFF1B1B2E.toInt(),
            defaultPanelBottomArgb = 0xFF151526.toInt(),
            defaultBackdropTopArgb = 0xFF120F21.toInt(),
            defaultBackdropBottomArgb = 0xFF0C1818.toInt()
        )
        val lightUi = CoverColorExtractor.resolveForTheme(
            palette = redPalette,
            isDark = false,
            defaultAccentArgb = 0xFF6A48A8.toInt(),
            defaultPanelTopArgb = 0xFFE7E4EB.toInt(),
            defaultPanelBottomArgb = 0xFFE4E1E8.toInt(),
            defaultBackdropTopArgb = 0xFFD5D1DC.toInt(),
            defaultBackdropBottomArgb = 0xFFCAD6D1.toInt()
        )

        val darkPanelHsv = FloatArray(3)
        val lightPanelHsv = FloatArray(3)
        val lightAccentHsv = FloatArray(3)
        android.graphics.Color.colorToHSV(darkUi.panelTopArgb, darkPanelHsv)
        android.graphics.Color.colorToHSV(lightUi.panelTopArgb, lightPanelHsv)
        android.graphics.Color.colorToHSV(lightUi.accentArgb, lightAccentHsv)

        assertTrue("Dark theme panel should remain dark, got V=${darkPanelHsv[2]}", darkPanelHsv[2] < 0.35f)
        assertTrue("Light theme panel should be bright frosted pastel, got V=${lightPanelHsv[2]}", lightPanelHsv[2] > 0.85f)
        assertTrue("Light theme accent should be darkened for contrast on pastel, got V=${lightAccentHsv[2]}", lightAccentHsv[2] < 0.72f)
        assertTrue("Light red cover accent should keep red hue, got H=${lightAccentHsv[0]}", lightAccentHsv[0] < 25f || lightAccentHsv[0] > 335f)

        // Monochrome in Light Theme -> crisp light neutral panel + dark neutral graphite accent
        val monoBmp = android.graphics.Bitmap.createBitmap(48, 48, android.graphics.Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.rgb(245, 245, 247))
        }
        val monoPalette = CoverColorExtractor.extractFromBitmap(monoBmp)
        monoBmp.recycle()

        val monoLightUi = CoverColorExtractor.resolveForTheme(
            palette = monoPalette,
            isDark = false,
            defaultAccentArgb = 0xFF6A48A8.toInt(),
            defaultPanelTopArgb = 0xFFE7E4EB.toInt(),
            defaultPanelBottomArgb = 0xFFE4E1E8.toInt(),
            defaultBackdropTopArgb = 0xFFD5D1DC.toInt(),
            defaultBackdropBottomArgb = 0xFFCAD6D1.toInt()
        )
        val monoLightPanelHsv = FloatArray(3)
        val monoLightAccentHsv = FloatArray(3)
        android.graphics.Color.colorToHSV(monoLightUi.panelTopArgb, monoLightPanelHsv)
        android.graphics.Color.colorToHSV(monoLightUi.accentArgb, monoLightAccentHsv)
        assertTrue(monoLightUi.isMonochrome)
        assertTrue("Mono light panel should be bright neutral, got V=${monoLightPanelHsv[2]}", monoLightPanelHsv[2] > 0.90f)
        assertTrue("Mono light accent should be dark legible charcoal, got V=${monoLightAccentHsv[2]}", monoLightAccentHsv[2] < 0.35f)
    }

    @Test
    @Config(qualifiers = "w411dp-h915dp")
    fun `InAppMediaPreviewDialog renders Light Theme cleanly for music with lyrics toggle and download button`() {
        val item = createDummyMp3Item(
            id = "light_m1",
            name = "Merry Christmas, Please Don't Call - Bleachers.flac",
            createdAt = 1_000L
        ).copy(
            sizeBytes = 40_830_000L,
            backedUpAt = 1_000L
        )
        val redBmp = android.graphics.Bitmap.createBitmap(32, 32, android.graphics.Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.rgb(200, 24, 24))
        }
        val palette = CoverColorExtractor.extractFromBitmap(redBmp)
        redBmp.recycle()

        val previewState = com.example.ui.InAppMediaPreviewState(
            item = item,
            mediaUri = null,
            isVideo = false,
            isAudio = true,
            isLoading = false,
            isBuffering = false,
            isCompleted = true,
            bufferedFraction = 1f,
            audioTitle = "Merry Christmas, Please Don't Call",
            audioArtist = "Bleachers",
            audioAlbum = "Merry Christmas, Please Don't Call",
            audioLyrics = "[00:05.00] To the tempo of your uptight\n[00:10.00] Is the flicker of a street light",
            audioDurationMs = 202_000L,
            coverPalette = palette
        )

        composeTestRule.setContent {
            com.example.ui.theme.TelegramAutoBackupTheme(themeMode = "LIGHT") {
                com.example.ui.screens.InAppMediaPreviewDialog(
                    state = previewState,
                    isCloudOnly = false,
                    musicCoverPalette = palette,
                    musicHasNextTrack = true,
                    musicQueuePositionLabel = "1/10",
                    onMusicNextTrack = {},
                    onMusicTogglePlayPause = {},
                    onDownloadToDevice = {},
                    onOpenWithExternalApp = {},
                    onOpenDetails = {},
                    onDismiss = {}
                )
            }
        }

        composeTestRule.onNodeWithTag("in_app_media_preview_dialog").assertIsDisplayed()
        composeTestRule.onNodeWithTag("btn_toggle_music_lyrics").assertIsDisplayed()
        composeTestRule.onNodeWithTag("btn_preview_download").assertIsDisplayed()
            .assertTextContains("Unduh Asli", substring = false)
        composeTestRule.onNodeWithTag("music_lyrics_panel").assertIsDisplayed()

        // Klik tombol Lirik -> menyembunyikan lirik, tombol tetap tampil simetris
        composeTestRule.onNodeWithTag("btn_toggle_music_lyrics").performClick()
        composeTestRule.onNodeWithTag("btn_toggle_music_lyrics").assertIsDisplayed()
    }

    @Test
    fun `BackupExoPlayer sorts c2 android then OMX google ahead of vendor decoders for M4A AAC and MP3`() {
        fun makeCodec(name: String, mime: String) =
            androidx.media3.exoplayer.mediacodec.MediaCodecInfo.newInstance(
                name,
                mime,
                mime,
                null,
                !name.startsWith("c2.android.") && !name.startsWith("OMX.google."),
                name.startsWith("c2.android.") || name.startsWith("OMX.google."),
                false,
                false,
                false
            )

        val aacInput = listOf(
            makeCodec("c2.mtk.aac.decoder", androidx.media3.common.MimeTypes.AUDIO_AAC),
            makeCodec("OMX.google.aac.decoder", androidx.media3.common.MimeTypes.AUDIO_AAC),
            makeCodec("c2.qti.audio.decoder.aac", androidx.media3.common.MimeTypes.AUDIO_AAC),
            makeCodec("c2.android.aac.decoder", androidx.media3.common.MimeTypes.AUDIO_AAC)
        )
        assertEquals(
            listOf(
                "c2.android.aac.decoder",
                "OMX.google.aac.decoder",
                "c2.mtk.aac.decoder",
                "c2.qti.audio.decoder.aac"
            ),
            com.example.media.sortPreferredAudioDecoders(aacInput).map { it.name }
        )

        val mp3Input = listOf(
            makeCodec("c2.unisoc.mp3.decoder", androidx.media3.common.MimeTypes.AUDIO_MPEG),
            makeCodec("c2.android.mp3.decoder", androidx.media3.common.MimeTypes.AUDIO_MPEG)
        )
        assertEquals(
            listOf("c2.android.mp3.decoder", "c2.unisoc.mp3.decoder"),
            com.example.media.sortPreferredAudioDecoders(mp3Input).map { it.name }
        )
    }

    @Test
    fun `BackupExoPlayer places FfmpegAudioRenderer before MediaCodecAudioRenderer while keeping video MediaCodec hardware renderer`() {
        val factoryWithFfmpeg = com.example.media.createBackupRenderersFactory(
            context = context,
            isRobolectric = false,
            ffmpegAvailableOverride = true
        )
        val handler = android.os.Handler(Looper.getMainLooper())
        val renderers = factoryWithFfmpeg.createRenderers(
            handler,
            object : androidx.media3.exoplayer.video.VideoRendererEventListener {},
            object : androidx.media3.exoplayer.audio.AudioRendererEventListener {},
            androidx.media3.exoplayer.text.TextOutput {},
            androidx.media3.exoplayer.metadata.MetadataOutput {}
        )
        val audioRenderers = renderers.filter { it.trackType == androidx.media3.common.C.TRACK_TYPE_AUDIO }
        val videoRenderers = renderers.filter { it.trackType == androidx.media3.common.C.TRACK_TYPE_VIDEO }

        assertTrue("Expected FfmpegAudioRenderer + fallback MediaCodecAudioRenderer", audioRenderers.size >= 2)
        assertEquals("FfmpegAudioRenderer", audioRenderers.first().name)
        assertTrue(
            "Fallback MediaCodecAudioRenderer should follow FfmpegAudioRenderer",
            audioRenderers.drop(1).any { it is androidx.media3.exoplayer.audio.MediaCodecAudioRenderer }
        )
        assertTrue(
            "Video must keep MediaCodecVideoRenderer without FFmpeg video decoding",
            videoRenderers.all { it is androidx.media3.exoplayer.video.MediaCodecVideoRenderer }
        )
        assertFalse(com.example.media.isFfmpegAudioDecoderAvailableForRuntime(isRobolectric = true))
    }
}

