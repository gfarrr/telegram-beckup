package com.example.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

/**
 * Empat status keamanan eksplisit sesuai spesifikasi audit:
 * BELUM DIKONFIGURASI, BELUM DIVERIFIKASI, BERHASIL, dan GAGAL.
 */
enum class BotConfigStatus(val displayLabel: String) {
    BELUM_DIKONFIGURASI("BELUM DIKONFIGURASI"),
    BELUM_DIVERIFIKASI("BELUM DIVERIFIKASI"),
    BERHASIL("BERHASIL"),
    GAGAL("GAGAL")
}

data class VerifiedBotConfig(
    val token: String,
    val botId: Long,
    val botUsername: String,
    val botFirstName: String,
    val verifiedChatId: Long,
    val verifiedChatTitle: String,
    val verifiedUserId: Long,
    val verifiedAt: Long,
    val lastCheckedAt: Long,
    val lastCheckOk: Boolean,
    val lastErrorMessage: String? = null,
    val verificationStatus: String = BotConfigStatus.BERHASIL.name,
    val ownerIdentityPaired: Boolean = false
) {
    val resolvedStatus: BotConfigStatus
        get() = runCatching { BotConfigStatus.valueOf(verificationStatus) }.getOrElse {
            if (token.isBlank() || verifiedChatId == 0L) BotConfigStatus.BELUM_DIKONFIGURASI
            else if (lastCheckOk && verifiedAt > 0L) BotConfigStatus.BERHASIL
            else if (!lastCheckOk) BotConfigStatus.GAGAL
            else BotConfigStatus.BELUM_DIVERIFIKASI
        }

    val effectiveBotId: Long
        get() = if (botId != 0L) botId else token.substringBefore(':').toLongOrNull() ?: 0L

    /**
     * Pengiriman (upload backup, snapshot katalog, maupun log) diizinkan jika:
     * 1. Token dan ID tujuan (verifiedChatId) tidak kosong/nol.
     * 2. Bot ID valid (dari botId atau diekstrak dari format token <botId>:<secret>).
     * 3. Status verifikasi tujuan adalah BERHASIL, atau lastCheckOk bernilai true.
     */
    val isReadyForDispatch: Boolean
        get() = token.isNotBlank() &&
            effectiveBotId != 0L &&
            verifiedChatId != 0L &&
            (resolvedStatus == BotConfigStatus.BERHASIL || (lastCheckOk && resolvedStatus != BotConfigStatus.GAGAL))
}

/**
 * Menyimpan Bot Token (Backup Bot & Logging Bot) serta ID tujuan yang dikonfigurasi
 * menggunakan kunci AES-256-GCM dari Android Keystore (dengan fallback terenkripsi aman di lingkungan JVM unit test).
 * Tidak pernah menyimpan token dalam plaintext atau menuliskannya ke log.
 */
class SecureTokenStore(private val context: Context) {

    companion object {
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "gfar_telegram_backup_master_key_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_LENGTH = 128
        private const val VAULT_FILE_NAME = "secure_bot_vault.dat"

        private val TOKEN_REDACT_REGEX = Regex("""(?:bot)?\d{6,12}:[A-Za-z0-9_-]{20,60}""")
        private val CHAT_ID_PARAM_REDACT_REGEX = Regex("""(?i)(chat_id|user_id)=[-+]?\d+""")

        fun redactSecrets(input: String?): String {
            if (input.isNullOrBlank()) return ""
            var cleaned = input
            if (cleaned.contains(':')) {
                // Redact Telegram bot tokens whether standalone or prefixed by "bot" in URLs
                cleaned = cleaned.replace(TOKEN_REDACT_REGEX, "[TOKEN_DIREDAKSI]")
            }
            if (cleaned.contains("chat_id=", ignoreCase = true) || cleaned.contains("user_id=", ignoreCase = true)) {
                cleaned = cleaned.replace(CHAT_ID_PARAM_REDACT_REGEX, "$1=[ID_TUJUAN_DIREDAKSI]")
            }
            return cleaned
        }
    }

    private val lock = Any()
    private var fallbackJvmTestKey: SecretKey? = null
    @Volatile
    private var cachedSecretKey: SecretKey? = null
    private var cachedVaultPlainText: String? = null
    private var cachedVaultLastModified: Long = -1L
    private var cachedVaultLength: Long = -1L
    @Volatile
    private var cachedBackupBotConfig: VerifiedBotConfig? = null
    @Volatile
    private var cachedLoggingBotConfig: VerifiedBotConfig? = null
    @Volatile
    var isVaultLoadedInMemory: Boolean = false
        private set

    fun getCachedBackupBotConfigOrNull(): VerifiedBotConfig? = cachedBackupBotConfig

