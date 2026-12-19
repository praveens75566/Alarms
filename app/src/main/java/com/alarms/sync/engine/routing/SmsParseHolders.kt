package com.alarms.sync.engine.routing

import android.os.SystemClock
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Pattern
import kotlin.math.abs

/**
 * Lazy per-feature holder for pre-compiled Regex Patterns, ReDoS guard,
 * GSM-7 sanitizer, Bidi defense, and SMSC-clamped dedup helpers.
 */
object SmsParseHolders {
    // OTP patterns: matches 4-8 digit codes paired with OTP/verification/Hindi cues, or standalone 6-digit tokens with context
    val OTP_CONTEXT_PATTERN: Pattern by lazy {
        Pattern.compile(
            "(?i)(?:otp|one[- ]?time\\s*(?:password|passcode|pin|code)|verification\\s*code|security\\s*code|auth\\s*code|passcode|pin|code|ओटीपी|कोड)[^0-9\\n]{0,24}?([0-9]{4,8})\\b|\\b([0-9]{4,8})\\b[^0-9\\n]{0,20}?(?:is\\s+your|otp|verification|code|pin|ओटीपी)",
            Pattern.CASE_INSENSITIVE
        )
    }

    val OTP_FALLBACK_6_PATTERN: Pattern by lazy {
        Pattern.compile("(?<!\\d)(\\d{6})(?!\\d)")
    }

    val WHITESPACE_COLLAPSE: Pattern by lazy {
        Pattern.compile("\\s+")
    }

    val CRLF_PATTERN: Pattern by lazy {
        Pattern.compile("\\r\\n?")
    }

    private const val MAX_CACHED_PATTERNS = 64
    private val maskPatternCache = ConcurrentHashMap<String, Pattern>()
    private val matchPatternCache = ConcurrentHashMap<String, Pattern>()
    private val sha256Local = object : ThreadLocal<MessageDigest>() {
        override fun initialValue(): MessageDigest = MessageDigest.getInstance("SHA-256")
    }
    private val HEX_DIGITS = "0123456789abcdef".toCharArray()

    private const val GSM7_BASIC_CHARS =
        "@£\$¥èéùìòÇ\nØø\rÅåΔ_ΦΓΛΩΠΨΣΘΞ ÆæßÉ !\"#¤%&'()*+,-./0123456789:;<=>?¡ABCDEFGHIJKLMNOPQRSTUVWXYZÄÖÑÜ§¿abcdefghijklmnopqrstuvwxyzäöñüà"

    private val GSM7_ASCII_TABLE = BooleanArray(128).apply {
        for (i in 0 until 128) {
            val ch = i.toChar()
            this[i] = GSM7_BASIC_CHARS.indexOf(ch) >= 0 || ch in ' '..'~'
        }
    }

    private fun mapNonGsm7Char(ch: Char): Char = when (ch) {
        '^' -> ' '
        '{' -> '('
        '}' -> ')'
        '\\' -> '/'
        '[' -> '('
        ']' -> ')'
        '~' -> '-'
        '|' -> '/'
        '€' -> 'E'
        '’', '‘' -> '\''
        '“', '”' -> '"'
        '—', '–' -> '-'
        '•' -> '*'
        '…' -> '.'
        else -> ch
    }

    fun clearRegexCache() {
        maskPatternCache.clear()
        matchPatternCache.clear()
    }

    private fun getOrCompileMaskPattern(regex: String): Pattern? {
        maskPatternCache[regex]?.let { return it }
        return try {
            val compiled = Pattern.compile(regex)
            if (maskPatternCache.size >= MAX_CACHED_PATTERNS) maskPatternCache.clear()
            maskPatternCache[regex] = compiled
            compiled
        } catch (_: Throwable) {
            null
        }
    }

    private fun getOrCompileMatchPattern(regex: String): Pattern? {
        matchPatternCache[regex]?.let { return it }
        return try {
            val compiled = Pattern.compile(regex, Pattern.CASE_INSENSITIVE)
            if (matchPatternCache.size >= MAX_CACHED_PATTERNS) matchPatternCache.clear()
            matchPatternCache[regex] = compiled
            compiled
        } catch (_: Throwable) {
            null
        }
    }

    fun extractOtp(body: String): String? {
        if (body.isBlank()) return null
        val m = OTP_CONTEXT_PATTERN.matcher(body)
        if (m.find()) {
            val g1 = m.group(1)
            val g2 = m.group(2)
            return g1 ?: g2
        }
        // Check if message contains strong banking/auth cues for 6-digit fallback
        val lower = body.lowercase(Locale.ROOT)
        if (lower.contains("verify") || lower.contains("login") || lower.contains("txn") ||
            lower.contains("debit") || lower.contains("password") || lower.contains("secret")
        ) {
            val m6 = OTP_FALLBACK_6_PATTERN.matcher(body)
            if (m6.find()) return m6.group(1)
        }
        return null
    }

