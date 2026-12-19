package com.alarms.sync.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import com.alarms.sync.R
import com.alarms.sync.channels.SmsUsageMonitor
import com.alarms.sync.core.model.ConfigSnapshot
import com.alarms.sync.core.model.NetworkProfileMode
import com.alarms.sync.core.model.PollerMode
import com.alarms.sync.core.model.PowerMode
import com.alarms.sync.core.security.SecretCache
import com.alarms.sync.core.storage.DeStateStore
import com.alarms.sync.engine.capture.OemSurvivalHelper
import com.alarms.sync.engine.routing.AutoDeleteManager
import com.alarms.sync.remote.telegram.TelegramPollerController
import java.util.Locale

class SettingsAdapter(
    private val context: Context,
    private var palette: ThemePalette,
    private val onActionClick: (String) -> Unit
) : BaseAdapter() {

    sealed class SettingListItem(val stableId: Long) {
        data class Header(val title: String, val id: Long) : SettingListItem(id)
        data class Row(
            val actionKey: String,
            val title: String,
            val summary: String,
            val badge: String = "",
            val muted: Boolean = false,
            val danger: Boolean = false,
            val id: Long
        ) : SettingListItem(id)
    }

    private val allItems = ArrayList<SettingListItem>(64)
    private val visibleItems = ArrayList<SettingListItem>(64)
    private var searchQuery: String = ""
    var showAdvancedTuning: Boolean = false
    private val inflater = LayoutInflater.from(context)

    fun updatePalette(newPalette: ThemePalette) {
        if (palette === newPalette) return
        palette = newPalette
        notifyDataSetChanged()
    }

    fun setPaletteSilently(newPalette: ThemePalette) {
        palette = newPalette
    }

    fun rebuild(cfg: ConfigSnapshot) {
        allItems.clear()
        var idGen = 100L
        fun addHdr(title: String) {
            allItems.add(SettingListItem.Header(title, idGen++))
        }
        fun addRow(
            key: String,
            title: String,
            summary: String,
            badge: String = "",
            muted: Boolean = false,
            danger: Boolean = false
        ) {
            allItems.add(SettingListItem.Row(key, title, summary, badge, muted, danger, idGen++))
        }

        // Group 1: Channels & Routing
        addHdr("CHANNELS & ROUTING")
        addRow(
            "device_tag",
            "Device Tag",
            "Identifies this relay in payloads & Telegram commands",
            cfg.deviceTag
        )
        addRow(
            "ch_webhook",
            "Webhook / REST API",
            if (cfg.webhookEnabled) "${cfg.webhookUrl.take(36)} • ${cfg.webhookFormat.label}" else "Disabled",
            if (cfg.webhookVerified) "OK" else if (cfg.webhookEnabled) "ON" else "OFF"
        )
        addRow(
            "ch_telegram",
            "Telegram Bot API",
            if (cfg.tgEnabled) {
                val bot = if (cfg.tgBotUsername.isNotBlank()) "@${cfg.tgBotUsername}" else "Chat ${cfg.tgChatId}"
                "$bot • ${if (cfg.tgVerified) "Verified" else "Unverified"}"
            } else "Disabled",
            if (cfg.tgVerified) "OK" else if (cfg.tgEnabled) "ON" else "OFF"
        )
        val q1 = SmsUsageMonitor.getStatus(context, 1)
        addRow(
            "ch_sms",
            "SMS-to-SMS Bridge",
            if (cfg.smsFwdEnabled) "${cfg.smsFwdTargets} • Quota ${q1.segmentsLast60s}/${q1.maxPer60s} (60s), ${q1.segmentsLast30m}/${q1.maxPer30m} (30m)" else "Disabled",
            if (cfg.smsFwdEnabled) "ON" else "OFF"
        )
        addRow(
            "ch_smtp",
            "Universal SMTP",
            if (cfg.smtpEnabled) "${cfg.smtpHost}:${cfg.smtpPort} (${cfg.smtpSecurity.label})" else "Disabled",
            if (cfg.smtpVerified) "OK" else if (cfg.smtpEnabled) "ON" else "OFF"
        )
        addRow(
            "fallback_chain",
            "Fallback Chain",
            "${cfg.fallbackTrigger.label} → ${cfg.fallbackChannel?.label ?: "None"}",
            if (cfg.fallbackChannel != null) "ON" else "OFF"
        )
        addRow(
            "quiet_mask",
            "Quiet Hours & Regex Masking",
            (if (cfg.quietHoursEnabled) "${cfg.quietStartHour}:00–${cfg.quietEndHour}:00" else "Quiet Off") +
                (if (cfg.maskRegex.isNotBlank()) " • Mask active" else ""),
            if (cfg.quietHoursEnabled) "ON" else "OFF"
        )

        // Group 2: Telegram Remote Control
        val tgReady = cfg.tgVerified && SecretCache.hasSecret(context, SecretCache.KEY_TG_BOT_TOKEN)
        addHdr("TELEGRAM REMOTE CONTROL")
        addRow(
            "tg_remote_toggle",
            "Enable Telegram Remote Control",
            if (!tgReady) "Verify Telegram Bot Token & Chat ID first"
            else if (TelegramPollerController.conflictHalted) "HALTED: HTTP 409 Bot Token Conflict"
            else "Dual-ID checked (${cfg.tgChatId} / ${cfg.tgAdminUserId})",
            if (cfg.tgRemoteEnabled) "ON" else "OFF",
            muted = !tgReady
        )
        addRow(
            "tg_poller_mode",
            "Polling Strategy",
            cfg.tgPollerMode.label,
            if (cfg.tgPollerMode == PollerMode.MODE_1_WATCH) "M1" else "M2",
            muted = !tgReady || !cfg.tgRemoteEnabled
        )
        if (cfg.tgPollerMode == PollerMode.MODE_1_WATCH) {
            addRow(
                "tg_mode1_timing",
                "Post-SMS Watch Window",
                "Poll every ${cfg.tgMode1IntervalSec}s for ${cfg.tgMode1DurationSec}s after SMS",
                "${cfg.tgMode1IntervalSec}s",
                muted = !tgReady || !cfg.tgRemoteEnabled
            )
        } else {
            addRow(
                "tg_mode2_timing",
                "Continuous Poll Interval",
                "Every ${cfg.tgMode2IntervalSec}s • Low-Battery Throttle: ${if (cfg.tgLowBatThrottle) "ON" else "OFF"}",
                "${cfg.tgMode2IntervalSec}s",
                muted = !tgReady || !cfg.tgRemoteEnabled
            )
        }
        addRow(
            "tg_caps",
            "Remote Command Capabilities",
            buildCapsSummary(cfg),
            if (cfg.tgRequireAuthPin) "PIN" else "OPEN",
            muted = !tgReady || !cfg.tgRemoteEnabled
        )
        addRow(
            "tg_cmd_manual",
            "Command Manual",
            "Searchable reference of all Telegram commands & live readiness",
            "OPEN"
        )

        // Group 3: Capture & Survival
        addHdr("CAPTURE & SURVIVAL")
        addRow(
            "power_mode",
            "Background Power Mode",
            cfg.powerMode.label,
            if (cfg.powerMode == PowerMode.ANCHOR) "ANCHOR" else "0-IDLE"
        )
        val isDefSms = AutoDeleteManager.isDefaultSmsApp(context)
        addRow(
            "auto_delete",
            "Auto-Delete Forwarded SMS",
            if (cfg.autoDeleteEnabled) {
                if (isDefSms) "Active (Deletes local + system inbox after terminal SENT)"
                else "Local wipe active (System inbox requires ROLE_SMS)"
            } else "Off (Messages retained locally)",
            if (cfg.autoDeleteEnabled) "ON" else "OFF"
        )
        addRow(
            "role_sms",
            "Default SMS App (ROLE_SMS)",
            if (isDefSms) "Alarms holds ROLE_SMS (Headless Inbox Sync + Delete)" else "Optional: Needed only to delete SMS from Android inbox",
            if (isDefSms) "HELD" else "OFF"
        )
        addRow(
            "ignore_class0",
            "Ignore Class-0 Flash SMS",
            "Drops ephemeral Flash popups before forwarding",
            if (cfg.ignoreClass0) "ON" else "OFF"
        )
        addRow(
            "sim_aliases",
            "SIM Slot Aliases",
            "SIM 1: ${cfg.sim1Alias}  |  SIM 2: ${cfg.sim2Alias}",
            "EDIT"
        )
        addRow(
            "deadman",
            "Dead Man's Switch Heartbeat",
            if (cfg.deadmanHours > 0) "Sends non-wakeup status ping every ${cfg.deadmanHours}h" else "Disabled",
            if (cfg.deadmanHours > 0) "${cfg.deadmanHours}H" else "OFF"
        )
        addRow(
            "bfu_relay",
            "Before-First-Unlock (BFU) Spool",
            "Queues encrypted SMS in DE storage until lockscreen unlock",
            if (cfg.bfuRelayMode) "ON" else "OFF"
        )
        addRow(
            "survival_battery",
            "Battery Optimization & Exact Alarms",
            "Battery Ignored: ${OemSurvivalHelper.isBatteryOptimizationIgnored(context)} • Exact Alarm: ${OemSurvivalHelper.canScheduleExactAlarms(context)}",
            "FIX"
        )
        addRow(
            "survival_oem",
            "OEM Autostart & Recents Lock",
            OemSurvivalHelper.getOemRecentsLockHint(),
            "OPEN"
        )

        // Group 4: Network & Tuning
        addHdr("NETWORK & TUNING")
        addRow(
            "net_profile",
            "Network Profile",
            cfg.networkProfile.label + (if (cfg.force2gSurvival) " (2G Forced)" else ""),
            when (cfg.networkProfile) {
                NetworkProfileMode.RECOMMENDED -> "REC"
                NetworkProfileMode.ULTRA_SAVER -> "SAVE"
                NetworkProfileMode.ALWAYS_PLUGGED -> "RELAY"
                NetworkProfileMode.MANUAL_2G -> "2G"
            }
        )
        addRow(
            "toggle_advanced_tuning",
            "Advanced Tuning",
            "Retries=${cfg.maxRetries} • TTL=${cfg.globalTtlHours}h / OTP=${cfg.otpTtlMinutes}m • Dedup=${cfg.dedupWindowSec}s",
            if (showAdvancedTuning) "HIDE" else "SHOW"
        )
        if (showAdvancedTuning) {
            addRow("tune_retries", "Max Retries", "Attempts before PERMANENT_FAIL (${cfg.maxRetries})", "${cfg.maxRetries}")
            addRow("tune_ttl", "Message & OTP TTL", "Global ${cfg.globalTtlHours}h / OTP ${cfg.otpTtlMinutes}m", "EDIT")
            addRow("tune_dedup", "Dedup Window", "Rolling ±${cfg.dedupWindowSec}s SMSC-clamped hash guard", "${cfg.dedupWindowSec}s")
            addRow("tune_otp_pin", "OTP Priority Pinning", "P0 LIFO preemption over P1/P2 traffic", if (cfg.otpPinningEnabled) "ON" else "OFF")
        }
        addRow(
            "lifecycle_notices",
            "Lifecycle & Boot Notices",
            "Remote notices: ${if (cfg.lifecycleNoticesEnabled) "ON" else "OFF"} • SMS Boot Notice: ${if (cfg.smsLifecycleEnabled) "ON" else "OFF"}",
            if (cfg.lifecycleNoticesEnabled) "ON" else "OFF"
        )

        // Group 5: Security, Backup & Maintenance
        addHdr("SECURITY, BACKUP & MAINTENANCE")
        addRow("change_pin", "Change Offline PIN", "Update 4–8 digit local lockscreen keypad PIN", "SET")
        addRow(
            "pin_autolock",
            "PIN Auto-Lock & Biometric",
            "Timeout: ${cfg.pinAutoLockSec}s • Biometric: ${if (cfg.biometricEnabled) "ON" else "OFF"}",
            "EDIT"
        )
        addRow(
            "hide_recents",
            "Hide from Recents Task Switcher",
            "Sets ActivityManager.AppTask.setExcludeFromRecents",
            if (cfg.hideFromRecents) "ON" else "OFF"
        )
        addRow(
            "theme_mode",
            "Appearance Theme",
            cfg.themeMode.label,
            cfg.themeMode.id.uppercase(Locale.ROOT)
        )
        addRow("backup_export", "Export Encrypted Config (.almbak)", "AES-256-GCM PBKDF2 portable fleet backup", "EXPORT")
        addRow("backup_import", "Import Encrypted Config (.almbak)", "Restore settings & optional device clone", "IMPORT")
        addRow("run_e2e", "Run Full 10-Phase E2E Test", "Self-cleaning end-to-end health & channel probe", "RUN")
        addRow("sideload_checklist", "Sideload / Trust & Play Policy", "Permissions, battery, restricted settings & policy checklist", "VIEW")
        addRow(
            "pause_toggle",
            if (cfg.pausedUntilWallMs > System.currentTimeMillis()) "Resume Forwarding" else "Pause Forwarding",
            if (cfg.pausedUntilWallMs > System.currentTimeMillis()) "Paused temporarily" else "Pause for 10m, 1h, or indefinitely",
            if (cfg.pausedUntilWallMs > System.currentTimeMillis()) "RESUME" else "PAUSE"
        )
        addRow(
            "safe_raw_reset",
            "Safe Raw / Quarantine Status",
            if (DeStateStore.isSafeRawMode(context)) "Active after crash threshold — tap to clear" else "Normal processing active",
            if (DeStateStore.isSafeRawMode(context)) "CLEAR" else "OK"
        )
        addRow(
            "reset_all_messages",
            "Reset All Messages & Logs",
            "Wipes messages, outbox, dedup & logs (preserves config & PIN)",
            "WIPE",
            danger = true
        )
        addRow(
            "full_shutdown",
            "Full Stealth Shutdown",
            "Stops Anchor, disables background receivers, zeroes RAM secrets",
            "STOP",
            danger = true
        )

        applyFilter(searchQuery)
    }

    fun applyFilter(query: String) {
        searchQuery = query.trim()
        visibleItems.clear()
        if (searchQuery.isEmpty()) {
            visibleItems.addAll(allItems)
        } else {
            var pendingHeader: SettingListItem.Header? = null
            for (item in allItems) {
                when (item) {
                    is SettingListItem.Header -> pendingHeader = item
                    is SettingListItem.Row -> {
                        val hit = item.title.contains(searchQuery, ignoreCase = true) ||
                            item.summary.contains(searchQuery, ignoreCase = true) ||
                            item.actionKey.contains(searchQuery, ignoreCase = true)
                        if (hit) {
                            pendingHeader?.let {
                                visibleItems.add(it)
                                pendingHeader = null
                            }
                            visibleItems.add(item)
                        }
                    }
                }
            }
        }
        notifyDataSetChanged()
    }

    private fun buildCapsSummary(cfg: ConfigSnapshot): String {
        val enabled = ArrayList<String>()
        if (cfg.tgCapRead) enabled.add("Read")
        if (cfg.tgCapControl) enabled.add("Ctrl")
        if (cfg.tgCapSendSms) enabled.add("SMS")
        if (cfg.tgCapDeleteSms) enabled.add("Del")
        if (cfg.tgCapLocation) enabled.add("GPS")
        if (cfg.tgCapWriteConfig) enabled.add("Cfg")
        return if (enabled.isEmpty()) "None enabled" else enabled.joinToString(" • ")
    }

    private fun iconSpecForKey(key: String, danger: Boolean, muted: Boolean): Triple<Int, Int, Int> {
        if (muted) return Triple(R.drawable.ic_sliders, palette.textMuted, palette.sheet)
        if (danger) return Triple(if (key == "full_shutdown") R.drawable.ic_lock else R.drawable.ic_trash, palette.accentCrimsonText, palette.accentCrimsonDim)
        return when (key) {
            "device_tag" -> Triple(R.drawable.ic_radio, palette.accentBlueText, palette.accentBlueDim)
            "ch_webhook" -> Triple(R.drawable.ic_webhook, palette.accentBlueText, palette.accentBlueDim)
            "ch_telegram", "tg_remote_toggle", "tg_poller_mode", "tg_mode1_timing", "tg_mode2_timing", "tg_caps" ->
                Triple(R.drawable.ic_telegram, palette.accentCyan, palette.accentCyanDim)
            "tg_cmd_manual" -> Triple(R.drawable.ic_nav_logs, palette.accentCyan, palette.accentCyanDim)
            "ch_sms", "role_sms", "sim_aliases" -> Triple(R.drawable.ic_sms_bridge, palette.accentEmeraldText, palette.accentEmeraldDim)
            "ch_smtp" -> Triple(R.drawable.ic_smtp_mail, palette.accentViolet, palette.accentVioletDim)
            "fallback_chain" -> Triple(R.drawable.ic_nav_routing, palette.accentAmberText, palette.accentAmberDim)
            "quiet_mask", "ignore_class0", "auto_delete" -> Triple(R.drawable.ic_sliders, palette.accentBlueText, palette.accentBlueDim)
            "power_mode", "survival_battery", "survival_oem", "deadman" ->
                Triple(R.drawable.ic_battery, palette.accentEmeraldText, palette.accentEmeraldDim)
            "bfu_relay", "change_pin", "pin_autolock" ->
                Triple(R.drawable.ic_key, palette.accentAmberText, palette.accentAmberDim)
            "hide_recents", "sideload_checklist" ->
                Triple(R.drawable.ic_eye, palette.accentViolet, palette.accentVioletDim)
            "theme_mode" -> Triple(R.drawable.ic_palette, palette.accentViolet, palette.accentVioletDim)
            "backup_export", "backup_import" -> Triple(R.drawable.ic_database, palette.accentBlueText, palette.accentBlueDim)
            "run_e2e" -> Triple(R.drawable.ic_bolt, palette.accentAmberText, palette.accentAmberDim)
            "net_profile", "lifecycle_notices" -> Triple(R.drawable.ic_radio, palette.accentCyan, palette.accentCyanDim)
            "safe_raw_reset" -> Triple(R.drawable.ic_shield_lock, palette.accentEmeraldText, palette.accentEmeraldDim)
            "pause_toggle" -> Triple(R.drawable.ic_warning, palette.accentAmberText, palette.accentAmberDim)
            else -> Triple(R.drawable.ic_sliders, palette.accentBlueText, palette.accentBlueDim)
        }
    }

    override fun getViewTypeCount(): Int = 2

    override fun getItemViewType(position: Int): Int =
        if (visibleItems[position] is SettingListItem.Header) 0 else 1

    override fun getCount(): Int = visibleItems.size

    override fun getItem(position: Int): SettingListItem = visibleItems[position]

    override fun getItemId(position: Int): Long = visibleItems[position].stableId

    override fun hasStableIds(): Boolean = true

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val item = visibleItems[position]
        return when (item) {
            is SettingListItem.Header -> {
                val tv: TextView
                if (convertView == null) {
                    tv = inflater.inflate(R.layout.item_setting_header, parent, false) as TextView
                    tv.typeface = UiHelpers.fontUi(context, 700)
                } else {
                    tv = convertView as TextView
                }
                if (tv.tag !== palette) {
                    tv.tag = palette
                    tv.setTextColor(palette.accentBlueText)
                }
                if (tv.text != item.title) {
                    tv.text = item.title
                }
                tv
            }
            is SettingListItem.Row -> {
                val view: View
                val holder: RowHolder
                if (convertView == null) {
                    view = inflater.inflate(R.layout.item_setting_row, parent, false)
                    val newHolder = RowHolder(
                        card = view.findViewById(R.id.card_setting_row),
                        iconContainer = view.findViewById(R.id.fl_setting_icon),
                        icon = view.findViewById(R.id.iv_setting_icon),
                        title = view.findViewById(R.id.tv_setting_title),
                        summary = view.findViewById(R.id.tv_setting_summary),
                        badge = view.findViewById(R.id.tv_setting_badge),
                        chevron = view.findViewById(R.id.iv_setting_chevron)
                    )
                    newHolder.title.typeface = UiHelpers.fontUi(context, 600)
                    newHolder.summary.typeface = UiHelpers.fontUi(context, 400)
                    newHolder.badge.typeface = UiHelpers.fontMono(context, 700)
                    newHolder.card.setOnClickListener {
                        val key = newHolder.boundActionKey
                        if (key.isNotEmpty()) onActionClick(key)
                    }
                    view.tag = newHolder
                    holder = newHolder
                } else {
                    view = convertView
                    holder = view.tag as RowHolder
                }

                holder.boundActionKey = item.actionKey
                if (holder.boundPalette !== palette) {
                    holder.boundPalette = palette
                    holder.card.background = UiHelpers.makeRippleCardDrawable(context, palette, 14)
                    holder.chevron.imageTintList = UiHelpers.cachedColorStateList(palette.textMuted)
                    holder.boundBadgeTone = -1
                    holder.boundIconBg = 0
                }
                if (holder.boundTitle != item.title) {
                    holder.boundTitle = item.title
                    holder.title.text = item.title
                }
                if (holder.boundSummary != item.summary) {
                    holder.boundSummary = item.summary
                    holder.summary.text = item.summary
                }
                if (holder.boundBadge != item.badge) {
                    holder.boundBadge = item.badge
                    holder.badge.text = item.badge
                }

                val (iconRes, iconTint, iconBg) = iconSpecForKey(item.actionKey, item.danger, item.muted)
                if (holder.boundIconRes != iconRes) {
                    holder.boundIconRes = iconRes
                    holder.icon.setImageResource(iconRes)
                }
                if (holder.boundIconTint != iconTint) {
                    holder.boundIconTint = iconTint
                    holder.icon.imageTintList = UiHelpers.cachedColorStateList(iconTint)
                }
                if (holder.boundIconBg != iconBg) {
                    holder.boundIconBg = iconBg
                    val existing = holder.iconBgDrawable
                    if (existing != null) {
                        existing.setColor(iconBg)
                    } else {
                        val created = GradientDrawable().apply {
                            shape = GradientDrawable.RECTANGLE
                            setColor(iconBg)
                            cornerRadius = UiHelpers.dp(context, 10).toFloat()
                        }
                        holder.iconBgDrawable = created
                        holder.iconContainer.background = created
                    }
                }

                val badgeTone = when {
                    item.muted -> 0
                    item.danger -> 1
                    item.badge == "OK" || item.badge == "HELD" || item.badge == "ON" -> 2
                    item.badge == "OFF" -> 3
                    else -> 4
                }
                if (holder.boundBadgeTone != badgeTone) {
                    holder.boundBadgeTone = badgeTone
                    val titleCol: Int
                    val sumCol: Int
                    val bTextCol: Int
                    val bFill: Int
                    val bStroke: Int
                    when (badgeTone) {
                        0 -> {
                            titleCol = palette.textMuted; sumCol = palette.textMuted
                            bTextCol = palette.textMuted; bFill = palette.sheet; bStroke = palette.border
                        }
                        1 -> {
                            titleCol = palette.accentCrimsonText; sumCol = palette.textSecondary
                            bTextCol = palette.accentCrimsonText; bFill = palette.accentCrimsonDim; bStroke = palette.accentCrimsonBorder
                        }
                        2 -> {
                            titleCol = palette.textPrimary; sumCol = palette.textSecondary
                            bTextCol = palette.accentEmeraldText; bFill = palette.accentEmeraldDim; bStroke = palette.accentEmeraldBorder
                        }
                        3 -> {
                            titleCol = palette.textPrimary; sumCol = palette.textSecondary
                            bTextCol = palette.textMuted; bFill = palette.sheet; bStroke = palette.border
                        }
                        else -> {
                            titleCol = palette.textPrimary; sumCol = palette.textSecondary
                            bTextCol = palette.accentBlueText; bFill = palette.accentBlueDim; bStroke = palette.accentBlueBorder
                        }
                    }
                    holder.title.setTextColor(titleCol)
                    holder.summary.setTextColor(sumCol)
                    holder.badge.setTextColor(bTextCol)
                    val existingPill = holder.badgeDrawable
                    if (existingPill != null) {
                        existingPill.setColor(bFill)
                        existingPill.setStroke(UiHelpers.dp(context, 1), bStroke)
                    } else {
                        val created = GradientDrawable().apply {
                            shape = GradientDrawable.RECTANGLE
                            setColor(bFill)
                            setStroke(UiHelpers.dp(context, 1), bStroke)
                            cornerRadius = UiHelpers.dp(context, 999).toFloat()
                        }
                        holder.badgeDrawable = created
                        holder.badge.background = created
                    }
                }
                view
            }
        }
    }

    private class RowHolder(
        val card: View,
        val iconContainer: FrameLayout,
        val icon: ImageView,
        val title: TextView,
        val summary: TextView,
        val badge: TextView,
        val chevron: ImageView,
        var boundActionKey: String = "",
        var boundPalette: ThemePalette? = null,
        var boundIconRes: Int = 0,
        var boundIconTint: Int = 0,
        var boundIconBg: Int = 0,
        var boundBadgeTone: Int = -1,
        var boundTitle: String = "",
        var boundSummary: String = "",
        var boundBadge: String = "",
        var iconBgDrawable: GradientDrawable? = null,
        var badgeDrawable: GradientDrawable? = null
    )
}
