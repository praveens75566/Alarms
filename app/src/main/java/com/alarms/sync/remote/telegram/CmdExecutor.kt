package com.alarms.sync.remote.telegram

import android.content.Context
import android.os.SystemClock
import android.provider.Telephony
import com.alarms.sync.core.model.*
import com.alarms.sync.core.net.TelegramRateLimiter
import com.alarms.sync.core.security.PinManager
import com.alarms.sync.core.storage.AlarmsDatabase
import com.alarms.sync.core.storage.BackupManager
import com.alarms.sync.core.storage.DeStateStore
import com.alarms.sync.diagnostics.E2eTestRunner
import com.alarms.sync.diagnostics.FullShutdownManager
import com.alarms.sync.diagnostics.HealthMonitor
import com.alarms.sync.diagnostics.LifecycleNotifier
import com.alarms.sync.engine.capture.SurvivalScheduler
import com.alarms.sync.engine.routing.AutoDeleteManager
import com.alarms.sync.engine.routing.PayloadFormatter
import com.alarms.sync.engine.routing.RoutingEngine
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Serial Telegram Command Executor running exclusively on ThreadRegistry.cmdExecutor:
 * - Stale TTL (5m)
 * - Poison command quarantine (crash_count >= 2)
 * - Flood gate (> 15 cmds / 30s)
 * - Guided Input state (120s auto-expiry, aborted cleanly by any '/' command or menu tap)
 * - Destructive confirmation expiry (60s)
 * - Keyset-paginated 1KB-paced document exports with temp file shredding in finally
 */
object CmdExecutor {
    private val active = AtomicBoolean(false)
    private val kickPending = AtomicBoolean(false)
    private val authSessionUntilMonoMs = AtomicLong(0L)
    private val recentCmdWallMs = ArrayDeque<Long>()

    private data class GuidedInput(val kind: String, val refId: Long, val expiresMonoMs: Long)
    private data class ConfirmTicket(val actionKey: String, val expiresMonoMs: Long)

    @Volatile private var guidedInput: GuidedInput? = null
    private val confirmTickets = ConcurrentHashMap<String, ConfirmTicket>()

    fun kick(context: Context) {
        val appCtx = context.applicationContext ?: context
        kickPending.set(true)
        if (!active.compareAndSet(false, true)) return
        ThreadRegistry.cmdExecutor.execute {
            try {
                while (kickPending.getAndSet(false)) {
                    processQueue(appCtx)
                }
            } finally {
                active.set(false)
                if (kickPending.get()) {
                    kick(appCtx)
                }
            }
        }
    }

    private fun processQueue(context: Context) {
        val db = AlarmsDatabase.getInstance(context)
        while (true) {
            val pending = db.claimPendingCommands(20)
            if (pending.isEmpty()) break

            // Flood gate: > 15 cmds / 30s
            val nowWall = System.currentTimeMillis()
            recentCmdWallMs.addLast(nowWall)
            while (recentCmdWallMs.isNotEmpty() && nowWall - recentCmdWallMs.first() > 30_000L) {
                recentCmdWallMs.removeFirst()
            }
            if (recentCmdWallMs.size > 15) {
                db.recordFlight("CMD", "FLOOD_THROTTLE", 429, "cmds=${recentCmdWallMs.size}")
            }

            // Coalesce adjacent duplicate read-only commands
            var prevSignature = ""
            for (cmd in pending) {
                if (cmd.crashCount >= 2) {
                    db.markCommandDone(cmd.id)
                    continue
                }
                if (nowWall - cmd.acceptedAtWallMs > 5 * 60_000L) {
                    db.markCommandDone(cmd.id)
                    continue
                }
                try {
                    val upd = JSONObject(cmd.payload)
                    val sig = extractReadOnlySignature(upd)
                    if (sig != null && sig == prevSignature) {
                        db.markCommandDone(cmd.id)
                        continue
                    }
                    prevSignature = sig ?: ""
                    executeSingleUpdate(context, db, upd, cmd.acceptedAtWallMs)
                    db.markCommandDone(cmd.id)
                } catch (t: Throwable) {
                    val cnt = db.markCommandCrash(cmd.id)
                    db.recordFlight("CMD", "CRASH_QUARANTINE", 500, "cnt=$cnt ${t.javaClass.simpleName}")
                }
            }
        }
    }

    private fun extractReadOnlySignature(upd: JSONObject): String? {
        val text = upd.optJSONObject("message")?.optString("text")?.trim() ?: return null
        return if (text == "/status" || text == "/ping" || text == "/get stats" || text == "/get statics" || text == "/queue") text else null
    }

