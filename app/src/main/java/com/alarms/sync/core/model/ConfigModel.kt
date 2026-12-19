package com.alarms.sync.core.model

enum class ConfigKey(val key: String) {
    ENGINE_ENABLED("engine_enabled"),
    SETUP_COMPLETED("setup_completed"),
    DEVICE_TAG("device_tag"),
    POWER_MODE("power_mode"),
    THEME_MODE("theme_mode"),
    HIDE_FROM_RECENTS("hide_from_recents"),
    IGNORE_CLASS_0("ignore_class_0"),
    AUTO_DELETE_ENABLED("auto_delete_enabled"),
    LIFECYCLE_NOTICES_ENABLED("lifecycle_notices_enabled"),
    SMS_LIFECYCLE_ENABLED("sms_lifecycle_enabled"),
    NETWORK_PROFILE("network_profile"),
    FORCE_2G_SURVIVAL("force_2g_survival"),
    MAX_RETRIES("max_retries"),
    GLOBAL_TTL_HOURS("global_ttl_hours"),
    OTP_TTL_MINUTES("otp_ttl_minutes"),
    DEDUP_WINDOW_SEC("dedup_window_sec"),
    QUIET_HOURS_ENABLED("quiet_hours_enabled"),
    QUIET_START_HOUR("quiet_start_hour"),
    QUIET_END_HOUR("quiet_end_hour"),
    QUIET_OTP_BYPASS("quiet_otp_bypass"),
    OTP_PINNING_ENABLED("otp_pinning_enabled"),
    MASK_REGEX("mask_regex"),
    SIM1_ALIAS("sim1_alias"),
    SIM2_ALIAS("sim2_alias"),
    BFU_RELAY_MODE("bfu_relay_mode"),
    IS_FULL_SHUTDOWN("is_full_shutdown"),
    DEADMAN_HOURS("deadman_hours"),
    PIN_AUTO_LOCK_SEC("pin_auto_lock_sec"),
    BIOMETRIC_ENABLED("biometric_enabled"),

    // Fallback configuration
    FALLBACK_TRIGGER("fallback_trigger"),
    FALLBACK_AFTER_RETRIES("fallback_after_retries"),
    FALLBACK_CHANNEL("fallback_channel"),

    // Webhook
    WEBHOOK_ENABLED("webhook_enabled"),
    WEBHOOK_URL("webhook_url"),
    WEBHOOK_METHOD("webhook_method"),
    WEBHOOK_AUTH_TYPE("webhook_auth_type"),
    WEBHOOK_API_KEY_HEADER("webhook_api_key_header"),
    WEBHOOK_CUSTOM_HEADERS("webhook_custom_headers"),
    WEBHOOK_FORMAT("webhook_format"),
    WEBHOOK_HMAC_ENABLED("webhook_hmac_enabled"),
    WEBHOOK_VERIFIED("webhook_verified"),

    // Telegram Forwarding & Remote Control
    TG_ENABLED("tg_enabled"),
    TG_CHAT_ID("tg_chat_id"),
    TG_ADMIN_USER_ID("tg_admin_user_id"),
    TG_TOPIC_ID("tg_topic_id"),
    TG_SILENT("tg_silent"),
    TG_BOT_USERNAME("tg_bot_username"),
    TG_ACTION_BUTTONS("tg_action_buttons"),
    TG_VERIFIED("tg_verified"),
    TG_REMOTE_ENABLED("tg_remote_enabled"),
    TG_POLLER_MODE("tg_poller_mode"),
    TG_MODE1_INTERVAL_SEC("tg_mode1_interval_sec"),
    TG_MODE1_DURATION_SEC("tg_mode1_duration_sec"),
    TG_MODE2_INTERVAL_SEC("tg_mode2_interval_sec"),
    TG_LOW_BAT_THROTTLE("tg_low_bat_throttle"),
    TG_REQUIRE_AUTH_PIN("tg_require_auth_pin"),
    TG_CAP_READ("tg_cap_read"),
    TG_CAP_CONTROL("tg_cap_control"),
    TG_CAP_SEND_SMS("tg_cap_send_sms"),
    TG_CAP_DELETE_SMS("tg_cap_delete_sms"),
    TG_CAP_LOCATION("tg_cap_location"),
    TG_CAP_WRITE_CONFIG("tg_cap_write_config"),
    DEL_DEFAULT_MODE("del_default_mode"),

    // SMS-to-SMS
    SMS_FWD_ENABLED("sms_fwd_enabled"),
    SMS_FWD_TARGETS("sms_fwd_targets"),
    SMS_FWD_SIM_PREF("sms_fwd_sim_pref"),
    SMS_FWD_FAILOVER_ALT_SIM("sms_fwd_failover_alt_sim"),
    SMS_FWD_VERIFIED("sms_fwd_verified"),

    // SMTP
    SMTP_ENABLED("smtp_enabled"),
    SMTP_HOST("smtp_host"),
    SMTP_PORT("smtp_port"),
    SMTP_SECURITY("smtp_security"),
    SMTP_AUTH_MODE("smtp_auth_mode"),
    SMTP_USERNAME("smtp_username"),
    SMTP_FROM_ADDRESS("smtp_from_address"),
    SMTP_TO_ADDRESSES("smtp_to_addresses"),
    SMTP_VERIFIED("smtp_verified"),

    // Rules JSON
    ROUTING_RULES_JSON("routing_rules_json"),
    PAUSED_UNTIL_WALL_MS("paused_until_wall_ms")
}

