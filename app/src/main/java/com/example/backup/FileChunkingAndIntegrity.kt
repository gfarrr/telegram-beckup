package com.example.backup

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

data class PartSplitSpec(
    val partIndex: Int, // 1-based
    val totalParts: Int,
    val offsetBytes: Long,
    val lengthBytes: Long
)

class SourceFileSizeMismatchException(
    val expectedBytes: Long,
    val actualBytes: Long?,
    message: String
) : IllegalStateException(message)

data class MaterializedPartFile(
    val file: File,
    val partIndex: Int,
    val totalParts: Int,
    val sizeBytes: Long,
    val sha256: String,
    val isTempStagingFile: Boolean = true
)

/**
 * Menghitung SHA-256 secara streaming (tanpa memuat seluruh file ke RAM)
 * dan memvalidasi ukuran serta kelengkapan file asli tanpa konversi.
 */
object IntegrityChecker {

    private const val STREAM_BUFFER_SIZE = 128 * 1024 // 128 KiB
    private const val LOW_MEMORY_BUFFER_SIZE = 64 * 1024 // 64 KiB

    @Volatile
    private var lastTrimMemoryTimestampMs: Long = 0L

    @Volatile
    private var lastTrimMemoryLevel: Int = 0

    @Volatile
    private var simulatedLowMemoryBacking: Boolean = false

    var simulatedLowMemoryMode: Boolean
        get() = simulatedLowMemoryBacking
        set(value) {
            simulatedLowMemoryBacking = value
            if (!value) {
                lastTrimMemoryTimestampMs = 0L
                lastTrimMemoryLevel = 0
            }
        }

    fun onTrimMemorySignal(level: Int) {
        lastTrimMemoryLevel = level
        lastTrimMemoryTimestampMs = System.currentTimeMillis()
    }

    fun resolveAdaptiveBufferSize(preferredBytes: Int = STREAM_BUFFER_SIZE): Int {
        if (isHeapMemoryConstrained()) {
            return LOW_MEMORY_BUFFER_SIZE
        }
        val isRealMemoryTrim = lastTrimMemoryLevel >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW &&
            lastTrimMemoryLevel != android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        val recentlyTrimmed = isRealMemoryTrim &&
            (System.currentTimeMillis() - lastTrimMemoryTimestampMs) < 30_000L
        if (recentlyTrimmed) {
            return LOW_MEMORY_BUFFER_SIZE
        }
        return preferredBytes.coerceIn(LOW_MEMORY_BUFFER_SIZE, 1024 * 1024)
    }

    /**
     * Membuka stream byte asli (tanpa konversi / tanpa penghapusan EXIF pada Android 10+).
     */
    fun openOriginalInputStream(context: Context, uri: Uri): InputStream? {
        if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
            val file = File(uri.path!!)
            if (file.exists()) {
                return runCatching { FileInputStream(file) }.getOrNull()
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && uri.authority == MediaStore.AUTHORITY) {
            val hasMediaLocation = androidx.core.content.ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.ACCESS_MEDIA_LOCATION
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (hasMediaLocation) {
                val originalStream = runCatching {
                    val originalUri = MediaStore.setRequireOriginal(uri)
                    context.contentResolver.openInputStream(originalUri)
                }.getOrNull()
                if (originalStream != null) return originalStream
            }
        }
        return context.contentResolver.openInputStream(uri)
    }

    suspend fun computeSha256AndSize(
        context: Context,
        uri: Uri
    ): Pair<String, Long> = withContext(Dispatchers.IO) {
        val digest = MessageDigest.getInstance("SHA-256")
        var totalBytes = 0L
        val inputStream = openOriginalInputStream(context, uri)
            ?: throw IllegalStateException("Tidak dapat membuka stream dari URI sumber.")

        val bufSize = resolveAdaptiveBufferSize(STREAM_BUFFER_SIZE)
        inputStream.use { stream ->
            val buffer = ByteArray(bufSize)
            var read: Int
            while (stream.read(buffer).also { read = it } != -1) {
                coroutineContext.ensureActive()
                digest.update(buffer, 0, read)
                totalBytes += read
            }
        }
        val hashHex = bytesToHex(digest.digest())
        hashHex to totalBytes
    }

    suspend fun computeFileSha256(file: File): String = withContext(Dispatchers.IO) {
        val digest = MessageDigest.getInstance("SHA-256")
        val bufSize = resolveAdaptiveBufferSize(STREAM_BUFFER_SIZE)
        FileInputStream(file).use { stream ->
            val buffer = ByteArray(bufSize)
            var read: Int
            while (stream.read(buffer).also { read = it } != -1) {
                coroutineContext.ensureActive()
                digest.update(buffer, 0, read)
            }
        }
        bytesToHex(digest.digest())
    }