    private fun executeSingleUpdate(
        context: Context,
        db: AlarmsDatabase,
        upd: JSONObject,
        acceptedAtWallMs: Long
    ) {
        val cfg = db.getConfigSnapshot()
        val tg = ServiceLocator.telegramChannel(context)
        val cb = upd.optJSONObject("callback_query")
        if (cb != null) {
            if (cfg.tgRequireAuthPin && SystemClock.elapsedRealtime() > authSessionUntilMonoMs.get()) {
                val cbId = cb.optString("id", "")
                val chatId = cb.optJSONObject("message")?.optJSONObject("chat")?.optLong("id")?.toString() ?: cfg.tgChatId
                if (cbId.isNotEmpty()) tg.answerCallbackQuery(cbId)
                tg.sendText(chatId, "<b>[WARN]</b> Remote PIN required. Send <code>/auth &lt;pin&gt;</code>.", topicId = cfg.tgTopicId)
                return
            }
            handleCallback(context, db, cfg, tg, cb, acceptedAtWallMs)
            return
        }

        val msgObj = upd.optJSONObject("message") ?: return
        val text = msgObj.optString("text", "").trim()
        if (text.isEmpty()) return

        val chatId = msgObj.optJSONObject("chat")?.optLong("id")?.toString() ?: cfg.tgChatId
        val msgId = msgObj.optLong("message_id", 0L)
        val replyToTgMsgId = msgObj.optJSONObject("reply_to_message")?.optLong("message_id", 0L) ?: 0L

        TelegramPollerController.extendMode1WindowOnInteraction(context)

        // Check Guided Input (aborted cleanly by any '/' command)
        val curGuided = guidedInput
        if (!text.startsWith("/") && curGuided != null && SystemClock.elapsedRealtime() < curGuided.expiresMonoMs) {
            guidedInput = null
            handleGuidedInputResponse(context, db, cfg, tg, chatId, curGuided, text)
            return
        }

        // Any '/' command cancels pending Guided Input cleanly
        if (text.startsWith("/")) guidedInput = null

        // Handle multi-word commands before generic tokenizer
        val lower = text.lowercase()
        if (lower.startsWith("/auth")) {
            val pin = text.substringAfter("/auth", "").trim()
            if (msgId > 0L) tg.deleteMessageBestEffort(chatId, msgId)
            val res = PinManager.verifyPinForTelegramAuth(context, pin)
            if (res.success) {
                authSessionUntilMonoMs.set(SystemClock.elapsedRealtime() + 10 * 60_000L)
                tg.sendText(chatId, "<b>[OK]</b> Remote session unlocked for 10 min.\n<i>Tip: delete your PIN message manually if it remains visible in private chat.</i>", topicId = cfg.tgTopicId)
            } else {
                tg.sendText(chatId, "<b>[ERR]</b> Invalid PIN (lockout=${res.lockoutRemainingMs / 1000L}s).", topicId = cfg.tgTopicId)
            }
            return
        }

        if (cfg.tgRequireAuthPin && SystemClock.elapsedRealtime() > authSessionUntilMonoMs.get()) {
            tg.sendText(chatId, "<b>[WARN]</b> Remote PIN required. Send <code>/auth &lt;pin&gt;</code>.", topicId = cfg.tgTopicId)
            return
        }

        if (lower == "/delete all") {
            if (!cfg.tgCapDeleteSms) { tg.sendText(chatId, "<b>[ERR]</b> Delete SMS capability is OFF.", topicId = cfg.tgTopicId); return }
            issueConfirm(tg, chatId, cfg.tgTopicId, "del_all", "Delete All Messages", "Marks all stored messages deleted locally.")
            return
        }
        if (lower == "/reset all messages") {
            if (!cfg.tgCapDeleteSms) { tg.sendText(chatId, "<b>[ERR]</b> Delete SMS capability is OFF.", topicId = cfg.tgTopicId); return }
            issueConfirm(tg, chatId, cfg.tgTopicId, "reset_all", "Reset All Messages", "Wipes messages, outbox queue, dedup cache, and 100-log buffer. Settings & PIN preserved.")
            return
        }
        if (lower.startsWith("/get all messages")) {
            if (!cfg.tgCapRead) { tg.sendText(chatId, "<b>[ERR]</b> Read capability is OFF.", topicId = cfg.tgTopicId); return }
            handleExportMessages(context, db, cfg, tg, chatId, text)
            return
        }
        if (lower.startsWith("/get logs")) {
            if (!cfg.tgCapRead) { tg.sendText(chatId, "<b>[ERR]</b> Read capability is OFF.", topicId = cfg.tgTopicId); return }
            handleExportLogs(context, db, cfg, tg, chatId, text)
            return
        }
        if (lower.startsWith("/get device info")) {
            if (!cfg.tgCapRead) { tg.sendText(chatId, "<b>[ERR]</b> Read capability is OFF.", topicId = cfg.tgTopicId); return }
            val fresh = lower.contains("--fresh-loc")
            val info = DeviceInfoCollector.collect(context, freshLoc = fresh)
            tg.sendText(chatId, "<pre>${PayloadFormatter.escapeHtml(info)}</pre>", priority = 3, topicId = cfg.tgTopicId)
            return
        }
        if (lower.startsWith("/get location")) {
            if (!cfg.tgCapLocation) { tg.sendText(chatId, "<b>[ERR]</b> Location capability is OFF.", topicId = cfg.tgTopicId); return }
            handleLocationCommand(context, cfg, tg, chatId, text)
            return
        }
        if (lower.startsWith("/get statics") || lower.startsWith("/get stats")) {
            if (!cfg.tgCapRead) { tg.sendText(chatId, "<b>[ERR]</b> Read capability is OFF.", topicId = cfg.tgTopicId); return }
            val (html, kb) = TelegramMenuRenderer.renderStatus(context, db)
            tg.sendText(chatId, html, priority = 2, replyMarkup = kb, topicId = cfg.tgTopicId)
            return
        }
        if (lower.startsWith("/get config")) {
            if (!cfg.tgCapRead) { tg.sendText(chatId, "<b>[ERR]</b> Read capability is OFF.", topicId = cfg.tgTopicId); return }
            val section = text.substringAfter("/get config", "").trim()
            tg.sendText(chatId, "<pre>${PayloadFormatter.escapeHtml(formatSafeConfig(cfg, section))}</pre>", priority = 2, topicId = cfg.tgTopicId)
            return
        }

        val parsed = CmdHolders.parseCommand(text, cfg.tgBotUsername) ?: return
        when (parsed.command) {
            "menu" -> {
                val (html, kb) = TelegramMenuRenderer.renderHome(cfg, db.getStatsSnapshot(), HealthMonitor.inspect(context))
                tg.sendText(chatId, html, priority = 2, replyMarkup = kb, topicId = cfg.tgTopicId)
            }
            "settings" -> {
                val (html, kb) = TelegramMenuRenderer.renderSettings(cfg)
                tg.sendText(chatId, html, priority = 2, replyMarkup = kb, topicId = cfg.tgTopicId)
            }
            "status" -> {
                if (!cfg.tgCapRead) { tg.sendText(chatId, "<b>[ERR]</b> Read OFF.", topicId = cfg.tgTopicId); return }
                val (html, kb) = TelegramMenuRenderer.renderStatus(context, db)
                tg.sendText(chatId, html, priority = 2, replyMarkup = kb, topicId = cfg.tgTopicId)
            }
            "ping" -> {
                tg.sendText(chatId, "<b>[OK] PONG</b> — <code>${PayloadFormatter.escapeHtml(cfg.deviceTag)}</code> alive.", topicId = cfg.tgTopicId)
            }
            "help" -> handleHelp(cfg, tg, chatId, parsed.argsRaw)
            "send", "s1", "s2" -> {
                if (!cfg.tgCapSendSms) { tg.sendText(chatId, "<b>[ERR]</b> Send SMS capability is OFF.", topicId = cfg.tgTopicId); return }
                val simOverride = when (parsed.command) { "s1" -> 1; "s2" -> 2; else -> null }
                val num = parsed.tokens.firstOrNull() ?: ""
                val msgText = parsed.argsRaw.removePrefix(num).trim()
                if (num.isBlank() || msgText.isBlank()) {
                    tg.sendText(chatId, "<b>[ERR]</b> Usage: <code>/${parsed.command} &lt;number&gt; &lt;text&gt;</code>", topicId = cfg.tgTopicId)
                } else {
                    val res = ServiceLocator.smsChannel(context).sendDirectSms(num, msgText, simOverride, isP0Otp = false)
                    db.appendCommandAudit(0L, "/${parsed.command}", "$num -> ${res.message}", res.success)
                    val tag = if (res.success) "[OK]" else "[ERR]"
                    tg.sendText(chatId, "<b>$tag</b> ${PayloadFormatter.escapeHtml(res.message)}", topicId = cfg.tgTopicId)
                }
            }
            "r", "r1", "r2" -> {
                if (!cfg.tgCapSendSms) { tg.sendText(chatId, "<b>[ERR]</b> Send SMS capability is OFF.", topicId = cfg.tgTopicId); return }
                if (replyToTgMsgId <= 0L || parsed.argsRaw.isBlank()) {
                    tg.sendText(chatId, "<b>[ERR]</b> Swipe-reply to a forwarded SMS with <code>/${parsed.command} &lt;text&gt;</code>.", topicId = cfg.tgTopicId)
                    return
                }
                val orig = db.getInboundByTgMessageId(replyToTgMsgId)
                if (orig == null) {
                    tg.sendText(chatId, "<b>[ERR]</b> Original SMS not found for reply.", topicId = cfg.tgTopicId)
                    return
                }
                val simOverride = when (parsed.command) { "r1" -> 1; "r2" -> 2; else -> orig.simSlot }
                val res = ServiceLocator.smsChannel(context).sendDirectSms(orig.sender, parsed.argsRaw, simOverride, isP0Otp = false)
                db.appendCommandAudit(orig.refId, "/${parsed.command}", "To ${orig.sender}: ${res.message}", res.success)
                val tag = if (res.success) "[OK]" else "[ERR]"
                tg.sendText(chatId, "<b>$tag</b> Reply to <code>${PayloadFormatter.escapeHtml(orig.sender)}</code>: ${PayloadFormatter.escapeHtml(res.message)}", topicId = cfg.tgTopicId)
            }
            "del" -> {
                if (!cfg.tgCapDeleteSms) { tg.sendText(chatId, "<b>[ERR]</b> Delete SMS capability is OFF.", topicId = cfg.tgTopicId); return }
                handleDeleteCommand(context, db, cfg, tg, chatId, parsed.argsRaw, replyToTgMsgId, acceptedAtWallMs)
            }
            "messages" -> {
                if (!cfg.tgCapRead) { tg.sendText(chatId, "<b>[ERR]</b> Read OFF.", topicId = cfg.tgTopicId); return }
                handleExportMessages(context, db, cfg, tg, chatId, text)
            }
            "logs" -> {
                if (!cfg.tgCapRead) { tg.sendText(chatId, "<b>[ERR]</b> Read OFF.", topicId = cfg.tgTopicId); return }
                handleExportLogs(context, db, cfg, tg, chatId, text)
            }
            "device" -> {
                if (!cfg.tgCapRead) { tg.sendText(chatId, "<b>[ERR]</b> Read OFF.", topicId = cfg.tgTopicId); return }
                val fresh = lower.contains("--fresh-loc")
                val info = DeviceInfoCollector.collect(context, freshLoc = fresh)
                tg.sendText(chatId, "<pre>${PayloadFormatter.escapeHtml(info)}</pre>", priority = 3, topicId = cfg.tgTopicId)
            }
            "location" -> {
                if (!cfg.tgCapLocation) { tg.sendText(chatId, "<b>[ERR]</b> Location OFF.", topicId = cfg.tgTopicId); return }
                handleLocationCommand(context, cfg, tg, chatId, text)
            }
            "queue" -> {
                if (!cfg.tgCapRead) return
                val st = db.getStatsSnapshot()
                tg.sendText(chatId, "<b>[OK] QUEUE</b>\nQueued: ${st.queuedCount} | Retrying: ${st.retryCount} | Failed Total: ${st.totalFailed}", topicId = cfg.tgTopicId)
            }
            "retry" -> {
                if (!cfg.tgCapControl) return
                val n = db.enqueueRetryForFailedJobs()
                if (n > 0) ServiceLocator.outboxDispatcher(context).kickDispatch()
                tg.sendText(chatId, "<b>[OK]</b> Re-queued $n job(s).", topicId = cfg.tgTopicId)
            }
            "purge_failed" -> {
                if (!cfg.tgCapControl) return
                val n = db.purgeFailedJobs()
                tg.sendText(chatId, "<b>[OK]</b> Purged $n failed/expired job(s).", topicId = cfg.tgTopicId)
            }
            "sync" -> {
                if (!cfg.tgCapControl) return
                val hrs = parsed.tokens.firstOrNull()?.toIntOrNull()?.coerceIn(1, 168) ?: 6
                val synced = syncRecentInboxSms(context, hrs)
                tg.sendText(chatId, "<b>[OK]</b> Synced $synced missed inbox SMS (last ${hrs}h).", topicId = cfg.tgTopicId)
            }
            "pause" -> {
                if (!cfg.tgCapControl) return
                val durMs = parsed.tokens.firstOrNull()?.let { CmdHolders.parseDurationMs(it) }
                if (durMs != null) {
                    val until = System.currentTimeMillis() + durMs
                    db.setConfigValue(ConfigKey.PAUSED_UNTIL_WALL_MS, until.toString())
                    tg.sendText(chatId, "<b>[OK]</b> Forwarding paused for ${parsed.tokens.first()}.", topicId = cfg.tgTopicId)
                } else {
                    db.setConfigValue(ConfigKey.ENGINE_ENABLED, "false")
                    tg.sendText(chatId, "<b>[OK]</b> Forwarding engine paused.", topicId = cfg.tgTopicId)
                }
            }
            "resume" -> {
                if (!cfg.tgCapControl) return
                db.updateConfig(mapOf(ConfigKey.ENGINE_ENABLED to "true", ConfigKey.PAUSED_UNTIL_WALL_MS to "0"))
                ServiceLocator.outboxDispatcher(context).kickDispatch()
                LifecycleNotifier.notifyWarmup(context, "Remote Resume")
                tg.sendText(chatId, "<b>[OK]</b> Engine resumed.", topicId = cfg.tgTopicId)
            }
            "reset_cb" -> {
                if (!cfg.tgCapControl) return
                val target = parsed.tokens.firstOrNull()?.lowercase() ?: "all"
                val disp = ServiceLocator.outboxDispatcher(context)
                if (target == "all") {
                    for (c in ChannelType.values()) disp.resetCircuitBreaker(c)
                } else {
                    ChannelType.values().firstOrNull { it.id == target }?.let { disp.resetCircuitBreaker(it) }
                }
                tg.sendText(chatId, "<b>[OK]</b> Circuit breaker reset: $target", topicId = cfg.tgTopicId)
            }
            "set" -> {
                if (!cfg.tgCapWriteConfig) { tg.sendText(chatId, "<b>[ERR]</b> Write Config capability is OFF.", topicId = cfg.tgTopicId); return }
                handleSetCommand(context, db, tg, chatId, cfg.tgTopicId, parsed.tokens)
            }
            "test" -> {
                if (!cfg.tgCapControl) return
                handleTestCommand(context, cfg, tg, chatId, parsed.argsRaw)
            }
            "export_config" -> {
                if (!cfg.tgCapWriteConfig) { tg.sendText(chatId, "<b>[ERR]</b> Write Config OFF.", topicId = cfg.tgTopicId); return }
                if (msgId > 0L) tg.deleteMessageBestEffort(chatId, msgId)
                val pass = parsed.tokens.firstOrNull() ?: ""
                if (pass.length < 4) {
                    tg.sendText(chatId, "<b>[ERR]</b> Usage: <code>/export_config &lt;passphrase_min4&gt;</code>", topicId = cfg.tgTopicId)
                } else {
                    val chars = pass.toCharArray()
                    val blob = BackupManager.exportEncrypted(context, chars)
                    val safeTag = cfg.deviceTag.replace(Regex("[^A-Za-z0-9._-]"), "_")
                    tg.sendDocumentPaced(
                        chatId = chatId,
                        fileName = "alarms_${safeTag}.almbak",
                        bytes = blob,
                        mimeType = "application/octet-stream",
                        caption = "Encrypted .almbak backup (${blob.size} B). Delete your passphrase message manually if visible.",
                        topicId = cfg.tgTopicId,
                        hasPendingP0 = { db.hasPendingP0() }
                    )
                }
            }
            "full_shutdown" -> {
                if (!cfg.tgCapControl) return
                val impact = if (AutoDeleteManager.isDefaultSmsApp(context)) {
                    "Stops Anchor, all 7 survival layers & remote polling. Alarms is Default SMS App, so SmsDeliverReceiver stays enabled purely as a passive inbox writer."
                } else {
                    "Stops Anchor, all 7 survival layers, receivers & remote polling. Manual app launch required to resume."
                }
                issueConfirm(tg, chatId, cfg.tgTopicId, "full_shutdown", "Full Shutdown", impact)
            }
        }
    }

