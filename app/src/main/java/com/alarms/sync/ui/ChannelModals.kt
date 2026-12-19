package com.alarms.sync.ui

import android.app.Activity
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.alarms.sync.channels.SmsUsageMonitor
import com.alarms.sync.channels.SmtpChannel
import com.alarms.sync.channels.WebhookChannel
import com.alarms.sync.core.model.*
import com.alarms.sync.core.security.SecretCache
import com.alarms.sync.core.storage.AlarmsDatabase
import com.alarms.sync.diagnostics.LifecycleNotifier
import com.alarms.sync.remote.telegram.CommandRegistry
import com.alarms.sync.remote.telegram.TelegramPollerController

object ChannelModals {

    internal fun webhookChanged(
        oldUrl: String, newUrl: String,
        oldMethod: String, newMethod: String,
        oldAuth: WebhookAuthType, newAuth: WebhookAuthType,
        oldApiHeader: String, newApiHeader: String,
        oldFormat: WebhookFormat, newFormat: WebhookFormat,
        oldHmacEnabled: Boolean, newHmacEnabled: Boolean,
        oldCustomHeaders: String, newCustomHeaders: String,
        oldToken: String, newToken: String,
        oldHmacSecret: String, newHmacSecret: String
    ): Boolean = oldUrl != newUrl || oldMethod != newMethod || oldAuth != newAuth ||
        oldApiHeader != newApiHeader || oldFormat != newFormat ||
        oldHmacEnabled != newHmacEnabled || oldCustomHeaders != newCustomHeaders ||
        oldToken != newToken || oldHmacSecret != newHmacSecret

    internal fun telegramChanged(
        oldToken: String, newToken: String,
        oldChatId: String, newChatId: String,
        oldAdminId: String, newAdminId: String,
        oldTopicId: Int, newTopicId: Int
    ): Boolean = oldToken != newToken || oldChatId != newChatId ||
        oldAdminId != newAdminId || oldTopicId != newTopicId

    internal fun smsChanged(
        oldTargets: String, newTargets: String,
        oldSimPref: SmsSimSelection, newSimPref: SmsSimSelection
    ): Boolean = oldTargets != newTargets || oldSimPref != newSimPref

    internal fun smtpChanged(
        oldHost: String, newHost: String,
        oldPort: Int, newPort: Int,
        oldSec: SmtpSecurityMode, newSec: SmtpSecurityMode,
        oldAuth: SmtpAuthMode, newAuth: SmtpAuthMode,
        oldUser: String, newUser: String,
        oldFrom: String, newFrom: String,
        oldTo: String, newTo: String,
        oldPass: String, newPass: String
    ): Boolean = oldHost != newHost || oldPort != newPort || oldSec != newSec ||
        oldAuth != newAuth || oldUser != newUser || oldFrom != newFrom ||
        oldTo != newTo || oldPass != newPass

    fun runInlineChannelTest(
        activity: Activity,
        channel: ChannelType,
        onResult: (ChannelResult) -> Unit
    ) {
        ThreadRegistry.netExecutor.execute {
            val db = AlarmsDatabase.getInstance(activity)
            val cfg = db.getConfigSnapshot()
            val res: ChannelResult = when (channel) {
                ChannelType.WEBHOOK -> {
                    val r = ServiceLocator.webhookChannel(activity).verifyAndTest(cfg)
                    if (r.success) db.setConfigValue(ConfigKey.WEBHOOK_VERIFIED, "true")
                    r
                }
                ChannelType.TELEGRAM -> {
                    val tg = ServiceLocator.telegramChannel(activity)
                    val bot = tg.verifyBotToken()
                    if (!bot.ok) {
                        ChannelResult(false, false, 401, 0L, 0L, 0L, bot.error)
                    } else {
                        db.setConfigValue(ConfigKey.TG_BOT_USERNAME, bot.username)
                        val r = tg.verifyAndTest(db.getConfigSnapshot())
                        if (r.success) {
                            db.setConfigValue(ConfigKey.TG_VERIFIED, "true")
                            if (cfg.tgRemoteEnabled) {
                                tg.registerBotCommands(CommandRegistry.REGISTERED_10_COMMANDS)
                            }
                            TelegramPollerController.applyConfigTransition(activity, db.getConfigSnapshot())
                        }
                        r
                    }
                }
                ChannelType.SMS -> {
                    val target = cfg.smsFwdTargets.split(',', ';').firstOrNull()?.trim().orEmpty()
                    val r = ServiceLocator.smsChannel(activity).sendDirectSms(target, "Alarms SMS-to-SMS connectivity probe.", isP0Otp = false)
                    if (r.success) db.setConfigValue(ConfigKey.SMS_FWD_VERIFIED, "true")
                    r
                }
                ChannelType.SMTP -> {
                    val r = ServiceLocator.smtpChannel(activity).verifyAuthOnly(cfg)
                    if (r.success) db.setConfigValue(ConfigKey.SMTP_VERIFIED, "true")
                    r
                }
            }
            ServiceLocator.outboxDispatcher(activity).recordChannelMetrics(db, channel, res.latencyMs, res.bytesL3L4.coerceAtLeast(res.bytesL7))
            activity.runOnUiThread { onResult(res) }
        }
    }

    fun openChannelEditor(
        activity: Activity,
        modal: ModalSheetController,
        channel: ChannelType,
        onSaved: () -> Unit
    ) {
        when (channel) {
            ChannelType.WEBHOOK -> openWebhookEditor(activity, modal, onSaved)
            ChannelType.TELEGRAM -> openTelegramEditor(activity, modal, onSaved)
            ChannelType.SMS -> openSmsEditor(activity, modal, onSaved)
            ChannelType.SMTP -> openSmtpEditor(activity, modal, onSaved)
        }
    }