    private val HEX_CHARS = charArrayOf(
        '0', '1', '2', '3', '4', '5', '6', '7',
        '8', '9', 'a', 'b', 'c', 'd', 'e', 'f'
    )

    /**
     * Mengubah array byte digest menjadi string heksadesimal lowercase tanpa alokasi objek String per-byte
     * atau pemanggilan String.format berulang (mengurangi alokasi 32 objek String per hash).
     */
    fun bytesToHex(bytes: ByteArray, limitBytes: Int = bytes.size): String {
        val count = limitBytes.coerceIn(0, bytes.size)
        if (count == 0) return ""
        val out = CharArray(count * 2)
        var j = 0
        for (i in 0 until count) {
            val v = bytes[i].toInt() and 0xFF
            out[j++] = HEX_CHARS[v ushr 4]
            out[j++] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }

    fun hasEnoughFreeDiskSpace(directory: File, requiredBytes: Long): Boolean {
        return try {
            val targetDir = if (directory.exists()) directory else Environment.getDataDirectory()
            val safetyMarginBytes = 20L * 1024L * 1024L // 20 MiB buffer
            val stat = StatFs(targetDir.absolutePath)
            val available = if (stat.totalBytes > 0L) {
                stat.availableBytes
            } else {
                targetDir.usableSpace
            }
            if (available <= 0L) true else available > (requiredBytes + safetyMarginBytes)
        } catch (e: Exception) {
            true
        }
    }

    /**
     * Memeriksa apakah memori heap JVM perangkat sedang tertekan sehingga konkurensi perlu ditahan
     * guna mencegah OutOfMemoryError (OOM) saat beberapa file besar diproses bersamaan.
     */
    fun isHeapMemoryConstrained(): Boolean {
        if (simulatedLowMemoryMode) return true
        return try {
            val runtime = Runtime.getRuntime()
            val maxMemory = runtime.maxMemory()
            if (maxMemory <= 0L || maxMemory == Long.MAX_VALUE) return false
            val usedMemory = runtime.totalMemory() - runtime.freeMemory()
            val availableHeap = maxMemory - usedMemory
            availableHeap < (8L * 1024L * 1024L) && (usedMemory.toDouble() / maxMemory.toDouble()) > 0.94
        } catch (_: Throwable) {
            false
        }
    }
}

/**
 * Memecah file besar menjadi bagian maksimal N MiB (default 15 MiB) secara streaming
 * agar aman terhadap batas unduhan getFile Telegram Bot API (~20 MB).
 */
object FileSplitter {
    private val SAFE_FILE_NAME_REGEX = Regex("[^a-zA-Z0-9._-]")

    fun calculateParts(totalSizeBytes: Long, maxPartSizeBytes: Long): List<PartSplitSpec> {
        if (totalSizeBytes <= 0L) {
            return listOf(PartSplitSpec(1, 1, 0L, 0L))
        }
        val safeChunk = maxPartSizeBytes.coerceAtLeast(1024L * 1024L)
        val totalParts = ((totalSizeBytes + safeChunk - 1) / safeChunk).toInt().coerceAtLeast(1)
        val specs = ArrayList<PartSplitSpec>(totalParts)
        var offset = 0L
        for (idx in 1..totalParts) {
            val remaining = totalSizeBytes - offset
            val length = minOf(safeChunk, remaining)
            specs.add(
                PartSplitSpec(
                    partIndex = idx,
                    totalParts = totalParts,
                    offsetBytes = offset,
                    lengthBytes = length
                )
            )
            offset += length
        }
        return specs
    }