    private fun handleCallback(
        context: Context,
        db: AlarmsDatabase,
        cfg: ConfigSnapshot,
        tg: com.alarms.sync.channels.TelegramChannel,
        cb: JSONObject,
        acceptedAtWallMs: Long
    ) {
        val cbId = cb.optString("id", "")
        val data = cb.optString("data", "")
        val msgObj = cb.optJSONObject("message")
        val chatId = msgObj?.optJSONObject("chat")?.optLong("id")?.toString() ?: cfg.tgChatId
        val msgId = msgObj?.optLong("message_id", 0L) ?: 0L

        if (cbId.isNotEmpty()) tg.answerCallbackQuery(cbId)
        TelegramPollerController.extendMode1WindowOnInteraction(context)
        guidedInput = null

        if (data == "m:close") {
            tg.deleteMessageBestEffort(chatId, msgId)
            return
        }

        when {
            data == "m:home" -> {
                val (html, kb) = TelegramMenuRenderer.renderHome(cfg, db.getStatsSnapshot(), HealthMonitor.inspect(context))
                tg.editMessageText(chatId, msgId, html, kb)
            }
            data == "m:status" -> {
                val (html, kb) = TelegramMenuRenderer.renderStatus(context, db)
                tg.editMessageText(chatId, msgId, html, kb)
            }
            data == "m:settings" -> {
                val (html, kb) = TelegramMenuRenderer.renderSettings(cfg)
                tg.editMessageText(chatId, msgId, html, kb)
            }
            data == "m:channels" -> {
                val (html, kb) = TelegramMenuRenderer.renderChannels(cfg)
                tg.editMessageText(chatId, msgId, html, kb)
            }
            data == "m:msgs" -> {
                val (html, kb) = TelegramMenuRenderer.renderMessagesMenu()
                tg.editMessageText(chatId, msgId, html, kb)
            }
            data == "m:del" -> {
                val (html, kb) = TelegramMenuRenderer.renderDeletePresets()
                tg.editMessageText(chatId, msgId, html, kb)
            }
            data.startsWith("m:help:") -> {
                val catId = data.substringAfter("m:help:")
                val cat = CommandRegistry.Category.values().firstOrNull { it.id == catId } ?: CommandRegistry.Category.NAV
                val (html, kb) = TelegramMenuRenderer.renderHelpCategory(cat, cfg)
                tg.editMessageText(chatId, msgId, html, kb)
            }
            data.startsWith("t:") -> {
                if (data == "t:engine" && !cfg.tgCapControl) {
                    tg.sendText(chatId, "<b>[ERR]</b> Control capability is OFF.", topicId = cfg.tgTopicId); return
                }
                if (!cfg.tgCapWriteConfig && data != "t:engine") {
                    tg.sendText(chatId, "<b>[ERR]</b> Write Config OFF.", topicId = cfg.tgTopicId); return
                }
                when (data) {
                    "t:engine" -> db.setConfigValue(ConfigKey.ENGINE_ENABLED, (!cfg.engineEnabled).toString())
                    "t:power" -> {
                        val next = if (cfg.powerMode == PowerMode.ANCHOR) PowerMode.ZERO_IDLE else PowerMode.ANCHOR
                        db.setConfigValue(ConfigKey.POWER_MODE, next.id)
                        SurvivalScheduler.applyPowerMode(context, next)
                    }
                    "t:autodel" -> db.setConfigValue(ConfigKey.AUTO_DELETE_ENABLED, (!cfg.autoDeleteEnabled).toString())
                    "t:poller" -> {
                        val next = if (cfg.tgPollerMode == PollerMode.MODE_1_WATCH) PollerMode.MODE_2_CONTINUOUS else PollerMode.MODE_1_WATCH
                        db.setConfigValue(ConfigKey.TG_POLLER_MODE, next.id)
                        TelegramPollerController.applyConfigTransition(context, db.getConfigSnapshot())
                    }
                    "t:2g" -> db.setConfigValue(ConfigKey.FORCE_2G_SURVIVAL, (!cfg.force2gSurvival).toString())
                    "t:ch_wh" -> db.setConfigValue(ConfigKey.WEBHOOK_ENABLED, (!cfg.webhookEnabled).toString())
                    "t:ch_sms" -> db.setConfigValue(ConfigKey.SMS_FWD_ENABLED, (!cfg.smsFwdEnabled).toString())
                    "t:ch_smtp" -> db.setConfigValue(ConfigKey.SMTP_ENABLED, (!cfg.smtpEnabled).toString())
                }
                val updated = db.getConfigSnapshot()
                val (html, kb) = when {
                    data == "t:engine" -> TelegramMenuRenderer.renderHome(updated, db.getStatsSnapshot(), HealthMonitor.inspect(context))
                    data.startsWith("t:ch_") -> TelegramMenuRenderer.renderChannels(updated)
                    else -> TelegramMenuRenderer.renderSettings(updated)
                }
                tg.editMessageText(chatId, msgId, html, kb)
            }
            data == "g:send" -> {
                if (!cfg.tgCapSendSms) return
                guidedInput = GuidedInput("send_sms", 0L, SystemClock.elapsedRealtime() + 120_000L)
                tg.sendText(chatId, "<b>[OK] Guided Send SMS</b>\nReply within 120s as: <code>+15551234567 Your message</code>\n<i>Send any /command to cancel.</i>", topicId = cfg.tgTopicId)
            }
            data.startsWith("sms:reply:") -> {
                if (!cfg.tgCapSendSms) return
                val refId = data.substringAfter("sms:reply:").toLongOrNull() ?: return
                guidedInput = GuidedInput("reply_sms", refId, SystemClock.elapsedRealtime() + 120_000L)
                tg.sendText(chatId, "<b>[OK] Reply to Ref #$refId</b>\nSend your reply text within 120s (or send any /command to cancel).", topicId = cfg.tgTopicId)
            }
            data.startsWith("sms:del:") -> {
                if (!cfg.tgCapDeleteSms) return
                val refId = data.substringAfter("sms:del:").toLongOrNull() ?: return
                val removed = db.deleteSingleMessageByRef(refId)
                if (removed != null) {
                    AutoDeleteManager.deleteFromSystemInbox(context, removed.systemSmsId, removed.sender, removed.receivedTimestampMs)
                    tg.editMessageText(chatId, msgId, "<b>[OK]</b> Deleted Ref #$refId.")
                }
            }
            data == "a:logs_inline" -> {
                if (!cfg.tgCapRead) { tg.sendText(chatId, "<b>[ERR]</b> Read OFF.", topicId = cfg.tgTopicId); return }
                handleExportLogs(context, db, cfg, tg, chatId, "/get logs")
            }
            data == "a:logs_txt" -> {
                if (!cfg.tgCapRead) { tg.sendText(chatId, "<b>[ERR]</b> Read OFF.", topicId = cfg.tgTopicId); return }
                handleExportLogs(context, db, cfg, tg, chatId, "/get logs --txt")
            }
            data == "a:logs_csv" -> {
                if (!cfg.tgCapRead) { tg.sendText(chatId, "<b>[ERR]</b> Read OFF.", topicId = cfg.tgTopicId); return }
                handleExportLogs(context, db, cfg, tg, chatId, "/get logs --csv")
            }
            data == "a:msgs_inline" -> {
                if (!cfg.tgCapRead) { tg.sendText(chatId, "<b>[ERR]</b> Read OFF.", topicId = cfg.tgTopicId); return }
                handleExportMessages(context, db, cfg, tg, chatId, "/get all messages")
            }
            data == "a:msgs_txt" -> {
                if (!cfg.tgCapRead) { tg.sendText(chatId, "<b>[ERR]</b> Read OFF.", topicId = cfg.tgTopicId); return }
                handleExportMessages(context, db, cfg, tg, chatId, "/get all messages --txt")
            }
            data == "a:msgs_csv" -> {
                if (!cfg.tgCapRead) { tg.sendText(chatId, "<b>[ERR]</b> Read OFF.", topicId = cfg.tgTopicId); return }
                handleExportMessages(context, db, cfg, tg, chatId, "/get all messages --csv")
            }
            data == "a:device" -> {
                if (!cfg.tgCapRead) { tg.sendText(chatId, "<b>[ERR]</b> Read OFF.", topicId = cfg.tgTopicId); return }
                val info = DeviceInfoCollector.collect(context, freshLoc = false)
                tg.sendText(chatId, "<pre>${PayloadFormatter.escapeHtml(info)}</pre>", priority = 3, topicId = cfg.tgTopicId)
            }
            data == "a:loc" -> {
                if (!cfg.tgCapLocation) { tg.sendText(chatId, "<b>[ERR]</b> Location OFF.", topicId = cfg.tgTopicId); return }
                handleLocationCommand(context, cfg, tg, chatId, "/get location --addr")
            }
            data == "a:retry" -> {
                if (!cfg.tgCapControl) { tg.sendText(chatId, "<b>[ERR]</b> Control OFF.", topicId = cfg.tgTopicId); return }
                val n = db.enqueueRetryForFailedJobs()
                if (n > 0) ServiceLocator.outboxDispatcher(context).kickDispatch()
                tg.sendText(chatId, "<b>[OK]</b> Re-queued $n job(s).", topicId = cfg.tgTopicId)
            }
            data == "a:test_all" -> {
                if (!cfg.tgCapControl) { tg.sendText(chatId, "<b>[ERR]</b> Control OFF.", topicId = cfg.tgTopicId); return }
                handleTestCommand(context, cfg, tg, chatId, "all")
            }
            data == "a:e2e" -> {
                if (!cfg.tgCapControl) { tg.sendText(chatId, "<b>[ERR]</b> Control OFF.", topicId = cfg.tgTopicId); return }
                handleTestCommand(context, cfg, tg, chatId, "e2e")
            }
            data.startsWith("a:del_win:") -> {
                if (!cfg.tgCapDeleteSms) { tg.sendText(chatId, "<b>[ERR]</b> Delete SMS OFF.", topicId = cfg.tgTopicId); return }
                val win = data.substringAfter("a:del_win:")
                val ms = CmdHolders.parseDurationMs(win) ?: return
                val list = db.deleteMessagesByWindow(acceptedAtWallMs - ms)
                for (m in list) AutoDeleteManager.deleteFromSystemInbox(context, m.systemSmsId, m.sender, m.receivedTimestampMs)
                tg.editMessageText(chatId, msgId, "<b>[OK]</b> Deleted ${list.size} message(s) from last $win.")
            }
            data.startsWith("a:del_cnt:") -> {
                if (!cfg.tgCapDeleteSms) { tg.sendText(chatId, "<b>[ERR]</b> Delete SMS OFF.", topicId = cfg.tgTopicId); return }
                val n = data.substringAfter("a:del_cnt:").toIntOrNull() ?: return
                val list = db.deleteLatestMessagesCount(n, acceptedAtWallMs)
                for (m in list) AutoDeleteManager.deleteFromSystemInbox(context, m.systemSmsId, m.sender, m.receivedTimestampMs)
                tg.editMessageText(chatId, msgId, "<b>[OK]</b> Deleted ${list.size} latest message(s).")
            }
            data.startsWith("c:") -> {
                val key = data.substringAfter("c:")
                val (action, title, impact) = when (key) {
                    "ask_del_all" -> {
                        if (!cfg.tgCapDeleteSms) { tg.sendText(chatId, "<b>[ERR]</b> Delete SMS OFF.", topicId = cfg.tgTopicId); return }
                        Triple("del_all", "Delete All Messages", "Marks all messages deleted locally.")
                    }
                    "ask_reset_all" -> {
                        if (!cfg.tgCapDeleteSms) { tg.sendText(chatId, "<b>[ERR]</b> Delete SMS OFF.", topicId = cfg.tgTopicId); return }
                        Triple("reset_all", "Reset All Messages", "Wipes messages, queue, dedup & 100-log buffer.")
                    }
                    "ask_shutdown" -> {
                        if (!cfg.tgCapControl) { tg.sendText(chatId, "<b>[ERR]</b> Control OFF.", topicId = cfg.tgTopicId); return }
                        Triple("full_shutdown", "Full Shutdown", "Stops Anchor, survival layers & remote control.")
                    }
                    else -> return
                }
                confirmTickets[action] = ConfirmTicket(action, SystemClock.elapsedRealtime() + 60_000L)
                val (html, kb) = TelegramMenuRenderer.renderConfirmCard(action, title, impact)
                tg.editMessageText(chatId, msgId, html, kb)
            }
            data.startsWith("x:") -> {
                val action = data.substringAfter("x:")
                val ticket = confirmTickets.remove(action)
                if (ticket == null || SystemClock.elapsedRealtime() > ticket.expiresMonoMs) {
                    tg.editMessageText(chatId, msgId, "<b>[WARN]</b> Confirmation expired (60s).")
                    return
                }
                when (action) {
                    "del_all" -> {
                        if (!cfg.tgCapDeleteSms) { tg.sendText(chatId, "<b>[ERR]</b> Delete SMS OFF.", topicId = cfg.tgTopicId); return }
                        val cnt = db.deleteAllMessagesOnly()
                        tg.editMessageText(chatId, msgId, "<b>[OK]</b> Marked $cnt message(s) deleted.")
                    }
                    "reset_all" -> {
                        if (!cfg.tgCapDeleteSms) { tg.sendText(chatId, "<b>[ERR]</b> Delete SMS OFF.", topicId = cfg.tgTopicId); return }
                        db.resetAllMessagesAndLogs()
                        val maxInboxId = try {
                            context.contentResolver.query(
                                android.provider.Telephony.Sms.Inbox.CONTENT_URI,
                                arrayOf(android.provider.Telephony.Sms._ID),
                                null,
                                null,
                                "${android.provider.Telephony.Sms._ID} DESC LIMIT 1"
                            )?.use { cur ->
                                if (cur.moveToFirst()) cur.getLong(0) else 0L
                            } ?: 0L
                        } catch (_: Throwable) {
                            0L
                        }
                        DeStateStore.resetLastSystemSmsId(context, maxInboxId)
                        tg.editMessageText(chatId, msgId, "<b>[OK]</b> All messages, queue & logs wiped. Settings/PIN preserved.")
                    }
                    "full_shutdown" -> {
                        if (!cfg.tgCapControl) { tg.sendText(chatId, "<b>[ERR]</b> Control OFF.", topicId = cfg.tgTopicId); return }
                        tg.editMessageText(chatId, msgId, "<b>[OK]</b> Executing Full Shutdown...")
                        FullShutdownManager.executeFullShutdown(context)
                    }
                }
            }
        }
    }

