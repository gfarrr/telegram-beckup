package com.example.data.db

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

data class BackupUriStatusSummary(
    val id: String,
    val sourceUri: String,
    val status: String,
    val sizeBytes: Long,
    val createdAt: Long
)

data class BackupCompletedHashSummary(
    val sha256: String,
    val sizeBytes: Long
)

data class SafNameSizeSummary(
    val docUri: String,
    val displayName: String,
    val sizeBytes: Long
)

@Dao
interface BackupDao {

    @Query("SELECT * FROM backup_items ORDER BY createdAt DESC, id DESC")
    fun observeAllItems(): Flow<List<BackupItemEntity>>

    @Query("SELECT * FROM backup_items WHERE status IN ('COMPLETED', 'RESTORING', 'RESTORED', 'DOWNLOADING', 'ASSEMBLING') ORDER BY createdAt DESC, id DESC")
    fun observeCatalogItems(): Flow<List<BackupItemEntity>>

    @Query("SELECT * FROM backup_items WHERE status NOT IN ('COMPLETED', 'RESTORED') ORDER BY updatedAt DESC")
    fun observeQueueAndHistoryItems(): Flow<List<BackupItemEntity>>

    @Query("SELECT * FROM backup_items ORDER BY createdAt ASC")
    suspend fun getAllItemsSnapshot(): List<BackupItemEntity>

    @Query("SELECT * FROM backup_items WHERE status IN ('COMPLETED', 'RESTORED') ORDER BY createdAt ASC")
    suspend fun getCompletedAndRestoredItems(): List<BackupItemEntity>

    @Query("SELECT * FROM backup_items WHERE status IN ('DOWNLOADING', 'ASSEMBLING', 'RESTORING') ORDER BY updatedAt DESC")
    suspend fun getInterruptedDownloadItems(): List<BackupItemEntity>

    @Query("SELECT sha256, sizeBytes FROM backup_items WHERE sha256 != '' AND status IN ('COMPLETED', 'RESTORED', 'RESTORING', 'DOWNLOADING', 'ASSEMBLING')")
    suspend fun getCompletedHashSizeSummaries(): List<BackupCompletedHashSummary>

    @Query("SELECT id, sourceUri, status, sizeBytes, createdAt FROM backup_items")
    suspend fun getLightweightUriSummaries(): List<BackupUriStatusSummary>

    @Query(
        """
        SELECT sourceUri FROM backup_items
        WHERE status IN (
            'COMPLETED', 'RESTORED', 'RESTORING', 'DOWNLOADING', 'ASSEMBLING',
            'QUEUED', 'UPLOADING', 'VERIFYING', 'PARTIAL', 'PAUSED',
            'WAITING_NETWORK', 'RETRY_WAIT'
        )
        """
    )
    suspend fun getAllProcessedSourceUris(): List<String>

    @Query("SELECT sourceUri FROM backup_items WHERE status IN ('COMPLETED', 'RESTORED', 'RESTORING', 'DOWNLOADING', 'ASSEMBLING')")
    suspend fun getAllCompletedSourceUris(): List<String>

    @Query("SELECT COUNT(*) FROM backup_items WHERE status IN ('COMPLETED', 'RESTORED') AND updatedAt >= :sinceMillis")
    suspend fun countCompletedSince(sinceMillis: Long): Int

    @Query("SELECT COALESCE(SUM(sizeBytes), 0) FROM backup_items WHERE status IN ('COMPLETED', 'RESTORED') AND updatedAt >= :sinceMillis")
    suspend fun sumCompletedBytesSince(sinceMillis: Long): Long

    @Query("SELECT * FROM backup_items WHERE id = :id LIMIT 1")
    suspend fun getItemById(id: String): BackupItemEntity?

    @Query("SELECT * FROM backup_items WHERE sha256 = :sha256 AND sizeBytes = :sizeBytes AND sha256 != '' AND status IN ('COMPLETED', 'RESTORED', 'RESTORING', 'DOWNLOADING', 'ASSEMBLING') LIMIT 1")
    suspend fun findCompletedDuplicate(sha256: String, sizeBytes: Long): BackupItemEntity?

    @Query("SELECT * FROM backup_items WHERE sha256 = :sha256 AND sizeBytes = :sizeBytes AND sha256 != '' AND status IN ('COMPLETED', 'RESTORED', 'RESTORING', 'DOWNLOADING', 'ASSEMBLING') ORDER BY backedUpAt DESC, updatedAt DESC")
    suspend fun findCompletedItemsByHashAndSize(sha256: String, sizeBytes: Long): List<BackupItemEntity>

