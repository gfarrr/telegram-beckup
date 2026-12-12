package com.example.ui.screens

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Lyrics
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import com.example.ServiceLocator
import com.example.backup.ActiveTransferProgress
import com.example.backup.AudioLyricLine
import com.example.backup.BackupAndRestoreOrchestrator
import com.example.media.BackgroundMusicState
import com.example.media.CoverColorExtractor
import com.example.media.CoverThemePalette
import com.example.media.createBackupExoPlayer
import com.example.backup.BackupMediaMetadataHelper
import com.example.backup.DeleteCollectionMode
import com.example.backup.OldFilesScanPreview
import com.example.backup.ProgressiveTelegramDataSource
import com.example.backup.UniversalFileFormatResolver
import com.example.data.db.BackupItemEntity
import com.example.data.db.BackupPartEntity
import com.example.data.db.CollectionBackupBadgeState
import com.example.data.db.collectionBadgeState
import com.example.ui.DuplicateConfirmDialogState
import com.example.ui.InAppMediaPreviewState
import com.example.ui.PairingDialogUiState
import com.example.ui.components.LiquidGlassButton
import com.example.ui.components.LiquidGlassCard
import com.example.ui.components.LiquidStatusPill
import com.example.ui.theme.LiquidElectricCyan
import com.example.ui.theme.LocalLiquidGlassColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext



fun formatMediaDurationMinutes(positionMs: Long, durationMs: Long): String {
    return "${formatMmSs(positionMs)} / ${formatMmSs(durationMs)} menit"
}

fun formatMmSs(millis: Long): String {
    val safeMs = millis.coerceAtLeast(0L)
    val totalSeconds = safeMs / 1000L
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L) {
        String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }
}

@Composable
fun InAppMediaPreviewDialog(
    state: InAppMediaPreviewState?,
    isCloudOnly: Boolean = false,
    liveTransferProgress: ActiveTransferProgress? = null,
    sharedMusicPlayer: ExoPlayer? = null,
    musicHasPreviousTrack: Boolean = false,
    musicHasNextTrack: Boolean = false,
    musicQueuePositionLabel: String? = null,
    musicAutoAdvanceEnabled: Boolean = true,
    musicShuffleEnabled: Boolean = false,
    musicIsPlaying: Boolean? = null,
    musicDurationMs: Long = 0L,
    musicCoverPalette: CoverThemePalette? = null,
    onMusicPreviousTrack: (() -> Unit)? = null,
    onMusicNextTrack: (() -> Unit)? = null,
    onMusicTogglePlayPause: (() -> Unit)? = null,
    onMusicToggleAutoAdvance: (() -> Unit)? = null,
    onMusicToggleShuffle: (() -> Unit)? = null,
    onMusicStopPlayback: (() -> Unit)? = null,
    onDownloadToDevice: (BackupItemEntity) -> Unit,
    onBackupItemNow: (BackupItemEntity) -> Unit = {},
    onOpenWithExternalApp: (BackupItemEntity) -> Unit,
    onOpenDetails: (BackupItemEntity) -> Unit,
    onDeleteItem: (BackupItemEntity) -> Unit = {},
    onSeekRequestToFraction: (Float) -> Unit = {},
    onDismiss: () -> Unit
) {
    if (state == null) return
    val glass = LocalLiquidGlassColors.current
    val item = state.item
    val badgeState = item.collectionBadgeState
    val statusTextLabel = if (badgeState == CollectionBackupBadgeState.SUDAH_BACKUP && isCloudOnly) {
        "Hanya di Cloud"
    } else if (badgeState == CollectionBackupBadgeState.SUDAH_BACKUP) {
        "Lokal + Cloud"
    } else {
        badgeState.label
    }
    val viewerRoleLabel = when {
        state.isAudio -> "Pemutar Musik"
        state.isVideo -> "Pemutar Vidio"
        else -> "Penampil Foto"
    }

    val activeAudioPalette = if (state.isAudio) {
        state.coverPalette ?: musicCoverPalette ?: CoverColorExtractor.DefaultPalette
    } else null
    val resolvedAudioUi = activeAudioPalette?.let { palette ->
        CoverColorExtractor.resolveForTheme(
            palette = palette,
            isDark = glass.isDark,
            defaultAccentArgb = glass.accentCyan.toArgb(),
            defaultPanelTopArgb = glass.glassSurfaceElevated.toArgb(),
            defaultPanelBottomArgb = glass.glassSurface.toArgb(),
            defaultBackdropTopArgb = glass.bgTop.toArgb(),
            defaultBackdropBottomArgb = glass.bgBottom.toArgb()
        )
    }
    val defaultBackdropTop = if (glass.isDark) Color(0xEB040B16) else glass.bgTop.copy(alpha = 0.96f)
    val defaultBackdropBottom = if (glass.isDark) Color(0xF5030710) else glass.bgBottom.copy(alpha = 0.98f)
    val animatedDialogBackdropTop by animateColorAsState(
        targetValue = resolvedAudioUi?.let { Color(it.backdropTopArgb) } ?: defaultBackdropTop,
        animationSpec = tween(durationMillis = 450),
        label = "music_dialog_backdrop_top"
    )
    val animatedDialogBackdropBottom by animateColorAsState(
        targetValue = resolvedAudioUi?.let { Color(it.backdropBottomArgb) } ?: defaultBackdropBottom,
        animationSpec = tween(durationMillis = 450),
        label = "music_dialog_backdrop_bottom"
    )
    val cardAccentGlow = if (resolvedAudioUi != null && activeAudioPalette?.isFromCover == true) {
        Color(resolvedAudioUi.accentArgb)
    } else null

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(animatedDialogBackdropTop, animatedDialogBackdropBottom)
                    )
                )
                .padding(14.dp)
                .testTag("in_app_media_preview_dialog")
        ) {
            Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                // Header bar
                LiquidGlassCard(
                    elevated = true,
                    cornerRadius = 18.dp,
                    contentPadding = 12.dp,
                    accentGlow = cardAccentGlow,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = item.displayName,
                                style = MaterialTheme.typography.titleMedium,
                                color = glass.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "${BackupAndRestoreOrchestrator.formatBytes(item.sizeBytes)} • $statusTextLabel • $viewerRoleLabel",
                                style = MaterialTheme.typography.labelMedium,
                                color = when (badgeState) {
                                    CollectionBackupBadgeState.SUDAH_BACKUP -> if (isCloudOnly) {
                                        glass.badgeCloudOnly
                                    } else {
                                        glass.statusSuccess
                                    }
                                    CollectionBackupBadgeState.PROSES_BACKUP -> glass.statusWarning
                                    CollectionBackupBadgeState.BELUM_BACKUP -> glass.badgeInfo
                                }
                            )
                        }
                        IconButton(
                            onClick = onDismiss,
                            modifier = Modifier.testTag("btn_close_media_preview")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Tutup Pratinjau",
                                tint = glass.textPrimary
                            )
                        }
                    }
                }

                // Media Viewport (Zoomable Photo, Video Player with 10s Auto-Play Buffering, or Music Player with 5s Auto-Play Buffering)
                val viewportHasOwnFrames = (state.isAudio || state.isVideo) && state.errorMessage == null
                val viewportBg = when {
                    viewportHasOwnFrames -> Color.Transparent
                    glass.isDark -> Color(0xD9050A14)
                    else -> glass.glassSurface.copy(alpha = 0.72f)
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(vertical = 10.dp)
                        .clip(RoundedCornerShape(22.dp))
                        .background(viewportBg)
                        .then(
                            if (viewportHasOwnFrames) Modifier
                            else Modifier.border(
                                1.dp,
                                if (glass.isDark) glass.glassBorderTop.copy(alpha = 0.45f) else glass.fieldBorder,
                                RoundedCornerShape(22.dp)
                            )
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    when {
                        state.errorMessage != null -> {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier.padding(24.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.WarningAmber,
                                    contentDescription = null,
                                    tint = glass.statusError,
                                    modifier = Modifier.size(42.dp)
                                )
                                Spacer(modifier = Modifier.height(10.dp))
                                Text(
                                    text = state.errorMessage,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = glass.statusError,
                                    textAlign = TextAlign.Center
                                )
                            }
                        }

                        // Vidio & Musik TIDAK menampilkan layar progres unduhan pratinjau penuh:
                        // langsung buka player dengan buffering inline (10 dtk vidio / 5 dtk musik) & bar abu-abu!
                        state.isAudio -> {
                            InAppMusicPlayerView(
                                state = state,
                                sharedPlayer = sharedMusicPlayer,
                                initialDurationMs = musicDurationMs,
                                isPlayingOverride = musicIsPlaying,
                                hasPreviousTrack = musicHasPreviousTrack,
                                hasNextTrack = musicHasNextTrack,
                                queuePositionLabel = musicQueuePositionLabel,
                                autoAdvanceEnabled = musicAutoAdvanceEnabled,
                                shuffleEnabled = musicShuffleEnabled,
                                coverPalette = musicCoverPalette,
                                onPreviousTrack = onMusicPreviousTrack,
                                onNextTrack = onMusicNextTrack,
                                onTogglePlayPause = onMusicTogglePlayPause,
                                onToggleAutoAdvance = onMusicToggleAutoAdvance,
                                onToggleShuffle = onMusicToggleShuffle,
                                onStopPlayback = onMusicStopPlayback,
                                onSeekRequestToFraction = onSeekRequestToFraction
                            )
                        }

                        state.isVideo -> {
                            InAppVideoPlayerWithControls(
                                state = state,
                                onSeekRequestToFraction = onSeekRequestToFraction
                            )
                        }

                        state.isLoading -> {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(24.dp)
                                    .testTag("in_app_preview_loading")
                            ) {
                                CircularProgressIndicator(color = glass.accentCyan)
                                Spacer(modifier = Modifier.height(14.dp))
                                Text(
                                    text = liveTransferProgress?.statusNote
                                        ?: "Menyiapkan foto asli tanpa perlu membuka aplikasi luar...",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = glass.textPrimary,
                                    textAlign = TextAlign.Center
                                )
                                if (liveTransferProgress != null) {
                                    Spacer(modifier = Modifier.height(12.dp))
                                    val pct = liveTransferProgress.accurateProgressPercent
                                    if (pct != null) {
                                        LinearProgressIndicator(
                                            progress = { (pct / 100f).coerceIn(0f, 1f) },
                                            modifier = Modifier
                                                .fillMaxWidth(0.85f)
                                                .height(8.dp)
                                                .clip(RoundedCornerShape(4.dp))
                                                .testTag("preview_loading_progress_bar"),
                                            color = glass.accentCyan,
                                            trackColor = glass.glassSurfaceElevated
                                        )
                                        Spacer(modifier = Modifier.height(6.dp))
                                    }
                                    val speedLabel = BackupAndRestoreOrchestrator.formatSpeedBytesPerSec(
                                        liveTransferProgress.measuredSpeedBytesPerSec
                                    )?.let { " • $it" } ?: ""
                                    val pctText = pct?.let { "$it% • " } ?: ""
                                    Text(
                                        text = "${pctText}${BackupAndRestoreOrchestrator.formatBytes(liveTransferProgress.transferredBytes)} / ${BackupAndRestoreOrchestrator.formatBytes(liveTransferProgress.totalBytes)}$speedLabel",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = glass.accentCyan
                                    )
                                }
                            }
                        }

                        state.mediaUri != null -> {
                            var scale by remember(state.mediaUri) { mutableFloatStateOf(1f) }
                            var offsetX by remember(state.mediaUri) { mutableFloatStateOf(0f) }
                            var offsetY by remember(state.mediaUri) { mutableFloatStateOf(0f) }

                            AsyncImage(
                                model = state.mediaUri,
                                contentDescription = item.displayName,
                                contentScale = ContentScale.Fit,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(6.dp)
                                    .clip(RoundedCornerShape(16.dp))
                                    .pointerInput(state.mediaUri) {
                                        detectTransformGestures { _, pan, zoom, _ ->
                                            val newScale = (scale * zoom).coerceIn(1f, 4f)
                                            scale = newScale
                                            if (newScale > 1f) {
                                                offsetX += pan.x
                                                offsetY += pan.y
                                            } else {
                                                offsetX = 0f
                                                offsetY = 0f
                                            }
                                        }
                                    }
                                    .graphicsLayer(
                                        scaleX = scale,
                                        scaleY = scale,
                                        translationX = offsetX,
                                        translationY = offsetY
                                    )
                                    .testTag("in_app_photo_viewer")
                            )
                        }
                    }
                }

                // Bottom Action Bar (Download / Backup Now, Open with 3rd-party App, SHA-256 Details)
                LiquidGlassCard(
                    elevated = true,
                    cornerRadius = 18.dp,
                    contentPadding = 12.dp,
                    accentGlow = cardAccentGlow,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    val actionBtnPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp)
                    val actionBtnTextStyle = MaterialTheme.typography.labelMedium.copy(
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        when (badgeState) {
                            CollectionBackupBadgeState.SUDAH_BACKUP -> {
                                LiquidGlassButton(
                                    text = "Unduh Asli",
                                    icon = Icons.Default.CloudDownload,
                                    onClick = { onDownloadToDevice(item) },
                                    modifier = Modifier.weight(1.18f),
                                    isPrimary = true,
                                    testTag = "btn_preview_download",
                                    contentPadding = actionBtnPadding,
                                    iconSize = 16.dp,
                                    iconSpacing = 5.dp,
                                    textStyle = actionBtnTextStyle
                                )
                            }
                            CollectionBackupBadgeState.BELUM_BACKUP -> {
                                LiquidGlassButton(
                                    text = "Cadangkan",
                                    icon = Icons.Default.CloudUpload,
                                    onClick = {
                                        onBackupItemNow(item)
                                        onDismiss()
                                    },
                                    modifier = Modifier.weight(1.18f),
                                    isPrimary = true,
                                    testTag = "btn_preview_backup_now",
                                    contentPadding = actionBtnPadding,
                                    iconSize = 16.dp,
                                    iconSpacing = 5.dp,
                                    textStyle = actionBtnTextStyle
                                )
                            }
                            CollectionBackupBadgeState.PROSES_BACKUP -> {
                                LiquidGlassButton(
                                    text = "Memproses",
                                    icon = Icons.Default.Schedule,
                                    onClick = {},
                                    enabled = false,
                                    modifier = Modifier.weight(1.18f),
                                    isPrimary = false,
                                    testTag = "btn_preview_in_progress",
                                    contentPadding = actionBtnPadding,
                                    iconSize = 16.dp,
                                    iconSpacing = 5.dp,
                                    textStyle = actionBtnTextStyle
                                )
                            }
                        }
                        LiquidGlassButton(
                            text = "App Lain",
                            icon = Icons.AutoMirrored.Filled.OpenInNew,
                            onClick = { onOpenWithExternalApp(item) },
                            modifier = Modifier.weight(1f),
                            isPrimary = false,
                            testTag = "btn_preview_external",
                            contentPadding = actionBtnPadding,
                            iconSize = 16.dp,
                            iconSpacing = 5.dp,
                            textStyle = actionBtnTextStyle
                        )
                        IconButton(
                            onClick = {
                                onDismiss()
                                onOpenDetails(item)
                            },
                            modifier = Modifier.testTag("btn_preview_details")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Info,
                                contentDescription = "Rincian SHA-256",
                                tint = glass.accentCyan
                            )
                        }
                        IconButton(
                            onClick = { onDeleteItem(item) },
                            modifier = Modifier.testTag("btn_preview_delete")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Delete,
                                contentDescription = "Hapus File",
                                tint = glass.statusError
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Komponen bar progres dengan bayangan abu-abu (buffered shadow bar) yang menampilkan
 * seberapa jauh pratinjau vidio/musik telah terunduh di latar belakang.
 */
@Composable
fun BufferedSeekBarWithGrayShadow(
    currentValue: Float,
    maxValue: Float,
    bufferedFraction: Float,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
    sliderTestTag: String,
    bufferedBarTestTag: String,
    accentColor: Color? = null
) {
    val glass = LocalLiquidGlassColors.current
    val resolvedAccent = accentColor ?: glass.accentCyan
    val density = LocalDensity.current
    val hasValidDuration = maxValue > 0f
    val safeMax = if (hasValidDuration) maxValue else 1f
    val clampedValue = if (hasValidDuration) currentValue.coerceIn(0f, safeMax) else 0f
    val playFraction = if (hasValidDuration) (clampedValue / safeMax).coerceIn(0f, 1f) else 0f
    val clampedBuffered = bufferedFraction.coerceIn(0f, 1f)
    val animatedBuffered by animateFloatAsState(
        targetValue = clampedBuffered,
        animationSpec = tween(durationMillis = 160, easing = LinearOutSlowInEasing),
        label = "buffered_shadow_fraction"
    )
    var isDragging by remember { mutableStateOf(false) }
    var totalWidthPx by remember { mutableFloatStateOf(0f) }
    val latestOnValueChange by rememberUpdatedState(onValueChange)
    val latestOnValueChangeFinished by rememberUpdatedState(onValueChangeFinished)
    val latestSafeMax by rememberUpdatedState(safeMax)
    val latestHasValidDuration by rememberUpdatedState(hasValidDuration)

    val trackHeight by animateDpAsState(
        targetValue = if (isDragging) 6.dp else 3.5.dp,
        animationSpec = tween(durationMillis = 120),
        label = "seek_track_height"
    )
    val thumbSize by animateDpAsState(
        targetValue = if (isDragging) 14.dp else 10.dp,
        animationSpec = tween(durationMillis = 120),
        label = "seek_thumb_size"
    )
    val horizontalPadDp = 8.dp
    val horizontalPadPx = with(density) { horizontalPadDp.toPx() }
    val usableWidthPx = (totalWidthPx - 2f * horizontalPadPx).coerceAtLeast(1f)
    val thumbSizePx = with(density) { thumbSize.toPx() }
    val thumbOffsetPx = (horizontalPadPx + playFraction * usableWidthPx - (thumbSizePx / 2f))
        .coerceIn(0f, (totalWidthPx - thumbSizePx).coerceAtLeast(0f))

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(36.dp)
            .onSizeChanged { size -> totalWidthPx = size.width.toFloat() }
            .semantics {
                progressBarRangeInfo = ProgressBarRangeInfo(clampedValue, 0f..safeMax)
                setProgress { target ->
                    if (!latestHasValidDuration) return@setProgress false
                    val clampedTarget = target.coerceIn(0f, latestSafeMax)
                    latestOnValueChange(clampedTarget)
                    latestOnValueChangeFinished()
                    true
                }
            }
            .pointerInput(horizontalPadPx) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (!latestHasValidDuration) return@awaitEachGesture
                    down.consume()
                    isDragging = true
                    fun emitAtX(xPx: Float) {
                        val width = (totalWidthPx - 2f * horizontalPadPx).coerceAtLeast(1f)
                        val fraction = ((xPx - horizontalPadPx) / width).coerceIn(0f, 1f)
                        latestOnValueChange(fraction * latestSafeMax)
                    }
                    emitAtX(down.position.x)
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: event.changes.firstOrNull()
                        if (change == null || !change.pressed) {
                            change?.consume()
                            break
                        }
                        if (change.position != change.previousPosition) {
                            change.consume()
                            emitAtX(change.position.x)
                        }
                    }
                    isDragging = false
                    latestOnValueChangeFinished()
                }
            }
            .testTag(sliderTestTag),
        contentAlignment = Alignment.CenterStart
    ) {
        // Track dasar minimalis + bayangan buffer + progres dinamis elegan
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = horizontalPadDp)
                .height(trackHeight)
                .clip(RoundedCornerShape(50))
                .background(if (glass.isDark) Color.White.copy(alpha = 0.14f) else Color.Black.copy(alpha = 0.10f)),
            contentAlignment = Alignment.CenterStart
        ) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(animatedBuffered)
                    .clip(RoundedCornerShape(50))
                    .background(
                        if (glass.isDark) Color(0xFF94A3B8).copy(alpha = 0.45f)
                        else Color(0xFF64748B).copy(alpha = 0.34f)
                    )
                    .testTag(bufferedBarTestTag)
            )
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(playFraction)
                    .clip(RoundedCornerShape(50))
                    .background(
                        Brush.horizontalGradient(
                            colors = listOf(
                                resolvedAccent.copy(alpha = 0.90f),
                                lerp(resolvedAccent, Color.White, if (glass.isDark) 0.35f else 0.18f)
                            )
                        )
                    )
            )
        }

        // Thumb bulat minimalis bercahaya lembut
        Box(
            modifier = Modifier
                .offset { IntOffset(x = thumbOffsetPx.toInt(), y = 0) }
                .size(thumbSize)
                .shadow(elevation = if (isDragging) 6.dp else 2.dp, shape = CircleShape)
                .clip(CircleShape)
                .background(Color.White)
                .border(
                    width = if (isDragging) 2.dp else 1.5.dp,
                    color = resolvedAccent,
                    shape = CircleShape
                )
        )
    }
}

