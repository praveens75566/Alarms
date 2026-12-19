package com.alarms.sync

import com.alarms.sync.channels.SmsUsageMonitor
import com.alarms.sync.engine.capture.PduParser
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class PduAndQuotaTest {

    @Before
    fun setUp() {
        SmsUsageMonitor.resetForTests()
    }

    @Test
    fun parseGsmUdhConcat_8BitAnd16BitHeaders() {
        val udh8 = byteArrayOf(0x05, 0x00, 0x03, 0x2A, 0x03, 0x02)
        val r8 = PduParser.parseGsmUdhConcat(udh8)
        assertNotNull(r8)
        assertEquals(0x2A, r8!!.refNum)
        assertEquals(3, r8.totalParts)
        assertEquals(2, r8.seqNum)

        val udh16 = byteArrayOf(0x06, 0x08, 0x04, 0x12, 0x34, 0x02, 0x01)
        val r16 = PduParser.parseGsmUdhConcat(udh16)
        assertNotNull(r16)
        assertEquals(0x1234, r16!!.refNum)
        assertEquals(2, r16.totalParts)
        assertEquals(1, r16.seqNum)

        assertNull(PduParser.parseGsmUdhConcat(byteArrayOf(0x01, 0x02)))
    }

    @Test
    fun smsUsageMonitor_dualCapP0ReserveAnd3sPacing() {
        var now = 10_000L
        // Non-OTP paced >= 3s apart
        val q1 = SmsUsageMonitor.checkAndReserve(null, 1, 1, isP0Otp = false, nowMonoMs = now)
        assertTrue(q1.allowed)

        val tooFast = SmsUsageMonitor.checkAndReserve(null, 1, 1, isP0Otp = false, nowMonoMs = now + 1_000L)
        assertFalse(tooFast.allowed)
        assertTrue(tooFast.waitMs >= 1_500L)

        // Fill up to non-OTP limit (20 - 5 P0 reserve = 15 segments in 60s)
        for (i in 1 until 15) {
            now += 3_100L
            val res = SmsUsageMonitor.checkAndReserve(null, 1, 1, isP0Otp = false, nowMonoMs = now)
            assertTrue("Expected non-OTP segment $i allowed", res.allowed)
        }

        // 16th non-OTP segment in < 60s must be blocked to preserve 5 P0 OTP segments
        val blockedNonOtp = SmsUsageMonitor.checkAndReserve(null, 1, 1, isP0Otp = false, nowMonoMs = now + 3_500L)
        assertFalse(blockedNonOtp.allowed)

        // Meanwhile P0 OTP can still use the 5 reserved segments immediately
        val p0Allowed = SmsUsageMonitor.checkAndReserve(null, 1, 2, isP0Otp = true, nowMonoMs = now + 100L)
        assertTrue(p0Allowed.allowed)
        assertTrue(p0Allowed.status.warningActive)
    }
}