    @Query("SELECT * FROM backup_items WHERE sha256 = :sha256 AND sizeBytes = :sizeBytes AND sha256 != '' AND status IN ('NOT_BACKED_UP', 'DISCOVERED', 'WAITING', 'QUEUED', 'UPLOADING', 'VERIFYING', 'PARTIAL', 'PAUSED', 'RETRY_WAIT', 'WAITING_NETWORK', 'FAILED_RETRYABLE') ORDER BY createdAt ASC LIMIT 1")
    suspend fun findActiveOrPendingDuplicate(sha256: String, sizeBytes: Long): BackupItemEntity?

    @Query("SELECT * FROM backup_items WHERE sha256 = :sha256 AND sizeBytes = :sizeBytes AND sha256 != '' ORDER BY updatedAt DESC LIMIT 1")
    suspend fun findAnyByHashAndSize(sha256: String, sizeBytes: Long): BackupItemEntity?

    @Query("SELECT * FROM backup_items WHERE LOWER(displayName) = LOWER(:displayName) AND sizeBytes = :sizeBytes AND sizeBytes > 0 AND status IN ('COMPLETED', 'RESTORED', 'RESTORING', 'DOWNLOADING', 'ASSEMBLING') LIMIT 1")
    suspend fun findCompletedByNameAndSize(displayName: String, sizeBytes: Long): BackupItemEntity?

    @Query("SELECT * FROM backup_items WHERE LOWER(displayName) = LOWER(:displayName) AND sizeBytes = :sizeBytes AND sizeBytes > 0 AND status IN ('COMPLETED', 'RESTORED', 'RESTORING', 'DOWNLOADING', 'ASSEMBLING') ORDER BY backedUpAt DESC, updatedAt DESC")
    suspend fun findCompletedItemsByNameAndSize(displayName: String, sizeBytes: Long): List<BackupItemEntity>

    @Query("SELECT * FROM backup_items WHERE LOWER(displayName) = LOWER(:displayName) AND sizeBytes = :sizeBytes AND sizeBytes > 0 AND status IN ('NOT_BACKED_UP', 'DISCOVERED', 'WAITING', 'QUEUED', 'UPLOADING', 'VERIFYING', 'PARTIAL', 'PAUSED', 'RETRY_WAIT', 'WAITING_NETWORK', 'FAILED_RETRYABLE') ORDER BY createdAt ASC LIMIT 1")
    suspend fun findActiveOrPendingByNameAndSize(displayName: String, sizeBytes: Long): BackupItemEntity?

    @Query("SELECT * FROM backup_items WHERE LOWER(displayName) = LOWER(:displayName) AND sizeBytes = :sizeBytes AND sizeBytes > 0 ORDER BY updatedAt DESC LIMIT 1")
    suspend fun findAnyByNameAndSize(displayName: String, sizeBytes: Long): BackupItemEntity?

    @Query("SELECT * FROM backup_items WHERE LOWER(displayName) = LOWER(:displayName) AND allowDuplicateOverride = 0 AND category IN ('PHOTO', 'VIDEO')")
    suspend fun findCameraMediaByName(displayName: String): List<BackupItemEntity>

    @Query("SELECT * FROM backup_items WHERE sourceUri = :sourceUri AND status NOT IN ('CANCELED', 'FAILED_PERMANENT', 'FAILED') ORDER BY updatedAt DESC LIMIT 1")
    suspend fun findExistingByUri(sourceUri: String): BackupItemEntity?

    @Query("SELECT * FROM backup_items WHERE sourceUri = :sourceUri ORDER BY updatedAt DESC LIMIT 1")
    suspend fun findAnyByUri(sourceUri: String): BackupItemEntity?

    @Query("SELECT * FROM backup_items WHERE status IN ('NOT_BACKED_UP', 'DISCOVERED', 'WAITING', 'QUEUED', 'UPLOADING', 'VERIFYING', 'PARTIAL', 'PAUSED', 'RETRY_WAIT', 'WAITING_NETWORK', 'FAILED_RETRYABLE') ORDER BY CASE WHEN status IN ('PARTIAL', 'UPLOADING', 'VERIFYING') THEN 0 ELSE 1 END, createdAt DESC, id DESC")
    suspend fun getPendingItemsForWorker(): List<BackupItemEntity>

