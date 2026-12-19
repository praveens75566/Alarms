package com.alarms.sync.channels

import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.regex.Pattern

/**
 * Lazy per-feature holder for SMTP RFC 5322/3463 patterns and formatters.
 */
object SmtpHolders {
    val RFC_5322_DATE: DateTimeFormatter by lazy {
        DateTimeFormatter.RFC_1123_DATE_TIME.withZone(ZoneId.systemDefault())
    }

    val SMTP_REPLY_LINE: Pattern by lazy {
        Pattern.compile("^(\\d{3})([ -])(.*)$")
    }

    val ENHANCED_STATUS_CODE: Pattern by lazy {
        Pattern.compile("\\b([245]\\.\\d{1,3}\\.\\d{1,3})\\b")
    }

    fun translateRfc3463Error(smtpCode: Int, serverLine: String): String {
        val m = ENHANCED_STATUS_CODE.matcher(serverLine)
        val enh = if (m.find()) m.group(1) else ""
        return when {
            enh == "5.7.9" || (smtpCode == 534) ->
                "534 5.7.9: App Password / 2FA required (enable 2-Step Verification and generate an App Password)."
            enh == "5.7.8" || (smtpCode == 535 && !enh.equals("5.7.139")) ->
                "535 5.7.8: Invalid SMTP Auth Username or Password."
            enh == "5.7.139" ->
                "535 5.7.139: Basic SMTP AUTH disabled by provider/tenant policy (e.g. Outlook.com)."
            enh == "5.7.0" || smtpCode == 530 ->
                "530 5.7.0: TLS/STARTTLS encryption required before AUTH."
            enh == "5.4.5" ->
                "550 5.4.5: Daily provider sending quota exceeded."
            smtpCode == 550 && (serverLine.contains("sender", true) || serverLine.contains("from", true) || serverLine.contains("owned", true)) ->
                "550 From-Mismatch: From Address rejected (must match or be authorized by SMTP Auth Username)."
            smtpCode in 400..499 ->
                "$smtpCode $enh: Temporary SMTP server deferral — will retry."
            else ->
                if (enh.isNotEmpty()) "$smtpCode $enh: ${serverLine.take(120)}" else "$smtpCode: ${serverLine.take(120)}"
        }
    }
}
