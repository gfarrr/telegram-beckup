package com.example.media

import android.content.Context
import android.net.Uri
import android.os.Build
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.DefaultAudioTrackBufferSizeProvider
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.SeekMap
import com.example.ServiceLocator
import com.example.backup.ProgressiveTelegramDataSource

@OptIn(UnstableApi::class)
private class SeekMapCapturingExtractor(
    private val delegate: Extractor,
    private val onSeekMapDiscovered: (SeekMap) -> Unit
) : Extractor by delegate {
    override fun init(output: ExtractorOutput) {
        delegate.init(object : ExtractorOutput by output {
            override fun seekMap(seekMap: SeekMap) {
                if (seekMap.isSeekable && seekMap.durationUs > 0L) {
                    onSeekMapDiscovered(seekMap)
                }
                output.seekMap(seekMap)
            }
        })
    }
}

/**
 * Memprioritaskan decoder referensi AOSP (`c2.android.flac.decoder` / `OMX.google.flac.decoder`)
 * di atas decoder DSP/vendor pada format FLAC untuk menghindari noise/kresek (prepet-prepet)
 * akibat bug driver vendor pada sebagian file FLAC 24-bit / sample rate tinggi, sambil tetap
 * menyimpan seluruh decoder lain sebagai fallback.
 */
@OptIn(UnstableApi::class)
internal fun sortPreferredFlacDecoders(decoders: List<MediaCodecInfo>): List<MediaCodecInfo> {
    if (decoders.size <= 1) return decoders
    val (preferred, others) = decoders.partition { info ->
        val lower = info.name.lowercase()
        lower.startsWith("c2.android.") || lower.startsWith("omx.google.")
    }
    return if (preferred.isNotEmpty()) preferred + others else decoders
}

@OptIn(UnstableApi::class)
fun createBackupExoPlayer(
    context: Context,
    itemId: String,
    isVideo: Boolean = true
): ExoPlayer = createBackupExoPlayer(
    context = context,
    itemIdProvider = { itemId },
    isVideo = isVideo
)

@OptIn(UnstableApi::class)
fun createBackupExoPlayer(
    context: Context,
    itemIdProvider: () -> String,
    isVideo: Boolean = true
): ExoPlayer {
    val appCtx = context.applicationContext
    val orchestrator = ServiceLocator.getInstance(appCtx).orchestrator
    val upstreamFactory = DefaultDataSource.Factory(appCtx)
    val progressiveFactory = ProgressiveTelegramDataSource.Factory(upstreamFactory) { targetItemId ->
        orchestrator.getProgressiveMediaSession(targetItemId)
    }
    val baseExtractorsFactory = DefaultExtractorsFactory()
        .setConstantBitrateSeekingEnabled(true)
        .setConstantBitrateSeekingAlwaysEnabled(true)
    val extractorsFactory = object : ExtractorsFactory {
        override fun createExtractors(): Array<Extractor> =
            baseExtractorsFactory.createExtractors().map { extractor ->
                SeekMapCapturingExtractor(extractor) { seekMap ->
                    val activeId = itemIdProvider()
                    if (activeId.isNotBlank()) {
                        orchestrator.registerPreviewSeekMap(activeId, seekMap)
                    }
                }
            }.toTypedArray()

        override fun createExtractors(
            uri: Uri,
            responseHeaders: MutableMap<String, MutableList<String>>
        ): Array<Extractor> =
            baseExtractorsFactory.createExtractors(uri, responseHeaders).map { extractor ->
                SeekMapCapturingExtractor(extractor) { seekMap ->
                    val activeId = itemIdProvider()
                    if (activeId.isNotBlank()) {
                        orchestrator.registerPreviewSeekMap(activeId, seekMap)
                    }
                }
            }.toTypedArray()
    }
    val loadControl = DefaultLoadControl.Builder()
        .setBufferDurationsMs(
            if (isVideo) 12_000 else 15_000,
            90_000,
            if (isVideo) 250 else 500,
            if (isVideo) 400 else 1_000
        )
        .setBackBuffer(120_000, true)
        .build()

    val audioAttributes = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(if (isVideo) C.AUDIO_CONTENT_TYPE_MOVIE else C.AUDIO_CONTENT_TYPE_MUSIC)
        .build()

    val flacSafeCodecSelector = MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
        val raw = MediaCodecSelector.DEFAULT.getDecoderInfos(
            mimeType,
            requiresSecureDecoder,
            requiresTunnelingDecoder
        )
        if (mimeType.equals(MimeTypes.AUDIO_FLAC, ignoreCase = true)) {
            sortPreferredFlacDecoders(raw)
        } else {
            raw
        }
    }

    val renderersFactory = object : DefaultRenderersFactory(appCtx) {
        override fun buildAudioSink(
            context: Context,
            enableFloatOutput: Boolean,
            enableAudioTrackPlaybackParams: Boolean
        ): AudioSink {
            val bufferSizeProvider = DefaultAudioTrackBufferSizeProvider.Builder()
                .setTargetPcmBufferDurationUs(600_000)
                .build()
            val audioOutputProvider = androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider.Builder(context)
                .setAudioTrackBufferSizeProvider(bufferSizeProvider)
                .build()
            return DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioOutputPlaybackParameters(false)
                .setAudioOutputProvider(audioOutputProvider)
                .build()
        }
    }.apply {
        setEnableAudioFloatOutput(!isVideo && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
        setEnableAudioOutputPlaybackParameters(false)
        setEnableDecoderFallback(true)
        setMediaCodecSelector(flacSafeCodecSelector)
    }

    val isRobolectric = Build.FINGERPRINT.equals("robolectric", ignoreCase = true)
    return ExoPlayer.Builder(appCtx, renderersFactory)
        .setMediaSourceFactory(ProgressiveMediaSource.Factory(progressiveFactory, extractorsFactory))
        .setLoadControl(loadControl)
        .setAudioAttributes(audioAttributes, true)
        .setHandleAudioBecomingNoisy(true)
        .setWakeMode(if (isVideo) C.WAKE_MODE_LOCAL else C.WAKE_MODE_NETWORK)
        .setUsePlatformDiagnostics(!isRobolectric)
        .build()
        .apply {
            if (isVideo) {
                setSeekParameters(SeekParameters.CLOSEST_SYNC)
            } else {
                val offloadPrefs = TrackSelectionParameters.AudioOffloadPreferences.Builder()
                    .setAudioOffloadMode(TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED)
                    .build()
                trackSelectionParameters = trackSelectionParameters.buildUpon()
                    .setAudioOffloadPreferences(offloadPrefs)
                    .build()
            }
        }
}