    private fun handleGuidedInputResponse(
        context: Context,
        db: AlarmsDatabase,
        cfg: ConfigSnapshot,
        tg: com.alarms.sync.channels.TelegramChannel,
        chatId: String,
        gi: GuidedInput,
        text: String
    ) {
        if (gi.kind == "send_sms") {
            val parts = text.split(Regex("\\s+"), limit = 2)
            if (parts.size < 2) {
                tg.sendText(chatId, "<b>[ERR]</b> Expected <code>&lt;number&gt; &lt;text&gt;</code>.", topicId = cfg.tgTopicId)
                return
            }
            val res = ServiceLocator.smsChannel(context).sendDirectSms(parts[0], parts[1])
            db.appendCommandAudit(0L, "guided_send", "${parts[0]} -> ${res.message}", res.success)
            tg.sendText(chatId, "<b>${if (res.success) "[OK]" else "[ERR]"}</b> ${PayloadFormatter.escapeHtml(res.message)}", topicId = cfg.tgTopicId)
        } else if (gi.kind == "reply_sms") {
            val orig = db.getInboundByRefId(gi.refId) ?: return
            val res = ServiceLocator.smsChannel(context).sendDirectSms(orig.sender, text, orig.simSlot)
            db.appendCommandAudit(orig.refId, "guided_reply", "To ${orig.sender}: ${res.message}", res.success)
            tg.sendText(chatId, "<b>${if (res.success) "[OK]" else "[ERR]"}</b> Reply to ${PayloadFormatter.escapeHtml(orig.sender)}: ${PayloadFormatter.escapeHtml(res.message)}", topicId = cfg.tgTopicId)
        }
    }