    /**
     * Membuat satu bagian sementara di cacheDir hanya saat bagian tersebut akan diunggah,
     * atau menggunakan jalur cepat zero-copy untuk file tunggal lokal yang sudah ada di disk.
     */
    suspend fun materializeSinglePart(
        context: Context,
        sourceUri: Uri,
        itemId: String,
        originalFileName: String,
        spec: PartSplitSpec,
        fullFileDigest: MessageDigest? = null,
        bufferSizeBytes: Int = 256 * 1024,
        onProgressBytes: ((Long) -> Unit)? = null
    ): MaterializedPartFile = withContext(Dispatchers.IO) {
        val safeBufSize = IntegrityChecker.resolveAdaptiveBufferSize(bufferSizeBytes)

        // Jalur cepat Zero-Copy untuk file lokal 1 bagian: baca hash langsung tanpa menyalin ulang ke disk
        if (spec.totalParts == 1 && spec.offsetBytes == 0L && sourceUri.scheme == "file" && !sourceUri.path.isNullOrBlank()) {
            val directFile = File(sourceUri.path!!)
            if (directFile.exists() && directFile.isFile && directFile.canRead() && directFile.length() == spec.lengthBytes) {
                val digest = MessageDigest.getInstance("SHA-256")
                var readTotal = 0L
                var lastReported = 0L
                FileInputStream(directFile).use { input ->
                    val buffer = ByteArray(safeBufSize)
                    var read: Int
                    while (input.read(buffer).also { read = it } != -1) {
                        coroutineContext.ensureActive()
                        digest.update(buffer, 0, read)
                        fullFileDigest?.update(buffer, 0, read)
                        readTotal += read
                        if (readTotal - lastReported >= 512 * 1024L || readTotal == spec.lengthBytes) {
                            lastReported = readTotal
                            onProgressBytes?.invoke(readTotal)
                        }
                    }
                }
                if (readTotal == spec.lengthBytes) {
                    val sha256Hex = IntegrityChecker.bytesToHex(digest.digest())
                    return@withContext MaterializedPartFile(
                        file = directFile,
                        partIndex = spec.partIndex,
                        totalParts = spec.totalParts,
                        sizeBytes = readTotal,
                        sha256 = sha256Hex,
                        isTempStagingFile = false
                    )
                }
            }
        }

        val stagingDir = File(context.cacheDir, "backup_staging").apply { mkdirs() }
        if (!IntegrityChecker.hasEnoughFreeDiskSpace(stagingDir, spec.lengthBytes)) {
            throw IllegalStateException(
                "Ruang penyimpanan perangkat tidak cukup untuk menyiapkan bagian file (${spec.lengthBytes / (1024 * 1024)} MB)."
            )
        }

        val partSuffix = if (spec.totalParts == 1) {
            originalFileName
        } else {
            "%s.part%03dof%03d".format(originalFileName, spec.partIndex, spec.totalParts)
        }
        val safeLocalName = "${itemId}_p${spec.partIndex}_${partSuffix.replace(SAFE_FILE_NAME_REGEX, "_")}"
        val outFile = File(stagingDir, safeLocalName)

        val digest = MessageDigest.getInstance("SHA-256")
        var writtenBytes = 0L
        var lastReportedBytes = 0L
        var unexpectedTrailingByte = false

        val inputStream = if (spec.offsetBytes > 0L) {
            openSeekableStreamAtOffset(context, sourceUri, spec.offsetBytes)
                ?: IntegrityChecker.openOriginalInputStream(context, sourceUri)?.also { stream ->
                    skipFully(stream, spec.offsetBytes)
                }
        } else {
            IntegrityChecker.openOriginalInputStream(context, sourceUri)
        } ?: throw java.io.FileNotFoundException("File sumber tidak dapat diakses lagi ($sourceUri).")

        inputStream.use { input ->
            java.io.BufferedOutputStream(FileOutputStream(outFile), safeBufSize.coerceAtLeast(256 * 1024)).use { output ->
                val buffer = ByteArray(safeBufSize)
                var remaining = spec.lengthBytes
                while (remaining > 0) {
                    coroutineContext.ensureActive()
                    val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                    val read = input.read(buffer, 0, toRead)
                    if (read == -1) break
                    output.write(buffer, 0, read)
                    digest.update(buffer, 0, read)
                    fullFileDigest?.update(buffer, 0, read)
                    writtenBytes += read
                    remaining -= read
                    if (writtenBytes - lastReportedBytes >= 512 * 1024L || remaining == 0L) {
                        lastReportedBytes = writtenBytes
                        onProgressBytes?.invoke(writtenBytes)
                    }
                }
                if (remaining == 0L && spec.partIndex == spec.totalParts) {
                    if (input.read() != -1) {
                        unexpectedTrailingByte = true
                    }
                }
                output.flush()
            }
        }

        if (writtenBytes != spec.lengthBytes || unexpectedTrailingByte) {
            outFile.delete()
            val observedBytes = if (unexpectedTrailingByte) null else writtenBytes
            throw SourceFileSizeMismatchException(
                expectedBytes = spec.lengthBytes,
                actualBytes = observedBytes,
                message = "File sumber berubah ukuran saat pembacaan bagian ${spec.partIndex}/${spec.totalParts}."
            )
        }

        val sha256Hex = IntegrityChecker.bytesToHex(digest.digest())
        MaterializedPartFile(
            file = outFile,
            partIndex = spec.partIndex,
            totalParts = spec.totalParts,
            sizeBytes = writtenBytes,
            sha256 = sha256Hex,
            isTempStagingFile = true
        )
    }

