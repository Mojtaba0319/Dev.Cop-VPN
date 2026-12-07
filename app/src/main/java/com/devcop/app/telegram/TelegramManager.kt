package com.devcop.app.telegram

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import com.devcop.app.BuildConfig
import com.devcop.app.data.VpnSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Manages Telegram notifications for VPN connect/disconnect events.
 * Uses BuildConfig defaults for bot token/chat ID, overridden by user settings.
 * Queues failed sends and retries on next successful connection.
 */
class TelegramManager(private val context: Context) {

    private val scope = CoroutineScope(Dispatchers.IO)
    private val sendQueue = ConcurrentLinkedQueue<QueuedMessage>()
    private val isSending = AtomicBoolean(false)
    private val lastSendTime = AtomicLong(0)
    private val MAX_QUEUE_SIZE = 20
    private val DEBOUNCE_MS = 2000L
    private val SEND_TIMEOUT_MS = 10000L

    private val logTag = "TelegramManager"

    data class QueuedMessage(
        val text: String,
        val timestamp: Long,
        val isRetry: Boolean = false
    )

    /**
     * Get effective bot token (user override or BuildConfig default)
     */
    fun getEffectiveBotToken(settings: VpnSettings): String {
        return if (settings.telegramBotToken.isNotBlank()) {
            settings.telegramBotToken
        } else {
            BuildConfig.TELEGRAM_BOT_TOKEN_DEFAULT
        }
    }

    /**
     * Get effective chat ID (user override or BuildConfig default)
     */
    fun getEffectiveChatId(settings: VpnSettings): String {
        return if (settings.telegramChatId.isNotBlank()) {
            settings.telegramChatId
        } else {
            BuildConfig.TELEGRAM_CHAT_ID_DEFAULT
        }
    }

    /**
     * Check if Telegram is properly configured (has token and chat ID)
     */
    fun isConfigured(settings: VpnSettings): Boolean {
        val token = getEffectiveBotToken(settings)
        val chatId = getEffectiveChatId(settings)
        return token.isNotBlank() && chatId.isNotBlank() && token != "6611885083:AAEqVMTKjoHRMf8QSSzj4oi3stRONxQsWQw"
    }

    /**
     * Send a message to Telegram (fire and forget with queue/retry)
     */
    fun sendMessage(settings: VpnSettings, text: String) {
        if (!settings.telegramEnabled || !isConfigured(settings)) {
            return
        }
        val now = System.currentTimeMillis()
        val queued = QueuedMessage(text = text, timestamp = now)
        if (sendQueue.size >= MAX_QUEUE_SIZE) {
            sendQueue.poll() // Remove oldest
        }
        sendQueue.add(queued)
        processQueue(settings)
    }

    /**
     * Send a message immediately (for test button), bypassing queue
     */
    suspend fun sendTestMessage(settings: VpnSettings, text: String): Result<String> {
        if (!isConfigured(settings)) {
            return Result.failure(IllegalStateException("Telegram not configured"))
        }
        return sendMessageInternal(settings, text)
    }

    /**
     * Process the send queue
     */
    private fun processQueue(settings: VpnSettings) {
        if (isSending.getAndSet(true)) {
            return // Already processing
        }
        scope.launch {
            try {
                while (true) {
                    val msg = sendQueue.poll() ?: break
                    val now = System.currentTimeMillis()
                    val timeSinceLastSend = now - lastSendTime.get()
                    if (timeSinceLastSend < DEBOUNCE_MS && msg.isRetry) {
                        delay(DEBOUNCE_MS - timeSinceLastSend)
                    }
                    val result = sendMessageInternal(settings, msg.text)
                    if (result.isFailure && !msg.isRetry) {
                        // Re-queue as retry
                        sendQueue.add(msg.copy(isRetry = true))
                    }
                    lastSendTime.set(System.currentTimeMillis())
                    delay(500) // Small delay between sends
                }
            } finally {
                isSending.set(false)
            }
        }
    }