    private fun openWebhookEditor(activity: Activity, modal: ModalSheetController, onSaved: () -> Unit) {
        val db = AlarmsDatabase.getInstance(activity)
        val cfg = db.getConfigSnapshot()

        lateinit var swEnabled: Switch
        lateinit var etUrl: EditText
        lateinit var etApiHeader: EditText
        lateinit var etToken: EditText
        lateinit var swHmac: Switch
        lateinit var etHmacSecret: EditText
        lateinit var etCustomHeaders: EditText
        lateinit var statusBanner: LinearLayout
        lateinit var activePalette: ThemePalette

        val initialToken = SecretCache.getSecretString(activity, SecretCache.KEY_WEBHOOK_TOKEN)
        val initialHmac = SecretCache.getSecretString(activity, SecretCache.KEY_WEBHOOK_HMAC)
        var selectedMethod = cfg.webhookMethod.ifBlank { "POST" }
        var selectedAuth = cfg.webhookAuthType
        var selectedFormat = cfg.webhookFormat

        fun collectConfig(): Pair<Map<ConfigKey, String>, Pair<String, String>> {
            val map = linkedMapOf(
                ConfigKey.WEBHOOK_ENABLED to swEnabled.isChecked.toString(),
                ConfigKey.WEBHOOK_URL to etUrl.text.toString().trim(),
                ConfigKey.WEBHOOK_METHOD to selectedMethod,
                ConfigKey.WEBHOOK_AUTH_TYPE to selectedAuth.id,
                ConfigKey.WEBHOOK_API_KEY_HEADER to etApiHeader.text.toString().trim().ifEmpty { "X-API-Key" },
                ConfigKey.WEBHOOK_FORMAT to selectedFormat.id,
                ConfigKey.WEBHOOK_HMAC_ENABLED to swHmac.isChecked.toString(),
                ConfigKey.WEBHOOK_CUSTOM_HEADERS to etCustomHeaders.text.toString().trim()
            )
            return map to (etToken.text.toString() to etHmacSecret.text.toString())
        }

        fun persist(verified: Boolean? = null, onDone: () -> Unit) {
            val (map, secrets) = collectConfig()
            val fullMap = LinkedHashMap(map)
            val endpointChanged = webhookChanged(
                cfg.webhookUrl, map[ConfigKey.WEBHOOK_URL].orEmpty(),
                cfg.webhookMethod.ifBlank { "POST" }, selectedMethod,
                cfg.webhookAuthType, selectedAuth,
                cfg.webhookApiKeyHeader, map[ConfigKey.WEBHOOK_API_KEY_HEADER].orEmpty(),
                cfg.webhookFormat, selectedFormat,
                cfg.webhookHmacEnabled, swHmac.isChecked,
                cfg.webhookCustomHeaders, map[ConfigKey.WEBHOOK_CUSTOM_HEADERS].orEmpty(),
                initialToken, secrets.first,
                initialHmac, secrets.second
            )
            if (verified != null) {
                fullMap[ConfigKey.WEBHOOK_VERIFIED] = verified.toString()
            } else if (endpointChanged) {
                fullMap[ConfigKey.WEBHOOK_VERIFIED] = "false"
            }
            ThreadRegistry.dbWriter.execute {
                SecretCache.putSecret(activity, SecretCache.KEY_WEBHOOK_TOKEN, secrets.first)
                SecretCache.putSecret(activity, SecretCache.KEY_WEBHOOK_HMAC, secrets.second)
                db.updateConfig(fullMap)
                LifecycleNotifier.notifyConfigChanged(activity, "Webhook updated")
                activity.runOnUiThread { onDone() }
            }
        }

        modal.openSheet(
            title = "Webhook / REST API",
            primaryLabel = "Save",
            secondaryLabel = "Test Probe",
            onPrimary = {
                persist {
                    modal.close()
                    onSaved()
                    Toast.makeText(activity, "Webhook saved", Toast.LENGTH_SHORT).show()
                }
            },
            onSecondary = {
                UiHelpers.updateStatusBanner(statusBanner, activePalette, "Testing HTTPS / LAN delivery…", StatusTone.INFO)
                persist {
                    ThreadRegistry.netExecutor.execute {
                        val latest = db.getConfigSnapshot()
                        val res = ServiceLocator.webhookChannel(activity).verifyAndTest(latest)
                        if (res.success) db.setConfigValue(ConfigKey.WEBHOOK_VERIFIED, "true")
                        ServiceLocator.outboxDispatcher(activity).recordChannelMetrics(db, ChannelType.WEBHOOK, res.latencyMs, res.bytesL3L4.coerceAtLeast(res.bytesL7))
                        activity.runOnUiThread {
                            if (res.success) {
                                UiHelpers.updateStatusBanner(statusBanner, activePalette, "Verified  •  ${res.latencyMs}ms  •  ${res.bytesL3L4}B", StatusTone.OK)
                            } else {
                                UiHelpers.updateStatusBanner(statusBanner, activePalette, res.message, StatusTone.ERROR)
                            }
                            onSaved()
                        }
                    }
                }
            }
        ) { container, palette ->
            activePalette = palette

            // Status Banner
            statusBanner = UiHelpers.makeStatusBanner(
                activity, palette,
                if (cfg.webhookVerified) "Endpoint verified and ready" else "Save or tap Test Probe to verify endpoint",
                if (cfg.webhookVerified) StatusTone.OK else StatusTone.INFO
            )
            container.addView(statusBanner)

            // Card 1: Endpoint & Payload
            val connCard = UiHelpers.makeCard(activity, palette)
            val (swRow, sw) = UiHelpers.makeSwitchRow(activity, palette, "Enable Webhook Forwarding", "JSON / Micro-JSON over HTTPS or LAN", cfg.webhookEnabled)
            swEnabled = sw
            connCard.addView(swRow)
            connCard.addView(UiHelpers.makeDivider(activity, palette, 4))

            connCard.addView(UiHelpers.makeLabel(activity, palette, "Quick Presets"))
            val presetRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            val scroll = HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false
                addView(presetRow)
            }
            UiHelpers.applyHorizontalGestureExclusion(scroll)
            val chips = ArrayList<View>()
            for ((name, url) in WebhookChannel.PRESETS) {
                val c = UiHelpers.makeChip(activity, palette, name, false) {
                    etUrl.setText(url)
                }
                presetRow.addView(c)
                chips.add(c)
            }
            connCard.addView(scroll)
            UiHelpers.expandCompactChipsTouchTargets(presetRow, chips)

            connCard.addView(UiHelpers.makeLabel(activity, palette, "Endpoint URL"))
            etUrl = UiHelpers.makeInput(activity, palette, "https://example.com/sms", cfg.webhookUrl)
            connCard.addView(etUrl)

            connCard.addView(UiHelpers.makeLabel(activity, palette, "HTTP Method & Payload Format"))
            val optRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            lateinit var btnPost: TextView
            lateinit var btnPut: TextView
            lateinit var btnStd: TextView
            lateinit var btnMicro: TextView
            fun refreshWebhookOptChips() {
                UiHelpers.styleChip(activity, palette, btnPost, selectedMethod == "POST")
                UiHelpers.styleChip(activity, palette, btnPut, selectedMethod == "PUT")
                UiHelpers.styleChip(activity, palette, btnStd, selectedFormat == WebhookFormat.STANDARD_JSON)
                UiHelpers.styleChip(activity, palette, btnMicro, selectedFormat == WebhookFormat.MICRO_JSON)
            }
            btnPost = UiHelpers.makeChip(activity, palette, "POST", selectedMethod == "POST") {
                selectedMethod = "POST"; refreshWebhookOptChips()
            }
            btnPut = UiHelpers.makeChip(activity, palette, "PUT", selectedMethod == "PUT") {
                selectedMethod = "PUT"; refreshWebhookOptChips()
            }
            btnStd = UiHelpers.makeChip(activity, palette, "Standard JSON", selectedFormat == WebhookFormat.STANDARD_JSON) {
                selectedFormat = WebhookFormat.STANDARD_JSON; refreshWebhookOptChips()
            }
            btnMicro = UiHelpers.makeChip(activity, palette, "Micro JSON", selectedFormat == WebhookFormat.MICRO_JSON) {
                selectedFormat = WebhookFormat.MICRO_JSON; refreshWebhookOptChips()
            }
            listOf(btnPost, btnPut, btnStd, btnMicro).forEach { optRow.addView(it) }
            val optScroll = HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false
                addView(optRow)
            }
            connCard.addView(optScroll)
            UiHelpers.expandCompactChipsTouchTargets(optRow, listOf(btnPost, btnPut, btnStd, btnMicro))
            container.addView(connCard)

