package com.example.backup

import android.webkit.MimeTypeMap
import com.example.data.db.BackupCategory
import java.util.Locale

enum class UniversalFormatFamily(val displayLabel: String) {
    PHOTO("Foto / Gambar"),
    VIDEO("Video"),
    AUDIO("Audio"),
    DOCUMENT("Dokumen / Teks"),
    ARCHIVE("Arsip Terkompresi"),
    CODE_CONFIG("Kode / Konfigurasi"),
    APP_PACKAGE("Paket Aplikasi"),
    DATABASE("Database / Data"),
    UNKNOWN_BINARY("Biner / Universal")
}

data class UniversalFileDescriptor(
    val preservedFileName: String,
    val extension: String, // lowercase without dot, or "" if extensionless
    val resolvedMimeType: String, // never blank, defaults to application/octet-stream
    val backupCategory: BackupCategory, // PHOTO, VIDEO, or FILE (for main tabs)
    val formatFamily: UniversalFormatFamily, // Detailed family for UI icon & badge
    val supportsVisualThumbnail: Boolean,
    val badgeText: String // e.g. "JPG", "MP4", "DAT", "BIN" (for extensionless)
)

/**
 * Resolver format file universal tanpa whitelist pembatas.
 * Menggabungkan analisis nama file asli, ekstensi (termasuk tanpa ekstensi / ekstensi kustom),
 * dan MIME type dari ContentResolver dengan fallback aman ke application/octet-stream
 * serta kategori FILE agar semua jenis file dapat dicadangkan & dipulihkan secara utuh.
 */
object UniversalFileFormatResolver {

    // Maximum practical total file size supported via chunking (999 parts * chunkSizeMiB)
    const val MAX_SUPPORTED_PARTS = 999
    const val TELEGRAM_BOT_GETFILE_LIMIT_BYTES = 20L * 1024L * 1024L // 20 MiB hard limit on standard Bot API getFile
    const val TELEGRAM_BOT_SENDDOC_LIMIT_BYTES = 50L * 1024L * 1024L // 50 MiB limit on standard Bot API sendDocument

    private val photoExtensions = setOf(
        "jpg", "jpeg", "png", "webp", "heic", "heif", "gif", "bmp",
        "dng", "cr2", "nef", "arw", "rw2", "orf", "svg", "ico", "avif", "tif", "tiff"
    )

    private val androidThumbnailImageExtensions = setOf(
        "jpg", "jpeg", "png", "webp", "heic", "heif", "gif", "bmp", "avif"
    )

    private val videoExtensions = setOf(
        "mp4", "mov", "mkv", "webm", "avi", "3gp", "m4v", "ts", "mts", "flv", "wmv", "mpeg", "mpg"
    )

    private val androidThumbnailVideoExtensions = setOf(
        "mp4", "mov", "mkv", "webm", "3gp", "m4v"
    )

    private val audioExtensions = setOf(
        "mp3", "flac", "wav", "ogg", "oga", "opus", "m4a", "mp4a", "aac", "amr", "awb", "wma",
        "aiff", "aif", "aifc", "alac", "ape", "wv", "dsf", "dff", "mid", "midi", "xmf", "mxmf",
        "imy", "rtttl", "rtx", "ota", "weba", "caf", "mka", "mpga", "mp2", "mp1", "ac3", "eac3",
        "dts", "spx", "gsm"
    )

    private val documentExtensions = setOf(
        "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "odt", "ods", "odp",
        "txt", "rtf", "md", "csv", "tsv", "epub", "mobi", "pages", "numbers", "key"
    )

    private val archiveExtensions = setOf(
        "zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "xz", "zst", "iso", "dmg", "cab", "lz4"
    )

    private val codeConfigExtensions = setOf(
        "json", "xml", "yaml", "yml", "toml", "ini", "conf", "cfg", "env", "properties",
        "kt", "kts", "java", "py", "js", "ts", "tsx", "jsx", "html", "css", "scss",
        "c", "cpp", "h", "hpp", "rs", "go", "sh", "bat", "ps1", "sql", "graphql", "proto"
    )

    private val appPackageExtensions = setOf(
        "apk", "aab", "apks", "xapk", "dex", "jar", "so", "exe", "msi", "deb", "rpm", "appimage"
    )

    private val databaseExtensions = setOf(
        "db", "sqlite", "sqlite3", "realm", "mdb", "accdb", "parquet", "avro", "orc", "bak"
    )

