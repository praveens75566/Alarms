package com.alarms.sync.channels

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import com.alarms.sync.core.model.SmsUsageQuotaStatus
import java.util.concurrent.ConcurrentHashMap

/**
 * Dual segment-based SMS rate-limit guard per SIM:
 * - Window A: max 20 segments / 60s
 * - Window B: max 25 segments / 30m (clamped defensively by Settings.Global sms_outgoing_check_*)
 * - Reserves last 5 segments strictly for P0 OTPs
 * - Paces non-OTP sends >= 3s apart and signals 80% warning threshold
 */
object SmsUsageMonitor {
    const val DEFAULT_MAX_60S = 20
    const val DEFAULT_MAX_30M = 25
    const val RESERVED_P0_SEGMENTS = 5

    private val ledgerBySim = ConcurrentHashMap<Int, ArrayDeque<Long>>()
    private val lastNonOtpSendBySim = ConcurrentHashMap<Int, Long>()

    data class QuotaCheck(
        val allowed: Boolean,
        val waitMs: Long,
        val status: SmsUsageQuotaStatus,
        val reason: String
    )

    fun readOsLimits(context: Context): Pair<Int, Int> {
        var max30m = DEFAULT_MAX_30M
        try {
            val osMax = Settings.Global.getInt(context.contentResolver, "sms_outgoing_check_max_count", -1)
            val osInterval = Settings.Global.getLong(context.contentResolver, "sms_outgoing_check_interval_ms", -1L)
            if (osMax > 0 && osInterval > 0L) {
                // Scale conservatively under OS ceiling
                max30m = minOf(DEFAULT_MAX_30M, (osMax - 2).coerceAtLeast(5))
            }
        } catch (_: Throwable) {
        }
        return DEFAULT_MAX_60S to max30m
    }

    @Synchronized
    fun checkAndReserve(
        context: Context?,
        simSlot: Int,
        segmentsNeeded: Int,
        isP0Otp: Boolean,
        nowMonoMs: Long = SystemClock.elapsedRealtime()
    ): QuotaCheck {
        val (max60s, max30m) = if (context != null) readOsLimits(context) else (DEFAULT_MAX_60S to DEFAULT_MAX_30M)
        val deque = ledgerBySim.getOrPut(simSlot) { ArrayDeque() }
        pruneOld(deque, nowMonoMs)

        val used30m = deque.size
        val cutoff60s = nowMonoMs - 60_000L
        var used60s = 0
        for (ts in deque) {
            if (ts >= cutoff60s) used60s++
        }

        val effectiveMax60s = if (isP0Otp) max60s else (max60s - RESERVED_P0_SEGMENTS).coerceAtLeast(1)
        val effectiveMax30m = if (isP0Otp) max30m else (max30m - RESERVED_P0_SEGMENTS).coerceAtLeast(1)

        if (!isP0Otp) {
            val lastNonOtp = lastNonOtpSendBySim[simSlot] ?: 0L
            val since = nowMonoMs - lastNonOtp
            if (lastNonOtp > 0L && since < 3_000L) {
                val st = buildStatus(simSlot, used60s, max60s, used30m, max30m)
                return QuotaCheck(false, 3_000L - since, st, "Pacing non-OTP SMS (>= 3s)")
            }
        }

        if (used60s + segmentsNeeded > effectiveMax60s) {
            val oldest60s = deque.firstOrNull { it >= cutoff60s } ?: nowMonoMs
            val wait = ((oldest60s + 60_000L) - nowMonoMs).coerceAtLeast(1_000L)
            val st = buildStatus(simSlot, used60s, max60s, used30m, max30m)
            return QuotaCheck(false, wait, st, "60s SIM$simSlot segment cap ($used60s/$effectiveMax60s)")
        }

        if (used30m + segmentsNeeded > effectiveMax30m) {
            val oldest30m = deque.firstOrNull() ?: nowMonoMs
            val wait = ((oldest30m + 30L * 60_000L) - nowMonoMs).coerceAtLeast(5_000L)
            val st = buildStatus(simSlot, used60s, max60s, used30m, max30m)
            return QuotaCheck(false, wait, st, "30m SIM$simSlot segment cap ($used30m/$effectiveMax30m)")
        }

        repeat(segmentsNeeded.coerceAtLeast(1)) {
            deque.addLast(nowMonoMs)
        }
        if (!isP0Otp) {
            lastNonOtpSendBySim[simSlot] = nowMonoMs
        }
        val st = buildStatus(simSlot, used60s + segmentsNeeded, max60s, used30m + segmentsNeeded, max30m)
        return QuotaCheck(true, 0L, st, "OK")
    }

    @Synchronized
    fun getStatus(context: Context?, simSlot: Int, nowMonoMs: Long = SystemClock.elapsedRealtime()): SmsUsageQuotaStatus {
        val (max60s, max30m) = if (context != null) readOsLimits(context) else (DEFAULT_MAX_60S to DEFAULT_MAX_30M)
        val deque = ledgerBySim.getOrPut(simSlot) { ArrayDeque() }
        pruneOld(deque, nowMonoMs)
        val cutoff60s = nowMonoMs - 60_000L
        val used60s = deque.count { it >= cutoff60s }
        return buildStatus(simSlot, used60s, max60s, deque.size, max30m)
    }

    @Synchronized
    fun resetForTests() {
        ledgerBySim.clear()
        lastNonOtpSendBySim.clear()
    }

    private fun pruneOld(deque: ArrayDeque<Long>, nowMonoMs: Long) {
        val cutoff30m = nowMonoMs - 30L * 60_000L
        while (deque.isNotEmpty() && deque.first() < cutoff30m) {
            deque.removeFirst()
        }
    }

    private fun buildStatus(simSlot: Int, used60s: Int, max60s: Int, used30m: Int, max30m: Int): SmsUsageQuotaStatus {
        val warn = (used60s * 100 >= max60s * 80) || (used30m * 100 >= max30m * 80)
        return SmsUsageQuotaStatus(
            simSlot = simSlot,
            segmentsLast60s = used60s,
            maxPer60s = max60s,
            segmentsLast30m = used30m,
            maxPer30m = max30m,
            reservedForP0 = RESERVED_P0_SEGMENTS,
            warningActive = warn
        )
    }
}
