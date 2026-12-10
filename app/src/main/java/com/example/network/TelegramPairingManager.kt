package com.example.network

import com.example.security.BotConfigStatus
import com.example.security.SecureTokenStore
import com.example.security.VerifiedBotConfig
import java.security.SecureRandom

sealed class PairingStepResult {
    data class BotValidated(
        val identity: TelegramBotIdentity,
        val webhookInfo: TelegramWebhookInfo,
        val verificationCode: String
    ) : PairingStepResult()

    data class WebhookConflict(
        val identity: TelegramBotIdentity,
        val webhookUrl: String
    ) : PairingStepResult()

    data class TargetVerifiedSuccess(
        val config: VerifiedBotConfig,
        val statusNote: String
    ) : PairingStepResult()

    data class PairedSuccess(
        val config: VerifiedBotConfig
    ) : PairingStepResult()

    data class WaitingForStartMessage(
        val verificationCode: String,
        val hintMessage: String
    ) : PairingStepResult()

    data class ValidationFailed(
        val reason: String,
        val status: BotConfigStatus = BotConfigStatus.GAGAL
    ) : PairingStepResult()
}

/**
 * Mengelola validasi ketat Bot Token, pemisahan Backup Bot vs Logging Bot,
 * verifikasi eksplisit ID tujuan (Telegram User ID / Chat ID untuk Backup Bot & Telegram Group ID untuk Logging Bot),
 * pemeriksaan izin anggota grup (getChatMember), serta pairing autentik (getUpdates) untuk memverifikasi
 * kepemilikan Telegram User ID tanpa pernah mengirim data secara otomatis ke pesan masuk yang tidak cocok.
 */
