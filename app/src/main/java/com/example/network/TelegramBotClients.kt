package com.example.network

import com.example.security.SecureTokenStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONObject

data class TelegramBotIdentity(
    val id: Long,
    val isBot: Boolean,
    val firstName: String,
    val username: String
)

data class TelegramWebhookInfo(
    val url: String,
    val hasCustomCertificate: Boolean,
    val pendingUpdateCount: Int
)

data class TelegramChatInfo(
    val id: Long,
    val type: String, // "private", "group", "supergroup", "channel"
    val title: String,
    val username: String
)

data class TelegramBotMemberPermissions(
    val status: String, // "administrator", "member", "restricted", "left", "kicked"
    val canSendMessages: Boolean,
    val canSendDocuments: Boolean
)

data class TelegramIncomingUpdate(
    val updateId: Long,
    val chatId: Long,
    val chatType: String,
    val chatTitle: String,
    val senderUserId: Long,
    val senderUsername: String,
    val senderName: String,
    val text: String,
    val dateSeconds: Long
)

data class TelegramDocumentReceipt(
    val messageId: Long,
    val fileId: String,
    val fileUniqueId: String,
    val fileName: String,
    val fileSize: Long,
    val mimeType: String
)

sealed class TelegramApiResult<out T> {
    data class Success<T>(val data: T) : TelegramApiResult<T>()
    data class Error(
        val httpCode: Int,
        val errorCode: Int,
        val description: String,
        val isRetryable: Boolean,
        val retryAfterSeconds: Int? = null
    ) : TelegramApiResult<Nothing>()
}

/**
 * Klien HTTP bersama untuk komunikasi langsung ke Telegram Bot API.
 * Mendukung streaming upload/download, pembacaan error 429 retry_after,
 * dan redaksi token otomatis dari semua pesan error.
 */