    private fun handleDeleteCommand(
        context: Context,
        db: AlarmsDatabase,
        cfg: ConfigSnapshot,
        tg: com.alarms.sync.channels.TelegramChannel,
        chatId: String,
        argsRaw: String,
        replyToTgMsgId: Long,
        acceptedAtWallMs: Long
    ) {
        if (argsRaw.isEmpty() && replyToTgMsgId > 0L) {
            val orig = db.getInboundByTgMessageId(replyToTgMsgId)
            if (orig == null) {
                tg.sendText(chatId, "<b>[ERR]</b> Replied message not found.", topicId = cfg.tgTopicId)
                return
            }
            db.deleteSingleMessageByRef(orig.refId)
            AutoDeleteManager.deleteFromSystemInbox(context, orig.systemSmsId, orig.sender, orig.receivedTimestampMs)
            tg.sendText(chatId, "<b>[OK]</b> Deleted Ref #${orig.refId}.", topicId = cfg.tgTopicId)
            return
        }

        val refMatch = Regex("^#?(\\d+)$").find(argsRaw.trim())
        if (refMatch != null) {
            val refId = refMatch.groupValues[1].toLong()
            val removed = db.deleteSingleMessageByRef(refId)
            if (removed == null) {
                tg.sendText(chatId, "<b>[ERR]</b> Ref #$refId not found.", topicId = cfg.tgTopicId)
            } else {
                AutoDeleteManager.deleteFromSystemInbox(context, removed.systemSmsId, removed.sender, removed.receivedTimestampMs)
                tg.sendText(chatId, "<b>[OK]</b> Deleted Ref #$refId.", topicId = cfg.tgTopicId)
            }
            return
        }

        val tokens = argsRaw.trim().lowercase().split(Regex("\\s+"))
        if (tokens.size >= 2 && tokens[0] == "count") {
            val n = tokens[1].toIntOrNull()?.coerceIn(1, 500) ?: return
            val list = db.deleteLatestMessagesCount(n, acceptedAtWallMs)
            for (m in list) AutoDeleteManager.deleteFromSystemInbox(context, m.systemSmsId, m.sender, m.receivedTimestampMs)
            tg.sendText(chatId, "<b>[OK]</b> Deleted ${list.size} message(s).", topicId = cfg.tgTopicId)
            return
        }

        if (tokens.size >= 2 && tokens[0] == "last") {
            val second = tokens[1]
            val third = tokens.getOrNull(2)
            // /del last <n> msg|c
            if (third == "msg" || third == "msgs" || third == "c") {
                val n = second.toIntOrNull()?.coerceIn(1, 500) ?: return
                val list = db.deleteLatestMessagesCount(n, acceptedAtWallMs)
                for (m in list) AutoDeleteManager.deleteFromSystemInbox(context, m.systemSmsId, m.sender, m.receivedTimestampMs)
                tg.sendText(chatId, "<b>[OK]</b> Deleted ${list.size} message(s).", topicId = cfg.tgTopicId)
                return
            }
            // /del last <n>m|h|s
            val durMs = CmdHolders.parseDurationMs(second)
            if (durMs != null) {
                val list = db.deleteMessagesByWindow(acceptedAtWallMs - durMs)
                for (m in list) AutoDeleteManager.deleteFromSystemInbox(context, m.systemSmsId, m.sender, m.receivedTimestampMs)
                tg.sendText(chatId, "<b>[OK]</b> Deleted ${list.size} message(s) in window $second.", topicId = cfg.tgTopicId)
                return
            }
            // Bare /del last <n>
            val n = second.toIntOrNull()?.coerceIn(1, 500)
            if (n != null) {
                when (cfg.delDefaultMode) {
                    DeleteDefaultMode.COUNT -> {
                        val list = db.deleteLatestMessagesCount(n, acceptedAtWallMs)
                        for (m in list) AutoDeleteManager.deleteFromSystemInbox(context, m.systemSmsId, m.sender, m.receivedTimestampMs)
                        tg.sendText(chatId, "<b>[OK]</b> Deleted ${list.size} latest message(s).", topicId = cfg.tgTopicId)
                    }
                    DeleteDefaultMode.MINUTES -> {
                        val list = db.deleteMessagesByWindow(acceptedAtWallMs - n * 60_000L)
                        for (m in list) AutoDeleteManager.deleteFromSystemInbox(context, m.systemSmsId, m.sender, m.receivedTimestampMs)
                        tg.sendText(chatId, "<b>[OK]</b> Deleted ${list.size} message(s) from last ${n}m.", topicId = cfg.tgTopicId)
                    }
                    DeleteDefaultMode.ASK -> {
                        val (html, kb) = TelegramMenuRenderer.renderDelAmbiguousCard(n)
                        tg.sendText(chatId, html, replyMarkup = kb, topicId = cfg.tgTopicId)
                    }
                }
                return
            }
        }
        tg.sendText(chatId, "<b>[ERR]</b> Usage: <code>/del #Ref | last 10m | last 5 msg | count 5</code>", topicId = cfg.tgTopicId)
    }

