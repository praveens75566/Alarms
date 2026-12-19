package com.alarms.sync.remote.telegram

import com.alarms.sync.core.model.ConfigSnapshot

/**
 * Unified CommandRegistry powering:
 * 1) Registered 10-item Telegram Bot "/" Menu (setMyCommands)
 * 2) Telegram interactive /help categories & /help <cmd>
 * 3) Searchable In-App Command Manual with live status & 1-tap Copy Syntax
 */
object CommandRegistry {

    enum class Category(val id: String, val label: String) {
        NAV("nav", "Menu & Status"),
        SMS("sms", "Send & Reply"),
        DELETE("del", "Delete & Reset"),
        EXPORT("export", "Messages & Logs"),
        DEVICE("device", "Device & GPS"),
        ADMIN("admin", "Engine & Config")
    }

    data class CommandDoc(
        val name: String,
        val category: Category,
        val syntax: String,
        val summary: String,
        val capabilityCheck: (ConfigSnapshot) -> Boolean = { true },
        val capabilityLabel: String = "Always Ready"
    )

    val REGISTERED_10_COMMANDS: List<Pair<String, String>> = listOf(
        "menu" to "Open tap-first remote dashboard",
        "settings" to "Edit channels, poller & rules",
        "status" to "Live engine, anchor & queue stats",
        "send" to "Send SMS via SIM 1 or SIM 2",
        "del" to "Delete SMS by #Ref, count or time",
        "logs" to "Latest 10 logs or --txt/--csv export",
        "messages" to "Recent messages or --txt/--csv export",
        "device" to "Hardware, SIM, battery & net info",
        "location" to "Fetch GPS coordinates & address",
        "help" to "Interactive command reference"
    )

