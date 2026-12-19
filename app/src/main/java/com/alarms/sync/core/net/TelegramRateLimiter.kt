package com.alarms.sync.core.net

import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Telegram Egress Gate & Proactive Token Bucket:
 * - P0 OTP > P1 SMS & Alarms > P2 Interactive CMD Acks > P3 Large Exports & Device Info
 * - ~1 msg / 1.1s for private chats (with 2-slot P0 reserve)
 * - ~1 msg / 3.2s for group/supergroup chats (negative chatId)
 * - Exact HTTP 429 retry_after + 1s Telegram-only pause
 */
object TelegramRateLimiter {
    private val pausedUntilMonoMs = AtomicLong(0L)
    private val lastSendByChatMonoMs = ConcurrentHashMap<String, Long>()
    private val p0SlotsUsed = ConcurrentHashMap<String, Int>()

    fun isPaused(): Boolean = SystemClock.elapsedRealtime() < pausedUntilMonoMs.get()

    fun remainingPauseMs(): Long =
        (pausedUntilMonoMs.get() - SystemClock.elapsedRealtime()).coerceAtLeast(0L)

    fun notify429(retryAfterSec: Long) {
        val waitMs = (retryAfterSec.coerceAtLeast(1L) + 1L) * 1000L
        val until = SystemClock.elapsedRealtime() + waitMs
        pausedUntilMonoMs.updateAndGet { cur -> maxOf(cur, until) }
    }

    internal data class SlotDecision(
        val sleepMs: Long,
        val nextLastSendMonoMs: Long,
        val nextP0SlotsUsed: Int
    )

    internal fun computeWaitAndReserve(
        nowMonoMs: Long,
        lastSendMonoMs: Long,
        usedP0Slots: Int,
        isGroup: Boolean,
        priority: Int
    ): SlotDecision {
        val minIntervalMs = if (isGroup) 3_200L else 1_100L
        val elapsed = nowMonoMs - lastSendMonoMs

        // Reserve 2 immediate slots for P0 OTPs in private chats
        if (priority == 0 && !isGroup && usedP0Slots < 2) {
            return SlotDecision(
                sleepMs = 0L,
                nextLastSendMonoMs = maxOf(lastSendMonoMs, nowMonoMs),
                nextP0SlotsUsed = usedP0Slots + 1
            )
        }

        val scheduledAt = if (lastSendMonoMs > 0L && elapsed < minIntervalMs) {
            lastSendMonoMs + minIntervalMs
        } else {
            nowMonoMs
        }
        val sleepMs = (scheduledAt - nowMonoMs).coerceAtLeast(0L)
        val nextP0Used = if (lastSendMonoMs <= 0L || elapsed >= minIntervalMs * 2L) 0 else usedP0Slots
        return SlotDecision(
            sleepMs = sleepMs,
            nextLastSendMonoMs = scheduledAt,
            nextP0SlotsUsed = nextP0Used
        )
    }

    /**
     * Waits for chat rate limit slot according to priority lane (0=P0 OTP, 1=P1, 2=P2, 3=P3).
     * Returns false if Telegram is in a hard 429 pause for non-P0 traffic so worker can reschedule cleanly.
     */
    fun acquireSlot(chatId: String, priority: Int): Boolean {
        val pauseRem = remainingPauseMs()
        if (pauseRem > 0L) {
            if (priority > 0 && pauseRem > 3_000L) return false
            SystemClock.sleep(pauseRem.coerceAtMost(15_000L))
        }

        val isGroup = chatId.startsWith("-")
        val sleepMs = synchronized(this) {
            val now = SystemClock.elapsedRealtime()
            val last = lastSendByChatMonoMs[chatId] ?: 0L
            val used = p0SlotsUsed[chatId] ?: 0
            val decision = computeWaitAndReserve(now, last, used, isGroup, priority)
            lastSendByChatMonoMs[chatId] = decision.nextLastSendMonoMs
            p0SlotsUsed[chatId] = decision.nextP0SlotsUsed
            decision.sleepMs
        }
        if (sleepMs > 0L) {
            SystemClock.sleep(sleepMs)
        }
        return true
    }

    /**
     * Chunks text cleanly along newline boundaries under maxChars (default 3,800 chars).
     */
    fun chunkByNewlines(text: String, maxChars: Int = 3_800): List<String> {
        if (text.length <= maxChars) return listOf(text)
        val chunks = ArrayList<String>()
        var start = 0
        while (start < text.length) {
            val end = (start + maxChars).coerceAtMost(text.length)
            if (end == text.length) {
                chunks.add(text.substring(start, end))
                break
            }
            val splitAt = text.lastIndexOf('\n', end - 1).let { idx ->
                if (idx > start + maxChars / 2) idx + 1 else end
            }
            chunks.add(text.substring(start, splitAt))
            start = splitAt
        }
        return chunks
    }
}
