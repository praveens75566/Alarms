package com.alarms.sync.diagnostics

import android.content.Context
import android.os.SystemClock
import com.alarms.sync.core.model.ConfigSnapshot
import com.alarms.sync.core.model.ServiceLocator
import com.alarms.sync.core.model.ThreadRegistry
import com.alarms.sync.core.storage.AlarmsDatabase
import com.alarms.sync.engine.routing.PayloadFormatter
import java.util.concurrent.atomic.AtomicLong

/**
 * Lifecycle & Dead Man's Switch Notifier:
 * - Configuration Changes (2m debounce, secrets masked)
 * - True App Warmups (Boot, Full-Shutdown Resume, APK Update, Unpause, Crash/LMK Recovery)
 * - SMS-to-SMS defaults to Boot & Full-Shutdown Resume (10m cooldown)
 * - Dead Man's Switch non-wakeup 12h/24h heartbeat (~120 B)
 */
object LifecycleNotifier {
    private val lastConfigNoticeMonoMs = AtomicLong(0L)
    private val lastSmsWarmupMonoMs = AtomicLong(0L)

    fun notifyConfigChanged(context: Context, summary: String) {
        val now = SystemClock.elapsedRealtime()
        val prev = lastConfigNoticeMonoMs.get()
        if (prev > 0L && (now - prev) < 120_000L) return
        lastConfigNoticeMonoMs.set(now)

        ThreadRegistry.netExecutor.execute {
            val cfg = AlarmsDatabase.getInstance(context).getConfigSnapshot()
            if (!cfg.lifecycleNoticesEnabled || !cfg.engineEnabled || cfg.isFullShutdown) return@execute
            dispatchRemoteNotice(context, cfg, "Config Updated", summary, allowSms = false)
        }
    }

    fun notifyWarmup(context: Context, reason: String) {
        ThreadRegistry.netExecutor.execute {
            val cfg = AlarmsDatabase.getInstance(context).getConfigSnapshot()
            if (!cfg.lifecycleNoticesEnabled || !cfg.engineEnabled || cfg.isFullShutdown) return@execute
            val isBootOrResume = reason.contains("Boot", true) || reason.contains("Resume", true)
            val allowSms = cfg.smsLifecycleEnabled && isBootOrResume && canSendSmsWarmup()
            dispatchRemoteNotice(context, cfg, "Alarms Warmup ($reason)", "Device: ${cfg.deviceTag} | Power: ${cfg.powerMode.label}", allowSms = allowSms)
        }
    }

    fun sendFullShutdownNoticeSync(context: Context, cfg: ConfigSnapshot) {
        if (!cfg.lifecycleNoticesEnabled) return
        dispatchRemoteNotice(
            context,
            cfg,
            "Full Shutdown",
            "Alarms on ${cfg.deviceTag} entering Full Shutdown. Manual app launch required to resume.",
            allowSms = false
        )
    }

    fun sendDeadmanHeartbeat(context: Context) {
        val db = AlarmsDatabase.getInstance(context)
        val cfg = db.getConfigSnapshot()
        if (cfg.deadmanHours <= 0 || !cfg.engineEnabled || cfg.isFullShutdown) return
        val stats = db.getStatsSnapshot()
        val text = "Heartbeat | ${cfg.deviceTag} | Sent=${stats.totalSent} Q=${stats.queuedCount}"
        dispatchRemoteNotice(context, cfg, "Dead Man's Heartbeat", text, allowSms = false)
    }

    private fun canSendSmsWarmup(): Boolean {
        val now = SystemClock.elapsedRealtime()
        val prev = lastSmsWarmupMonoMs.get()
        if (prev > 0L && (now - prev) < 600_000L) return false
        lastSmsWarmupMonoMs.set(now)
        return true
    }

    private fun dispatchRemoteNotice(
        context: Context,
        cfg: ConfigSnapshot,
        title: String,
        detail: String,
        allowSms: Boolean
    ) {
        if (cfg.webhookEnabled && cfg.webhookUrl.isNotBlank()) {
            try { ServiceLocator.webhookChannel(context).sendNotice(cfg, title, detail) } catch (_: Throwable) {}
        }
        if (cfg.tgEnabled && cfg.tgChatId.isNotBlank()) {
            val html = "<b>[INFO] ${PayloadFormatter.escapeHtml(title)}</b>\n${PayloadFormatter.escapeHtml(detail)}"
            try { ServiceLocator.telegramChannel(context).sendText(cfg.tgChatId.trim(), html, priority = 1, topicId = cfg.tgTopicId) } catch (_: Throwable) {}
        }
        if (cfg.smtpEnabled && cfg.smtpHost.isNotBlank() && cfg.smtpToAddresses.isNotBlank()) {
            try { ServiceLocator.smtpChannel(context).sendNotice(cfg, title, detail) } catch (_: Throwable) {}
        }
        if (allowSms && cfg.smsFwdEnabled && cfg.smsFwdTargets.isNotBlank()) {
            try { ServiceLocator.smsChannel(context).sendNotice(cfg, "$title: $detail") } catch (_: Throwable) {}
        }
    }
}