    private fun handleExportMessages(
        context: Context,
        db: AlarmsDatabase,
        cfg: ConfigSnapshot,
        tg: com.alarms.sync.channels.TelegramChannel,
        chatId: String,
        rawText: String
    ) {
        val wantCsv = rawText.contains("--csv", ignoreCase = true)
        val wantTxt = rawText.contains("--txt", ignoreCase = true)

        if (!wantCsv && !wantTxt) {
            val sb = StringBuilder(2048)
            var beforeId = 0L
            var total = 0
            while (true) {
                val batch = db.getMessagesKeysetBatch(beforeId, 100)
                if (batch.isEmpty()) break
                for (m in batch) {
                    sb.append("#").append(m.refId).append(" | ").append(PayloadFormatter.formatHms(m.receivedTimestampMs))
                        .append(" | ").append(m.sender).append(" | SIM").append(m.simSlot).append('\n')
                        .append(m.body).append("\n---\n")
                    total++
                }
                beforeId = batch.last().id
                if (batch.size < 100 || total >= 300) break
            }
            if (total == 0) {
                tg.sendText(chatId, "<b>[OK]</b> No stored messages.", topicId = cfg.tgTopicId)
                return
            }
            val chunks = TelegramRateLimiter.chunkByNewlines(sb.toString(), 3_800)
            if (chunks.size <= 3) {
                for (c in chunks) {
                    tg.sendText(chatId, "<pre>${PayloadFormatter.escapeHtml(c)}</pre>", priority = 3, topicId = cfg.tgTopicId)
                }
                return
            }
            // Auto-switch to .txt when > 3 chunks
            streamMessagesFile(context, db, cfg, tg, chatId, asCsv = false)
            return
        }

        streamMessagesFile(context, db, cfg, tg, chatId, asCsv = wantCsv)
    }

    private fun streamMessagesFile(
        context: Context,
        db: AlarmsDatabase,
        cfg: ConfigSnapshot,
        tg: com.alarms.sync.channels.TelegramChannel,
        chatId: String,
        asCsv: Boolean
    ) {
        val tmpFile = File(context.cacheDir, "export_msgs_${System.currentTimeMillis()}.${if (asCsv) "csv" else "txt"}")
        try {
            tmpFile.bufferedWriter(StandardCharsets.UTF_8).use { w ->
                if (asCsv) {
                    w.write("ref_id,received_at,sender,sim_slot,is_otp,body\n")
                }
                var beforeId = 0L
                while (true) {
                    val batch = db.getMessagesKeysetBatch(beforeId, 100)
                    if (batch.isEmpty()) break
                    for (m in batch) {
                        if (asCsv) {
                            w.write(
                                "${m.refId},${CmdHolders.escapeCsvCell(PayloadFormatter.formatIso(m.receivedTimestampMs))}," +
                                    "${CmdHolders.escapeCsvCell(m.sender)},${m.simSlot},${m.isOtp},${CmdHolders.escapeCsvCell(m.body)}\n"
                            )
                        } else {
                            w.write("#${m.refId} | ${PayloadFormatter.formatFull(m.receivedTimestampMs)} | ${m.sender} | SIM${m.simSlot}\n${m.body}\n---\n")
                        }
                    }
                    beforeId = batch.last().id
                    if (batch.size < 100) break
                }
            }
            val bytes = tmpFile.readBytes()
            val mime = if (asCsv) "text/csv" else "text/plain"
            tg.sendDocumentPaced(chatId, tmpFile.name, bytes, mime, "Messages export (${bytes.size} B)", cfg.tgTopicId) {
                db.hasPendingP0()
            }
        } finally {
            shredFile(tmpFile)
        }
    }