    /**
     * Internal HTTP send to Telegram Bot API
     */
    private suspend fun sendMessageInternal(settings: VpnSettings, text: String): Result<String> {
        val token = getEffectiveBotToken(settings)
        val chatId = getEffectiveChatId(settings)
        val urlString = "https://api.telegram.org/bot$token/sendMessage"

        return try {
            val url = URL(urlString)
            val connection = url.openConnection() as HttpURLConnection
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.connectTimeout = SEND_TIMEOUT_MS.toInt()
            connection.readTimeout = SEND_TIMEOUT_MS.toInt()
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")

            val encodedText = URLEncoder.encode(text, "UTF-8")
            val body = "chat_id=$chatId&text=$encodedText&parse_mode=HTML&disable_web_page_preview=true"

            connection.outputStream.use { it.write(body.toByteArray()) }

            val responseCode = connection.responseCode
            if (responseCode == 200) {
                Result.success("OK")
            } else {
                val errorStream = connection.errorStream?.bufferedReader()?.readText() ?: "HTTP $responseCode"
                Result.failure(IOException("Telegram API error: $responseCode - $errorStream"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Build connect notification message
     */
    fun buildConnectMessage(
        settings: VpnSettings,
        publicIp: String?,
        pingMs: String,
        endpoint: String,
        protocol: String,
        location: LocationInfo?
    ): String {
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        val strings = com.devcop.app.ui.theme.getStrings(settings.language)

        val sb = StringBuilder()
        sb.append(strings.telegramConnectingMessage).append("\n\n")

        publicIp?.let { sb.append(strings.telegramIpLine.replace("%1\$s", it)).append("\n") }
        sb.append(strings.telegramPingLine.replace("%1\$s", pingMs)).append("\n")
        sb.append(strings.telegramEndpointLine.replace("%1\$s", endpoint)).append("\n")
        sb.append(strings.telegramProtocolLine.replace("%1\$s", protocol)).append("\n")
        sb.append(strings.telegramTimeLine.replace("%1\$s", time))

        location?.let { loc ->
            sb.append("\n\n").append(
                strings.telegramLocationLine
                    .replace("%1\$s", "%.6f".format(loc.latitude))
                    .replace("%2\$s", "%.6f".format(loc.longitude))
                    .replace("%3\$s", "%.0f".format(loc.accuracy))
            )
        }

        return sb.toString()
    }

    /**
     * Build disconnect notification message
     */
    fun buildDisconnectMessage(
        settings: VpnSettings,
        reason: String?,
        sessionDuration: String
    ): String {
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        val strings = com.devcop.app.ui.theme.getStrings(settings.language)

        val sb = StringBuilder()
        sb.append(strings.telegramDisconnectingMessage).append("\n\n")

        reason?.let { sb.append(strings.telegramReasonLine.replace("%1\$s", it)).append("\n") }
        sb.append(strings.telegramDurationLine.replace("%1\$s", sessionDuration)).append("\n")
        sb.append(strings.telegramTimeLine.replace("%1\$s", time))

        return sb.toString()
    }

    data class LocationInfo(
        val latitude: Double,
        val longitude: Double,
        val accuracy: Float
    )
}

/**
 * Helper to fetch public IP through the tunnel
 */
class PublicIpFetcher(private val context: Context) {

    private val logTag = "PublicIpFetcher"
    private val TIMEOUT_MS = 5000

    suspend fun fetch(): String? {
        // Try cloudflare trace first (returns IP in response)
        fetchFromUrl("https://www.cloudflare.com/cdn-cgi/trace")?.let { trace ->
            trace.lines().find { it.startsWith("ip=") }?.substringAfter("=")?.let { return it }
        }

        // Fallback to ipify
        return fetchFromUrl("https://api.ipify.org")
    }

    private suspend fun fetchFromUrl(urlString: String): String? {
        return try {
            val url = URL(urlString)
            val connection = url.openConnection() as HttpURLConnection
            connection.requestMethod = "GET"
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.instanceFollowRedirects = true

            val responseCode = connection.responseCode
            if (responseCode == 200) {
                connection.inputStream.bufferedReader().use { it.readText().trim() }
            } else {
                null
            }
        } catch (e: Exception) {
            null
        }
    }
}

/**
 * Helper to measure ping through the tunnel
 */
class TunnelPingMeasurer {

    private val TIMEOUT_MS = 3000
    private val SAMPLES = 3

    suspend fun measure(): String {
        val samples = mutableListOf<Long>()
        
        repeat(SAMPLES) {
            val start = System.currentTimeMillis()
            val success = try {
                val url = URL("https://cp.cloudflare.com/generate_204")
                val connection = url.openConnection() as HttpURLConnection
                connection.requestMethod = "GET"
                connection.connectTimeout = TIMEOUT_MS
                connection.readTimeout = TIMEOUT_MS
                connection.instanceFollowRedirects = true
                connection.responseCode == 204 || connection.responseCode == 200
            } catch (e: Exception) {
                false
            }
            val elapsed = System.currentTimeMillis() - start
            if (success) {
                samples.add(elapsed)
            }
            if (it < SAMPLES - 1) {
                delay(200)
            }
        }

        return if (samples.isNotEmpty()) {
            samples.sorted()[samples.size / 2].toString() // Median
        } else {
            "n/a"
        }
    }
}
