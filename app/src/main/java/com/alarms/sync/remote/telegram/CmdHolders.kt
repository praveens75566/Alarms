package com.alarms.sync.remote.telegram

import java.util.Locale
import java.util.regex.Pattern

/**
 * Lazy per-feature holder for Telegram Command tokenization, duration parsing,
 * @BotUsername targeting, and CSV formula-injection protection.
 */
object CmdHolders {
    val DURATION_PATTERN: Pattern by lazy {
        Pattern.compile("^(\\d+)\\s*([smhd])$", Pattern.CASE_INSENSITIVE)
    }

    val WHITESPACE_REGEX: Regex by lazy {
        Regex("\\s+")
    }

    data class ParsedCommand(
        val command: String, // normalized lowercase without leading '/' or @bot
        val argsRaw: String,
        val tokens: List<String>,
        val targetBot: String?
    )

    fun parseCommand(rawText: String, myBotUsername: String): ParsedCommand? {
        val trimmed = rawText.trim()
        if (!trimmed.startsWith("/")) return null
        val firstSpace = trimmed.indexOfFirst { it.isWhitespace() }
        val head = if (firstSpace == -1) trimmed.substring(1) else trimmed.substring(1, firstSpace)
        val argsRaw = if (firstSpace == -1) "" else trimmed.substring(firstSpace + 1).trim()

        val atIdx = head.indexOf('@')
        val cmdName = if (atIdx >= 0) head.substring(0, atIdx).lowercase(Locale.ROOT) else head.lowercase(Locale.ROOT)
        val targetBot = if (atIdx >= 0) head.substring(atIdx + 1).lowercase(Locale.ROOT) else null

        // If addressed to a different bot in a shared group, ignore
        if (targetBot != null && myBotUsername.isNotBlank() &&
            targetBot != myBotUsername.trimStart('@').lowercase(Locale.ROOT)
        ) {
            return null
        }

        val tokens = if (argsRaw.isEmpty()) emptyList() else argsRaw.split(WHITESPACE_REGEX)
        return ParsedCommand(cmdName, argsRaw, tokens, targetBot)
    }

    fun parseDurationMs(spec: String): Long? {
        val m = DURATION_PATTERN.matcher(spec.trim())
        if (!m.matches()) return null
        val num = m.group(1)?.toLongOrNull() ?: return null
        val unit = m.group(2)?.lowercase(Locale.ROOT) ?: return null
        return when (unit) {
            "s" -> num * 1_000L
            "m" -> num * 60_000L
            "h" -> num * 3_600_000L
            "d" -> num * 86_400_000L
            else -> null
        }
    }

    /**
     * Escapes CSV cells against spreadsheet formula injection (=, +, -, @, \t, \r)
     * and quotes commas/newlines/quotes cleanly.
     */
    fun escapeCsvCell(raw: String): String {
        val guarded = if (raw.isNotEmpty() && raw[0] in charArrayOf('=', '+', '-', '@', '\t', '\r')) {
            "'$raw"
        } else {
            raw
        }
        val escaped = guarded.replace("\"", "\"\"")
        return "\"$escaped\""
    }
}
