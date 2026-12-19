package com.alarms.sync.core.model

object JobIds {
    const val JOB_ID_RESURRECT = 1001
    const val JOB_ID_INBOX_WATCH = 1002
    const val JOB_ID_MAINTENANCE = 1003
    const val JOB_ID_EXPEDITED = 1004
    const val JOB_ID_POLLER_MODE2 = 1005
    const val JOB_ID_DEADMAN = 1006
    const val JOB_ID_RETRY_PUMP = 1007
}

object NotifIds {
    const val ANCHOR_CHANNEL_ID = "alarms_sync_silent"
    const val NOTIF_ID_ANCHOR = 101
}

enum class ChannelType(val id: String, val label: String) {
    WEBHOOK("webhook", "Webhook"),
    TELEGRAM("telegram", "Telegram"),
    SMS("sms", "SMS-to-SMS"),
    SMTP("smtp", "SMTP")
}

enum class PowerMode(val id: String, val label: String) {
    ANCHOR("anchor", "Persistent Silent Anchor"),
    ZERO_IDLE("zero_idle", "Zero-Idle Event Mode")
}

enum class NetworkProfileMode(val id: String, val label: String) {
    RECOMMENDED("recommended", "Recommended"),
    ULTRA_SAVER("ultra_saver", "Ultra-Saver"),
    ALWAYS_PLUGGED("always_plugged", "Always-Plugged Relay"),
    MANUAL_2G("manual_2g", "2G Survival (Forced)")
}

enum class AppThemeMode(val id: String, val label: String) {
    OBSIDIAN("obsidian", "Deep Obsidian"),
    AMOLED("amoled", "Pure AMOLED"),
    LIGHT("light", "Crisp Light")
}

enum class DeleteDefaultMode(val id: String) {
    ASK("ask"),
    MINUTES("minutes"),
    COUNT("count")
}

enum class FallbackTrigger(val id: String, val label: String) {
    NONE("none", "None"),
    ON_PERMANENT_ERROR("perm", "On Permanent Error"),
    AFTER_N_RETRIES("retries", "After N Retries"),
    OTP_TIMEOUT_4S("otp_4s", "OTP Timeout > 4s")
}

enum class JobState(val code: String) {
    QUEUED("QUEUED"),
    IN_FLIGHT("IN_FLIGHT"),
    RETRY_WAIT("RETRY_WAIT"),
    SENT("SENT"),
    PERMANENT_FAIL("PERMANENT_FAIL"),
    EXPIRED("EXPIRED")
}

object PriorityLane {
    const val P0_OTP = 0
    const val P1_STANDARD = 1
    const val P2_BACKLOG = 2
}

enum class WebhookAuthType(val id: String, val label: String) {
    NONE("none", "None"),
    BEARER("bearer", "Bearer Token"),
    API_KEY("api_key", "API Key Header"),
    BASIC("basic", "Basic Auth")
}

enum class WebhookFormat(val id: String, val label: String) {
    STANDARD_JSON("standard", "Standard JSON"),
    MICRO_JSON("micro", "Micro-JSON (~75 B)")
}

enum class SmtpSecurityMode(val id: String, val label: String) {
    IMPLICIT_TLS("465_tls", "Port 465 Implicit TLS"),
    STARTTLS("587_starttls", "Port 587/2525 STARTTLS"),
    PLAINTEXT_LAN("lan_plain", "Plaintext LAN Only")
}

enum class SmtpAuthMode(val id: String, val label: String) {
    AUTO("auto", "Auto (PLAIN/LOGIN/CRAM-MD5)"),
    PLAIN("plain", "AUTH PLAIN"),
    LOGIN("login", "AUTH LOGIN"),
    CRAM_MD5("cram_md5", "AUTH CRAM-MD5")
}

enum class SmsSimSelection(val id: String, val label: String) {
    SIM_1("sim1", "SIM 1"),
    SIM_2("sim2", "SIM 2"),
    MATCH_INCOMING("match", "Match Incoming SIM")
}

enum class PollerMode(val id: String, val label: String) {
    MODE_1_WATCH("mode1", "Mode 1: Post-SMS Watch"),
    MODE_2_CONTINUOUS("mode2", "Mode 2: 24/7 Continuous")
}