    private val customExtensionMimeMap = mapOf(
        "mp3" to "audio/mpeg",
        "mpga" to "audio/mpeg",
        "mp2" to "audio/mpeg",
        "mp1" to "audio/mpeg",
        "flac" to "audio/flac",
        "wav" to "audio/wav",
        "ogg" to "audio/ogg",
        "oga" to "audio/ogg",
        "spx" to "audio/ogg",
        "opus" to "audio/opus",
        "m4a" to "audio/mp4",
        "mp4a" to "audio/mp4",
        "alac" to "audio/mp4",
        "aac" to "audio/aac",
        "amr" to "audio/amr",
        "awb" to "audio/amr-wb",
        "wma" to "audio/x-ms-wma",
        "aiff" to "audio/x-aiff",
        "aif" to "audio/x-aiff",
        "aifc" to "audio/x-aiff",
        "ape" to "audio/x-ape",
        "wv" to "audio/x-wavpack",
        "dsf" to "audio/x-dsf",
        "dff" to "audio/x-dff",
        "mid" to "audio/midi",
        "midi" to "audio/midi",
        "xmf" to "audio/midi",
        "mxmf" to "audio/mobile-xmf",
        "imy" to "audio/imelody",
        "rtttl" to "audio/midi",
        "rtx" to "audio/midi",
        "ota" to "audio/midi",
        "weba" to "audio/webm",
        "caf" to "audio/x-caf",
        "mka" to "audio/x-matroska",
        "ac3" to "audio/ac3",
        "eac3" to "audio/eac3",
        "dts" to "audio/vnd.dts",
        "gsm" to "audio/x-gsm",
        "mkv" to "video/x-matroska",
        "mov" to "video/quicktime",
        "heic" to "image/heic",
        "heif" to "image/heif",
        "avif" to "image/avif",
        "dng" to "image/x-adobe-dng",
        "apk" to "application/vnd.android.package-archive",
        "aab" to "application/x-authorware-bin",
        "7z" to "application/x-7z-compressed",
        "rar" to "application/vnd.rar",
        "tar" to "application/x-tar",
        "gz" to "application/gzip",
        "xz" to "application/x-xz",
        "zst" to "application/zstd",
        "json" to "application/json",
        "yaml" to "application/x-yaml",
        "yml" to "application/x-yaml",
        "toml" to "application/toml",
        "md" to "text/markdown",
        "csv" to "text/csv",
        "sql" to "application/sql",
        "db" to "application/vnd.sqlite3",
        "sqlite" to "application/vnd.sqlite3",
        "sqlite3" to "application/vnd.sqlite3"
    )