data class ConfigSnapshot(
    val engineEnabled: Boolean = true,
    val setupCompleted: Boolean = false,
    val deviceTag: String = "Relay-01",
    val powerMode: PowerMode = PowerMode.ANCHOR,
    val themeMode: AppThemeMode = AppThemeMode.OBSIDIAN,
    val hideFromRecents: Boolean = false,
    val ignoreClass0: Boolean = true,
    val autoDeleteEnabled: Boolean = false,
    val lifecycleNoticesEnabled: Boolean = true,
    val smsLifecycleEnabled: Boolean = false,
    val networkProfile: NetworkProfileMode = NetworkProfileMode.RECOMMENDED,
    val force2gSurvival: Boolean = false,
    val maxRetries: Int = 6,
    val globalTtlHours: Int = 24,
    val otpTtlMinutes: Int = 15,
    val dedupWindowSec: Int = 15,
    val quietHoursEnabled: Boolean = false,
    val quietStartHour: Int = 23,
    val quietEndHour: Int = 7,
    val quietOtpBypass: Boolean = true,
    val otpPinningEnabled: Boolean = true,
    val maskRegex: String = "",
    val sim1Alias: String = "SIM 1",
    val sim2Alias: String = "SIM 2",
    val bfuRelayMode: Boolean = false,
    val isFullShutdown: Boolean = false,
    val deadmanHours: Int = 0, // 0=off, 12, 24
    val pinAutoLockSec: Long = 30L,
    val biometricEnabled: Boolean = true,

    val fallbackTrigger: FallbackTrigger = FallbackTrigger.NONE,
    val fallbackAfterRetries: Int = 3,
    val fallbackChannel: ChannelType? = null,

    val webhookEnabled: Boolean = false,
    val webhookUrl: String = "",
    val webhookMethod: String = "POST",
    val webhookAuthType: WebhookAuthType = WebhookAuthType.NONE,
    val webhookApiKeyHeader: String = "X-API-Key",
    val webhookCustomHeaders: String = "",
    val webhookFormat: WebhookFormat = WebhookFormat.STANDARD_JSON,
    val webhookHmacEnabled: Boolean = false,
    val webhookVerified: Boolean = false,

    val tgEnabled: Boolean = false,
    val tgChatId: String = "",
    val tgAdminUserId: String = "",
    val tgTopicId: Int = 0,
    val tgSilent: Boolean = false,
    val tgBotUsername: String = "",
    val tgActionButtons: Boolean = true,
    val tgVerified: Boolean = false,
    val tgRemoteEnabled: Boolean = false,
    val tgPollerMode: PollerMode = PollerMode.MODE_1_WATCH,
    val tgMode1IntervalSec: Int = 5,
    val tgMode1DurationSec: Int = 120,
    val tgMode2IntervalSec: Int = 60,
    val tgLowBatThrottle: Boolean = true,
    val tgRequireAuthPin: Boolean = false,
    val tgCapRead: Boolean = true,
    val tgCapControl: Boolean = true,
    val tgCapSendSms: Boolean = true,
    val tgCapDeleteSms: Boolean = false,
    val tgCapLocation: Boolean = true,
    val tgCapWriteConfig: Boolean = false,
    val delDefaultMode: DeleteDefaultMode = DeleteDefaultMode.ASK,

    val smsFwdEnabled: Boolean = false,
    val smsFwdTargets: String = "",
    val smsFwdSimPref: SmsSimSelection = SmsSimSelection.SIM_1,
    val smsFwdFailoverAltSim: Boolean = true,
    val smsFwdVerified: Boolean = false,

    val smtpEnabled: Boolean = false,
    val smtpHost: String = "",
    val smtpPort: Int = 465,
    val smtpSecurity: SmtpSecurityMode = SmtpSecurityMode.IMPLICIT_TLS,
    val smtpAuthMode: SmtpAuthMode = SmtpAuthMode.AUTO,
    val smtpUsername: String = "",
    val smtpFromAddress: String = "",
    val smtpToAddresses: String = "",
    val smtpVerified: Boolean = false,

    val routingRules: List<RoutingRule> = defaultRules(),
    val pausedUntilWallMs: Long = 0L
) {
    fun hasAnyActiveChannel(): Boolean =
        webhookEnabled || tgEnabled || smsFwdEnabled || smtpEnabled

    fun activeChannels(): Set<ChannelType> {
        val set = LinkedHashSet<ChannelType>(4)
        if (webhookEnabled && webhookUrl.isNotBlank()) set.add(ChannelType.WEBHOOK)
        if (tgEnabled && tgChatId.isNotBlank()) set.add(ChannelType.TELEGRAM)
        if (smsFwdEnabled && smsFwdTargets.isNotBlank()) set.add(ChannelType.SMS)
        if (smtpEnabled && smtpHost.isNotBlank() && smtpToAddresses.isNotBlank()) set.add(ChannelType.SMTP)
        return set
    }

    companion object {
        fun defaultRules(): List<RoutingRule> = listOf(
            RoutingRule(
                id = "catch_all",
                name = "Catch-All Forward",
                enabled = true,
                senderFilter = "*",
                keywordFilter = "",
                simFilter = 0,
                targetChannels = emptySet(), // empty = all active channels
                priorityOverride = null,
                quietHoursBypassOtp = true,
                maskRegex = ""
            )
        )
    }
}
