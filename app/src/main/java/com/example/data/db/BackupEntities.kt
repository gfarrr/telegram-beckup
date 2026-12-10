package com.example.data.db

import androidx.compose.runtime.Immutable
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

enum class BackupCategory(val labelId: String) {
    PHOTO("Foto"),
    VIDEO("Video"),
    FILE("File & Dokumen"),
    MUSIC("Musik")
}

enum class JobStatus(val displayName: String, val isTerminal: Boolean, val isActive: Boolean) {
    NOT_BACKED_UP("Belum Dicadangkan", false, false),
    DISCOVERED("Ditemukan", false, false),
    WAITING("Menunggu Antrean", false, false),
    QUEUED("Dalam Antrean", false, false),
    WAITING_NETWORK("Menunggu Jaringan Sesuai", false, false),
    UPLOADING("Mengunggah ke Telegram", false, true),
    DOWNLOADING("Mengunduh dari Telegram", false, true),
    ASSEMBLING("Menyusun Bagian File", false, true),
    PARTIAL("Sebagian Terunggah", false, false),
    PAUSED("Dijeda", false, false),
    VERIFYING("Memverifikasi Integritas", false, true),
    COMPLETED("Tercadangkan", true, false),
    RETRY_WAIT("Menunggu Jadwal Ulang", false, false),
    FAILED_RETRYABLE("Gagal Sementara (Bisa Diulang)", false, false),
    FAILED_PERMANENT("Gagal Permanen", true, false),
    FAILED("Gagal", true, false),
    RESTORING("Memulihkan File", false, true),
    RESTORED("Berhasil Dipulihkan", true, false),
    CANCELED("Dibatalkan", true, false)
}

/**
 * Status standar monitoring progres transfer sesuai spesifikasi Advanced Transfer Control:
 * WAITING, UPLOADING, DOWNLOADING, ASSEMBLING, VERIFYING, COMPLETED, PAUSED, FAILED.
 */
enum class TransferCanonicalStatus(val code: String, val displayLabel: String) {
    WAITING("WAITING", "Menunggu Antrean"),
    UPLOADING("UPLOADING", "Mengunggah"),
    DOWNLOADING("DOWNLOADING", "Mengunduh"),
    ASSEMBLING("ASSEMBLING", "Menyusun File"),
    VERIFYING("VERIFYING", "Memverifikasi SHA-256"),
    COMPLETED("COMPLETED", "Selesai"),
    PAUSED("PAUSED", "Dijeda"),
    FAILED("FAILED", "Gagal")
}

enum class TransferOperationType(val code: String, val displayLabel: String) {
    UPLOAD("UPLOAD", "Upload Backup"),
    DOWNLOAD("DOWNLOAD", "Download Pratinjau"),
    RESTORE("RESTORE", "Restore File Asli")
}

val BackupItemEntity.canonicalTransferStatus: TransferCanonicalStatus
    get() = when (status) {
        JobStatus.UPLOADING.name -> TransferCanonicalStatus.UPLOADING
        JobStatus.DOWNLOADING.name,
        JobStatus.RESTORING.name -> TransferCanonicalStatus.DOWNLOADING
        JobStatus.ASSEMBLING.name -> TransferCanonicalStatus.ASSEMBLING
        JobStatus.VERIFYING.name -> TransferCanonicalStatus.VERIFYING
        JobStatus.COMPLETED.name,
        JobStatus.RESTORED.name -> TransferCanonicalStatus.COMPLETED
        JobStatus.PAUSED.name -> TransferCanonicalStatus.PAUSED
        JobStatus.PARTIAL.name -> {
            if (lastError?.contains("dijeda", ignoreCase = true) == true ||
                lastError?.contains("dimatikan", ignoreCase = true) == true
            ) {
                TransferCanonicalStatus.PAUSED
            } else {
                TransferCanonicalStatus.WAITING
            }
        }
        JobStatus.WAITING_NETWORK.name -> {
            if (lastError?.contains("dijeda", ignoreCase = true) == true ||
                lastError?.contains("terputus", ignoreCase = true) == true
            ) {
                TransferCanonicalStatus.PAUSED
            } else {
                TransferCanonicalStatus.WAITING
            }
        }
        JobStatus.FAILED.name,
        JobStatus.FAILED_RETRYABLE.name,
        JobStatus.FAILED_PERMANENT.name,
        JobStatus.CANCELED.name -> TransferCanonicalStatus.FAILED
        JobStatus.RETRY_WAIT.name -> {
            if (lastError?.contains("dijeda", ignoreCase = true) == true ||
                lastError?.contains("dimatikan", ignoreCase = true) == true
            ) {
                TransferCanonicalStatus.PAUSED
            } else if (retryCount > 0 || !lastError.isNullOrBlank()) {
                TransferCanonicalStatus.FAILED
            } else {
                TransferCanonicalStatus.WAITING
            }
        }
        JobStatus.WAITING.name,
        JobStatus.QUEUED.name,
        JobStatus.DISCOVERED.name,
        JobStatus.NOT_BACKED_UP.name -> {
            if (lastError?.contains("dijeda", ignoreCase = true) == true ||
                lastError?.contains("dimatikan", ignoreCase = true) == true
            ) {
                TransferCanonicalStatus.PAUSED
            } else {
                TransferCanonicalStatus.WAITING
            }
        }
        else -> TransferCanonicalStatus.WAITING
    }

