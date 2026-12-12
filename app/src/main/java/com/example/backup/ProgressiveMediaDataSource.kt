package com.example.backup

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.extractor.SeekMap
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile

/**
 * Mengkalibrasi posisi byte kontigu pada disk terhadap durasi putar sebenarnya menggunakan SeekMap
 * kontainer Media3 (MP4/MKV/MP3/FLAC/dll.) sehingga bar abu-abu akurat meski file memakai bitrate VBR.
 */
@OptIn(UnstableApi::class)
class SeekMapCalibrator(private val seekMap: SeekMap) {
    val durationUs: Long = seekMap.durationUs
    val isSeekable: Boolean = seekMap.isSeekable && durationUs > 0L

    fun playableTimeFractionForContiguousBytes(contiguousBytes: Long, totalBytes: Long): Float? {
        if (!isSeekable) return null
        if (totalBytes > 0L && contiguousBytes >= totalBytes) return 1f
        if (contiguousBytes <= 0L) return 0f

        val safetyHeadroomBytes = when {
            totalBytes <= 0L -> 64L * 1024L
            totalBytes <= 2L * 1024L * 1024L -> 32L * 1024L
            else -> 256L * 1024L
        }
        val safeContiguous = (contiguousBytes - safetyHeadroomBytes).coerceAtLeast(0L)
        if (safeContiguous <= 0L) return 0f

        var lo = 0L
        var hi = durationUs
        var bestUs = 0L
        repeat(24) {
            if (lo > hi) return@repeat
            val mid = lo + (hi - lo) / 2L
            val points = seekMap.getSeekPoints(mid)
            val reqBytePos = maxOf(points.first.position, points.second.position)
            if (reqBytePos <= safeContiguous) {
                bestUs = mid
                lo = mid + 1L
            } else {
                hi = mid - 1L
            }
        }
        return (bestUs.toDouble() / durationUs.toDouble()).toFloat().coerceIn(0f, 0.995f)
    }

    fun targetByteOffsetForTimeFraction(fraction: Float, totalBytes: Long): Long {
        val clamped = fraction.coerceIn(0f, 1f)
        if (!isSeekable) {
            return if (totalBytes > 0L) (totalBytes.toDouble() * clamped.toDouble()).toLong() else 0L
        }
        val targetUs = (durationUs.toDouble() * clamped.toDouble()).toLong().coerceIn(0L, durationUs)
        val points = seekMap.getSeekPoints(targetUs)
        val candidate = maxOf(0L, points.first.position)
        return if (totalBytes > 0L) candidate.coerceIn(0L, totalBytes - 1L) else candidate
    }
}

/**
 * Slot satu bagian (chunk) dalam sesi streaming progresif dari Telegram.
 * Setiap bagian memiliki offset awal absolut dalam file gabungan sehingga DataSource
 * dapat membaca langsung dari `part_XXX.bin` secara zero-copy tanpa menggandakan file snapshot.
 */
