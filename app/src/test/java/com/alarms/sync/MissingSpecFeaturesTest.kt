package com.alarms.sync

import com.alarms.sync.core.model.ChannelType
import com.alarms.sync.engine.capture.PduParser
import com.alarms.sync.engine.routing.OutboxDispatcher
import com.alarms.sync.engine.routing.RoutingEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MissingSpecFeaturesTest {

    @Test
    fun perRuleAndGlobalMaskingApplyAndDeduplicate() {
        val body = "Card 1234567890123456 PIN 9988 ref ABC123"
        val masked = RoutingEngine.applyMaskPatterns(
            body = body,
            ruleMasks = listOf("\\b\\d{12,16}\\b", "PIN\\s+\\d{4}"),
            globalMask = "\\b\\d{12,16}\\b",
            monoClockMs = { System.nanoTime() / 1_000_000L }
        )
        assertFalse(masked.contains("1234567890123456"))
        assertFalse(masked.contains("9988"))
        assertTrue(masked.contains("ABC123"))
        assertTrue(masked.contains("***"))
    }

    @Test
    fun unmatchedRuleDestinationsDoNotLeakToActiveChannels() {
        val active = setOf(ChannelType.WEBHOOK, ChannelType.TELEGRAM)
        assertEquals(emptySet<ChannelType>(), RoutingEngine.resolveTargetChannels(emptySet(), active))
        assertEquals(
            setOf(ChannelType.TELEGRAM),
            RoutingEngine.resolveTargetChannels(setOf(ChannelType.TELEGRAM, ChannelType.SMTP), active)
        )
    }

    @Test
    fun halfOpenCircuitBreakerAllowsOnlySingleProbe() {
        val cb = OutboxDispatcher.CircuitBreakerState()
        val t0 = 1_000L

        assertEquals(OutboxDispatcher.BreakerGate.ALLOW_CLOSED, cb.tryAcquire(t0))

        // 5 consecutive failures open breaker for 120s
        repeat(4) { assertFalse(cb.onFailure(t0)) }
        assertTrue(cb.onFailure(t0))

        // During cooldown all jobs are blocked
        assertEquals(OutboxDispatcher.BreakerGate.BLOCK_OPEN, cb.tryAcquire(t0 + 60_000L))

        // After cooldown exactly ONE half-open probe is allowed; concurrent callers block
        val afterCooldown = t0 + 120_001L
        assertEquals(OutboxDispatcher.BreakerGate.ALLOW_HALF_OPEN_PROBE, cb.tryAcquire(afterCooldown))
        assertEquals(OutboxDispatcher.BreakerGate.BLOCK_HALF_OPEN_BUSY, cb.tryAcquire(afterCooldown + 10L))

        // Failed probe immediately reopens cooldown and clears probe-running flag
        assertTrue(cb.onFailure(afterCooldown + 50L))
        assertEquals(OutboxDispatcher.BreakerGate.BLOCK_OPEN, cb.tryAcquire(afterCooldown + 100L))

        // Successful probe after second cooldown closes breaker completely
        val afterSecond = afterCooldown + 120_051L
        assertEquals(OutboxDispatcher.BreakerGate.ALLOW_HALF_OPEN_PROBE, cb.tryAcquire(afterSecond))
        cb.onSuccess()
        assertEquals(OutboxDispatcher.BreakerGate.ALLOW_CLOSED, cb.tryAcquire(afterSecond + 1L))
        assertEquals(OutboxDispatcher.BreakerGate.ALLOW_CLOSED, cb.tryAcquire(afterSecond + 2L))
    }

    @Test
    fun stormBurstDetectionAndDigestFormatting() {
        val now = 20_000L
        val underThreshold = (1..8).map { now - (it * 500L) }
        val overThreshold = (1..9).map { now - (it * 500L) }
        val oldIgnored = (1..12).map { now - 15_000L }

        assertFalse(RoutingEngine.isStormBurst(underThreshold, now))
        assertTrue(RoutingEngine.isStormBurst(overThreshold, now))
        assertFalse(RoutingEngine.isStormBurst(oldIgnored, now))

        val digest = RoutingEngine.formatStormDigestBody(
            items = listOf(
                RoutingEngine.StormItem("INFO", "Promo 1", 1),
                RoutingEngine.StormItem("SHOP", "Order shipped", 2)
            ),
            overflowCount = 3
        )
        assertTrue(digest.contains("5 non-OTP SMS coalesced"))
        assertTrue(digest.contains("[SIM1] INFO: Promo 1"))
        assertTrue(digest.contains("[SIM2] SHOP: Order shipped"))
        assertTrue(digest.contains("3 more suppressed"))
    }

    @Test
    fun raw3gppTpUdhiParsesConcatHeaderAndRejectsPlainSms() {
        // Minimal 3GPP SMS-DELIVER PDU with TP-UDHI = 0x44 (bit 6 set), 8-bit concat IEI 0x00 (ref=0x2A, total=3, seq=2)
        val pduWithUdh = byteArrayOf(
            0x00,                   // SMSC len = 0
            0x44,                   // First octet (TP-UDHI set)
            0x04,                   // TP-OA length in semi-octets (4 digits -> 2 bytes)
            0x91.toByte(),          // TP-OA TOA
            0x21, 0x43,             // TP-OA addr
            0x00,                   // TP-PID
            0x00,                   // TP-DCS
            0x22, 0x10, 0x10, 0x10, 0x00, 0x00, 0x00, // TP-SCTS (7 bytes)
            0x08,                   // TP-UDL
            0x05, 0x00, 0x03, 0x2A, 0x03, 0x02,       // UDHL=5, IEI=0x00, IEDL=3, ref=0x2A, total=3, seq=2
            0x41, 0x42              // payload bytes
        )
        val parsed = PduParser.parseRaw3gppTpUdhi(pduWithUdh)
        assertNotNull(parsed)
        assertEquals(0x2A, parsed!!.refNum)
        assertEquals(3, parsed.totalParts)
        assertEquals(2, parsed.seqNum)

        val pduWithoutUdhi = pduWithUdh.copyOf().apply { this[1] = 0x04 }
        assertNull(PduParser.parseRaw3gppTpUdhi(pduWithoutUdhi))
    }
}
