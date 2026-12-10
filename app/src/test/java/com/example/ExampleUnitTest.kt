package com.example

import com.example.backup.FileAssembler
import com.example.backup.FileSplitter
import com.example.backup.IntegrityChecker
import com.example.backup.UniversalFileFormatResolver
import com.example.backup.UniversalFormatFamily
import com.example.data.db.BackupCategory
import com.example.security.SecureTokenStore
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExampleUnitTest {

    @Test
    fun universalFormatResolver_handlesCommonFormatsCorrectly() {
        val photo = UniversalFileFormatResolver.resolve("IMG_20261025.HEIC", "image/heic")
        assertEquals(BackupCategory.PHOTO, photo.backupCategory)
        assertEquals(UniversalFormatFamily.PHOTO, photo.formatFamily)
        assertEquals("heic", photo.extension)
        assertTrue(photo.supportsVisualThumbnail)

        val video = UniversalFileFormatResolver.resolve("clip_4k.mkv", "video/x-matroska")
        assertEquals(BackupCategory.VIDEO, video.backupCategory)
        assertEquals(UniversalFormatFamily.VIDEO, video.formatFamily)
        assertEquals("mkv", video.extension)
        assertTrue(video.supportsVisualThumbnail)

        val archive = UniversalFileFormatResolver.resolve("project_backup.tar.zst", null)
        assertEquals(BackupCategory.FILE, archive.backupCategory)
        assertEquals(UniversalFormatFamily.ARCHIVE, archive.formatFamily)
        assertEquals("zst", archive.extension)
        assertFalse(archive.supportsVisualThumbnail)
    }

    @Test
    fun universalFormatResolver_handlesUnknownExtensionWithSafeFallback() {
        val unknown = UniversalFileFormatResolver.resolve("sensor_dump_v2.gfarcustom", null)
        assertEquals("sensor_dump_v2.gfarcustom", unknown.preservedFileName)
        assertEquals("gfarcustom", unknown.extension)
        assertEquals("application/octet-stream", unknown.resolvedMimeType)
        assertEquals(BackupCategory.FILE, unknown.backupCategory)
        assertEquals(UniversalFormatFamily.UNKNOWN_BINARY, unknown.formatFamily)
        assertFalse(unknown.supportsVisualThumbnail)
        assertEquals("GFARCU", unknown.badgeText)
    }

    @Test
    fun universalFormatResolver_handlesEmptyOrWrongMimeTypeUsingExtension() {
        // Wrong MIME type ("text/plain") reported for a PNG image or MP4 video
        val mislabeledPhoto = UniversalFileFormatResolver.resolve("scan_receipt.png", "text/plain")
        assertEquals(BackupCategory.PHOTO, mislabeledPhoto.backupCategory)
        assertTrue(mislabeledPhoto.resolvedMimeType.startsWith("image/"))
        assertTrue(mislabeledPhoto.supportsVisualThumbnail)

        // Empty MIME type on a SQLite database file
        val emptyMimeDb = UniversalFileFormatResolver.resolve("local_store.sqlite3", "")
        assertEquals(BackupCategory.FILE, emptyMimeDb.backupCategory)
        assertEquals(UniversalFormatFamily.DATABASE, emptyMimeDb.formatFamily)
        assertEquals("application/vnd.sqlite3", emptyMimeDb.resolvedMimeType)
    }

    @Test
    fun universalFormatResolver_handlesExtensionlessFilesWithoutAlteringName() {
        val noExtBinary = UniversalFileFormatResolver.resolve("Makefile", null)
        assertEquals("Makefile", noExtBinary.preservedFileName)
        assertEquals("", noExtBinary.extension)
        assertEquals("application/octet-stream", noExtBinary.resolvedMimeType)
        assertEquals(BackupCategory.FILE, noExtBinary.backupCategory)
        assertEquals("BIN", noExtBinary.badgeText)

        val dotFile = UniversalFileFormatResolver.resolve(".env", "text/plain")
        assertEquals(".env", dotFile.preservedFileName)
        assertEquals(BackupCategory.FILE, dotFile.backupCategory)
        assertEquals(UniversalFormatFamily.CODE_CONFIG, dotFile.formatFamily)
    }

    @Test
    fun fileSplitter_and_telegramLimitValidator_handleLargeFilesSafely() {
        val maxChunk = 15L * 1024L * 1024L // 15 MiB
        val totalSize = 35L * 1024L * 1024L // 35 MiB -> 15 + 15 + 5
        val parts = FileSplitter.calculateParts(totalSize, maxChunk)

        assertEquals(3, parts.size)
        assertEquals(1, parts[0].partIndex)
        assertEquals(0L, parts[0].offsetBytes)
        assertEquals(maxChunk, parts[0].lengthBytes)

        assertEquals(2, parts[1].partIndex)
        assertEquals(maxChunk, parts[1].offsetBytes)
        assertEquals(maxChunk, parts[1].lengthBytes)

        assertEquals(3, parts[2].partIndex)
        assertEquals(maxChunk * 2, parts[2].offsetBytes)
        assertEquals(5L * 1024L * 1024L, parts[2].lengthBytes)

        // Reject 0-byte empty files and files exceeding max supported parts
        assertTrue(UniversalFileFormatResolver.validateSizeAgainstTelegramLimits(0L, 15).isFailure)
        assertTrue(UniversalFileFormatResolver.validateSizeAgainstTelegramLimits(totalSize, 15).isSuccess)
        val excessiveSize = 1005L * 15L * 1024L * 1024L
        assertTrue(UniversalFileFormatResolver.validateSizeAgainstTelegramLimits(excessiveSize, 15).isFailure)
    }

    @Test
    fun fileAssembler_restoresByteIdenticalContentForUnknownAndExtensionlessLargeMultiPartFile() = runBlocking {
        val tempDir = File(System.getProperty("java.io.tmpdir"), "gfar_univ_test_${System.currentTimeMillis()}").apply {
            mkdirs()
        }
        try {
            // Simulate a 3-part binary file with arbitrary non-UTF8 bytes and no extension
            val originalBytes = ByteArray(128 * 1024) { idx -> ((idx * 31 + 17) and 0xFF).toByte() }
            val originalFile = File(tempDir, "RAW_FIRMWARE_BLOB_NO_EXT").apply {
                writeBytes(originalBytes)
            }
            val expectedSha256 = IntegrityChecker.computeFileSha256(originalFile)

            val part1Bytes = originalBytes.copyOfRange(0, 50 * 1024)
            val part2Bytes = originalBytes.copyOfRange(50 * 1024, 100 * 1024)
            val part3Bytes = originalBytes.copyOfRange(100 * 1024, originalBytes.size)

            val part1 = File(tempDir, "part_001.bin").apply { writeBytes(part1Bytes) }
            val part2 = File(tempDir, "part_002.bin").apply { writeBytes(part2Bytes) }
            val part3 = File(tempDir, "part_003.bin").apply { writeBytes(part3Bytes) }

            val restoredFile = File(tempDir, originalFile.name)
            val verified = FileAssembler.assembleAndVerify(
                orderedPartFiles = listOf(part1, part2, part3),
                destinationFile = restoredFile,
                expectedTotalSize = originalBytes.size.toLong(),
                expectedSha256 = expectedSha256
            )

            assertTrue(verified)
            assertTrue(restoredFile.exists())
            assertEquals("RAW_FIRMWARE_BLOB_NO_EXT", restoredFile.name)
            assertEquals(originalBytes.size.toLong(), restoredFile.length())
            assertArrayEquals(originalBytes, restoredFile.readBytes())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun secureTokenStore_redactsBotTokensFromLogsAndErrors() {
        val rawError = "Request failed for https://api.telegram.org/bot7123456789:AAH_xYz9876543210abcdefGHIJKLMN_123/sendDocument timeout"
        val sanitized = SecureTokenStore.redactSecrets(rawError)

        assertFalse(sanitized.contains("AAH_xYz9876543210abcdefGHIJKLMN_123"))
        assertTrue(sanitized.contains("[TOKEN_DIREDAKSI]"))
    }
}
