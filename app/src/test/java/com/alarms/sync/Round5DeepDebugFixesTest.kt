package com.alarms.sync

import com.alarms.sync.core.model.ChannelType
import com.alarms.sync.core.model.ConfigSnapshot
import com.alarms.sync.core.model.InboundMessage
import com.alarms.sync.core.security.PinManager
import com.alarms.sync.engine.routing.OutboxDispatcher
import com.alarms.sync.engine.routing.PayloadFormatter
import com.alarms.sync.engine.routing.RoutingEngine
import com.alarms.sync.remote.telegram.CmdHolders
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Round5DeepDebugFixesTest {

    @Test
    fun payloadFormatter_stripsCrLfFromEmailSubject() {
        val cfg = ConfigSnapshot(deviceTag = "Phone\r\nBcc:evil@example.com")
        val msg = InboundMessage(
            id = 1L,
            refId = 42L,
            sender = "HDFC\r\nReply-To:spoof@example.com",
            normalizedSender = "HDFC",
            body = "OTP 123456",
            simSlot = 1,
            subId = 1,
            smscTimestampMs = 1_700_000_000_000L,
            receivedTimestampMs = 1_700_000_001_000L,
            takeoverTimestampMs = 1_700_000_002_000L,
            dedupAnchorTs = 1_700_000_000_000L,
            smscSkewed = false,
            bodyHash = "hash",
            systemSmsId = 10L,
            tgMessageId = 0L,
            isOtp = true,
            otpCode = "123456",
            isDeleted = false
        )
        val subject = PayloadFormatter.formatEmailSubject(cfg, msg, 1)
        assertFalse(subject.contains('\r'))
        assertFalse(subject.contains('\n'))
        assertTrue(subject.startsWith("[Phone  Bcc:evil@example.com]"))
    }

    @Test
    fun routingEngine_stormBurstAndChannelResolutionWork() {
        val now = 1_000_000L
        val atThreshold = List(10) { now - it * 500L }
        val overThreshold = List(11) { now - it * 500L }
        assertFalse(RoutingEngine.isStormBurst(atThreshold, now, windowMs = 60_000L, threshold = 10))
        assertTrue(RoutingEngine.isStormBurst(overThreshold, now, windowMs = 60_000L, threshold = 10))

        val active = setOf(ChannelType.WEBHOOK, ChannelType.TELEGRAM)
        assertEquals(emptySet<ChannelType>(), RoutingEngine.resolveTargetChannels(emptySet(), active))
        assertEquals(
            setOf(ChannelType.TELEGRAM),
            RoutingEngine.resolveTargetChannels(setOf(ChannelType.TELEGRAM, ChannelType.SMTP), active)
        )
    }

    @Test
    fun pinManager_lockoutEscalationAndRebootCountdown() {
        assertEquals(0L, PinManager.computeLockoutMs(4))
        assertEquals(30_000L, PinManager.computeLockoutMs(5))
        assertEquals(300_000L, PinManager.computeLockoutMs(8))

        val sameBoot = PinManager.computeUpdatedLockoutRemaining(
            savedBootCount = 7,
            currentBootCount = 7,
            savedRemainingMs = 30_000L,
            lastCheckMonoMs = 10_000L,
            nowMonoMs = 15_000L
        )
        assertEquals(25_000L, sameBoot)

        val afterReboot = PinManager.computeUpdatedLockoutRemaining(
            savedBootCount = 7,
            currentBootCount = 8,
            savedRemainingMs = 30_000L,
            lastCheckMonoMs = 500_000L,
            nowMonoMs = 2_000L
        )
        assertEquals(28_000L, afterReboot)
    }

    @Test
    fun outboxDispatcher_retryBackoffRespectsRetryAfterAndBounds() {
        val now = 100_000L
        val r1 = OutboxDispatcher.computeNextRetryMonoMs(attemptNum = 1, retryAfterSec = 0L, nowMono = now)
        assertTrue(r1 in (now + 4_200L)..(now + 5_500L))

        val retryAfter = OutboxDispatcher.computeNextRetryMonoMs(attemptNum = 1, retryAfterSec = 12L, nowMono = now)
        assertTrue(retryAfter in (now + 12_200L)..(now + 13_500L))

        val capped = OutboxDispatcher.computeNextRetryMonoMs(attemptNum = 99, retryAfterSec = 0L, nowMono = now)
        assertTrue(capped in (now + 300_200L)..(now + 301_500L))
    }

    @Test
    fun cmdHolders_escapesCsvFormulasAndFiltersBotTarget() {
        assertEquals("\"'=SUM(A1:A2)\"", CmdHolders.escapeCsvCell("=SUM(A1:A2)"))
        assertEquals("\"'+cmd\"", CmdHolders.escapeCsvCell("+cmd"))
        assertEquals("\"safe \"\"text\"\"\"", CmdHolders.escapeCsvCell("safe \"text\""))

        assertNull(CmdHolders.parseCommand("/status@otherbot", "alarmsbot"))
        val parsed = CmdHolders.parseCommand("/set@AlarmsBot power_mode zero_idle", "alarmsbot")
        assertNotNull(parsed)
        assertEquals("set", parsed!!.command)
        assertEquals(listOf("power_mode", "zero_idle"), parsed.tokens)
    }
}