    private val VALID_EXTENSION_REGEX = Regex("^[a-z0-9_-]{1,20}$")
    private const val MAX_DESCRIPTOR_CACHE_SIZE = 512
    private val descriptorCache = object : LinkedHashMap<String, UniversalFileDescriptor>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, UniversalFileDescriptor>?): Boolean {
            return size > MAX_DESCRIPTOR_CACHE_SIZE
        }
    }

    fun clearCache() {
        synchronized(descriptorCache) {
            descriptorCache.clear()
        }
    }

    /**
     * Mengekstrak ekstensi file dengan aman.
     * Menangani dotfile (seperti `.env` atau `.gitignore`), nama tanpa ekstensi (`README`, `Makefile`),
     * dan ekstensi kustom/tidak dikenal (`.gfar`, `.custom123`).
     */
    fun extractExtension(fileName: String): String {
        val cleanName = fileName.trim().substringAfterLast('/').substringAfterLast('\\')
        if (cleanName.isEmpty()) return ""
        val lastDot = cleanName.lastIndexOf('.')
        if (lastDot <= 0 || lastDot == cleanName.length - 1) {
            // Dot at index 0 (e.g. ".bashrc") or no dot at all ("Makefile") or trailing dot ("file.")
            // If it's a known config dotfile like ".env", return "env" for icon classification while preserving name
            if (lastDot == 0 && cleanName.length > 1 && !cleanName.substring(1).contains('.')) {
                val dotName = cleanName.substring(1).lowercase(Locale.ROOT)
                if (dotName in codeConfigExtensions) return dotName
            }
            return ""
        }
        val rawExt = cleanName.substring(lastDot + 1).lowercase(Locale.ROOT)
        // Guard against abnormal extensions with spaces or special chars
        return if (rawExt.matches(VALID_EXTENSION_REGEX)) rawExt else ""
    }

    /**
     * Menentukan deskriptor file universal dari nama file dan MIME type yang dilaporkan OS.
     * Jika MIME type kosong, salah, atau `application/octet-stream`, sistem akan memeriksa ekstensi
     * dan tetap mengizinkan backup dengan fallback aman.
     */
    fun resolve(
        rawFileName: String?,
        reportedMimeType: String?
    ): UniversalFileDescriptor {
        val preservedName = rawFileName?.takeIf { it.isNotBlank() } ?: "unnamed_file"
        val cacheKey = if (reportedMimeType.isNullOrBlank()) {
            preservedName
        } else {
            "$preservedName|${reportedMimeType.trim()}"
        }
        synchronized(descriptorCache) {
            descriptorCache.get(cacheKey)?.let { return it }
        }

        val ext = extractExtension(preservedName)

        val cleanedReportedMime = reportedMimeType
            ?.trim()
            ?.lowercase(Locale.ROOT)
            ?.substringBefore(';') // strip "; charset=utf-8" if present
            ?.takeIf { it.contains('/') && it != "*/*" && it != "application/octet-stream" }

        val extBasedMime = if (ext.isNotEmpty()) {
            customExtensionMimeMap[ext]
                ?: runCatching { MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) }.getOrNull()
        } else null

        // Determine if reported MIME contradicts a very specific known extension (e.g., wrong MIME "text/plain" on a ".png" or ".mp4")
        val finalMime = when {
            ext in photoExtensions && (cleanedReportedMime == null || !cleanedReportedMime.startsWith("image/")) ->
                extBasedMime ?: "image/$ext"
            ext in videoExtensions && (cleanedReportedMime == null || !cleanedReportedMime.startsWith("video/")) ->
                extBasedMime ?: "video/$ext"
            ext in audioExtensions && (cleanedReportedMime == null || !cleanedReportedMime.startsWith("audio/")) ->
                extBasedMime ?: "audio/$ext"
            cleanedReportedMime != null -> cleanedReportedMime
            extBasedMime != null -> extBasedMime
            else -> "application/octet-stream"
        }

        val formatFamily = when {
            ext in photoExtensions || finalMime.startsWith("image/") -> UniversalFormatFamily.PHOTO
            ext in videoExtensions || finalMime.startsWith("video/") -> UniversalFormatFamily.VIDEO
            ext in audioExtensions || finalMime.startsWith("audio/") -> UniversalFormatFamily.AUDIO
            ext in archiveExtensions -> UniversalFormatFamily.ARCHIVE
            ext in appPackageExtensions || finalMime == "application/vnd.android.package-archive" ->
                UniversalFormatFamily.APP_PACKAGE
            ext in databaseExtensions -> UniversalFormatFamily.DATABASE
            ext in codeConfigExtensions || finalMime == "application/json" || finalMime == "application/xml" ->
                UniversalFormatFamily.CODE_CONFIG
            ext in documentExtensions || finalMime == "application/pdf" || finalMime.startsWith("text/") ->
                UniversalFormatFamily.DOCUMENT
            else -> UniversalFormatFamily.UNKNOWN_BINARY
        }

        val backupCategory = when (formatFamily) {
            UniversalFormatFamily.PHOTO -> BackupCategory.PHOTO
            UniversalFormatFamily.VIDEO -> BackupCategory.VIDEO
            UniversalFormatFamily.AUDIO -> BackupCategory.MUSIC
            else -> BackupCategory.FILE
        }

        val supportsThumbnail = when (formatFamily) {
            UniversalFormatFamily.PHOTO -> ext in androidThumbnailImageExtensions ||
                (ext.isEmpty() && finalMime in setOf("image/jpeg", "image/png", "image/webp", "image/gif", "image/bmp", "image/heic"))
            UniversalFormatFamily.VIDEO -> ext in androidThumbnailVideoExtensions ||
                (ext.isEmpty() && finalMime in setOf("video/mp4", "video/webm", "video/3gpp", "video/quicktime"))
            UniversalFormatFamily.AUDIO -> true
            else -> false
        }

        val badge = when {
            ext.isNotEmpty() -> ext.uppercase(Locale.ROOT).take(6)
            finalMime.startsWith("image/") -> "IMG"
            finalMime.startsWith("video/") -> "VID"
            finalMime.startsWith("audio/") -> "AUD"
            finalMime.startsWith("text/") -> "TXT"
            else -> "BIN"
        }

        return UniversalFileDescriptor(
            preservedFileName = preservedName,
            extension = ext,
            resolvedMimeType = finalMime,
            backupCategory = backupCategory,
            formatFamily = formatFamily,
            supportsVisualThumbnail = supportsThumbnail,
            badgeText = badge
        ).also { resolved ->
            synchronized(descriptorCache) {
                descriptorCache.put(cacheKey, resolved)
            }
        }
    }

    /**
     * Memvalidasi apakah ukuran file dapat ditangani oleh konfigurasi chunking Telegram Bot API saat ini.
     */
    fun validateSizeAgainstTelegramLimits(
        fileSizeBytes: Long,
        chunkSizeMiB: Int
    ): Result<Int> {
        if (fileSizeBytes <= 0L) {
            return Result.failure(
                IllegalArgumentException("File berukuran 0 byte (kosong) tidak dapat diunggah ke Telegram Bot API.")
            )
        }
        val safeChunkMiB = chunkSizeMiB.coerceIn(5, 19)
        val chunkBytes = safeChunkMiB.toLong() * 1024L * 1024L
        if (chunkBytes >= TELEGRAM_BOT_GETFILE_LIMIT_BYTES) {
            return Result.failure(
                IllegalStateException("Ukuran bagian ($safeChunkMiB MiB) melebihi batas unduhan getFile Telegram Bot API (20 MB).")
            )
        }
        val totalParts = ((fileSizeBytes + chunkBytes - 1) / chunkBytes).toInt().coerceAtLeast(1)
        if (totalParts > MAX_SUPPORTED_PARTS) {
            val maxSupportedGiB = (MAX_SUPPORTED_PARTS.toLong() * chunkBytes) / (1024.0 * 1024.0 * 1024.0)
            return Result.failure(
                IllegalArgumentException(
                    String.format(
                        Locale.US,
                        "Ukuran file membutuhkan %d bagian, melebihi batas maksimum %d bagian (~%.1f GB) per file.",
                        totalParts,
                        MAX_SUPPORTED_PARTS,
                        maxSupportedGiB
                    )
                )
            )
        }
        return Result.success(totalParts)
    }
}