    /**
     * Strips Unicode Bidi override/isolate code points (U+202A..U+202E, U+2066..U+2069)
     * for single-line headers/senders to defeat Trojan Source / RTL spoofing.
     */
    fun stripBidiOverrides(input: String): String {
        val len = input.length
        if (len == 0) return input
        var firstBad = -1
        for (i in 0 until len) {
            val code = input[i].code
            if ((code in 0x202A..0x202E) || (code in 0x2066..0x2069)) {
                firstBad = i
                break
            }
        }
        if (firstBad < 0) return input
        val sb = StringBuilder(len)
        sb.append(input, 0, firstBad)
        for (i in firstBad + 1 until len) {
            val ch = input[i]
            val code = ch.code
            if (!((code in 0x202A..0x202E) || (code in 0x2066..0x2069))) {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    /**
     * Sanitizes app-generated SMS prefixes, device tags, and footer labels strictly to GSM-7 basic 1-septet characters
     * (avoiding accidental UCS-2 70-char segmentation), while leaving intercepted SMS bodies untouched.
     */
    fun sanitizeGsm7Basic(input: String): String {
        val len = input.length
        if (len == 0) return input
        val sb = StringBuilder(len)
        for (i in 0 until len) {
            val mapped = mapNonGsm7Char(input[i])
            val code = mapped.code
            if ((code < 128 && GSM7_ASCII_TABLE[code]) || (code >= 128 && GSM7_BASIC_CHARS.indexOf(mapped) >= 0)) {
                sb.append(mapped)
            } else {
                sb.append(' ')
            }
        }
        return sb.toString()
    }

    /**
     * Normalizes sender: preserves E.164 digits with leading '+' or uppercases DLT header IDs.
     */
    fun normalizeSender(sender: String): String {
        val clean = stripBidiOverrides(sender).trim()
        if (clean.isEmpty()) return "UNKNOWN"
        val digitsOnly = clean.filter { it.isDigit() || it == '+' }
        return if (digitsOnly.length >= 7 && (clean.startsWith("+") || clean.all { it.isDigit() || it == ' ' || it == '-' || it == '(' || it == ')' })) {
            digitsOnly
        } else {
            clean.uppercase(Locale.ROOT)
        }
    }

    fun normalizeBodyForDedup(body: String): String =
        CRLF_PATTERN.matcher(body).replaceAll("\n").trim()

    fun computeBodyHash(normalizedBody: String): String {
        val md = sha256Local.get() ?: MessageDigest.getInstance("SHA-256")
        md.reset()
        val bytes = md.digest(normalizedBody.toByteArray(StandardCharsets.UTF_8))
        val hex = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            hex[i * 2] = HEX_DIGITS[v ushr 4]
            hex[i * 2 + 1] = HEX_DIGITS[v and 0x0F]
        }
        return String(hex)
    }

    data class ClampedTimestamp(val anchorTs: Long, val smscSkewed: Boolean)

    /**
     * Carrier SMSC-clamped deduplication anchor:
     * Uses smscTs ONLY when |smscTs - recvTs| <= 10 min; otherwise clamps to recvTs and marks smscSkewed=true.
     */
    fun clampSmscTimestamp(smscTs: Long, recvTs: Long): ClampedTimestamp {
        if (smscTs <= 0L) return ClampedTimestamp(recvTs, true)
        val diff = abs(smscTs - recvTs)
        return if (diff <= 10L * 60_000L) {
            ClampedTimestamp(smscTs, false)
        } else {
            ClampedTimestamp(recvTs, true)
        }
    }

    /**
     * 50 ms ReDoS-guarded regex masking/matching using an interruptible CharSequence.
     */
    fun applyMaskRegexSafe(
        body: String,
        maskRegex: String,
        timeoutMs: Long = 50L,
        monoClockMs: () -> Long = { SystemClock.elapsedRealtime() }
    ): String {
        if (maskRegex.isBlank() || body.isEmpty()) return body
        val pattern = getOrCompileMaskPattern(maskRegex) ?: return body
        return try {
            val deadline = monoClockMs() + timeoutMs
            val seq = TimeoutCharSequence(body, deadline, monoClockMs)
            pattern.matcher(seq).replaceAll("***")
        } catch (_: RegexTimeoutException) {
            body
        } catch (_: Throwable) {
            body
        }
    }

    fun matchesRegexSafe(
        text: String,
        regex: String,
        timeoutMs: Long = 50L,
        monoClockMs: () -> Long = { SystemClock.elapsedRealtime() }
    ): Boolean {
        if (regex.isBlank()) return true
        val pattern = getOrCompileMatchPattern(regex) ?: return false
        return try {
            val deadline = monoClockMs() + timeoutMs
            val seq = TimeoutCharSequence(text, deadline, monoClockMs)
            pattern.matcher(seq).find()
        } catch (_: Throwable) {
            false
        }
    }

    private class RegexTimeoutException : RuntimeException("Regex exceeded time budget")

    private class TimeoutCharSequence(
        private val inner: CharSequence,
        private val deadlineMonoMs: Long,
        private val monoClockMs: () -> Long
    ) : CharSequence {
        private var checks = 0
        override val length: Int get() = inner.length
        override fun get(index: Int): Char {
            if ((++checks and 0xFF) == 0 && monoClockMs() > deadlineMonoMs) {
                throw RegexTimeoutException()
            }
            return inner[index]
        }

        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
            TimeoutCharSequence(inner.subSequence(startIndex, endIndex), deadlineMonoMs, monoClockMs)

        override fun toString(): String = inner.toString()
    }
}
