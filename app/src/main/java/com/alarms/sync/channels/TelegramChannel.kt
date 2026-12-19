package com.alarms.sync.channels

import android.content.Context
import com.alarms.sync.core.model.ChannelResult
import com.alarms.sync.core.model.ChannelType
import com.alarms.sync.core.model.ConfigSnapshot
import com.alarms.sync.core.model.InboundMessage
import com.alarms.sync.core.net.NetEngine
import com.alarms.sync.core.net.TelegramRateLimiter
import com.alarms.sync.core.security.SecretCache
import com.alarms.sync.engine.routing.PayloadFormatter
import org.json.JSONArray
import org.json.JSONObject

class TelegramChannel(
    private val context: Context,
    private val netEngine: NetEngine
) {
    private fun apiUrl(token: String, method: String): String =
        "https://api.telegram.org/bot$token/$method"

    fun sendSms(
        cfg: ConfigSnapshot,
        msg: InboundMessage,
        bodyForDelivery: String,
        attemptNum: Int,
        isFallback: Boolean
    ): ChannelResult {
        val token = SecretCache.getSecretString(context, SecretCache.KEY_TG_BOT_TOKEN).trim()
        val chatId = cfg.tgChatId.trim()
        if (token.isEmpty() || chatId.isEmpty()) {
            return ChannelResult(false, false, 400, 0L, 0L, 0L, "Telegram credentials missing")
        }

        val priority = if (msg.isOtp) 0 else 1
        if (!TelegramRateLimiter.acquireSlot(chatId, priority)) {
            return ChannelResult(
                success = false,
                transient = true,
                httpOrSmtpCode = 429,
                bytesL7 = 0L,
                bytesL3L4 = 0L,
                latencyMs = 0L,
                message = "Telegram rate-limit cooldown",
                retryAfterSec = (TelegramRateLimiter.remainingPauseMs() / 1000L).coerceAtLeast(2L)
            )
        }

        val html = PayloadFormatter.formatTelegramHtml(cfg, msg, bodyForDelivery, attemptNum, isFallback)
        val chunks = TelegramRateLimiter.chunkByNewlines(html, 3_800)

        var totalL7 = 0L
        var totalL3L4 = 0L
        var totalLat = 0L
        var lastMsgId = 0L

        for ((idx, chunk) in chunks.withIndex()) {
            val payload = JSONObject().apply {
                put("chat_id", chatId)
                put("text", chunk)
                put("parse_mode", "HTML")
                put("allow_sending_without_reply", true)
                if (cfg.tgSilent) put("disable_notification", true)
                if (cfg.tgTopicId > 0) put("message_thread_id", cfg.tgTopicId)
                if (idx == chunks.lastIndex && cfg.tgActionButtons && cfg.tgCapSmsButtonsEnabled()) {
                    put("reply_markup", buildSmsInlineKeyboard(msg))
                }
            }.toString()

            var call = netEngine.executeJson(
                channel = ChannelType.TELEGRAM,
                url = apiUrl(token, "sendMessage"),
                method = "POST",
                jsonPayload = payload,
                idempotent = false, // Non-idempotent sendMessage prevents duplicate sends
                isP0ProbeAllowed = msg.isOtp
            )
            totalL7 += call.bytesL7
            totalL3L4 += call.bytesL3L4
            totalLat += call.latencyMs

            if (call.code == 400 && call.bodyText.contains("can't parse entities", ignoreCase = true)) {
                val plainPayload = JSONObject().apply {
                    put("chat_id", chatId)
                    put("text", chunk)
                    put("allow_sending_without_reply", true)
                    if (cfg.tgSilent) put("disable_notification", true)
                    if (cfg.tgTopicId > 0) put("message_thread_id", cfg.tgTopicId)
                    if (idx == chunks.lastIndex && cfg.tgActionButtons && cfg.tgCapSmsButtonsEnabled()) {
                        put("reply_markup", buildSmsInlineKeyboard(msg))
                    }
                }.toString()
                call = netEngine.executeJson(
                    channel = ChannelType.TELEGRAM,
                    url = apiUrl(token, "sendMessage"),
                    method = "POST",
                    jsonPayload = plainPayload,
                    idempotent = false,
                    isP0ProbeAllowed = msg.isOtp
                )
                totalL7 += call.bytesL7
                totalL3L4 += call.bytesL3L4
                totalLat += call.latencyMs
            }

            if (call.ioError != null) {
                return ChannelResult(false, true, 0, totalL7, totalL3L4, totalLat, call.ioError)
            }
            if (call.code == 429) {
                val retryAfter = parseRetryAfter(call.bodyText)
                TelegramRateLimiter.notify429(retryAfter)
                return ChannelResult(false, true, 429, totalL7, totalL3L4, totalLat, "HTTP 429 retry_after=$retryAfter", retryAfterSec = retryAfter)
            }
            if (!call.is2xx) {
                val isTransient = call.code >= 500 || call.code == 408
                return ChannelResult(false, isTransient, call.code, totalL7, totalL3L4, totalLat, "TG ${call.code}: ${extractTgDesc(call.bodyText)}")
            }
            lastMsgId = extractTgMessageId(call.bodyText)
        }

        return ChannelResult(
            success = true,
            transient = false,
            httpOrSmtpCode = 200,
            bytesL7 = totalL7,
            bytesL3L4 = totalL3L4,
            latencyMs = totalLat,
            message = "HTTP 200",
            externalMessageId = lastMsgId
        )
    }

    private fun ConfigSnapshot.tgCapSmsButtonsEnabled(): Boolean = tgActionButtons

    private fun buildSmsInlineKeyboard(msg: InboundMessage): JSONObject {
        val row = JSONArray()
        val otp = msg.otpCode
        if (msg.isOtp && !otp.isNullOrEmpty() && otp.length in 1..256) {
            row.put(
                JSONObject().apply {
                    put("text", "Copy OTP")
                    put("copy_text", JSONObject().apply { put("text", otp) })
                }
            )
        }
        row.put(
            JSONObject().apply {
                put("text", "Reply")
                put("callback_data", "sms:reply:${msg.refId}")
            }
        )
        row.put(
            JSONObject().apply {
                put("text", "Delete")
                put("callback_data", "sms:del:${msg.refId}")
            }
        )
        return JSONObject().apply {
            put("inline_keyboard", JSONArray().put(row))
        }
    }

    fun sendText(
        chatId: String,
        htmlText: String,
        priority: Int = 2,
        replyMarkup: JSONObject? = null,
        topicId: Int = 0
    ): ChannelResult {
        val token = SecretCache.getSecretString(context, SecretCache.KEY_TG_BOT_TOKEN)
        if (token.isEmpty() || chatId.isBlank()) {
            return ChannelResult(false, false, 400, 0L, 0L, 0L, "Missing token/chat")
        }
        val chunks = TelegramRateLimiter.chunkByNewlines(htmlText, 3_800)
        var lastId = 0L
        var totalL7 = 0L
        var totalL3 = 0L
        var totalLat = 0L
        for ((idx, chunk) in chunks.withIndex()) {
            if (!TelegramRateLimiter.acquireSlot(chatId, priority)) {
                return ChannelResult(false, true, 429, totalL7, totalL3, totalLat, "Rate-limited")
            }
            val body = JSONObject().apply {
                put("chat_id", chatId)
                put("text", chunk)
                put("parse_mode", "HTML")
                put("allow_sending_without_reply", true)
                if (topicId > 0) put("message_thread_id", topicId)
                if (idx == chunks.lastIndex && replyMarkup != null) put("reply_markup", replyMarkup)
            }.toString()
            val res = netEngine.executeJson(ChannelType.TELEGRAM, apiUrl(token, "sendMessage"), "POST", body, idempotent = false)
            totalL7 += res.bytesL7; totalL3 += res.bytesL3L4; totalLat += res.latencyMs
            if (res.code == 429) {
                val r = parseRetryAfter(res.bodyText)
                TelegramRateLimiter.notify429(r)
                return ChannelResult(false, true, 429, totalL7, totalL3, totalLat, "HTTP 429", retryAfterSec = r)
            }
            if (!res.is2xx) {
                return ChannelResult(false, res.ioError != null || res.code >= 500, res.code, totalL7, totalL3, totalLat, res.ioError ?: extractTgDesc(res.bodyText))
            }
            lastId = extractTgMessageId(res.bodyText)
        }
        return ChannelResult(true, false, 200, totalL7, totalL3, totalLat, "OK", externalMessageId = lastId)
    }

    fun editMessageText(
        chatId: String,
        messageId: Long,
        htmlText: String,
        replyMarkup: JSONObject? = null
    ): ChannelResult {
        val token = SecretCache.getSecretString(context, SecretCache.KEY_TG_BOT_TOKEN)
        if (token.isEmpty()) return ChannelResult(false, false, 400, 0L, 0L, 0L, "No token")
        val body = JSONObject().apply {
            put("chat_id", chatId)
            put("message_id", messageId)
            put("text", htmlText.take(3_800))
            put("parse_mode", "HTML")
            if (replyMarkup != null) put("reply_markup", replyMarkup)
        }.toString()
        val res = netEngine.executeJson(ChannelType.TELEGRAM, apiUrl(token, "editMessageText"), "POST", body, idempotent = true)
        if (res.code == 400 && res.bodyText.contains("message is not modified", ignoreCase = true)) {
            return ChannelResult(true, false, 200, res.bytesL7, res.bytesL3L4, res.latencyMs, "Not modified")
        }
        if (res.code == 429) {
            val r = parseRetryAfter(res.bodyText)
            TelegramRateLimiter.notify429(r)
            return ChannelResult(false, true, 429, res.bytesL7, res.bytesL3L4, res.latencyMs, "HTTP 429", retryAfterSec = r)
        }
        return ChannelResult(res.is2xx, res.ioError != null || res.code >= 500, res.code, res.bytesL7, res.bytesL3L4, res.latencyMs, res.ioError ?: extractTgDesc(res.bodyText))
    }

    fun answerCallbackQuery(callbackQueryId: String, toastText: String? = null) {
        val token = SecretCache.getSecretString(context, SecretCache.KEY_TG_BOT_TOKEN)
        if (token.isEmpty()) return
        val body = JSONObject().apply {
            put("callback_query_id", callbackQueryId)
            if (!toastText.isNullOrBlank()) put("text", toastText.take(180))
        }.toString()
        netEngine.executeJson(ChannelType.TELEGRAM, apiUrl(token, "answerCallbackQuery"), "POST", body, idempotent = true)
    }

    fun deleteMessageBestEffort(chatId: String, messageId: Long) {
        val token = SecretCache.getSecretString(context, SecretCache.KEY_TG_BOT_TOKEN)
        if (token.isEmpty()) return
        val body = JSONObject().apply {
            put("chat_id", chatId)
            put("message_id", messageId)
        }.toString()
        // Silently ignores 400 in private chats if bot lacks delete permission
        netEngine.executeJson(ChannelType.TELEGRAM, apiUrl(token, "deleteMessage"), "POST", body, idempotent = true)
    }

    fun sendLocationPin(chatId: String, lat: Double, lon: Double, topicId: Int = 0): ChannelResult {
        val token = SecretCache.getSecretString(context, SecretCache.KEY_TG_BOT_TOKEN)
        if (token.isEmpty()) return ChannelResult(false, false, 400, 0L, 0L, 0L, "No token")
        val body = JSONObject().apply {
            put("chat_id", chatId)
            put("latitude", lat)
            put("longitude", lon)
            if (topicId > 0) put("message_thread_id", topicId)
        }.toString()
        val res = netEngine.executeJson(ChannelType.TELEGRAM, apiUrl(token, "sendLocation"), "POST", body, idempotent = false)
        if (res.code == 429) {
            val r = parseRetryAfter(res.bodyText)
            TelegramRateLimiter.notify429(r)
            return ChannelResult(false, true, 429, res.bytesL7, res.bytesL3L4, res.latencyMs, "HTTP 429", retryAfterSec = r)
        }
        return ChannelResult(res.is2xx, res.ioError != null || res.code >= 500, res.code, res.bytesL7, res.bytesL3L4, res.latencyMs, res.ioError ?: "OK")
    }

    fun sendDocumentPaced(
        chatId: String,
        fileName: String,
        bytes: ByteArray,
        mimeType: String,
        caption: String,
        topicId: Int = 0,
        hasPendingP0: () -> Boolean
    ): ChannelResult {
        val token = SecretCache.getSecretString(context, SecretCache.KEY_TG_BOT_TOKEN)
        if (token.isEmpty()) return ChannelResult(false, false, 400, 0L, 0L, 0L, "No token")
        if (!TelegramRateLimiter.acquireSlot(chatId, 3)) {
            return ChannelResult(false, true, 429, 0L, 0L, 0L, "Rate-limited")
        }
        val fields = LinkedHashMap<String, String>().apply {
            put("chat_id", chatId)
            if (caption.isNotBlank()) put("caption", caption.take(900))
            if (topicId > 0) put("message_thread_id", topicId.toString())
        }
        val res = netEngine.executePacedFileUpload(
            channel = ChannelType.TELEGRAM,
            url = apiUrl(token, "sendDocument"),
            formFields = fields,
            fileFieldName = "document",
            fileName = fileName,
            fileBytes = bytes,
            mimeType = mimeType,
            hasPendingP0 = hasPendingP0
        )
        if (res.code == 429) {
            val r = parseRetryAfter(res.bodyText)
            TelegramRateLimiter.notify429(r)
            return ChannelResult(false, true, 429, res.bytesL7, res.bytesL3L4, res.latencyMs, "HTTP 429", retryAfterSec = r)
        }
        return ChannelResult(res.is2xx, res.ioError != null || res.code >= 500, res.code, res.bytesL7, res.bytesL3L4, res.latencyMs, res.ioError ?: extractTgDesc(res.bodyText))
    }

    data class BotVerification(
        val ok: Boolean,
        val username: String,
        val latencyMs: Long,
        val bytesL3L4: Long,
        val error: String
    )

    fun verifyBotToken(tokenOverride: String? = null): BotVerification {
        val token = tokenOverride?.trim().takeIf { !it.isNullOrEmpty() }
            ?: SecretCache.getSecretString(context, SecretCache.KEY_TG_BOT_TOKEN)
        if (token.isEmpty()) return BotVerification(false, "", 0L, 0L, "Bot token empty")
        val call = netEngine.executeJson(ChannelType.TELEGRAM, apiUrl(token, "getMe"), "GET", idempotent = true, isP0ProbeAllowed = true)
        if (!call.is2xx) {
            return BotVerification(false, "", call.latencyMs, call.bytesL3L4, call.ioError ?: "HTTP ${call.code}: ${extractTgDesc(call.bodyText)}")
        }
        return try {
            val root = JSONObject(call.bodyText)
            val user = root.getJSONObject("result").optString("username", "")
            BotVerification(true, user, call.latencyMs, call.bytesL3L4, "OK")
        } catch (t: Throwable) {
            BotVerification(false, "", call.latencyMs, call.bytesL3L4, "Parse error: ${t.message}")
        }
    }

    data class DetectedChat(
        val chatId: String,
        val adminUserId: String,
        val label: String
    )

    fun autoDetectChatId(tokenOverride: String? = null): DetectedChat? {
        val token = tokenOverride?.trim().takeIf { !it.isNullOrEmpty() }
            ?: SecretCache.getSecretString(context, SecretCache.KEY_TG_BOT_TOKEN)
        if (token.isEmpty()) return null
        val url = "${apiUrl(token, "getUpdates")}?limit=5&timeout=0"
        val call = netEngine.executeJson(ChannelType.TELEGRAM, url, "GET", idempotent = true, isP0ProbeAllowed = true)
        if (!call.is2xx) return null
        return try {
            val arr = JSONObject(call.bodyText).optJSONArray("result") ?: return null
            for (i in arr.length() - 1 downTo 0) {
                val upd = arr.getJSONObject(i)
                val msg = upd.optJSONObject("message") ?: upd.optJSONObject("callback_query")?.optJSONObject("message")
                val from = upd.optJSONObject("message")?.optJSONObject("from")
                    ?: upd.optJSONObject("callback_query")?.optJSONObject("from")
                if (msg != null && from != null) {
                    val chat = msg.getJSONObject("chat")
                    val cId = chat.getLong("id").toString()
                    val uId = from.getLong("id").toString()
                    val title = chat.optString("title").ifBlank { chat.optString("username", "Private Chat") }
                    return DetectedChat(cId, uId, "$title ($cId)")
                }
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    fun registerBotCommands(commands: List<Pair<String, String>>): Boolean {
        val token = SecretCache.getSecretString(context, SecretCache.KEY_TG_BOT_TOKEN)
        if (token.isEmpty()) return false
        val arr = JSONArray()
        for ((cmd, desc) in commands) {
            arr.put(JSONObject().apply {
                put("command", cmd)
                put("description", desc)
            })
        }
        val body = JSONObject().apply { put("commands", arr) }.toString()
        val res = netEngine.executeJson(ChannelType.TELEGRAM, apiUrl(token, "setMyCommands"), "POST", body, idempotent = true)
        return res.is2xx
    }

    fun getUpdates(offset: Long, timeoutSec: Int): NetEngine.HttpCallResult {
        val token = SecretCache.getSecretString(context, SecretCache.KEY_TG_BOT_TOKEN).trim()
        if (token.isEmpty()) {
            return NetEngine.HttpCallResult(0, "", 0L, 0L, 0L, "Missing bot token")
        }
        val clamped = timeoutSec.coerceIn(0, 25)
        val body = JSONObject().apply {
            put("offset", offset)
            put("limit", 5)
            put("timeout", clamped)
            put("allowed_updates", JSONArray().put("message").put("callback_query"))
        }.toString()
        val readTimeoutOverride = if (clamped > 0) clamped + 5 else null
        return netEngine.executeJson(
            ChannelType.TELEGRAM,
            apiUrl(token, "getUpdates"),
            "POST",
            body,
            idempotent = true,
            readTimeoutSecOverride = readTimeoutOverride
        )
    }

    fun verifyAndTest(cfg: ConfigSnapshot): ChannelResult {
        val bot = verifyBotToken()
        if (!bot.ok) return ChannelResult(false, false, 401, 0L, bot.bytesL3L4, bot.latencyMs, bot.error)
        val send = sendText(
            chatId = cfg.tgChatId.trim(),
            htmlText = "<b>[OK] Alarms</b> connected to <code>${PayloadFormatter.escapeHtml(cfg.deviceTag)}</code> (@${PayloadFormatter.escapeHtml(bot.username)})",
            priority = 1,
            topicId = cfg.tgTopicId
        )
        return send.copy(
            bytesL3L4 = send.bytesL3L4 + bot.bytesL3L4,
            latencyMs = send.latencyMs + bot.latencyMs
        )
    }

    private fun parseRetryAfter(body: String): Long {
        return try {
            JSONObject(body).optJSONObject("parameters")?.optLong("retry_after", 5L) ?: 5L
        } catch (_: Throwable) {
            5L
        }
    }

    private fun extractTgDesc(body: String): String {
        return try {
            JSONObject(body).optString("description", body.take(80))
        } catch (_: Throwable) {
            body.take(80)
        }
    }

    private fun extractTgMessageId(body: String): Long {
        return try {
            JSONObject(body).optJSONObject("result")?.optLong("message_id", 0L) ?: 0L
        } catch (_: Throwable) {
            0L
        }
    }
}