object SharedTelegramHttp {
    val client: OkHttpClient by lazy {
        val dispatcher = okhttp3.Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 16
        }
        OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
            .connectionPool(okhttp3.ConnectionPool(16, 5, TimeUnit.MINUTES))
            .connectTimeout(25, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    // Klien HTTP khusus untuk unduhan pratinjau/restore agar tidak mengantre di belakang upload aktif
    // Menggunakan HTTP/1.1 keep-alive agar setiap bagian paralel memperoleh koneksi TCP independen (tanpa bottleneck window HTTP/2 tunggal)
    val downloadClient: OkHttpClient by lazy {
        val dispatcher = okhttp3.Dispatcher().apply {
            maxRequests = 48
            maxRequestsPerHost = 20
        }
        OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
            .connectionPool(okhttp3.ConnectionPool(20, 5, TimeUnit.MINUTES))
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    // Klien HTTP terpisah khusus Logging Bot agar pengiriman log tidak pernah menahan slot koneksi upload
    val loggingClient: OkHttpClient by lazy {
        val dispatcher = okhttp3.Dispatcher().apply {
            maxRequests = 8
            maxRequestsPerHost = 4
        }
        OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .connectionPool(okhttp3.ConnectionPool(4, 3, TimeUnit.MINUTES))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}

open class BaseTelegramBotClient {

    protected open val httpClient: OkHttpClient = SharedTelegramHttp.client
    protected open val downloadHttpClient: OkHttpClient = SharedTelegramHttp.downloadClient

    protected open fun buildBotUrl(token: String, method: String): String {
        return "https://api.telegram.org/bot${token.trim()}/$method"
    }

    protected open fun buildFileDownloadUrl(token: String, filePath: String): String {
        return "https://api.telegram.org/file/bot${token.trim()}/$filePath"
    }

    open suspend fun getMe(token: String): TelegramApiResult<TelegramBotIdentity> = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(buildBotUrl(token, "getMe"))
            .get()
            .build()
        executeJsonRequest(request) { resultObj ->
            TelegramBotIdentity(
                id = resultObj.getLong("id"),
                isBot = resultObj.optBoolean("is_bot", true),
                firstName = resultObj.optString("first_name", "Bot"),
                username = resultObj.optString("username", "")
            )
        }
    }

    open suspend fun getWebhookInfo(token: String): TelegramApiResult<TelegramWebhookInfo> = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(buildBotUrl(token, "getWebhookInfo"))
            .get()
            .build()
        executeJsonRequest(request) { resultObj ->
            TelegramWebhookInfo(
                url = resultObj.optString("url", ""),
                hasCustomCertificate = resultObj.optBoolean("has_custom_certificate", false),
                pendingUpdateCount = resultObj.optInt("pending_update_count", 0)
            )
        }
    }

    open suspend fun getChat(
        token: String,
        chatId: Long
    ): TelegramApiResult<TelegramChatInfo> = withContext(Dispatchers.IO) {
        val url = "${buildBotUrl(token, "getChat")}?chat_id=$chatId"
        val request = Request.Builder().url(url).get().build()
        executeJsonRequest(request) { resultObj ->
            val resolvedTitle = resultObj.optString("title").ifBlank {
                listOf(
                    resultObj.optString("first_name"),
                    resultObj.optString("last_name")
                ).filter { it.isNotBlank() }.joinToString(" ").ifBlank {
                    resultObj.optString("username", "Chat $chatId")
                }
            }
            TelegramChatInfo(
                id = resultObj.optLong("id", chatId),
                type = resultObj.optString("type", "private"),
                title = resolvedTitle,
                username = resultObj.optString("username", "")
            )
        }
    }

    open suspend fun getBotMemberPermissions(
        token: String,
        chatId: Long,
        botUserId: Long
    ): TelegramApiResult<TelegramBotMemberPermissions> = withContext(Dispatchers.IO) {
        val url = "${buildBotUrl(token, "getChatMember")}?chat_id=$chatId&user_id=$botUserId"
        val request = Request.Builder().url(url).get().build()
        executeJsonRequest(request) { resultObj ->
            val status = resultObj.optString("status", "member")
            val isNotMember = status == "left" || status == "kicked"
            val canSendMsg = when {
                isNotMember -> false
                status == "restricted" -> resultObj.optBoolean("can_send_messages", true)
                status == "administrator" -> {
                    if (resultObj.has("can_send_messages")) resultObj.optBoolean("can_send_messages", true)
                    else if (resultObj.has("can_post_messages")) resultObj.optBoolean("can_post_messages", true)
                    else true
                }
                else -> true
            }
            val canSendDoc = when {
                isNotMember -> false
                status == "restricted" -> resultObj.optBoolean("can_send_documents", canSendMsg)
                else -> canSendMsg
            }
            TelegramBotMemberPermissions(
                status = status,
                canSendMessages = canSendMsg,
                canSendDocuments = canSendDoc
            )
        }
    }

    open suspend fun getUpdates(
        token: String,
        offset: Long? = null,
        timeoutSeconds: Int = 5
    ): TelegramApiResult<List<TelegramIncomingUpdate>> = withContext(Dispatchers.IO) {
        val urlBuilder = StringBuilder(buildBotUrl(token, "getUpdates"))
            .append("?timeout=").append(timeoutSeconds.coerceIn(0, 15))
            .append("&allowed_updates=%5B%22message%22,%22channel_post%22%5D")
        if (offset != null) {
            urlBuilder.append("&offset=").append(offset)
        }

        val request = Request.Builder()
            .url(urlBuilder.toString())
            .get()
            .build()

        try {
            httpClient.newCall(request).execute().use { response ->
                val rawBody = response.body?.string().orEmpty()
                val json = runCatching { JSONObject(rawBody) }.getOrNull()
                if (!response.isSuccessful || json == null || !json.optBoolean("ok", false)) {
                    if (isTransientGatewayHttpCode(response.code)) {
                        evictIdleConnectionsQuietly(httpClient)
                    }
                    return@withContext parseTelegramError(response.code, json, rawBody)
                }

                val array = json.optJSONArray("result")
                val list = mutableListOf<TelegramIncomingUpdate>()
                if (array != null) {
                    for (i in 0 until array.length()) {
                        val item = array.optJSONObject(i) ?: continue
                        val updateId = item.optLong("update_id", 0L)
                        val msg = item.optJSONObject("message")
                            ?: item.optJSONObject("channel_post")
                            ?: continue
                        val chat = msg.optJSONObject("chat") ?: continue
                        val chatId = chat.optLong("id", 0L)
                        val chatType = chat.optString("type", "private")
                        val chatTitle = chat.optString("title").ifBlank {
                            listOf(
                                chat.optString("first_name"),
                                chat.optString("last_name")
                            ).filter { it.isNotBlank() }.joinToString(" ").ifBlank {
                                chat.optString("username", "Chat $chatId")
                            }
                        }
                        val from = msg.optJSONObject("from")
                        val senderUserId = from?.optLong("id", chatId) ?: chatId
                        val senderUsername = from?.optString("username", "").orEmpty()
                        val senderName = listOfNotNull(
                            from?.optString("first_name"),
                            from?.optString("last_name")
                        ).filter { it.isNotBlank() }.joinToString(" ").ifBlank { chatTitle }
                        val text = msg.optString("text", "")
                        val dateSec = msg.optLong("date", 0L)

                        if (chatId != 0L) {
                            list.add(
                                TelegramIncomingUpdate(
                                    updateId = updateId,
                                    chatId = chatId,
                                    chatType = chatType,
                                    chatTitle = chatTitle,
                                    senderUserId = senderUserId,
                                    senderUsername = senderUsername,
                                    senderName = senderName,
                                    text = text,
                                    dateSeconds = dateSec
                                )
                            )
                        }
                    }
                }
                TelegramApiResult.Success(list)
            }
        } catch (e: IOException) {
            evictIdleConnectionsQuietly(httpClient)
            TelegramApiResult.Error(
                httpCode = 0,
                errorCode = -1,
                description = "Koneksi jaringan ke Telegram gagal: ${SecureTokenStore.redactSecrets(e.message)}",
                isRetryable = true
            )
        } catch (e: Exception) {
            TelegramApiResult.Error(
                httpCode = 0,
                errorCode = -2,
                description = "Kesalahan tak terduga: ${SecureTokenStore.redactSecrets(e.message)}",
                isRetryable = false
            )
        }
    }

    open suspend fun sendMessage(
        token: String,
        chatId: Long,
        text: String
    ): TelegramApiResult<Long> = withContext(Dispatchers.IO) {
        val payload = JSONObject().apply {
            put("chat_id", chatId)
            put("text", text)
            put("disable_web_page_preview", true)
        }
        val body = payload.toString().toRequestBody(
            "application/json; charset=utf-8".toMediaTypeOrNull()
        )
        val request = Request.Builder()
            .url(buildBotUrl(token, "sendMessage"))
            .post(body)
            .build()

        executeJsonRequest(request) { resultObj ->
            resultObj.optLong("message_id", 0L)
        }
    }

    open suspend fun deleteMessage(
        token: String,
        chatId: Long,
        messageId: Long
    ): TelegramApiResult<Boolean> = withContext(Dispatchers.IO) {
        if (chatId == 0L || messageId <= 0L) {
            return@withContext TelegramApiResult.Success(false)
        }
        val payload = JSONObject().apply {
            put("chat_id", chatId)
            put("message_id", messageId)
        }
        val body = payload.toString().toRequestBody(
            "application/json; charset=utf-8".toMediaTypeOrNull()
        )
        val request = Request.Builder()
            .url(buildBotUrl(token, "deleteMessage"))
            .post(body)
            .build()

        executeJsonRequest(request) { true }
    }

    protected fun evictIdleConnectionsQuietly(clientToUse: OkHttpClient) {
        runCatching { clientToUse.connectionPool.evictAll() }
    }

    protected fun isTransientGatewayHttpCode(code: Int): Boolean {
        return code == 408 || code in 500..599
    }

    protected fun isTransientNetworkOrGatewayError(err: TelegramApiResult.Error): Boolean {
        if (!err.isRetryable) return false
        val isIoReset = err.httpCode == 0 && err.errorCode == -1
        val isGatewayOrServer = isTransientGatewayHttpCode(err.httpCode) || isTransientGatewayHttpCode(err.errorCode)
        return isIoReset || isGatewayOrServer
    }

    protected suspend fun <T> executeJsonRequest(
        request: Request,
        clientToUse: OkHttpClient = httpClient,
        allowTransientGetRetry: Boolean = request.method.equals("GET", ignoreCase = true),
        mapper: (JSONObject) -> T
    ): TelegramApiResult<T> {
        val isRobolectric = android.os.Build.FINGERPRINT.equals("robolectric", ignoreCase = true)
        val maxAttempts = if (allowTransientGetRetry) 3 else 1
        var lastError: TelegramApiResult.Error? = null
        for (attempt in 1..maxAttempts) {
            currentCoroutineContext().ensureActive()
            val attemptRequest = if (attempt == 1) {
                request
            } else {
                request.newBuilder()
                    .header("Connection", "close")
                    .build()
            }
            val result = executeSingleJsonAttempt(attemptRequest, clientToUse, mapper)
            if (result is TelegramApiResult.Success) {
                return result
            }
            val err = result as TelegramApiResult.Error
            lastError = err
            if (!isTransientNetworkOrGatewayError(err) || attempt >= maxAttempts || !currentCoroutineContext().isActive) {
                return err
            }
            evictIdleConnectionsQuietly(clientToUse)
            delay(if (isRobolectric) 15L else 300L * attempt)
        }
        return lastError ?: TelegramApiResult.Error(
            httpCode = 0,
            errorCode = -1,
            description = "Gangguan jaringan saat menghubungi Telegram.",
            isRetryable = true
        )
    }

    private suspend fun <T> executeSingleJsonAttempt(
        request: Request,
        clientToUse: OkHttpClient,
        mapper: (JSONObject) -> T
    ): TelegramApiResult<T> {
        val call = clientToUse.newCall(request)
        val coroutineJob = runCatching { currentCoroutineContext()[Job] }.getOrNull()
        val completionHandle = coroutineJob?.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                runCatching { call.cancel() }
            }
        }
        return try {
            call.execute().use { response ->
                val rawBody = response.body?.string().orEmpty()
                val json = runCatching { JSONObject(rawBody) }.getOrNull()
                if (!response.isSuccessful || json == null || !json.optBoolean("ok", false)) {
                    if (isTransientGatewayHttpCode(response.code) || (json == null && response.code >= 500)) {
                        evictIdleConnectionsQuietly(clientToUse)
                    }
                    return parseTelegramError(response.code, json, rawBody)
                }
                val resultObj = json.optJSONObject("result") ?: JSONObject()
                TelegramApiResult.Success(mapper(resultObj))
            }
        } catch (ce: CancellationException) {
            runCatching { call.cancel() }
            throw ce
        } catch (e: IOException) {
            evictIdleConnectionsQuietly(clientToUse)
            TelegramApiResult.Error(
                httpCode = 0,
                errorCode = -1,
                description = "Gangguan jaringan saat menghubungi Telegram: ${SecureTokenStore.redactSecrets(e.message)}",
                isRetryable = true
            )
        } catch (e: Exception) {
            TelegramApiResult.Error(
                httpCode = 0,
                errorCode = -2,
                description = "Kesalahan pemrosesan respons: ${SecureTokenStore.redactSecrets(e.message)}",
                isRetryable = false
            )
        } finally {
            completionHandle?.dispose()
        }
    }

    protected fun parseTelegramError(
        httpCode: Int,
        json: JSONObject?,
        rawBody: String
    ): TelegramApiResult.Error {
        val errCode = json?.optInt("error_code", httpCode) ?: httpCode
        val jsonDesc = json?.optString("description")?.takeIf { it.isNotBlank() }
        val looksLikeHtml = json == null && (
            rawBody.contains("<html", ignoreCase = true) ||
                rawBody.contains("<!doctype", ignoreCase = true) ||
                rawBody.contains("<head", ignoreCase = true) ||
                rawBody.contains("<title", ignoreCase = true) ||
                rawBody.contains("<body", ignoreCase = true)
            )
        val rawDesc = when {
            jsonDesc != null -> jsonDesc
            httpCode == 502 || errCode == 502 ->
                "Gateway Telegram bermasalah sementara (502 Bad Gateway)."
            httpCode == 503 || errCode == 503 ->
                "Layanan Telegram sedang sibuk sementara (503 Service Unavailable)."
            httpCode == 504 || errCode == 504 ->
                "Waktu respons gateway Telegram habis (504 Gateway Timeout)."
            httpCode == 500 || errCode == 500 ->
                "Kesalahan server internal Telegram sementara (HTTP 500)."
            httpCode == 408 || errCode == 408 ->
                "Waktu permintaan ke Telegram habis (408 Request Timeout)."
            looksLikeHtml -> {
                val plainText = rawBody
                    .replace(Regex("<[^>]+>"), " ")
                    .replace(Regex("\\s+"), " ")
                    .trim()
                    .take(120)
                if (plainText.isNotBlank()) "Respons gateway Telegram (HTTP $httpCode): $plainText"
                else "Respons gateway non-JSON dari Telegram (HTTP $httpCode)."
            }
            else -> rawBody.take(180).ifBlank { "HTTP Error $httpCode" }
        }
        val cleanDesc = SecureTokenStore.redactSecrets(rawDesc)
        val retryAfter = json?.optJSONObject("parameters")?.optInt("retry_after", 0)?.takeIf { it > 0 }
        val isRetryable = errCode == 429 ||
            errCode in 500..599 ||
            httpCode in 500..599 ||
            httpCode == 0 ||
            httpCode == 408
        return TelegramApiResult.Error(
            httpCode = httpCode,
            errorCode = errCode,
            description = cleanDesc,
            isRetryable = isRetryable,
            retryAfterSeconds = retryAfter
        )
    }
}