    val ALL_COMMANDS: List<CommandDoc> = listOf(
        CommandDoc("menu", Category.NAV, "/menu", "Open tap-first self-editing remote dashboard.", { it.tgRemoteEnabled }, "Remote Control"),
        CommandDoc("settings", Category.NAV, "/settings", "Open remote configuration panels.", { it.tgRemoteEnabled }, "Remote Control"),
        CommandDoc("status", Category.NAV, "/status", "Show engine, anchor, queue, and circuit status.", { it.tgCapRead }, "Read"),
        CommandDoc("ping", Category.NAV, "/ping", "Fast connectivity & latency pong."),
        CommandDoc("help", Category.NAV, "/help [cat|cmd|all]", "Interactive category tabs or command details."),

        CommandDoc("send", Category.SMS, "/send <number> <text>", "Send SMS via default primary SIM.", { it.tgCapSendSms }, "Send SMS"),
        CommandDoc("s1", Category.SMS, "/s1 <number> <text>", "Send SMS explicitly via SIM 1.", { it.tgCapSendSms }, "Send SMS"),
        CommandDoc("s2", Category.SMS, "/s2 <number> <text>", "Send SMS explicitly via SIM 2.", { it.tgCapSendSms }, "Send SMS"),
        CommandDoc("r", Category.SMS, "/r <text>", "Swipe-reply to forwarded SMS to reply to sender.", { it.tgCapSendSms }, "Send SMS"),
        CommandDoc("r1", Category.SMS, "/r1 <text>", "Swipe-reply via SIM 1.", { it.tgCapSendSms }, "Send SMS"),
        CommandDoc("r2", Category.SMS, "/r2 <text>", "Swipe-reply via SIM 2.", { it.tgCapSendSms }, "Send SMS"),

        CommandDoc("del", Category.DELETE, "/del [#Ref | last <n>m|h|s | last <n> msg | count <n>]", "Delete forwarded messages locally & from inbox if ROLE_SMS.", { it.tgCapDeleteSms }, "Delete SMS"),
        CommandDoc("delete all", Category.DELETE, "/delete all", "60s-confirmed wipe of all stored messages.", { it.tgCapDeleteSms }, "Delete SMS"),
        CommandDoc("reset all messages", Category.DELETE, "/reset all messages", "60s-confirmed wipe of messages, queue, dedup & logs (keeps settings/PIN).", { it.tgCapDeleteSms }, "Delete SMS"),

        CommandDoc("get all messages", Category.EXPORT, "/get all messages [--txt|--csv]", "Stream messages inline (<3800B) or paced file export.", { it.tgCapRead }, "Read"),
        CommandDoc("messages", Category.EXPORT, "/messages [--txt|--csv]", "Alias for /get all messages.", { it.tgCapRead }, "Read"),
        CommandDoc("get logs", Category.EXPORT, "/get logs [--txt|--csv]", "Latest 10 logs inline, or up to 100 via --txt/--csv.", { it.tgCapRead }, "Read"),
        CommandDoc("logs", Category.EXPORT, "/logs [--txt|--csv]", "Alias for /get logs.", { it.tgCapRead }, "Read"),
        CommandDoc("get stats", Category.EXPORT, "/get stats", "Latency, L3/L4 wire bytes, sent/fail & quota summary.", { it.tgCapRead }, "Read"),

        CommandDoc("get device info", Category.DEVICE, "/get device info [--fresh-loc]", "SIM 1/2, radio dBm, SoC, RAM, thermal, net & L3/L4 stats.", { it.tgCapRead }, "Read"),
        CommandDoc("device", Category.DEVICE, "/device [--fresh-loc]", "Alias for /get device info.", { it.tgCapRead }, "Read"),
        CommandDoc("get location", Category.DEVICE, "/get location [fast|deep] [--addr]", "Native GPS fix + Google Maps link + optional address.", { it.tgCapLocation }, "Location"),
        CommandDoc("location", Category.DEVICE, "/location [fast|deep] [--addr]", "Alias for /get location.", { it.tgCapLocation }, "Location"),

        CommandDoc("queue", Category.ADMIN, "/queue", "Inspect pending/retry/failed delivery jobs.", { it.tgCapRead }, "Read"),
        CommandDoc("retry", Category.ADMIN, "/retry", "Re-queue all failed/retrying delivery jobs immediately.", { it.tgCapControl }, "Engine Control"),
        CommandDoc("purge_failed", Category.ADMIN, "/purge_failed", "Drop permanently failed & expired jobs.", { it.tgCapControl }, "Engine Control"),
        CommandDoc("sync", Category.ADMIN, "/sync [hrs]", "Catch up missed inbox SMS within optional hours window.", { it.tgCapControl }, "Engine Control"),
        CommandDoc("pause", Category.ADMIN, "/pause [10m|1h]", "Pause forwarding temporarily or indefinitely.", { it.tgCapControl }, "Engine Control"),
        CommandDoc("resume", Category.ADMIN, "/resume", "Resume forwarding and flush outbox.", { it.tgCapControl }, "Engine Control"),
        CommandDoc("reset_cb", Category.ADMIN, "/reset_cb <webhook|telegram|sms|smtp|all>", "Reset tripped channel circuit breaker.", { it.tgCapControl }, "Engine Control"),
        CommandDoc("get config", Category.ADMIN, "/get config [section]", "Inspect live configuration (secrets masked).", { it.tgCapRead }, "Read"),
        CommandDoc("set", Category.ADMIN, "/set <key> <value>", "Live hot-reload setting (e.g. power_mode, auto_delete, del_default).", { it.tgCapWriteConfig }, "Write Config"),
        CommandDoc("test", Category.ADMIN, "/test <webhook|smtp|sms|all|e2e> [--live-sms] [--txt]", "Run live channel probe or 10-phase E2E test.", { it.tgCapControl }, "Engine Control"),
        CommandDoc("export_config", Category.ADMIN, "/export_config <pass>", "Export encrypted .almbak config via Telegram document.", { it.tgCapWriteConfig }, "Write Config"),
        CommandDoc("auth", Category.ADMIN, "/auth <pin>", "Unlock remote session for 10 min when PIN auth is required."),
        CommandDoc("full_shutdown", Category.ADMIN, "/full_shutdown", "60s-confirmed complete stealth shutdown.", { it.tgCapControl }, "Engine Control")
    )

    fun filter(query: String): List<CommandDoc> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return ALL_COMMANDS
        return ALL_COMMANDS.filter {
            it.name.contains(q) || it.syntax.lowercase().contains(q) || it.summary.lowercase().contains(q)
        }
    }
}