    private fun openSeekableStreamAtOffset(
        context: Context,
        sourceUri: Uri,
        offsetBytes: Long
    ): InputStream? {
        if (offsetBytes <= 0L) return null
        if (sourceUri.scheme == "file" && !sourceUri.path.isNullOrBlank()) {
            val file = File(sourceUri.path!!)
            if (file.exists() && file.canRead()) {
                val fis = FileInputStream(file)
                return try {
                    val ch = fis.channel
                    if (ch.size() < offsetBytes) {
                        fis.close()
                        null
                    } else {
                        ch.position(offsetBytes)
                        fis
                    }
                } catch (_: Throwable) {
                    runCatching { fis.close() }
                    null
                }
            }
        }
        val pfd = runCatching {
            context.contentResolver.openFileDescriptor(sourceUri, "r")
        }.getOrNull() ?: return null
        val autoStream = android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd)
        return try {
            val ch = autoStream.channel
            val chSize = runCatching { ch.size() }.getOrDefault(-1L)
            if (chSize >= 0L && chSize < offsetBytes) {
                autoStream.close()
                null
            } else {
                ch.position(offsetBytes)
                autoStream
            }
        } catch (_: Throwable) {
            runCatching { autoStream.close() }
            null
        }
    }

    private suspend fun skipFully(input: InputStream, bytesToSkip: Long) {
        var remaining = bytesToSkip
        val discardBuffer = ByteArray(IntegrityChecker.resolveAdaptiveBufferSize(256 * 1024))
        while (remaining > 0) {
            kotlin.coroutines.coroutineContext.ensureActive()
            val skipped = input.skip(remaining)
            if (skipped > 0) {
                remaining -= skipped
            } else {
                val toRead = minOf(discardBuffer.size.toLong(), remaining).toInt()
                val read = input.read(discardBuffer, 0, toRead)
                if (read == -1) {
                    throw IllegalStateException("EOF tercapai sebelum offset bagian ditemukan.")
                }
                remaining -= read
            }
        }
    }
}

/**
 * Menyusun ulang bagian-bagian file yang diunduh saat Restore dan memverifikasi
 * integritas SHA-256 akhir terhadap hash file asli.
 */
object FileAssembler {

    suspend fun assembleAndVerify(
        orderedPartFiles: List<File>,
        destinationFile: File,
        expectedTotalSize: Long,
        expectedSha256: String,
        onProgressBytes: (Long) -> Unit = {},
        onStageChanged: (String) -> Unit = {}
    ): Boolean = withContext(Dispatchers.IO) {
        destinationFile.parentFile?.mkdirs()
        if (!IntegrityChecker.hasEnoughFreeDiskSpace(destinationFile.parentFile ?: destinationFile, expectedTotalSize)) {
            throw IllegalStateException("Ruang penyimpanan tidak cukup untuk menyusun file hasil restore.")
        }

        onStageChanged("ASSEMBLING")
        val digest = MessageDigest.getInstance("SHA-256")
        var totalWritten = 0L
        var lastReportedBytes = 0L
        val safeBufSize = IntegrityChecker.resolveAdaptiveBufferSize(512 * 1024)

        FileOutputStream(destinationFile).use { rawOut ->
            java.io.BufferedOutputStream(rawOut, safeBufSize).use { output ->
                val buffer = ByteArray(safeBufSize)
                for (partFile in orderedPartFiles) {
                    coroutineContext.ensureActive()
                    FileInputStream(partFile).use { input ->
                        var read: Int
                        while (input.read(buffer).also { read = it } != -1) {
                            coroutineContext.ensureActive()
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            totalWritten += read
                            if (totalWritten - lastReportedBytes >= 512 * 1024L || totalWritten >= expectedTotalSize) {
                                lastReportedBytes = totalWritten
                                onProgressBytes(totalWritten)
                            }
                        }
                    }
                }
                if (totalWritten != lastReportedBytes) {
                    onProgressBytes(totalWritten)
                }
                output.flush()
                rawOut.fd.sync()
            }
        }

        onStageChanged("VERIFYING")
        val actualSha256 = IntegrityChecker.bytesToHex(digest.digest())
        val isMatch = (totalWritten == expectedTotalSize) &&
            actualSha256.equals(expectedSha256, ignoreCase = true)

        if (!isMatch) {
            destinationFile.delete()
        }
        isMatch
    }
}