@OptIn(UnstableApi::class)
@Composable
fun InAppVideoPlayerWithControls(
    state: InAppMediaPreviewState,
    initialDurationMs: Long = 0L,
    initialHasPlaybackStarted: Boolean = state.isCompleted,
    onSeekRequestToFraction: (Float) -> Unit = {}
) {
    val context = LocalContext.current
    val glass = LocalLiquidGlassColors.current
    val mediaUri = state.mediaUri
    val itemId = state.item.id
    val latestOnSeekRequest by rememberUpdatedState(onSeekRequestToFraction)

    val orchestrator = remember(context) {
        ServiceLocator.getInstance(context.applicationContext).orchestrator
    }

    val exoPlayer = remember(itemId) { createBackupExoPlayer(context, itemId = itemId, isVideo = true) }
    var boundUri by remember(itemId) { mutableStateOf<Uri?>(null) }
    var isExoBuffering by remember(itemId) { mutableStateOf(false) }
    var showDelayedExoBuffering by remember(itemId) { mutableStateOf(false) }
    var hasPlaybackStarted by remember(itemId) { mutableStateOf(initialHasPlaybackStarted || state.isCompleted) }
    var hasPlayerError by remember(itemId) { mutableStateOf(false) }
    var isWaitingForSeekBuffer by remember(itemId) { mutableStateOf(false) }
    var lastSeekWasLocalBuffered by remember(itemId) { mutableStateOf(false) }
    var isPlaying by remember(itemId) { mutableStateOf(false) }
    var playWhenReadyState by remember(itemId) { mutableStateOf(true) }
    var durationMs by remember(itemId) { mutableLongStateOf(initialDurationMs.coerceAtLeast(0L)) }
    var currentPosMs by remember(itemId) { mutableLongStateOf(0L) }
    var exoBufferedMs by remember(itemId) { mutableLongStateOf(0L) }
    var isUserSeeking by remember(itemId) { mutableStateOf(false) }
    var seekSliderMs by remember(itemId) { mutableFloatStateOf(0f) }

    val effectiveBufferedFraction = when {
        state.isCompleted -> 1f
        else -> state.bufferedFraction.coerceIn(0f, 1f)
    }

    LaunchedEffect(
        isExoBuffering,
        state.isCompleted,
        isWaitingForSeekBuffer,
        lastSeekWasLocalBuffered,
        hasPlaybackStarted
    ) {
        if (!isExoBuffering || state.isCompleted) {
            showDelayedExoBuffering = false
        } else if (!hasPlaybackStarted || isWaitingForSeekBuffer) {
            showDelayedExoBuffering = true
        } else {
            delay(if (lastSeekWasLocalBuffered) 950L else 320L)
            showDelayedExoBuffering = isExoBuffering
        }
    }

    DisposableEffect(exoPlayer, itemId) {
        val listener = object : Player.Listener {
            override fun onRenderedFirstFrame() {
                hasPlaybackStarted = true
                isExoBuffering = false
                showDelayedExoBuffering = false
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                playWhenReadyState = playWhenReady
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        isExoBuffering = true
                    }
                    Player.STATE_READY -> {
                        isExoBuffering = false
                        isWaitingForSeekBuffer = false
                        lastSeekWasLocalBuffered = false
                        hasPlayerError = false
                        val d = exoPlayer.duration
                        if (d > 0L) durationMs = d
                        if (exoPlayer.playWhenReady && (exoPlayer.isPlaying || exoPlayer.currentPosition > 0L)) {
                            hasPlaybackStarted = true
                        }
                    }
                    Player.STATE_ENDED -> {
                        isExoBuffering = false
                        isWaitingForSeekBuffer = false
                        isPlaying = false
                        playWhenReadyState = false
                        if (durationMs > 0L) {
                            currentPosMs = durationMs
                            seekSliderMs = durationMs.toFloat()
                        }
                    }
                    Player.STATE_IDLE -> {
                        isExoBuffering = false
                    }
                }
            }

            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
                if (playing) {
                    hasPlaybackStarted = true
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                hasPlayerError = true
                isExoBuffering = false
                isWaitingForSeekBuffer = false
                isPlaying = false
                playWhenReadyState = false
            }
        }
        exoPlayer.addListener(listener)
        onDispose {
            // Batalkan sesi streaming progresif terlebih dahulu agar DataSource tidak memblokir exoPlayer.release() di Main Thread
            runCatching { orchestrator.cancelPreviewPreparation(itemId) }
            runCatching {
                exoPlayer.removeListener(listener)
                exoPlayer.playWhenReady = false
                exoPlayer.stop()
                exoPlayer.clearVideoSurface()
                exoPlayer.release()
            }
        }
    }

    LaunchedEffect(itemId, mediaUri) {
        if (mediaUri != null && boundUri != mediaUri) {
            boundUri = mediaUri
            hasPlayerError = false
            isExoBuffering = !state.isCompleted
            playWhenReadyState = true
            exoPlayer.setMediaItem(MediaItem.fromUri(mediaUri))
            exoPlayer.prepare()
            exoPlayer.playWhenReady = true
        }
    }

    fun performVideoSeek(targetMsLong: Long) {
        val maxDur = if (durationMs > 0L) durationMs else (currentPosMs + 60_000L).coerceAtLeast(10_000L)
        val clampedMs = targetMsLong.coerceIn(0L, maxDur)
        currentPosMs = clampedMs
        seekSliderMs = clampedMs.toFloat()
        val targetFraction = if (maxDur > 0L) (clampedMs.toFloat() / maxDur.toFloat()).coerceIn(0f, 1f) else 0f
        val insideDiskBuffer = state.isCompleted ||
            orchestrator.isSeekTargetBufferedOnDisk(itemId, targetFraction)
        lastSeekWasLocalBuffered = insideDiskBuffer
        if (!insideDiskBuffer) {
            latestOnSeekRequest(targetFraction)
            isWaitingForSeekBuffer = true
        } else {
            isWaitingForSeekBuffer = false
        }
        exoPlayer.seekTo(clampedMs)
        exoPlayer.playWhenReady = true
        playWhenReadyState = true
    }

    LaunchedEffect(exoPlayer, isUserSeeking) {
        while (isActive) {
            val playingNow = exoPlayer.isPlaying
            val pwrNow = exoPlayer.playWhenReady
            if (pwrNow != playWhenReadyState) {
                playWhenReadyState = pwrNow
            }
            if (!isUserSeeking) {
                val dur = exoPlayer.duration
                if (dur > 0L && dur != durationMs) durationMs = dur
                val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
                val clampedPos = if (durationMs > 0L) pos.coerceAtMost(durationMs) else pos
                if (clampedPos != currentPosMs) {
                    currentPosMs = clampedPos
                    seekSliderMs = clampedPos.toFloat()
                }
                if (playingNow && clampedPos > 0L) {
                    hasPlaybackStarted = true
                }
                val bufPos = exoPlayer.bufferedPosition.coerceAtLeast(0L)
                if (bufPos != exoBufferedMs) {
                    exoBufferedMs = bufPos
                }
                if (playingNow != isPlaying) {
                    isPlaying = playingNow
                }
            }
            delay(if (playingNow || isExoBuffering) 200L else 450L)
        }
    }

    val showBuffering = !state.isCompleted && (
        mediaUri == null ||
            (!hasPlaybackStarted && (state.isBuffering || isExoBuffering || showDelayedExoBuffering)) ||
            (hasPlaybackStarted && (state.isBuffering || showDelayedExoBuffering || isWaitingForSeekBuffer))
        )
    val showPauseAction = !hasPlayerError && (isPlaying || (playWhenReadyState && showBuffering))

    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("video_player_root"),
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(Color.Black)
                .border(
                    1.dp,
                    if (glass.isDark) glass.glassBorderTop.copy(alpha = 0.55f) else glass.fieldBorder,
                    RoundedCornerShape(18.dp)
                ),
            contentAlignment = Alignment.Center
        ) {
            if (mediaUri != null) {
                AndroidView(
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("in_app_video_player"),
                    factory = { ctx ->
                        PlayerView(ctx).apply {
                            useController = false
                            player = exoPlayer
                        }
                    },
                    update = { view ->
                        if (view.player !== exoPlayer) {
                            view.player = exoPlayer
                        }
                    }
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("in_app_video_player")
                )
            }

            if (showBuffering && !hasPlayerError) {
                if (!hasPlaybackStarted) {
                    // Buffering AWAL sebelum frame pertama vidio mulai diputar (progress asli, tanpa angka detik palsu)
                    val pct = (effectiveBufferedFraction * 100f).toInt().coerceIn(0, 100)
                    val downloadedBytes = state.bufferedBytes.coerceAtLeast(0L)
                    val totalBytes = state.item.sizeBytes.coerceAtLeast(0L)
                    val byteSummary = if (downloadedBytes > 0L && totalBytes > 0L) {
                        val dlMb = String.format(java.util.Locale.getDefault(), "%.1f", downloadedBytes / (1024f * 1024f))
                        val totalMb = String.format(java.util.Locale.getDefault(), "%.1f", totalBytes / (1024f * 1024f))
                        "$dlMb / $totalMb MB • Memutar otomatis saat siap"
                    } else if (mediaUri == null || pct <= 0) {
                        "Mengambil metadata & awal vidio..."
                    } else {
                        "Memutar otomatis saat buffer siap"
                    }
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .clip(RoundedCornerShape(16.dp))
                            .background(if (glass.isDark) Color(0xCC040B16) else glass.dialogSurface.copy(alpha = 0.94f))
                            .border(
                                1.dp,
                                if (glass.isDark) glass.glassBorderTop else glass.fieldBorder,
                                RoundedCornerShape(16.dp)
                            )
                            .padding(horizontal = 20.dp, vertical = 14.dp)
                            .testTag("video_inline_buffering_indicator")
                    ) {
                        CircularProgressIndicator(
                            color = glass.accentCyan,
                            strokeWidth = 2.5.dp,
                            modifier = Modifier.size(30.dp)
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = if (mediaUri == null || pct <= 0) {
                                "Menyiapkan pratinjau vidio..."
                            } else {
                                "Memuat vidio ($pct%)..."
                            },
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                            color = glass.textPrimary
                        )
                        Text(
                            text = byteSummary,
                            style = MaterialTheme.typography.labelSmall,
                            color = glass.textSecondary
                        )
                    }
                } else {
                    // Buffering TENGAH PEMUTARAN (koneksi lambat saat vidio sudah berjalan):
                    // Hanya spinner polos saja tanpa kartu maupun kalimat buffering 10/10 dtk.
                    CircularProgressIndicator(
                        color = Color.White.copy(alpha = 0.92f),
                        strokeWidth = 3.dp,
                        modifier = Modifier
                            .size(40.dp)
                            .testTag("video_mid_buffering_spinner")
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Panel Kontrol Vidio
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(if (glass.isDark) Color(0xD9081426) else glass.glassSurfaceElevated)
                .border(
                    1.dp,
                    if (glass.isDark) glass.glassBorderTop else glass.fieldBorder,
                    RoundedCornerShape(18.dp)
                )
                .padding(horizontal = 14.dp, vertical = 10.dp)
                .testTag("video_controls_bar")
        ) {
            val effectivePosMs = if (isUserSeeking) seekSliderMs.toLong() else currentPosMs
            val sliderMax = if (durationMs > 0L) durationMs.toFloat() else 0f

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = formatMediaDurationMinutes(effectivePosMs, durationMs),
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                    color = glass.accentCyan,
                    modifier = Modifier.testTag("text_video_time_progress")
                )
                val statusText = when {
                    hasPlayerError -> "Gagal Memuat (Ketuk Putar)"
                    showBuffering && !hasPlaybackStarted -> "Memuat (${(effectiveBufferedFraction * 100).toInt()}%)"
                    showBuffering -> "Buffering (${(effectiveBufferedFraction * 100).toInt()}%)"
                    isPlaying -> "Sedang Memutar"
                    else -> "Dijeda"
                }
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (hasPlayerError) glass.statusError else glass.textSecondary,
                    modifier = Modifier.testTag("text_video_play_state")
                )
            }

            BufferedSeekBarWithGrayShadow(
                currentValue = if (isUserSeeking) seekSliderMs else currentPosMs.toFloat(),
                maxValue = sliderMax,
                bufferedFraction = effectiveBufferedFraction,
                onValueChange = { newValue ->
                    isUserSeeking = true
                    seekSliderMs = newValue
                    currentPosMs = newValue.toLong()
                },
                onValueChangeFinished = {
                    val targetMs = seekSliderMs.toLong().coerceAtLeast(0L)
                    isUserSeeking = false
                    performVideoSeek(targetMs)
                },
                sliderTestTag = "slider_video_seek",
                bufferedBarTestTag = "video_buffered_progress_bar"
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                LiquidGlassButton(
                    text = "-10 dtk",
                    icon = Icons.Default.FastRewind,
                    onClick = {
                        val target = (currentPosMs - 10_000L).coerceAtLeast(0L)
                        performVideoSeek(target)
                    },
                    isPrimary = false,
                    testTag = "btn_video_rewind_10s"
                )

                LiquidGlassButton(
                    text = if (showPauseAction) "Pause" else "Putar",
                    icon = if (showPauseAction) Icons.Default.Pause else Icons.Default.PlayArrow,
                    onClick = {
                        if (exoPlayer.isPlaying || (playWhenReadyState && showBuffering)) {
                            exoPlayer.pause()
                            playWhenReadyState = false
                        } else if (mediaUri != null) {
                            if (hasPlayerError) {
                                hasPlayerError = false
                                exoPlayer.prepare()
                            } else if (exoPlayer.playbackState == Player.STATE_ENDED ||
                                (durationMs > 0L && currentPosMs >= durationMs - 300L)
                            ) {
                                exoPlayer.seekTo(0L)
                                currentPosMs = 0L
                                seekSliderMs = 0f
                            }
                            playWhenReadyState = true
                            exoPlayer.play()
                        }
                    },
                    isPrimary = true,
                    testTag = "btn_video_play_pause"
                )

                LiquidGlassButton(
                    text = "+10 dtk",
                    icon = Icons.Default.FastForward,
                    onClick = {
                        val maxDur = if (durationMs > 0L) durationMs else (currentPosMs + 60_000L)
                        val target = (currentPosMs + 10_000L).coerceAtMost(maxDur)
                        performVideoSeek(target)
                    },
                    isPrimary = false,
                    testTag = "btn_video_forward_10s"
                )
            }
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
fun InAppMusicPlayerView(
    state: InAppMediaPreviewState,
    sharedPlayer: ExoPlayer? = null,
    initialDurationMs: Long = 0L,
    isPlayingOverride: Boolean? = null,
    hasPreviousTrack: Boolean = false,
    hasNextTrack: Boolean = false,
    queuePositionLabel: String? = null,
    autoAdvanceEnabled: Boolean = true,
    shuffleEnabled: Boolean = false,
    coverPalette: CoverThemePalette? = null,
    onPreviousTrack: (() -> Unit)? = null,
    onNextTrack: (() -> Unit)? = null,
    onTogglePlayPause: (() -> Unit)? = null,
    onToggleAutoAdvance: (() -> Unit)? = null,
    onToggleShuffle: (() -> Unit)? = null,
    onStopPlayback: (() -> Unit)? = null,
    onSeekRequestToFraction: (Float) -> Unit = {}
) {
    val context = LocalContext.current
    val glass = LocalLiquidGlassColors.current
    val mediaUri = state.mediaUri
    val itemId = state.item.id
    val isManagedByBackgroundEngine = sharedPlayer != null
    val latestOnSeekRequest by rememberUpdatedState(onSeekRequestToFraction)
    val descriptor = remember(state.item.displayName, state.item.mimeType) {
        UniversalFileFormatResolver.resolve(state.item.displayName, state.item.mimeType)
    }

    val activePalette = state.coverPalette ?: coverPalette ?: CoverColorExtractor.DefaultPalette
    val resolvedUi = CoverColorExtractor.resolveForTheme(
        palette = activePalette,
        isDark = glass.isDark,
        defaultAccentArgb = glass.accentCyan.toArgb(),
        defaultPanelTopArgb = glass.glassSurfaceElevated.toArgb(),
        defaultPanelBottomArgb = glass.glassSurface.toArgb(),
        defaultBackdropTopArgb = glass.bgTop.toArgb(),
        defaultBackdropBottomArgb = glass.bgBottom.toArgb()
    )
    val animatedPanelTop by animateColorAsState(
        targetValue = Color(resolvedUi.panelTopArgb),
        animationSpec = tween(durationMillis = 420),
        label = "music_panel_top"
    )
    val animatedPanelBottom by animateColorAsState(
        targetValue = Color(resolvedUi.panelBottomArgb),
        animationSpec = tween(durationMillis = 420),
        label = "music_panel_bottom"
    )
    val animatedAccent by animateColorAsState(
        targetValue = Color(resolvedUi.accentArgb),
        animationSpec = tween(durationMillis = 420),
        label = "music_accent"
    )
    val panelBrush = remember(animatedPanelTop, animatedPanelBottom) {
        Brush.verticalGradient(colors = listOf(animatedPanelTop, animatedPanelBottom))
    }
    val panelBorderColor = if (activePalette.isFromCover) {
        animatedAccent.copy(alpha = if (glass.isDark) 0.34f else 0.30f)
    } else if (glass.isDark) {
        glass.glassBorderTop
    } else {
        glass.fieldBorder
    }

    val orchestrator = remember(context) {
        ServiceLocator.getInstance(context.applicationContext).orchestrator
    }

    val exoPlayer = remember(sharedPlayer, if (isManagedByBackgroundEngine) "shared" else itemId) {
        sharedPlayer ?: createBackupExoPlayer(context, itemId = itemId, isVideo = false)
    }
    var boundUri by remember(itemId) { mutableStateOf<Uri?>(null) }
    var coverBitmap by remember(itemId, state.coverFile?.absolutePath) {
        mutableStateOf<ImageBitmap?>(null)
    }
    var isExoBuffering by remember(itemId) {
        mutableStateOf(
            if (isManagedByBackgroundEngine) exoPlayer.playbackState == Player.STATE_BUFFERING
            else false
        )
    }
    var showDelayedExoBuffering by remember(itemId) { mutableStateOf(false) }
    var hasPlayerError by remember(itemId) { mutableStateOf(false) }
    var isWaitingForSeekBuffer by remember(itemId) { mutableStateOf(false) }
    var lastSeekWasLocalBuffered by remember(itemId) { mutableStateOf(false) }

    fun resolveExoEffectivePlaying(player: ExoPlayer): Boolean {
        if (hasPlayerError || player.playerError != null) return false
        if (player.isPlaying) return true
        return player.playWhenReady &&
            (player.playbackState == Player.STATE_BUFFERING || player.playbackState == Player.STATE_READY) &&
            player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE
    }

    var isPlaying by remember(itemId) {
        mutableStateOf(
            if (isManagedByBackgroundEngine) {
                isPlayingOverride ?: resolveExoEffectivePlaying(exoPlayer)
            } else false
        )
    }
    var durationMs by remember(itemId) {
        mutableLongStateOf(
            maxOf(
                state.audioDurationMs ?: 0L,
                initialDurationMs,
                if (isManagedByBackgroundEngine) exoPlayer.duration.coerceAtLeast(0L) else 0L
            )
        )
    }
    var currentPosMs by remember(itemId) {
        mutableLongStateOf(
            if (isManagedByBackgroundEngine) exoPlayer.currentPosition.coerceAtLeast(0L) else 0L
        )
    }
    var exoBufferedMs by remember(itemId) { mutableLongStateOf(0L) }
    var isUserSeeking by remember(itemId) { mutableStateOf(false) }
    var seekSliderMs by remember(itemId) { mutableFloatStateOf(currentPosMs.toFloat()) }
    var playerErrorNote by remember(itemId) { mutableStateOf<String?>(null) }

    LaunchedEffect(itemId, state.audioDurationMs, initialDurationMs) {
        val candidate = maxOf(state.audioDurationMs ?: 0L, initialDurationMs)
        if (candidate > 0L && (durationMs <= 0L || (exoPlayer.duration <= 0L && candidate != durationMs))) {
            durationMs = candidate
        }
    }

    val effectiveIsPlaying = isPlayingOverride ?: isPlaying

    val effectiveBufferedFraction = when {
        state.isCompleted -> 1f
        else -> state.bufferedFraction.coerceIn(0f, 1f)
    }

    LaunchedEffect(isExoBuffering, state.isCompleted, isWaitingForSeekBuffer, lastSeekWasLocalBuffered) {
        if (!isExoBuffering || state.isCompleted) {
            showDelayedExoBuffering = false
        } else if (isWaitingForSeekBuffer) {
            showDelayedExoBuffering = true
        } else {
            delay(if (lastSeekWasLocalBuffered) 950L else 350L)
            showDelayedExoBuffering = isExoBuffering
        }
    }

    fun performMusicSeek(targetMsLong: Long) {
        val maxDur = if (durationMs > 0L) durationMs else (currentPosMs + 60_000L).coerceAtLeast(10_000L)
        val clampedMs = targetMsLong.coerceIn(0L, maxDur)
        currentPosMs = clampedMs
        seekSliderMs = clampedMs.toFloat()
        val targetFraction = if (maxDur > 0L) (clampedMs.toFloat() / maxDur.toFloat()).coerceIn(0f, 1f) else 0f
        val insideDiskBuffer = state.isCompleted ||
            orchestrator.isSeekTargetBufferedOnDisk(itemId, targetFraction)
        lastSeekWasLocalBuffered = insideDiskBuffer
        if (!insideDiskBuffer) {
            latestOnSeekRequest(targetFraction)
            isWaitingForSeekBuffer = true
        } else {
            isWaitingForSeekBuffer = false
        }
        playerErrorNote = null
        exoPlayer.seekTo(clampedMs)
        exoPlayer.playWhenReady = true
    }

    LaunchedEffect(state.coverFile?.absolutePath) {
        val f = state.coverFile
        if (f != null) {
            val decoded = withContext(Dispatchers.IO) {
                if (f.exists() && f.length() > 0L) {
                    runCatching { BitmapFactory.decodeFile(f.absolutePath)?.asImageBitmap() }.getOrNull()
                } else null
            }
            if (decoded != null) {
                coverBitmap = decoded
            }
        }
    }

    DisposableEffect(exoPlayer, if (isManagedByBackgroundEngine) "shared" else itemId) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        isExoBuffering = true
                        isPlaying = resolveExoEffectivePlaying(exoPlayer)
                    }
                    Player.STATE_READY -> {
                        isExoBuffering = false
                        isWaitingForSeekBuffer = false
                        lastSeekWasLocalBuffered = false
                        hasPlayerError = false
                        playerErrorNote = null
                        val d = exoPlayer.duration.coerceAtLeast(0L)
                        val resolvedDur = maxOf(d, state.audioDurationMs ?: 0L, initialDurationMs, durationMs)
                        if (resolvedDur > 0L) durationMs = resolvedDur
                        isPlaying = resolveExoEffectivePlaying(exoPlayer)
                    }
                    Player.STATE_ENDED -> {
                        isExoBuffering = false
                        isWaitingForSeekBuffer = false
                        isPlaying = false
                        if (durationMs > 0L) {
                            currentPosMs = durationMs
                            seekSliderMs = durationMs.toFloat()
                        }
                    }
                    Player.STATE_IDLE -> {
                        isExoBuffering = false
                        isPlaying = false
                    }
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                isPlaying = resolveExoEffectivePlaying(exoPlayer)
            }

            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing || resolveExoEffectivePlaying(exoPlayer)
            }

            override fun onPlayerError(error: PlaybackException) {
                hasPlayerError = true
                isExoBuffering = false
                isWaitingForSeekBuffer = false
                isPlaying = false
                playerErrorNote = "Gagal memuat stream audio; ketuk Putar untuk coba lagi"
            }
        }
        exoPlayer.addListener(listener)
        onDispose {
            runCatching { exoPlayer.removeListener(listener) }
            if (!isManagedByBackgroundEngine) {
                runCatching { orchestrator.cancelPreviewPreparation(itemId) }
                runCatching {
                    exoPlayer.playWhenReady = false
                    exoPlayer.stop()
                    exoPlayer.release()
                }
            }
        }
    }

    LaunchedEffect(itemId, mediaUri, isManagedByBackgroundEngine) {
        if (!isManagedByBackgroundEngine && mediaUri != null && boundUri != mediaUri) {
            boundUri = mediaUri
            hasPlayerError = false
            playerErrorNote = null
            isExoBuffering = !state.isCompleted
            exoPlayer.setMediaItem(MediaItem.fromUri(mediaUri))
            exoPlayer.prepare()
            exoPlayer.playWhenReady = true
        }
    }

    LaunchedEffect(exoPlayer, itemId, isUserSeeking) {
        while (isActive) {
            val playingNow = resolveExoEffectivePlaying(exoPlayer)
            if (!isUserSeeking) {
                val dur = exoPlayer.duration.coerceAtLeast(0L)
                val resolvedDur = maxOf(dur, state.audioDurationMs ?: 0L, initialDurationMs, durationMs)
                if (resolvedDur > 0L && resolvedDur != durationMs) durationMs = resolvedDur
                val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
                val clampedPos = if (durationMs > 0L) pos.coerceAtMost(durationMs) else pos
                if (clampedPos != currentPosMs) {
                    currentPosMs = clampedPos
                    seekSliderMs = clampedPos.toFloat()
                }
                val bufPos = exoPlayer.bufferedPosition.coerceAtLeast(0L)
                if (bufPos != exoBufferedMs) {
                    exoBufferedMs = bufPos
                }
                if (playingNow != isPlaying) {
                    isPlaying = playingNow
                }
            }
            delay(if (playingNow || isExoBuffering) 200L else 450L)
        }
    }

    var seekSyncVersion by remember(itemId) { mutableIntStateOf(0) }
    val performSeekAndBump: (Long) -> Unit = { targetMs ->
        performMusicSeek(targetMs)
        seekSyncVersion++
    }

    val lyricLines = remember(state.audioLyrics) {
        BackupMediaMetadataHelper.parseLyricsLines(state.audioLyrics)
    }
    val hasLyrics = lyricLines.isNotEmpty()
    val hasSyncedLyrics = remember(lyricLines) {
        lyricLines.any { it.timestampMs != null }
    }
    var showLyrics by remember(itemId) { mutableStateOf(true) }
    val displayTitle = remember(state.audioTitle, state.item.displayName) {
        state.audioTitle ?: state.item.displayName.substringBeforeLast('.').ifBlank { state.item.displayName }
    }
    val artistAlbumLine = remember(state.audioArtist, state.audioAlbum) {
        buildString {
            val artist = state.audioArtist?.takeIf { it.isNotBlank() } ?: "Artis Tidak Diketahui"
            append(artist)
            state.audioAlbum?.takeIf { it.isNotBlank() }?.let { alb ->
                append(" • ")
                append(alb)
            }
        }
    }
    val showBuffering = mediaUri == null || state.isBuffering || (!state.isCompleted && (showDelayedExoBuffering || isWaitingForSeekBuffer))
    val bufferedSecTarget = state.requiredBufferSeconds.coerceAtLeast(5)
    val bufferedSecCurrent = state.bufferedDurationSeconds.coerceAtMost(bufferedSecTarget)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("in_app_music_player"),
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        // Area Atas + Lirik menggunakan Box berbobot tetap agar perpindahan sampul <-> lirik 60fps tanpa relayout LazyColumn!
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            // Mode A: Tampilan Sampul Besar (saat tidak ada lirik atau lirik disembunyikan)
            androidx.compose.animation.AnimatedVisibility(
                visible = !(hasLyrics && showLyrics),
                enter = fadeIn(animationSpec = tween(180)),
                exit = fadeOut(animationSpec = tween(140)),
                modifier = Modifier.fillMaxSize()
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(RoundedCornerShape(18.dp))
                        .background(panelBrush)
                        .border(1.dp, panelBorderColor, RoundedCornerShape(18.dp))
                        .padding(16.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        MusicArtworkBox(
                            coverBitmap = coverBitmap,
                            displayName = state.item.displayName,
                            badgeText = descriptor.badgeText,
                            coverSize = 104.dp,
                            compact = false,
                            accentCyan = animatedAccent
                        )

                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.Center
                        ) {
                            Text(
                                text = displayTitle,
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                color = glass.textPrimary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.testTag("text_music_title")
                            )
                            Spacer(modifier = Modifier.height(3.dp))
                            Text(
                                text = artistAlbumLine,
                                style = MaterialTheme.typography.bodySmall,
                                color = glass.textSecondary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.testTag("text_music_artist_album")
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Box(modifier = Modifier.weight(1f, fill = false)) {
                                    LiquidStatusPill(
                                        text = "${descriptor.badgeText} • ExoPlayer",
                                        color = animatedAccent,
                                        icon = Icons.Default.AudioFile,
                                        compact = true
                                    )
                                }
                                if (hasLyrics) {
                                    MusicLyricsToggleChip(
                                        showLyrics = false,
                                        accentColor = animatedAccent,
                                        onToggle = { showLyrics = true }
                                    )
                                }
                            }
                            if (showBuffering && !hasPlayerError) {
                                Spacer(modifier = Modifier.height(6.dp))
                                MusicBufferingLine(
                                    curSec = bufferedSecCurrent,
                                    targetSec = bufferedSecTarget
                                )
                            } else if (playerErrorNote != null) {
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = playerErrorNote ?: "",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = glass.statusError,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }

            // Mode B: Header Ringkas + Panel Lirik Per Kata (transisi pure alpha + translationY, tanpa shrink/expand LazyColumn)
            androidx.compose.animation.AnimatedVisibility(
                visible = hasLyrics && showLyrics,
                enter = fadeIn(animationSpec = tween(180)) +
                    slideInVertically(animationSpec = tween(200)) { fullHeight -> fullHeight / 16 },
                exit = fadeOut(animationSpec = tween(140)) +
                    slideOutVertically(animationSpec = tween(150)) { fullHeight -> fullHeight / 16 },
                modifier = Modifier.fillMaxSize()
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp))
                            .background(panelBrush)
                            .border(1.dp, panelBorderColor, RoundedCornerShape(18.dp))
                            .padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        MusicArtworkBox(
                            coverBitmap = coverBitmap,
                            displayName = state.item.displayName,
                            badgeText = descriptor.badgeText,
                            coverSize = 62.dp,
                            compact = true,
                            accentCyan = animatedAccent
                        )

                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.Center
                        ) {
                            Text(
                                text = displayTitle,
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                color = glass.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.testTag("text_music_title")
                            )
                            Text(
                                text = artistAlbumLine,
                                style = MaterialTheme.typography.bodySmall,
                                color = glass.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.testTag("text_music_artist_album")
                            )
                            Spacer(modifier = Modifier.height(5.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Box(modifier = Modifier.weight(1f, fill = false)) {
                                    LiquidStatusPill(
                                        text = "${descriptor.badgeText} • ExoPlayer",
                                        color = animatedAccent,
                                        icon = Icons.Default.AudioFile,
                                        compact = true
                                    )
                                }
                                MusicLyricsToggleChip(
                                    showLyrics = true,
                                    accentColor = animatedAccent,
                                    onToggle = { showLyrics = false }
                                )
                            }
                            if (showBuffering && !hasPlayerError) {
                                Spacer(modifier = Modifier.height(4.dp))
                                MusicBufferingLine(
                                    curSec = bufferedSecCurrent,
                                    targetSec = bufferedSecTarget
                                )
                            } else if (playerErrorNote != null) {
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = playerErrorNote ?: "",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = glass.statusError,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    MusicLyricsPanel(
                        itemId = itemId,
                        lyricLines = lyricLines,
                        hasSyncedLyrics = hasSyncedLyrics,
                        exoPlayer = exoPlayer,
                        isPlaying = effectiveIsPlaying,
                        isUserSeeking = isUserSeeking,
                        fallbackPosMs = if (isUserSeeking) seekSliderMs.toLong() else currentPosMs,
                        durationMs = durationMs,
                        seekSyncVersion = seekSyncVersion,
                        onLineClickSeek = performSeekAndBump,
                        panelBrush = panelBrush,
                        panelBorderColor = panelBorderColor,
                        panelAccentColor = animatedAccent,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Panel Kontrol Musik (mengubah gradasi panel dinamis sesuai sampul album lagu aktif)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(panelBrush)
                .border(1.dp, panelBorderColor, RoundedCornerShape(18.dp))
                .padding(horizontal = 10.dp, vertical = 10.dp)
                .testTag("music_controls_bar")
        ) {
            val effectivePosMs = if (isUserSeeking) seekSliderMs.toLong() else currentPosMs
            val sliderMax = if (durationMs > 0L) durationMs.toFloat() else 0f

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = formatMediaDurationMinutes(effectivePosMs, durationMs),
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                    color = animatedAccent,
                    modifier = Modifier.testTag("text_music_time_progress")
                )
                val statusLabel = when {
                    hasPlayerError -> "Gagal Memuat"
                    effectiveIsPlaying && isExoBuffering -> "Memuat Buffer..."
                    effectiveIsPlaying -> "Sedang Memutar"
                    showBuffering -> "Buffering (${(effectiveBufferedFraction * 100).toInt()}%)"
                    else -> "Dijeda"
                }
                Text(
                    text = statusLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (hasPlayerError) glass.statusError else glass.textSecondary,
                    modifier = Modifier.testTag("text_music_play_state")
                )
            }

            BufferedSeekBarWithGrayShadow(
                currentValue = if (isUserSeeking) seekSliderMs else currentPosMs.toFloat(),
                maxValue = sliderMax,
                bufferedFraction = effectiveBufferedFraction,
                onValueChange = { newValue ->
                    isUserSeeking = true
                    seekSliderMs = newValue
                    currentPosMs = newValue.toLong()
                },
                onValueChangeFinished = {
                    val targetMs = seekSliderMs.toLong().coerceAtLeast(0L)
                    isUserSeeking = false
                    performSeekAndBump(targetMs)
                },
                sliderTestTag = "slider_music_seek",
                bufferedBarTestTag = "music_buffered_progress_bar",
                accentColor = animatedAccent
            )

            if (queuePositionLabel != null || onToggleAutoAdvance != null || onToggleShuffle != null || onStopPlayback != null) {
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (queuePositionLabel != null || onToggleAutoAdvance != null) {
                        val queueText = buildString {
                            queuePositionLabel?.let {
                                append("Lagu ")
                                append(it)
                                append(" • ")
                            }
                            append(if (autoAdvanceEnabled) "Otomatis" else "Sekali")
                        }
                        val neutralChipBg = if (glass.isDark) Color(0x28FFFFFF) else Color.Black.copy(alpha = 0.06f)
                        val neutralChipBorder = if (glass.isDark) Color(0x28FFFFFF) else Color.Black.copy(alpha = 0.12f)
                        Row(
                            modifier = Modifier
                                .weight(1f, fill = false)
                                .clip(RoundedCornerShape(50))
                                .background(
                                    if (autoAdvanceEnabled) animatedAccent.copy(alpha = if (glass.isDark) 0.16f else 0.12f)
                                    else neutralChipBg
                                )
                                .border(
                                    1.dp,
                                    if (autoAdvanceEnabled) animatedAccent.copy(alpha = if (glass.isDark) 0.38f else 0.32f)
                                    else neutralChipBorder,
                                    RoundedCornerShape(50)
                                )
                                .clickable(enabled = onToggleAutoAdvance != null) {
                                    onToggleAutoAdvance?.invoke()
                                }
                                .testTag("chip_music_queue_status")
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Repeat,
                                contentDescription = null,
                                tint = if (autoAdvanceEnabled) animatedAccent else glass.textSecondary,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = queueText,
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = if (autoAdvanceEnabled) animatedAccent else glass.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    } else {
                        Spacer(modifier = Modifier.weight(1f))
                    }

                    if (onToggleShuffle != null) {
                        val shuffleIdleBg = if (glass.isDark) Color(0x20FFFFFF) else Color.Black.copy(alpha = 0.06f)
                        val shuffleIdleBorder = if (glass.isDark) Color(0x2EFFFFFF) else Color.Black.copy(alpha = 0.12f)
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(
                                    if (shuffleEnabled) animatedAccent.copy(alpha = if (glass.isDark) 0.22f else 0.15f)
                                    else shuffleIdleBg
                                )
                                .border(
                                    1.dp,
                                    if (shuffleEnabled) animatedAccent.copy(alpha = if (glass.isDark) 0.55f else 0.42f)
                                    else shuffleIdleBorder,
                                    RoundedCornerShape(50)
                                )
                                .clickable { onToggleShuffle() }
                                .testTag("btn_music_shuffle")
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Shuffle,
                                contentDescription = "Putar acak",
                                tint = if (shuffleEnabled) animatedAccent else glass.textSecondary,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = "Acak",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = if (shuffleEnabled) animatedAccent else glass.textSecondary,
                                maxLines = 1
                            )
                        }
                    }

                    if (onStopPlayback != null) {
                        val stopTint = if (glass.isDark) Color(0xFFFCA5A5) else glass.statusError
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(if (glass.isDark) Color(0x26EF4444) else glass.statusError.copy(alpha = 0.11f))
                                .border(
                                    1.dp,
                                    if (glass.isDark) Color(0x55EF4444) else glass.statusError.copy(alpha = 0.34f),
                                    RoundedCornerShape(50)
                                )
                                .clickable { onStopPlayback() }
                                .testTag("btn_music_stop_playback")
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Stop,
                                contentDescription = "Hentikan pemutar musik",
                                tint = stopTint,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = "Hentikan",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = stopTint,
                                maxLines = 1
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            val circleActiveBg = if (glass.isDark) Color(0x22FFFFFF) else Color.Black.copy(alpha = 0.07f)
            val circleSecondaryBg = if (glass.isDark) Color(0x18FFFFFF) else Color.Black.copy(alpha = 0.06f)
            val circleDisabledBg = if (glass.isDark) Color(0x0DFFFFFF) else Color.Black.copy(alpha = 0.03f)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (onPreviousTrack != null) {
                    IconButton(
                        onClick = { onPreviousTrack() },
                        enabled = hasPreviousTrack,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .clip(CircleShape)
                            .background(if (hasPreviousTrack) circleActiveBg else circleDisabledBg)
                            .testTag("btn_music_previous_track")
                    ) {
                        Icon(
                            imageVector = Icons.Default.SkipPrevious,
                            contentDescription = "Lagu sebelumnya",
                            tint = if (hasPreviousTrack) glass.textPrimary else glass.textSecondary.copy(alpha = 0.35f)
                        )
                    }
                }

                IconButton(
                    onClick = {
                        val target = (currentPosMs - 10_000L).coerceAtLeast(0L)
                        performSeekAndBump(target)
                    },
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(CircleShape)
                        .background(circleSecondaryBg)
                        .testTag("btn_music_rewind_10s")
                ) {
                    Icon(
                        imageVector = Icons.Default.Replay10,
                        contentDescription = "-10 dtk",
                        tint = glass.textPrimary
                    )
                }

                val playButtonSecondStop = if (activePalette.isFromCover) {
                    val stopEnd = if (glass.isDark) {
                        Color(activePalette.notificationColorArgb)
                    } else {
                        lerp(animatedAccent, Color.Black, 0.28f)
                    }
                    lerp(animatedAccent, stopEnd, 0.28f)
                } else {
                    lerp(animatedAccent, glass.accentViolet, 0.45f)
                }
                val playButtonIconTint = if (animatedAccent.luminance() > 0.34f) {
                    Color(0xFF0A0F18)
                } else {
                    Color(0xFFF8FAFC)
                }
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(56.dp)
                        .clip(CircleShape)
                        .background(
                            Brush.linearGradient(
                                colors = listOf(
                                    animatedAccent,
                                    playButtonSecondStop
                                )
                            )
                        )
                        .border(
                            width = 1.dp,
                            color = animatedAccent.copy(alpha = 0.65f),
                            shape = CircleShape
                        )
                        .clickable {
                            if (isManagedByBackgroundEngine && onTogglePlayPause != null) {
                                onTogglePlayPause()
                            } else if (resolveExoEffectivePlaying(exoPlayer)) {
                                exoPlayer.pause()
                            } else if (mediaUri != null) {
                                if (hasPlayerError) {
                                    hasPlayerError = false
                                    playerErrorNote = null
                                    exoPlayer.prepare()
                                } else if (exoPlayer.playbackState == Player.STATE_ENDED ||
                                    (durationMs > 0L && currentPosMs >= durationMs - 300L)
                                ) {
                                    exoPlayer.seekTo(0L)
                                    currentPosMs = 0L
                                    seekSliderMs = 0f
                                    seekSyncVersion++
                                }
                                exoPlayer.play()
                            }
                        }
                        .testTag("btn_music_play_pause")
                ) {
                    Icon(
                        imageVector = if (effectiveIsPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                        contentDescription = if (effectiveIsPlaying) "Pause" else "Putar",
                        tint = playButtonIconTint,
                        modifier = Modifier.size(28.dp)
                    )
                }

                IconButton(
                    onClick = {
                        val maxDur = if (durationMs > 0L) durationMs else (currentPosMs + 60_000L)
                        val target = (currentPosMs + 10_000L).coerceAtMost(maxDur)
                        performSeekAndBump(target)
                    },
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(CircleShape)
                        .background(circleSecondaryBg)
                        .testTag("btn_music_forward_10s")
                ) {
                    Icon(
                        imageVector = Icons.Default.Forward10,
                        contentDescription = "+10 dtk",
                        tint = glass.textPrimary
                    )
                }

                if (onNextTrack != null) {
                    IconButton(
                        onClick = { onNextTrack() },
                        enabled = hasNextTrack,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .clip(CircleShape)
                            .background(if (hasNextTrack) circleActiveBg else circleDisabledBg)
                            .testTag("btn_music_next_track")
                    ) {
                        Icon(
                            imageVector = Icons.Default.SkipNext,
                            contentDescription = "Lagu berikutnya",
                            tint = if (hasNextTrack) glass.textPrimary else glass.textSecondary.copy(alpha = 0.35f)
                        )
                    }
                }
            }
        }
    }
}