    @Query("SELECT COUNT(DISTINCT CASE WHEN sha256 != '' THEN sha256 || ':' || sizeBytes ELSE sourceUri END) FROM backup_items WHERE status IN ('COMPLETED', 'RESTORED')")
    fun observeCompletedCount(): Flow<Int>

    @Query("SELECT COALESCE(SUM(sizeBytes), 0) FROM backup_items WHERE status IN ('COMPLETED', 'RESTORED')")
    fun observeTotalBackedUpBytes(): Flow<Long>

    @Query("SELECT COUNT(DISTINCT CASE WHEN sha256 != '' THEN sha256 || ':' || sizeBytes ELSE sourceUri END) FROM backup_items WHERE status IN ('NOT_BACKED_UP', 'DISCOVERED', 'WAITING', 'QUEUED', 'WAITING_NETWORK', 'PARTIAL', 'PAUSED', 'RETRY_WAIT', 'FAILED_RETRYABLE')")
    fun observeQueuedCount(): Flow<Int>

    @Query("SELECT COUNT(DISTINCT CASE WHEN sha256 != '' THEN sha256 || ':' || sizeBytes ELSE sourceUri END) FROM backup_items WHERE status IN ('UPLOADING', 'VERIFYING', 'RESTORING', 'DOWNLOADING', 'ASSEMBLING')")
    fun observeActiveCount(): Flow<Int>

