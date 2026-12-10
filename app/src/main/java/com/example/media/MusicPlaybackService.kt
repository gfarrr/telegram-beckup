package com.example.media

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.MediaStyleNotificationHelper
import com.example.MainActivity
import com.example.R
import com.example.ServiceLocator
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Foreground MediaSessionService untuk pemutar musik koleksi.
 * Menjaga audio terus berjalan saat aplikasi ditutup, berpindah aplikasi, maupun layar dimatikan,
 * serta menampilkan notifikasi MediaStyle berwarna dinamis sesuai sampul album dengan tombol
 * Lagu Sebelumnya, Play/Pause, Lagu Berikutnya, dan Hentikan.
 */
@OptIn(UnstableApi::class)
class MusicPlaybackService : MediaSessionService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var mediaSession: MediaSession? = null
    private var hasPromotedForeground = false

    private var cachedCoverPath: String? = null
    private var cachedCoverBitmap: Bitmap? = null
    private var coverDecodeJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        ensureMusicNotificationChannel()

        val engine = ServiceLocator.getInstance(applicationContext).musicEngine
        engine.onRequestStopService = {
            runOnMain {
                hasPromotedForeground = false
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        engine.onMusicStateChangedListener = { updatedState ->
            runOnMain {
                handleMusicStateUpdate(updatedState)
            }
        }

        val sessionPlayer = engine.getOrCreateSessionPlayer()
        val session = MediaSession.Builder(this, sessionPlayer)
            .setSessionActivity(createOpenPlayerPendingIntent(this))
            .build()
        mediaSession = session
        addSession(session)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val engine = ServiceLocator.getInstance(applicationContext).musicEngine
        when (intent?.action) {
            ACTION_STOP_PLAYBACK -> {
                engine.stopPlayback()
                hasPromotedForeground = false
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_PLAY_PAUSE -> {
                engine.togglePlayPause()
            }
            ACTION_NEXT_TRACK -> {
                engine.skipToNext()
            }
            ACTION_PREV_TRACK -> {
                engine.skipToPrevious()
            }
        }

        val currentState = engine.musicState.value
        if (currentState.hasActiveSession) {
            handleMusicStateUpdate(currentState, forceForeground = !hasPromotedForeground)
        }

        return super.onStartCommand(intent, flags, startId)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        return mediaSession
    }

    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        val engine = ServiceLocator.getInstance(applicationContext).musicEngine
        val state = engine.musicState.value
        if (state.hasActiveSession) {
            handleMusicStateUpdate(state, forceForeground = startInForegroundRequired)
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val engine = ServiceLocator.getInstance(applicationContext).musicEngine
        if (!engine.shouldKeepServiceAliveOnTaskRemoved()) {
            hasPromotedForeground = false
            runCatching { mediaSession?.player?.pause() }
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        coverDecodeJob?.cancel()
        serviceScope.cancel()
        runCatching {
            val engine = ServiceLocator.getInstance(applicationContext).musicEngine
            engine.onRequestStopService = null
            engine.onMusicStateChangedListener = null
        }
        cachedCoverBitmap?.let { bmp ->
            if (!bmp.isRecycled) runCatching { bmp.recycle() }
        }
        cachedCoverBitmap = null
        cachedCoverPath = null
        mediaSession?.run {
            release()
            mediaSession = null
        }
        hasPromotedForeground = false
        super.onDestroy()
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun handleMusicStateUpdate(
        state: BackgroundMusicState,
        forceForeground: Boolean = false
    ) {
        if (!state.hasActiveSession) return
        val coverPath = state.previewState?.coverFile?.absolutePath
        if (coverPath != cachedCoverPath) {
            cachedCoverPath = coverPath
            cachedCoverBitmap = null
            coverDecodeJob?.cancel()
            if (coverPath != null) {
                coverDecodeJob = serviceScope.launch {
                    val decoded = withContext(Dispatchers.IO) {
                        decodeNotificationCoverBitmap(File(coverPath))
                    }
                    if (cachedCoverPath == coverPath) {
                        cachedCoverBitmap = decoded
                        val latest = ServiceLocator.getInstance(applicationContext).musicEngine.musicState.value
                        if (latest.hasActiveSession) {
                            postRichMediaNotification(latest, decoded, forceForeground = false)
                        }
                    }
                }
            }
        }
        postRichMediaNotification(
            state = state,
            coverBitmap = if (coverPath == cachedCoverPath) cachedCoverBitmap else null,
            forceForeground = forceForeground
        )
    }

    private fun postRichMediaNotification(
        state: BackgroundMusicState,
        coverBitmap: Bitmap?,
        forceForeground: Boolean
    ) {
        ensureMusicNotificationChannel()
        val notification = buildRichMusicNotification(
            context = this,
            state = state,
            mediaSession = mediaSession,
            coverBitmap = coverBitmap
        )

        val needsForeground = forceForeground || !hasPromotedForeground || state.isPlaying || state.isPreparing
        if (needsForeground) {
            runCatching {
                val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                } else {
                    0
                }
                ServiceCompat.startForeground(this, MUSIC_NOTIFICATION_ID, notification, fgsType)
                hasPromotedForeground = true
            }
        } else {
            val manager = getSystemService(NotificationManager::class.java)
            runCatching { manager?.notify(MUSIC_NOTIFICATION_ID, notification) }
        }
    }

    private fun ensureMusicNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            if (manager.getNotificationChannel(MUSIC_CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    MUSIC_CHANNEL_ID,
                    getString(R.string.music_notification_channel_name),
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Kontrol pemutar musik di latar belakang & layar kunci"
                    setShowBadge(false)
                    setSound(null, null)
                }
                manager.createNotificationChannel(channel)
            }
        }
    }

    companion object {
        const val EXTRA_OPEN_ACTIVE_MUSIC_PLAYER = "com.example.media.extra.OPEN_ACTIVE_MUSIC_PLAYER"
        const val ACTION_PREV_TRACK = "com.example.media.action.PREV_TRACK"
        const val ACTION_TOGGLE_PLAY_PAUSE = "com.example.media.action.TOGGLE_PLAY_PAUSE"
        const val ACTION_NEXT_TRACK = "com.example.media.action.NEXT_TRACK"
        const val ACTION_STOP_PLAYBACK = "com.example.media.action.STOP_PLAYBACK"
        const val MUSIC_CHANNEL_ID = "telegram_music_playback_channel_v1"
        const val MUSIC_NOTIFICATION_ID = 4601

        private const val REQUEST_CODE_OPEN_PLAYER = 4602
        private const val REQUEST_CODE_STOP_PLAYER = 4603
        private const val REQUEST_CODE_PREV_TRACK = 4604
        private const val REQUEST_CODE_TOGGLE_PLAY = 4605
        private const val REQUEST_CODE_NEXT_TRACK = 4606

        private fun createOpenPlayerPendingIntent(context: Context): PendingIntent {
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_OPEN_ACTIVE_MUSIC_PLAYER, true)
            }
            return PendingIntent.getActivity(
                context,
                REQUEST_CODE_OPEN_PLAYER,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun createServiceActionPendingIntent(
            context: Context,
            action: String,
            requestCode: Int
        ): PendingIntent {
            val intent = Intent(context, MusicPlaybackService::class.java).apply {
                this.action = action
            }
            return PendingIntent.getService(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        internal fun decodeNotificationCoverBitmap(coverFile: File?): Bitmap? {
            if (coverFile == null || !coverFile.exists() || coverFile.length() <= 0L) return null
            return runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(coverFile.absolutePath, bounds)
                val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
                if (maxDim <= 0) return null
                var inSample = 1
                while (maxDim / (inSample * 2) >= 256) {
                    inSample *= 2
                }
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = inSample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                BitmapFactory.decodeFile(coverFile.absolutePath, opts)
            }.getOrNull()
        }

        internal fun buildRichMusicNotification(
            context: Context,
            state: BackgroundMusicState,
            mediaSession: MediaSession? = null,
            coverBitmap: Bitmap? = null
        ): Notification {
            val item = state.activeItem
            val preview = state.previewState
            val title = preview?.audioTitle?.takeIf { it.isNotBlank() }
                ?: item?.displayName?.substringBeforeLast('.')?.ifBlank { item.displayName }
                ?: context.getString(R.string.music_notification_preparing)

            val artistOrStatus = when {
                state.errorMessage != null -> state.errorMessage
                preview?.audioArtist?.isNotBlank() == true -> preview.audioArtist
                state.isPreparing -> context.getString(R.string.music_notification_preparing)
                else -> context.getString(R.string.music_notification_channel_name)
            }
            val queuePart = state.queuePositionLabel?.let { " • $it" }.orEmpty()
            val contentText = "$artistOrStatus$queuePart"

            val subText = buildString {
                if (state.shuffleEnabled) {
                    append("Acak")
                } else if (state.autoAdvanceEnabled) {
                    append("Otomatis")
                } else {
                    append("Sekali")
                }
                state.queuePositionLabel?.let {
                    append(" • ")
                    append(it)
                }
            }

            val prevPi = createServiceActionPendingIntent(context, ACTION_PREV_TRACK, REQUEST_CODE_PREV_TRACK)
            val playPausePi = createServiceActionPendingIntent(context, ACTION_TOGGLE_PLAY_PAUSE, REQUEST_CODE_TOGGLE_PLAY)
            val nextPi = createServiceActionPendingIntent(context, ACTION_NEXT_TRACK, REQUEST_CODE_NEXT_TRACK)
            val stopPi = createServiceActionPendingIntent(context, ACTION_STOP_PLAYBACK, REQUEST_CODE_STOP_PLAYER)

            val builder = NotificationCompat.Builder(context, MUSIC_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification_music)
                .setContentTitle(title)
                .setContentText(contentText)
                .setSubText(subText)
                .setLargeIcon(coverBitmap)
                .setColorized(true)
                .setColor(state.coverPalette.notificationColorArgb)
                .setOngoing(state.isPlaying || state.isPreparing || state.isBuffering)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setSilent(true)
                .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setContentIntent(createOpenPlayerPendingIntent(context))
                .setDeleteIntent(stopPi)
                .addAction(
                    NotificationCompat.Action.Builder(
                        R.drawable.ic_notif_prev,
                        context.getString(R.string.music_previous_track),
                        prevPi
                    ).build()
                )
                .addAction(
                    NotificationCompat.Action.Builder(
                        if (state.isPlaying) R.drawable.ic_notif_pause else R.drawable.ic_notif_play,
                        if (state.isPlaying) {
                            context.getString(R.string.music_pause_track)
                        } else {
                            context.getString(R.string.music_play_track)
                        },
                        playPausePi
                    ).build()
                )
                .addAction(
                    NotificationCompat.Action.Builder(
                        R.drawable.ic_notif_next,
                        context.getString(R.string.music_next_track),
                        nextPi
                    ).build()
                )
                .addAction(
                    NotificationCompat.Action.Builder(
                        R.drawable.ic_notif_stop,
                        context.getString(R.string.music_stop_playback),
                        stopPi
                    ).build()
                )

            if (mediaSession != null) {
                builder.setStyle(
                    MediaStyleNotificationHelper.MediaStyle(mediaSession)
                        .setShowActionsInCompactView(0, 1, 2)
                )
            }

            return builder.build()
        }
    }
}