val BackupItemEntity.transferOperationType: TransferOperationType
    get() = when (status) {
        JobStatus.RESTORING.name,
        JobStatus.RESTORED.name,
        JobStatus.ASSEMBLING.name -> TransferOperationType.RESTORE
        JobStatus.DOWNLOADING.name -> TransferOperationType.DOWNLOAD
        else -> TransferOperationType.UPLOAD
    }

/**
 * Status visual item pada halaman Koleksi Galeri:
 * - SUDAH_BACKUP: Centang Hijau (file sudah berhasil dicadangkan ke Telegram)
 * - PROSES_BACKUP: Jam Oranye (file sedang dalam antrean / proses unggah / retry)
 * - BELUM_BACKUP: Awan Backup Biru (file ada di perangkat namun belum dicadangkan)
 */
enum class CollectionBackupBadgeState(val label: String) {
    SUDAH_BACKUP("Sudah Backup"),
    PROSES_BACKUP("Sedang Proses"),
    BELUM_BACKUP("Belum Backup")
}

val BackupItemEntity.collectionBadgeState: CollectionBackupBadgeState
    get() = when (status) {
        JobStatus.COMPLETED.name,
        JobStatus.RESTORED.name,
        JobStatus.RESTORING.name,
        JobStatus.DOWNLOADING.name,
        JobStatus.ASSEMBLING.name -> CollectionBackupBadgeState.SUDAH_BACKUP

        JobStatus.DISCOVERED.name,
        JobStatus.WAITING.name,
        JobStatus.QUEUED.name,
        JobStatus.WAITING_NETWORK.name,
        JobStatus.UPLOADING.name,
        JobStatus.PARTIAL.name,
        JobStatus.PAUSED.name,
        JobStatus.VERIFYING.name,
        JobStatus.RETRY_WAIT.name,
        JobStatus.FAILED_RETRYABLE.name -> CollectionBackupBadgeState.PROSES_BACKUP

        else -> CollectionBackupBadgeState.BELUM_BACKUP
    }

val BackupItemEntity.isBackedUpInTelegram: Boolean
    get() = collectionBadgeState == CollectionBackupBadgeState.SUDAH_BACKUP

val BackupItemEntity.effectiveGalleryTimestamp: Long
    get() = when {
        createdAt > 0L -> createdAt
        backedUpAt != null && backedUpAt > 0L -> backedUpAt
        else -> updatedAt
    }

@Immutable
@Entity(
    tableName = "backup_items",
    indices = [
        Index(value = ["sha256", "sizeBytes"]),
        Index(value = ["status"]),
        Index(value = ["category"]),
        Index(value = ["backedUpAt"])
    ]
)
data class BackupItemEntity(
    @PrimaryKey val id: String,
    val sourceUri: String,
    val displayName: String,
    val mimeType: String,
    val category: String, // PHOTO, VIDEO, FILE
    val sizeBytes: Long,
    val sha256: String,
    val status: String, // JobStatus.name
    val totalParts: Int,
    val uploadedParts: Int,
    val uploadedBytes: Long,
    val botId: Long,
    val targetChatId: Long,
    val createdAt: Long,
    val updatedAt: Long,
    val backedUpAt: Long?,
    val restoredPath: String? = null,
    val retryCount: Int = 0,
    val nextRetryAt: Long? = null,
    val lastError: String? = null,
    val errorPermanent: Boolean = false,
    val allowDuplicateOverride: Boolean = false,
    val schemaVersion: Int = 1
)

@Entity(
    tableName = "backup_parts",
    primaryKeys = ["itemId", "partIndex"],
    indices = [Index(value = ["itemId"])]
)
data class BackupPartEntity(
    val itemId: String,
    val partIndex: Int, // 1..totalParts
    val totalParts: Int,
    val partSizeBytes: Long,
    val partSha256: String,
    val telegramFileId: String,
    val telegramFileUniqueId: String,
    val telegramMessageId: Long,
    val botId: Long,
    val chatId: Long,
    val uploadedAt: Long
)

@Immutable
@Entity(
    tableName = "monitored_folders",
    indices = [Index(value = ["treeUri"], unique = true)]
)
data class MonitoredFolderEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val treeUri: String,
    val displayName: String,
    val addedAt: Long,
    val enabled: Boolean = true,
    val lastScannedAt: Long? = null,
    val initialScanCompleted: Boolean = false,
    val lastCompleteScanAt: Long? = null,
    val resumeCursorDocId: String? = null,
    val lastKnownFileCount: Int = 0,
    val lastPermissionError: String? = null
)

/**
 * Indeks metadata persisten untuk berkas di dalam folder SAF (Tahap 3).
 * Menyimpan identitas dokumen dan metadata asli dari DocumentsProvider secara terpisah dari
 * waktu pengamatan aplikasi (providerLastModified = -1L jika COLUMN_LAST_MODIFIED tidak tersedia).
 */
