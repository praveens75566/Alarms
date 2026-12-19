package com.alarms.sync.engine.routing

import com.alarms.sync.core.model.ConfigSnapshot
import com.alarms.sync.core.model.InboundMessage
import com.alarms.sync.core.model.WebhookFormat
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Separated message body & lifecycle timestamp formatter.
 * Uses java.time.format.DateTimeFormatter + pre-sized StringBuilder(256) (no String.format or SimpleDateFormat).
 * Uses strict ASCII "---" separator everywhere.
 */
object PayloadFormatter {
    private val FMT_HMS: DateTimeFormatter by lazy {
        DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault())
    }
    private val FMT_FULL: DateTimeFormatter by lazy {
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss z").withZone(ZoneId.systemDefault())
    }
    private val FMT_ISO: DateTimeFormatter by lazy {
        DateTimeFormatter.ISO_OFFSET_DATE_TIME.withZone(ZoneId.systemDefault())
    }

    fun formatHms(epochMs: Long): String = FMT_HMS.format(Instant.ofEpochMilli(epochMs))
    fun formatFull(epochMs: Long): String = FMT_FULL.format(Instant.ofEpochMilli(epochMs))
    fun formatIso(epochMs: Long): String = FMT_ISO.format(Instant.ofEpochMilli(epochMs))

    fun escapeHtml(text: String): String {
        val sb = StringBuilder(text.length + 16)
        for (ch in text) {
            when (ch) {
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '&' -> sb.append("&amp;")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun simLabel(cfg: ConfigSnapshot, simSlot: Int): String = when (simSlot) {
        1 -> cfg.sim1Alias.ifBlank { "SIM 1" }
        2 -> cfg.sim2Alias.ifBlank { "SIM 2" }
        else -> "SIM $simSlot"
    }

    /**
     * Telegram HTML format:
     * [SMS] <Sender> | SIM <N> | <Device> | Ref #<ID>
     * optional pinned OTP: <code>
     * untouched body
     * ---
     * <pre>aligned timestamp block</pre>
     */
    fun formatTelegramHtml(
        cfg: ConfigSnapshot,
        msg: InboundMessage,
        bodyForDisplay: String,
        attemptNum: Int,
        isFallback: Boolean
    ): String {
        val safeSender = escapeHtml(SmsParseHolders.stripBidiOverrides(msg.sender))
        val safeDevice = escapeHtml(cfg.deviceTag)
        val simStr = escapeHtml(simLabel(cfg, msg.simSlot))
        val sb = StringBuilder(320)
        sb.append("<b>[SMS]</b> ").append(safeSender)
            .append(" | ").append(simStr)
            .append(" | ").append(safeDevice)
            .append(" | Ref #").append(msg.refId)
            .append('\n')

        if (cfg.otpPinningEnabled && msg.isOtp && !msg.otpCode.isNullOrEmpty()) {
            sb.append("OTP: <code>").append(escapeHtml(msg.otpCode)).append("</code>\n")
        }

        sb.append('\n').append(escapeHtml(bodyForDisplay)).append("\n---\n")

        val sentLabel = if (msg.smscSkewed) "SMSC (skewed)" else "SMS Sent"
        val fbTag = if (isFallback) " (Fallback)" else ""
        sb.append("<pre>")
        sb.append(sentLabel.padEnd(16)).append(": ").append(formatHms(msg.smscTimestampMs)).append('\n')
        sb.append("Device Received : ").append(formatHms(msg.receivedTimestampMs)).append('\n')
        sb.append("FWD Takeover    : ").append(formatHms(msg.takeoverTimestampMs)).append('\n')
        sb.append("Attempt         : FWD Try - ").append(attemptNum).append(fbTag)
        sb.append("</pre>")
        return sb.toString()
    }

    /**
     * SMS-to-SMS format: untouched body, "---", GSM-7 basic-septet footer.
     */
    fun formatSmsForward(
        cfg: ConfigSnapshot,
        msg: InboundMessage,
        bodyUntouched: String,
        attemptNum: Int,
        isFallback: Boolean
    ): String {
        val cleanSender = SmsParseHolders.sanitizeGsm7Basic(SmsParseHolders.stripBidiOverrides(msg.sender))
        val fbTag = if (isFallback) " (Fallback)" else ""
        val sb = StringBuilder(bodyUntouched.length + 128)
        sb.append(bodyUntouched)
        sb.append("\n---\n")
        sb.append("From: ").append(cleanSender).append(" | SIM").append(msg.simSlot).append('\n')
        sb.append("Sent: ").append(formatHms(msg.smscTimestampMs))
        if (msg.smscSkewed) sb.append(" (skew)")
        sb.append('\n')
        sb.append("Recv: ").append(formatHms(msg.receivedTimestampMs)).append('\n')
        sb.append("Fwd: ").append(formatHms(msg.takeoverTimestampMs))
            .append(" | FWD Try - ").append(attemptNum).append(fbTag)
        return sb.toString()
    }

    /**
     * Email (SMTP) subject & text/plain body.
     */
    fun formatEmailSubject(cfg: ConfigSnapshot, msg: InboundMessage, attemptNum: Int): String {
        val safeTag = cfg.deviceTag.replace('\r', ' ').replace('\n', ' ').trim()
        val safeSender = SmsParseHolders.stripBidiOverrides(msg.sender)
            .replace('\r', ' ')
            .replace('\n', ' ')
            .trim()
        return "[$safeTag] SMS from $safeSender (FWD Try - $attemptNum)"
    }

    fun formatEmailBody(
        cfg: ConfigSnapshot,
        msg: InboundMessage,
        bodyUntouched: String,
        attemptNum: Int,
        isFallback: Boolean
    ): String {
        val sentTag = if (msg.smscSkewed) "SMSC (skewed)" else "SMS Sent"
        val fbTag = if (isFallback) " (Fallback)" else ""
        val sb = StringBuilder(bodyUntouched.length + 256)
        sb.append(bodyUntouched)
        sb.append("\n\n---\n")
        sb.append("Ref ID          : #").append(msg.refId).append('\n')
        sb.append("Sender          : ").append(SmsParseHolders.stripBidiOverrides(msg.sender)).append('\n')
        sb.append("SIM             : ").append(simLabel(cfg, msg.simSlot)).append('\n')
        sb.append("Device          : ").append(cfg.deviceTag).append('\n')
        if (cfg.otpPinningEnabled && msg.isOtp && !msg.otpCode.isNullOrEmpty()) {
            sb.append("Detected OTP    : ").append(msg.otpCode).append('\n')
        }
        sb.append(sentTag.padEnd(16)).append(": ").append(formatFull(msg.smscTimestampMs)).append('\n')
        sb.append("Device Received : ").append(formatFull(msg.receivedTimestampMs)).append('\n')
        sb.append("FWD Takeover    : ").append(formatFull(msg.takeoverTimestampMs)).append('\n')
        sb.append("Attempt         : FWD Try - ").append(attemptNum).append(fbTag).append('\n')
        return sb.toString()
    }

    /**
     * Webhook JSON: Standard JSON (body separated from meta) or Micro-JSON (~65-90 B).
     */
    fun formatWebhookJson(
        cfg: ConfigSnapshot,
        msg: InboundMessage,
        bodyUntouched: String,
        attemptNum: Int,
        isFallback: Boolean
    ): String {
        return if (cfg.webhookFormat == WebhookFormat.MICRO_JSON) {
            JSONObject().apply {
                put("r", msg.refId)
                put("f", SmsParseHolders.stripBidiOverrides(msg.sender))
                put("s", msg.simSlot)
                put("b", bodyUntouched)
                if (msg.isOtp && !msg.otpCode.isNullOrEmpty()) put("o", msg.otpCode)
                put("t", attemptNum)
            }.toString()
        } else {
            val meta = JSONObject().apply {
                put("ref_id", msg.refId)
                put("device", cfg.deviceTag)
                put("sim_slot", msg.simSlot)
                put("sim_alias", simLabel(cfg, msg.simSlot))
                put("is_otp", msg.isOtp)
                if (msg.isOtp && !msg.otpCode.isNullOrEmpty()) put("otp", msg.otpCode)
                put("sms_sent_at", formatIso(msg.smscTimestampMs))
                put("smsc_skewed", msg.smscSkewed)
                put("device_received_at", formatIso(msg.receivedTimestampMs))
                put("fwd_takeover_at", formatIso(msg.takeoverTimestampMs))
                put("fwd_try", attemptNum)
                put("fallback", isFallback)
            }
            JSONObject().apply {
                put("sender", SmsParseHolders.stripBidiOverrides(msg.sender))
                put("body", bodyUntouched)
                put("meta", meta)
            }.toString()
        }
    }
}