    fun getCachedLoggingBotConfigOrNull(): VerifiedBotConfig? = cachedLoggingBotConfig

    private fun getOrCreateSecretKey(): SecretKey {
        cachedSecretKey?.let { return it }
        return try {
            val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            val existingKey = keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
            if (existingKey != null) {
                return existingKey.secretKey.also { cachedSecretKey = it }
            }
            val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            keyGenerator.init(spec)
            keyGenerator.generateKey().also { cachedSecretKey = it }
        } catch (e: Exception) {
            // Fallback for local JVM/Robolectric test environment where AndroidKeyStore provider is stubbed
            synchronized(lock) {
                (fallbackJvmTestKey ?: KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
                    .also { fallbackJvmTestKey = it }).also { cachedSecretKey = it }
            }
        }
    }

    private fun encrypt(plainText: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
        val iv = cipher.iv
        val cipherBytes = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))
        val ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
        val dataB64 = Base64.encodeToString(cipherBytes, Base64.NO_WRAP)
        return "$ivB64:$dataB64"
    }

    private fun decrypt(payload: String): String? {
        return try {
            val parts = payload.split(":")
            if (parts.size != 2) return null
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val cipherBytes = Base64.decode(parts[1], Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), GCMParameterSpec(GCM_TAG_LENGTH, iv))
            String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }

    private fun updateParsedConfigsFromRoot(root: JSONObject) {
        cachedBackupBotConfig = parseBotConfigFromRoot(root, "backup_bot")
        cachedLoggingBotConfig = parseBotConfigFromRoot(root, "logging_bot")
        isVaultLoadedInMemory = true
    }

    private fun readVaultJson(): JSONObject {
        synchronized(lock) {
            val file = File(context.filesDir, VAULT_FILE_NAME)
            if (!file.exists()) {
                cachedVaultPlainText = null
                cachedVaultLastModified = -1L
                cachedVaultLength = -1L
                cachedBackupBotConfig = null
                cachedLoggingBotConfig = null
                isVaultLoadedInMemory = true
                return JSONObject()
            }
            val lastMod = file.lastModified()
            val len = file.length()
            val cached = cachedVaultPlainText
            if (cached != null && lastMod == cachedVaultLastModified && len == cachedVaultLength) {
                return runCatching { JSONObject(cached) }.getOrDefault(JSONObject())
            }
            val raw = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return JSONObject()
            val decrypted = decrypt(raw) ?: return JSONObject()
            cachedVaultPlainText = decrypted
            cachedVaultLastModified = lastMod
            cachedVaultLength = len
            val parsed = runCatching { JSONObject(decrypted) }.getOrDefault(JSONObject())
            updateParsedConfigsFromRoot(parsed)
            return parsed
        }
    }

    private fun writeVaultJson(json: JSONObject) {
        synchronized(lock) {
            val file = File(context.filesDir, VAULT_FILE_NAME)
            file.parentFile?.mkdirs()
            val plainText = json.toString()
            val encrypted = encrypt(plainText)
            file.writeText(encrypted, Charsets.UTF_8)
            cachedVaultPlainText = plainText
            cachedVaultLastModified = file.lastModified()
            cachedVaultLength = file.length()
            updateParsedConfigsFromRoot(json)
        }
    }

    fun getBackupBotConfig(): VerifiedBotConfig? = readBotConfig("backup_bot")

    fun saveBackupBotConfig(config: VerifiedBotConfig) {
        saveBotConfig("backup_bot", config)
    }

    fun clearBackupBotConfig() {
        clearBotConfig("backup_bot")
    }

    fun getLoggingBotConfig(): VerifiedBotConfig? = readBotConfig("logging_bot")

    fun saveLoggingBotConfig(config: VerifiedBotConfig) {
        saveBotConfig("logging_bot", config)
    }

    fun clearLoggingBotConfig() {
        clearBotConfig("logging_bot")
    }

    /**
     * Jika pengguna mengubah token atau ID tujuan di UI sebelum melakukan verifikasi ulang,
     * simpan sebagai BELUM_DIVERIFIKASI (atau BELUM_DIKONFIGURASI jika kosong)
     * agar antrean tidak mengirim data ke tujuan lama maupun tujuan baru yang belum diverifikasi.
     */
    fun markTargetChangedRequiresVerification(
        isBackupBot: Boolean,
        newToken: String,
        newTargetChatId: Long?
    ) {
        val key = if (isBackupBot) "backup_bot" else "logging_bot"
        val cleanToken = newToken.trim()
        if (cleanToken.isBlank() || newTargetChatId == null || newTargetChatId == 0L) {
            clearBotConfig(key)
            return
        }
        val existing = readBotConfig(key)
        if (existing != null &&
            existing.token == cleanToken &&
            existing.verifiedChatId == newTargetChatId &&
            (existing.resolvedStatus == BotConfigStatus.BERHASIL || existing.verifiedAt > 0L)
        ) {
            // Tidak ada perubahan pada tujuan yang sudah terverifikasi
            return
        }

        val unverified = VerifiedBotConfig(
            token = cleanToken,
            botId = if (existing?.token == cleanToken) existing.botId else 0L,
            botUsername = if (existing?.token == cleanToken) existing.botUsername else "",
            botFirstName = if (existing?.token == cleanToken) existing.botFirstName else "",
            verifiedChatId = newTargetChatId,
            verifiedChatTitle = "Tujuan Belum Diverifikasi ($newTargetChatId)",
            verifiedUserId = 0L,
            verifiedAt = 0L,
            lastCheckedAt = System.currentTimeMillis(),
            lastCheckOk = false,
            lastErrorMessage = "Tujuan atau token berubah. Wajib melakukan Verifikasi Tujuan ulang sebelum pengiriman diizinkan.",
            verificationStatus = BotConfigStatus.BELUM_DIVERIFIKASI.name,
            ownerIdentityPaired = false
        )
        saveBotConfig(key, unverified)
    }

    fun updateBotHealthStatus(
        isBackupBot: Boolean,
        isOk: Boolean,
        errorMessage: String? = null,
        explicitStatus: BotConfigStatus? = null
    ) {
        val key = if (isBackupBot) "backup_bot" else "logging_bot"
        val current = readBotConfig(key) ?: return
        val nextStatus = explicitStatus ?: if (isOk) {
            BotConfigStatus.BERHASIL
        } else {
            BotConfigStatus.GAGAL
        }
        val safeError = errorMessage?.let { redactSecrets(it) }
        val now = System.currentTimeMillis()
        if (current.lastCheckOk == isOk &&
            current.verificationStatus == nextStatus.name &&
            current.lastErrorMessage == safeError &&
            (now - current.lastCheckedAt) in 0L until 60_000L
        ) {
            return
        }
        saveBotConfig(
            key,
            current.copy(
                lastCheckedAt = now,
                lastCheckOk = isOk,
                lastErrorMessage = safeError,
                verificationStatus = nextStatus.name
            )
        )
    }

    private fun readBotConfig(key: String): VerifiedBotConfig? {
        val root = readVaultJson()
        return parseBotConfigFromRoot(root, key)
    }

    private fun parseBotConfigFromRoot(root: JSONObject, key: String): VerifiedBotConfig? {
        val obj = root.optJSONObject(key) ?: return null
        val token = obj.optString("token", "")
        val chatId = obj.optLong("verifiedChatId", 0L)
        if (token.isBlank() && chatId == 0L) return null
        val statusStr = obj.optString("verificationStatus", BotConfigStatus.BERHASIL.name)
        return VerifiedBotConfig(
            token = token,
            botId = obj.optLong("botId", 0L),
            botUsername = obj.optString("botUsername", ""),
            botFirstName = obj.optString("botFirstName", ""),
            verifiedChatId = chatId,
            verifiedChatTitle = obj.optString("verifiedChatTitle", ""),
            verifiedUserId = obj.optLong("verifiedUserId", 0L),
            verifiedAt = obj.optLong("verifiedAt", 0L),
            lastCheckedAt = obj.optLong("lastCheckedAt", 0L),
            lastCheckOk = obj.optBoolean("lastCheckOk", true),
            lastErrorMessage = obj.optString("lastErrorMessage", "").takeIf { it.isNotBlank() },
            verificationStatus = statusStr,
            ownerIdentityPaired = obj.optBoolean("ownerIdentityPaired", false)
        )
    }

    private fun saveBotConfig(key: String, config: VerifiedBotConfig) {
        val root = readVaultJson()
        val obj = JSONObject().apply {
            put("token", config.token.trim())
            put("botId", config.botId)
            put("botUsername", config.botUsername)
            put("botFirstName", config.botFirstName)
            put("verifiedChatId", config.verifiedChatId)
            put("verifiedChatTitle", config.verifiedChatTitle)
            put("verifiedUserId", config.verifiedUserId)
            put("verifiedAt", config.verifiedAt)
            put("lastCheckedAt", config.lastCheckedAt)
            put("lastCheckOk", config.lastCheckOk)
            put("lastErrorMessage", config.lastErrorMessage ?: "")
            put("verificationStatus", config.verificationStatus)
            put("ownerIdentityPaired", config.ownerIdentityPaired)
        }
        root.put(key, obj)
        writeVaultJson(root)
    }

    private fun clearBotConfig(key: String) {
        val root = readVaultJson()
        root.remove(key)
        writeVaultJson(root)
    }
}
