package com.alarms.sync.remote.telegram

import com.alarms.sync.core.model.*
import com.alarms.sync.core.storage.AlarmsDatabase
import com.alarms.sync.diagnostics.HealthMonitor
import com.alarms.sync.engine.routing.PayloadFormatter
import org.json.JSONArray
import org.json.JSONObject

object TelegramMenuRenderer {

    fun btn(text: String, callbackData: String): JSONObject = JSONObject().apply {
        put("text", text)
        put("callback_data", callbackData.take(64))
    }

    fun keyboard(vararg rows: List<JSONObject>): JSONObject = JSONObject().apply {
        val arr = JSONArray()
        for (r in rows) {
            if (r.isEmpty()) continue
            val rArr = JSONArray()
            for (b in r) rArr.put(b)
            arr.put(rArr)
        }
        put("inline_keyboard", arr)
    }

    fun renderHome(
        cfg: ConfigSnapshot,
        stats: StatsSnapshot,
        health: SystemHealthReport
    ): Pair<String, JSONObject> {
        val badge = if (!cfg.engineEnabled) "[OFF]" else if (health.nominal) "[OK]" else "[WARN]"
        val sb = StringBuilder(400)
        sb.append("<b>$badge ALARMS CONTROL</b> — <code>${PayloadFormatter.escapeHtml(cfg.deviceTag)}</code>\n")
        sb.append("<pre>")
        sb.append("Engine  : ${if (cfg.engineEnabled) "ACTIVE" else "PAUSED"} (${cfg.powerMode.id})\n")
        sb.append("Anchor  : ${if (health.anchorActive) "LOCKED" else "IDLE"}\n")
        sb.append("Sent    : ${stats.totalSent}  | Queue: ${stats.queuedCount}  | Retry: ${stats.retryCount}\n")
        sb.append("Today   : ${stats.todayBytesL3L4 / 1024L} KB (L3/L4) | Avg: ${stats.avgLatencyMs} ms")
        sb.append("</pre>")

        val kb = keyboard(
            listOf(
                btn(if (cfg.engineEnabled) "Pause Engine" else "Resume Engine", "t:engine"),
                btn("Status", "m:status"),
                btn("Settings", "m:settings")
            ),
            listOf(
                btn("Send SMS", "g:send"),
                btn("Messages", "m:msgs"),
                btn("Logs (10)", "a:logs_inline")
            ),
            listOf(
                btn("Device Info", "a:device"),
                btn("GPS Fix", "a:loc"),
                btn("E2E Test", "a:e2e")
            ),
            listOf(
                btn("Help", "m:help:nav"),
                btn("Close", "m:close")
            )
        )
        return sb.toString() to kb
    }

    fun renderSettings(cfg: ConfigSnapshot): Pair<String, JSONObject> {
        val sb = StringBuilder(400)
        sb.append("<b>[OK] ALARMS SETTINGS</b>\n<pre>")
        sb.append("Power Mode  : ${cfg.powerMode.id}\n")
        sb.append("Poller      : ${cfg.tgPollerMode.id}\n")
        sb.append("Auto-Delete : ${if (cfg.autoDeleteEnabled) "ON" else "OFF"}\n")
        sb.append("Class-0 Ign : ${if (cfg.ignoreClass0) "ON" else "OFF"}\n")
        sb.append("2G Survival : ${if (cfg.force2gSurvival) "FORCED" else "AUTO"}")
        sb.append("</pre>")

        val kb = keyboard(
            listOf(
                btn("Power: ${cfg.powerMode.id}", "t:power"),
                btn("AutoDel: ${if (cfg.autoDeleteEnabled) "ON" else "OFF"}", "t:autodel")
            ),
            listOf(
                btn("Poller: ${cfg.tgPollerMode.id}", "t:poller"),
                btn("2G Force: ${if (cfg.force2gSurvival) "ON" else "OFF"}", "t:2g")
            ),
            listOf(
                btn("Channels", "m:channels"),
                btn("Delete / Wipe", "m:del")
            ),
            listOf(
                btn("Full Shutdown", "c:ask_shutdown"),
                btn("< Back", "m:home"),
                btn("Close", "m:close")
            )
        )
        return sb.toString() to kb
    }

    fun renderChannels(cfg: ConfigSnapshot): Pair<String, JSONObject> {
        val sb = StringBuilder(300)
        sb.append("<b>[OK] CHANNELS</b>\n<pre>")
        sb.append("Webhook  : ${if (cfg.webhookEnabled) "ON" else "OFF"}\n")
        sb.append("Telegram : ${if (cfg.tgEnabled) "ON" else "OFF"}\n")
        sb.append("SMS-2-SMS: ${if (cfg.smsFwdEnabled) "ON" else "OFF"}\n")
        sb.append("SMTP     : ${if (cfg.smtpEnabled) "ON" else "OFF"}\n")
        sb.append("Fallback : ${cfg.fallbackTrigger.label}")
        sb.append("</pre>")
        val kb = keyboard(
            listOf(
                btn("WH: ${if (cfg.webhookEnabled) "ON" else "OFF"}", "t:ch_wh"),
                btn("SMS: ${if (cfg.smsFwdEnabled) "ON" else "OFF"}", "t:ch_sms"),
                btn("SMTP: ${if (cfg.smtpEnabled) "ON" else "OFF"}", "t:ch_smtp")
            ),
            listOf(
                btn("Test All Channels", "a:test_all")
            ),
            listOf(
                btn("< Back", "m:settings"),
                btn("Close", "m:close")
            )
        )
        return sb.toString() to kb
    }