/**
 * Klien khusus Backup Bot untuk pengiriman dokumen (sendDocument) dengan progress streaming
 * dan pengunduhan bagian file (getFile + streaming file download).
 */
open class TelegramBackupClient : BaseTelegramBotClient() {

    @Volatile
    var activeBufferSizeBytes: Int = 1024 * 1024

    @Volatile
    var activeStreamPacingDelayMs: Long = 0L

    @Volatile
    var backgroundUploadYieldActive: Boolean = false

    private val activeFileDownloads = AtomicInteger(0)

    fun applySpeedMode(speedMode: com.example.data.prefs.UploadSpeedMode) {
        activeBufferSizeBytes = speedMode.ioBufferSizeBytes.coerceIn(64 * 1024, 2 * 1024 * 1024)
        activeStreamPacingDelayMs = speedMode.streamPacingDelayMs.coerceAtLeast(0L)
    }

    open suspend fun sendDocumentFile(
        token: String,
        chatId: Long,
        file: File,
        uploadFileName: String,
        mimeType: String,
        caption: String,
        onProgressBytes: (Long) -> Unit = {}
    ): TelegramApiResult<TelegramDocumentReceipt> = withContext(Dispatchers.IO) {
        if (!file.exists()) {
            return@withContext TelegramApiResult.Error(
                httpCode = 0,
                errorCode = 404,
                description = "File sementara tidak ditemukan untuk diunggah.",
                isRetryable = false
            )
        }

        val effectiveBufferSize = com.example.backup.IntegrityChecker.resolveAdaptiveBufferSize(activeBufferSizeBytes)
        val effectivePacingMs = activeStreamPacingDelayMs.coerceAtLeast(0L)
        val isRobolectric = android.os.Build.FINGERPRINT.equals("robolectric", ignoreCase = true)
        val mediaType = (mimeType.ifBlank { "application/octet-stream" }).toMediaTypeOrNull()

        val safeUploadFileName = uploadFileName
            .replace('\r', '_')
            .replace('\n', '_')
            .replace('"', '_')
            .ifBlank { "backup_file.bin" }

        var lastError: TelegramApiResult.Error? = null
        val maxInlineAttempts = 3
        for (attempt in 1..maxInlineAttempts) {
            currentCoroutineContext().ensureActive()
            if (!file.exists()) {
                return@withContext TelegramApiResult.Error(
                    httpCode = 0,
                    errorCode = 404,
                    description = "File sementara tidak ditemukan untuk diunggah.",
                    isRetryable = false
                )
            }

            val rawFileBody = file.asRequestBody(mediaType)
            val progressBody = object : RequestBody() {
                override fun contentType() = rawFileBody.contentType()
                override fun contentLength() = rawFileBody.contentLength()
                override fun writeTo(sink: BufferedSink) {
                    val totalLength = contentLength()
                    onProgressBytes(0L)
                    file.inputStream().use { input ->
                        val buffer = ByteArray(effectiveBufferSize)
                        var uploaded = 0L
                        var lastReported = 0L
                        var read: Int
                        while (input.read(buffer).also { read = it } != -1) {
                            if (backgroundUploadYieldActive && !isRobolectric) {
                                // Jeda ringan per 256 KiB agar streaming pratinjau tetap lancar tanpa membuat
                                // socket upload HTTP POST idle terlalu lama (yang dapat memicu 502/504 gateway timeout).
                                var sliceOffset = 0
                                val yieldSliceBytes = 256 * 1024
                                while (sliceOffset < read) {
                                    val count = minOf(yieldSliceBytes, read - sliceOffset)
                                    sink.write(buffer, sliceOffset, count)
                                    sliceOffset += count
                                    uploaded += count
                                    if (uploaded - lastReported >= 128 * 1024L || uploaded >= totalLength) {
                                        lastReported = uploaded
                                        onProgressBytes(uploaded.coerceAtMost(totalLength))
                                    }
                                    if (uploaded < totalLength && backgroundUploadYieldActive) {
                                        runCatching { sink.flush() }
                                        runCatching { Thread.sleep(12L) }
                                    }
                                }
                            } else {
                                sink.write(buffer, 0, read)
                                uploaded += read
                                if (uploaded - lastReported >= 128 * 1024L || uploaded >= totalLength) {
                                    lastReported = uploaded
                                    onProgressBytes(uploaded.coerceAtMost(totalLength))
                                }
                                if (effectivePacingMs > 0L && !isRobolectric && uploaded < totalLength) {
                                    runCatching { Thread.sleep(effectivePacingMs) }
                                }
                            }
                        }
                        runCatching { sink.flush() }
                    }
                }
            }

            val multipartBody = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("chat_id", chatId.toString())
                .addFormDataPart("disable_content_type_detection", "true")
                .addFormDataPart("caption", caption.take(1000))
                .addFormDataPart("document", safeUploadFileName, progressBody)
                .build()

            val requestBuilder = Request.Builder()
                .url(buildBotUrl(token, "sendDocument"))
                .post(multipartBody)
            if (attempt > 1) {
                // Paksa koneksi TCP/TLS baru setelah error jaringan atau 502/503/504 Bad Gateway
                requestBuilder.header("Connection", "close")
            }
            val request = requestBuilder.build()

            val result = executeJsonRequest(request, allowTransientGetRetry = false) { resultObj ->
                val msgId = resultObj.optLong("message_id", 0L)
                val photoArr = resultObj.optJSONArray("photo")
                val largestPhoto = photoArr?.let { if (it.length() > 0) it.optJSONObject(it.length() - 1) else null }
                val docObj = resultObj.optJSONObject("document")
                    ?: resultObj.optJSONObject("audio")
                    ?: resultObj.optJSONObject("video")
                    ?: resultObj.optJSONObject("animation")
                    ?: largestPhoto
                    ?: throw IllegalStateException("Respons Telegram tidak memuat objek document.")

                TelegramDocumentReceipt(
                    messageId = msgId,
                    fileId = docObj.getString("file_id"),
                    fileUniqueId = docObj.optString("file_unique_id", ""),
                    fileName = docObj.optString("file_name", safeUploadFileName),
                    fileSize = docObj.optLong("file_size", file.length()),
                    mimeType = docObj.optString("mime_type", mimeType)
                )
            }

            if (result is TelegramApiResult.Success) {
                return@withContext result
            }
            val err = result as TelegramApiResult.Error
            lastError = err
            if (attempt < maxInlineAttempts &&
                isTransientNetworkOrGatewayError(err) &&
                currentCoroutineContext().isActive &&
                file.exists()
            ) {
                evictIdleConnectionsQuietly(httpClient)
                onProgressBytes(0L)
                val backoffMs = if (isRobolectric) 15L else if (attempt == 1) 450L else 1_200L
                delay(backoffMs)
                continue
            }
            return@withContext err
        }

        lastError ?: TelegramApiResult.Error(
            httpCode = 0,
            errorCode = -1,
            description = "Gagal mengunggah dokumen ke Telegram.",
            isRetryable = true
        )
    }