@Entity(
    tableName = "saf_document_metadata",
    indices = [
        Index(value = ["treeUri"]),
        Index(value = ["documentId"]),
        Index(value = ["treeUri", "lastSeenAt"])
    ]
)
data class SafDocumentMetadataEntity(
    @PrimaryKey val docUri: String,
    val treeUri: String,
    val documentId: String,
    val parentDocumentId: String = "",
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long = -1L, // > 0L jika valid, 0L jika kosong/sedang ditulis, -1L jika UNKNOWN
    val sizeKnown: Boolean = false,
    val providerLastModified: Long = -1L, // > 0L jika COLUMN_LAST_MODIFIED valid, -1L jika UNKNOWN (tidak pernah diganti System.currentTimeMillis())
    val lastModifiedKnown: Boolean = false,
    val firstObservedAt: Long = 0L,
    val lastSeenAt: Long = 0L,
    val contentFingerprint: String = ""
)

@Immutable
@Entity(
    tableName = "activity_logs",
    indices = [Index(value = ["createdAt"]), Index(value = ["forwardedToTelegram"])]
)
data class ActivityLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val level: String, // INFO, WARN, ERROR, SUCCESS
    val category: String, // BACKUP, RESTORE, PAIRING, NETWORK, CATALOG, SYSTEM
    val title: String,
    val message: String,
    val createdAt: Long = System.currentTimeMillis(),
    val forwardedToTelegram: Boolean = false,
    val retryCount: Int = 0
)

/**
 * Entitas log diagnostik sistem persisten untuk memantau siklus hidup background,
 * ContentObserver, WorkManager, JobScheduler, rekonsiliasi, dan kegagalan secara transparan.
 */
@Immutable
@Entity(
    tableName = "system_diagnostics",
    indices = [
        Index(value = ["eventType"]),
        Index(value = ["timestampMillis"])
    ]
)
data class SystemDiagnosticEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val eventType: String, // SERVICE_START_REQUESTED, SERVICE_STARTED, SERVICE_STOPPED, SERVICE_START_FAILED, OBSERVER_REGISTERED, OBSERVER_EVENT_RECEIVED, RECONCILIATION_STARTED, RECONCILIATION_COMPLETED, FILE_DISCOVERED, FILE_ENQUEUED, WORK_SCHEDULED, WORK_CANCELLED, WORK_FAILED
    val componentName: String,
    val status: String,
    val details: String,
    val exceptionClass: String? = null,
    val timestampMillis: Long = System.currentTimeMillis()
)

/**
 * Status sistem pemantauan latar belakang yang jelas sesuai spesifikasi:
 * - MONITORING_CONFIGURED
 * - MONITORING_ACTIVE
 * - RECONCILIATION_PENDING
 * - QUEUE_PENDING
 * - UPLOAD_ACTIVE
 * - PERMISSION_REQUIRED
 * - NETWORK_UNAVAILABLE
 * - SCHEDULING_FAILED
 */
enum class SystemMonitoringStatus(val code: String, val displayName: String, val description: String) {
    MONITORING_CONFIGURED(
        "MONITORING_CONFIGURED",
        "Pemantauan Dikonfigurasi",
        "Penjadwalan sistem, JobScheduler, dan WorkManager telah dikonfigurasi dan siap siaga."
    ),
    MONITORING_ACTIVE(
        "MONITORING_ACTIVE",
        "Pemantauan Aktif",
        "ContentObserver dan/atau Foreground Service aktif mendeteksi perubahan berkas secara real-time."
    ),
    RECONCILIATION_PENDING(
        "RECONCILIATION_PENDING",
        "Rekonsiliasi Berjalan",
        "Sedang memindai atau merekonsiliasi berkas media yang terlewat dari penyimpanan perangkat."
    ),
    QUEUE_PENDING(
        "QUEUE_PENDING",
        "Antrean Menunggu",
        "Terdapat berkas baru dalam antrean yang menunggu giliran pemrosesan."
    ),
    UPLOAD_ACTIVE(
        "UPLOAD_ACTIVE",
        "Transfer Berjalan",
        "Transfer unggahan atau unduhan sedang aktif berlangsung."
    ),
    PERMISSION_REQUIRED(
        "PERMISSION_REQUIRED",
        "Izin Diperlukan",
        "Aplikasi memerlukan izin akses media atau penyimpanan untuk mendeteksi berkas baru."
    ),
    NETWORK_UNAVAILABLE(
        "NETWORK_UNAVAILABLE",
        "Jaringan Tidak Sesuai",
        "Koneksi internet terputus atau tidak memenuhi kebijakan jaringan yang dipilih (misal: Wi-Fi Only)."
    ),
    SCHEDULING_FAILED(
        "SCHEDULING_FAILED",
        "Penjadwalan Gagal",
        "Terjadi kegagalan saat mendaftarkan pekerjaan di JobScheduler atau WorkManager sistem."
    )
}