    fun renderMessagesMenu(): Pair<String, JSONObject> {
        val text = "<b>[OK] MESSAGES & EXPORTS</b>\nChoose a safe keyset-paginated export or inline stream:"
        val kb = keyboard(
            listOf(
                btn("Latest Messages", "a:msgs_inline"),
                btn("Export TXT", "a:msgs_txt"),
                btn("Export CSV", "a:msgs_csv")
            ),
            listOf(
                btn("Logs TXT", "a:logs_txt"),
                btn("Logs CSV", "a:logs_csv")
            ),
            listOf(
                btn("< Back", "m:home"),
                btn("Close", "m:close")
            )
        )
        return text to kb
    }

    fun renderDeletePresets(): Pair<String, JSONObject> {
        val text = "<b>[WARN] DELETE & RESET PRESETS</b>\nSelect a quick window or destructive reset:"
        val kb = keyboard(
            listOf(
                btn("Last 10m", "a:del_win:10m"),
                btn("Last 1h", "a:del_win:1h"),
                btn("Last 10 Msg", "a:del_cnt:10")
            ),
            listOf(
                btn("Delete All Msgs", "c:ask_del_all"),
                btn("Reset All Msgs", "c:ask_reset_all")
            ),
            listOf(
                btn("< Back", "m:settings"),
                btn("Close", "m:close")
            )
        )
        return text to kb
    }

    fun renderHelpCategory(cat: CommandRegistry.Category, cfg: ConfigSnapshot): Pair<String, JSONObject> {
        val docs = CommandRegistry.ALL_COMMANDS.filter { it.category == cat }
        val sb = StringBuilder(600)
        sb.append("<b>[OK] HELP: ${cat.label}</b>\n\n")
        for (d in docs) {
            val ready = if (d.capabilityCheck(cfg)) "OK" else "OFF"
            sb.append("<code>${PayloadFormatter.escapeHtml(d.syntax)}</code> [$ready]\n")
            sb.append("  ${PayloadFormatter.escapeHtml(d.summary)}\n")
        }
        val tabs1 = listOf(
            btn("Menu", "m:help:nav"),
            btn("SMS", "m:help:sms"),
            btn("Delete", "m:help:del")
        )
        val tabs2 = listOf(
            btn("Exports", "m:help:export"),
            btn("Device", "m:help:device"),
            btn("Admin", "m:help:admin")
        )
        val footer = listOf(
            btn("< Back", "m:home"),
            btn("Close", "m:close")
        )
        return sb.toString() to keyboard(tabs1, tabs2, footer)
    }

    fun renderConfirmCard(actionKey: String, title: String, impact: String): Pair<String, JSONObject> {
        val text = "<b>[WARN] CONFIRM: $title</b>\n$impact\n<i>Expires in 60s.</i>"
        val kb = keyboard(
            listOf(
                btn("Confirm $title", "x:$actionKey"),
                btn("Cancel", "m:home")
            )
        )
        return text to kb
    }

    fun renderDelAmbiguousCard(n: Int): Pair<String, JSONObject> {
        val text = "<b>[WARN] Clarify /del last $n</b>\nDid you mean the last <b>$n messages</b> or last <b>$n minutes</b>?"
        val kb = keyboard(
            listOf(
                btn("Last $n Messages", "a:del_cnt:$n"),
                btn("Last $n Minutes", "a:del_win:${n}m")
            ),
            listOf(btn("Cancel", "m:close"))
        )
        return text to kb
    }

    fun renderStatus(context: android.content.Context, db: AlarmsDatabase): Pair<String, JSONObject> {
        val cfg = db.getConfigSnapshot()
        val stats = db.getStatsSnapshot()
        val health = HealthMonitor.inspect(context)
        val tag = if (health.nominal) "[OK]" else "[WARN]"
        val sb = StringBuilder(512)
        sb.append("<b>$tag STATUS — ${PayloadFormatter.escapeHtml(cfg.deviceTag)}</b>\n<pre>")
        sb.append("Engine    : ${if (cfg.engineEnabled) "ACTIVE" else "PAUSED"}\n")
        sb.append("Power     : ${cfg.powerMode.id} (Anchor=${health.anchorActive})\n")
        sb.append("Sent/Fail : ${stats.totalSent} / ${stats.totalFailed}\n")
        sb.append("Pending   : Q=${stats.queuedCount} R=${stats.retryCount}\n")
        sb.append("Today Net : ${stats.todayBytesL3L4 / 1024L} KB (L3/L4)\n")
        sb.append("Avg Lat   : ${stats.avgLatencyMs} ms")
        sb.append("</pre>")
        if (!health.nominal) {
            sb.append("\n<b>Issues:</b>\n")
            for (iss in health.issues) {
                sb.append("• ${PayloadFormatter.escapeHtml(iss.title)}\n")
            }
        }
        val kb = keyboard(
            listOf(btn("Refresh", "m:status"), btn("Retry Failed", "a:retry")),
            listOf(btn("< Back", "m:home"), btn("Close", "m:close"))
        )
        return sb.toString() to kb
    }
}
