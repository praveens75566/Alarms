package com.alarms.sync

import com.alarms.sync.core.net.StaleDns
import com.alarms.sync.engine.routing.RoutingEngine
import com.alarms.sync.engine.routing.SmsParseHolders
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM unit tests verifying zero-allocation fast paths, caching correctness,
 * and behavioral equivalence of optimization changes.
 */
class OptimizationEfficiencyTest {

    @Test
    fun staleDns_isIpLiteral_acceptsValidAndRejectsInvalid() {
        assertTrue(StaleDns.isIpLiteral("127.0.0.1"))
        assertTrue(StaleDns.isIpLiteral("255.255.255.0"))
        assertTrue(StaleDns.isIpLiteral("0.0.0.0"))
        assertTrue(StaleDns.isIpLiteral("64:ff9b::1.2.3.4"))
        assertTrue(StaleDns.isIpLiteral("::1"))

        assertFalse(StaleDns.isIpLiteral(""))
        assertFalse(StaleDns.isIpLiteral("256.1.1.1"))
        assertFalse(StaleDns.isIpLiteral("1.2.3"))
        assertFalse(StaleDns.isIpLiteral("1.2.3.4.5"))
        assertFalse(StaleDns.isIpLiteral("1..2.3"))
        assertFalse(StaleDns.isIpLiteral("1.2.3."))
        assertFalse(StaleDns.isIpLiteral(".1.2.3"))
        assertFalse(StaleDns.isIpLiteral("example.com"))
        assertFalse(StaleDns.isIpLiteral("1234.1.1.1"))
        assertFalse(StaleDns.isIpLiteral("1.2.3.a"))
    }

    @Test
    fun stripBidiOverrides_returnsSameInstanceWhenCleanAndStripsWhenPresent() {
        val clean = "HDFCBK-Alert 123456"
        assertSame(clean, SmsParseHolders.stripBidiOverrides(clean))

        val empty = ""
        assertSame(empty, SmsParseHolders.stripBidiOverrides(empty))

        val spoofed = "HDFC\u202EBK\u2066-OTP\u2069"
        assertEquals("HDFCBK-OTP", SmsParseHolders.stripBidiOverrides(spoofed))
    }

    @Test
    fun sanitizeGsm7Basic_mapsExtendedCharsAndReplacesNonGsm7WithSpace() {
        assertEquals("", SmsParseHolders.sanitizeGsm7Basic(""))
        val input = "Price €100 [OK] {A} — ‘hi’ “yo” … • ^ \\ ~ | 😀"
        val expected = "Price E100 (OK) (A) - 'hi' \"yo\" . *   / - /  "
        // Emoji 😀 is a surrogate pair (2 UTF-16 chars), so verify mapped prefix and trimmed spacing
        val actual = SmsParseHolders.sanitizeGsm7Basic(input)
        assertTrue(actual.startsWith("Price E100 (OK) (A) - 'hi' \"yo\" . *   / - / "))
        assertFalse(actual.contains("€"))
        assertFalse(actual.contains("😀"))
        assertEquals(input.length, actual.length)
        assertEquals(expected.trimEnd(), actual.trimEnd())
    }

    @Test
    fun computeBodyHash_isDeterministicLowercaseSha256AcrossRepeatedCalls() {
        val first = SmsParseHolders.computeBodyHash("Your OTP is 123456")
        val second = SmsParseHolders.computeBodyHash("Your OTP is 123456")
        val other = SmsParseHolders.computeBodyHash("Different message")

        assertEquals(64, first.length)
        assertEquals(first, second)
        assertTrue(first.all { it in '0'..'9' || it in 'a'..'f' })
        assertFalse(first == other)
        // Known SHA-256 for empty string
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            SmsParseHolders.computeBodyHash("")
        )
    }

    @Test
    fun cachedRegexMaskAndMatch_workAcrossRepeatedCallsAndAfterCacheClear() {
        val clock = { 0L }
        val body = "Card 1234-5678-9012 charged"
        val regex = "\\d{4}-\\d{4}-\\d{4}"

        assertEquals("Card *** charged", SmsParseHolders.applyMaskRegexSafe(body, regex, monoClockMs = clock))
        assertEquals("Card *** charged", SmsParseHolders.applyMaskRegexSafe(body, regex, monoClockMs = clock))
        assertTrue(SmsParseHolders.matchesRegexSafe(body, "CARD\\s+\\d{4}", monoClockMs = clock))
        assertFalse(SmsParseHolders.matchesRegexSafe(body, "DEBIT\\s+\\d{4}", monoClockMs = clock))

        SmsParseHolders.clearRegexCache()

        assertEquals("Card *** charged", SmsParseHolders.applyMaskRegexSafe(body, regex, monoClockMs = clock))
        assertTrue(SmsParseHolders.matchesRegexSafe(body, "card\\s+\\d{4}", monoClockMs = clock))
    }

    @Test
    fun applyMaskPatterns_returnsSameInstanceWhenNoMasksConfigured() {
        val clock = { 0L }
        val body = "Hello world 42"
        assertSame(body, RoutingEngine.applyMaskPatterns(body, emptyList(), "", monoClockMs = clock))
        assertSame(body, RoutingEngine.applyMaskPatterns(body, emptyList(), "   ", monoClockMs = clock))
        assertEquals(
            "Hello world ***",
            RoutingEngine.applyMaskPatterns(body, listOf("\\d+"), "\\d+", monoClockMs = clock)
        )
    }
}
