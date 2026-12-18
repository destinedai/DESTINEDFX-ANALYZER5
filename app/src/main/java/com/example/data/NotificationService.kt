package com.example.data

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Telegram embeds the bot token in the request URL, so exception messages (including OkHttp URL
 * parse and protocol errors) can contain it. Anything shown in the UI or logs goes through here.
 */
internal fun redactSecrets(text: String?, vararg secrets: String): String {
    var out = text.orEmpty()
    for (secret in secrets) {
        val s = secret.trim()
        if (s.length >= 4) out = out.replace(s, "[redacted]")
    }
    // Defensive: also mask anything shaped like a Telegram token (digits:35-char secret) in any URL path.
    return out.replace(Regex("""bot\d{5,}:[A-Za-z0-9_-]{20,}"""), "bot[redacted]")
        .replace(Regex("""\d{5,}:[A-Za-z0-9_-]{30,}"""), "[redacted]")
}

/** Telegram can return HTTP 2xx with a JSON-level ok=false response; never treat that as delivery. */
internal data class TelegramApiResult(val ok: Boolean, val description: String? = null)

/** Result shown in Settings; server descriptions are scrubbed for token-like values. */
data class TelegramSendResult(val ok: Boolean, val detail: String)

internal fun parseTelegramApiResult(httpSuccessful: Boolean, body: String): TelegramApiResult {
    val json = runCatching { JSONObject(body) }.getOrNull()
        ?: return TelegramApiResult(false, if (httpSuccessful) "Telegram returned invalid JSON" else null)
    val description = json.optString("description").trim().ifBlank { null }
    return TelegramApiResult(httpSuccessful && json.optBoolean("ok", false), description)
}

class NotificationService(private val okHttpClient: OkHttpClient) {