    private fun handleExportLogs(
        context: Context,
        db: AlarmsDatabase,
        cfg: ConfigSnapshot,
        tg: com.alarms.sync.channels.TelegramChannel,
        chatId: String,
        rawText: String
    ) {
        val wantCsv = rawText.contains("--csv", ignoreCase = true)
        val wantTxt = rawText.contains("--txt", ignoreCase = true)
        if (!wantCsv && !wantTxt) {
            // Latest 10 logs only inline
            val logs = db.getAuditLogs(10)
            if (logs.isEmpty()) {
                tg.sendText(chatId, "<b>[OK]</b> No audit logs yet.", topicId = cfg.tgTopicId)
                return
            }
            val sb = StringBuilder(1024)
            for (l in logs) {
                sb.append("#").append(l.refId).append(" [").append(l.state.code).append("] ")
                    .append(PayloadFormatter.formatHms(l.timestampMs)).append(" | ")
                    .append(l.sender).append(" | ").append(l.channel)
                    .append(" (").append(l.latencyMs).append("ms)\n")
            }
            tg.sendText(chatId, "<b>[OK] LATEST 10 LOGS</b>\n<pre>${PayloadFormatter.escapeHtml(sb.toString())}</pre>", priority = 3, topicId = cfg.tgTopicId)
            return
        }

        // All stored logs up to 100 as file
        val logs = db.getAuditLogs(100)
        val tmpFile = File(context.cacheDir, "export_logs_${System.currentTimeMillis()}.${if (wantCsv) "csv" else "txt"}")
        try {
            tmpFile.bufferedWriter(StandardCharsets.UTF_8).use { w ->
                if (wantCsv) w.write("ref_id,timestamp,sender,channel,state,latency_ms,bytes,attempts,error,preview\n")
                for (l in logs) {
                    if (wantCsv) {
                        w.write(
                            "${l.refId},${CmdHolders.escapeCsvCell(PayloadFormatter.formatIso(l.timestampMs))}," +
                                "${CmdHolders.escapeCsvCell(l.sender)},${CmdHolders.escapeCsvCell(l.channel)}," +
                                "${l.state.code},${l.latencyMs},${l.bytesSent},${l.attempts}," +
                                "${CmdHolders.escapeCsvCell(l.errorSummary)},${CmdHolders.escapeCsvCell(l.preview)}\n"
                        )
                    } else {
                        w.write("#${l.refId} [${l.state.code}] ${PayloadFormatter.formatFull(l.timestampMs)} | ${l.sender} | ${l.channel} | ${l.latencyMs}ms | ${l.bytesSent}B | ${l.errorSummary}\n${l.preview}\n---\n")
                    }
                }
            }
            val bytes = tmpFile.readBytes()
            val mime = if (wantCsv) "text/csv" else "text/plain"
            tg.sendDocumentPaced(chatId, tmpFile.name, bytes, mime, "Audit logs (${logs.size} entries)", cfg.tgTopicId) {
                db.hasPendingP0()
            }
        } finally {
            shredFile(tmpFile)
        }
    }

    private fun handleLocationCommand(
        context: Context,
        cfg: ConfigSnapshot,
        tg: com.alarms.sync.channels.TelegramChannel,
        chatId: String,
        rawText: String
    ) {
        val deep = rawText.contains("deep", ignoreCase = true)
        val withAddr = rawText.contains("--addr", ignoreCase = true)
        val initial = tg.sendText(chatId, "<b>[OK]</b> Acquiring native GPS fix...", priority = 2, topicId = cfg.tgTopicId)
        val loc = LocationCollector.fetchLocation(context, deep = deep, withAddress = withAddr)
        if (loc.ok) {
            val txt = "<b>[OK] GPS FIX</b>\n<pre>${PayloadFormatter.escapeHtml(loc.summary)}</pre>"
            if (initial.externalMessageId > 0L) {
                tg.editMessageText(chatId, initial.externalMessageId, txt)
            } else {
                tg.sendText(chatId, txt, priority = 2, topicId = cfg.tgTopicId)
            }
            tg.sendLocationPin(chatId, loc.lat, loc.lon, cfg.tgTopicId)
        } else {
            val err = "<b>[ERR]</b> ${PayloadFormatter.escapeHtml(loc.summary)}"
            if (initial.externalMessageId > 0L) tg.editMessageText(chatId, initial.externalMessageId, err)
            else tg.sendText(chatId, err, priority = 2, topicId = cfg.tgTopicId)
        }
    }

    private fun handleTestCommand(
        context: Context,
        cfg: ConfigSnapshot,
        tg: com.alarms.sync.channels.TelegramChannel,
        chatId: String,
        argsRaw: String
    ) {
        val target = argsRaw.trim().lowercase()
        when {
            target.startsWith("e2e") -> {
                val liveSms = target.contains("--live-sms")
                val wantTxt = target.contains("--txt")
                val init = tg.sendText(chatId, "<b>[OK]</b> Running 10-Phase E2E Diagnostic...", priority = 2, topicId = cfg.tgTopicId)
                val report = E2eTestRunner.run(context, liveSms = liveSms)
                if (report == null) {
                    tg.sendText(chatId, "<b>[WARN]</b> E2E test already running.", topicId = cfg.tgTopicId)
                    return
                }
                val plain = E2eTestRunner.formatPlainReport(report)
                val html = "<b>[${if (report.verdict == "CRITICAL") "ERR" else if (report.verdict == "DEGRADED") "WARN" else "OK"}] E2E: ${report.verdict}</b>\n<pre>${PayloadFormatter.escapeHtml(plain)}</pre>"
                if (init.externalMessageId > 0L) {
                    tg.editMessageText(chatId, init.externalMessageId, html)
                } else {
                    tg.sendText(chatId, html, topicId = cfg.tgTopicId)
                }
                if (wantTxt) {
                    val flight = AlarmsDatabase.getInstance(context).getFlightLogEvents(150)
                        .joinToString("\n") { "${it.monoMs} | ${it.component} | ${it.transition} | ${it.code} | ${it.detail}" }
                    val full = "$plain\n=== FLIGHT RECORDER ===\n$flight"
                    tg.sendDocumentPaced(chatId, "alarms_e2e_report.txt", full.toByteArray(StandardCharsets.UTF_8), "text/plain", "E2E & Flight Recorder", cfg.tgTopicId) { false }
                }
            }
            target == "webhook" -> {
                val r = ServiceLocator.webhookChannel(context).verifyAndTest(cfg)
                tg.sendText(chatId, "<b>${if (r.success) "[OK]" else "[ERR]"} Webhook:</b> ${PayloadFormatter.escapeHtml(r.message)} (${r.latencyMs}ms)", topicId = cfg.tgTopicId)
            }
            target == "smtp" -> {
                val r = ServiceLocator.smtpChannel(context).verifyAuthOnly(cfg)
                tg.sendText(chatId, "<b>${if (r.success) "[OK]" else "[ERR]"} SMTP:</b> ${PayloadFormatter.escapeHtml(r.message)} (${r.latencyMs}ms)", topicId = cfg.tgTopicId)
            }
            target == "sms" -> {
                val t = cfg.smsFwdTargets.split(',', ';').firstOrNull()?.trim().orEmpty()
                if (t.isEmpty()) tg.sendText(chatId, "<b>[ERR]</b> No SMS target set.", topicId = cfg.tgTopicId)
                else {
                    val r = ServiceLocator.smsChannel(context).sendDirectSms(t, "Alarms SMS Probe")
                    tg.sendText(chatId, "<b>${if (r.success) "[OK]" else "[ERR]"} SMS:</b> ${PayloadFormatter.escapeHtml(r.message)}", topicId = cfg.tgTopicId)
                }
            }
            else -> {
                val w = PayloadFormatter.escapeHtml(
                    if (cfg.webhookEnabled) ServiceLocator.webhookChannel(context).verifyAndTest(cfg).message else "OFF"
                )
                val s = PayloadFormatter.escapeHtml(
                    if (cfg.smtpEnabled) ServiceLocator.smtpChannel(context).verifyAuthOnly(cfg).message else "OFF"
                )
                val t = PayloadFormatter.escapeHtml(
                    ServiceLocator.telegramChannel(context).verifyBotToken().let { if (it.ok) "@${it.username}" else it.error }
                )
                tg.sendText(chatId, "<b>[OK] Channel Probes</b>\n<pre>WH: $w\nTG: $t\nSMTP: $s</pre>", topicId = cfg.tgTopicId)
            }
        }
    }