enum class PinAutoLockTimeout(val seconds: Long, val label: String) {
    IMMEDIATE(0L, "Immediate"),
    SEC_30(30L, "30 seconds"),
    MIN_1(60L, "1 minute"),
    MIN_5(300L, "5 minutes")
}

data class InboundMessage(
    val id: Long,
    val refId: Long,
    val sender: String,
    val normalizedSender: String,
    val body: String,
    val simSlot: Int,
    val subId: Int,
    val smscTimestampMs: Long,
    val receivedTimestampMs: Long,
    val takeoverTimestampMs: Long,
    val dedupAnchorTs: Long,
    val smscSkewed: Boolean,
    val bodyHash: String,
    val systemSmsId: Long,
    val tgMessageId: Long,
    val isOtp: Boolean,
    val otpCode: String?,
    val isDeleted: Boolean
)

data class DeliveryJob(
    val id: Long,
    val messageId: Long,
    val refId: Long,
    val channel: ChannelType,
    val state: JobState,
    val priority: Int,
    val attemptCount: Int,
    val partsTotal: Int,
    val partsAckedMask: Int,
    val nextAttemptMonoMs: Long,
    val leaseExpiresMonoMs: Long,
    val createdMonoMs: Long,
    val createdWallMs: Long,
    val expiresAtWallMs: Long,
    val bytesSent: Long,
    val latencyMs: Long,
    val lastError: String,
    val isFallback: Boolean
)

data class AuditLogEntry(
    val id: Long,
    val refId: Long,
    val timestampMs: Long,
    val sender: String,
    val preview: String,
    val simSlot: Int,
    val channel: String,
    val state: JobState,
    val isOtp: Boolean,
    val latencyMs: Long,
    val bytesSent: Long,
    val attempts: Int,
    val errorSummary: String,
    val isCommand: Boolean
)

data class FlightEvent(
    val id: Long,
    val monoMs: Long,
    val wallMs: Long,
    val component: String,
    val transition: String,
    val code: Int,
    val detail: String
)

data class RoutingRule(
    val id: String,
    val name: String,
    val enabled: Boolean,
    val senderFilter: String,
    val keywordFilter: String,
    val simFilter: Int, // 0 = any, 1 = SIM1, 2 = SIM2
    val targetChannels: Set<ChannelType>,
    val priorityOverride: Int?,
    val quietHoursBypassOtp: Boolean,
    val maskRegex: String
)

data class ChannelResult(
    val success: Boolean,
    val transient: Boolean,
    val httpOrSmtpCode: Int,
    val bytesL7: Long,
    val bytesL3L4: Long,
    val latencyMs: Long,
    val message: String,
    val retryAfterSec: Long = 0L,
    val externalMessageId: Long = 0L,
    val pendingPartsMask: Boolean = false
)

data class StatsSnapshot(
    val avgLatencyMs: Long,
    val todayBytesL3L4: Long,
    val todayBytesL7: Long,
    val totalSent: Long,
    val totalFailed: Long,
    val queuedCount: Long,
    val retryCount: Long
)

data class HealthIssue(
    val key: String,
    val title: String,
    val detail: String,
    val actionLabel: String
)

data class SystemHealthReport(
    val nominal: Boolean,
    val anchorActive: Boolean,
    val issues: List<HealthIssue>
)

data class SmsUsageQuotaStatus(
    val simSlot: Int,
    val segmentsLast60s: Int,
    val maxPer60s: Int,
    val segmentsLast30m: Int,
    val maxPer30m: Int,
    val reservedForP0: Int,
    val warningActive: Boolean
)

data class DryRunPreview(
    val matchedRules: List<String>,
    val destinations: Set<ChannelType>,
    val isOtp: Boolean,
    val otpCode: String?,
    val sanitizedBody: String,
    val quietHoursBlocked: Boolean,
    val formattedTelegramHtml: String,
    val formattedSmsFooter: String
)

data class E2ePhaseResult(
    val phase: Int,
    val name: String,
    val passed: Boolean,
    val degraded: Boolean,
    val latencyMs: Long,
    val summary: String
)

data class E2eReport(
    val verdict: String, // HEALTHY, DEGRADED, CRITICAL
    val totalDurationMs: Long,
    val phases: List<E2ePhaseResult>,
    val timestampMs: Long
)
