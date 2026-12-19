package com.alarms.sync.channels

import android.content.Context
import android.util.Base64
import com.alarms.sync.core.model.*
import com.alarms.sync.core.net.NetEngine
import com.alarms.sync.core.security.SecretCache
import com.alarms.sync.engine.routing.PayloadFormatter
import org.json.JSONObject
import java.net.URI
import java.nio.charset.StandardCharsets
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class WebhookChannel(
    private val context: Context,
    private val netEngine: NetEngine
) {
    fun send(
        cfg: ConfigSnapshot,
        msg: InboundMessage,
        bodyForDelivery: String,
        attemptNum: Int,
        isFallback: Boolean,
        isE2eTest: Boolean = false
    ): ChannelResult {
        val url = cfg.webhookUrl.trim()
        if (url.isEmpty()) {
            return ChannelResult(false, false, 400, 0L, 0L, 0L, "Webhook URL empty")
        }
        registerLanHostIfNeeded(url)

        val json = PayloadFormatter.formatWebhookJson(cfg, msg, bodyForDelivery, attemptNum, isFallback)
        val headers = buildHeaders(cfg, json, msg.refId, isE2eTest)
        val call = netEngine.executeJson(
            channel = ChannelType.WEBHOOK,
            url = url,
            method = cfg.webhookMethod.ifBlank { "POST" },
            jsonPayload = json,
            headers = headers,
            idempotent = true,
            isP0ProbeAllowed = msg.isOtp
        )

        if (call.ioError != null) {
            return ChannelResult(false, true, 0, call.bytesL7, call.bytesL3L4, call.latencyMs, call.ioError)
        }
        if (call.is2xx) {
            return ChannelResult(true, false, call.code, call.bytesL7, call.bytesL3L4, call.latencyMs, "HTTP ${call.code}")
        }
        val isTransient = call.code == 429 || call.code >= 500 || call.code == 408
        return ChannelResult(
            success = false,
            transient = isTransient,
            httpOrSmtpCode = call.code,
            bytesL7 = call.bytesL7,
            bytesL3L4 = call.bytesL3L4,
            latencyMs = call.latencyMs,
            message = "HTTP ${call.code}: ${call.bodyText.take(100)}"
        )
    }

    fun sendNotice(cfg: ConfigSnapshot, title: String, detail: String): ChannelResult {
        val url = cfg.webhookUrl.trim()
        if (url.isEmpty()) return ChannelResult(false, false, 400, 0L, 0L, 0L, "No webhook URL")
        registerLanHostIfNeeded(url)
        val json = JSONObject().apply {
            put("type", "lifecycle_notice")
            put("device", cfg.deviceTag)
            put("title", title)
            put("detail", detail)
            put("ts", System.currentTimeMillis())
        }.toString()
        val headers = buildHeaders(cfg, json, 0L, false)
        val call = netEngine.executeJson(ChannelType.WEBHOOK, url, cfg.webhookMethod.ifBlank { "POST" }, json, headers, true)
        return ChannelResult(
            success = call.is2xx,
            transient = call.ioError != null || call.code == 429 || call.code >= 500,
            httpOrSmtpCode = call.code,
            bytesL7 = call.bytesL7,
            bytesL3L4 = call.bytesL3L4,
            latencyMs = call.latencyMs,
            message = call.ioError ?: "HTTP ${call.code}"
        )
    }

    fun verifyAndTest(cfg: ConfigSnapshot): ChannelResult {
        val now = System.currentTimeMillis()
        val probeMsg = InboundMessage(
            id = 0L,
            refId = 0L,
            sender = "ALARMS-TEST",
            normalizedSender = "ALARMS-TEST",
            body = "Alarms connectivity verification probe.",
            simSlot = 1,
            subId = -1,
            smscTimestampMs = now,
            receivedTimestampMs = now,
            takeoverTimestampMs = now,
            dedupAnchorTs = now,
            smscSkewed = false,
            bodyHash = "test",
            systemSmsId = 0L,
            tgMessageId = 0L,
            isOtp = false,
            otpCode = null,
            isDeleted = false
        )
        return send(cfg, probeMsg, probeMsg.body, 1, isFallback = false, isE2eTest = true)
    }

    private fun registerLanHostIfNeeded(url: String) {
        try {
            val host = URI(url).host?.trim()?.lowercase() ?: return
            val isPrivate = SmtpChannel.isPrivateLanHostCheck(host) ||
                (com.alarms.sync.core.net.StaleDns.isIpLiteral(host) &&
                    !com.alarms.sync.core.net.StaleDns.isPublicOrNat64Address(java.net.InetAddress.getByName(host), allowLan = false))
            if (isPrivate) {
                netEngine.staleDns.registerExplicitLanHost(host)
            }
        } catch (_: Throwable) {
        }
    }

    private fun buildHeaders(
        cfg: ConfigSnapshot,
        rawBody: String,
        refId: Long,
        isE2eTest: Boolean
    ): Map<String, String> {
        val headers = LinkedHashMap<String, String>()
        if (refId > 0L) {
            headers["X-Id"] = "alarms-${cfg.deviceTag}-$refId"
        } else {
            headers["X-Id"] = "alarms-${cfg.deviceTag}-${System.currentTimeMillis()}"
        }
        if (isE2eTest) {
            headers["X-E2E-Test"] = "1"
        }

        val token = SecretCache.getSecretString(context, SecretCache.KEY_WEBHOOK_TOKEN)
        when (cfg.webhookAuthType) {
            WebhookAuthType.BEARER -> if (token.isNotEmpty()) headers["Authorization"] = "Bearer $token"
            WebhookAuthType.API_KEY -> if (token.isNotEmpty()) headers[cfg.webhookApiKeyHeader.ifBlank { "X-API-Key" }] = token
            WebhookAuthType.BASIC -> if (token.isNotEmpty()) {
                val b64 = Base64.encodeToString(token.toByteArray(StandardCharsets.UTF_8), Base64.NO_WRAP)
                headers["Authorization"] = "Basic $b64"
            }
            WebhookAuthType.NONE -> {}
        }

        if (cfg.webhookHmacEnabled) {
            val secret = SecretCache.getSecretString(context, SecretCache.KEY_WEBHOOK_HMAC)
            if (secret.isNotEmpty()) {
                val ts = (System.currentTimeMillis() / 1000L).toString()
                headers["X-Timestamp"] = ts
                headers["X-Signature"] = computeHmacSignature(secret, ts, rawBody)
            }
        }

        if (cfg.webhookCustomHeaders.isNotBlank()) {
            for (line in cfg.webhookCustomHeaders.lines()) {
                val idx = line.indexOf(':')
                if (idx > 0) {
                    val k = line.substring(0, idx).trim()
                    val v = line.substring(idx + 1).trim()
                    if (k.isNotEmpty()) headers[k] = v
                }
            }
        }
        return headers
    }

    companion object {
        fun computeHmacSignature(secret: String, timestampSec: String, rawBody: String): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
            val signed = mac.doFinal("$timestampSec.$rawBody".toByteArray(StandardCharsets.UTF_8))
            val hex = CharArray(signed.size * 2)
            val digits = "0123456789abcdef"
            for (i in signed.indices) {
                val v = signed[i].toInt() and 0xFF
                hex[i * 2] = digits[v ushr 4]
                hex[i * 2 + 1] = digits[v and 0x0F]
            }
            return "sha256=${String(hex)}"
        }

        val PRESETS = listOf(
            "ntfy" to "https://ntfy.sh/alarms-alerts",
            "Gotify" to "https://gotify.example.com/message?token=APP_TOKEN",
            "Pushover" to "https://api.pushover.net/1/messages.json",
            "Discord" to "https://discord.com/api/webhooks/ID/TOKEN",
            "Slack" to "https://hooks.slack.com/services/T00/B00/XXX"
        )
    }
}