    private data class RemoteTelegramFileInfo(
        val filePath: String,
        val fileSize: Long
    )

    internal fun computeDownloadSegmentCount(fileSizeBytes: Long, activeDownloadsCount: Int): Int {
        if (fileSizeBytes < 1_024L * 1024L) return 1
        return when {
            activeDownloadsCount <= 1 -> (fileSizeBytes / (512L * 1024L)).toInt().coerceIn(2, 4)
            activeDownloadsCount == 2 -> (fileSizeBytes / (768L * 1024L)).toInt().coerceIn(2, 3)
            else -> 2
        }
    }

    private fun parseContentRangeStartAndTotal(contentRange: String?): Pair<Long, Long>? {
        if (contentRange.isNullOrBlank()) return null
        val trimmed = contentRange.trim()
        if (!trimmed.startsWith("bytes ", ignoreCase = true)) return null
        val spec = trimmed.substring(6).trim()
        val slashIdx = spec.indexOf('/')
        if (slashIdx <= 0) return null
        val rangePart = spec.substring(0, slashIdx)
        val totalPart = spec.substring(slashIdx + 1)
        val dashIdx = rangePart.indexOf('-')
        if (dashIdx <= 0) return null
        val start = rangePart.substring(0, dashIdx).toLongOrNull() ?: return null
        val total = totalPart.toLongOrNull() ?: return null
        return start to total
    }

    open suspend fun downloadFileById(
        token: String,
        fileId: String,
        destinationFile: File,
        onProgressBytes: (Long) -> Unit = {}
    ): TelegramApiResult<File> = withContext(Dispatchers.IO) {
        val concurrentCount = activeFileDownloads.incrementAndGet()
        try {
            // 1. Panggil getFile via downloadHttpClient agar pratinjau/restore tidak mengantre di belakang upload aktif
            val getFileUrl = "${buildBotUrl(token, "getFile")}?file_id=$fileId"
            val getFileReq = Request.Builder().url(getFileUrl).get().build()
            val fileInfoResult = executeJsonRequest(getFileReq, clientToUse = downloadHttpClient) { resultObj ->
                RemoteTelegramFileInfo(
                    filePath = resultObj.getString("file_path"),
                    fileSize = resultObj.optLong("file_size", -1L)
                )
            }

            val fileInfo = when (fileInfoResult) {
                is TelegramApiResult.Success -> fileInfoResult.data
                is TelegramApiResult.Error -> return@withContext fileInfoResult
            }

            val fileUrl = buildFileDownloadUrl(token, fileInfo.filePath)
            val expectedTotalSize = fileInfo.fileSize
            val segmentCount = computeDownloadSegmentCount(expectedTotalSize, concurrentCount)

            // 2. Jika ukuran >= 1 MiB, gunakan unduhan multi-koneksi HTTP Range paralel
            //    (Segmen 0 langsung menulis berurutan ke destinationFile agar streaming ExoPlayer instan,
            //    sementara segmen 1..N-1 mengisi penuh bandwidth di koneksi TCP terpisah lalu digabung berurutan).
            if (segmentCount > 1 && expectedTotalSize > 0L) {
                val segmentedRes = downloadFileSegmented(
                    fileUrl = fileUrl,
                    expectedTotalSize = expectedTotalSize,
                    segmentCount = segmentCount,
                    destinationFile = destinationFile,
                    onProgressBytes = onProgressBytes
                )
                if (segmentedRes is TelegramApiResult.Success) {
                    return@withContext segmentedRes
                }
                if (segmentedRes is TelegramApiResult.Error && !segmentedRes.isRetryable) {
                    return@withContext segmentedRes
                }
                // Bila CDN/proxy tidak mendukung Range atau gagal sementara pada salah satu segmen,
                // bersihkan dan lanjutkan ke jalur single-stream yang andal.
                runCatching { destinationFile.delete() }
                onProgressBytes(0L)
            }

            downloadFileSingleStream(
                fileUrl = fileUrl,
                destinationFile = destinationFile,
                onProgressBytes = onProgressBytes
            )
        } finally {
            activeFileDownloads.decrementAndGet()
        }
    }

    /**
     * Unduhan streaming progresif random-access untuk pemutaran pratinjau vidio & musik:
     * - Menulis chunk secara paralel langsung ke offset target via RandomAccessFile.
     * - Langsung mem-prefetch chunk paling akhir (tail) secara paralel dengan chunk 0 agar atom `moov` MP4
     *   yang berada di ujung file langsung terbaca oleh ExoPlayer tanpa menunggu download 100%.
     * - Menerima sinyal offset seek (on-demand) untuk memprioritaskan chunk yang sedang diminta ExoPlayer.
     */
    open suspend fun downloadFileByIdStreaming(
        token: String,
        fileId: String,
        destinationFile: File,
        seekLocalOffsetChannel: kotlinx.coroutines.channels.ReceiveChannel<Long>? = null,
        prefetchTailForHeader: Boolean = true,
        onRangeFlushed: (localStart: Long, localEndExclusive: Long) -> Unit = { _, _ -> },
        onProgressBytes: (Long) -> Unit = {}
    ): TelegramApiResult<File> = withContext(Dispatchers.IO) {
        val clientClass = this@TelegramBackupClient.javaClass
        val overridesLegacyMethod = clientClass != TelegramBackupClient::class.java && runCatching {
            val overridesLegacy = clientClass.methods.any {
                it.name == "downloadFileById" && it.declaringClass != TelegramBackupClient::class.java
            }
            val overridesStreaming = clientClass.methods.any {
                it.name == "downloadFileByIdStreaming" && it.declaringClass != TelegramBackupClient::class.java
            }
            overridesLegacy && !overridesStreaming
        }.getOrDefault(false)

        if (overridesLegacyMethod) {
            var lastBytes = 0L
            return@withContext downloadFileById(
                token = token,
                fileId = fileId,
                destinationFile = destinationFile,
                onProgressBytes = { bytes ->
                    if (bytes > lastBytes) {
                        onRangeFlushed(0L, bytes)
                        lastBytes = bytes
                    }
                    onProgressBytes(bytes)
                }
            )
        }

        val concurrentCount = activeFileDownloads.incrementAndGet()
        try {
            val getFileUrl = "${buildBotUrl(token, "getFile")}?file_id=$fileId"
            val getFileReq = Request.Builder().url(getFileUrl).get().build()
            val fileInfoResult = executeJsonRequest(getFileReq, clientToUse = downloadHttpClient) { resultObj ->
                RemoteTelegramFileInfo(
                    filePath = resultObj.getString("file_path"),
                    fileSize = resultObj.optLong("file_size", -1L)
                )
            }

            val fileInfo = when (fileInfoResult) {
                is TelegramApiResult.Success -> fileInfoResult.data
                is TelegramApiResult.Error -> return@withContext fileInfoResult
            }

            val fileUrl = buildFileDownloadUrl(token, fileInfo.filePath)
            val expectedTotalSize = fileInfo.fileSize
            val baseSegments = computeDownloadSegmentCount(expectedTotalSize, concurrentCount)
            val segmentCount = if (prefetchTailForHeader && expectedTotalSize >= 512L * 1024L) {
                maxOf(baseSegments, 2)
            } else {
                baseSegments
            }

            if (segmentCount > 1 && expectedTotalSize > 0L) {
                val randomRes = downloadFileSegmentedRandomAccess(
                    fileUrl = fileUrl,
                    expectedTotalSize = expectedTotalSize,
                    segmentCount = segmentCount,
                    destinationFile = destinationFile,
                    seekLocalOffsetChannel = seekLocalOffsetChannel,
                    prefetchTailForHeader = prefetchTailForHeader,
                    onRangeFlushed = onRangeFlushed,
                    onProgressBytes = onProgressBytes
                )
                if (randomRes is TelegramApiResult.Success) {
                    return@withContext randomRes
                }
                if (randomRes is TelegramApiResult.Error && !randomRes.isRetryable) {
                    return@withContext randomRes
                }
                runCatching { destinationFile.delete() }
                onProgressBytes(0L)
            }

            downloadFileSingleStream(
                fileUrl = fileUrl,
                destinationFile = destinationFile,
                onProgressBytes = { bytes ->
                    if (bytes > 0L) {
                        onRangeFlushed(0L, bytes)
                    }
                    onProgressBytes(bytes)
                }
            )
        } finally {
            activeFileDownloads.decrementAndGet()
        }
    }

