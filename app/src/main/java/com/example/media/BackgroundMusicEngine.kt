package com.example.media

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.example.backup.BackupAndRestoreOrchestrator
import com.example.backup.ProgressiveTelegramDataSource
import com.example.data.db.BackupItemEntity
import com.example.ui.InAppMediaPreviewState
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class BackgroundMusicState(
    val activeItem: BackupItemEntity? = null,
    val previewState: InAppMediaPreviewState? = null,
    val queue: List<BackupItemEntity> = emptyList(),
    val currentIndex: Int = -1,
    val autoAdvanceEnabled: Boolean = true,
    val shuffleEnabled: Boolean = false,
    val isPlaying: Boolean = false,
    val isPreparing: Boolean = false,
    val isBuffering: Boolean = false,
    val hasPrevious: Boolean = false,
    val hasNext: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val bufferedFraction: Float = 0f,
    val coverPalette: CoverThemePalette = CoverColorExtractor.DefaultPalette,
    val errorMessage: String? = null
) {
    val hasActiveSession: Boolean get() = activeItem != null
    val queuePositionLabel: String?
        get() = if (queue.isNotEmpty() && currentIndex in queue.indices) {
            "${currentIndex + 1} / ${queue.size}"
        } else null
}

/**
 * Mesin pemutar musik persisten milik ServiceLocator + MediaSessionService.
 * Bertahan saat dialog pratinjau ditutup, aplikasi ditutup/diswipe, dan saat layar dimatikan,
 * mendukung mode acak (shuffle), auto-advance antrean, sinkronisasi durasi FLAC/progresif,
 * serta ekstraksi palet warna dinamis dari sampul album.
 */