            // Card 2: Authentication (with progressive disclosure)
            val authCard = UiHelpers.makeCard(activity, palette)
            authCard.addView(UiHelpers.makeCardTitle(activity, palette, "Authentication"))
            val authRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            val authScroll = HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false
                addView(authRow)
            }
            val authTypes = WebhookAuthType.values()
            val authChips = ArrayList<TextView>(authTypes.size)

            val apiHeaderGroup = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            apiHeaderGroup.addView(UiHelpers.makeLabel(activity, palette, "API Key Header Name"))
            etApiHeader = UiHelpers.makeInput(activity, palette, "X-API-Key", cfg.webhookApiKeyHeader)
            apiHeaderGroup.addView(etApiHeader)

            val tokenGroup = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            tokenGroup.addView(UiHelpers.makeLabel(activity, palette, "Auth Token / Secret"))
            val (tokRow, tokEt) = UiHelpers.makeSecretPasteRow(activity, palette, "Bearer / API key / user:pass", initialToken)
            etToken = tokEt
            tokenGroup.addView(tokRow)

            fun updateAuthVisibility() {
                apiHeaderGroup.visibility = if (selectedAuth == WebhookAuthType.API_KEY) View.VISIBLE else View.GONE
                tokenGroup.visibility = if (selectedAuth != WebhookAuthType.NONE) View.VISIBLE else View.GONE
            }

            for (t in authTypes) {
                val chip = UiHelpers.makeChip(activity, palette, t.label, selectedAuth == t) {
                    selectedAuth = t
                    for (i in authTypes.indices) {
                        UiHelpers.styleChip(activity, palette, authChips[i], authTypes[i] == selectedAuth)
                    }
                    updateAuthVisibility()
                }
                authChips.add(chip)
                authRow.addView(chip)
            }
            authCard.addView(authScroll)
            UiHelpers.expandCompactChipsTouchTargets(authRow, authChips)
            authCard.addView(apiHeaderGroup)
            authCard.addView(tokenGroup)
            updateAuthVisibility()
            container.addView(authCard)

            // Card 3: Signing & Custom Headers (with progressive disclosure)
            val secCard = UiHelpers.makeCard(activity, palette)
            secCard.addView(UiHelpers.makeCardTitle(activity, palette, "Signing & Headers"))
            val (hRow, hSw) = UiHelpers.makeSwitchRow(activity, palette, "HMAC-SHA256 Request Signing", "Adds X-Timestamp & X-Signature headers", cfg.webhookHmacEnabled)
            swHmac = hSw
            secCard.addView(hRow)

            val hmacSecretGroup = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            hmacSecretGroup.addView(UiHelpers.makeLabel(activity, palette, "HMAC Signing Secret"))
            val (hmRow, hmEt) = UiHelpers.makeSecretPasteRow(activity, palette, "HMAC secret key", initialHmac)
            etHmacSecret = hmEt
            hmacSecretGroup.addView(hmRow)
            hmacSecretGroup.visibility = if (cfg.webhookHmacEnabled) View.VISIBLE else View.GONE
            swHmac.setOnCheckedChangeListener { _, checked ->
                hmacSecretGroup.visibility = if (checked) View.VISIBLE else View.GONE
            }
            secCard.addView(hmacSecretGroup)

            secCard.addView(UiHelpers.makeLabel(activity, palette, "Custom Headers (Key: Value per line)"))
            etCustomHeaders = UiHelpers.makeInput(activity, palette, "X-Env: prod", cfg.webhookCustomHeaders, multiline = true)
            secCard.addView(etCustomHeaders)
            container.addView(secCard)
        }
    }

    private fun openTelegramEditor(activity: Activity, modal: ModalSheetController, onSaved: () -> Unit) {
        val db = AlarmsDatabase.getInstance(activity)
        val cfg = db.getConfigSnapshot()

        lateinit var swEnabled: Switch
        lateinit var etToken: EditText
        lateinit var etChatId: EditText
        lateinit var etAdminId: EditText
        lateinit var etTopicId: EditText
        lateinit var swSilent: Switch
        lateinit var swButtons: Switch
        lateinit var swRemote: Switch
        lateinit var statusBanner: LinearLayout
        lateinit var activePalette: ThemePalette

        val initialToken = SecretCache.getSecretString(activity, SecretCache.KEY_TG_BOT_TOKEN)
        var verifiedUsername = cfg.tgBotUsername

        fun saveAll(verified: Boolean?, onDone: () -> Unit) {
            val token = etToken.text.toString().trim()
            val chat = etChatId.text.toString().trim()
            val admin = etAdminId.text.toString().trim().ifEmpty { chat }
            val topic = etTopicId.text.toString().trim().toIntOrNull() ?: 0
            val map = linkedMapOf(
                ConfigKey.TG_ENABLED to swEnabled.isChecked.toString(),
                ConfigKey.TG_CHAT_ID to chat,
                ConfigKey.TG_ADMIN_USER_ID to admin,
                ConfigKey.TG_TOPIC_ID to topic.toString(),
                ConfigKey.TG_SILENT to swSilent.isChecked.toString(),
                ConfigKey.TG_ACTION_BUTTONS to swButtons.isChecked.toString(),
                ConfigKey.TG_REMOTE_ENABLED to swRemote.isChecked.toString(),
                ConfigKey.TG_BOT_USERNAME to verifiedUsername
            )
            val credChanged = telegramChanged(
                initialToken, token,
                cfg.tgChatId, chat,
                cfg.tgAdminUserId, admin,
                cfg.tgTopicId, topic
            )
            if (verified != null) {
                map[ConfigKey.TG_VERIFIED] = verified.toString()
            } else if (credChanged) {
                map[ConfigKey.TG_VERIFIED] = "false"
            }

            ThreadRegistry.dbWriter.execute {
                SecretCache.putSecret(activity, SecretCache.KEY_TG_BOT_TOKEN, token)
                TelegramPollerController.clearConflictFlag()
                db.updateConfig(map)
                val nextCfg = db.getConfigSnapshot()
                TelegramPollerController.applyConfigTransition(activity, nextCfg)
                LifecycleNotifier.notifyConfigChanged(activity, "Telegram updated")
                activity.runOnUiThread { onDone() }
            }
        }

        modal.openSheet(
            title = "Telegram Bot API",
            primaryLabel = "Save",
            secondaryLabel = "Verify & Test",
            onPrimary = {
                saveAll(null) {
                    modal.close()
                    onSaved()
                    Toast.makeText(activity, "Telegram settings saved", Toast.LENGTH_SHORT).show()
                }
            },
            onSecondary = {
                UiHelpers.updateStatusBanner(statusBanner, activePalette, "Verifying Bot Token & sending probe…", StatusTone.INFO)
                saveAll(null) {
                    ThreadRegistry.netExecutor.execute {
                        val tg = ServiceLocator.telegramChannel(activity)
                        val bot = tg.verifyBotToken()
                        if (!bot.ok) {
                            activity.runOnUiThread {
                                UiHelpers.updateStatusBanner(statusBanner, activePalette, bot.error, StatusTone.ERROR)
                            }
                            return@execute
                        }
                        verifiedUsername = bot.username
                        db.setConfigValue(ConfigKey.TG_BOT_USERNAME, bot.username)
                        val latest = db.getConfigSnapshot()
                        val testRes = tg.verifyAndTest(latest)
                        if (testRes.success) {
                            db.setConfigValue(ConfigKey.TG_VERIFIED, "true")
                            if (latest.tgRemoteEnabled) {
                                tg.registerBotCommands(CommandRegistry.REGISTERED_10_COMMANDS)
                            }
                            TelegramPollerController.applyConfigTransition(activity, db.getConfigSnapshot())
                        }
                        ServiceLocator.outboxDispatcher(activity).recordChannelMetrics(db, ChannelType.TELEGRAM, testRes.latencyMs, testRes.bytesL3L4.coerceAtLeast(testRes.bytesL7))
                        activity.runOnUiThread {
                            if (testRes.success) {
                                UiHelpers.updateStatusBanner(statusBanner, activePalette, "@${bot.username} verified  •  ${testRes.latencyMs}ms", StatusTone.OK)
                            } else {
                                UiHelpers.updateStatusBanner(statusBanner, activePalette, "Bot @${bot.username} OK, send failed: ${testRes.message}", StatusTone.ERROR)
                            }
                            onSaved()
                        }
                    }
                }
            }
        ) { container, palette ->
            activePalette = palette

            statusBanner = UiHelpers.makeStatusBanner(
                activity, palette,
                if (cfg.tgVerified) "Verified bot: @${cfg.tgBotUsername}" else "Enter Bot Token & tap Verify & Test",
                if (cfg.tgVerified) StatusTone.OK else StatusTone.INFO
            )
            container.addView(statusBanner)

            // Card 1: Bot & Chat Identity
            val idCard = UiHelpers.makeCard(activity, palette)
            val (enRow, enSw) = UiHelpers.makeSwitchRow(activity, palette, "Enable Telegram Forwarding", "HTML + OTP inline copy buttons", cfg.tgEnabled)
            swEnabled = enSw
            idCard.addView(enRow)
            idCard.addView(UiHelpers.makeDivider(activity, palette, 4))

            idCard.addView(UiHelpers.makeLabel(activity, palette, "Bot Token (from @BotFather)"))
            val (tokRow, tokEt) = UiHelpers.makeSecretPasteRow(activity, palette, "123456:ABC-DEF…", initialToken)
            etToken = tokEt
            idCard.addView(tokRow)

            idCard.addView(UiHelpers.makeActionButton(activity, palette, "Auto-Detect Chat & Admin ID", primary = false) {
                val tok = etToken.text.toString().trim()
                if (tok.isEmpty()) {
                    Toast.makeText(activity, "Enter Bot Token first", Toast.LENGTH_SHORT).show()
                    return@makeActionButton
                }
                UiHelpers.updateStatusBanner(statusBanner, activePalette, "Checking recent bot messages via getUpdates…", StatusTone.INFO)
                ThreadRegistry.netExecutor.execute {
                    val detected = ServiceLocator.telegramChannel(activity).autoDetectChatId(tok)
                    activity.runOnUiThread {
                        if (detected != null) {
                            etChatId.setText(detected.chatId)
                            etAdminId.setText(detected.adminUserId)
                            UiHelpers.updateStatusBanner(statusBanner, activePalette, "Detected ${detected.label}", StatusTone.OK)
                        } else {
                            UiHelpers.updateStatusBanner(statusBanner, activePalette, "No recent messages. Send /start to your bot and try again.", StatusTone.WARN)
                        }
                    }
                }
            })

            idCard.addView(UiHelpers.makeLabel(activity, palette, "Target Chat / Group ID"))
            etChatId = UiHelpers.makeInput(activity, palette, "e.g. 123456789 or -100…", cfg.tgChatId)
            idCard.addView(etChatId)

            idCard.addView(UiHelpers.makeLabel(activity, palette, "Authorized Admin User ID (Dual-ID Gate)"))
            etAdminId = UiHelpers.makeInput(activity, palette, "Your numeric Telegram User ID", cfg.tgAdminUserId)
            idCard.addView(etAdminId)

            idCard.addView(UiHelpers.makeLabel(activity, palette, "Forum Topic / Thread ID (optional)"))
            etTopicId = UiHelpers.makeInput(activity, palette, "0 = general chat", if (cfg.tgTopicId > 0) cfg.tgTopicId.toString() else "", isNumeric = true)
            idCard.addView(etTopicId)
            container.addView(idCard)

            // Card 2: Delivery & Remote Control
            val optCard = UiHelpers.makeCard(activity, palette)
            optCard.addView(UiHelpers.makeCardTitle(activity, palette, "Behavior & Remote Control"))
            val (sRow, sSw) = UiHelpers.makeSwitchRow(activity, palette, "Silent Notification", "Disables notification chime in Telegram", cfg.tgSilent)
            swSilent = sSw
            optCard.addView(sRow)
            val (bRow, bSw) = UiHelpers.makeSwitchRow(activity, palette, "Inline Action Buttons", "Copy OTP, Reply & Delete buttons", cfg.tgActionButtons)
            swButtons = bSw
            optCard.addView(bRow)
            val (rRow, rSw) = UiHelpers.makeSwitchRow(activity, palette, "Enable Remote Control Bot", "Polls commands & registers 10-item '/' menu", cfg.tgRemoteEnabled)
            swRemote = rSw
            optCard.addView(rRow)
            container.addView(optCard)
        }
    }

    private fun openSmsEditor(activity: Activity, modal: ModalSheetController, onSaved: () -> Unit) {
        val db = AlarmsDatabase.getInstance(activity)
        val cfg = db.getConfigSnapshot()

        lateinit var swEnabled: Switch
        lateinit var etTargets: EditText
        lateinit var swFailover: Switch
        lateinit var statusBanner: LinearLayout
        lateinit var activePalette: ThemePalette
        var simPref = cfg.smsFwdSimPref

        fun saveSms(verified: Boolean? = null, onDone: () -> Unit) {
            val targets = etTargets.text.toString().trim()
            val map = linkedMapOf(
                ConfigKey.SMS_FWD_ENABLED to swEnabled.isChecked.toString(),
                ConfigKey.SMS_FWD_TARGETS to targets,
                ConfigKey.SMS_FWD_SIM_PREF to simPref.id,
                ConfigKey.SMS_FWD_FAILOVER_ALT_SIM to swFailover.isChecked.toString()
            )
            if (verified != null) {
                map[ConfigKey.SMS_FWD_VERIFIED] = verified.toString()
            } else if (smsChanged(cfg.smsFwdTargets, targets, cfg.smsFwdSimPref, simPref)) {
                map[ConfigKey.SMS_FWD_VERIFIED] = "false"
            }
            ThreadRegistry.dbWriter.execute {
                db.updateConfig(map)
                LifecycleNotifier.notifyConfigChanged(activity, "SMS-to-SMS updated")
                activity.runOnUiThread { onDone() }
            }
        }

        modal.openSheet(
            title = "SMS-to-SMS Bridge",
            primaryLabel = "Save",
            secondaryLabel = "Send Test SMS",
            onPrimary = {
                saveSms {
                    modal.close()
                    onSaved()
                    Toast.makeText(activity, "SMS-to-SMS saved", Toast.LENGTH_SHORT).show()
                }
            },
            onSecondary = {
                UiHelpers.updateStatusBanner(statusBanner, activePalette, "Sending GSM-7 test SMS…", StatusTone.INFO)
                saveSms {
                    val target = etTargets.text.toString().split(',', ';').firstOrNull()?.trim().orEmpty()
                    ThreadRegistry.netExecutor.execute {
                        val res = ServiceLocator.smsChannel(activity).sendDirectSms(target, "Alarms SMS-to-SMS connectivity probe.", isP0Otp = false)
                        if (res.success) db.setConfigValue(ConfigKey.SMS_FWD_VERIFIED, "true")
                        ServiceLocator.outboxDispatcher(activity).recordChannelMetrics(db, ChannelType.SMS, res.latencyMs, res.bytesL3L4.coerceAtLeast(res.bytesL7))
                        activity.runOnUiThread {
                            UiHelpers.updateStatusBanner(
                                statusBanner, activePalette, res.message,
                                if (res.success) StatusTone.OK else StatusTone.ERROR
                            )
                            onSaved()
                        }
                    }
                }
            }
        ) { container, palette ->
            activePalette = palette

            statusBanner = UiHelpers.makeStatusBanner(
                activity, palette,
                if (cfg.smsFwdVerified) "SMS bridge verified (0 B data usage)" else "0 B internet relay via carrier cellular radio",
                if (cfg.smsFwdVerified) StatusTone.OK else StatusTone.INFO
            )
            container.addView(statusBanner)

            // Card 1: Visual Dual-SIM Quota Meters
            val q1 = SmsUsageMonitor.getStatus(activity, 1)
            val q2 = SmsUsageMonitor.getStatus(activity, 2)
            val quotaCard = UiHelpers.makeCard(activity, palette)
            quotaCard.addView(UiHelpers.makeCardTitle(activity, palette, "Live Carrier Quota Protection"))
            quotaCard.addView(UiHelpers.makeQuotaMeterBar(activity, palette, "SIM 1  •  60s Burst", q1.segmentsLast60s, q1.maxPer60s, "  (P0 rsv ${q1.reservedForP0})"))
            quotaCard.addView(UiHelpers.makeQuotaMeterBar(activity, palette, "SIM 1  •  30m Window", q1.segmentsLast30m, q1.maxPer30m))
            quotaCard.addView(UiHelpers.makeDivider(activity, palette, 4))
            quotaCard.addView(UiHelpers.makeQuotaMeterBar(activity, palette, "SIM 2  •  60s Burst", q2.segmentsLast60s, q2.maxPer60s))
            quotaCard.addView(UiHelpers.makeQuotaMeterBar(activity, palette, "SIM 2  •  30m Window", q2.segmentsLast30m, q2.maxPer30m))
            container.addView(quotaCard)

            // Card 2: Targets & SIM Routing
            val cfgCard = UiHelpers.makeCard(activity, palette)
            val (enRow, enSw) = UiHelpers.makeSwitchRow(activity, palette, "Enable SMS-to-SMS Forwarding", "Self-loop numbers automatically blocked", cfg.smsFwdEnabled)
            swEnabled = enSw
            cfgCard.addView(enRow)
            cfgCard.addView(UiHelpers.makeDivider(activity, palette, 4))

            cfgCard.addView(UiHelpers.makeLabel(activity, palette, "Destination Phone Numbers (comma-separated)"))
            etTargets = UiHelpers.makeInput(activity, palette, "+15551234567", cfg.smsFwdTargets)
            cfgCard.addView(etTargets)

            cfgCard.addView(UiHelpers.makeLabel(activity, palette, "Outgoing SIM Selection"))
            val simRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            val simSelections = SmsSimSelection.values()
            val simChips = ArrayList<TextView>(simSelections.size)
            for (sel in simSelections) {
                val chip = UiHelpers.makeChip(activity, palette, sel.label, simPref == sel) {
                    simPref = sel
                    for (i in simSelections.indices) {
                        UiHelpers.styleChip(activity, palette, simChips[i], simSelections[i] == simPref)
                    }
                }
                simChips.add(chip)
                simRow.addView(chip)
            }
            cfgCard.addView(simRow)
            UiHelpers.expandCompactChipsTouchTargets(simRow, simChips)

            val (fRow, fSw) = UiHelpers.makeSwitchRow(activity, palette, "Auto Failover to Alternate SIM", "Uses SIM 2 if SIM 1 quota cap is reached", cfg.smsFwdFailoverAltSim)
            swFailover = fSw
            cfgCard.addView(fRow)
            container.addView(cfgCard)
        }
    }

    private fun openSmtpEditor(activity: Activity, modal: ModalSheetController, onSaved: () -> Unit) {
        val db = AlarmsDatabase.getInstance(activity)
        val cfg = db.getConfigSnapshot()

        lateinit var swEnabled: Switch
        lateinit var etHost: EditText
        lateinit var etPort: EditText
        lateinit var etUser: EditText
        lateinit var etFrom: EditText
        lateinit var etPass: EditText
        lateinit var etTo: EditText
        lateinit var statusBanner: LinearLayout
        lateinit var activePalette: ThemePalette

        val initialPass = SecretCache.getSecretString(activity, SecretCache.KEY_SMTP_PASSWORD)
        var secMode = cfg.smtpSecurity
        var authMode = cfg.smtpAuthMode

        fun saveSmtp(verified: Boolean? = null, onDone: () -> Unit) {
            val host = etHost.text.toString().trim()
            val port = etPort.text.toString().trim().toIntOrNull() ?: 465
            val user = etUser.text.toString().trim()
            val from = etFrom.text.toString().trim()
            val to = etTo.text.toString().trim()
            val pass = etPass.text.toString()
            val map = linkedMapOf(
                ConfigKey.SMTP_ENABLED to swEnabled.isChecked.toString(),
                ConfigKey.SMTP_HOST to host,
                ConfigKey.SMTP_PORT to port.toString(),
                ConfigKey.SMTP_SECURITY to secMode.id,
                ConfigKey.SMTP_AUTH_MODE to authMode.id,
                ConfigKey.SMTP_USERNAME to user,
                ConfigKey.SMTP_FROM_ADDRESS to from,
                ConfigKey.SMTP_TO_ADDRESSES to to
            )
            if (verified != null) {
                map[ConfigKey.SMTP_VERIFIED] = verified.toString()
            } else if (smtpChanged(
                    cfg.smtpHost, host,
                    cfg.smtpPort, port,
                    cfg.smtpSecurity, secMode,
                    cfg.smtpAuthMode, authMode,
                    cfg.smtpUsername, user,
                    cfg.smtpFromAddress, from,
                    cfg.smtpToAddresses, to,
                    initialPass, pass
                )
            ) {
                map[ConfigKey.SMTP_VERIFIED] = "false"
            }
            ThreadRegistry.dbWriter.execute {
                SecretCache.putSecret(activity, SecretCache.KEY_SMTP_PASSWORD, pass)
                db.updateConfig(map)
                LifecycleNotifier.notifyConfigChanged(activity, "SMTP updated")
                activity.runOnUiThread { onDone() }
            }
        }

        modal.openSheet(
            title = "Universal SMTP",
            primaryLabel = "Save",
            secondaryLabel = "Test AUTH (0 Spam)",
            onPrimary = {
                saveSmtp {
                    modal.close()
                    onSaved()
                    Toast.makeText(activity, "SMTP settings saved", Toast.LENGTH_SHORT).show()
                }
            },
            onSecondary = {
                UiHelpers.updateStatusBanner(statusBanner, activePalette, "Running TLS/SNI + AUTH + RSET + QUIT probe…", StatusTone.INFO)
                saveSmtp {
                    ThreadRegistry.netExecutor.execute {
                        val res = ServiceLocator.smtpChannel(activity).verifyAuthOnly(db.getConfigSnapshot())
                        if (res.success) db.setConfigValue(ConfigKey.SMTP_VERIFIED, "true")
                        ServiceLocator.outboxDispatcher(activity).recordChannelMetrics(db, ChannelType.SMTP, res.latencyMs, res.bytesL3L4.coerceAtLeast(res.bytesL7))
                        activity.runOnUiThread {
                            if (res.success) {
                                UiHelpers.updateStatusBanner(statusBanner, activePalette, "${res.message}  •  ${res.latencyMs}ms", StatusTone.OK)
                            } else {
                                UiHelpers.updateStatusBanner(statusBanner, activePalette, res.message, StatusTone.ERROR)
                            }
                            onSaved()
                        }
                    }
                }
            }
        ) { container, palette ->
            activePalette = palette

            statusBanner = UiHelpers.makeStatusBanner(
                activity, palette,
                if (cfg.smtpVerified) "SMTP AUTH verified (0-spam probe)" else "Ready to test AUTH handshake",
                if (cfg.smtpVerified) StatusTone.OK else StatusTone.INFO
            )
            container.addView(statusBanner)

            // Card 1: Server & TLS
            val srvCard = UiHelpers.makeCard(activity, palette)
            val (enRow, enSw) = UiHelpers.makeSwitchRow(activity, palette, "Enable SMTP Email Forwarding", "Implicit TLS 465 & STARTTLS 587", cfg.smtpEnabled)
            swEnabled = enSw
            srvCard.addView(enRow)
            srvCard.addView(UiHelpers.makeDivider(activity, palette, 4))

            srvCard.addView(UiHelpers.makeLabel(activity, palette, "Provider Presets"))
            val presetRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            val scroll = HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false
                addView(presetRow)
            }
            UiHelpers.applyHorizontalGestureExclusion(scroll)
            val chips = ArrayList<View>()
            val secModes = SmtpSecurityMode.values()
            val secChips = ArrayList<TextView>(secModes.size)
            fun refreshSecChips() {
                for (i in secModes.indices) {
                    if (i < secChips.size) {
                        UiHelpers.styleChip(activity, palette, secChips[i], secModes[i] == secMode)
                    }
                }
            }

            for (preset in SmtpChannel.PRESETS) {
                val c = UiHelpers.makeChip(activity, palette, preset.name, false) {
                    if (preset.host.isNotEmpty()) etHost.setText(preset.host)
                    etPort.setText(preset.port.toString())
                    secMode = preset.security
                    refreshSecChips()
                    if (preset.notice.isNotEmpty()) {
                        UiHelpers.updateStatusBanner(statusBanner, activePalette, preset.notice, StatusTone.INFO)
                    }
                }
                presetRow.addView(c)
                chips.add(c)
            }
            srvCard.addView(scroll)
            UiHelpers.expandCompactChipsTouchTargets(presetRow, chips)

            srvCard.addView(UiHelpers.makeLabel(activity, palette, "SMTP Server Host"))
            etHost = UiHelpers.makeInput(activity, palette, "smtp.gmail.com", cfg.smtpHost)
            srvCard.addView(etHost)

            srvCard.addView(UiHelpers.makeActionButton(activity, palette, "Auto-Detect Port & TLS (465 / 587)", primary = false) {
                val h = etHost.text.toString().trim()
                if (h.isEmpty()) {
                    Toast.makeText(activity, "Enter SMTP host first", Toast.LENGTH_SHORT).show()
                    return@makeActionButton
                }
                UiHelpers.updateStatusBanner(statusBanner, activePalette, "Probing $h:465 & :587…", StatusTone.INFO)
                ThreadRegistry.netExecutor.execute {
                    val found = ServiceLocator.smtpChannel(activity).autoDetectSecurity(h)
                    activity.runOnUiThread {
                        if (found != null) {
                            etPort.setText(found.port.toString())
                            secMode = found.security
                            refreshSecChips()
                            UiHelpers.updateStatusBanner(statusBanner, activePalette, "Detected port ${found.port} (${found.security.label})", StatusTone.OK)
                        } else {
                            UiHelpers.updateStatusBanner(statusBanner, activePalette, "Could not connect to $h on 465 or 587", StatusTone.ERROR)
                        }
                    }
                }
            })

            srvCard.addView(UiHelpers.makeLabel(activity, palette, "Port & TLS Security"))
            etPort = UiHelpers.makeInput(activity, palette, "465", cfg.smtpPort.toString(), isNumeric = true)
            srvCard.addView(etPort)

            val secScroll = android.widget.HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false
                setPadding(0, UiHelpers.dp(activity, 8), 0, 0)
            }
            val secRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            for (m in secModes) {
                val chip = UiHelpers.makeChip(activity, palette, m.label, secMode == m) {
                    secMode = m
                    if (m == SmtpSecurityMode.IMPLICIT_TLS) etPort.setText("465")
                    else if (m == SmtpSecurityMode.STARTTLS) etPort.setText("587")
                    refreshSecChips()
                }
                secChips.add(chip)
                secRow.addView(chip)
            }
            secScroll.addView(secRow)
            srvCard.addView(secScroll)
            UiHelpers.expandCompactChipsTouchTargets(secRow, secChips)
            container.addView(srvCard)

            // Card 2: Credentials & Recipients
            val credCard = UiHelpers.makeCard(activity, palette)
            credCard.addView(UiHelpers.makeCardTitle(activity, palette, "Authentication & Recipients"))
            val authScroll = android.widget.HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false
            }
            val authRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            val authModes = SmtpAuthMode.values()
            val authChips = ArrayList<TextView>(authModes.size)
            val tvAuthHint = TextView(activity).apply {
                text = "Mode: ${authMode.label}"
                setTextColor(palette.textMuted)
                typeface = UiHelpers.fontUi(activity, 500)
                textSize = 11.5f
                setPadding(0, UiHelpers.dp(activity, 6), 0, UiHelpers.dp(activity, 2))
            }

            val credsGroup = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            credsGroup.addView(UiHelpers.makeLabel(activity, palette, "SMTP Auth Username"))
            etUser = UiHelpers.makeInput(activity, palette, "apikey or user@domain.com", cfg.smtpUsername)
            credsGroup.addView(etUser)
            credsGroup.addView(UiHelpers.makeLabel(activity, palette, "Password / App Password"))
            val (pRow, pEt) = UiHelpers.makeSecretPasteRow(activity, palette, "App Password", initialPass)
            etPass = pEt
            credsGroup.addView(pRow)

            for (m in authModes) {
                val chip = UiHelpers.makeChip(activity, palette, m.name, authMode == m) {
                    authMode = m
                    for (i in authModes.indices) {
                        UiHelpers.styleChip(activity, palette, authChips[i], authModes[i] == authMode)
                    }
                    tvAuthHint.text = "Mode: ${authMode.label}"
                }
                authChips.add(chip)
                authRow.addView(chip)
            }
            authScroll.addView(authRow)
            credCard.addView(authScroll)
            UiHelpers.expandCompactChipsTouchTargets(authRow, authChips)
            credCard.addView(tvAuthHint)
            credCard.addView(credsGroup)

            credCard.addView(UiHelpers.makeLabel(activity, palette, "From Address (optional if same as username)"))
            etFrom = UiHelpers.makeInput(activity, palette, "alerts@yourdomain.com", cfg.smtpFromAddress)
            credCard.addView(etFrom)

            credCard.addView(UiHelpers.makeLabel(activity, palette, "Recipient To Addresses (comma-separated)"))
            etTo = UiHelpers.makeInput(activity, palette, "ops@domain.com", cfg.smtpToAddresses)
            credCard.addView(etTo)
            container.addView(credCard)
        }
    }
}