    private suspend fun downloadFileSegmentedRandomAccess(
        fileUrl: String,
        expectedTotalSize: Long,
        segmentCount: Int,
        destinationFile: File,
        seekLocalOffsetChannel: kotlinx.coroutines.channels.ReceiveChannel<Long>?,
        prefetchTailForHeader: Boolean,
        onRangeFlushed: (localStart: Long, localEndExclusive: Long) -> Unit,
        onProgressBytes: (Long) -> Unit
    ): TelegramApiResult<File> = withContext(Dispatchers.IO) {
        val ranges = ArrayList<LongRange>()
        var cursor = 0L
        var chunkIdx = 0
        while (cursor < expectedTotalSize) {
            val chunkSize = if (chunkIdx < 4) 256L * 1024L else 512L * 1024L
            val end = minOf(expectedTotalSize - 1L, cursor + chunkSize - 1L)
            ranges.add(cursor..end)
            cursor = end + 1L
            chunkIdx++
        }
        if (ranges.size <= 1) {
            return@withContext downloadFileSingleStream(
                fileUrl = fileUrl,
                destinationFile = destinationFile,
                onProgressBytes = { bytes ->
                    if (bytes > 0L) {
                        onRangeFlushed(0L, bytes)
                    }
                    onProgressBytes(bytes)
                }
            )
        }

        destinationFile.parentFile?.mkdirs()

        class SegmentedAbortException(val apiError: TelegramApiResult.Error) : RuntimeException(apiError.description)

        val seg0Req = Request.Builder()
            .url(fileUrl)
            .header("Range", "bytes=${ranges[0].first}-${ranges[0].last}")
            .get()
            .build()
        val call0 = downloadHttpClient.newCall(seg0Req)
        val completionHandle0 = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                runCatching { call0.cancel() }
            }
        }

        try {
            call0.execute().use { response0 ->
                currentCoroutineContext().ensureActive()
                if (!response0.isSuccessful) {
                    return@withContext TelegramApiResult.Error(
                        httpCode = response0.code,
                        errorCode = response0.code,
                        description = "Gagal mengunduh bagian file dari Telegram (HTTP ${response0.code})",
                        isRetryable = response0.code == 429 || response0.code >= 500 || response0.code == 416
                    )
                }

                val body0 = response0.body ?: return@withContext TelegramApiResult.Error(
                    httpCode = response0.code,
                    errorCode = -1,
                    description = "Respons unduhan file kosong.",
                    isRetryable = true
                )

                if (response0.code == 200) {
                    streamBodyToNewFile(body0, destinationFile) { bytes ->
                        if (bytes > 0L) {
                            onRangeFlushed(0L, bytes)
                        }
                        onProgressBytes(bytes)
                    }
                    return@withContext TelegramApiResult.Success(destinationFile)
                }

                val parsedRange = parseContentRangeStartAndTotal(response0.header("Content-Range"))
                if (response0.code != 206 || parsedRange == null || parsedRange.first != 0L || parsedRange.second != expectedTotalSize) {
                    return@withContext TelegramApiResult.Error(
                        httpCode = response0.code,
                        errorCode = -1,
                        description = "Server tidak mengembalikan Content-Range yang konsisten.",
                        isRetryable = true
                    )
                }

                val queueLock = Any()
                val rafLock = Any()
                // 0 = pending, 1 = in-flight, 2 = completed
                val chunkStates = IntArray(ranges.size).apply { this[0] = 1 }
                val priorityQueue = ArrayDeque<Int>()
                if (prefetchTailForHeader && ranges.size >= 2) {
                    priorityQueue.addLast(ranges.lastIndex)
                }
                var sequentialCursor = 1
                val totalDownloadedAtomic = AtomicLong(0L)
                val workerFailure = AtomicReference<Throwable?>(null)

                fun findChunkIndexForOffset(localOffset: Long): Int? {
                    if (localOffset < 0L || localOffset >= expectedTotalSize) return null
                    var lo = 0
                    var hi = ranges.lastIndex
                    while (lo <= hi) {
                        val mid = (lo + hi) ushr 1
                        val r = ranges[mid]
                        when {
                            localOffset < r.first -> hi = mid - 1
                            localOffset > r.last -> lo = mid + 1
                            else -> return mid
                        }
                    }
                    return null
                }

                RandomAccessFile(destinationFile, "rw").use { raf ->
                    coroutineScope {
                        val seekCollectorJob = if (seekLocalOffsetChannel != null) {
                            launch(Dispatchers.IO) {
                                for (requestedLocalOffset in seekLocalOffsetChannel) {
                                    val targetIdx = findChunkIndexForOffset(requestedLocalOffset) ?: continue
                                    synchronized(queueLock) {
                                        if (targetIdx in 1 until ranges.size && chunkStates[targetIdx] == 0) {
                                            priorityQueue.addLast(targetIdx)
                                        }
                                        val nextIdx = targetIdx + 1
                                        if (nextIdx in 1 until ranges.size && chunkStates[nextIdx] == 0) {
                                            priorityQueue.addLast(nextIdx)
                                        }
                                    }
                                }
                            }
                        } else null

                        suspend fun runRandomWorker() {
                            while (workerFailure.get() == null) {
                                currentCoroutineContext().ensureActive()
                                val idx = synchronized(queueLock) {
                                    var chosen: Int? = null
                                    while (priorityQueue.isNotEmpty()) {
                                        val cand = priorityQueue.removeFirst()
                                        if (cand in 1 until ranges.size && chunkStates[cand] == 0) {
                                            chosen = cand
                                            break
                                        }
                                    }
                                    if (chosen == null) {
                                        while (sequentialCursor < ranges.size && chunkStates[sequentialCursor] != 0) {
                                            sequentialCursor++
                                        }
                                        if (sequentialCursor < ranges.size) {
                                            chosen = sequentialCursor++
                                        }
                                    }
                                    if (chosen != null) {
                                        chunkStates[chosen] = 1
                                    }
                                    chosen
                                } ?: break

                                val res = downloadByteRangeToBytes(
                                    fileUrl = fileUrl,
                                    range = ranges[idx]
                                )
                                when (res) {
                                    is TelegramApiResult.Error -> {
                                        workerFailure.compareAndSet(null, SegmentedAbortException(res))
                                        return
                                    }
                                    is TelegramApiResult.Success -> {
                                        val startOff = ranges[idx].first
                                        val bytes = res.data
                                        synchronized(rafLock) {
                                            raf.seek(startOff)
                                            raf.write(bytes)
                                        }
                                        synchronized(queueLock) {
                                            chunkStates[idx] = 2
                                        }
                                        onRangeFlushed(startOff, startOff + bytes.size)
                                        onProgressBytes(totalDownloadedAtomic.addAndGet(bytes.size.toLong()))
                                    }
                                }
                            }
                        }

                        // Segera jalankan pekerja paralel (worker 1 langsung mengunduh chunk tail `moov`!)
                        val trailingWorkers = (1 until segmentCount).map {
                            async(Dispatchers.IO) { runRandomWorker() }
                        }

                        var chunk0Written = 0L
                        var lastReported0 = 0L
                        val buffer = ByteArray(64 * 1024)
                        body0.byteStream().use { input0 ->
                            var read: Int
                            while (input0.read(buffer).also { read = it } != -1) {
                                currentCoroutineContext().ensureActive()
                                if (workerFailure.get() != null) break
                                val writeStart = chunk0Written
                                synchronized(rafLock) {
                                    raf.seek(writeStart)
                                    raf.write(buffer, 0, read)
                                }
                                chunk0Written += read
                                val step = if (lastReported0 == 0L) 32 * 1024L else 64 * 1024L
                                if (chunk0Written - lastReported0 >= step) {
                                    val delta = chunk0Written - lastReported0
                                    onRangeFlushed(lastReported0, chunk0Written)
                                    onProgressBytes(totalDownloadedAtomic.addAndGet(delta))
                                    lastReported0 = chunk0Written
                                }
                            }
                        }
                        if (chunk0Written > lastReported0) {
                            val delta = chunk0Written - lastReported0
                            onRangeFlushed(lastReported0, chunk0Written)
                            onProgressBytes(totalDownloadedAtomic.addAndGet(delta))
                        }

                        workerFailure.get()?.let { throw it }

                        val expectedSeg0Len = (ranges[0].last - ranges[0].first) + 1L
                        if (chunk0Written != expectedSeg0Len) {
                            throw IOException("Panjang segmen awal tidak sesuai ($chunk0Written vs $expectedSeg0Len).")
                        }
                        synchronized(queueLock) {
                            chunkStates[0] = 2
                        }

                        // Setelah chunk 0 selesai, bantu worker paralel menarik chunk tersisa secara berurutan
                        val headWorker = async(Dispatchers.IO) { runRandomWorker() }
                        headWorker.await()
                        trailingWorkers.awaitAll()
                        seekCollectorJob?.cancel()
                        workerFailure.get()?.let { throw it }

                        val missingChunkIdx = synchronized(queueLock) {
                            chunkStates.indexOfFirst { it != 2 }
                        }
                        if (missingChunkIdx >= 0) {
                            throw IOException("Micro-chunk #$missingChunkIdx belum selesai diunduh.")
                        }
                        val finalDiskLen = synchronized(rafLock) { raf.length() }
                        if (finalDiskLen != expectedTotalSize) {
                            throw IOException("Ukuran file stream akhir tidak cocok ($finalDiskLen vs $expectedTotalSize).")
                        }
                        return@coroutineScope TelegramApiResult.Success(destinationFile)
                    }
                }
            }
        } catch (ce: CancellationException) {
            runCatching { destinationFile.delete() }
            throw ce
        } catch (abort: SegmentedAbortException) {
            runCatching { destinationFile.delete() }
            return@withContext abort.apiError
        } catch (e: IOException) {
            if (!currentCoroutineContext().isActive) {
                runCatching { destinationFile.delete() }
                throw CancellationException("Unduhan dibatalkan oleh pengguna", e)
            }
            evictIdleConnectionsQuietly(downloadHttpClient)
            runCatching { destinationFile.delete() }
            return@withContext TelegramApiResult.Error(
                httpCode = 0,
                errorCode = -1,
                description = "Gangguan jaringan saat mengunduh segmen stream: ${SecureTokenStore.redactSecrets(e.message)}",
                isRetryable = true
            )
        } finally {
            completionHandle0?.dispose()
        }
    }

    private suspend fun downloadFileSegmented(
        fileUrl: String,
        expectedTotalSize: Long,
        segmentCount: Int,
        destinationFile: File,
        onProgressBytes: (Long) -> Unit
    ): TelegramApiResult<File> = withContext(Dispatchers.IO) {
        // Pecah menjadi micro-chunk terurut (256 KiB untuk 4 chunk awal agar start instan, lalu 512 KiB)
        // supaya seluruh koneksi Range paralel mengalir kontinyu ke destinationFile tanpa jeda/loncatan 25%->100%.
        val ranges = ArrayList<LongRange>()
        var cursor = 0L
        var chunkIdx = 0
        while (cursor < expectedTotalSize) {
            val chunkSize = if (chunkIdx < 4) 256L * 1024L else 512L * 1024L
            val end = minOf(expectedTotalSize - 1L, cursor + chunkSize - 1L)
            ranges.add(cursor..end)
            cursor = end + 1L
            chunkIdx++
        }
        if (ranges.size <= 1) {
            return@withContext downloadFileSingleStream(
                fileUrl = fileUrl,
                destinationFile = destinationFile,
                onProgressBytes = onProgressBytes
            )
        }

        destinationFile.parentFile?.mkdirs()

        class SegmentedAbortException(val apiError: TelegramApiResult.Error) : RuntimeException(apiError.description)

        val seg0Req = Request.Builder()
            .url(fileUrl)
            .header("Range", "bytes=${ranges[0].first}-${ranges[0].last}")
            .get()
            .build()
        val call0 = downloadHttpClient.newCall(seg0Req)
        val completionHandle0 = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                runCatching { call0.cancel() }
            }
        }

        try {
            call0.execute().use { response0 ->
                currentCoroutineContext().ensureActive()
                if (!response0.isSuccessful) {
                    return@withContext TelegramApiResult.Error(
                        httpCode = response0.code,
                        errorCode = response0.code,
                        description = "Gagal mengunduh bagian file dari Telegram (HTTP ${response0.code})",
                        isRetryable = response0.code == 429 || response0.code >= 500 || response0.code == 416
                    )
                }

                val body0 = response0.body ?: return@withContext TelegramApiResult.Error(
                    httpCode = response0.code,
                    errorCode = -1,
                    description = "Respons unduhan file kosong.",
                    isRetryable = true
                )

                // Server/proxy mengabaikan header Range dan mengembalikan full 200 OK -> baca langsung sampai selesai
                if (response0.code == 200) {
                    streamBodyToNewFile(body0, destinationFile, onProgressBytes)
                    return@withContext TelegramApiResult.Success(destinationFile)
                }

                val parsedRange = parseContentRangeStartAndTotal(response0.header("Content-Range"))
                if (response0.code != 206 || parsedRange == null || parsedRange.first != 0L || parsedRange.second != expectedTotalSize) {
                    return@withContext TelegramApiResult.Error(
                        httpCode = response0.code,
                        errorCode = -1,
                        description = "Server tidak mengembalikan Content-Range yang konsisten.",
                        isRetryable = true
                    )
                }

                val readyChunks = ConcurrentHashMap<Int, ByteArray>()
                val nextFetchIdx = AtomicInteger(1)
                val committedIdx = AtomicInteger(0)
                val maxLookaheadChunks = (segmentCount * 3).coerceAtLeast(6)
                val chunkArrivedSignal = Channel<Unit>(Channel.CONFLATED)
                val windowFreedSignal = Channel<Unit>(Channel.CONFLATED)
                val workerFailure = AtomicReference<Throwable?>(null)

                coroutineScope {
                    suspend fun runFetcherWorker() {
                        while (workerFailure.get() == null) {
                            currentCoroutineContext().ensureActive()
                            val idx = nextFetchIdx.getAndIncrement()
                            if (idx >= ranges.size) break
                            while (idx - committedIdx.get() >= maxLookaheadChunks) {
                                currentCoroutineContext().ensureActive()
                                if (workerFailure.get() != null) return
                                windowFreedSignal.tryReceive()
                                if (idx - committedIdx.get() >= maxLookaheadChunks) {
                                    delay(15L)
                                }
                            }
                            if (workerFailure.get() != null) break
                            val res = downloadByteRangeToBytes(
                                fileUrl = fileUrl,
                                range = ranges[idx]
                            )
                            when (res) {
                                is TelegramApiResult.Error -> {
                                    workerFailure.compareAndSet(null, SegmentedAbortException(res))
                                    chunkArrivedSignal.trySend(Unit)
                                    return
                                }
                                is TelegramApiResult.Success -> {
                                    readyChunks[idx] = res.data
                                    chunkArrivedSignal.trySend(Unit)
                                }
                            }
                        }
                    }

                    // Jalankan pekerja latar paralel segera untuk chunk 1..N-1 sementara chunk 0 langsung ditulis
                    val trailingWorkers = (1 until segmentCount).map {
                        async(Dispatchers.IO) { runFetcherWorker() }
                    }

                    var totalWritten = 0L
                    java.io.BufferedOutputStream(FileOutputStream(destinationFile), 512 * 1024).use { output ->
                        val buffer = ByteArray(128 * 1024)
                        var lastReported = 0L
                        body0.byteStream().use { input0 ->
                            var read: Int
                            while (input0.read(buffer).also { read = it } != -1) {
                                currentCoroutineContext().ensureActive()
                                output.write(buffer, 0, read)
                                totalWritten += read
                                val reportStep = if (lastReported == 0L) 32 * 1024L else 96 * 1024L
                                if (totalWritten - lastReported >= reportStep) {
                                    lastReported = totalWritten
                                    output.flush()
                                    onProgressBytes(totalWritten)
                                }
                            }
                        }
                        val expectedSeg0Len = (ranges[0].last - ranges[0].first) + 1L
                        if (totalWritten != expectedSeg0Len) {
                            throw IOException("Panjang segmen awal tidak sesuai ($totalWritten vs $expectedSeg0Len).")
                        }
                        output.flush()
                        onProgressBytes(totalWritten)
                        committedIdx.set(1)
                        windowFreedSignal.trySend(Unit)

                        // Setelah chunk 0 selesai, worker 0 ikut membantu menarik micro-chunk tersisa
                        val headWorker = async(Dispatchers.IO) { runFetcherWorker() }

                        var nextCommit = 1
                        while (nextCommit < ranges.size) {
                            currentCoroutineContext().ensureActive()
                            workerFailure.get()?.let { throw it }
                            val chunkBytes = readyChunks.remove(nextCommit)
                            if (chunkBytes != null) {
                                output.write(chunkBytes)
                                totalWritten += chunkBytes.size
                                output.flush()
                                onProgressBytes(totalWritten)
                                nextCommit++
                                committedIdx.set(nextCommit)
                                windowFreedSignal.trySend(Unit)
                            } else {
                                if (trailingWorkers.all { it.isCompleted } && headWorker.isCompleted && readyChunks[nextCommit] == null) {
                                    workerFailure.get()?.let { throw it }
                                    throw IOException("Micro-chunk #$nextCommit tidak tersedia.")
                                }
                                kotlinx.coroutines.withTimeoutOrNull(40L) {
                                    chunkArrivedSignal.receive()
                                }
                            }
                        }

                        headWorker.await()
                        trailingWorkers.awaitAll()
                        workerFailure.get()?.let { throw it }
                    }

                    if (totalWritten != expectedTotalSize) {
                        throw IOException("Total gabungan segmen tidak cocok ($totalWritten vs $expectedTotalSize).")
                    }
                    return@coroutineScope TelegramApiResult.Success(destinationFile)
                }
            }
        } catch (ce: CancellationException) {
            runCatching { destinationFile.delete() }
            throw ce
        } catch (abort: SegmentedAbortException) {
            runCatching { destinationFile.delete() }
            return@withContext abort.apiError
        } catch (e: IOException) {
            if (!currentCoroutineContext().isActive) {
                runCatching { destinationFile.delete() }
                throw CancellationException("Unduhan dibatalkan oleh pengguna", e)
            }
            evictIdleConnectionsQuietly(downloadHttpClient)
            runCatching { destinationFile.delete() }
            return@withContext TelegramApiResult.Error(
                httpCode = 0,
                errorCode = -1,
                description = "Gangguan jaringan saat mengunduh segmen file: ${SecureTokenStore.redactSecrets(e.message)}",
                isRetryable = true
            )
        } finally {
            completionHandle0?.dispose()
        }
    }

    private suspend fun downloadByteRangeToBytes(
        fileUrl: String,
        range: LongRange
    ): TelegramApiResult<ByteArray> {
        val expectedLen = ((range.last - range.first) + 1L).toInt()
        var lastError: TelegramApiResult.Error? = null
        for (attempt in 1..2) {
            currentCoroutineContext().ensureActive()
            val req = Request.Builder()
                .url(fileUrl)
                .header("Range", "bytes=${range.first}-${range.last}")
                .get()
                .build()
            val call = downloadHttpClient.newCall(req)
            val completionHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                if (cause is CancellationException) {
                    runCatching { call.cancel() }
                }
            }
            try {
                call.execute().use { response ->
                    currentCoroutineContext().ensureActive()
                    if (response.code != 206) {
                        val err = TelegramApiResult.Error(
                            httpCode = response.code,
                            errorCode = response.code,
                            description = "Segmen gagal (HTTP ${response.code})",
                            isRetryable = response.code == 429 || response.code >= 500
                        )
                        lastError = err
                        if (attempt == 1 && err.isRetryable && currentCoroutineContext().isActive) {
                            evictIdleConnectionsQuietly(downloadHttpClient)
                            delay(200L)
                            return@use
                        }
                        return err
                    }
                    val body = response.body ?: return TelegramApiResult.Error(
                        httpCode = response.code,
                        errorCode = -1,
                        description = "Respons segmen kosong.",
                        isRetryable = true
                    )
                    val baos = ByteArrayOutputStream(expectedLen)
                    val buf = ByteArray(64 * 1024)
                    body.byteStream().use { inp ->
                        var r: Int
                        while (inp.read(buf).also { r = it } != -1) {
                            currentCoroutineContext().ensureActive()
                            baos.write(buf, 0, r)
                        }
                    }
                    val bytes = baos.toByteArray()
                    if (bytes.size != expectedLen) {
                        throw IOException("Panjang byte segmen tidak cocok (${bytes.size} vs $expectedLen).")
                    }
                    return TelegramApiResult.Success(bytes)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: IOException) {
                if (!currentCoroutineContext().isActive) {
                    throw CancellationException("Unduhan segmen dibatalkan", e)
                }
                lastError = TelegramApiResult.Error(
                    httpCode = 0,
                    errorCode = -1,
                    description = "Gangguan jaringan segmen: ${SecureTokenStore.redactSecrets(e.message)}",
                    isRetryable = true
                )
                if (attempt == 1 && currentCoroutineContext().isActive) {
                    evictIdleConnectionsQuietly(downloadHttpClient)
                    delay(200L)
                    continue
                }
                return lastError!!
            } finally {
                completionHandle?.dispose()
            }
        }
        return lastError ?: TelegramApiResult.Error(
            httpCode = 0,
            errorCode = -1,
            description = "Gagal mengunduh segmen file.",
            isRetryable = true
        )
    }

    private suspend fun downloadByteRangeToFile(
        fileUrl: String,
        range: LongRange,
        segFile: File
    ): TelegramApiResult<File> {
        val expectedLen = (range.last - range.first) + 1L
        var lastError: TelegramApiResult.Error? = null
        for (attempt in 1..2) {
            currentCoroutineContext().ensureActive()
            val req = Request.Builder()
                .url(fileUrl)
                .header("Range", "bytes=${range.first}-${range.last}")
                .get()
                .build()
            val call = downloadHttpClient.newCall(req)
            val completionHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                if (cause is CancellationException) {
                    runCatching { call.cancel() }
                }
            }
            try {
                call.execute().use { response ->
                    currentCoroutineContext().ensureActive()
                    if (response.code != 206) {
                        val err = TelegramApiResult.Error(
                            httpCode = response.code,
                            errorCode = response.code,
                            description = "Segmen gagal (HTTP ${response.code})",
                            isRetryable = response.code == 429 || response.code >= 500
                        )
                        lastError = err
                        if (attempt == 1 && err.isRetryable && currentCoroutineContext().isActive) {
                            evictIdleConnectionsQuietly(downloadHttpClient)
                            delay(250L)
                            return@use
                        }
                        return err
                    }
                    val body = response.body ?: return TelegramApiResult.Error(
                        httpCode = response.code,
                        errorCode = -1,
                        description = "Respons segmen kosong.",
                        isRetryable = true
                    )
                    var written = 0L
                    java.io.BufferedOutputStream(FileOutputStream(segFile), 512 * 1024).use { out ->
                        val buf = ByteArray(256 * 1024)
                        body.byteStream().use { inp ->
                            var r: Int
                            while (inp.read(buf).also { r = it } != -1) {
                                currentCoroutineContext().ensureActive()
                                out.write(buf, 0, r)
                                written += r
                            }
                        }
                        out.flush()
                    }
                    if (written != expectedLen) {
                        throw IOException("Panjang byte segmen tidak cocok ($written vs $expectedLen).")
                    }
                    return TelegramApiResult.Success(segFile)
                }
            } catch (ce: CancellationException) {
                runCatching { segFile.delete() }
                throw ce
            } catch (e: IOException) {
                runCatching { segFile.delete() }
                if (!currentCoroutineContext().isActive) {
                    throw CancellationException("Unduhan segmen dibatalkan", e)
                }
                lastError = TelegramApiResult.Error(
                    httpCode = 0,
                    errorCode = -1,
                    description = "Gangguan jaringan segmen: ${SecureTokenStore.redactSecrets(e.message)}",
                    isRetryable = true
                )
                if (attempt == 1 && currentCoroutineContext().isActive) {
                    evictIdleConnectionsQuietly(downloadHttpClient)
                    delay(250L)
                    continue
                }
                return lastError!!
            } finally {
                completionHandle?.dispose()
            }
        }
        return lastError ?: TelegramApiResult.Error(
            httpCode = 0,
            errorCode = -1,
            description = "Gagal mengunduh segmen file.",
            isRetryable = true
        )
    }

    private suspend fun streamBodyToNewFile(
        body: okhttp3.ResponseBody,
        destinationFile: File,
        onProgressBytes: (Long) -> Unit
    ) {
        destinationFile.parentFile?.mkdirs()
        body.byteStream().use { input ->
            java.io.BufferedOutputStream(FileOutputStream(destinationFile), 1024 * 1024).use { output ->
                val buffer = ByteArray(256 * 1024)
                var downloaded = 0L
                var lastReported = 0L
                var read: Int
                while (input.read(buffer).also { read = it } != -1) {
                    currentCoroutineContext().ensureActive()
                    output.write(buffer, 0, read)
                    downloaded += read
                    val reportStep = if (lastReported == 0L) 64 * 1024L else 256 * 1024L
                    if (downloaded - lastReported >= reportStep) {
                        lastReported = downloaded
                        output.flush()
                        onProgressBytes(downloaded)
                    }
                }
                output.flush()
                onProgressBytes(downloaded)
            }
        }
    }

    private suspend fun downloadFileSingleStream(
        fileUrl: String,
        destinationFile: File,
        onProgressBytes: (Long) -> Unit
    ): TelegramApiResult<File> {
        var lastDownloadError: TelegramApiResult.Error? = null
        for (attempt in 1..2) {
            currentCoroutineContext().ensureActive()
            val downloadReq = Request.Builder()
                .url(fileUrl)
                .get()
                .build()

            val call = downloadHttpClient.newCall(downloadReq)
            val completionHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                if (cause is CancellationException) {
                    runCatching { call.cancel() }
                }
            }
            try {
                call.execute().use { response ->
                    currentCoroutineContext().ensureActive()
                    if (!response.isSuccessful) {
                        val err = TelegramApiResult.Error(
                            httpCode = response.code,
                            errorCode = response.code,
                            description = "Gagal mengunduh bagian file dari Telegram (HTTP ${response.code})",
                            isRetryable = response.code == 429 || response.code >= 500
                        )
                        if (attempt == 1 && err.isRetryable && currentCoroutineContext().isActive) {
                            lastDownloadError = err
                            evictIdleConnectionsQuietly(downloadHttpClient)
                            delay(300L)
                            return@use
                        }
                        return err
                    }
                    val body = response.body
                    if (body == null) {
                        val err = TelegramApiResult.Error(
                            httpCode = response.code,
                            errorCode = -1,
                            description = "Respons unduhan file kosong.",
                            isRetryable = true
                        )
                        if (attempt == 1 && currentCoroutineContext().isActive) {
                            lastDownloadError = err
                            evictIdleConnectionsQuietly(downloadHttpClient)
                            delay(300L)
                            return@use
                        }
                        return err
                    }

                    streamBodyToNewFile(body, destinationFile, onProgressBytes)
                    return TelegramApiResult.Success(destinationFile)
                }
            } catch (ce: CancellationException) {
                runCatching { destinationFile.delete() }
                throw ce
            } catch (e: IOException) {
                if (!currentCoroutineContext().isActive) {
                    runCatching { destinationFile.delete() }
                    throw CancellationException("Unduhan dibatalkan oleh pengguna", e)
                }
                evictIdleConnectionsQuietly(downloadHttpClient)
                val err = TelegramApiResult.Error(
                    httpCode = 0,
                    errorCode = -1,
                    description = "Gangguan jaringan saat mengunduh bagian file: ${SecureTokenStore.redactSecrets(e.message)}",
                    isRetryable = true
                )
                lastDownloadError = err
                if (attempt == 1 && currentCoroutineContext().isActive) {
                    runCatching { destinationFile.delete() }
                    onProgressBytes(0L)
                    delay(300L)
                    continue
                }
                return err
            } finally {
                completionHandle?.dispose()
            }
        }
        return lastDownloadError ?: TelegramApiResult.Error(
            httpCode = 0,
            errorCode = -1,
            description = "Gagal mengunduh bagian file dari Telegram.",
            isRetryable = true
        )
    }
}

/**
 * Klien khusus Logging Bot untuk mengirim log aktivitas terstruktur ke grup/chat tujuan log.
 */
open class TelegramLoggingClient : BaseTelegramBotClient() {

    override val httpClient: OkHttpClient = SharedTelegramHttp.loggingClient

    open suspend fun sendBatchLogMessage(
        token: String,
        chatId: Long,
        formattedLogText: String
    ): TelegramApiResult<Long> {
        val safeText = SecureTokenStore.redactSecrets(formattedLogText).take(3900)
        return sendMessage(token, chatId, safeText)
    }
}