class ProgressiveMediaPartSlot(
    val partIndex: Int,
    val startOffset: Long,
    val partSizeBytes: Long,
    val file: File
) {
    private val rangeLock = Any()
    private val writtenRanges = ArrayList<LongRange>()

    @Volatile
    var downloadedBytes: Long = 0L

    @Volatile
    var contiguousFromZeroBytes: Long = 0L

    @Volatile
    var isCompleted: Boolean = false

    fun recordLinearProgress(flushedBytes: Long) {
        val safe = flushedBytes.coerceAtLeast(0L)
        if (safe > 0L) {
            recordWrittenRange(0L, safe)
        } else {
            downloadedBytes = maxOf(downloadedBytes, 0L)
        }
    }

    fun recordWrittenRange(startLocal: Long, endLocalExclusive: Long) {
        val safeStart = startLocal.coerceAtLeast(0L)
        val safeEnd = endLocalExclusive - 1L
        if (safeEnd < safeStart) return

        synchronized(rangeLock) {
            var mergedStart = safeStart
            var mergedEnd = safeEnd
            val next = ArrayList<LongRange>(writtenRanges.size + 1)
            var inserted = false
            for (existing in writtenRanges) {
                if (existing.last + 1L < mergedStart) {
                    next.add(existing)
                } else if (mergedEnd + 1L < existing.first) {
                    if (!inserted) {
                        next.add(mergedStart..mergedEnd)
                        inserted = true
                    }
                    next.add(existing)
                } else {
                    mergedStart = minOf(mergedStart, existing.first)
                    mergedEnd = maxOf(mergedEnd, existing.last)
                }
            }
            if (!inserted) {
                next.add(mergedStart..mergedEnd)
            }
            writtenRanges.clear()
            writtenRanges.addAll(next)

            var total = 0L
            for (r in writtenRanges) {
                total += (r.last - r.first) + 1L
            }
            downloadedBytes = maxOf(downloadedBytes, total)
            val firstRange = writtenRanges.firstOrNull()
            contiguousFromZeroBytes = if (firstRange != null && firstRange.first == 0L) {
                firstRange.last + 1L
            } else {
                0L
            }
        }
    }

    fun markCompleted(finalPartLength: Long) {
        val safe = maxOf(downloadedBytes, finalPartLength)
        if (safe > 0L) {
            recordWrittenRange(0L, safe)
        }
        downloadedBytes = safe
        contiguousFromZeroBytes = maxOf(contiguousFromZeroBytes, safe)
        isCompleted = true
    }

    fun currentContiguousFromZero(): Long {
        if (isCompleted) {
            return if (partSizeBytes > 0L) maxOf(partSizeBytes, downloadedBytes) else downloadedBytes
        }
        synchronized(rangeLock) {
            return if (writtenRanges.isNotEmpty()) {
                contiguousFromZeroBytes
            } else {
                downloadedBytes
            }
        }
    }

    fun availableContiguousLengthFrom(localOffset: Long, diskLen: Long): Long {
        if (localOffset < 0L) return 0L
        if (isCompleted) {
            val len = maxOf(downloadedBytes, diskLen)
            return (len - localOffset).coerceAtLeast(0L)
        }
        synchronized(rangeLock) {
            if (writtenRanges.isEmpty()) {
                val flushedLen = minOf(downloadedBytes, diskLen)
                return (flushedLen - localOffset).coerceAtLeast(0L)
            }
            for (r in writtenRanges) {
                if (localOffset in r) {
                    val endExclusive = minOf(r.last + 1L, diskLen)
                    return (endExclusive - localOffset).coerceAtLeast(0L)
                }
                if (r.first > localOffset) break
            }
            return 0L
        }
    }
}

/**
 * Sesi streaming progresif thread-safe yang menjembatani coroutine pengunduh bagian Telegram
 * dengan `ProgressiveTelegramDataSource` milik Media3 ExoPlayer.
 */