    private fun handleSetCommand(
        context: Context,
        db: AlarmsDatabase,
        tg: com.alarms.sync.channels.TelegramChannel,
        chatId: String,
        topicId: Int,
        tokens: List<String>
    ) {
        if (tokens.size < 2) {
            tg.sendText(chatId, "<b>[ERR]</b> Usage: <code>/set &lt;key&gt; &lt;value&gt;</code>", topicId = topicId)
            return
        }
        val k = tokens[0].lowercase()
        val v = tokens[1].lowercase()
        var applied = true
        when (k) {
            "power_mode" -> {
                val mode = if (v == "zero_idle") PowerMode.ZERO_IDLE else PowerMode.ANCHOR
                db.setConfigValue(ConfigKey.POWER_MODE, mode.id)
                SurvivalScheduler.applyPowerMode(context, mode)
            }
            "auto_delete" -> db.setConfigValue(ConfigKey.AUTO_DELETE_ENABLED, (v == "on" || v == "true").toString())
            "ignore_class0" -> db.setConfigValue(ConfigKey.IGNORE_CLASS_0, (v == "on" || v == "true").toString())
            "force_2g" -> db.setConfigValue(ConfigKey.FORCE_2G_SURVIVAL, (v == "on" || v == "true").toString())
            "del_default" -> {
                val mode = DeleteDefaultMode.values().firstOrNull { it.id == v } ?: DeleteDefaultMode.ASK
                db.setConfigValue(ConfigKey.DEL_DEFAULT_MODE, mode.id)
            }
            "poller_mode" -> {
                val pm = if (v == "mode2" || v == "2") PollerMode.MODE_2_CONTINUOUS else PollerMode.MODE_1_WATCH
                db.setConfigValue(ConfigKey.TG_POLLER_MODE, pm.id)
                TelegramPollerController.applyConfigTransition(context, db.getConfigSnapshot())
            }
            else -> applied = false
        }
        if (applied) {
            LifecycleNotifier.notifyConfigChanged(context, "Remote /set $k=$v")
            tg.sendText(chatId, "<b>[OK]</b> Updated <code>${PayloadFormatter.escapeHtml(k)} = ${PayloadFormatter.escapeHtml(v)}</code>", topicId = topicId)
        } else {
            tg.sendText(chatId, "<b>[ERR]</b> Unknown or protected key <code>${PayloadFormatter.escapeHtml(k)}</code>", topicId = topicId)
        }
    }

    private fun handleHelp(cfg: ConfigSnapshot, tg: com.alarms.sync.channels.TelegramChannel, chatId: String, arg: String) {
        val q = arg.trim().lowercase()
        if (q.isEmpty()) {
            val (html, kb) = TelegramMenuRenderer.renderHelpCategory(CommandRegistry.Category.NAV, cfg)
            tg.sendText(chatId, html, replyMarkup = kb, topicId = cfg.tgTopicId)
            return
        }
        if (q == "all") {
            val sb = StringBuilder(2048)
            for (d in CommandRegistry.ALL_COMMANDS) {
                sb.append("<code>${PayloadFormatter.escapeHtml(d.syntax)}</code> — ${PayloadFormatter.escapeHtml(d.summary)}\n")
            }
            tg.sendText(chatId, sb.toString(), priority = 3, topicId = cfg.tgTopicId)
            return
        }
        val cat = CommandRegistry.Category.values().firstOrNull { it.id == q }
        if (cat != null) {
            val (html, kb) = TelegramMenuRenderer.renderHelpCategory(cat, cfg)
            tg.sendText(chatId, html, replyMarkup = kb, topicId = cfg.tgTopicId)
            return
        }
        val doc = CommandRegistry.ALL_COMMANDS.firstOrNull { it.name.equals(q.trimStart('/'), true) }
        if (doc != null) {
            tg.sendText(chatId, "<b>${doc.name}</b>\n<code>${PayloadFormatter.escapeHtml(doc.syntax)}</code>\n${PayloadFormatter.escapeHtml(doc.summary)}", topicId = cfg.tgTopicId)
        } else {
            val (html, kb) = TelegramMenuRenderer.renderHelpCategory(CommandRegistry.Category.NAV, cfg)
            tg.sendText(chatId, html, replyMarkup = kb, topicId = cfg.tgTopicId)
        }
    }

    private fun issueConfirm(
        tg: com.alarms.sync.channels.TelegramChannel,
        chatId: String,
        topicId: Int,
        action: String,
        title: String,
        impact: String
    ) {
        confirmTickets[action] = ConfirmTicket(action, SystemClock.elapsedRealtime() + 60_000L)
        val (html, kb) = TelegramMenuRenderer.renderConfirmCard(action, title, impact)
        tg.sendText(chatId, html, priority = 2, replyMarkup = kb, topicId = topicId)
    }

    private fun syncRecentInboxSms(context: Context, hours: Int): Int {
        if (context.checkSelfPermission(android.Manifest.permission.READ_SMS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            return 0
        }
        val cutoff = System.currentTimeMillis() - (hours * 3_600_000L)
        var count = 0
        try {
            context.contentResolver.query(
                Telephony.Sms.Inbox.CONTENT_URI,
                arrayOf(Telephony.Sms._ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.DATE_SENT),
                "type = 1 AND date >= ?",
                arrayOf(cutoff.toString()),
                "date ASC"
            )?.use { c ->
                while (c.moveToNext()) {
                    if (count >= 30) break
                    val id = c.getLong(0)
                    val addr = c.getString(1) ?: "UNKNOWN"
                    val body = c.getString(2) ?: ""
                    val date = c.getLong(3)
                    val sent = c.getLong(4)
                    RoutingEngine.ingestSmsOnDbThread(context, addr, body, 1, -1, if (sent > 0) sent else date, date, id)
                    count++
                }
            }
        } catch (_: Throwable) {
        }
        return count
    }

    private fun formatSafeConfig(cfg: ConfigSnapshot, section: String): String {
        val sb = StringBuilder(512)
        sb.append("CONFIG (${section.ifBlank { "ALL" }})\n")
        sb.append("device_tag=${cfg.deviceTag}\n")
        sb.append("engine=${cfg.engineEnabled} power=${cfg.powerMode.id} theme=${cfg.themeMode.id}\n")
        sb.append("auto_delete=${cfg.autoDeleteEnabled} ignore_class0=${cfg.ignoreClass0}\n")
        sb.append("webhook=${cfg.webhookEnabled} url=${cfg.webhookUrl.take(32)}\n")
        sb.append("telegram=${cfg.tgEnabled} remote=${cfg.tgRemoteEnabled} mode=${cfg.tgPollerMode.id}\n")
        sb.append("sms_fwd=${cfg.smsFwdEnabled} sim=${cfg.smsFwdSimPref.id}\n")
        sb.append("smtp=${cfg.smtpEnabled} host=${cfg.smtpHost}:${cfg.smtpPort}\n")
        sb.append("secrets=[MASKED]")
        return sb.toString()
    }

    private fun shredFile(file: File) {
        try {
            if (file.exists()) {
                val len = file.length().toInt().coerceAtMost(256 * 1024)
                if (len > 0) file.writeBytes(ByteArray(len))
                file.delete()
            }
        } catch (_: Throwable) {
        }
    }
}