/**
 * Bilah pemutar musik mini yang melayang di atas navigasi bawah ketika dialog pemutar ditutup,
 * sehingga pengguna dapat terus mendengarkan di latar belakang, mengganti lagu, atau membuka kembali lirik.
 */
@Composable
fun LiquidMusicMiniPlayerBar(
    musicState: BackgroundMusicState,
    onOpenPlayer: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onNextTrack: () -> Unit,
    onStopPlayback: () -> Unit,
    modifier: Modifier = Modifier
) {
    val activeItem = musicState.activeItem ?: return
    val preview = musicState.previewState
    val glass = LocalLiquidGlassColors.current
    val coverFile = preview?.coverFile
    var coverBitmap by remember(activeItem.id, coverFile?.absolutePath) {
        mutableStateOf<ImageBitmap?>(null)
    }

    LaunchedEffect(activeItem.id, coverFile?.absolutePath) {
        if (coverFile != null) {
            val decoded = withContext(Dispatchers.IO) {
                if (coverFile.exists() && coverFile.length() > 0L) {
                    runCatching { BitmapFactory.decodeFile(coverFile.absolutePath)?.asImageBitmap() }.getOrNull()
                } else null
            }
            if (decoded != null) {
                coverBitmap = decoded
            }
        }
    }

    val title = preview?.audioTitle?.takeIf { it.isNotBlank() }
        ?: activeItem.displayName.substringBeforeLast('.').ifBlank { activeItem.displayName }
    val subtitle = buildString {
        val artist = preview?.audioArtist?.takeIf { it.isNotBlank() }
        when {
            musicState.errorMessage != null -> append("Gagal memuat")
            musicState.isBuffering || musicState.isPreparing -> append("Menyiapkan audio...")
            artist != null -> append(artist)
            else -> append("Pemutar Musik Latar Belakang")
        }
        musicState.queuePositionLabel?.let {
            append(" • ")
            append(it)
        }
    }
    val progressFraction = if (musicState.durationMs > 0L) {
        (musicState.positionMs.toFloat() / musicState.durationMs.toFloat()).coerceIn(0f, 1f)
    } else 0f

    val coverPalette = musicState.coverPalette
    val resolvedMiniUi = CoverColorExtractor.resolveForTheme(
        palette = coverPalette,
        isDark = glass.isDark,
        defaultAccentArgb = glass.accentCyan.toArgb(),
        defaultPanelTopArgb = glass.dockSurface.toArgb(),
        defaultPanelBottomArgb = glass.dockSurface.toArgb(),
        defaultBackdropTopArgb = glass.bgTop.toArgb(),
        defaultBackdropBottomArgb = glass.bgBottom.toArgb()
    )
    val animatedMiniBg by animateColorAsState(
        targetValue = if (coverPalette.isFromCover) {
            lerp(
                glass.dockSurface.copy(alpha = 0.96f),
                Color(resolvedMiniUi.panelTopArgb),
                if (glass.isDark) 0.44f else 0.58f
            )
        } else {
            glass.dockSurface.copy(alpha = 0.96f)
        },
        animationSpec = tween(durationMillis = 420),
        label = "mini_player_bg"
    )
    val animatedMiniAccent by animateColorAsState(
        targetValue = Color(resolvedMiniUi.accentArgb),
        animationSpec = tween(durationMillis = 420),
        label = "mini_player_accent"
    )
    val miniBorderColor = if (coverPalette.isFromCover) {
        animatedMiniAccent.copy(alpha = if (glass.isDark) 0.38f else 0.32f)
    } else if (glass.isDark) {
        glass.glassBorderTop
    } else {
        glass.fieldBorder
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(animatedMiniBg)
            .border(1.dp, miniBorderColor, RoundedCornerShape(20.dp))
            .testTag("music_mini_player_container")
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(2.5.dp)
                .background(if (glass.isDark) Color(0x22FFFFFF) else Color.Black.copy(alpha = 0.08f))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(progressFraction)
                    .fillMaxHeight()
                    .background(animatedMiniAccent)
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 10.dp, end = 4.dp, top = 5.dp, bottom = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .minimumInteractiveComponentSize()
                    .clip(RoundedCornerShape(14.dp))
                    .clickable { onOpenPlayer() }
                    .testTag("music_mini_player_bar")
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(animatedMiniAccent.copy(alpha = 0.16f))
                        .border(1.dp, animatedMiniAccent.copy(alpha = 0.40f), RoundedCornerShape(12.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    val bmp = coverBitmap
                    if (bmp != null) {
                        Image(
                            bitmap = bmp,
                            contentDescription = "Sampul $title",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Default.MusicNote,
                            contentDescription = null,
                            tint = animatedMiniAccent,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                        color = glass.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("text_mini_player_title")
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (musicState.errorMessage != null) glass.statusError else glass.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("text_mini_player_subtitle")
                    )
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = onTogglePlayPause,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("btn_mini_player_play_pause")
                ) {
                    Icon(
                        imageVector = if (musicState.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                        contentDescription = if (musicState.isPlaying) "Jeda musik" else "Putar musik",
                        tint = animatedMiniAccent
                    )
                }

                IconButton(
                    onClick = onNextTrack,
                    enabled = musicState.hasNext,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("btn_mini_player_next")
                ) {
                    Icon(
                        imageVector = Icons.Default.SkipNext,
                        contentDescription = "Lagu berikutnya",
                        tint = if (musicState.hasNext) glass.textPrimary else glass.textSecondary.copy(alpha = 0.35f)
                    )
                }

                IconButton(
                    onClick = onStopPlayback,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("btn_mini_player_stop")
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Hentikan pemutar musik",
                        tint = glass.textSecondary
                    )
                }
            }
        }
    }
}