class ProgressiveMediaSession(
    val itemId: String,
    val totalBytes: Long,
    val slots: List<ProgressiveMediaPartSlot>,
    private val onSeekByteOffsetRequested: ((Long) -> Unit)? = null
) {
    private val lock = Object()

    @Volatile
    var assembledFinalFile: File? = null
        private set

    @Volatile
    var failureError: Throwable? = null
        private set

    @Volatile
    var isCancelled: Boolean = false
        private set

    @Volatile
    private var lastRequestedSeekBucket: Long = -1L

    @Volatile
    var seekMapCalibrator: SeekMapCalibrator? = null
        private set

    fun updateSeekMap(seekMap: SeekMap) {
        if (seekMap.isSeekable && seekMap.durationUs > 0L) {
            seekMapCalibrator = SeekMapCalibrator(seekMap)
        }
    }

    fun updateCalibrator(calibrator: SeekMapCalibrator) {
        if (calibrator.isSeekable) {
            seekMapCalibrator = calibrator
        }
    }

    fun targetByteOffsetForFraction(fraction: Float): Long {
        val clamped = fraction.coerceIn(0f, 1f)
        val calibrator = seekMapCalibrator
        if (calibrator != null && calibrator.isSeekable) {
            return calibrator.targetByteOffsetForTimeFraction(clamped, totalBytes)
        }
        return if (totalBytes > 0L) (totalBytes.toDouble() * clamped.toDouble()).toLong().coerceIn(0L, totalBytes - 1L) else 0L
    }

    fun calibratedBufferedFraction(): Float {
        if (assembledFinalFile?.exists() == true) return 1f
        val contiguous = currentContiguousAvailableBytes()
        if (totalBytes <= 0L) return 0f
        if (contiguous >= totalBytes) return 1f
        val calibrator = seekMapCalibrator
        val calibrated = calibrator?.playableTimeFractionForContiguousBytes(contiguous, totalBytes)
        if (calibrated != null) return calibrated
        return (contiguous.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
    }

    fun isOffsetBuffered(byteOffset: Long): Boolean {
        if (assembledFinalFile?.exists() == true) return true
        if (byteOffset < 0L) return false
        val slot = findSlotForOffset(byteOffset) ?: return false
        val localOff = (byteOffset - slot.startOffset).coerceAtLeast(0L)
        val diskLen = if (slot.isCompleted) Long.MAX_VALUE else if (slot.file.exists()) slot.file.length() else 0L
        return slot.availableContiguousLengthFrom(localOff, diskLen) > 0L
    }

    fun isTimeFractionBuffered(fraction: Float): Boolean {
        if (assembledFinalFile?.exists() == true) return true
        val targetOffset = targetByteOffsetForFraction(fraction)
        return isOffsetBuffered(targetOffset)
    }

    fun findSlotForOffset(position: Long): ProgressiveMediaPartSlot? {
        if (slots.isEmpty() || position < 0L) return null
        for (i in slots.indices) {
            val slot = slots[i]
            val slotEnd = if (slot.partSizeBytes > 0L) {
                slot.startOffset + slot.partSizeBytes
            } else if (i == slots.lastIndex && totalBytes > slot.startOffset) {
                totalBytes
            } else {
                Long.MAX_VALUE
            }
            if (position >= slot.startOffset && position < slotEnd) {
                return slot
            }
        }
        return if (position == 0L) slots.firstOrNull() else null
    }

    fun onPartProgress(partIndex: Int, flushedBytes: Long) {
        val slot = slots.firstOrNull { it.partIndex == partIndex } ?: return
        slot.recordLinearProgress(flushedBytes)
        synchronized(lock) {
            lock.notifyAll()
        }
    }

    fun onPartRangeFlushed(partIndex: Int, localStart: Long, localEndExclusive: Long) {
        val slot = slots.firstOrNull { it.partIndex == partIndex } ?: return
        slot.recordWrittenRange(localStart, localEndExclusive)
        synchronized(lock) {
            lock.notifyAll()
        }
    }

    fun onPartCompleted(partIndex: Int, finalPartLength: Long) {
        val slot = slots.firstOrNull { it.partIndex == partIndex } ?: return
        slot.markCompleted(finalPartLength)
        synchronized(lock) {
            lock.notifyAll()
        }
    }

    fun onAssembledComplete(finalFile: File) {
        assembledFinalFile = finalFile
        synchronized(lock) {
            lock.notifyAll()
        }
    }

    fun onFailed(error: Throwable) {
        failureError = error
        synchronized(lock) {
            lock.notifyAll()
        }
    }

    fun cancel() {
        isCancelled = true
        synchronized(lock) {
            lock.notifyAll()
        }
    }

    fun requestSeekHint(byteOffset: Long) {
        val slot = findSlotForOffset(byteOffset) ?: return
        val bucket = (byteOffset.coerceAtLeast(0L)) / (128L * 1024L)
        if (!slot.isCompleted && lastRequestedSeekBucket != bucket) {
            lastRequestedSeekBucket = bucket
            runCatching { onSeekByteOffsetRequested?.invoke(byteOffset) }
        }
    }

    fun currentContiguousAvailableBytes(): Long {
        if (assembledFinalFile?.exists() == true) {
            return totalBytes.coerceAtLeast(assembledFinalFile?.length() ?: 0L)
        }
        var contiguous = 0L
        for (slot in slots) {
            if (slot.isCompleted) {
                val len = if (slot.partSizeBytes > 0L) slot.partSizeBytes else slot.downloadedBytes
                contiguous += len
            } else {
                contiguous += slot.currentContiguousFromZero()
                break
            }
        }
        return if (totalBytes > 0L) contiguous.coerceIn(0L, totalBytes) else contiguous
    }

    data class ReadTarget(
        val file: File,
        val fileOffset: Long,
        val availableBytes: Long,
        val partIndex: Int
    )

    /**
     * Menunggu hingga minimal 1 byte pada `position` tersedia untuk dibaca (dari file gabungan akhir
     * atau langsung dari slot `part_XXX.bin` tanpa menyalin ulang).
     */
    @Throws(IOException::class)
    fun awaitReadableTarget(position: Long): ReadTarget? {
        if (totalBytes > 0L && position >= totalBytes) {
            return null
        }

        while (true) {
            if (isCancelled) {
                throw InterruptedIOException("Streaming pratinjau dibatalkan.")
            }
            failureError?.let { err ->
                throw IOException("Gagal memuat media dari Telegram: ${err.message}", err)
            }

            val finalFile = assembledFinalFile
            if (finalFile != null && finalFile.exists()) {
                val len = finalFile.length()
                if (position >= len) {
                    return null
                }
                return ReadTarget(
                    file = finalFile,
                    fileOffset = position,
                    availableBytes = (len - position).coerceAtLeast(0L),
                    partIndex = -1
                )
            }

            val slot = findSlotForOffset(position)
            if (slot == null) {
                if (totalBytes > 0L && position >= totalBytes) return null
                throw IOException("Offset stream $position di luar rentang bagian file.")
            }

            val localOffset = (position - slot.startOffset).coerceAtLeast(0L)
            val diskLen = if (slot.file.exists()) slot.file.length() else 0L
            val availInSlot = slot.availableContiguousLengthFrom(localOffset, diskLen)
            if (availInSlot > 0L && slot.file.exists()) {
                return ReadTarget(
                    file = slot.file,
                    fileOffset = localOffset,
                    availableBytes = availInSlot,
                    partIndex = slot.partIndex
                )
            }

            // Jika part sudah selesai penuh dan fileOffset melebihi panjang part, cek part berikutnya atau EOF
            if (slot.isCompleted && localOffset >= maxOf(slot.downloadedBytes, diskLen)) {
                val nextSlot = slots.firstOrNull { it.partIndex > slot.partIndex }
                if (nextSlot == null) {
                    return null
                }
            }

            if (!slot.isCompleted) {
                val bucket = (position.coerceAtLeast(0L)) / (128L * 1024L)
                if (lastRequestedSeekBucket != bucket) {
                    lastRequestedSeekBucket = bucket
                    runCatching { onSeekByteOffsetRequested?.invoke(position) }
                }
            }

            synchronized(lock) {
                if (isCancelled || failureError != null || assembledFinalFile != null) {
                    return@synchronized
                }
                val recheckDisk = if (slot.file.exists()) slot.file.length() else 0L
                if (slot.availableContiguousLengthFrom(localOffset, recheckDisk) > 0L) {
                    return@synchronized
                }
                try {
                    lock.wait(80L)
                } catch (ie: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw InterruptedIOException("Pembacaan stream terinterupsi.")
                }
            }
        }
    }
}

/**
 * Custom Media3 DataSource (`tgstream://preview/<itemId>`) yang membaca byte langsung dari
 * file `part_XXX.bin` atau file akhir secara zero-copy agar video/audio Telegram berputar mulus
 * tanpa re-prepare decoder maupun snapshot copying.
 */
@OptIn(UnstableApi::class)
class ProgressiveTelegramDataSource(
    private val defaultDataSource: DataSource,
    private val sessionProvider: (String) -> ProgressiveMediaSession?
) : BaseDataSource(/* isNetwork = */ true) {

    private var activeUri: Uri? = null
    private var activeSession: ProgressiveMediaSession? = null
    private var usingFallbackDefault = false
    private var currentPosition = 0L
    private var bytesRemaining = C.LENGTH_UNSET.toLong()
    private var opened = false

    private val openPartReaders = HashMap<Int, Pair<String, RandomAccessFile>>()

    @Throws(IOException::class)
    override fun open(dataSpec: DataSpec): Long {
        val uri = dataSpec.uri
        activeUri = uri

        if (uri.scheme != SCHEME_TG_STREAM) {
            usingFallbackDefault = true
            return defaultDataSource.open(dataSpec)
        }

        usingFallbackDefault = false
        val itemId = uri.lastPathSegment
            ?.takeIf { it.isNotBlank() }
            ?: throw IOException("URI streaming tidak memiliki itemId: $uri")

        val session = sessionProvider(itemId)
            ?: throw IOException("Sesi streaming progresif tidak ditemukan untuk item $itemId")

        activeSession = session
        transferInitializing(dataSpec)

        val totalLen = session.totalBytes.coerceAtLeast(0L)
        if (totalLen > 0L && dataSpec.position > totalLen) {
            throw IOException("Posisi seek (${dataSpec.position}) melebihi panjang file ($totalLen).")
        }

        currentPosition = dataSpec.position.coerceAtLeast(0L)
        bytesRemaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
            dataSpec.length
        } else if (totalLen > 0L) {
            (totalLen - currentPosition).coerceAtLeast(0L)
        } else {
            C.LENGTH_UNSET.toLong()
        }

        opened = true
        transferStarted(dataSpec)
        return bytesRemaining
    }

    @Throws(IOException::class)
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (usingFallbackDefault) {
            return defaultDataSource.read(buffer, offset, length)
        }
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT

        val session = activeSession ?: return C.RESULT_END_OF_INPUT
        val maxToRead = if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
            minOf(length.toLong(), bytesRemaining).toInt()
        } else {
            length
        }
        if (maxToRead <= 0) return C.RESULT_END_OF_INPUT

        val target = session.awaitReadableTarget(currentPosition) ?: return C.RESULT_END_OF_INPUT
        val readCountLimit = minOf(maxToRead.toLong(), target.availableBytes).toInt().coerceAtLeast(1)

        val raf = getOrOpenReader(target.partIndex, target.file)
        val bytesRead = synchronized(raf) {
            raf.seek(target.fileOffset)
            raf.read(buffer, offset, readCountLimit)
        }

        if (bytesRead <= 0) {
            return if (session.totalBytes > 0L && currentPosition >= session.totalBytes) {
                C.RESULT_END_OF_INPUT
            } else {
                0
            }
        }

        currentPosition += bytesRead
        if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
            bytesRemaining = (bytesRemaining - bytesRead).coerceAtLeast(0L)
        }
        bytesTransferred(bytesRead)
        return bytesRead
    }

    private fun getOrOpenReader(partIndex: Int, file: File): RandomAccessFile {
        val existing = openPartReaders[partIndex]
        if (existing != null && existing.first == file.absolutePath) {
            return existing.second
        }
        existing?.let { runCatching { it.second.close() } }
        val newRaf = RandomAccessFile(file, "r")
        openPartReaders[partIndex] = file.absolutePath to newRaf
        return newRaf
    }

    override fun getUri(): Uri? {
        return if (usingFallbackDefault) defaultDataSource.uri else activeUri
    }

    override fun close() {
        activeUri = null
        activeSession = null
        for ((_, pair) in openPartReaders) {
            runCatching { pair.second.close() }
        }
        openPartReaders.clear()
        if (usingFallbackDefault) {
            usingFallbackDefault = false
            defaultDataSource.close()
        } else if (opened) {
            opened = false
            transferEnded()
        }
    }

    class Factory(
        private val defaultDataSourceFactory: DataSource.Factory,
        private val sessionProvider: (String) -> ProgressiveMediaSession?
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource {
            return ProgressiveTelegramDataSource(
                defaultDataSource = defaultDataSourceFactory.createDataSource(),
                sessionProvider = sessionProvider
            )
        }
    }

    companion object {
        const val SCHEME_TG_STREAM = "tgstream"

        fun buildStreamUri(itemId: String): Uri {
            return Uri.Builder()
                .scheme(SCHEME_TG_STREAM)
                .authority("preview")
                .appendPath(itemId)
                .build()
        }
    }
}
