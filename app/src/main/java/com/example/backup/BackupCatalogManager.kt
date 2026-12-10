package com.example.backup

import android.content.Context
import android.net.Uri
import com.example.data.db.BackupDao
import com.example.data.db.BackupItemEntity
import com.example.data.db.BackupPartEntity
import com.example.data.db.JobStatus
import com.example.data.prefs.AppPreferencesRepository
import com.example.logging.ActivityLogger
import com.example.network.TelegramApiResult
import com.example.network.TelegramBackupClient
import com.example.security.SecureTokenStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class CatalogImportSummary(
    val importedItems: Int,
    val importedParts: Int,
    val skippedItems: Int
)

/**
 * Mengelola ekspor/impor katalog metadata backup (JSON ber-schema versi)
 * serta pengiriman snapshot katalog ke chat privat Backup Bot di Telegram
 * agar pengguna dapat memulihkan indeks koleksi meskipun ganti perangkat.
 */
class BackupCatalogManager(
    private val context: Context,
    private val dao: BackupDao,
    private val tokenStore: SecureTokenStore,
    private val preferences: AppPreferencesRepository,
    private val backupClient: TelegramBackupClient,
    private val logger: ActivityLogger
) {
    companion object {
        const val CATALOG_SCHEMA_VERSION = 1
    }

    suspend fun buildCatalogJsonString(): String = withContext(Dispatchers.IO) {
        val allItems = dao.getCompletedAndRestoredItems()
        val allParts = dao.getAllParts().groupBy { it.itemId }
        val botConfig = tokenStore.getBackupBotConfig()

        val root = JSONObject().apply {
            put("schemaVersion", CATALOG_SCHEMA_VERSION)
            put("appPackage", context.packageName)
            put("exportedAt", System.currentTimeMillis())
            put("botId", botConfig?.botId ?: 0L)
            put("botUsername", botConfig?.botUsername ?: "")
            put("totalCompletedItems", allItems.size)
            put("totalBytes", allItems.sumOf { it.sizeBytes })
        }

        val itemsArray = JSONArray()
        for (item in allItems) {
            val partsArray = JSONArray()
            for (part in allParts[item.id].orEmpty().sortedBy { it.partIndex }) {
                partsArray.put(
                    JSONObject().apply {
                        put("partIndex", part.partIndex)
                        put("totalParts", part.totalParts)
                        put("partSizeBytes", part.partSizeBytes)
                        put("partSha256", part.partSha256)
                        put("telegramFileId", part.telegramFileId)
                        put("telegramFileUniqueId", part.telegramFileUniqueId)
                        put("telegramMessageId", part.telegramMessageId)
                        put("botId", part.botId)
                        put("chatId", part.chatId)
                        put("uploadedAt", part.uploadedAt)
                    }
                )
            }

            itemsArray.put(
                JSONObject().apply {
                    put("id", item.id)
                    put("sourceUri", item.sourceUri)
                    put("displayName", item.displayName)
                    put("mimeType", item.mimeType)
                    put("category", item.category)
                    put("sizeBytes", item.sizeBytes)
                    put("sha256", item.sha256)
                    put("status", item.status)
                    put("totalParts", item.totalParts)
                    put("uploadedParts", item.uploadedParts)
                    put("uploadedBytes", item.uploadedBytes)
                    put("botId", item.botId)
                    put("targetChatId", item.targetChatId)
                    put("createdAt", item.createdAt)
                    put("updatedAt", item.updatedAt)
                    put("backedUpAt", item.backedUpAt ?: item.updatedAt)
                    put("schemaVersion", item.schemaVersion)
                    put("parts", partsArray)
                }
            )
        }
        root.put("items", itemsArray)
        root.toString(2)
    }

    suspend fun exportCatalogToUri(targetUri: Uri): Result<Int> = withContext(Dispatchers.IO) {
        try {
            val jsonText = buildCatalogJsonString()
            val root = JSONObject(jsonText)
            val count = root.optInt("totalCompletedItems", 0)
            context.contentResolver.openOutputStream(targetUri, "wt")?.use { out ->
                out.bufferedWriter(Charsets.UTF_8).use { writer ->
                    writer.write(jsonText)
                    writer.flush()
                }
            } ?: return@withContext Result.failure(IllegalStateException("Tidak dapat membuka URI tujuan ekspor."))

            logger.log(
                level = "SUCCESS",
                category = "CATALOG",
                title = "Katalog Berhasil Diekspor",
                message = "$count file tercadangkan disimpan ke file katalog JSON."
            )
            Result.success(count)
        } catch (e: Exception) {
            logger.log("ERROR", "CATALOG", "Gagal Mengekspor Katalog", e.message ?: "Error tidak diketahui")
            Result.failure(e)
        }
    }

    suspend fun savePersistentCatalogLocally(): Boolean = withContext(Dispatchers.IO) {
        try {
            val jsonText = buildCatalogJsonString()
            val root = JSONObject(jsonText)
            val count = root.optInt("totalCompletedItems", 0)
            if (count == 0) return@withContext false

            val internalFile = File(context.filesDir, "telegram_backup_persistent_catalog.json")
            internalFile.writeText(jsonText, Charsets.UTF_8)

            runCatching {
                context.getExternalFilesDir(null)?.let { extDir ->
                    val extFile = File(extDir, "telegram_backup_persistent_catalog.json")
                    extFile.writeText(jsonText, Charsets.UTF_8)
                }
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    suspend fun autoRestorePersistentCatalogIfEmpty(): CatalogImportSummary? = withContext(Dispatchers.IO) {
        try {
            val completedCount = dao.observeCompletedCount().first()
            if (completedCount > 0) return@withContext null

            val internalFile = File(context.filesDir, "telegram_backup_persistent_catalog.json")
            val externalFile = runCatching {
                context.getExternalFilesDir(null)?.let { File(it, "telegram_backup_persistent_catalog.json") }
            }.getOrNull()

            val targetFile = when {
                internalFile.exists() && internalFile.length() > 0 -> internalFile
                externalFile != null && externalFile.exists() && externalFile.length() > 0 -> externalFile
                else -> null
            } ?: return@withContext null

            val jsonText = targetFile.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val result = importCatalogFromJson(jsonText)
            result.getOrNull()?.also { summary ->
                if (summary.importedItems > 0) {
                    logger.log(
                        level = "SUCCESS",
                        category = "CATALOG",
                        title = "Katalog Dipulihkan Otomatis",
                        message = "Memulihkan ${summary.importedItems} file tercadangkan dari salinan persisten lokal."
                    )
                }
            }
        } catch (e: Exception) {
            null
        }
    }

    suspend fun importCatalogFromUri(sourceUri: Uri): Result<CatalogImportSummary> = withContext(Dispatchers.IO) {
        try {
            val rawJson = context.contentResolver.openInputStream(sourceUri)?.use { input ->
                input.buffered(64 * 1024).reader(Charsets.UTF_8).use { it.readText() }
            } ?: return@withContext Result.failure(IllegalStateException("File katalog tidak dapat dibaca."))
            val res = importCatalogFromJson(rawJson)
            if (res.isSuccess) {
                savePersistentCatalogLocally()
            }
            res
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun importCatalogFromJson(rawJson: String): Result<CatalogImportSummary> = withContext(Dispatchers.IO) {
        try {
            val root = JSONObject(rawJson)
            val version = root.optInt("schemaVersion", 0)
            if (version < 1) {
                return@withContext Result.failure(IllegalArgumentException("Format file katalog tidak dikenali (schemaVersion invalid)."))
            }

            val itemsArray = root.optJSONArray("items") ?: JSONArray()
            var importedItems = 0
            var importedParts = 0
            var skippedItems = 0

            // Pre-load existing completed (sha256, sizeBytes) keys to avoid N+1 database queries during large catalog imports
            val existingCompletedKeys = HashSet<String>(256)
            for (summary in dao.getCompletedHashSizeSummaries()) {
                existingCompletedKeys.add("${summary.sha256.lowercase(Locale.ROOT)}:${summary.sizeBytes}")
            }

            val itemsBatch = ArrayList<BackupItemEntity>(minOf(itemsArray.length().coerceAtLeast(1), 250))
            val partsBatch = ArrayList<BackupPartEntity>(minOf(itemsArray.length().coerceAtLeast(1) * 2, 500))
            val nowMillis = System.currentTimeMillis()

            for (i in 0 until itemsArray.length()) {
                val obj = itemsArray.optJSONObject(i) ?: continue
                val sha256 = obj.optString("sha256", "")
                val sizeBytes = obj.optLong("sizeBytes", 0L)
                if (sha256.isBlank() || sizeBytes <= 0L) {
                    skippedItems++
                    continue
                }

                val dedupKey = "${sha256.lowercase(Locale.ROOT)}:$sizeBytes"
                // Jangan menimpa metadata backup yang sudah valid
                if (!existingCompletedKeys.add(dedupKey)) {
                    skippedItems++
                    continue
                }

                val itemId = obj.optString("id").ifBlank { java.util.UUID.randomUUID().toString() }
                val partsArr = obj.optJSONArray("parts") ?: JSONArray()
                if (partsArr.length() == 0) {
                    skippedItems++
                    continue
                }

                val entity = BackupItemEntity(
                    id = itemId,
                    sourceUri = obj.optString("sourceUri", "catalog://imported/$itemId"),
                    displayName = obj.optString("displayName", "file_$itemId"),
                    mimeType = obj.optString("mimeType", "application/octet-stream"),
                    category = obj.optString("category", "FILE"),
                    sizeBytes = sizeBytes,
                    sha256 = sha256,
                    status = JobStatus.COMPLETED.name,
                    totalParts = obj.optInt("totalParts", partsArr.length()),
                    uploadedParts = partsArr.length(),
                    uploadedBytes = sizeBytes,
                    botId = obj.optLong("botId", 0L),
                    targetChatId = obj.optLong("targetChatId", 0L),
                    createdAt = obj.optLong("createdAt", nowMillis),
                    updatedAt = nowMillis,
                    backedUpAt = obj.optLong("backedUpAt", nowMillis),
                    schemaVersion = version
                )
                itemsBatch.add(entity)
                importedItems++

                for (p in 0 until partsArr.length()) {
                    val pObj = partsArr.optJSONObject(p) ?: continue
                    val partEntity = BackupPartEntity(
                        itemId = itemId,
                        partIndex = pObj.optInt("partIndex", p + 1),
                        totalParts = pObj.optInt("totalParts", partsArr.length()),
                        partSizeBytes = pObj.optLong("partSizeBytes", 0L),
                        partSha256 = pObj.optString("partSha256", ""),
                        telegramFileId = pObj.optString("telegramFileId", ""),
                        telegramFileUniqueId = pObj.optString("telegramFileUniqueId", ""),
                        telegramMessageId = pObj.optLong("telegramMessageId", 0L),
                        botId = pObj.optLong("botId", entity.botId),
                        chatId = pObj.optLong("chatId", entity.targetChatId),
                        uploadedAt = pObj.optLong("uploadedAt", nowMillis)
                    )
                    if (partEntity.telegramFileId.isNotBlank()) {
                        partsBatch.add(partEntity)
                        importedParts++
                    }
                }

                if (itemsBatch.size >= 250 || partsBatch.size >= 500) {
                    dao.upsertItemsAndPartsBatch(itemsBatch, partsBatch)
                    itemsBatch.clear()
                    partsBatch.clear()
                }
            }

            if (itemsBatch.isNotEmpty() || partsBatch.isNotEmpty()) {
                dao.upsertItemsAndPartsBatch(itemsBatch, partsBatch)
                itemsBatch.clear()
                partsBatch.clear()
            }

            logger.log(
                level = "SUCCESS",
                category = "CATALOG",
                title = "Impor Katalog Selesai",
                message = "Diimpor: $importedItems file ($importedParts bagian), Dilewati (sudah ada): $skippedItems file."
            )
            Result.success(CatalogImportSummary(importedItems, importedParts, skippedItems))
        } catch (e: Exception) {
            logger.log("ERROR", "CATALOG", "Gagal Mengimpor Katalog", e.message ?: "File JSON rusak")
            Result.failure(e)
        }
    }

    suspend fun uploadCatalogSnapshotToTelegram(): Result<Long> = withContext(Dispatchers.IO) {
        val botConfig = tokenStore.getBackupBotConfig()
            ?: return@withContext Result.failure(IllegalStateException("Backup Bot belum dikonfigurasi (BELUM DIKONFIGURASI)."))

        if (!botConfig.isReadyForDispatch) {
            return@withContext Result.failure(
                IllegalStateException(
                    "Tujuan Backup Bot (${botConfig.verifiedChatId}) berstatus ${botConfig.resolvedStatus.displayLabel}. Wajib melakukan Verifikasi Tujuan terlebih dahulu."
                )
            )
        }

        val jsonText = buildCatalogJsonString()
        val root = JSONObject(jsonText)
        val totalItems = root.optInt("totalCompletedItems", 0)
        val totalBytes = root.optLong("totalBytes", 0L)

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "gfar_backup_catalog_$stamp.json"
        val tempFile = File(context.cacheDir, fileName)

        try {
            tempFile.writeText(jsonText, Charsets.UTF_8)
            val caption = buildString {
                appendLine("🗂 SNAPSHOT KATALOG TELEGRAM AUTO BACKUP")
                appendLine("Schema: v$CATALOG_SCHEMA_VERSION")
                appendLine("Total File: $totalItems file")
                appendLine("Total Ukuran: ${BackupAndRestoreOrchestrator.formatBytes(totalBytes)}")
                appendLine("Simpan file JSON ini untuk mengimpor ulang katalog Anda kapan saja.")
            }

            when (val res = backupClient.sendDocumentFile(
                token = botConfig.token,
                chatId = botConfig.verifiedChatId,
                file = tempFile,
                uploadFileName = fileName,
                mimeType = "application/json",
                caption = caption
            )) {
                is TelegramApiResult.Success -> {
                    val now = System.currentTimeMillis()
                    preferences.recordCatalogSnapshotTime(now)
                    logger.log(
                        level = "SUCCESS",
                        category = "CATALOG",
                        title = "Snapshot Katalog Terkirim ke Telegram",
                        message = "File $fileName ($totalItems item) berhasil dikirim ke chat Backup Bot."
                    )
                    Result.success(res.data.messageId)
                }
                is TelegramApiResult.Error -> {
                    logger.log("ERROR", "CATALOG", "Gagal Mengirim Snapshot Katalog", res.description)
                    Result.failure(IllegalStateException(res.description))
                }
            }
        } finally {
            tempFile.delete()
        }
    }
}