@Composable
private fun MusicArtworkBox(
    coverBitmap: ImageBitmap?,
    displayName: String,
    badgeText: String,
    coverSize: Dp,
    compact: Boolean,
    accentCyan: Color
) {
    val glass = LocalLiquidGlassColors.current
    val fallbackBgColors = if (glass.isDark) {
        listOf(Color(0xFF1A1C2E), Color(0xFF2D1B4E), Color(0xFF0F2027))
    } else {
        listOf(accentCyan.copy(alpha = 0.14f), glass.glassSurfaceElevated, accentCyan.copy(alpha = 0.08f))
    }
    Box(
        modifier = Modifier
            .size(coverSize)
            .clip(RoundedCornerShape(if (compact) 14.dp else 18.dp))
            .background(Brush.linearGradient(colors = fallbackBgColors))
            .border(1.5.dp, accentCyan.copy(alpha = if (glass.isDark) 0.65f else 0.45f), RoundedCornerShape(if (compact) 14.dp else 18.dp))
            .testTag("in_app_music_cover"),
        contentAlignment = Alignment.Center
    ) {
        if (coverBitmap != null) {
            Image(
                bitmap = coverBitmap,
                contentDescription = "Sampul Musik $displayName",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
                modifier = Modifier.padding(4.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(if (compact) 28.dp else 44.dp)
                        .clip(CircleShape)
                        .background(accentCyan.copy(alpha = 0.18f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.AudioFile,
                        contentDescription = "Sampul Musik",
                        tint = accentCyan,
                        modifier = Modifier.size(if (compact) 16.dp else 26.dp)
                    )
                }
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = badgeText,
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                    color = accentCyan,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun MusicLyricsToggleChip(
    showLyrics: Boolean,
    accentColor: Color,
    onToggle: () -> Unit
) {
    val glass = LocalLiquidGlassColors.current
    val chipBg = if (showLyrics) {
        accentColor.copy(alpha = if (glass.isDark) 0.20f else 0.14f)
    } else {
        accentColor.copy(alpha = if (glass.isDark) 0.10f else 0.08f)
    }
    val chipBorder = accentColor.copy(
        alpha = if (showLyrics) (if (glass.isDark) 0.48f else 0.38f) else (if (glass.isDark) 0.28f else 0.24f)
    )
    val contentTint = if (showLyrics) accentColor else glass.textPrimary
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(chipBg)
            .border(width = 1.dp, color = chipBorder, shape = RoundedCornerShape(50))
            .clickable(onClick = onToggle)
            .padding(horizontal = 8.dp, vertical = 4.dp)
            .testTag("btn_toggle_music_lyrics"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Icon(
            imageVector = Icons.Default.Lyrics,
            contentDescription = if (showLyrics) "Sembunyikan Lirik" else "Tampilkan Lirik",
            tint = accentColor,
            modifier = Modifier.size(12.dp)
        )
        Text(
            text = "Lirik",
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
            color = contentTint,
            maxLines = 1
        )
        Icon(
            imageVector = if (showLyrics) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
            contentDescription = null,
            tint = accentColor,
            modifier = Modifier.size(12.dp)
        )
    }
}

@Composable
private fun MusicBufferingLine(
    curSec: Int,
    targetSec: Int
) {
    val glass = LocalLiquidGlassColors.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.testTag("music_inline_buffering_indicator")
    ) {
        CircularProgressIndicator(
            color = glass.accentCyan,
            strokeWidth = 2.dp,
            modifier = Modifier.size(14.dp)
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = "Buffering musik ($curSec/${targetSec} dtk) • Otomatis putar",
            style = MaterialTheme.typography.labelSmall,
            color = glass.accentCyan,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun MusicLyricsPanel(
    itemId: String,
    lyricLines: List<AudioLyricLine>,
    hasSyncedLyrics: Boolean,
    exoPlayer: ExoPlayer,
    isPlaying: Boolean,
    isUserSeeking: Boolean = false,
    fallbackPosMs: Long,
    durationMs: Long = 0L,
    seekSyncVersion: Int,
    onLineClickSeek: (Long) -> Unit,
    panelBrush: Brush? = null,
    panelBorderColor: Color? = null,
    panelAccentColor: Color? = null,
    modifier: Modifier = Modifier
) {
    val glass = LocalLiquidGlassColors.current
    // Warna aktif mengikuti aksen sampul lagu atau biru cyan terang (LiquidElectricCyan)
    val lyricCyan = panelAccentColor ?: if (glass.isDark) glass.accentCyan else LiquidElectricCyan
    val lyricsListState = rememberLazyListState()
    val isUserDraggingLyrics by lyricsListState.interactionSource.collectIsDraggedAsState()
    var isUserTouchingLyrics by remember(itemId) { mutableStateOf(false) }
    val isUserManuallyControlling = isUserTouchingLyrics || isUserDraggingLyrics
    val lyricClockMsState = remember(itemId) { mutableLongStateOf(fallbackPosMs) }
    val lyricClockExactMsState = remember(itemId) { mutableDoubleStateOf(fallbackPosMs.toDouble()) }

    // Dengarkan loncatan posisi / play-pause ExoPlayer langsung tanpa delay polling 200-450ms
    DisposableEffect(exoPlayer, itemId, hasSyncedLyrics) {
        if (!hasSyncedLyrics) {
            onDispose { }
        } else {
            val syncListener = object : Player.Listener {
                override fun onPositionDiscontinuity(
                    oldPosition: Player.PositionInfo,
                    newPosition: Player.PositionInfo,
                    reason: Int
                ) {
                    val p = exoPlayer.currentPosition.coerceAtLeast(0L)
                    lyricClockExactMsState.doubleValue = p.toDouble()
                    lyricClockMsState.longValue = p
                }

                override fun onIsPlayingChanged(playing: Boolean) {
                    val p = exoPlayer.currentPosition.coerceAtLeast(0L)
                    if (p > 0L || playing) {
                        lyricClockExactMsState.doubleValue = p.toDouble()
                        lyricClockMsState.longValue = p
                    }
                }
            }
            exoPlayer.addListener(syncListener)
            onDispose {
                exoPlayer.removeListener(syncListener)
            }
        }
    }

    // Saat dijeda atau user menggeser seekbar, sinkronkan posisi lirik seketika
    LaunchedEffect(itemId, fallbackPosMs, isUserSeeking, seekSyncVersion, isPlaying) {
        if (!hasSyncedLyrics) return@LaunchedEffect
        if (isUserSeeking || !isPlaying) {
            val exoPos = exoPlayer.currentPosition.coerceAtLeast(0L)
            val synced = if (isUserSeeking || fallbackPosMs > 0L || exoPos <= 0L) fallbackPosMs else exoPos
            lyricClockExactMsState.doubleValue = synced.toDouble()
            lyricClockMsState.longValue = synced
        }
    }

    // Jam vsync sub-milidetik dengan phase-lock halus agar sapuan word-by-word 60/90/120fps tidak tersendat oleh interval tick AudioTrack ExoPlayer
    LaunchedEffect(itemId, seekSyncVersion, isPlaying, isUserSeeking) {
        if (!hasSyncedLyrics || isUserSeeking) return@LaunchedEffect
        val initialExoPos = exoPlayer.currentPosition.coerceAtLeast(0L)
        val startMs = if (initialExoPos > 0L) initialExoPos else fallbackPosMs
        lyricClockExactMsState.doubleValue = startMs.toDouble()
        lyricClockMsState.longValue = startMs

        if (!isPlaying) return@LaunchedEffect

        var lastFrameNanos = 0L
        while (isActive && isPlaying) {
            withFrameNanos { frameNanos ->
                val exoPos = exoPlayer.currentPosition.coerceAtLeast(0L)
                val speed = exoPlayer.playbackParameters.speed.coerceIn(0.25f, 3.0f)
                val actPlaying = exoPlayer.isPlaying
                val deltaNanos = if (lastFrameNanos > 0L && frameNanos > lastFrameNanos) {
                    frameNanos - lastFrameNanos
                } else {
                    0L
                }
                lastFrameNanos = frameNanos

                val nextExact = advanceSmoothLyricExactClockMs(
                    exoPosMs = exoPos,
                    prevExactMs = lyricClockExactMsState.doubleValue,
                    frameDeltaNanos = deltaNanos,
                    playbackSpeed = speed,
                    isExoActivelyPlaying = actPlaying
                )
                lyricClockExactMsState.doubleValue = nextExact
                val roundedMs = nextExact.toLong()
                if (roundedMs != lyricClockMsState.longValue) {
                    lyricClockMsState.longValue = roundedMs
                }
            }
        }
    }

    val lyricPhase by remember(lyricLines, hasSyncedLyrics, durationMs) {
        derivedStateOf {
            if (!hasSyncedLyrics) {
                LyricPlaybackPhase(activeLineIndex = -1)
            } else {
                resolveLyricPlaybackPhase(
                    lyricLines = lyricLines,
                    posMs = lyricClockMsState.longValue,
                    durationMs = durationMs
                )
            }
        }
    }
    val activeLyricIndex = lyricPhase.activeLineIndex
    val scrollAnchorIndex = when {
        lyricPhase.instrumentalGap != null && lyricPhase.gapInsertBeforeLineIndex in 0 until lyricLines.size ->
            (lyricPhase.gapInsertBeforeLineIndex - 1).coerceAtLeast(0)
        lyricPhase.instrumentalGap != null ->
            (lyricLines.size - 1).coerceAtLeast(0)
        activeLyricIndex >= 0 -> (activeLyricIndex - 1).coerceAtLeast(0)
        else -> -1
    }

    // Hanya jalankan animateScrollToItem saat pergantian baris aktif/jeda instrumen & batalkan jika user menyentuh layar
    LaunchedEffect(scrollAnchorIndex, hasSyncedLyrics) {
        if (!hasSyncedLyrics || scrollAnchorIndex < 0) return@LaunchedEffect
        if (isUserManuallyControlling) return@LaunchedEffect
        if (lyricsListState.isScrollInProgress && isUserTouchingLyrics) return@LaunchedEffect
        coroutineScope {
            val scrollJob = launch {
                runCatching {
                    lyricsListState.animateScrollToItem(
                        index = scrollAnchorIndex
                    )
                }
            }
            val touchWatcherJob = launch {
                snapshotFlow { isUserManuallyControlling }.first { it }
                scrollJob.cancel()
            }
            scrollJob.join()
            touchWatcherJob.cancel()
        }
    }

    // Ukuran 18.sp sedikit lebih besar & nyaman dibaca, namun identik antara aktif/non-aktif agar tidak melompat atau pecah
    val activeLyricStyle = MaterialTheme.typography.bodyLarge.copy(
        fontSize = 18.sp,
        lineHeight = 26.sp,
        fontWeight = FontWeight.Bold
    )
    val inactiveLyricStyle = MaterialTheme.typography.bodyLarge.copy(
        fontSize = 18.sp,
        lineHeight = 26.sp,
        fontWeight = FontWeight.Medium
    )

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(18.dp))
            .let { mod ->
                if (panelBrush != null) mod.background(panelBrush)
                else mod.background(if (glass.isDark) Color(0x99061224) else glass.glassSurfaceElevated)
            }
            .border(
                1.dp,
                panelBorderColor ?: if (glass.isDark) glass.glassBorderTop else glass.fieldBorder,
                RoundedCornerShape(18.dp)
            )
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .testTag("music_lyrics_panel")
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Lyrics,
                    contentDescription = null,
                    tint = lyricCyan,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = if (hasSyncedLyrics) "Lirik Tersinkron" else "Lirik Lagu",
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                    color = lyricCyan,
                    maxLines = 1
                )
            }
            if (hasSyncedLyrics) {
                Text(
                    text = "Ketuk baris untuk lompat",
                    style = MaterialTheme.typography.labelSmall,
                    color = glass.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.End,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Banner gelombang musik terpasang di atas daftar lirik agar indeks baris tidak bergeser & tidak pernah delay/tumpang-tindih saat pindah ke vokal
        AnimatedVisibility(
            visible = lyricPhase.instrumentalGap != null,
            enter = fadeIn(animationSpec = tween(110)) + expandVertically(animationSpec = tween(130)),
            exit = fadeOut(animationSpec = tween(90)) + shrinkVertically(animationSpec = tween(110))
        ) {
            val targetNextTs = lyricPhase.gapInsertBeforeLineIndex
                .takeIf { it in lyricLines.indices }
                ?.let { lyricLines[it].timestampMs }
            Column {
                InstrumentalInterludeRow(
                    gapKind = lyricPhase.instrumentalGap ?: InstrumentalGapKind.INTERLUDE,
                    progress = lyricPhase.gapProgress,
                    remainingGapMs = lyricPhase.remainingGapMs,
                    isPlaying = isPlaying,
                    accentCyan = lyricCyan,
                    onClick = targetNextTs?.let { ts -> { onLineClickSeek(ts) } }
                )
                Spacer(modifier = Modifier.height(6.dp))
            }
        }

        LazyColumn(
            state = lyricsListState,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .pointerInput(itemId) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            isUserTouchingLyrics = event.changes.any { it.pressed }
                        }
                    }
                },
            contentPadding = PaddingValues(vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            itemsIndexed(
                items = lyricLines,
                key = { index, line -> "${index}_${line.timestampMs ?: -1L}" },
                contentType = { _, line -> if (line.segments.isNotEmpty()) 1 else 0 }
            ) { index, line ->
                val isCueLine = isInstrumentalCueText(line.text)
                val isActive = index == activeLyricIndex
                val lineTimestamp = line.timestampMs
                val nextLineTimestamp = lyricLines.getOrNull(index + 1)?.timestampMs
                val animatedRowBg by animateColorAsState(
                    targetValue = when {
                        isActive && line.segments.isNotEmpty() -> lyricCyan.copy(alpha = 0.09f)
                        isActive -> lyricCyan.copy(alpha = 0.14f)
                        else -> Color.Transparent
                    },
                    animationSpec = tween(durationMillis = 110),
                    label = "lyric_row_bg"
                )
                val animatedTextColor by animateColorAsState(
                    targetValue = when {
                        isActive -> lyricCyan
                        hasSyncedLyrics -> glass.textSecondary.copy(alpha = 0.85f)
                        else -> glass.textPrimary.copy(alpha = 0.92f)
                    },
                    animationSpec = tween(durationMillis = 110),
                    label = "lyric_row_text_color"
                )

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(animatedRowBg)
                        .semantics { text = AnnotatedString(line.text) }
                        .then(
                            if (lineTimestamp != null) {
                                Modifier.clickable { onLineClickSeek(lineTimestamp) }
                            } else {
                                Modifier
                            }
                        )
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    if (isActive && line.segments.isNotEmpty()) {
                        ElrcKaraokeFlowRow(
                            line = line,
                            nextLineTimestampMs = nextLineTimestamp,
                            exactPosMsProvider = { lyricClockExactMsState.doubleValue },
                            activeCyan = lyricCyan,
                            lyricStyle = activeLyricStyle
                        )
                    } else {
                        Text(
                            text = if (isCueLine) "• ♪ •" else line.text,
                            style = if (isActive) activeLyricStyle else inactiveLyricStyle,
                            color = animatedTextColor,
                            textAlign = TextAlign.Start
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun InstrumentalInterludeRow(
    gapKind: InstrumentalGapKind,
    progress: Float,
    remainingGapMs: Long,
    isPlaying: Boolean,
    accentCyan: Color,
    onClick: (() -> Unit)?
) {
    val infiniteTransition = rememberInfiniteTransition(label = "instrumental_wave")
    val wavePhase by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = (2.0 * kotlin.math.PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1350, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "instrumental_wave_phase"
    )

    val labelText = when (gapKind) {
        InstrumentalGapKind.INTRO -> "Intro • Musik"
        InstrumentalGapKind.INTERLUDE -> "Instrumen • Musik"
        InstrumentalGapKind.OUTRO -> "Outro • Musik"
    }
    val remainingSec = ((remainingGapMs + 500L) / 1000L).coerceAtLeast(0L)
    val clampedProgress = progress.coerceIn(0f, 1f)

    val glass = LocalLiquidGlassColors.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(
                Brush.horizontalGradient(
                    colors = listOf(
                        accentCyan.copy(alpha = if (glass.isDark) 0.16f else 0.12f),
                        if (glass.isDark) Color(0x8808182E) else accentCyan.copy(alpha = 0.05f),
                        accentCyan.copy(alpha = 0.08f)
                    )
                )
            )
            .border(1.dp, accentCyan.copy(alpha = 0.36f), RoundedCornerShape(12.dp))
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 10.dp, vertical = 6.dp)
            .testTag("music_lyrics_instrumental_indicator")
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Canvas(
                modifier = Modifier
                    .width(36.dp)
                    .height(16.dp)
            ) {
                val barCount = 7
                val stepX = size.width / (barCount + 1)
                val centerY = size.height / 2f
                val maxHalfHeight = (size.height / 2f) - 1.5.dp.toPx()
                val minHalfHeight = 2.dp.toPx()
                val barStrokePx = 2.5.dp.toPx()

                for (i in 0 until barCount) {
                    val envelope = 1f - (kotlin.math.abs(i - (barCount - 1) / 2f) / 4.2f)
                    val oscillation = if (isPlaying) {
                        0.5f + 0.5f * kotlin.math.sin(wavePhase + i * 0.85f)
                    } else {
                        0.28f + 0.12f * ((i + 1) % 2)
                    }
                    val halfH = minHalfHeight + (maxHalfHeight - minHalfHeight) * oscillation * envelope.coerceIn(0.45f, 1f)
                    val x = stepX * (i + 1)
                    val alpha = if (isPlaying) 0.55f + 0.45f * oscillation else 0.50f
                    drawLine(
                        color = accentCyan.copy(alpha = alpha),
                        start = Offset(x, centerY - halfH),
                        end = Offset(x, centerY + halfH),
                        strokeWidth = barStrokePx,
                        cap = StrokeCap.Round
                    )
                }
            }

            Text(
                text = labelText,
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                color = accentCyan,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )

            val rightBadgeText = when {
                remainingSec >= 1L -> "${remainingSec} dtk"
                !isPlaying -> "Jeda"
                else -> null
            }
            if (rightBadgeText != null) {
                Text(
                    text = rightBadgeText,
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                    color = accentCyan.copy(alpha = 0.90f),
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(accentCyan.copy(alpha = 0.14f))
                        .padding(horizontal = 7.dp, vertical = 2.dp)
                )
            }
        }

        Spacer(modifier = Modifier.height(5.dp))

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(2.dp)
                .clip(RoundedCornerShape(50))
                .background(if (glass.isDark) Color.White.copy(alpha = 0.12f) else Color.Black.copy(alpha = 0.10f))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(clampedProgress.coerceIn(0.03f, 1f))
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(50))
                    .background(accentCyan.copy(alpha = 0.85f))
            )
        }
    }
}

@kotlin.OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ElrcKaraokeFlowRow(
    line: AudioLyricLine,
    nextLineTimestampMs: Long?,
    exactPosMsProvider: () -> Double,
    activeCyan: Color,
    lyricStyle: TextStyle
) {
    val glass = LocalLiquidGlassColors.current
    val resolvedTokens = remember(line, nextLineTimestampMs) {
        resolveElrcLineTokens(line, nextLineTimestampMs)
    }
    val wordGroups = remember(resolvedTokens) {
        groupElrcTokensByWord(resolvedTokens)
    }
    val upcomingColor = remember(glass.isDark, glass.textPrimary) {
        if (glass.isDark) Color.White.copy(alpha = 0.30f) else glass.textPrimary.copy(alpha = 0.36f)
    }

    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("elrc_active_line_flow_row"),
        horizontalArrangement = Arrangement.Start,
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        wordGroups.forEach { group ->
            if (group.size == 1) {
                ElrcSyllableToken(
                    token = group.first(),
                    exactPosMsProvider = exactPosMsProvider,
                    upcomingColor = upcomingColor,
                    activeColor = activeCyan,
                    baseTextStyle = lyricStyle
                )
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    group.forEach { token ->
                        ElrcSyllableToken(
                            token = token,
                            exactPosMsProvider = exactPosMsProvider,
                            upcomingColor = upcomingColor,
                            activeColor = activeCyan,
                            baseTextStyle = lyricStyle
                        )
                    }
                }
            }
        }
    }
}

internal fun buildKaraokeSweepBrush(
    wipeProgress: Float,
    tokenWidthPx: Float,
    activeColor: Color,
    upcomingColor: Color
): Brush {
    val p = wipeProgress.coerceIn(0f, 1f)
    if (p <= 0f) return Brush.horizontalGradient(listOf(upcomingColor, upcomingColor))
    if (p >= 1f) return Brush.horizontalGradient(listOf(activeColor, activeColor))
    if (tokenWidthPx <= 0f) {
        val stops = buildFeatheredGradientColors(
            wipeProgress = p,
            activeColor = activeColor,
            upcomingColor = upcomingColor,
            feather = 0.20f,
            stopCount = 7
        )
        return Brush.horizontalGradient(*stops.toTypedArray())
    }
    val featherPx = (tokenWidthPx * 0.34f).coerceIn(16f, 44f)
    val gradStart = -featherPx + p * (tokenWidthPx + featherPx)
    val gradEnd = gradStart + featherPx
    return Brush.horizontalGradient(
        0.00f to activeColor,
        0.22f to lerp(activeColor, upcomingColor, 0.12f),
        0.50f to lerp(activeColor, upcomingColor, 0.50f),
        0.78f to lerp(activeColor, upcomingColor, 0.88f),
        1.00f to upcomingColor,
        startX = gradStart,
        endX = gradEnd
    )
}

@Composable
private fun ElrcSyllableToken(
    token: ElrcResolvedToken,
    exactPosMsProvider: () -> Double,
    upcomingColor: Color,
    activeColor: Color,
    baseTextStyle: TextStyle
) {
    val allowMultiLineWrap = token.text.length > 24
    val baseMaskStyle = remember(baseTextStyle) {
        baseTextStyle.copy(color = Color.White)
    }
    // Render teks 1x saja dengan mask putih; sapuan warna diproses penuh di GPU drawWithContent (Offscreen + SrcIn)
    // tanpa rekomposisi atau pembuatan ulang TextStyle/Paragraph setiap frame!
    Text(
        text = token.text,
        softWrap = allowMultiLineWrap,
        maxLines = if (allowMultiLineWrap) Int.MAX_VALUE else 1,
        style = baseMaskStyle,
        modifier = Modifier
            .graphicsLayer {
                compositingStrategy = CompositingStrategy.Offscreen
            }
            .drawWithContent {
                drawContent()
                val p = computeSyllableWipeProgressExact(
                    startMs = token.startMs,
                    endMs = token.endMs,
                    exactPosMs = exactPosMsProvider()
                )
                when {
                    p <= 0f -> drawRect(color = upcomingColor, blendMode = BlendMode.SrcIn)
                    p >= 1f -> drawRect(color = activeColor, blendMode = BlendMode.SrcIn)
                    else -> {
                        val sweepBrush = buildKaraokeSweepBrush(
                            wipeProgress = p,
                            tokenWidthPx = size.width,
                            activeColor = activeColor,
                            upcomingColor = upcomingColor
                        )
                        drawRect(brush = sweepBrush, blendMode = BlendMode.SrcIn)
                    }
                }
            }
            .testTag("elrc_syllable_token_${token.segmentIndex}")
    )
}

internal data class FeatheredPixelGradientSpec(
    val startX: Float,
    val endX: Float,
    val colorStops: List<Pair<Float, Color>>
)

internal fun buildFeatheredPixelGradientSpec(
    wipeProgress: Float,
    tokenWidthPx: Float,
    featherWidthPx: Float,
    activeColor: Color,
    upcomingColor: Color
): FeatheredPixelGradientSpec {
    val p = wipeProgress.coerceIn(0f, 1f)
    val safeWidth = tokenWidthPx.coerceAtLeast(1f)
    val safeFeather = featherWidthPx.coerceIn(60f, 80f)
    val gradStart = -safeFeather + p * (safeWidth + safeFeather)
    val gradEnd = gradStart + safeFeather
    val stops = listOf(0f, 0.16f, 0.33f, 0.50f, 0.67f, 0.84f, 1f).map { u ->
        val smoothU = u * u * (3f - 2f * u)
        u to lerp(activeColor, upcomingColor, smoothU)
    }
    return FeatheredPixelGradientSpec(
        startX = gradStart,
        endX = gradEnd,
        colorStops = stops
    )
}

internal fun buildFeatheredGradientColors(
    wipeProgress: Float,
    activeColor: Color,
    upcomingColor: Color,
    feather: Float = 0.42f,
    stopCount: Int = 9
): List<Pair<Float, Color>> {
    val p = wipeProgress.coerceIn(0f, 1f)
    val span = (2f * feather).coerceAtLeast(0.05f)
    val sweepStart = -span + p * (1f + span)
    val count = stopCount.coerceAtLeast(2)
    return List(count) { step ->
        val x = step.toFloat() / (count - 1).toFloat()
        val rawT = ((x - sweepStart) / span).coerceIn(0f, 1f)
        val smoothT = rawT * rawT * (3f - 2f * rawT)
        x to lerp(activeColor, upcomingColor, smoothT)
    }
}

internal data class ElrcResolvedToken(
    val segmentIndex: Int,
    val text: String,
    val startMs: Long,
    val endMs: Long
)

internal fun resolveElrcLineTokens(
    line: AudioLyricLine,
    nextLineTimestampMs: Long?
): List<ElrcResolvedToken> {
    if (line.segments.isEmpty()) return emptyList()
    return line.segments.mapIndexed { idx, seg ->
        val startMs = seg.startMs
        val nextSegStart = line.segments.getOrNull(idx + 1)?.startMs
        val explicitEnd = seg.endMs?.takeIf { it > startMs }
        val resolvedEnd = when {
            explicitEnd != null -> explicitEnd
            nextSegStart != null && nextSegStart > startMs -> nextSegStart
            nextLineTimestampMs != null && nextLineTimestampMs > startMs ->
                nextLineTimestampMs.coerceAtMost(startMs + 1_600L)
            else -> startMs + 650L
        }.coerceAtLeast(startMs + 100L)
        ElrcResolvedToken(
            segmentIndex = idx,
            text = seg.text,
            startMs = startMs,
            endMs = resolvedEnd
        )
    }
}

internal fun groupElrcTokensByWord(tokens: List<ElrcResolvedToken>): List<List<ElrcResolvedToken>> {
    if (tokens.isEmpty()) return emptyList()
    val groups = ArrayList<List<ElrcResolvedToken>>()
    var currentWord = ArrayList<ElrcResolvedToken>()
    var currentChars = 0

    for (token in tokens) {
        val text = token.text
        if (text.isEmpty()) continue
        if ((text.first().isWhitespace() || currentChars >= 18) && currentWord.isNotEmpty()) {
            groups.add(currentWord)
            currentWord = ArrayList()
            currentChars = 0
        }
        currentWord.add(token)
        currentChars += text.length
        if (text.last().isWhitespace()) {
            groups.add(currentWord)
            currentWord = ArrayList()
            currentChars = 0
        }
    }
    if (currentWord.isNotEmpty()) {
        groups.add(currentWord)
    }
    return groups
}

internal fun computeSyllableWipeProgress(
    startMs: Long,
    endMs: Long,
    posMs: Long
): Float {
    val durationMs = (endMs - startMs).coerceAtLeast(100L)
    return ((posMs - startMs).toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
}

internal fun computeSyllableWipeProgressExact(
    startMs: Long,
    endMs: Long,
    exactPosMs: Double
): Float {
    val durationMs = (endMs - startMs).coerceAtLeast(100L).toDouble()
    return ((exactPosMs - startMs.toDouble()) / durationMs).toFloat().coerceIn(0f, 1f)
}

internal fun computeSyllableScaleFactor(
    startMs: Long,
    endMs: Long,
    posMs: Long,
    maxScaleBoost: Float = 0.05f,
    settleDurationMs: Long = 110L
): Float {
    if (posMs < startMs) return 1f
    val durationMs = (endMs - startMs).coerceAtLeast(100L)
    val smoothStep: (Float) -> Float = { x ->
        val c = x.coerceIn(0f, 1f)
        c * c * (3f - 2f * c)
    }
    val intensity = when {
        posMs <= endMs -> {
            val p = ((posMs - startMs).toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
            when {
                p < 0.22f -> smoothStep(p / 0.22f)
                p <= 0.75f -> 1f
                else -> 1f - 0.55f * smoothStep((p - 0.75f) / 0.25f)
            }
        }
        posMs < endMs + settleDurationMs -> {
            val settleP = ((posMs - endMs).toFloat() / settleDurationMs.toFloat()).coerceIn(0f, 1f)
            0.45f * (1f - smoothStep(settleP))
        }
        else -> 0f
    }
    return 1f + maxScaleBoost * intensity
}

internal fun advanceSmoothLyricExactClockMs(
    exoPosMs: Long,
    prevExactMs: Double,
    frameDeltaNanos: Long,
    playbackSpeed: Float,
    isExoActivelyPlaying: Boolean
): Double {
    if (!isExoActivelyPlaying) {
        return exoPosMs.toDouble()
    }
    val clampedSpeed = playbackSpeed.coerceIn(0.25f, 3.0f).toDouble()
    val dtMs = if (frameDeltaNanos > 0L) {
        ((frameDeltaNanos / 1_000_000.0) * clampedSpeed).coerceIn(0.0, 64.0)
    } else {
        0.0
    }
    val freeRunning = prevExactMs + dtMs
    val diff = exoPosMs.toDouble() - freeRunning
    return when {
        // Hard snap hanya saat loncatan besar (seek / buffer stall > 240ms)
        kotlin.math.abs(diff) > 240.0 -> exoPosMs.toDouble()
        // Phase-lock lembut ke posisi AudioTrack HAL agar selalu sejalan tanpa pernah melompat atau mundur
        diff > 0.0 -> maxOf(prevExactMs, freeRunning + diff * 0.12)
        diff < -30.0 -> maxOf(prevExactMs, freeRunning + (diff + 30.0) * 0.05)
        else -> maxOf(prevExactMs, freeRunning)
    }
}

internal fun advanceMonotonicLyricClockMs(
    exoPosMs: Long,
    anchorExoPosMs: Long,
    anchorFrameNanos: Long,
    currentFrameNanos: Long,
    currentDisplayedMs: Long,
    playbackSpeed: Float,
    isExoActivelyPlaying: Boolean
): Pair<Long, Boolean> {
    if (!isExoActivelyPlaying) {
        return exoPosMs to true
    }
    if (exoPosMs < currentDisplayedMs - 160L || exoPosMs > currentDisplayedMs + 240L) {
        return exoPosMs to true
    }
    val elapsedSinceAnchorMs = if (anchorFrameNanos > 0L && currentFrameNanos >= anchorFrameNanos) {
        (((currentFrameNanos - anchorFrameNanos) / 1_000_000.0) * playbackSpeed.coerceIn(0.25f, 3.0f)).toLong()
    } else {
        0L
    }
    val interpolated = (anchorExoPosMs + elapsedSinceAnchorMs).coerceIn(exoPosMs, exoPosMs + 240L)
    val monotonic = maxOf(currentDisplayedMs, interpolated)
    val drift = kotlin.math.abs(exoPosMs - interpolated)
    val shouldResetAnchor = exoPosMs > interpolated + 12L || drift > 220L
    return monotonic to shouldResetAnchor
}

internal enum class InstrumentalGapKind {
    INTRO,
    INTERLUDE,
    OUTRO
}

internal data class LyricPlaybackPhase(
    val activeLineIndex: Int,
    val instrumentalGap: InstrumentalGapKind? = null,
    val gapInsertBeforeLineIndex: Int = -1,
    val gapProgress: Float = 0f,
    val remainingGapMs: Long = 0L
)

private val INSTRUMENTAL_CUE_WORD_REGEX = Regex(
    """^(?:♪+|♫+|🎵+|🎶+|\.{2,}|…+|~+|[-–—\s]+|[\[(]?(?:instrumental|instrumen|music|musik|interlude|solo|break|intro|outro)[\])]?)$""",
    RegexOption.IGNORE_CASE
)

internal fun isInstrumentalCueText(text: String): Boolean {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return true
    return INSTRUMENTAL_CUE_WORD_REGEX.matches(trimmed)
}

internal fun estimateLyricVocalEndMs(
    line: AudioLyricLine,
    nextLineTimestampMs: Long?
): Long {
    val startMs = line.timestampMs ?: 0L
    val capMs = nextLineTimestampMs ?: Long.MAX_VALUE
    val explicitLineEnd = line.explicitEndMs?.takeIf { it > startMs }
    if (line.segments.isNotEmpty()) {
        val lastSeg = line.segments.last()
        val lastEnd = lastSeg.endMs?.takeIf { it > lastSeg.startMs }
        val resolvedLastEnd = when {
            lastEnd != null -> lastEnd
            explicitLineEnd != null -> explicitLineEnd
            // Jika suku kata terakhir ELRC tidak punya tag penutup, beri ruang nada panjang hingga 4.2 detik
            else -> (lastSeg.startMs + 4_200L).coerceAtMost(capMs)
        }
        val combined = if (explicitLineEnd != null) minOf(resolvedLastEnd, explicitLineEnd) else resolvedLastEnd
        return combined.coerceIn(startMs + 200L, capMs.coerceAtLeast(startMs + 200L))
    }
    if (explicitLineEnd != null) {
        return explicitLineEnd.coerceIn(startMs + 300L, capMs.coerceAtLeast(startMs + 300L))
    }
    // Tanpa penanda akhir eksplisit, estimasi vokal + nada panjang konservatif (4.2–7.5 detik) agar tidak salah memicu jeda instrumen
    val charDuration = (line.text.trim().length * 95L).coerceIn(4_200L, 7_500L)
    return (startMs + charDuration).coerceAtMost(capMs)
}

internal fun resolveLyricPlaybackPhase(
    lyricLines: List<AudioLyricLine>,
    posMs: Long,
    durationMs: Long = 0L
): LyricPlaybackPhase {
    if (lyricLines.isEmpty()) return LyricPlaybackPhase(activeLineIndex = -1)
    val firstTimedIdx = lyricLines.indexOfFirst { it.timestampMs != null }
    if (firstTimedIdx < 0) return LyricPlaybackPhase(activeLineIndex = -1)
    val firstTimedTs = lyricLines[firstTimedIdx].timestampMs ?: 0L

    if (posMs < firstTimedTs) {
        return if (firstTimedTs >= 2_500L) {
            LyricPlaybackPhase(
                activeLineIndex = -1,
                instrumentalGap = InstrumentalGapKind.INTRO,
                gapInsertBeforeLineIndex = firstTimedIdx,
                gapProgress = (posMs.toFloat() / firstTimedTs.toFloat()).coerceIn(0f, 1f),
                remainingGapMs = (firstTimedTs - posMs).coerceAtLeast(0L)
            )
        } else {
            LyricPlaybackPhase(activeLineIndex = -1)
        }
    }

    var candidateIdx = -1
    for (i in lyricLines.indices) {
        val ts = lyricLines[i].timestampMs ?: continue
        if (ts <= posMs) {
            candidateIdx = i
        } else {
            break
        }
    }
    if (candidateIdx < 0) return LyricPlaybackPhase(activeLineIndex = -1)

    val candidateLine = lyricLines[candidateIdx]
    val candidateTs = candidateLine.timestampMs ?: 0L
    var nextTimedIdx: Int? = null
    var nextTimedTs: Long? = null
    for (j in (candidateIdx + 1) until lyricLines.size) {
        val ts = lyricLines[j].timestampMs
        if (ts != null) {
            nextTimedIdx = j
            nextTimedTs = ts
            break
        }
    }

    if (isInstrumentalCueText(candidateLine.text)) {
        val gapEnd = nextTimedTs ?: (durationMs.takeIf { it > candidateTs } ?: (candidateTs + 10_000L))
        val span = (gapEnd - candidateTs).coerceAtLeast(1_000L)
        return LyricPlaybackPhase(
            activeLineIndex = -1,
            instrumentalGap = if (nextTimedIdx == null) InstrumentalGapKind.OUTRO else InstrumentalGapKind.INTERLUDE,
            gapInsertBeforeLineIndex = nextTimedIdx ?: lyricLines.size,
            gapProgress = ((posMs - candidateTs).toFloat() / span.toFloat()).coerceIn(0f, 1f),
            remainingGapMs = (gapEnd - posMs).coerceAtLeast(0L)
        )
    }

    val hasExplicitEnd = candidateLine.explicitEndMs != null || candidateLine.segments.lastOrNull()?.endMs != null
    if (nextTimedIdx != null && nextTimedTs != null) {
        val vocalEndMs = estimateLyricVocalEndMs(candidateLine, nextTimedTs)
        val minSilentSpanMs = if (hasExplicitEnd) 2_600L else 4_500L
        val gapStartMs = vocalEndMs + if (hasExplicitEnd) 250L else 400L
        if ((nextTimedTs - vocalEndMs) >= minSilentSpanMs && posMs >= gapStartMs && posMs < nextTimedTs) {
            val span = (nextTimedTs - gapStartMs).coerceAtLeast(1_000L)
            return LyricPlaybackPhase(
                activeLineIndex = -1,
                instrumentalGap = InstrumentalGapKind.INTERLUDE,
                gapInsertBeforeLineIndex = nextTimedIdx,
                gapProgress = ((posMs - gapStartMs).toFloat() / span.toFloat()).coerceIn(0f, 1f),
                remainingGapMs = (nextTimedTs - posMs).coerceAtLeast(0L)
            )
        }
    } else if (durationMs > 0L) {
        val vocalEndMs = estimateLyricVocalEndMs(candidateLine, durationMs)
        val minOutroSpanMs = if (hasExplicitEnd) 3_000L else 4_500L
        val gapStartMs = vocalEndMs + if (hasExplicitEnd) 300L else 400L
        if ((durationMs - vocalEndMs) >= minOutroSpanMs && posMs >= gapStartMs && posMs < durationMs) {
            val span = (durationMs - gapStartMs).coerceAtLeast(1_000L)
            return LyricPlaybackPhase(
                activeLineIndex = -1,
                instrumentalGap = InstrumentalGapKind.OUTRO,
                gapInsertBeforeLineIndex = lyricLines.size,
                gapProgress = ((posMs - gapStartMs).toFloat() / span.toFloat()).coerceIn(0f, 1f),
                remainingGapMs = (durationMs - posMs).coerceAtLeast(0L)
            )
        }
    }

    return LyricPlaybackPhase(activeLineIndex = candidateIdx)
}

@Composable
fun BotPairingDialog(
    state: PairingDialogUiState,
    onTokenChange: (String) -> Unit,
    onValidateAndStartPairing: () -> Unit,
    onDismiss: () -> Unit
) {
    if (!state.isOpen) return
    val glass = LocalLiquidGlassColors.current
    val roleTitle = if (state.isForBackupBot) "Backup Bot" else "Logging Bot"

    Dialog(onDismissRequest = onDismiss) {
        LiquidGlassCard(
            isDialog = true,
            accentGlow = glass.accentCyan,
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.VerifiedUser, contentDescription = null, tint = glass.accentCyan)
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Verifikasi & Pairing $roleTitle",
                    style = MaterialTheme.typography.titleLarge,
                    color = glass.textPrimary
                )
            }

            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = if (state.isForBackupBot) {
                    "Backup Bot digunakan khusus untuk menyimpan file cadangan & snapshot katalog di chat privat Anda. Harus berbeda dari Logging Bot."
                } else {
                    "Logging Bot digunakan khusus untuk mengirim laporan aktivitas ke grup/chat log Telegram Anda. Harus berbeda dari Backup Bot."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = glass.textSecondary
            )

            Spacer(modifier = Modifier.height(12.dp))

            OutlinedTextField(
                value = state.rawTokenInput,
                onValueChange = onTokenChange,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("input_bot_token"),
                label = { Text("Bot Token dari @BotFather") },
                placeholder = { Text("123456789:AAH...") },
                leadingIcon = { Icon(Icons.Default.Key, contentDescription = null, tint = glass.accentCyan) },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                shape = RoundedCornerShape(16.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = glass.accentCyan,
                    unfocusedBorderColor = glass.fieldBorder,
                    focusedContainerColor = glass.fieldSurface,
                    unfocusedContainerColor = glass.fieldSurface,
                    focusedTextColor = glass.textPrimary,
                    unfocusedTextColor = glass.textPrimary,
                    focusedLabelColor = glass.accentCyan,
                    unfocusedLabelColor = glass.textSecondary,
                    cursorColor = glass.accentCyan
                )
            )

            if (state.validatedIdentity != null) {
                Spacer(modifier = Modifier.height(10.dp))
                LiquidStatusPill(
                    text = "Bot Terdeteksi: @${state.validatedIdentity.username} (${state.validatedIdentity.firstName})",
                    color = glass.statusSuccess
                )
            }

            if (state.verificationPin.isNotBlank()) {
                Spacer(modifier = Modifier.height(10.dp))
                LiquidGlassCard(accentGlow = glass.accentViolet) {
                    Text(
                        text = "Kode Pairing Sesi:",
                        style = MaterialTheme.typography.bodyMedium,
                        color = glass.textSecondary
                    )
                    Text(
                        text = state.verificationPin,
                        style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
                        color = glass.accentCyan
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Buka bot @${state.validatedIdentity?.username ?: ""} di Telegram, lalu tekan Start (/start) atau kirim kode di atas. Aplikasi akan menangkap Chat ID yang benar dan mengirim pesan uji.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = glass.textSecondary
                    )
                }
            }

            if (state.statusMessage.isNotBlank()) {
                Spacer(modifier = Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (state.isBusy || state.isListeningForStart) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = glass.accentCyan
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                    }
                    Text(
                        text = state.statusMessage,
                        style = MaterialTheme.typography.bodyMedium,
                        color = glass.textPrimary
                    )
                }
            }

            if (!state.errorMessage.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.WarningAmber, contentDescription = null, tint = glass.statusError)
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = state.errorMessage,
                        style = MaterialTheme.typography.bodyMedium,
                        color = glass.statusError
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                LiquidGlassButton(
                    text = "Tutup",
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                    isPrimary = false
                )
                LiquidGlassButton(
                    text = if (state.validatedIdentity == null) "Uji getMe & Pairing" else "Cek Pesan Pairing",
                    onClick = onValidateAndStartPairing,
                    enabled = !state.isBusy && state.rawTokenInput.isNotBlank(),
                    modifier = Modifier.weight(1f),
                    isPrimary = true,
                    testTag = "btn_verify_bot_submit"
                )
            }
        }
    }
}

