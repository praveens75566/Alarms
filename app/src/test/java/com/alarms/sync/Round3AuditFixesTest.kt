package com.alarms.sync

import com.alarms.sync.channels.SmsChannel
import com.alarms.sync.core.net.TelegramRateLimiter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Round3AuditFixesTest {

    @Test
    fun telegramRateLimiter_reservesTwoImmediateP0SlotsInPrivateChat() {
        val first = TelegramRateLimiter.computeWaitAndReserve(
            nowMonoMs = 10_000L,
            lastSendMonoMs = 9_900L,
            usedP0Slots = 0,
            isGroup = false,
            priority = 0
        )
        assertEquals(0L, first.sleepMs)
        assertEquals(1, first.nextP0SlotsUsed)

        val second = TelegramRateLimiter.computeWaitAndReserve(
            nowMonoMs = 10_050L,
            lastSendMonoMs = first.nextLastSendMonoMs,
            usedP0Slots = first.nextP0SlotsUsed,
            isGroup = false,
            priority = 0
        )
        assertEquals(0L, second.sleepMs)
        assertEquals(2, second.nextP0SlotsUsed)

        val third = TelegramRateLimiter.computeWaitAndReserve(
            nowMonoMs = 10_100L,
            lastSendMonoMs = second.nextLastSendMonoMs,
            usedP0Slots = second.nextP0SlotsUsed,
            isGroup = false,
            priority = 0
        )
        assertTrue("3rd P0 burst must pace", third.sleepMs > 0L)
        assertEquals(2, third.nextP0SlotsUsed)
    }

    @Test
    fun telegramRateLimiter_pacesGroupChatSeparatelyAndResetsP0AfterCooldown() {
        val groupWait = TelegramRateLimiter.computeWaitAndReserve(
            nowMonoMs = 20_000L,
            lastSendMonoMs = 19_000L,
            usedP0Slots = 0,
            isGroup = true,
            priority = 0
        )
        assertEquals(2_200L, groupWait.sleepMs)
        assertEquals(22_200L, groupWait.nextLastSendMonoMs)

        val afterCooldown = TelegramRateLimiter.computeWaitAndReserve(
            nowMonoMs = 30_000L,
            lastSendMonoMs = 20_000L,
            usedP0Slots = 2,
            isGroup = false,
            priority = 2
        )
        assertEquals(0L, afterCooldown.sleepMs)
        assertEquals(0, afterCooldown.nextP0SlotsUsed)
    }

    @Test
    fun smsChannel_requestCodesStayPositiveAndDistinctAcrossTargetsAndParts() {
        val codes = HashSet<Int>()
        for (target in 0..3) {
            for (part in 0..4) {
                val rc = SmsChannel.computePartRequestCode(jobId = 42L, targetIndex = target, partIndex = part)
                assertTrue("requestCode must be non-negative: $rc", rc >= 0)
                assertTrue("collision for target=$target part=$part rc=$rc", codes.add(rc))
            }
        }
        val otherJob = SmsChannel.computePartRequestCode(jobId = 43L, targetIndex = 0, partIndex = 0)
        assertNotEquals(SmsChannel.computePartRequestCode(jobId = 42L, targetIndex = 0, partIndex = 0), otherJob)
    }
}