    suspend fun verifyAndConnectTelegram(botToken: String, chatId: String, verificationMessage: String): Pair<Boolean, String> {
        return withContext(Dispatchers.IO) {
            val cleanToken = botToken.trim().removePrefix("bot").trim()
            val cleanChatId = chatId.trim()

            var effectiveChatId = cleanChatId
            if (cleanToken.isBlank()) {
                return@withContext false to "Telegram token is required."
            }
            if (effectiveChatId.isBlank()) {
                val (detected, reason) = autoDetectChatId(cleanToken)
                if (detected != null) {
                    effectiveChatId = detected
                } else {
                    return@withContext false to reason
                }
            }

            // Step 1: Verify Bot Token validity with Telegram getMe API
            var botUsername = "account"
            try {
                val getMeUrl = "https://api.telegram.org/bot$cleanToken/getMe"
                val getMeRequest = Request.Builder().url(getMeUrl).get().build()
                okHttpClient.newCall(getMeRequest).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    val api = parseTelegramApiResult(response.isSuccessful, body)
                    if (!api.ok) {
                        return@withContext false to "Invalid Telegram token. Verify the token copied from @BotFather."
                    }
                    val json = JSONObject(body)
                    if (!json.optBoolean("ok", false)) {
                        val desc = json.optString("description", "Invalid Telegram token")
                        return@withContext false to "Telegram error: $desc. Check your token from @BotFather."
                    }
                    val result = json.optJSONObject("result")
                    botUsername = result?.optString("username") ?: result?.optString("first_name") ?: "account"
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withContext false to "Network error validating Telegram bot: ${redactSecrets(e.message, cleanToken).ifBlank { e.javaClass.simpleName }}"
            }

            // Step 2: Deliver verification message to the specified Chat ID
            try {
                val sendUrl = "https://api.telegram.org/bot$cleanToken/sendMessage"
                val json = JSONObject().apply {
                    put("chat_id", effectiveChatId)
                    put("text", verificationMessage)
                }

                val requestBody = json.toString().toRequestBody("application/json".toMediaTypeOrNull())
                val request = Request.Builder()
                    .url(sendUrl)
                    .post(requestBody)
                    .build()

                okHttpClient.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    val api = parseTelegramApiResult(response.isSuccessful, body)
                    if (api.ok) {
                        Log.d("DestinedFX_Notification", "Telegram message sent successfully to @$botUsername.")
                        return@withContext true to "Connected to @$botUsername! Verification alert delivered to Chat ID $effectiveChatId."
                    } else {
                        val errorJson = runCatching { JSONObject(body) }.getOrNull()
                        val desc = api.description ?: errorJson?.optString("description", "").orEmpty()
                        Log.e("DestinedFX_Notification", "Telegram send rejected (HTTP ${response.code})")
                        val helpfulMsg = when {
                            desc.contains("chat not found", ignoreCase = true) || desc.contains("Forbidden", ignoreCase = true) ->
                                "Telegram @$botUsername is valid, but cannot reach Chat ID $effectiveChatId. Open Telegram, search for @$botUsername, tap START, then tap Connect again."
                            desc.contains("Unauthorized", ignoreCase = true) ->
                                "Unauthorized token. Re-check the token generated by @BotFather."
                            else -> "Telegram API error: ${desc.ifBlank { "HTTP " + response.code }}"
                        }
                        return@withContext false to helpfulMsg
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("DestinedFX_Notification", "Telegram API error: ${e.javaClass.simpleName}")
                return@withContext false to "Telegram dispatch failed: ${redactSecrets(e.message, cleanToken).ifBlank { e.javaClass.simpleName }}"
            }
        }
    }

    suspend fun autoDetectChatId(botToken: String): Pair<String?, String> {
        return withContext(Dispatchers.IO) {
            val cleanToken = botToken.trim().removePrefix("bot").trim()
            if (cleanToken.isBlank()) {
                return@withContext null to "Enter your Telegram token first."
            }
            try {
                val url = "https://api.telegram.org/bot$cleanToken/getUpdates?limit=10"
                val request = Request.Builder().url(url).get().build()
                okHttpClient.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    val api = parseTelegramApiResult(response.isSuccessful, body)
                    if (!api.ok) {
                        val exactError = api.description ?: "HTTP ${response.code}"
                        return@withContext null to "Telegram API error (HTTP ${response.code}): ${redactSecrets(exactError, cleanToken)}"
                    }
                    val json = JSONObject(body)
                    val resultArray = json.optJSONArray("result")
                    if (resultArray == null || resultArray.length() == 0) {
                        return@withContext null to "No messages found yet. Please open Telegram, search for your bot, send /start, and tap 'Auto-Detect Chat ID' again."
                    }
                    for (i in resultArray.length() - 1 downTo 0) {
                        val item = resultArray.getJSONObject(i)
                        val msg = item.optJSONObject("message")
                            ?: item.optJSONObject("edited_message")
                            ?: item.optJSONObject("channel_post")
                        val chat = msg?.optJSONObject("chat")
                        if (chat != null) {
                            val detectedId = chat.optLong("id", 0L)
                            if (detectedId != 0L) {
                                val title = chat.optString("first_name", chat.optString("title", "User"))
                                return@withContext detectedId.toString() to "Detected Chat ID $detectedId ($title). Connection verified!"
                            }
                        }
                    }
                    null to "No chat ID found in recent updates. Please send /start to your bot in Telegram."
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                null to "Error querying Telegram updates: ${redactSecrets(e.message, cleanToken).ifBlank { e.javaClass.simpleName }}"
            }
        }
    }

    suspend fun sendTelegramMessageDetailed(botToken: String, chatId: String, message: String): TelegramSendResult =
        withContext(Dispatchers.IO) {
            val cleanToken = botToken.trim().removePrefix("bot").trim()
            val cleanChatId = chatId.trim()
            if (cleanToken.isBlank() || cleanChatId.isBlank()) {
                return@withContext TelegramSendResult(false, "Telegram token and Chat ID are required.")
            }
            try {
                val payload = JSONObject().apply {
                    put("chat_id", cleanChatId)
                    put("text", message)
                }
                val body = payload.toString().toRequestBody("application/json".toMediaTypeOrNull())
                val request = Request.Builder()
                    .url("https://api.telegram.org/bot$cleanToken/sendMessage")
                    .header("Accept", "application/json")
                    .post(body)
                    .build()
                okHttpClient.newCall(request).execute().use { response ->
                    val responseBody = response.body?.string().orEmpty()
                    val api = parseTelegramApiResult(response.isSuccessful, responseBody)
                    if (api.ok) {
                        TelegramSendResult(true, "Telegram message delivered.")
                    } else {
                        val exactError = api.description
                            ?: response.message.takeIf { it.isNotBlank() }
                            ?: "HTTP ${response.code}"
                        TelegramSendResult(
                            false,
                            "Telegram API error (HTTP ${response.code}): ${redactSecrets(exactError, cleanToken)}"
                        )
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                val safeMessage = redactSecrets(e.message, cleanToken).ifBlank { e.javaClass.simpleName }
                TelegramSendResult(false, "Telegram network error: $safeMessage")
            }
        }

    suspend fun sendTelegramMessage(botToken: String, chatId: String, message: String): Boolean =
        sendTelegramMessageDetailed(botToken, chatId, message).ok

    suspend fun sendWhatsAppMessage(apiKey: String, phoneNumber: String, message: String): Boolean =
        sendWhatsAppMessageDetailed(apiKey, phoneNumber, message).ok

    suspend fun sendWhatsAppMessageDetailed(apiKey: String, phoneNumber: String, message: String): TelegramSendResult {
        return withContext(Dispatchers.IO) {
            if (apiKey.isBlank() || phoneNumber.isBlank()) {
                return@withContext TelegramSendResult(false, "WhatsApp API key and phone number are required.")
            }
            try {
                val cleanPhone = phoneNumber.replace("+", "").replace(" ", "")
                val encodedMsg = URLEncoder.encode(message, "UTF-8")
                val url = "https://api.callmebot.com/whatsapp.php?phone=$cleanPhone&text=$encodedMsg&apikey=$apiKey"

                val request = Request.Builder()
                    .url(url)
                    .get()
                    .build()

                okHttpClient.newCall(request).execute().use { response ->
                    if (response.isSuccessful) TelegramSendResult(true, "WhatsApp message delivered.")
                    else TelegramSendResult(false, "WhatsApp API error (HTTP ${response.code}).")
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("DestinedFX_Notification", "WhatsApp API error: ${e.javaClass.simpleName}")
                TelegramSendResult(false, "WhatsApp network error: ${redactSecrets(e.message, apiKey).ifBlank { e.javaClass.simpleName }}")
            }
        }
    }
}