@Composable
fun DuplicateConfirmationDialog(
    state: DuplicateConfirmDialogState?,
    onConfirmUploadCopy: () -> Unit,
    onDismiss: () -> Unit
) {
    if (state == null) return
    val glass = LocalLiquidGlassColors.current

    Dialog(onDismissRequest = onDismiss) {
        LiquidGlassCard(isDialog = true, accentGlow = glass.statusWarning) {
            Text(
                text = "File Duplikat Terdeteksi (SHA-256 Identik)",
                style = MaterialTheme.typography.titleLarge,
                color = glass.textPrimary
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Konten file '${state.candidateName}' (${BackupAndRestoreOrchestrator.formatBytes(state.candidateSize)}) memiliki hash SHA-256 yang sama persis dengan file '${state.existingItem.displayName}' yang sudah berhasil dicadangkan.",
                style = MaterialTheme.typography.bodyMedium,
                color = glass.textSecondary
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "SHA-256: ${state.candidateSha256.take(24)}...",
                style = MaterialTheme.typography.labelMedium,
                color = glass.accentCyan
            )
            Spacer(modifier = Modifier.height(16.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                LiquidGlassButton(
                    text = "Lewati Duplikat",
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                    isPrimary = false
                )
                LiquidGlassButton(
                    text = "Tetap Unggah Salinan",
                    onClick = onConfirmUploadCopy,
                    modifier = Modifier.weight(1f),
                    isPrimary = true
                )
            }
        }
    }
}

@Composable
fun OldFilesApprovalDialog(
    preview: OldFilesScanPreview?,
    onApprove: () -> Unit,
    onDismiss: () -> Unit
) {
    if (preview == null || preview.candidates.isEmpty()) return
    val glass = LocalLiquidGlassColors.current

    Dialog(onDismissRequest = onDismiss) {
        LiquidGlassCard(isDialog = true, accentGlow = glass.accentCyan) {
            Text(
                text = "Persetujuan Pemindaian File Lama",
                style = MaterialTheme.typography.titleLarge,
                color = glass.textPrimary
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Aplikasi akan mengunggah file mulai dari yang paling lama terlebih dahulu (oldest-first). Berikut ringkasan file lama yang belum ada di katalog backup Anda:",
                style = MaterialTheme.typography.bodyMedium,
                color = glass.textSecondary
            )
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = "• Total File Ditemukan: ${preview.candidates.size} file\n" +
                    "• Foto: ${preview.photoCount} | Video: ${preview.videoCount} | Dokumen: ${preview.documentCount}\n" +
                    "• Total Ukuran Asli: ${BackupAndRestoreOrchestrator.formatBytes(preview.totalBytes)}",
                style = MaterialTheme.typography.bodyLarge,
                color = glass.textPrimary
            )
            Spacer(modifier = Modifier.height(16.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                LiquidGlassButton(
                    text = "Batal",
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                    isPrimary = false
                )
                LiquidGlassButton(
                    text = "Setujui & Antrekan",
                    onClick = onApprove,
                    modifier = Modifier.weight(1f),
                    isPrimary = true
                )
            }
        }
    }
}

@Composable
fun BackupItemDetailDialog(
    item: BackupItemEntity?,
    parts: List<BackupPartEntity>,
    isCloudOnly: Boolean = false,
    onRestore: (BackupItemEntity) -> Unit,
    onBackupNow: (BackupItemEntity) -> Unit = {},
    onDeleteItem: (BackupItemEntity) -> Unit = {},
    onDismiss: () -> Unit
) {
    if (item == null) return
    val glass = LocalLiquidGlassColors.current
    val dateFormat = SimpleDateFormat("dd MMM yyyy HH:mm:ss", Locale.forLanguageTag("id-ID"))
    val badgeState = item.collectionBadgeState
    val effectiveCloudOnly = badgeState == CollectionBackupBadgeState.SUDAH_BACKUP &&
        (isCloudOnly || item.sourceUri.startsWith("deleted_local://") || item.sourceUri.isBlank())

    Dialog(onDismissRequest = onDismiss) {
        LiquidGlassCard(
            isDialog = true,
            accentGlow = glass.accentCyan,
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
        ) {
            Text(
                text = item.displayName,
                style = MaterialTheme.typography.titleLarge,
                color = glass.textPrimary
            )
            Spacer(modifier = Modifier.height(6.dp))
            LiquidStatusPill(
                text = "${if (effectiveCloudOnly) "Hanya di Cloud" else if (badgeState == CollectionBackupBadgeState.SUDAH_BACKUP) "Lokal + Cloud" else badgeState.label} • Kategori: ${item.category} • Status: ${item.status}",
                color = when (badgeState) {
                    CollectionBackupBadgeState.SUDAH_BACKUP -> if (effectiveCloudOnly) glass.badgeCloudOnly else glass.statusSuccess
                    CollectionBackupBadgeState.PROSES_BACKUP -> glass.statusWarning
                    CollectionBackupBadgeState.BELUM_BACKUP -> glass.badgeInfo
                },
                icon = when (badgeState) {
                    CollectionBackupBadgeState.SUDAH_BACKUP -> if (effectiveCloudOnly) Icons.Default.CloudDone else Icons.Default.CheckCircle
                    CollectionBackupBadgeState.PROSES_BACKUP -> Icons.Default.Schedule
                    CollectionBackupBadgeState.BELUM_BACKUP -> Icons.Default.CloudUpload
                }
            )
            Spacer(modifier = Modifier.height(10.dp))

            val descriptor = com.example.backup.UniversalFileFormatResolver.resolve(
                rawFileName = item.displayName,
                reportedMimeType = item.mimeType
            )
            DetailRow(
                "Lokasi & Ketersediaan",
                when {
                    effectiveCloudOnly -> "Hanya di Cloud Telegram (File lokal tidak ditemukan)"
                    badgeState == CollectionBackupBadgeState.SUDAH_BACKUP -> "Tersedia di Perangkat Lokal & Cloud Telegram"
                    badgeState == CollectionBackupBadgeState.PROSES_BACKUP -> "Perangkat Lokal (Sedang diunggah ke Telegram)"
                    else -> "Hanya di Perangkat Lokal (Belum dicadangkan)"
                }
            )
            DetailRow("Format & Ekstensi", "${descriptor.formatFamily.displayLabel} (${if (descriptor.extension.isEmpty()) "Tanpa Ekstensi" else ".${descriptor.extension}"})")
            DetailRow("Ukuran Asli (Tanpa Konversi)", "${BackupAndRestoreOrchestrator.formatBytes(item.sizeBytes)} (${item.sizeBytes} byte)")
            DetailRow("MIME Type", item.mimeType)
            DetailRow("SHA-256 Asli", item.sha256.ifBlank { "Akan dihitung saat proses backup dijalankan" })
            DetailRow("Total Bagian", if (badgeState == CollectionBackupBadgeState.BELUM_BACKUP) "Belum diunggah ke Telegram" else "${parts.size} / ${item.totalParts.coerceAtLeast(parts.size)} bagian")
            if (item.botId != 0L || item.targetChatId != 0L) {
                DetailRow("Bot ID & Chat ID", "Bot ${item.botId} → Chat ${item.targetChatId}")
            }
            if (item.createdAt > 0L) {
                DetailRow("Waktu File di Perangkat", dateFormat.format(Date(item.createdAt)))
            }
            item.backedUpAt?.let {
                DetailRow("Waktu Selesai Backup", dateFormat.format(Date(it)))
            }
            item.restoredPath?.let {
                DetailRow("Lokasi Unduhan Terakhir", it)
            }

            if (parts.isNotEmpty()) {
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = "Daftar Bagian (Chunks) di Telegram:",
                    style = MaterialTheme.typography.titleMedium,
                    color = glass.textPrimary
                )
                Spacer(modifier = Modifier.height(4.dp))
                parts.forEach { p ->
                    Text(
                        text = "• Bagian #${p.partIndex}: ${BackupAndRestoreOrchestrator.formatBytes(p.partSizeBytes)} | MsgID: ${p.telegramMessageId} | SHA256: ${p.partSha256.take(12)}...",
                        style = MaterialTheme.typography.labelMedium,
                        color = glass.textSecondary,
                        modifier = Modifier.padding(vertical = 2.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                LiquidGlassButton(
                    text = "Tutup",
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                    isPrimary = false
                )
                if (badgeState == CollectionBackupBadgeState.SUDAH_BACKUP &&
                    parts.isNotEmpty() &&
                    (item.totalParts <= 0 || parts.size == item.totalParts)
                ) {
                    LiquidGlassButton(
                        text = "Unduh & Verifikasi",
                        icon = Icons.Default.CloudDownload,
                        onClick = { onRestore(item) },
                        modifier = Modifier.weight(1f),
                        isPrimary = true,
                        testTag = "btn_modal_restore"
                    )
                } else if (badgeState == CollectionBackupBadgeState.BELUM_BACKUP) {
                    LiquidGlassButton(
                        text = "Backup Sekarang",
                        icon = Icons.Default.CloudUpload,
                        onClick = {
                            onBackupNow(item)
                            onDismiss()
                        },
                        modifier = Modifier.weight(1f),
                        isPrimary = true,
                        testTag = "btn_modal_backup_now"
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            LiquidGlassButton(
                text = "Hapus File Ini...",
                icon = Icons.Default.Delete,
                onClick = { onDeleteItem(item) },
                modifier = Modifier.fillMaxWidth(),
                isPrimary = false,
                testTag = "btn_modal_delete"
            )
        }
    }
}

@Composable
fun DeleteCollectionItemDialog(
    item: BackupItemEntity?,
    isCloudOnly: Boolean = false,
    onConfirmDelete: (DeleteCollectionMode) -> Unit,
    onDismiss: () -> Unit
) {
    if (item == null) return
    val glass = LocalLiquidGlassColors.current
    val badgeState = item.collectionBadgeState
    val isBackedUp = badgeState == CollectionBackupBadgeState.SUDAH_BACKUP
    val hasLocalSource = !isCloudOnly && !item.sourceUri.startsWith("deleted_local://") && item.sourceUri.isNotBlank()

    Dialog(onDismissRequest = onDismiss) {
        LiquidGlassCard(
            isDialog = true,
            accentGlow = glass.statusError,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("delete_collection_item_dialog")
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.Delete,
                    contentDescription = null,
                    tint = glass.statusError,
                    modifier = Modifier.size(26.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Hapus File?",
                    style = MaterialTheme.typography.titleLarge,
                    color = glass.textPrimary
                )
            }

            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "${item.displayName}\n${BackupAndRestoreOrchestrator.formatBytes(item.sizeBytes)} • ${badgeState.label}",
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                color = glass.textPrimary
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = if (isBackedUp && hasLocalSource) {
                    "Pilih hapus semua salinan atau hapus di HP saja."
                } else {
                    "File ini akan dihapus permanen."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = glass.textSecondary
            )

            Spacer(modifier = Modifier.height(14.dp))

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                LiquidGlassButton(
                    text = "Hapus Permanen (Semua)",
                    icon = Icons.Default.Delete,
                    onClick = {
                        onConfirmDelete(DeleteCollectionMode.DELETE_FROM_COLLECTION_AND_DEVICE)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    isPrimary = true,
                    testTag = "btn_confirm_delete_everywhere"
                )

                if (isBackedUp && hasLocalSource) {
                    LiquidGlassButton(
                        text = "Hapus di HP Saja (Cloud Aman)",
                        icon = Icons.Default.CheckCircle,
                        onClick = {
                            onConfirmDelete(DeleteCollectionMode.DELETE_LOCAL_ONLY_KEEP_COVER)
                        },
                        modifier = Modifier.fillMaxWidth(),
                        isPrimary = false,
                        testTag = "btn_confirm_delete_local_keep_cover"
                    )
                }

                LiquidGlassButton(
                    text = "Batal",
                    onClick = onDismiss,
                    modifier = Modifier.fillMaxWidth(),
                    isPrimary = false,
                    testTag = "btn_cancel_delete"
                )
            }
        }
    }
}

@Composable
fun BatchDeleteCollectionItemsDialog(
    items: List<BackupItemEntity>,
    missingLocalItemIds: Set<String> = emptySet(),
    onConfirmDelete: (DeleteCollectionMode) -> Unit,
    onDismiss: () -> Unit
) {
    if (items.isEmpty()) return
    val glass = LocalLiquidGlassColors.current
    val totalSize = remember(items) { items.sumOf { it.sizeBytes } }
    val backedUpCount = remember(items) {
        items.count { it.collectionBadgeState == CollectionBackupBadgeState.SUDAH_BACKUP }
    }
    val localBackedUpCount = remember(items, missingLocalItemIds) {
        items.count {
            it.collectionBadgeState == CollectionBackupBadgeState.SUDAH_BACKUP &&
                it.id !in missingLocalItemIds &&
                !it.sourceUri.startsWith("deleted_local://") &&
                it.sourceUri.isNotBlank()
        }
    }

    Dialog(onDismissRequest = onDismiss) {
        LiquidGlassCard(
            isDialog = true,
            accentGlow = glass.statusError,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("batch_delete_collection_dialog")
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.Delete,
                    contentDescription = null,
                    tint = glass.statusError,
                    modifier = Modifier.size(26.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Hapus ${items.size} File?",
                    style = MaterialTheme.typography.titleLarge,
                    color = glass.textPrimary
                )
            }

            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "${items.size} file (${BackupAndRestoreOrchestrator.formatBytes(totalSize)}) • Terbackup: $backedUpCount/${items.size}",
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                color = glass.textPrimary
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = if (localBackedUpCount > 0) {
                    "Pilih hapus permanen atau hapus di HP saja ($localBackedUpCount file terbackup)."
                } else {
                    "Semua ${items.size} file ini akan dihapus permanen."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = glass.textSecondary
            )

            Spacer(modifier = Modifier.height(14.dp))

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                LiquidGlassButton(
                    text = "Hapus Permanen (${items.size} File)",
                    icon = Icons.Default.Delete,
                    onClick = {
                        onConfirmDelete(DeleteCollectionMode.DELETE_FROM_COLLECTION_AND_DEVICE)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    isPrimary = true,
                    testTag = "btn_confirm_batch_delete_everywhere"
                )

                if (localBackedUpCount > 0) {
                    LiquidGlassButton(
                        text = "Hapus di HP Saja (Cloud Aman)",
                        icon = Icons.Default.CheckCircle,
                        onClick = {
                            onConfirmDelete(DeleteCollectionMode.DELETE_LOCAL_ONLY_KEEP_COVER)
                        },
                        modifier = Modifier.fillMaxWidth(),
                        isPrimary = false,
                        testTag = "btn_confirm_batch_delete_local_keep_cover"
                    )
                }

                LiquidGlassButton(
                    text = "Batal",
                    onClick = onDismiss,
                    modifier = Modifier.fillMaxWidth(),
                    isPrimary = false,
                    testTag = "btn_cancel_batch_delete"
                )
            }
        }
    }
}

@Composable
private fun DetailRow(label: String, value: String) {
    val glass = LocalLiquidGlassColors.current
    Column(modifier = Modifier.padding(vertical = 4.dp)) {
        Text(text = label, style = MaterialTheme.typography.labelSmall, color = glass.textSecondary)
        Spacer(modifier = Modifier.height(1.dp))
        Text(text = value, style = MaterialTheme.typography.bodySmall, color = glass.textPrimary)
    }
}
