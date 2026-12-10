package com.example.logging

import com.example.data.db.ActivityLogEntity
import com.example.data.db.BackupDao
import com.example.data.prefs.AppPreferencesRepository
import com.example.network.TelegramApiResult
import com.example.network.TelegramLoggingClient
import com.example.security.BotConfigStatus
import com.example.security.SecureTokenStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Mencatat aktivitas terstruktur ke Room database lokal (dengan redaksi otomatis rahasia & sanitasi data pribadi)
 * serta mem-batch pengiriman log HANYA ke Telegram Group ID tujuan log yang telah dikonfigurasi dan diverifikasi
 * melalui Logging Bot yang terpisah dari Backup Bot.
 */
class ActivityLogger(
    private val dao: BackupDao,
    private val tokenStore: SecureTokenStore,
    private val preferences: AppPreferencesRepository,
    private val loggingClient: TelegramLoggingClient
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val dispatchMutex = Mutex()
    private val timeFormat = SimpleDateFormat("dd MMM HH:mm:ss", Locale.forLanguageTag("id-ID"))
    private val recentLogSignatures = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val insertCounter = java.util.concurrent.atomic.AtomicInteger(0)
    private val clearGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile
    private var scheduledFlushJob: kotlinx.coroutines.Job? = null

    init {
        // Pemantau berkala di latar belakang untuk memastikan tidak ada log yang tertinggal jika sempat offline
        scope.launch {
            while (isActive) {
                delay(25_000L)
                runCatching {
                    flushPendingLogsToTelegram()
                }
            }
        }
    }

    fun clearDeduplicationCache() {
        recentLogSignatures.clear()
    }

    fun markClearedNow() {
        clearGeneration.incrementAndGet()
        recentLogSignatures.clear()
    }

    companion object {
        const val CATEGORY_SYSTEM_DIAGNOSTICS = "SYSTEM_DIAGNOSTICS"
        const val CATEGORY_MEMORY = "MEMORY"
        const val CATEGORY_PROCESS_EXIT = "PROCESS_EXIT"
        const val CATEGORY_SERVICE_LIFECYCLE = "SERVICE_LIFECYCLE"
        const val CATEGORY_BACKGROUND_SCAN = "BACKGROUND_SCAN"
        const val CATEGORY_SCAN_CONCURRENCY = "SCAN_CONCURRENCY"
        const val CATEGORY_PERFORMANCE = "PERFORMANCE"
        const val CATEGORY_ANR_DIAGNOSTICS = "ANR_DIAGNOSTICS"

        val LOCAL_DIAGNOSTIC_CATEGORIES = setOf(
            "DIAGNOSTICS",
            "AUTO_SCAN",
            CATEGORY_SYSTEM_DIAGNOSTICS,
            CATEGORY_MEMORY,
            CATEGORY_PROCESS_EXIT,
            CATEGORY_SERVICE_LIFECYCLE,
            CATEGORY_BACKGROUND_SCAN,
            CATEGORY_SCAN_CONCURRENCY,
            CATEGORY_PERFORMANCE,
            CATEGORY_ANR_DIAGNOSTICS
        )

        private val LOCAL_URI_REDACT_REGEX = Regex("""(?:content|file)://[^\s|]+""")

        /**
         * Menyaring token, kredensial, URI lokal sensitif (`content://...`), dan path internal
         * agar tidak pernah bocor ke log lokal maupun laporan jarak jauh ke grup Telegram.
         */
        fun sanitizeLogContent(raw: String?): String {
            if (raw.isNullOrBlank()) return ""
            var cleaned = SecureTokenStore.redactSecrets(raw)
            // Redact raw content:// or file:// URIs that could expose internal device paths
            if (cleaned.contains("://")) {
                cleaned = cleaned.replace(LOCAL_URI_REDACT_REGEX, "[URI_LOKAL_DISEMBUNYIKAN]")
            }
            return cleaned
        }
    }

    fun logAsync(
        level: String,
        category: String,
        title: String,
        message: String
    ) {
        val generationAtRequest = clearGeneration.get()
        scope.launch {
            if (clearGeneration.get() != generationAtRequest) return@launch
            log(level, category, title, message, generationAtRequest)
        }
    }

    suspend fun log(
        level: String,
        category: String,
        title: String,
        message: String
    ) {
        log(level, category, title, message, clearGeneration.get())
    }

    private suspend fun log(
        level: String,
        category: String,
        title: String,
        message: String,
        expectedGeneration: Long
    ) {
        val safeTitle = sanitizeLogContent(title)
        val safeMessage = sanitizeLogContent(message)
        val now = System.currentTimeMillis()
        val upperCategory = category.uppercase()
        val isLocalForensicCategory = upperCategory in LOCAL_DIAGNOSTIC_CATEGORIES
        val isBackgroundPeriodicCategory = upperCategory in setOf("STANDBY", "SCANNER", "SCHEDULER", "OBSERVER")
        val dedupKey = if (isBackgroundPeriodicCategory) {
            "${level.uppercase()}|$upperCategory|$safeTitle"
        } else {
            "${level.uppercase()}|$upperCategory|$safeTitle|$safeMessage"
        }
        val cooldownMs = when {
            isLocalForensicCategory -> if (level.equals("ERROR", ignoreCase = true) || level.equals("WARN", ignoreCase = true)) 15_000L else 60_000L
            isBackgroundPeriodicCategory -> 90_000L
            level.equals("ERROR", ignoreCase = true) -> 20_000L
            level.equals("WARN", ignoreCase = true) -> 45_000L
            else -> 60_000L
        }
        val prevTimestamp = recentLogSignatures[dedupKey]
        if (prevTimestamp != null && (now - prevTimestamp) in 0L until cooldownMs) {
            return
        }
        recentLogSignatures[dedupKey] = now
        if (recentLogSignatures.size > 512) {
            val cutoff = now - 90_000L
            recentLogSignatures.entries.removeIf { it.value < cutoff }
        }

        if (clearGeneration.get() != expectedGeneration) {
            return
        }
        dao.insertLog(
            ActivityLogEntity(
                level = level,
                category = category,
                title = safeTitle,
                message = safeMessage,
                createdAt = now,
                forwardedToTelegram = false
            )
        )
        if (insertCounter.incrementAndGet() % 25 == 0) {
            runCatching { dao.pruneOldLogs() }
        }
        if (isLocalForensicCategory) {
            return
        }
        // Gabungkan (coalesce) pengiriman log latar belakang ke grup Telegram agar tidak membanjiri grup
        val currentFlush = scheduledFlushJob
        if (currentFlush == null || !currentFlush.isActive) {
            scheduledFlushJob = scope.launch {
                try {
                    delay(1_200L)
                    val ok = flushPendingLogsToTelegram()
                    if (!ok) {
                        delay(4_000L)
                        flushPendingLogsToTelegram()
                    }
                } catch (_: Throwable) {
                    // Ignore background coroutine cancellation or closed database during teardown
                }
            }
        }
    }

    /**
     * Hanya teruskan log yang relevan ke grup Telegram sesuai permintaan pengguna:
     * - Proses upload & upload sukses (UPLOAD / BACKUP, kecuali hasil scan/antrean)
     * - Proses download & download sukses (DOWNLOAD / RESTORE)
     * - Setelan apps diubah / konfigurasi bot (PENGATURAN / PAIRING / CATALOG)
     * - User melakukan pratinjau media (PREVIEW)
     * - Ada error / peringatan penting di apps (ERROR / WARN)
     * Jangan kirim hasil pemindaian media, urutan/ukuran file hasil scan, detak standby, atau telemetri diagnostik internal.
     */
    private fun shouldForwardLogToTelegram(entry: ActivityLogEntity): Boolean {
        val upperCat = entry.category.uppercase()
        if (upperCat in LOCAL_DIAGNOSTIC_CATEGORIES) {
            return false
        }
        val upperTitle = entry.title.uppercase()
        if (upperTitle.startsWith("FILE MASUK ANTREAN") ||
            upperTitle.startsWith("AUTO BACKUP MENDETEKSI") ||
            upperTitle.startsWith("FOLDER SAF MENEMUKAN") ||
            upperTitle.startsWith("PEMINDAIAN FILE LAMA")
        ) {
            return false
        }
        if (entry.level.equals("ERROR", ignoreCase = true) ||
            entry.level.equals("WARN", ignoreCase = true)
        ) {
            return true
        }
        return upperCat in setOf(
            "UPLOAD",
            "BACKUP",
            "DOWNLOAD",
            "RESTORE",
            "PREVIEW",
            "PENGATURAN",
            "PAIRING",
            "CATALOG"
        )
    }

    /**
     * Mengirim seluruh antrean log aktivitas HANYA ke Group ID yang telah dikonfigurasi dan berstatus BERHASIL
     * pada Logging Bot. Tidak pernah menggunakan fallback ke Backup Bot atau chat lain.
     */
    suspend fun flushPendingLogsToTelegram(): Boolean {
        return dispatchMutex.withLock {
            val settings = preferences.getSnapshot()
            if (!settings.forwardLogsToTelegram) return@withLock false

            val logBot = tokenStore.getLoggingBotConfig() ?: return@withLock false
            // Jangan izinkan pengiriman jika token atau Group ID tujuan kosong, atau belum terverifikasi BERHASIL
            if (!logBot.isReadyForDispatch) {
                return@withLock false
            }

            // Pastikan tujuan Logging Bot tidak sama dengan Backup Bot
            val backupBot = tokenStore.getBackupBotConfig()
            if (backupBot != null && (backupBot.token == logBot.token || backupBot.verifiedChatId == logBot.verifiedChatId)) {
                tokenStore.updateBotHealthStatus(
                    isBackupBot = false,
                    isOk = false,
                    errorMessage = "Konflik keamanan: Token atau Group ID Logging Bot sama dengan Backup Bot.",
                    explicitStatus = BotConfigStatus.GAGAL
                )
                return@withLock false
            }

            val targetGroupId = logBot.verifiedChatId
            var allBatchesSucceeded = true

            // Loop hingga seluruh batch log yang tertunda terkirim ke grup tujuan
            var safetyBatchCounter = 0
            while (safetyBatchCounter < 10) {
                safetyBatchCounter++
                val unforwarded = dao.getUnforwardedLogs()
                if (unforwarded.isEmpty()) break

                val (toForward, toSkip) = unforwarded.partition { shouldForwardLogToTelegram(it) }
                if (toSkip.isNotEmpty()) {
                    dao.markLogsForwarded(toSkip.map { it.id })
                }
                if (toForward.isEmpty()) {
                    continue
                }

                // Gabungkan hingga 15 log per pesan agar grup log lebih ringkas dan tidak banjir pesan
                val chunks = toForward.chunked(15)
                var chunkFailed = false

                for (chunk in chunks) {
                    val batchText = buildString {
                        appendLine("📡 LIVE LOG — TELEGRAM AUTO BACKUP")
                        appendLine("Grup Tujuan: ${logBot.verifiedChatTitle.ifBlank { "Grup Log" }} ($targetGroupId)")
                        appendLine("────────────────────────")
                        for (entry in chunk) {
                            val badge = when (entry.level) {
                                "SUCCESS" -> "✅ [BERHASIL]"
                                "WARN" -> "⚠️ [PERINGATAN]"
                                "ERROR" -> "❌ [ERROR / GAGAL]"
                                else -> when (entry.category) {
                                    "STANDBY" -> "🟢 [STANDBY 24/7]"
                                    "RECOVERY" -> "🔄 [PEMULIHAN]"
                                    "UPLOAD" -> "⬆️ [UPLOAD]"
                                    "DOWNLOAD", "RESTORE" -> "⬇️ [UNDUH/RESTORE]"
                                    "PREVIEW" -> "👁️ [PRATINJAU MEDIA]"
                                    "PENGATURAN", "PAIRING" -> "⚙️ [PENGATURAN]"
                                    else -> "ℹ️ [AKTIVITAS]"
                                }
                            }
                            val ts = timeFormat.format(Date(entry.createdAt))
                            appendLine("$badge [$ts] [${entry.category}]")
                            appendLine("• ${sanitizeLogContent(entry.title)}")
                            if (entry.message.isNotBlank()) {
                                appendLine("  ↳ ${sanitizeLogContent(entry.message)}")
                            }
                        }
                    }

                    val ids = chunk.map { it.id }
                    when (val res = loggingClient.sendBatchLogMessage(logBot.token, targetGroupId, batchText)) {
                        is TelegramApiResult.Success -> {
                            dao.markLogsForwarded(ids)
                            tokenStore.updateBotHealthStatus(
                                isBackupBot = false,
                                isOk = true,
                                explicitStatus = BotConfigStatus.BERHASIL
                            )
                        }
                        is TelegramApiResult.Error -> {
                            dao.incrementLogRetry(ids)
                            val isPermanentAuthError = !res.isRetryable && (
                                res.errorCode == 401 ||
                                    res.errorCode == 403 ||
                                    res.description.contains("chat not found", ignoreCase = true)
                                )
                            tokenStore.updateBotHealthStatus(
                                isBackupBot = false,
                                isOk = !isPermanentAuthError,
                                errorMessage = res.description,
                                explicitStatus = if (isPermanentAuthError) BotConfigStatus.GAGAL else BotConfigStatus.BERHASIL
                            )
                            if (res.retryAfterSeconds != null && res.retryAfterSeconds > 0) {
                                delay(res.retryAfterSeconds.coerceAtMost(15) * 1000L)
                            }
                            chunkFailed = true
                            allBatchesSucceeded = false
                            break
                        }
                    }
                }

                if (chunkFailed) {
                    break
                }
            }
            if (allBatchesSucceeded) {
                runCatching { dao.pruneOldLogs() }
            }
            allBatchesSucceeded
        }
    }
}