    @Query("SELECT MAX(backedUpAt) FROM backup_items WHERE status IN ('COMPLETED', 'RESTORED')")
    fun observeLastSuccessfulBackupTime(): Flow<Long?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertItem(item: BackupItemEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertItemsBatch(items: List<BackupItemEntity>)

    @Update
    suspend fun updateItem(item: BackupItemEntity)

    @Query("UPDATE backup_items SET createdAt = :createdAt WHERE id = :id AND (createdAt <= 0 OR createdAt > :createdAt)")
    suspend fun syncOriginalCreatedAt(id: String, createdAt: Long)

    @Transaction
    suspend fun syncOriginalCreatedAtBatch(updates: List<Pair<String, Long>>) {
        for ((id, createdAt) in updates) {
            syncOriginalCreatedAt(id, createdAt)
        }
    }

    @Query("UPDATE backup_items SET status = :status, updatedAt = :updatedAt, lastError = :lastError, errorPermanent = :permanent WHERE id = :id")
    suspend fun updateStatus(
        id: String,
        status: String,
        updatedAt: Long = System.currentTimeMillis(),
        lastError: String? = null,
        permanent: Boolean = false
    )

    @Query("UPDATE backup_items SET uploadedParts = :uploadedParts, uploadedBytes = :uploadedBytes, status = :status, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateProgress(
        id: String,
        uploadedParts: Int,
        uploadedBytes: Long,
        status: String,
        updatedAt: Long = System.currentTimeMillis()
    )

    @Query("UPDATE backup_items SET sourceUri = :sourceUri WHERE id = :id AND sourceUri NOT LIKE 'deleted_local://%'")
    suspend fun updateSourceUri(id: String, sourceUri: String)

    @Query("DELETE FROM backup_items WHERE id = :id")
    suspend fun deleteItemById(id: String)

    @Query("DELETE FROM backup_items WHERE id IN (:ids)")
    suspend fun deleteItemsByIds(ids: List<String>)

    @Query("SELECT id FROM backup_items WHERE status IN (:statuses) AND backedUpAt IS NULL")
    suspend fun getItemIdsByStatusesWithoutBackup(statuses: List<String>): List<String>

    @Query("SELECT * FROM backup_items WHERE sourceUri = :sourceUri")
    suspend fun getItemsBySourceUri(sourceUri: String): List<BackupItemEntity>

    @Query("SELECT * FROM backup_items WHERE sourceUri IN (:sourceUris) ORDER BY updatedAt DESC")
    suspend fun getItemsBySourceUrisBatch(sourceUris: List<String>): List<BackupItemEntity>

    // Parts
    @Query("SELECT * FROM backup_parts WHERE itemId = :itemId ORDER BY partIndex ASC")
    suspend fun getPartsForItem(itemId: String): List<BackupPartEntity>

    @Query("SELECT * FROM backup_parts WHERE itemId IN (:itemIds) ORDER BY itemId ASC, partIndex ASC")
    suspend fun getPartsForItemIds(itemIds: List<String>): List<BackupPartEntity>

    @Query("SELECT * FROM backup_parts")
    suspend fun getAllParts(): List<BackupPartEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertPart(part: BackupPartEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertPartsBatch(parts: List<BackupPartEntity>)

    @Transaction
    suspend fun upsertItemsAndPartsBatch(
        items: List<BackupItemEntity>,
        parts: List<BackupPartEntity>
    ) {
        if (items.isNotEmpty()) {
            upsertItemsBatch(items)
        }
        if (parts.isNotEmpty()) {
            insertPartsBatch(parts)
        }
    }

    @Query("DELETE FROM backup_parts WHERE itemId = :itemId")
    suspend fun deletePartsForItem(itemId: String)

    @Query("DELETE FROM backup_parts WHERE itemId IN (:itemIds)")
    suspend fun deletePartsForItemIds(itemIds: List<String>)

    @Transaction
    suspend fun recordPartAndProgress(
        part: BackupPartEntity,
        uploadedParts: Int,
        uploadedBytes: Long,
        newStatus: String
    ) {
        insertPart(part)
        updateProgress(
            id = part.itemId,
            uploadedParts = uploadedParts,
            uploadedBytes = uploadedBytes,
            status = newStatus
        )
    }

    // Monitored Folders
    @Query("SELECT * FROM monitored_folders ORDER BY addedAt DESC")
    fun observeMonitoredFolders(): Flow<List<MonitoredFolderEntity>>

    @Query("SELECT * FROM monitored_folders WHERE enabled = 1")
    suspend fun getEnabledMonitoredFolders(): List<MonitoredFolderEntity>

    @Query("SELECT * FROM monitored_folders WHERE treeUri = :treeUri LIMIT 1")
    suspend fun getMonitoredFolderByTreeUri(treeUri: String): MonitoredFolderEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMonitoredFolder(folder: MonitoredFolderEntity)

    @Query("UPDATE monitored_folders SET lastScannedAt = :timestampMillis WHERE id = :id")
    suspend fun updateMonitoredFolderLastScanned(id: Long, timestampMillis: Long = System.currentTimeMillis())

    @Query(
        """
        UPDATE monitored_folders
        SET lastScannedAt = :scannedAt,
            initialScanCompleted = :initialScanCompleted,
            lastCompleteScanAt = :lastCompleteScanAt,
            resumeCursorDocId = :resumeCursorDocId,
            lastKnownFileCount = :lastKnownFileCount,
            lastPermissionError = :lastPermissionError
        WHERE id = :id
        """
    )
    suspend fun updateMonitoredFolderScanState(
        id: Long,
        scannedAt: Long,
        initialScanCompleted: Boolean,
        lastCompleteScanAt: Long?,
        resumeCursorDocId: String?,
        lastKnownFileCount: Int,
        lastPermissionError: String? = null
    )

    @Query("DELETE FROM monitored_folders WHERE id = :id")
    suspend fun deleteMonitoredFolder(id: Long)

    // SAF Document Metadata Index (Stage 3)
    @Query("SELECT * FROM saf_document_metadata WHERE treeUri = :treeUri")
    suspend fun getSafMetadataForTree(treeUri: String): List<SafDocumentMetadataEntity>

    @Query("SELECT docUri, displayName, sizeBytes FROM saf_document_metadata")
    suspend fun getAllSafNameSizeSummaries(): List<SafNameSizeSummary>

    @Query("SELECT COUNT(*) FROM monitored_folders WHERE enabled = 1")
    suspend fun countEnabledMonitoredFolders(): Int

    @Query("SELECT * FROM saf_document_metadata WHERE docUri IN (:docUris)")
    suspend fun getSafMetadataByUris(docUris: List<String>): List<SafDocumentMetadataEntity>

    @Query("SELECT COUNT(*) FROM saf_document_metadata WHERE treeUri = :treeUri")
    suspend fun countSafMetadataForTree(treeUri: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSafMetadataBatch(items: List<SafDocumentMetadataEntity>)

    @Query("DELETE FROM saf_document_metadata WHERE treeUri = :treeUri")
    suspend fun deleteSafMetadataForTree(treeUri: String)

    @Query("DELETE FROM saf_document_metadata WHERE docUri IN (:docUris)")
    suspend fun deleteSafMetadataByUris(docUris: List<String>)

    @Query("SELECT * FROM saf_document_metadata WHERE LOWER(displayName) = LOWER(:displayName) AND (:sizeBytes <= 0 OR sizeBytes = :sizeBytes OR sizeKnown = 0) ORDER BY lastSeenAt DESC LIMIT 10")
    fun findSafMetadataByNameAndSizeSync(displayName: String, sizeBytes: Long): List<SafDocumentMetadataEntity>

    @Query("DELETE FROM saf_document_metadata WHERE treeUri = :treeUri AND lastSeenAt < :olderThanMillis")
    suspend fun pruneStaleSafMetadataForTree(treeUri: String, olderThanMillis: Long)

    // Activity Logs
    @Query("SELECT * FROM activity_logs ORDER BY createdAt DESC LIMIT 150")
    fun observeRecentLogs(): Flow<List<ActivityLogEntity>>

    @Query("SELECT * FROM activity_logs WHERE forwardedToTelegram = 0 AND retryCount < 30 ORDER BY createdAt ASC LIMIT 50")
    suspend fun getUnforwardedLogs(): List<ActivityLogEntity>

    @Query("UPDATE activity_logs SET retryCount = 0 WHERE forwardedToTelegram = 0")
    suspend fun resetUnforwardedLogRetries()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertLog(log: ActivityLogEntity): Long

    @Query("UPDATE activity_logs SET forwardedToTelegram = 1 WHERE id IN (:ids)")
    suspend fun markLogsForwarded(ids: List<Long>)

    @Query("UPDATE activity_logs SET retryCount = retryCount + 1 WHERE id IN (:ids)")
    suspend fun incrementLogRetry(ids: List<Long>)

    @Query("DELETE FROM activity_logs")
    suspend fun clearAllLogs()

    @Query("DELETE FROM activity_logs WHERE id NOT IN (SELECT id FROM activity_logs ORDER BY createdAt DESC LIMIT 200) AND (forwardedToTelegram = 1 OR retryCount >= 30)")
    suspend fun pruneOldLogs()

    // System Diagnostics
    @Query("SELECT * FROM system_diagnostics ORDER BY timestampMillis DESC LIMIT 100")
    fun observeRecentDiagnostics(): Flow<List<SystemDiagnosticEntity>>

    @Query("SELECT * FROM system_diagnostics ORDER BY timestampMillis DESC LIMIT 100")
    suspend fun getRecentDiagnosticsSnapshot(): List<SystemDiagnosticEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertDiagnostic(diagnostic: SystemDiagnosticEntity): Long

    @Query("DELETE FROM system_diagnostics")
    suspend fun clearAllDiagnostics()

    @Query("DELETE FROM system_diagnostics WHERE id NOT IN (SELECT id FROM system_diagnostics ORDER BY timestampMillis DESC LIMIT 120)")
    suspend fun pruneOldDiagnostics()

    @Query(
        """
        DELETE FROM system_diagnostics
        WHERE eventType IN (
            'FILE_DISCOVERED', 'FILE_SKIPPED', 'FILE_ENQUEUED',
            'SCAN_REQUESTED', 'SCAN_QUEUED', 'SCAN_MERGED', 'SCAN_START', 'SCAN_STARTED', 'SCAN_DURATION',
            'SCAN_COORDINATOR', 'SCAN_DUPLICATE_TRIGGER', 'SAF_SCAN_STARTED',
            'RECONCILIATION_STARTED', 'ACTIVE_WORKERS', 'ACTIVE_COROUTINES',
            'OBSERVER_REGISTERED', 'OBSERVER_EVENT_RECEIVED', 'OBSERVER_UNREGISTERED',
            'SCHEDULER_REGISTERED', 'SCHEDULER_UPDATED', 'SCHEDULER_TRIGGERED', 'SCHEDULER_STARTED', 'SCHEDULER_FINISHED',
            'SCHEDULER_CANCELLED', 'SCHEDULER_DUPLICATE_PREVENTED',
            'SERVICE_REQUESTED', 'SERVICE_CREATED', 'SERVICE_CREATE', 'SERVICE_START_COMMAND',
            'SERVICE_FOREGROUND', 'SERVICE_FOREGROUND_ENTER', 'SERVICE_TRANSFER_STARTED', 'SERVICE_TRANSFER_FINISHED',
            'SERVICE_IDLE', 'SERVICE_STOP_REQUESTED', 'SERVICE_STOPPED', 'SERVICE_DESTROY', 'BACKGROUND_SERVICE_STATE',
            'WORKER_RESTARTED', 'AUTO_UPLOAD_STARTED', 'AUTO_UPLOAD_COMPLETED'
        )
           OR (eventType = 'MEMORY_USAGE' AND status = 'OK')
           OR (eventType = 'PERFORMANCE' AND status = 'OK')
           OR (eventType = 'ANR_RELATED_WARNING' AND status = 'GUARD_PASS')
           OR (eventType = 'PROCESS_EXIT' AND status IN ('EMPTY', 'NOT_SUPPORTED'))
        """
    )
    suspend fun purgeRoutineNoisyDiagnostics()
}

@Database(
    entities = [
        BackupItemEntity::class,
        BackupPartEntity::class,
        MonitoredFolderEntity::class,
        SafDocumentMetadataEntity::class,
        ActivityLogEntity::class,
        SystemDiagnosticEntity::class
    ],
    version = 3,
    exportSchema = false
)
abstract class BackupDatabase : RoomDatabase() {
    abstract fun backupDao(): BackupDao

    companion object {
        @Volatile
        private var INSTANCE: BackupDatabase? = null

        val MIGRATION_1_2 = object : androidx.room.migration.Migration(1, 2) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS system_diagnostics (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        eventType TEXT NOT NULL,
                        componentName TEXT NOT NULL,
                        status TEXT NOT NULL,
                        details TEXT NOT NULL,
                        exceptionClass TEXT,
                        timestampMillis INTEGER NOT NULL
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS index_system_diagnostics_eventType ON system_diagnostics(eventType)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_system_diagnostics_timestampMillis ON system_diagnostics(timestampMillis)")
            }
        }

        val MIGRATION_2_3 = object : androidx.room.migration.Migration(2, 3) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE monitored_folders ADD COLUMN initialScanCompleted INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE monitored_folders ADD COLUMN lastCompleteScanAt INTEGER")
                db.execSQL("ALTER TABLE monitored_folders ADD COLUMN resumeCursorDocId TEXT")
                db.execSQL("ALTER TABLE monitored_folders ADD COLUMN lastKnownFileCount INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE monitored_folders ADD COLUMN lastPermissionError TEXT")

                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS saf_document_metadata (
                        docUri TEXT NOT NULL PRIMARY KEY,
                        treeUri TEXT NOT NULL,
                        documentId TEXT NOT NULL,
                        parentDocumentId TEXT NOT NULL,
                        displayName TEXT NOT NULL,
                        mimeType TEXT NOT NULL,
                        sizeBytes INTEGER NOT NULL,
                        sizeKnown INTEGER NOT NULL,
                        providerLastModified INTEGER NOT NULL,
                        lastModifiedKnown INTEGER NOT NULL,
                        firstObservedAt INTEGER NOT NULL,
                        lastSeenAt INTEGER NOT NULL,
                        contentFingerprint TEXT NOT NULL
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS index_saf_document_metadata_treeUri ON saf_document_metadata(treeUri)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_saf_document_metadata_documentId ON saf_document_metadata(documentId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_saf_document_metadata_treeUri_lastSeenAt ON saf_document_metadata(treeUri, lastSeenAt)")
            }
        }

        fun getInstance(context: Context): BackupDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    BackupDatabase::class.java,
                    "telegram_auto_backup.db"
                )
                    .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                    .addCallback(object : RoomDatabase.Callback() {
                        override fun onOpen(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                            super.onOpen(db)
                            runCatching {
                                db.execSQL("CREATE INDEX IF NOT EXISTS index_backup_items_sourceUri ON backup_items(sourceUri)")
                                db.execSQL("CREATE INDEX IF NOT EXISTS index_backup_items_createdAt ON backup_items(createdAt DESC)")
                                db.execSQL("CREATE INDEX IF NOT EXISTS index_backup_items_name_size ON backup_items(displayName, sizeBytes)")
                                db.execSQL("CREATE INDEX IF NOT EXISTS index_backup_items_status_updatedAt ON backup_items(status, updatedAt DESC)")
                                db.execSQL("CREATE INDEX IF NOT EXISTS index_backup_items_status_createdAt ON backup_items(status, createdAt DESC)")
                                db.execSQL("CREATE INDEX IF NOT EXISTS index_activity_logs_forwarded ON activity_logs(forwardedToTelegram, createdAt)")
                            }
                        }
                    })
                    .fallbackToDestructiveMigrationOnDowngrade(dropAllTables = true)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
