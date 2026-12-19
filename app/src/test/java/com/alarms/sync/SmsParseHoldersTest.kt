package com.alarms.sync

import com.alarms.sync.engine.routing.SmsParseHolders
import org.junit.Assert.*
import org.junit.Test

class SmsParseHoldersTest {

    @Test
    fun extractOtp_englishAndHindi() {
        assertEquals("492817", SmsParseHolders.extractOtp("Your verification code is 492817 for login."))
        assertEquals("839201", SmsParseHolders.extractOtp("आपका ओटीपी 839201 है। इसे साझा न करें।"))
        assertEquals("1234", SmsParseHolders.extractOtp("OTP: 1234 expires in 5 min"))
        assertEquals("654321", SmsParseHolders.extractOtp("Use 654321 to verify your account"))
        assertNull(SmsParseHolders.extractOtp("Hello team, meeting moved to 4 PM tomorrow."))
    }

    @Test
    fun stripBidiOverrides_removesTrojanSourceChars() {
        val spoofed = "BANK\u202E1234\u202C-ALERT\u2066!"
        assertEquals("BANK1234-ALERT!", SmsParseHolders.stripBidiOverrides(spoofed))
    }

    @Test
    fun sanitizeGsm7Basic_keepsSingleSeptetOnly() {
        val raw = "Relay—01 € [Test] “OK”"
        val clean = SmsParseHolders.sanitizeGsm7Basic(raw)
        assertFalse(clean.contains('€'))
        assertFalse(clean.contains('['))
        assertFalse(clean.contains('—'))
        assertEquals("Relay-01 E (Test) \"OK\"", clean)
    }

    @Test
    fun clampSmscTimestamp_withinAndOutside10Min() {
        val recv = 1_700_000_000_000L
        val validSmsc = recv - 120_000L
        val ok = SmsParseHolders.clampSmscTimestamp(validSmsc, recv)
        assertFalse(ok.smscSkewed)
        assertEquals(validSmsc, ok.anchorTs)

        val skewedSmsc = recv - (20 * 60_000L)
        val clamped = SmsParseHolders.clampSmscTimestamp(skewedSmsc, recv)
        assertTrue(clamped.smscSkewed)
        assertEquals(recv, clamped.anchorTs)

        val zeroSmsc = SmsParseHolders.clampSmscTimestamp(0L, recv)
        assertTrue(zeroSmsc.smscSkewed)
        assertEquals(recv, zeroSmsc.anchorTs)
    }

    @Test
    fun normalizeBodyAndComputeHash_matchesAcrossCrlfAndLf() {
        val a = SmsParseHolders.normalizeBodyForDedup("Line1\r\nLine2  ")
        val b = SmsParseHolders.normalizeBodyForDedup("Line1\nLine2")
        assertEquals(a, b)
        assertEquals(SmsParseHolders.computeBodyHash(a), SmsParseHolders.computeBodyHash(b))
    }

    @Test
    fun applyMaskRegexSafe_abortsCatastrophicBacktrackingWithinBudget() {
        val evilInput = "a".repeat(28) + "!"
        val t0 = System.nanoTime()
        val masked = SmsParseHolders.applyMaskRegexSafe(
            body = evilInput,
            maskRegex = "(a+)+b",
            timeoutMs = 50L,
            monoClockMs = { System.nanoTime() / 1_000_000L }
        )
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertEquals(evilInput, masked)
        assertTrue("ReDoS guard took too long: ${elapsedMs}ms", elapsedMs < 350L)
    }
}