@OptIn(UnstableApi::class)
class BackgroundMusicEngine(
    context: Context,
    private val orchestratorProvider: () -> BackupAndRestoreOrchestrator,
    private val engineScope: CoroutineScope,
    private val onCacheMutated: () -> Unit = {},
    private val randomProvider: Random = Random.Default,
    private val isOnlineProvider: () -> Boolean = {
        com.example.ServiceLocator.getInstance(context.applicationContext)
            .networkPolicyManager.getActiveNetworkSnapshot().isConnected
    }
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _musicState = MutableStateFlow(BackgroundMusicState())
    val musicState: StateFlow<BackgroundMusicState> = _musicState.asStateFlow()

    private val _previewStateFlow = MutableStateFlow<InAppMediaPreviewState?>(null)
    val previewStateFlow: StateFlow<InAppMediaPreviewState?> = _previewStateFlow.asStateFlow()

    @Volatile
    private var sharedExoPlayer: ExoPlayer? = null

    @Volatile
    private var sessionPlayerWrapper: MusicSessionForwardingPlayer? = null

    @Volatile
    private var currentStreamItemId: String = ""

    @Volatile
    private var activePrepJob: Job? = null

    @Volatile
    private var activeStreamObserverJob: Job? = null

    @Volatile
    private var activeQueueScanJob: Job? = null

    @Volatile
    private var positionTickerJob: Job? = null

    private val playGeneration = AtomicLong(0L)
    private val navScanToken = AtomicLong(0L)

    @Volatile
    private var boundMediaGeneration: Long = -1L

    @Volatile
    private var boundMediaUri: Uri? = null

    @Volatile
    private var lastHandledEndedGeneration: Long = -1L

    @Volatile
    private var currentGenDesiredPlayWhenReady: Boolean = false

    @Volatile
    private var suppressPlayWhenReadyCallback: Boolean = false

    private val queueLock = Any()
    private val shuffleBackStack = mutableListOf<String>()
    private val shuffleVisitedIds = mutableSetOf<String>()

    @Volatile
    internal var onRequestStopService: (() -> Unit)? = null

    @Volatile
    internal var onMusicStateChangedListener: ((BackgroundMusicState) -> Unit)? = null

    internal val serviceLaunchRequests = AtomicInteger(0)

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun isRobolectric(): Boolean =
        Build.FINGERPRINT.equals("robolectric", ignoreCase = true)

    private fun isOnlineSafe(): Boolean =
        runCatching { isOnlineProvider() }.getOrDefault(true)

    private fun isPlayerActivelyRunning(player: ExoPlayer): Boolean {
        if (player.playerError != null) return false
        if (!player.playWhenReady) return false
        if (player.isPlaying) return true
        return (player.playbackState == Player.STATE_BUFFERING || player.playbackState == Player.STATE_READY) &&
            player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE
    }

    fun getExistingExoPlayer(): ExoPlayer? = sharedExoPlayer

    fun getOrCreateExoPlayer(): ExoPlayer {
        sharedExoPlayer?.let { return it }
        val created = createBackupExoPlayer(
            context = appContext,
            itemIdProvider = { currentStreamItemId },
            isVideo = false
        ).apply {
            addListener(playerListener)
        }
        sharedExoPlayer = created
        return created
    }

    fun getOrCreateSessionPlayer(): Player {
        sessionPlayerWrapper?.let { return it }
        val created = MusicSessionForwardingPlayer(getOrCreateExoPlayer())
        sessionPlayerWrapper = created
        return created
    }

    fun currentItemId(): String? = _musicState.value.activeItem?.id

    fun hasNextTrack(): Boolean {
        val snap = _musicState.value
        if (snap.queue.isEmpty() || snap.currentIndex !in snap.queue.indices) return false
        return if (snap.shuffleEnabled) {
            snap.queue.size > 1
        } else {
            snap.currentIndex < snap.queue.lastIndex
        }
    }

    fun hasPreviousTrack(): Boolean {
        val snap = _musicState.value
        if (snap.queue.isEmpty() || snap.currentIndex !in snap.queue.indices) return false
        return if (snap.shuffleEnabled) {
            synchronized(queueLock) { shuffleBackStack.isNotEmpty() } || snap.currentIndex > 0
        } else {
            snap.currentIndex > 0
        }
    }

    private fun computeNavFlags(
        queue: List<BackupItemEntity>,
        currentIndex: Int,
        shuffleEnabled: Boolean
    ): Pair<Boolean, Boolean> {
        if (queue.isEmpty() || currentIndex !in queue.indices) return false to false
        val hasPrev = if (shuffleEnabled) {
            synchronized(queueLock) { shuffleBackStack.isNotEmpty() } || currentIndex > 0
        } else {
            currentIndex > 0
        }
        val hasNext = if (shuffleEnabled) {
            queue.size > 1
        } else {
            currentIndex < queue.lastIndex
        }
        return hasPrev to hasNext
    }

    fun shouldKeepServiceAliveOnTaskRemoved(): Boolean {
        val snap = _musicState.value
        if (snap.activeItem == null) return false
        val player = sharedExoPlayer
        val playerActive = player != null && (
            isPlayerActivelyRunning(player) ||
                (player.playWhenReady && player.playbackState != Player.STATE_ENDED && player.playbackState != Player.STATE_IDLE)
            )
        return playerActive || snap.isPlaying || snap.isPreparing
    }

    fun isSessionPreparingOrActive(): Boolean {
        val snap = _musicState.value
        return snap.activeItem != null && (snap.isPlaying || snap.isPreparing || snap.isBuffering)
    }

    fun toggleAutoAdvance() {
        updateMusicStateAndNotify { it.copy(autoAdvanceEnabled = !it.autoAdvanceEnabled) }
    }

    fun setAutoAdvanceEnabled(enabled: Boolean) {
        updateMusicStateAndNotify { it.copy(autoAdvanceEnabled = enabled) }
    }

    fun toggleShuffle() {
        setShuffleEnabled(!_musicState.value.shuffleEnabled)
    }

    fun setShuffleEnabled(enabled: Boolean) {
        synchronized(queueLock) {
            shuffleBackStack.clear()
            shuffleVisitedIds.clear()
            _musicState.value.activeItem?.id?.let { shuffleVisitedIds.add(it) }
        }
        updateMusicStateAndNotify { st ->
            val (hasPrev, hasNext) = computeNavFlags(st.queue, st.currentIndex, enabled)
            st.copy(
                shuffleEnabled = enabled,
                hasPrevious = hasPrev,
                hasNext = hasNext
            )
        }
    }

    /**
     * Memulai pemutaran lagu beserta daftar putar (playlist) musik di Koleksi.
     * Jika lagu yang sama sudah aktif tanpa error, mempertahankan posisi saat ini kecuali sudah selesai.
     */
    fun playTrack(
        item: BackupItemEntity,
        queue: List<BackupItemEntity> = listOf(item)
    ) {
        val normalizedQueue = normalizeAudioQueue(item = item, queue = queue)
        val targetIndex = normalizedQueue.indexOfFirst { it.id == item.id }.coerceAtLeast(0)
        val currentSnap = _musicState.value

        if (currentSnap.activeItem?.id == item.id &&
            currentSnap.errorMessage == null &&
            currentSnap.previewState?.mediaUri != null
        ) {
            synchronized(queueLock) {
                shuffleVisitedIds.add(item.id)
            }
            updateMusicStateAndNotify { st ->
                val (hasPrev, hasNext) = computeNavFlags(normalizedQueue, targetIndex, st.shuffleEnabled)
                st.copy(
                    queue = normalizedQueue,
                    currentIndex = targetIndex,
                    hasPrevious = hasPrev,
                    hasNext = hasNext,
                    isPlaying = true
                )
            }
            runOnMain {
                val player = getOrCreateExoPlayer()
                if (player.playbackState == Player.STATE_ENDED) {
                    player.seekTo(0L)
                    lastHandledEndedGeneration = -1L
                }
                if (!player.isPlaying) {
                    player.playWhenReady = true
                    player.play()
                }
                syncStateFromExoPlayer(player)
            }
            ensurePlaybackServiceStarted()
            ensurePositionTickerRunning()
            return
        }

        synchronized(queueLock) {
            shuffleBackStack.clear()
            shuffleVisitedIds.clear()
            shuffleVisitedIds.add(item.id)
        }
        playTrackAtIndex(
            queue = normalizedQueue,
            targetIndex = targetIndex,
            autoPlay = true
        )
    }

    /**
     * Memperbarui antrean playlist (misal saat filter/urutan Koleksi berubah atau item dihapus)
     * tanpa mengganggu lagu yang sedang diputar.
     */
    fun syncQueueIfActive(updatedQueue: List<BackupItemEntity>) {
        val currentSnap = _musicState.value
        val active = currentSnap.activeItem ?: return
        if (updatedQueue.isEmpty()) return
        val newIdx = updatedQueue.indexOfFirst { it.id == active.id }
        if (newIdx >= 0) {
            updateMusicStateAndNotify { st ->
                val (hasPrev, hasNext) = computeNavFlags(updatedQueue, newIdx, st.shuffleEnabled)
                st.copy(
                    queue = updatedQueue,
                    currentIndex = newIdx,
                    hasPrevious = hasPrev,
                    hasNext = hasNext
                )
            }
        }
    }

    fun handleItemDeleted(deletedItemId: String) {
        val snap = _musicState.value
        if (snap.queue.none { it.id == deletedItemId } && snap.activeItem?.id != deletedItemId) return
        synchronized(queueLock) {
            shuffleBackStack.removeAll { it == deletedItemId }
            shuffleVisitedIds.remove(deletedItemId)
        }
        val remaining = snap.queue.filterNot { it.id == deletedItemId }
        if (snap.activeItem?.id == deletedItemId) {
            if (remaining.isNotEmpty()) {
                val nextIndex = snap.currentIndex.coerceIn(0, remaining.lastIndex)
                playTrackAtIndex(remaining, nextIndex, autoPlay = snap.isPlaying || snap.isPreparing)
            } else {
                stopPlayback()
            }
        } else {
            syncQueueIfActive(remaining)
        }
    }

    fun skipToNext(): Boolean {
        val snap = _musicState.value
        if (snap.queue.isEmpty() || snap.currentIndex !in snap.queue.indices) return false
        if (!snap.shuffleEnabled && snap.currentIndex >= snap.queue.lastIndex) return false
        if (snap.shuffleEnabled && snap.queue.size <= 1) return false

        if (isOnlineSafe()) {
            activeQueueScanJob?.cancel()
            navScanToken.incrementAndGet()
            val nextIndex = pickNextTrackIndexLocked(snap, recordHistory = true) ?: return false
            playTrackAtIndex(snap.queue, nextIndex, autoPlay = true)
            return true
        }

        val expectedGen = playGeneration.get()
        val scanId = navScanToken.incrementAndGet()
        activeQueueScanJob?.cancel()
        activeQueueScanJob = engineScope.launch(Dispatchers.IO) {
            val orchestrator = orchestratorProvider()
            val nextIndex = findNextOfflinePlayableIndexOnIo(
                queue = snap.queue,
                fromIndex = snap.currentIndex,
                activeId = snap.activeItem?.id,
                shuffleEnabled = snap.shuffleEnabled,
                orchestrator = orchestrator,
                wrapAroundIfStartingFromCloud = false,
                recordHistory = true
            )
            if (playGeneration.get() != expectedGen || navScanToken.get() != scanId) return@launch
            if (nextIndex != null && nextIndex in snap.queue.indices) {
                playTrackAtIndex(
                    queue = snap.queue,
                    targetIndex = nextIndex,
                    autoPlay = true,
                    cancelQueueScan = false
                )
            }
        }
        return true
    }

    fun skipToPrevious(): Boolean {
        val snap = _musicState.value
        if (snap.queue.isEmpty() || snap.currentIndex !in snap.queue.indices) return false
        if (!snap.shuffleEnabled && snap.currentIndex <= 0) return false
        if (snap.shuffleEnabled) {
            val hasBack = synchronized(queueLock) { shuffleBackStack.isNotEmpty() }
            if (!hasBack && snap.currentIndex <= 0) return false
        }

        if (isOnlineSafe()) {
            activeQueueScanJob?.cancel()
            navScanToken.incrementAndGet()
            val prevIndex = pickPreviousTrackIndexLocked(snap) ?: return false
            playTrackAtIndex(snap.queue, prevIndex, autoPlay = true)
            return true
        }

        val expectedGen = playGeneration.get()
        val scanId = navScanToken.incrementAndGet()
        activeQueueScanJob?.cancel()
        activeQueueScanJob = engineScope.launch(Dispatchers.IO) {
            val orchestrator = orchestratorProvider()
            val prevIndex = findPreviousOfflinePlayableIndexOnIo(
                snap = snap,
                orchestrator = orchestrator
            )
            if (playGeneration.get() != expectedGen || navScanToken.get() != scanId) return@launch
            if (prevIndex != null && prevIndex in snap.queue.indices) {
                playTrackAtIndex(
                    queue = snap.queue,
                    targetIndex = prevIndex,
                    autoPlay = true,
                    cancelQueueScan = false
                )
            }
        }
        return true
    }

    private fun pickPreviousTrackIndexLocked(snap: BackgroundMusicState): Int? {
        return if (snap.shuffleEnabled) {
            synchronized(queueLock) {
                var resolved: Int? = null
                while (shuffleBackStack.isNotEmpty() && resolved == null) {
                    val prevId = shuffleBackStack.removeAt(shuffleBackStack.lastIndex)
                    val found = snap.queue.indexOfFirst { it.id == prevId }
                    if (found >= 0 && found != snap.currentIndex) {
                        resolved = found
                    }
                }
                resolved ?: if (snap.currentIndex > 0) snap.currentIndex - 1 else null
            }
        } else {
            val idx = snap.currentIndex - 1
            if (idx in snap.queue.indices) idx else null
        }
    }

    private fun findPreviousOfflinePlayableIndexOnIo(
        snap: BackgroundMusicState,
        orchestrator: BackupAndRestoreOrchestrator
    ): Int? {
        if (snap.queue.isEmpty() || snap.currentIndex !in snap.queue.indices) return null
        fun isOfflineReady(idx: Int): Boolean =
            runCatching { orchestrator.isLocalSourceOrPreviewAvailable(snap.queue[idx]) }.getOrDefault(false)

        if (snap.shuffleEnabled) {
            while (true) {
                val candidateId = synchronized(queueLock) {
                    if (shuffleBackStack.isEmpty()) null
                    else shuffleBackStack.removeAt(shuffleBackStack.lastIndex)
                } ?: break
                val found = snap.queue.indexOfFirst { it.id == candidateId }
                if (found in snap.queue.indices && found != snap.currentIndex && isOfflineReady(found)) {
                    return found
                }
            }
        }

        for (idx in (snap.currentIndex - 1) downTo 0) {
            if (isOfflineReady(idx)) {
                return idx
            }
        }
        return null
    }

    private fun findNextOfflinePlayableIndexOnIo(
        queue: List<BackupItemEntity>,
        fromIndex: Int,
        activeId: String?,
        shuffleEnabled: Boolean,
        orchestrator: BackupAndRestoreOrchestrator,
        wrapAroundIfStartingFromCloud: Boolean,
        recordHistory: Boolean
    ): Int? {
        if (queue.isEmpty() || fromIndex !in queue.indices) return null
        val availabilityCache = HashMap<Int, Boolean>()
        fun isOfflineReady(idx: Int): Boolean {
            return availabilityCache.getOrPut(idx) {
                runCatching { orchestrator.isLocalSourceOrPreviewAvailable(queue[idx]) }.getOrDefault(false)
            }
        }

        if (!shuffleEnabled) {
            for (idx in (fromIndex + 1)..queue.lastIndex) {
                if (isOfflineReady(idx)) {
                    if (recordHistory && activeId != null) {
                        synchronized(queueLock) {
                            pushShuffleBackStackLocked(activeId)
                        }
                    }
                    return idx
                }
            }
            if (wrapAroundIfStartingFromCloud) {
                for (idx in 0 until fromIndex) {
                    if (isOfflineReady(idx)) {
                        if (recordHistory && activeId != null) {
                            synchronized(queueLock) {
                                pushShuffleBackStackLocked(activeId)
                            }
                        }
                        return idx
                    }
                }
            }
            return null
        }

        if (queue.size <= 1) return null
        val skippedCloudIds = HashSet<String>()
        val maxAttempts = (queue.size * 2).coerceAtLeast(2)
        for (attempt in 0 until maxAttempts) {
            val candidateIdx = synchronized(queueLock) {
                if (activeId != null) {
                    shuffleVisitedIds.add(activeId)
                }
                var pool = queue.indices.filter { idx ->
                    val id = queue[idx].id
                    id != activeId && id !in shuffleVisitedIds && id !in skippedCloudIds
                }
                if (pool.isEmpty()) {
                    shuffleVisitedIds.clear()
                    if (activeId != null) {
                        shuffleVisitedIds.add(activeId)
                    }
                    pool = queue.indices.filter { idx ->
                        val id = queue[idx].id
                        id != activeId && id !in skippedCloudIds
                    }
                }
                if (pool.isEmpty()) null else pool[randomProvider.nextInt(pool.size)]
            } ?: return null

            val candidateId = queue[candidateIdx].id
            if (isOfflineReady(candidateIdx)) {
                synchronized(queueLock) {
                    if (activeId != null) {
                        shuffleVisitedIds.add(activeId)
                        if (recordHistory) {
                            pushShuffleBackStackLocked(activeId)
                        }
                    }
                    shuffleVisitedIds.add(candidateId)
                }
                return candidateIdx
            } else {
                skippedCloudIds.add(candidateId)
                synchronized(queueLock) {
                    shuffleVisitedIds.add(candidateId)
                }
            }
        }
        return null
    }

    private fun pickNextTrackIndexLocked(
        snap: BackgroundMusicState,
        recordHistory: Boolean
    ): Int? {
        if (snap.queue.isEmpty() || snap.currentIndex !in snap.queue.indices) return null
        if (!snap.shuffleEnabled) {
            val sequential = snap.currentIndex + 1
            return if (sequential in snap.queue.indices) {
                if (recordHistory) {
                    synchronized(queueLock) {
                        snap.activeItem?.id?.let { pushShuffleBackStackLocked(it) }
                    }
                }
                sequential
            } else null
        }

        if (snap.queue.size <= 1) return null
        return synchronized(queueLock) {
            val activeId = snap.activeItem?.id
            if (activeId != null) {
                shuffleVisitedIds.add(activeId)
            }
            var candidates = snap.queue.indices.filter { idx ->
                val candidateId = snap.queue[idx].id
                candidateId != activeId && candidateId !in shuffleVisitedIds
            }
            if (candidates.isEmpty()) {
                shuffleVisitedIds.clear()
                if (activeId != null) {
                    shuffleVisitedIds.add(activeId)
                }
                candidates = snap.queue.indices.filter { idx -> snap.queue[idx].id != activeId }
            }
            if (candidates.isEmpty()) return@synchronized null
            val chosen = candidates[randomProvider.nextInt(candidates.size)]
            val chosenId = snap.queue[chosen].id
            shuffleVisitedIds.add(chosenId)
            if (recordHistory && activeId != null) {
                pushShuffleBackStackLocked(activeId)
            }
            chosen
        }
    }

    private fun pushShuffleBackStackLocked(itemId: String) {
        if (shuffleBackStack.lastOrNull() != itemId) {
            shuffleBackStack.add(itemId)
            if (shuffleBackStack.size > 100) {
                shuffleBackStack.removeAt(0)
            }
        }
    }

    fun togglePlayPause() {
        val snap = _musicState.value
        if (snap.activeItem == null) return
        if (snap.errorMessage != null) {
            val idx = snap.currentIndex.coerceIn(0, (snap.queue.size - 1).coerceAtLeast(0))
            if (idx in snap.queue.indices) {
                playTrackAtIndex(snap.queue, idx, autoPlay = true)
            }
            return
        }
        runOnMain {
            val player = getOrCreateExoPlayer()
            if (isPlayerActivelyRunning(player) || currentGenDesiredPlayWhenReady) {
                currentGenDesiredPlayWhenReady = false
                player.playWhenReady = false
                player.pause()
                updateMusicStateAndNotify { st -> st.copy(isPlaying = false) }
            } else {
                currentGenDesiredPlayWhenReady = true
                ensurePlaybackServiceStarted()
                if (player.playbackState == Player.STATE_ENDED ||
                    (player.duration > 0L && player.currentPosition >= player.duration - 300L)
                ) {
                    lastHandledEndedGeneration = -1L
                    player.seekTo(0L)
                }
                player.playWhenReady = true
                player.play()
                updateMusicStateAndNotify { st -> st.copy(isPlaying = true) }
                ensurePositionTickerRunning()
            }
        }
    }

    fun pauseIfPlaying() {
        if (_musicState.value.activeItem == null) return
        currentGenDesiredPlayWhenReady = false
        runOnMain {
            sharedExoPlayer?.let { player ->
                player.playWhenReady = false
                if (player.isPlaying) {
                    player.pause()
                }
            }
        }
        updateMusicStateAndNotify { it.copy(isPlaying = false) }
    }

    fun requestSeekFraction(targetFraction: Float) {
        val currentPreview = _previewStateFlow.value ?: return
        if (currentPreview.isCompleted) return
        val clamped = targetFraction.coerceIn(0f, 1f)
        val orchestrator = orchestratorProvider()
        val alreadyBuffered = orchestrator.isSeekTargetBufferedOnDisk(currentPreview.item.id, clamped)
        orchestrator.requestPreviewSeekTarget(currentPreview.item.id, clamped)
        val updated = currentPreview.copy(isBuffering = !alreadyBuffered)
        _previewStateFlow.value = updated
        updateMusicStateAndNotify {
            it.copy(
                previewState = updated,
                isBuffering = updated.isBuffering
            )
        }
    }

    fun stopPlayback() {
        val previousItemId = _musicState.value.activeItem?.id
        playGeneration.incrementAndGet()
        boundMediaGeneration = -1L
        boundMediaUri = null
        lastHandledEndedGeneration = -1L
        currentGenDesiredPlayWhenReady = false
        currentStreamItemId = ""

        synchronized(queueLock) {
            shuffleBackStack.clear()
            shuffleVisitedIds.clear()
        }

        activeQueueScanJob?.cancel()
        activeQueueScanJob = null
        navScanToken.incrementAndGet()
        activePrepJob?.cancel()
        activePrepJob = null
        activeStreamObserverJob?.cancel()
        activeStreamObserverJob = null
        positionTickerJob?.cancel()
        positionTickerJob = null

        val orchestrator = runCatching { orchestratorProvider() }.getOrNull()
        if (previousItemId != null && orchestrator != null) {
            runCatching {
                orchestrator.cancelPreviewPreparation(previousItemId)
                orchestrator.clearActiveTransfer(previousItemId)
            }
        }

        _previewStateFlow.value = null
        val prevAutoAdvance = _musicState.value.autoAdvanceEnabled
        val prevShuffle = _musicState.value.shuffleEnabled
        val resetState = BackgroundMusicState(
            autoAdvanceEnabled = prevAutoAdvance,
            shuffleEnabled = prevShuffle
        )
        _musicState.value = resetState
        onMusicStateChangedListener?.invoke(resetState)

        runOnMain {
            sharedExoPlayer?.let { player ->
                runCatching {
                    player.playWhenReady = false
                    player.stop()
                    player.clearMediaItems()
                }
            }
        }

        onRequestStopService?.invoke()
        if (!isRobolectric()) {
            runCatching {
                appContext.stopService(Intent(appContext, MusicPlaybackService::class.java))
            }
        }
    }

    /**
     * Dipanggil saat lagu saat ini selesai diputar (STATE_ENDED).
     * Otomatis memutar lagu berikutnya (berurutan atau acak) jika auto-advance aktif,
     * serta melewati lagu "Hanya di Cloud" saat perangkat offline.
     */
    internal fun onTrackPlaybackEnded(expectedGeneration: Long = playGeneration.get()) {
        val currentGen = playGeneration.get()
        if (expectedGeneration != currentGen) return
        if (boundMediaGeneration != currentGen && !isRobolectric()) return
        if (lastHandledEndedGeneration == currentGen) return
        lastHandledEndedGeneration = currentGen

        val snap = _musicState.value
        if (!snap.autoAdvanceEnabled || (!snap.shuffleEnabled && snap.currentIndex >= snap.queue.lastIndex)) {
            markPlaybackEndedCleanly()
            return
        }

        if (isOnlineSafe()) {
            val nextIndex = pickNextTrackIndexLocked(snap, recordHistory = true)
            if (nextIndex != null && nextIndex in snap.queue.indices) {
                playTrackAtIndex(
                    queue = snap.queue,
                    targetIndex = nextIndex,
                    autoPlay = true
                )
            } else {
                markPlaybackEndedCleanly()
            }
            return
        }

        val scanId = navScanToken.incrementAndGet()
        activeQueueScanJob?.cancel()
        activeQueueScanJob = engineScope.launch(Dispatchers.IO) {
            val orchestrator = orchestratorProvider()
            val nextIndex = findNextOfflinePlayableIndexOnIo(
                queue = snap.queue,
                fromIndex = snap.currentIndex,
                activeId = snap.activeItem?.id,
                shuffleEnabled = snap.shuffleEnabled,
                orchestrator = orchestrator,
                wrapAroundIfStartingFromCloud = false,
                recordHistory = true
            )
            if (playGeneration.get() != currentGen || navScanToken.get() != scanId) return@launch
            if (nextIndex != null && nextIndex in snap.queue.indices) {
                playTrackAtIndex(
                    queue = snap.queue,
                    targetIndex = nextIndex,
                    autoPlay = true,
                    cancelQueueScan = false
                )
            } else {
                markPlaybackEndedCleanly()
            }
        }
    }

    private fun markPlaybackEndedCleanly() {
        updateMusicStateAndNotify {
            it.copy(
                isPlaying = false,
                isPreparing = false,
                positionMs = if (it.durationMs > 0L) it.durationMs else it.positionMs
            )
        }
    }

    private fun playTrackAtIndex(
        queue: List<BackupItemEntity>,
        targetIndex: Int,
        autoPlay: Boolean,
        cancelQueueScan: Boolean = true
    ) {
        if (targetIndex !in queue.indices) return
        val item = queue[targetIndex]
        val previousItemId = _musicState.value.activeItem?.id
        val gen = playGeneration.incrementAndGet()
        navScanToken.incrementAndGet()
        if (cancelQueueScan) {
            activeQueueScanJob?.cancel()
            activeQueueScanJob = null
        }
        boundMediaGeneration = -1L
        boundMediaUri = null
        lastHandledEndedGeneration = -1L
        currentGenDesiredPlayWhenReady = autoPlay
        currentStreamItemId = item.id

        synchronized(queueLock) {
            shuffleVisitedIds.add(item.id)
        }

        activePrepJob?.cancel()
        activeStreamObserverJob?.cancel()

        val orchestrator = orchestratorProvider()
        if (previousItemId != null && previousItemId != item.id) {
            runCatching { orchestrator.cancelPreviewPreparation(previousItemId) }
        }
        runCatching { orchestrator.clearPreviewSeekTarget(item.id) }

        runOnMain {
            if (playGeneration.get() != gen) return@runOnMain
            val player = getOrCreateExoPlayer()
            suppressPlayWhenReadyCallback = true
            try {
                if (!autoPlay) {
                    player.playWhenReady = false
                }
                player.stop()
                player.clearMediaItems()
            } finally {
                suppressPlayWhenReadyCallback = false
            }
        }

        val cleanTitle = item.displayName.substringBeforeLast('.').ifBlank { item.displayName }
        val initialPreview = InAppMediaPreviewState(
            item = item,
            mediaUri = null,
            isVideo = false,
            isAudio = true,
            audioTitle = cleanTitle,
            audioDurationMs = null,
            coverFile = null,
            coverPalette = CoverColorExtractor.DefaultPalette,
            mimeType = item.mimeType,
            isLoading = false,
            isBuffering = true,
            bufferedFraction = 0f,
            bufferedDurationSeconds = 0,
            requiredBufferSeconds = 5,
            isStreamedFromTelegram = true,
            errorMessage = null,
            loadedSnapshotFraction = 0f,
            snapshotVersion = 0,
            isCompleted = false
        )
        _previewStateFlow.value = initialPreview
        updateMusicStateAndNotify { st ->
            val (hasPrev, hasNext) = computeNavFlags(queue, targetIndex, st.shuffleEnabled)
            st.copy(
                activeItem = item,
                previewState = initialPreview,
                queue = queue,
                currentIndex = targetIndex,
                isPlaying = autoPlay,
                isPreparing = true,
                isBuffering = true,
                hasPrevious = hasPrev,
                hasNext = hasNext,
                positionMs = 0L,
                durationMs = 0L,
                bufferedFraction = 0f,
                coverPalette = CoverColorExtractor.DefaultPalette,
                errorMessage = null
            )
        }

        if (autoPlay) {
            ensurePlaybackServiceStarted()
        }

        activePrepJob = engineScope.launch(Dispatchers.IO) {
            val initialCover = runCatching { orchestrator.getExistingPersistentCoverFile(item) }.getOrNull()
            val initialPalette = CoverColorExtractor.extractFromFile(initialCover)
            val isLocalAvailable = runCatching { orchestrator.isLocalSourceOrPreviewAvailable(item) }.getOrDefault(false)
            if (playGeneration.get() != gen) return@launch

            if (!isLocalAvailable && !isOnlineSafe()) {
                val snapNow = _musicState.value
                val fallbackIndex = findNextOfflinePlayableIndexOnIo(
                    queue = queue,
                    fromIndex = targetIndex,
                    activeId = item.id,
                    shuffleEnabled = snapNow.shuffleEnabled,
                    orchestrator = orchestrator,
                    wrapAroundIfStartingFromCloud = true,
                    recordHistory = false
                )
                if (playGeneration.get() != gen) return@launch
                if (fallbackIndex != null && fallbackIndex in queue.indices && fallbackIndex != targetIndex) {
                    playTrackAtIndex(
                        queue = queue,
                        targetIndex = fallbackIndex,
                        autoPlay = autoPlay,
                        cancelQueueScan = false
                    )
                    return@launch
                }
                val offlineMsg = "Mode offline: lagu ini hanya di cloud & tidak ada file offline lain di perangkat"
                val offlineFailedPreview = InAppMediaPreviewState(
                    item = item,
                    mediaUri = null,
                    isVideo = false,
                    isAudio = true,
                    audioTitle = cleanTitle,
                    coverFile = initialCover,
                    coverPalette = initialPalette,
                    mimeType = item.mimeType,
                    isLoading = false,
                    isBuffering = false,
                    bufferedFraction = 0f,
                    errorMessage = offlineMsg,
                    loadedSnapshotFraction = 0f,
                    snapshotVersion = 0,
                    isCompleted = false
                )
                updatePreviewAndMusicState(gen) { st ->
                    st.copy(
                        previewState = offlineFailedPreview,
                        isPlaying = false,
                        isPreparing = false,
                        isBuffering = false,
                        bufferedFraction = 0f,
                        coverPalette = initialPalette,
                        errorMessage = offlineMsg
                    )
                }
                return@launch
            }

            val seededPreview = initialPreview.copy(
                coverFile = initialCover,
                coverPalette = initialPalette,
                isBuffering = !isLocalAvailable,
                bufferedFraction = if (isLocalAvailable) 1f else 0f,
                isStreamedFromTelegram = !isLocalAvailable,
                loadedSnapshotFraction = if (isLocalAvailable) 1f else 0f,
                isCompleted = isLocalAvailable
            )
            updatePreviewAndMusicState(gen) { state ->
                state.copy(
                    previewState = seededPreview,
                    isBuffering = seededPreview.isBuffering,
                    bufferedFraction = seededPreview.bufferedFraction,
                    coverPalette = initialPalette
                )
            }

            activeStreamObserverJob = engineScope.launch(Dispatchers.IO) {
                var lastEmittedBucket = -1
                var lastEmittedBuffering: Boolean? = null
                var lastEmittedCompleted: Boolean? = null
                var lastEmittedVersion = -1
                orchestrator.progressiveStreamMapFlow.collect { map ->
                    if (playGeneration.get() != gen) return@collect
                    val prog = map[item.id] ?: return@collect
                    val cur = _previewStateFlow.value ?: return@collect
                    if (cur.item.id != item.id) return@collect

                    val currentIsTgStream = cur.mediaUri?.scheme == ProgressiveTelegramDataSource.SCHEME_TG_STREAM
                    val resolvedUri = when {
                        currentIsTgStream -> cur.mediaUri
                        prog.streamUri != null && (cur.mediaUri == null || prog.isCompleted) -> prog.streamUri
                        else -> cur.mediaUri
                    }
                    val nextBuffered = prog.bufferedFraction.coerceIn(0f, 1f)
                    val nextBucket = (nextBuffered * 200f).toInt()
                    val uriChanged = resolvedUri != cur.mediaUri
                    val stateChanged = uriChanged ||
                        lastEmittedBuffering != prog.isBuffering ||
                        lastEmittedCompleted != prog.isCompleted ||
                        lastEmittedVersion != prog.snapshotVersion ||
                        nextBucket != lastEmittedBucket
                    if (!stateChanged) return@collect

                    lastEmittedBucket = nextBucket
                    lastEmittedBuffering = prog.isBuffering
                    lastEmittedCompleted = prog.isCompleted
                    lastEmittedVersion = prog.snapshotVersion

                    val updatedPreview = cur.copy(
                        mediaUri = resolvedUri,
                        isLoading = false,
                        isBuffering = prog.isBuffering,
                        bufferedFraction = nextBuffered,
                        bufferedDurationSeconds = prog.bufferedDurationSeconds,
                        requiredBufferSeconds = prog.requiredBufferSeconds,
                        loadedSnapshotFraction = if (prog.isCompleted) 1f else prog.snapshotFraction.coerceIn(0f, 1f),
                        snapshotVersion = prog.snapshotVersion,
                        isCompleted = prog.isCompleted
                    )
                    updatePreviewAndMusicState(gen) { st ->
                        st.copy(
                            previewState = updatedPreview,
                            isBuffering = updatedPreview.isBuffering,
                            bufferedFraction = updatedPreview.bufferedFraction
                        )
                    }
                    if (resolvedUri != null) {
                        bindMediaUriToExoPlayer(
                            gen = gen,
                            item = item,
                            mediaUri = resolvedUri,
                            preview = updatedPreview,
                            artworkBytes = loadCompressedArtworkBytes(updatedPreview.coverFile),
                            autoPlay = autoPlay
                        )
                    }
                }
            }

            val res = runCatching {
                orchestrator.prepareItemForPreviewOrOpen(item, isUserInteractive = true)
            }.getOrElse { Result.failure(it) }
            runCatching { onCacheMutated() }
            if (playGeneration.get() != gen) return@launch

            res.onSuccess { prepared ->
                val audioMeta = runCatching {
                    orchestrator.extractAudioMetadata(
                        item = item,
                        localFile = prepared.localCacheFile,
                        mediaUri = prepared.uri
                    )
                }.getOrNull()
                if (playGeneration.get() != gen) return@launch

                val cur = _previewStateFlow.value
                val keepExistingTgStream = cur?.mediaUri?.scheme == ProgressiveTelegramDataSource.SCHEME_TG_STREAM
                val resolvedUri = if (keepExistingTgStream) cur?.mediaUri ?: prepared.uri else prepared.uri
                val resolvedCover = audioMeta?.coverFile ?: initialCover
                    ?: runCatching { orchestrator.getExistingPersistentCoverFile(item) }.getOrNull()
                val resolvedPalette = CoverColorExtractor.extractFromFile(resolvedCover)
                val resolvedDurationMs = audioMeta?.durationMs?.takeIf { it > 0L }
                    ?: cur?.audioDurationMs?.takeIf { it > 0L }
                val enrichedPreview = InAppMediaPreviewState(
                    item = item,
                    mediaUri = resolvedUri,
                    isVideo = false,
                    isAudio = true,
                    audioTitle = audioMeta?.title ?: cur?.audioTitle ?: cleanTitle,
                    audioArtist = audioMeta?.artist ?: cur?.audioArtist,
                    audioAlbum = audioMeta?.album ?: cur?.audioAlbum,
                    audioLyrics = audioMeta?.lyrics ?: cur?.audioLyrics,
                    audioDurationMs = resolvedDurationMs,
                    coverFile = resolvedCover,
                    coverPalette = resolvedPalette,
                    mimeType = prepared.mimeType,
                    isLoading = false,
                    isBuffering = false,
                    bufferedFraction = 1f,
                    bufferedDurationSeconds = maxOf(cur?.bufferedDurationSeconds ?: 0, 5),
                    requiredBufferSeconds = 5,
                    isStreamedFromTelegram = prepared.isStreamedFromTelegram,
                    errorMessage = null,
                    loadedSnapshotFraction = 1f,
                    snapshotVersion = maxOf(cur?.snapshotVersion ?: 1, 1),
                    isCompleted = true
                )
                val artworkBytes = loadCompressedArtworkBytes(resolvedCover)
                updatePreviewAndMusicState(gen) { st ->
                    st.copy(
                        previewState = enrichedPreview,
                        isPreparing = false,
                        isBuffering = false,
                        bufferedFraction = 1f,
                        durationMs = if (resolvedDurationMs != null && resolvedDurationMs > 0L && st.durationMs <= 0L) {
                            resolvedDurationMs
                        } else if (resolvedDurationMs != null && resolvedDurationMs > st.durationMs) {
                            resolvedDurationMs
                        } else st.durationMs,
                        coverPalette = resolvedPalette,
                        errorMessage = null
                    )
                }
                bindMediaUriToExoPlayer(
                    gen = gen,
                    item = item,
                    mediaUri = resolvedUri,
                    preview = enrichedPreview,
                    artworkBytes = artworkBytes,
                    autoPlay = autoPlay
                )
            }.onFailure { err ->
                if (playGeneration.get() != gen) return@launch
                val snapNow = _musicState.value
                if (!isLocalAvailable && !isOnlineSafe() && snapNow.autoAdvanceEnabled) {
                    val fallbackIndex = findNextOfflinePlayableIndexOnIo(
                        queue = queue,
                        fromIndex = targetIndex,
                        activeId = item.id,
                        shuffleEnabled = snapNow.shuffleEnabled,
                        orchestrator = orchestrator,
                        wrapAroundIfStartingFromCloud = true,
                        recordHistory = false
                    )
                    if (playGeneration.get() != gen) return@launch
                    if (fallbackIndex != null && fallbackIndex in queue.indices && fallbackIndex != targetIndex) {
                        playTrackAtIndex(
                            queue = queue,
                            targetIndex = fallbackIndex,
                            autoPlay = autoPlay,
                            cancelQueueScan = false
                        )
                        return@launch
                    }
                }
                val errMsg = err.message ?: "Gagal memuat pratinjau media."
                val failedPreview = InAppMediaPreviewState(
                    item = item,
                    mediaUri = null,
                    isVideo = false,
                    isAudio = true,
                    audioTitle = cleanTitle,
                    coverFile = initialCover,
                    coverPalette = initialPalette,
                    mimeType = item.mimeType,
                    isLoading = false,
                    isBuffering = false,
                    bufferedFraction = 0f,
                    errorMessage = errMsg,
                    loadedSnapshotFraction = 0f,
                    snapshotVersion = 0,
                    isCompleted = false
                )
                updatePreviewAndMusicState(gen) { st ->
                    st.copy(
                        previewState = failedPreview,
                        isPlaying = false,
                        isPreparing = false,
                        isBuffering = false,
                        bufferedFraction = 0f,
                        coverPalette = initialPalette,
                        errorMessage = errMsg
                    )
                }
            }
        }
    }

    private fun updatePreviewAndMusicState(
        expectedGen: Long,
        transform: (BackgroundMusicState) -> BackgroundMusicState
    ) {
        if (playGeneration.get() != expectedGen) return
        var latestState: BackgroundMusicState? = null
        _musicState.update { current ->
            if (playGeneration.get() != expectedGen) current
            else {
                val updated = transform(current)
                _previewStateFlow.value = updated.previewState
                latestState = updated
                updated
            }
        }
        latestState?.let { onMusicStateChangedListener?.invoke(it) }
    }

    private fun updateMusicStateAndNotify(transform: (BackgroundMusicState) -> BackgroundMusicState) {
        val updated = _musicState.updateAndGetCompat(transform)
        onMusicStateChangedListener?.invoke(updated)
    }

    private inline fun MutableStateFlow<BackgroundMusicState>.updateAndGetCompat(
        transform: (BackgroundMusicState) -> BackgroundMusicState
    ): BackgroundMusicState {
        while (true) {
            val prev = value
            val next = transform(prev)
            if (compareAndSet(prev, next)) return next
        }
    }

    private fun bindMediaUriToExoPlayer(
        gen: Long,
        item: BackupItemEntity,
        mediaUri: Uri,
        preview: InAppMediaPreviewState,
        artworkBytes: ByteArray?,
        autoPlay: Boolean
    ) {
        runOnMain {
            if (playGeneration.get() != gen) return@runOnMain
            val player = getOrCreateExoPlayer()
            val metadata = buildMediaMetadata(preview, item, artworkBytes)
            val alreadyBoundSameStream = boundMediaGeneration == gen && boundMediaUri == mediaUri
            if (alreadyBoundSameStream) {
                val currentMedia = player.currentMediaItem
                if (currentMedia != null &&
                    player.currentMediaItemIndex in 0 until player.mediaItemCount &&
                    currentMedia.mediaMetadata != metadata
                ) {
                    val updatedMedia = currentMedia.buildUpon()
                        .setMediaId(item.id)
                        .setMediaMetadata(metadata)
                        .build()
                    runCatching {
                        player.replaceMediaItem(player.currentMediaItemIndex, updatedMedia)
                    }
                }
                return@runOnMain
            }

            boundMediaGeneration = gen
            boundMediaUri = mediaUri
            val mediaItem = MediaItem.Builder()
                .setMediaId(item.id)
                .setUri(mediaUri)
                .setMediaMetadata(metadata)
                .build()
            val shouldPlay = currentGenDesiredPlayWhenReady && autoPlay
            player.playWhenReady = shouldPlay
            player.setMediaItem(mediaItem)
            player.prepare()
            if (shouldPlay) {
                ensurePlaybackServiceStarted()
                ensurePositionTickerRunning()
            }
        }
    }

    private fun buildMediaMetadata(
        preview: InAppMediaPreviewState,
        item: BackupItemEntity,
        artworkBytes: ByteArray?
    ): MediaMetadata {
        val title = preview.audioTitle?.takeIf { it.isNotBlank() }
            ?: item.displayName.substringBeforeLast('.').ifBlank { item.displayName }
        val artist = preview.audioArtist?.takeIf { it.isNotBlank() } ?: "Pemutar Musik Koleksi"
        return MediaMetadata.Builder()
            .setTitle(title)
            .setDisplayTitle(title)
            .setArtist(artist)
            .setAlbumTitle(preview.audioAlbum?.takeIf { it.isNotBlank() })
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
            .setIsPlayable(true)
            .apply {
                if (artworkBytes != null && artworkBytes.isNotEmpty()) {
                    setArtworkData(artworkBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                }
            }
            .build()
    }

    private fun loadCompressedArtworkBytes(coverFile: File?): ByteArray? {
        if (coverFile == null || !coverFile.exists() || coverFile.length() <= 0L) return null
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(coverFile.absolutePath, bounds)
            val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
            if (maxDim <= 0) return null
            var inSample = 1
            while (maxDim / (inSample * 2) >= 384) {
                inSample *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = inSample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val bmp = BitmapFactory.decodeFile(coverFile.absolutePath, decodeOpts) ?: return null
            try {
                ByteArrayOutputStream().use { baos ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, 82, baos)
                    val bytes = baos.toByteArray()
                    if (bytes.size <= 350_000) bytes else null
                }
            } finally {
                bmp.recycle()
            }
        }.getOrNull()
    }

    private fun ensurePlaybackServiceStarted() {
        serviceLaunchRequests.incrementAndGet()
        if (isRobolectric()) return
        runCatching {
            val intent = Intent(appContext, MusicPlaybackService::class.java)
            ContextCompat.startForegroundService(appContext, intent)
        }
    }

    private fun syncStateFromExoPlayer(player: ExoPlayer) {
        val active = currentGenDesiredPlayWhenReady && isPlayerActivelyRunning(player)
        val dur = player.duration.coerceAtLeast(0L)
        val existingDur = maxOf(dur, _musicState.value.durationMs, _previewStateFlow.value?.audioDurationMs ?: 0L)
        val pos = player.currentPosition.coerceAtLeast(0L)
            .let { if (existingDur > 0L) it.coerceAtMost(existingDur) else it }

        val curPreview = _previewStateFlow.value
        val updatedPreview = if (existingDur > 0L && curPreview != null && (curPreview.audioDurationMs ?: 0L) != existingDur) {
            curPreview.copy(audioDurationMs = existingDur).also { _previewStateFlow.value = it }
        } else curPreview

        val prev = _musicState.value
        val stateChangedForNotif = prev.isPlaying != active || (prev.durationMs <= 0L && existingDur > 0L)
        _musicState.update { st ->
            st.copy(
                previewState = updatedPreview ?: st.previewState,
                isPlaying = active,
                positionMs = pos,
                durationMs = if (existingDur > 0L) existingDur else st.durationMs
            )
        }
        if (stateChangedForNotif) {
            onMusicStateChangedListener?.invoke(_musicState.value)
        }
    }

    private fun ensurePositionTickerRunning() {
        val currentTicker = positionTickerJob
        if (currentTicker != null && currentTicker.isActive) return
        positionTickerJob = engineScope.launch {
            while (isActive) {
                var keepRunning = false
                runOnMain {
                    val player = sharedExoPlayer
                    if (player != null) {
                        syncStateFromExoPlayer(player)
                        keepRunning = isPlayerActivelyRunning(player)
                    }
                }
                if (!keepRunning) break
                delay(350L)
            }
        }
    }

    private fun normalizeAudioQueue(
        item: BackupItemEntity,
        queue: List<BackupItemEntity>
    ): List<BackupItemEntity> {
        val distinct = queue.distinctBy { it.id }
        return if (distinct.any { it.id == item.id }) distinct else listOf(item) + distinct
    }

    internal val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            val player = sharedExoPlayer ?: return
            when (playbackState) {
                Player.STATE_BUFFERING -> {
                    val running = isPlayerActivelyRunning(player)
                    updateMusicStateAndNotify {
                        it.copy(
                            isBuffering = true,
                            isPlaying = running
                        )
                    }
                }
                Player.STATE_READY -> {
                    val dur = player.duration.coerceAtLeast(0L)
                    val curPreview = _previewStateFlow.value
                    val resolvedDur = maxOf(dur, _musicState.value.durationMs, curPreview?.audioDurationMs ?: 0L)
                    val updatedPreview = if (resolvedDur > 0L && curPreview != null && (curPreview.audioDurationMs ?: 0L) != resolvedDur) {
                        curPreview.copy(audioDurationMs = resolvedDur).also { _previewStateFlow.value = it }
                    } else curPreview
                    val running = isPlayerActivelyRunning(player)
                    updateMusicStateAndNotify {
                        it.copy(
                            previewState = updatedPreview ?: it.previewState,
                            isPreparing = false,
                            isBuffering = false,
                            isPlaying = running,
                            durationMs = if (resolvedDur > 0L) resolvedDur else it.durationMs,
                            errorMessage = null
                        )
                    }
                    if (running) {
                        ensurePositionTickerRunning()
                    }
                }
                Player.STATE_ENDED -> {
                    val endedGen = boundMediaGeneration
                    mainHandler.post {
                        onTrackPlaybackEnded(endedGen)
                    }
                }
                Player.STATE_IDLE -> {
                    if (!suppressPlayWhenReadyCallback &&
                        boundMediaGeneration == playGeneration.get() &&
                        !_musicState.value.isPreparing
                    ) {
                        _musicState.update { it.copy(isBuffering = false, isPlaying = false) }
                    }
                }
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (suppressPlayWhenReadyCallback) return
            if (boundMediaGeneration != playGeneration.get()) return
            currentGenDesiredPlayWhenReady = playWhenReady
            val player = sharedExoPlayer ?: return
            val running = playWhenReady && isPlayerActivelyRunning(player)
            updateMusicStateAndNotify { st ->
                st.copy(isPlaying = running)
            }
            if (running) {
                ensurePlaybackServiceStarted()
                ensurePositionTickerRunning()
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (suppressPlayWhenReadyCallback) return
            if (boundMediaGeneration != playGeneration.get()) return
            val player = sharedExoPlayer
            val running = currentGenDesiredPlayWhenReady &&
                (isPlaying || (player != null && isPlayerActivelyRunning(player)))
            updateMusicStateAndNotify { st ->
                st.copy(
                    isPlaying = running,
                    isPreparing = if (running) false else st.isPreparing
                )
            }
            if (running) {
                ensurePlaybackServiceStarted()
                ensurePositionTickerRunning()
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val snap = _musicState.value
            val active = snap.activeItem
            val errGen = playGeneration.get()
            val snapshotNavToken = navScanToken.get()
            if (active != null && snap.autoAdvanceEnabled && !isOnlineSafe()) {
                engineScope.launch(Dispatchers.IO) {
                    val orchestrator = orchestratorProvider()
                    val hasLocal = runCatching {
                        orchestrator.isLocalSourceOrPreviewAvailable(active)
                    }.getOrDefault(false)
                    if (!hasLocal && !isOnlineSafe() &&
                        playGeneration.get() == errGen &&
                        navScanToken.get() == snapshotNavToken
                    ) {
                        val nextIdx = findNextOfflinePlayableIndexOnIo(
                            queue = snap.queue,
                            fromIndex = snap.currentIndex,
                            activeId = active.id,
                            shuffleEnabled = snap.shuffleEnabled,
                            orchestrator = orchestrator,
                            wrapAroundIfStartingFromCloud = false,
                            recordHistory = false
                        )
                        if (nextIdx != null &&
                            nextIdx in snap.queue.indices &&
                            playGeneration.get() == errGen &&
                            navScanToken.get() == snapshotNavToken
                        ) {
                            playTrackAtIndex(
                                queue = snap.queue,
                                targetIndex = nextIdx,
                                autoPlay = true,
                                cancelQueueScan = false
                            )
                            return@launch
                        }
                    }
                    if (playGeneration.get() == errGen && navScanToken.get() == snapshotNavToken) {
                        publishPlayerErrorState(errGen)
                    }
                }
                return
            }
            if (playGeneration.get() == errGen && navScanToken.get() == snapshotNavToken) {
                publishPlayerErrorState(errGen)
            }
        }
    }

    private fun publishPlayerErrorState(expectedGen: Long) {
        if (playGeneration.get() != expectedGen) return
        val curPreview = _previewStateFlow.value
        val msg = "Gagal memuat stream audio; ketuk Putar untuk coba lagi"
        val updatedPreview = curPreview?.copy(errorMessage = msg, isBuffering = false)
        _previewStateFlow.value = updatedPreview
        updateMusicStateAndNotify {
            if (playGeneration.get() != expectedGen) it
            else it.copy(
                previewState = updatedPreview,
                isPlaying = false,
                isPreparing = false,
                isBuffering = false,
                errorMessage = msg
            )
        }
    }

    /**
     * Pembungkus Player untuk MediaSession sehingga tombol Next, Previous, Play/Pause, dan Shuffle pada
     * notifikasi media, layar kunci, serta headset Bluetooth langsung mengontrol antrean mesin musik.
     */
    private inner class MusicSessionForwardingPlayer(
        player: ExoPlayer
    ) : ForwardingPlayer(player) {

        override fun getAvailableCommands(): Player.Commands {
            return super.getAvailableCommands().buildUpon()
                .add(Player.COMMAND_SEEK_TO_NEXT)
                .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                .add(Player.COMMAND_SET_SHUFFLE_MODE)
                .build()
        }

        override fun isCommandAvailable(command: Int): Boolean {
            return when (command) {
                Player.COMMAND_SEEK_TO_NEXT,
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> hasNextTrack()
                Player.COMMAND_SEEK_TO_PREVIOUS,
                Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM ->
                    hasPreviousTrack() || wrappedPlayer.currentPosition > 0L
                Player.COMMAND_SET_SHUFFLE_MODE -> true
                else -> super.isCommandAvailable(command)
            }
        }

        override fun getShuffleModeEnabled(): Boolean = _musicState.value.shuffleEnabled

        override fun setShuffleModeEnabled(shuffleModeEnabled: Boolean) {
            setShuffleEnabled(shuffleModeEnabled)
        }

        override fun hasNextMediaItem(): Boolean = hasNextTrack()

        override fun hasPreviousMediaItem(): Boolean =
            hasPreviousTrack() || wrappedPlayer.currentPosition > 0L

        override fun seekToNext() {
            skipToNext()
        }

        override fun seekToNextMediaItem() {
            skipToNext()
        }

        override fun seekToPrevious() {
            if (!skipToPrevious()) {
                wrappedPlayer.seekTo(0L)
            }
        }

        override fun seekToPreviousMediaItem() {
            if (!skipToPrevious()) {
                wrappedPlayer.seekTo(0L)
            }
        }
    }
}
