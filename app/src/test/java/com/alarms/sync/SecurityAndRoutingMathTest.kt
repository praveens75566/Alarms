package com.alarms.sync

import com.alarms.sync.channels.SmtpHolders
import com.alarms.sync.channels.WebhookChannel
import com.alarms.sync.core.security.PinManager
import com.alarms.sync.engine.routing.OutboxDispatcher
import org.junit.Assert.*
import org.junit.Test

class SecurityAndRoutingMathTest {

    @Test
    fun pinLockout_rebootSafePreservation() {
        assertEquals(0L, PinManager.computeLockoutMs(4))
        assertEquals(30_000L, PinManager.computeLockoutMs(5))
        assertEquals(300_000L, PinManager.computeLockoutMs(8))

        // Same boot: elapsed 10s reduces 30s -> 20s
        val sameBoot = PinManager.computeUpdatedLockoutRemaining(
            savedBootCount = 12,
            currentBootCount = 12,
            savedRemainingMs = 30_000L,
            lastCheckMonoMs = 50_000L,
            nowMonoMs = 60_000L
        )
        assertEquals(20_000L, sameBoot)

        // Across reboot: BOOT_COUNT incremented, new monotonic uptime is 5s -> 30s - 5s = 25s
        val acrossReboot = PinManager.computeUpdatedLockoutRemaining(
            savedBootCount = 12,
            currentBootCount = 13,
            savedRemainingMs = 30_000L,
            lastCheckMonoMs = 900_000L,
            nowMonoMs = 5_000L
        )
        assertEquals(25_000L, acrossReboot)
    }

    @Test
    fun backoffSchedule_jitteredAndRetryAfterHonored() {
        val next1 = OutboxDispatcher.computeNextRetryMonoMs(1, 0L, 10_000L) - 10_000L
        assertTrue(next1 in 4_200L..5_500L)

        val next6 = OutboxDispatcher.computeNextRetryMonoMs(6, 0L, 10_000L) - 10_000L
        assertTrue(next6 in 300_200L..301_500L)

        val retryAfter = OutboxDispatcher.computeNextRetryMonoMs(1, 42L, 1_000L) - 1_000L
        assertTrue(retryAfter in 42_200L..43_500L)
    }

    @Test
    fun webhookHmacSignature_matchesExpectedFormat() {
        val sig1 = WebhookChannel.computeHmacSignature("secret", "1700000000", "{\"a\":1}")
        val sig2 = WebhookChannel.computeHmacSignature("secret", "1700000000", "{\"a\":1}")
        assertTrue(sig1.startsWith("sha256="))
        assertEquals(71, sig1.length)
        assertEquals(sig1, sig2)
    }

    @Test
    fun smtpRfc3463Translation_mapsActionableErrors() {
        assertTrue(SmtpHolders.translateRfc3463Error(534, "5.7.9 Application-specific password required").contains("App Password"))
        assertTrue(SmtpHolders.translateRfc3463Error(535, "5.7.139 Authentication unsuccessful, basic auth is disabled").contains("disabled"))
        assertTrue(SmtpHolders.translateRfc3463Error(550, "5.7.1 Client does not have permission to send as this sender").contains("From-Mismatch"))
    }
}