class TelegramPairingManager(
    private val tokenStore: SecureTokenStore,
    private val backupClient: TelegramBackupClient,
    private val loggingClient: TelegramLoggingClient
) {

    fun generateVerificationPin(): String {
        val random = SecureRandom()
        val num = 100000 + random.nextInt(900000)
        return "GFAR-$num"
    }

    /**
     * Memparse string ID tujuan (User ID / Chat ID / Group ID).
     * Mengembalikan null jika kosong atau bukan angka 64-bit yang valid (atau 0).
     */
    fun parseTargetIdOrNull(rawTargetId: String?): Long? {
        if (rawTargetId.isNullOrBlank()) return null
        val cleaned = rawTargetId.trim()
        val parsed = cleaned.toLongOrNull() ?: return null
        if (parsed == 0L) return null
        return parsed
    }

    companion object {
        private val BOT_TOKEN_FORMAT_REGEX = Regex("""^\d{6,12}:[A-Za-z0-9_-]{20,65}$""")
    }

    /**
     * Tombol "Tes Koneksi":
     * Menguji validitas Bot API Token melalui `getMe`, memastikan token Backup Bot != Logging Bot,
     * dan memeriksa `getWebhookInfo`.
     * PENTING: Hanya lulus Tes Koneksi Token TIDAK mengaktifkan pengiriman jika ID tujuan belum diisi/diverifikasi.
     */
    suspend fun validateBotToken(
        rawToken: String,
        isForBackupBot: Boolean
    ): PairingStepResult {
        val cleanToken = rawToken.trim()
        if (cleanToken.isBlank()) {
            return PairingStepResult.ValidationFailed(
                reason = "Bot API Token wajib diisi.",
                status = BotConfigStatus.BELUM_DIKONFIGURASI
            )
        }
        if (!cleanToken.matches(BOT_TOKEN_FORMAT_REGEX)) {
            return PairingStepResult.ValidationFailed(
                reason = "Format Bot Token tidak valid. Pastikan menyalin token lengkap dari @BotFather.",
                status = BotConfigStatus.GAGAL
            )
        }

        // Pastikan Backup Bot != Logging Bot
        val otherConfig = if (isForBackupBot) {
            tokenStore.getLoggingBotConfig()
        } else {
            tokenStore.getBackupBotConfig()
        }

        if (otherConfig != null && otherConfig.token == cleanToken) {
            val conflictRole = if (isForBackupBot) "Logging Bot" else "Backup Bot"
            return PairingStepResult.ValidationFailed(
                reason = "Token ini sudah digunakan untuk $conflictRole. Backup Bot dan Logging Bot wajib menggunakan dua bot Telegram yang berbeda.",
                status = BotConfigStatus.GAGAL
            )
        }

        val client = if (isForBackupBot) backupClient else loggingClient
        val meResult = client.getMe(cleanToken)
        val identity = when (meResult) {
            is TelegramApiResult.Success -> meResult.data
            is TelegramApiResult.Error -> {
                return PairingStepResult.ValidationFailed(
                    reason = "Tes Koneksi gagal (getMe): ${SecureTokenStore.redactSecrets(meResult.description)}",
                    status = BotConfigStatus.GAGAL
                )
            }
        }

        if (otherConfig != null && otherConfig.botId != 0L && otherConfig.botId == identity.id) {
            return PairingStepResult.ValidationFailed(
                reason = "Identitas bot (@${identity.username}) sama dengan bot satunya. Gunakan bot kedua yang terpisah.",
                status = BotConfigStatus.GAGAL
            )
        }

        val webhookRes = client.getWebhookInfo(cleanToken)
        val webhookInfo = when (webhookRes) {
            is TelegramApiResult.Success -> webhookRes.data
            is TelegramApiResult.Error -> {
                TelegramWebhookInfo(url = "", hasCustomCertificate = false, pendingUpdateCount = 0)
            }
        }

        return PairingStepResult.BotValidated(
            identity = identity,
            webhookInfo = webhookInfo,
            verificationCode = generateVerificationPin()
        )
    }

    /**
     * Tombol "Verifikasi Tujuan" (Backup Bot) & "Kirim Log Tes" (Logging Bot):
     * 1. Menolak jika Token atau ID Tujuan kosong (BELUM DIKONFIGURASI).
     * 2. Menolak jika ID Tujuan tidak valid (GAGAL).
     * 3. Memastikan tujuan Backup Bot != tujuan Logging Bot agar laporan log dan file backup terpisah.
     * 4. Memverifikasi keterjangkauan tujuan via `getChat(targetId)`.
     * 5. Memeriksa izin bot di grup via `getBotMemberPermissions(targetId, botId)` (khusus grup/supergroup/channel).
     * 6. Mengirim pesan verifikasi/log tes ke ID tujuan yang dikonfigurasi.
     * 7. Menyimpan status BERHASIL, namun `ownerIdentityPaired` tetap `false` sampai pengguna melakukan
     *    pairing autentik (karena keberhasilan kirim pesan saja bukan bukti kepemilikan akun Telegram).
     */
    suspend fun verifyConfiguredTarget(
        rawToken: String,
        rawTargetChatId: String,
        isForBackupBot: Boolean
    ): PairingStepResult {
        val cleanToken = rawToken.trim()
        if (cleanToken.isBlank() && rawTargetChatId.isBlank()) {
            return PairingStepResult.ValidationFailed(
                reason = "Bot API Token dan ID Tujuan wajib diisi terlebih dahulu.",
                status = BotConfigStatus.BELUM_DIKONFIGURASI
            )
        }
        if (cleanToken.isBlank()) {
            return PairingStepResult.ValidationFailed(
                reason = "Bot API Token wajib diisi.",
                status = BotConfigStatus.BELUM_DIKONFIGURASI
            )
        }
        if (rawTargetChatId.isBlank()) {
            // Token diisi tetapi ID tujuan kosong -> tandai BELUM_DIKONFIGURASI dan jangan izinkan pengiriman
            tokenStore.markTargetChangedRequiresVerification(isForBackupBot, cleanToken, null)
            return PairingStepResult.ValidationFailed(
                reason = if (isForBackupBot) {
                    "Telegram User ID / Chat ID tujuan backup wajib diisi. Pengiriman tidak diizinkan tanpa ID tujuan."
                } else {
                    "Telegram Group ID tujuan log wajib diisi. Pengiriman log tidak diizinkan tanpa Group ID."
                },
                status = BotConfigStatus.BELUM_DIKONFIGURASI
            )
        }

        val targetChatId = parseTargetIdOrNull(rawTargetChatId)
            ?: return PairingStepResult.ValidationFailed(
                reason = "Format ID Tujuan ('$rawTargetChatId') tidak valid. Gunakan angka ID Telegram yang benar (contoh: 123456789 untuk User ID atau -100123456789 untuk Group ID).",
                status = BotConfigStatus.GAGAL
            )

        // Pastikan tujuan backup != tujuan logging
        val otherConfig = if (isForBackupBot) {
            tokenStore.getLoggingBotConfig()
        } else {
            tokenStore.getBackupBotConfig()
        }
        if (otherConfig != null && otherConfig.verifiedChatId == targetChatId) {
            return PairingStepResult.ValidationFailed(
                reason = "ID Tujuan ($targetChatId) sudah digunakan pada bot satunya. Tujuan Backup Bot dan Grup Logging Bot wajib berbeda.",
                status = BotConfigStatus.GAGAL
            )
        }

        // Validasi token & identitas bot terlebih dahulu
        val tokenStep = validateBotToken(cleanToken, isForBackupBot)
        val identity = when (tokenStep) {
            is PairingStepResult.BotValidated -> tokenStep.identity
            is PairingStepResult.WebhookConflict -> tokenStep.identity
            is PairingStepResult.ValidationFailed -> return tokenStep
            else -> return PairingStepResult.ValidationFailed("Validasi token gagal.", BotConfigStatus.GAGAL)
        }

        val client = if (isForBackupBot) backupClient else loggingClient

        // Periksa keterjangkauan Chat / Grup via getChat
        val chatRes = client.getChat(cleanToken, targetChatId)
        val chatInfo = when (chatRes) {
            is TelegramApiResult.Success -> chatRes.data
            is TelegramApiResult.Error -> {
                val errMsg = "Tujuan ID $targetChatId tidak dapat dijangkau oleh @${identity.username}: ${SecureTokenStore.redactSecrets(chatRes.description)}"
                saveFailedAttempt(isForBackupBot, cleanToken, identity, targetChatId, errMsg)
                return PairingStepResult.ValidationFailed(errMsg, BotConfigStatus.GAGAL)
            }
        }

        // Untuk Logging Bot atau jika tujuan berupa grup/supergroup/channel, verifikasi izin anggota bot
        if (!isForBackupBot || chatInfo.type != "private") {
            when (val permRes = client.getBotMemberPermissions(cleanToken, targetChatId, identity.id)) {
                is TelegramApiResult.Success -> {
                    val perms = permRes.data
                    if (!perms.canSendMessages) {
                        val errMsg = "Bot @${identity.username} berada di '${chatInfo.title}' dengan status '${perms.status}', tetapi TIDAK memiliki izin mengirim pesan."
                        saveFailedAttempt(isForBackupBot, cleanToken, identity, targetChatId, errMsg)
                        return PairingStepResult.ValidationFailed(errMsg, BotConfigStatus.GAGAL)
                    }
                    if (isForBackupBot && !perms.canSendDocuments) {
                        val errMsg = "Bot @${identity.username} tidak memiliki izin mengirim dokumen (can_send_documents) pada tujuan '${chatInfo.title}'."
                        saveFailedAttempt(isForBackupBot, cleanToken, identity, targetChatId, errMsg)
                        return PairingStepResult.ValidationFailed(errMsg, BotConfigStatus.GAGAL)
                    }
                }
                is TelegramApiResult.Error -> {
                    val errMsg = "Bot @${identity.username} tidak memiliki akses/izin anggota di grup $targetChatId: ${SecureTokenStore.redactSecrets(permRes.description)}"
                    saveFailedAttempt(isForBackupBot, cleanToken, identity, targetChatId, errMsg)
                    return PairingStepResult.ValidationFailed(errMsg, BotConfigStatus.GAGAL)
                }
            }
        }

        // Kirim pesan verifikasi tujuan / log tes hanya ke targetChatId yang dikonfigurasi pengguna
        val roleTitle = if (isForBackupBot) "Backup Bot" else "Logging Bot"
        val testMessage = if (isForBackupBot) {
            buildString {
                appendLine("🔒 VERIFIKASI TUJUAN BACKUP BERHASIL")
                appendLine("Bot: @${identity.username} (ID: ${identity.id})")
                appendLine("Tujuan Terkonfigurasi: ${chatInfo.title} (ID: $targetChatId)")
                appendLine("Seluruh file backup dan snapshot katalog akan dikirim hanya ke tujuan ini.")
            }
        } else {
            buildString {
                appendLine("📡 LOG TES — TELEGRAM AUTO BACKUP")
                appendLine("Logging Bot: @${identity.username} (ID: ${identity.id})")
                appendLine("Grup Log Tujuan: ${chatInfo.title} (ID: $targetChatId)")
                appendLine("Status: Koneksi & izin pengiriman log grup terverifikasi.")
            }
        }

        val sendRes = client.sendMessage(cleanToken, targetChatId, testMessage)
        if (sendRes is TelegramApiResult.Error) {
            val errMsg = "Gagal mengirim pesan verifikasi ke tujuan $targetChatId: ${SecureTokenStore.redactSecrets(sendRes.description)}"
            saveFailedAttempt(isForBackupBot, cleanToken, identity, targetChatId, errMsg)
            return PairingStepResult.ValidationFailed(errMsg, BotConfigStatus.GAGAL)
        }

        // Pertahankan status ownerIdentityPaired hanya jika sebelumnya sudah di-pair untuk pasangan (token, targetChatId) yang sama
        val previous = if (isForBackupBot) tokenStore.getBackupBotConfig() else tokenStore.getLoggingBotConfig()
        val preserveOwnerPaired = previous != null &&
            previous.token == cleanToken &&
            previous.verifiedChatId == targetChatId &&
            previous.ownerIdentityPaired

        val now = System.currentTimeMillis()
        val verifiedConfig = VerifiedBotConfig(
            token = cleanToken,
            botId = identity.id,
            botUsername = identity.username,
            botFirstName = identity.firstName,
            verifiedChatId = targetChatId,
            verifiedChatTitle = chatInfo.title,
            verifiedUserId = if (preserveOwnerPaired) previous!!.verifiedUserId else 0L,
            verifiedAt = now,
            lastCheckedAt = now,
            lastCheckOk = true,
            lastErrorMessage = null,
            verificationStatus = BotConfigStatus.BERHASIL.name,
            ownerIdentityPaired = preserveOwnerPaired
        )

        if (isForBackupBot) {
            tokenStore.saveBackupBotConfig(verifiedConfig)
        } else {
            tokenStore.saveLoggingBotConfig(verifiedConfig)
        }

        val note = if (isForBackupBot) {
            if (preserveOwnerPaired) {
                "Tujuan ID $targetChatId (${chatInfo.title}) dapat dijangkau & identitas pemilik telah tervalidasi."
            } else {
                "Tujuan ID $targetChatId (${chatInfo.title}) berhasil diverifikasi dan dapat menerima pesan. (Catatan: Keberhasilan kirim pesan saja belum memvalidasi identitas pemilik akun; gunakan Pairing PIN bila ingin mengikat identitas pengirim secara kriptografis)."
            }
        } else {
            "Grup Tujuan Log ID $targetChatId (${chatInfo.title}) terverifikasi dan Log Tes berhasil dikirim."
        }

        return PairingStepResult.TargetVerifiedSuccess(
            config = verifiedConfig,
            statusNote = note
        )
    }

    private fun saveFailedAttempt(
        isForBackupBot: Boolean,
        cleanToken: String,
        identity: TelegramBotIdentity,
        targetChatId: Long,
        errorMsg: String
    ) {
        val now = System.currentTimeMillis()
        val failedCfg = VerifiedBotConfig(
            token = cleanToken,
            botId = identity.id,
            botUsername = identity.username,
            botFirstName = identity.firstName,
            verifiedChatId = targetChatId,
            verifiedChatTitle = "Tujuan $targetChatId",
            verifiedUserId = 0L,
            verifiedAt = 0L,
            lastCheckedAt = now,
            lastCheckOk = false,
            lastErrorMessage = SecureTokenStore.redactSecrets(errorMsg),
            verificationStatus = BotConfigStatus.GAGAL.name,
            ownerIdentityPaired = false
        )
        if (isForBackupBot) {
            tokenStore.saveBackupBotConfig(failedCfg)
        } else {
            tokenStore.saveLoggingBotConfig(failedCfg)
        }
    }

    /**
     * Sesi Pairing Autentik (Opsional / Tambahan untuk memvalidasi kepemilikan Telegram User ID):
     * - JANGAN PERNAH mengirim data ke Chat ID dari pesan masuk secara otomatis jika pengguna sudah mengisi
     *   ID tujuan yang berbeda; hanya cocokkan update yang berasal dari `expectedTargetChatId` (bila diisi)
     *   dan wajib mengandung kode PIN sesi autentik.
     */
    suspend fun pollAndVerifyPairing(
        rawToken: String,
        identity: TelegramBotIdentity,
        expectedPin: String,
        isForBackupBot: Boolean,
        expectedTargetChatId: Long? = null,
        lastOffset: Long? = null
    ): Pair<PairingStepResult, Long?> {
        val cleanToken = rawToken.trim()
        val client = if (isForBackupBot) backupClient else loggingClient

        val updatesRes = client.getUpdates(cleanToken, offset = lastOffset, timeoutSeconds = 4)
        val updates = when (updatesRes) {
            is TelegramApiResult.Success -> updatesRes.data
            is TelegramApiResult.Error -> {
                val msg = if (updatesRes.errorCode == 409) {
                    "Konflik getUpdates (409): Bot ini sedang di-polling oleh aplikasi/server lain."
                } else {
                    "Gagal mengambil update pairing: ${SecureTokenStore.redactSecrets(updatesRes.description)}"
                }
                return PairingStepResult.ValidationFailed(msg, BotConfigStatus.GAGAL) to lastOffset
            }
        }

        val nextOffset = updates.maxOfOrNull { it.updateId + 1 } ?: lastOffset

        // Hanya terima update yang:
        // 1. Mengandung kode PIN sesi autentik (bukan sekadar pesan acak).
        // 2. Jika expectedTargetChatId diberikan, update WAJIB berasal dari chat/user tersebut (mencegah pembajakan tujuan oleh pesan masuk asing).
        val matchedUpdate = updates.lastOrNull { update ->
            val txt = update.text.trim()
            val hasAuthenticPin = txt.contains(expectedPin, ignoreCase = true)
            val matchesConfiguredTarget = expectedTargetChatId == null ||
                update.chatId == expectedTargetChatId ||
                (isForBackupBot && update.senderUserId == expectedTargetChatId)
            val validChatType = if (isForBackupBot) update.chatType == "private" else true
            hasAuthenticPin && matchesConfiguredTarget && validChatType
        }

        if (matchedUpdate == null) {
            val targetHint = if (expectedTargetChatId != null) {
                "Kirim kode $expectedPin dari akun/chat ID $expectedTargetChatId ke @${identity.username}."
            } else {
                "Kirim kode $expectedPin ke @${identity.username} di Telegram."
            }
            return PairingStepResult.WaitingForStartMessage(expectedPin, targetHint) to nextOffset
        }

        if (nextOffset != null) {
            client.getUpdates(cleanToken, offset = nextOffset, timeoutSeconds = 0)
        }

        // Pastikan tidak berkonflik dengan tujuan bot satunya
        val otherConfig = if (isForBackupBot) tokenStore.getLoggingBotConfig() else tokenStore.getBackupBotConfig()
        if (otherConfig != null && otherConfig.verifiedChatId == matchedUpdate.chatId) {
            return PairingStepResult.ValidationFailed(
                reason = "Chat ID (${matchedUpdate.chatId}) sudah digunakan untuk bot satunya. Tujuan Backup dan Logging wajib berbeda.",
                status = BotConfigStatus.GAGAL
            ) to nextOffset
        }

        val roleTitle = if (isForBackupBot) "Backup Bot" else "Logging Bot"
        val confirmMessage = buildString {
            appendLine("✅ PAIRING IDENTITAS PEMILIK & TUJUAN $roleTitle BERHASIL")
            appendLine("Bot: @${identity.username} (ID: ${identity.id})")
            appendLine("Chat Tujuan: ${matchedUpdate.chatTitle} (ID: ${matchedUpdate.chatId})")
            appendLine("Telegram User ID Tervalidasi: ${matchedUpdate.senderUserId}")
            appendLine("Kode Sesi: $expectedPin")
        }

        val sendTestRes = client.sendMessage(cleanToken, matchedUpdate.chatId, confirmMessage)
        if (sendTestRes is TelegramApiResult.Error) {
            return PairingStepResult.ValidationFailed(
                reason = "Update pairing diterima tetapi pengiriman konfirmasi gagal: ${SecureTokenStore.redactSecrets(sendTestRes.description)}",
                status = BotConfigStatus.GAGAL
            ) to nextOffset
        }

        val now = System.currentTimeMillis()
        val verifiedConfig = VerifiedBotConfig(
            token = cleanToken,
            botId = identity.id,
            botUsername = identity.username,
            botFirstName = identity.firstName,
            verifiedChatId = matchedUpdate.chatId,
            verifiedChatTitle = matchedUpdate.chatTitle,
            verifiedUserId = matchedUpdate.senderUserId,
            verifiedAt = now,
            lastCheckedAt = now,
            lastCheckOk = true,
            lastErrorMessage = null,
            verificationStatus = BotConfigStatus.BERHASIL.name,
            ownerIdentityPaired = true
        )

        if (isForBackupBot) {
            tokenStore.saveBackupBotConfig(verifiedConfig)
        } else {
            tokenStore.saveLoggingBotConfig(verifiedConfig)
        }

        return PairingStepResult.PairedSuccess(verifiedConfig) to nextOffset
    }
}
