package com.example.media

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Handler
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
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.audio.AudioRendererEventListener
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
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegAudioRenderer
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegLibrary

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
 * Memprioritaskan decoder referensi AOSP (`c2.android.*` lalu `omx.google.*`) di atas decoder
 * DSP/vendor pada fallback MediaCodec audio (`FLAC`, `AAC/M4A`, `MP3`, `Opus`, `Vorbis`, dll.)
 * agar terhindar dari distorsi/noise kasar akibat bug HAL/DSP vendor saat offload dimatikan.
 */
@OptIn(UnstableApi::class)
internal fun sortPreferredAudioDecoders(decoders: List<MediaCodecInfo>): List<MediaCodecInfo> {
    if (decoders.size <= 1) return decoders
    val c2Android = ArrayList<MediaCodecInfo>(decoders.size)
    val omxGoogle = ArrayList<MediaCodecInfo>(decoders.size)
    val others = ArrayList<MediaCodecInfo>(decoders.size)
    for (info in decoders) {
        val lower = info.name.lowercase()
        when {
            lower.startsWith("c2.android.") -> c2Android.add(info)
            lower.startsWith("omx.google.") -> omxGoogle.add(info)
            else -> others.add(info)
        }
    }
    return if (c2Android.isNotEmpty() || omxGoogle.isNotEmpty()) {
        c2Android + omxGoogle + others
    } else {
        decoders
    }
}

@OptIn(UnstableApi::class)
internal fun sortPreferredFlacDecoders(decoders: List<MediaCodecInfo>): List<MediaCodecInfo> =
    sortPreferredAudioDecoders(decoders)

internal fun isFfmpegAudioDecoderAvailableForRuntime(
    isRobolectric: Boolean = Build.FINGERPRINT.equals("robolectric", ignoreCase = true)
): Boolean {
    if (isRobolectric) return false
    return runCatching { FfmpegLibrary.isAvailable() }.getOrDefault(false)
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
internal fun createBackupRenderersFactory(
    context: Context,
    isRobolectric: Boolean = Build.FINGERPRINT.equals("robolectric", ignoreCase = true),
    ffmpegAvailableOverride: Boolean? = null
): DefaultRenderersFactory {
    val appCtx = context.applicationContext
    val safeAudioCodecSelector = MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
        val raw = MediaCodecSelector.DEFAULT.getDecoderInfos(
            mimeType,
            requiresSecureDecoder,
            requiresTunnelingDecoder
        )
        if (MimeTypes.isAudio(mimeType)) {
            sortPreferredAudioDecoders(raw)
        } else {
            raw
        }
    }

    return object : DefaultRenderersFactory(appCtx) {
        override fun buildAudioRenderers(
            context: Context,
            extensionRendererMode: Int,
            mediaCodecSelector: MediaCodecSelector,
            enableDecoderFallback: Boolean,
            audioSink: AudioSink,
            eventHandler: Handler,
            eventListener: AudioRendererEventListener,
            out: ArrayList<Renderer>
        ) {
            super.buildAudioRenderers(
                context,
                extensionRendererMode,
                mediaCodecSelector,
                enableDecoderFallback,
                audioSink,
                eventHandler,
                eventListener,
                out
            )
            // Prioritaskan FfmpegAudioRenderer untuk seluruh format audio (termasuk M4A ALAC/AAC,
            // FLAC, MP3, Opus, Vorbis) agar decoding dan konversi ke PCM 16-bit terjadi bersih di
            // libavcodec/libswresample tanpa melalui decoder vendor MediaCodec yang sering korup
            // atau salah negosiasi bit-depth (yang menghasilkan noise keras/suara hujan deras).
            // Video tetap memakai MediaCodecVideoRenderer hardware bawaan DefaultRenderersFactory.
            val ffmpegAvailable = ffmpegAvailableOverride ?: isFfmpegAudioDecoderAvailableForRuntime(isRobolectric)
            if (extensionRendererMode != EXTENSION_RENDERER_MODE_OFF && ffmpegAvailable) {
                val insertIndex = if (extensionRendererMode == EXTENSION_RENDERER_MODE_PREFER) {
                    (out.size - 1).coerceAtLeast(0)
                } else {
                    out.size
                }
                out.add(insertIndex, FfmpegAudioRenderer(eventHandler, eventListener, audioSink))
            }
        }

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
                .setEnableFloatOutput(false)
                .setEnableAudioOutputPlaybackParameters(false)
                .setAudioOutputProvider(audioOutputProvider)
                .build()
        }
    }.apply {
        setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
        setEnableAudioFloatOutput(false)
        setEnableAudioOutputPlaybackParameters(false)
        setEnableDecoderFallback(true)
        setMediaCodecSelector(safeAudioCodecSelector)
    }
}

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

    val isRobolectric = Build.FINGERPRINT.equals("robolectric", ignoreCase = true)
    val renderersFactory = createBackupRenderersFactory(
        context = appCtx,
        isRobolectric = isRobolectric
    )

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
