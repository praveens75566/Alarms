package com.alarms.sync.engine.routing

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.alarms.sync.AlarmsApplication
import com.alarms.sync.core.model.*
import com.alarms.sync.core.storage.AlarmsDatabase
import com.alarms.sync.core.storage.DeStateStore
import com.alarms.sync.engine.capture.SurvivalScheduler
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/**
 * 3-Lane Outbox Dispatcher with:
 * - P0 (OTP LIFO) > P1 (Standard FIFO) > P2 (Backlog/Storm Digests)
 * - Per-channel Circuit Breaker (5 fails -> 120s cooldown -> half-open probe)
 * - Jittered backoff (4s -> 10s -> 25s -> 60s -> 180s -> 300s)
 * - Optional Fallback chains (On Permanent Error, After N Retries, OTP Timeout > 4s)
 * - RRC Baseband Co-Riding (drains waiting RETRY_WAIT jobs in the same active radio tail)
 * - Coalesced 150ms UI refresh emitter
 */
class OutboxDispatcher(private val context: Context) {

    interface UiRefreshListener {
        fun onEngineDataUpdated()
    }

    enum class BreakerGate { ALLOW_CLOSED, ALLOW_HALF_OPEN_PROBE, BLOCK_OPEN, BLOCK_HALF_OPEN_BUSY }

    class CircuitBreakerState {
        @Volatile var consecutiveFails: Int = 0
        @Volatile var openUntilMonoMs: Long = 0L
        @Volatile var halfOpenProbeRunning: Boolean = false

        @Synchronized
        fun tryAcquire(nowMonoMs: Long): BreakerGate {
            if (openUntilMonoMs > nowMonoMs) return BreakerGate.BLOCK_OPEN
            if (consecutiveFails >= 5) {
                return if (halfOpenProbeRunning) {
                    BreakerGate.BLOCK_HALF_OPEN_BUSY
                } else {
                    halfOpenProbeRunning = true
                    BreakerGate.ALLOW_HALF_OPEN_PROBE
                }
            }
            return BreakerGate.ALLOW_CLOSED
        }

        @Synchronized
        fun onSuccess() {
            consecutiveFails = 0
            openUntilMonoMs = 0L
            halfOpenProbeRunning = false
        }

        @Synchronized
        fun onFailure(nowMonoMs: Long, cooldownMs: Long = 120_000L): Boolean {
            halfOpenProbeRunning = false
            val fails = ++consecutiveFails
            return if (fails >= 5) {
                openUntilMonoMs = nowMonoMs + cooldownMs
                true
            } else {
                false
            }
        }

        @Synchronized
        fun reset() {
            consecutiveFails = 0
            openUntilMonoMs = 0L
            halfOpenProbeRunning = false
        }
    }

    private val breakers = ConcurrentHashMap<ChannelType, CircuitBreakerState>().apply {
        for (ch in ChannelType.values()) put(ch, CircuitBreakerState())
    }

    private val dispatchActive = AtomicBoolean(false)
    private val kickPending = AtomicBoolean(false)
    private val uiDirty = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val uiListeners = CopyOnWriteArrayList<UiRefreshListener>()

    fun addUiListener(l: UiRefreshListener) {
        if (!uiListeners.contains(l)) uiListeners.add(l)
    }

    fun removeUiListener(l: UiRefreshListener) {
        uiListeners.remove(l)
    }

    fun notifyUiChanged() {
        if (uiListeners.isEmpty()) return
        if (uiDirty.compareAndSet(false, true)) {
            mainHandler.postDelayed({
                uiDirty.set(false)
                for (l in uiListeners) {
                    l.onEngineDataUpdated()
                }
            }, 150L)
        }
    }

    fun resetCircuitBreaker(channel: ChannelType) {
        breakers[channel]?.reset()
        AlarmsDatabase.getInstance(context).recordFlight("CB", "RESET_${channel.id}", 200, "manual")
    }

    fun isCircuitOpen(channel: ChannelType): Boolean {
        val cb = breakers[channel] ?: return false
        val now = SystemClock.elapsedRealtime()
        return cb.openUntilMonoMs > now
    }

    fun isHalfOpenProbeRunning(channel: ChannelType): Boolean =
        breakers[channel]?.halfOpenProbeRunning == true

    fun getCircuitRemainingSec(channel: ChannelType): Long {
        val cb = breakers[channel] ?: return 0L
        val rem = cb.openUntilMonoMs - SystemClock.elapsedRealtime()
        return if (rem > 0L) (rem / 1000L) else 0L
    }

    fun recordChannelMetrics(db: AlarmsDatabase, channel: ChannelType, latencyMs: Long, bytesL3L4: Long) {
        db.recordChannelMetricDelta(channel, latencyMs, bytesL3L4)
    }

    fun kickDispatch() {
        if (!dispatchActive.compareAndSet(false, true)) {
            kickPending.set(true)
            return
        }
        ThreadRegistry.netExecutor.execute {
            try {
                drainLoop()
            } finally {
                dispatchActive.set(false)
                if (kickPending.getAndSet(false)) {
                    kickDispatch()
                }
            }
        }
    }

    private fun drainLoop() {
        val db = AlarmsDatabase.getInstance(context)
        val cfg = db.getConfigSnapshot()
        if (!cfg.engineEnabled || cfg.isFullShutdown) return

        // Reap any stale IN_FLIGHT leases from prior process death
        db.reapExpiredLeases()

        var loops = 0
        while (loops++ < 25) {
            kickPending.set(false)
            val loopCfg = db.getConfigSnapshot()
            if (!loopCfg.engineEnabled || loopCfg.isFullShutdown || loopCfg.pausedUntilWallMs > System.currentTimeMillis()) break
            val freezeTtl = ServiceLocator.netEngine(context).networkMonitor.clockSkewDetected
            val batch = db.claimDueJobs(20, freezeTtlExpiration = freezeTtl)
            if (batch.isEmpty()) break

            val queueHasMore = batch.size > 1
            for (idx in batch.indices) {
                val (job, msg) = batch[idx]
                AlarmsApplication.lastProcessingRefId = msg.refId
                try {
                    processSingleJob(db, loopCfg, job, msg, queueHasMore)
                } finally {
                    AlarmsApplication.lastProcessingRefId = -1L
                }
                // Preempt remaining P1/P2 jobs immediately if a P0 OTP arrived mid-batch
                if (job.priority != PriorityLane.P0_OTP && idx + 1 < batch.size && db.hasPendingP0()) {
                    val remainingIds = batch.subList(idx + 1, batch.size).map { it.first.id }
                    db.releaseClaimedJobsToQueued(remainingIds)
                    break
                }
            }
        }

        val pending = db.countPendingJobs()
        SurvivalScheduler.schedulePendingWatchdog(context, pending)
        notifyUiChanged()
    }

    private fun processSingleJob(
        db: AlarmsDatabase,
        cfg: ConfigSnapshot,
        job: DeliveryJob,
        msg: InboundMessage,
        queueHasMore: Boolean
    ) {
        val cb = breakers[job.channel]!!
        val nowMono = SystemClock.elapsedRealtime()
        when (val gate = cb.tryAcquire(nowMono)) {
            BreakerGate.BLOCK_OPEN -> {
                db.updateJobAfterAttempt(
                    jobId = job.id,
                    refId = job.refId,
                    channel = job.channel,
                    newState = JobState.RETRY_WAIT,
                    attemptCount = job.attemptCount,
                    nextAttemptMonoMs = cb.openUntilMonoMs + 500L,
                    bytesSent = job.bytesSent,
                    latencyMs = job.latencyMs,
                    lastError = "Circuit breaker open"
                )
                return
            }
            BreakerGate.BLOCK_HALF_OPEN_BUSY -> {
                db.updateJobAfterAttempt(
                    jobId = job.id,
                    refId = job.refId,
                    channel = job.channel,
                    newState = JobState.RETRY_WAIT,
                    attemptCount = job.attemptCount,
                    nextAttemptMonoMs = nowMono + 2_000L,
                    bytesSent = job.bytesSent,
                    latencyMs = job.latencyMs,
                    lastError = "Waiting for half-open probe"
                )
                return
            }
            BreakerGate.ALLOW_HALF_OPEN_PROBE -> {
                db.recordFlight("CB", "HALF_OPEN_PROBE_${job.channel.id}", 0, "ref=${job.refId}")
            }
            BreakerGate.ALLOW_CLOSED -> Unit
        }

        // Apply matched per-rule regex masks + global regex mask unless Safe Raw Mode is active
        val safeRaw = DeStateStore.isSafeRawMode(context)
        val bodyToSend = RoutingEngine.applyMaskingForMessage(cfg, msg, safeRaw)

        val attemptNum = job.attemptCount + 1
        val result: ChannelResult = try {
            when (job.channel) {
                ChannelType.WEBHOOK ->
                    ServiceLocator.webhookChannel(context).send(cfg, msg, bodyToSend, attemptNum, job.isFallback)
                ChannelType.TELEGRAM ->
                    ServiceLocator.telegramChannel(context).sendSms(cfg, msg, bodyToSend, attemptNum, job.isFallback)
                ChannelType.SMS ->
                    ServiceLocator.smsChannel(context).sendForwardedSms(cfg, job, msg, bodyToSend, attemptNum, job.isFallback)
                ChannelType.SMTP -> {
                    // Auto-defer SMTP in 2G Survival unless P0 OTP
                    if (ServiceLocator.netEngine(context).networkMonitor.is2gSurvivalActive() && !msg.isOtp) {
                        ChannelResult(false, true, 421, 0L, 0L, 0L, "SMTP deferred on 2G survival link", retryAfterSec = 45L)
                    } else {
                        ServiceLocator.smtpChannel(context).sendSms(cfg, msg, bodyToSend, attemptNum, job.isFallback, queueHasMore)
                    }
                }
            }
        } catch (t: Throwable) {
            ChannelResult(false, true, 0, 0L, 0L, 0L, "${t.javaClass.simpleName}: ${t.message}")
        }

        if (result.success) {
            cb.onSuccess()
            val bytesUsed = result.bytesL3L4.coerceAtLeast(result.bytesL7)
            recordChannelMetrics(db, job.channel, result.latencyMs, bytesUsed)
            val state = if (job.channel == ChannelType.SMS && result.pendingPartsMask) {
                // Multipart SMS waits up to 30s for SmsSentReceiver parts_acked_mask
                JobState.RETRY_WAIT
            } else {
                JobState.SENT
            }
            val nextMono = if (state == JobState.RETRY_WAIT) SystemClock.elapsedRealtime() + 30_000L else 0L
            db.updateJobAfterAttempt(
                jobId = job.id,
                refId = job.refId,
                channel = job.channel,
                newState = state,
                attemptCount = attemptNum,
                nextAttemptMonoMs = nextMono,
                bytesSent = bytesUsed,
                latencyMs = result.latencyMs,
                lastError = "",
                externalMsgId = result.externalMessageId,
                preventDowngradeFromSent = (job.channel == ChannelType.SMS && result.pendingPartsMask)
            )
            if (state == JobState.SENT) {
                db.recordTelemetryDelta(1L, 0L, result.latencyMs, 0L, 0L)
                AutoDeleteManager.onJobTerminalSent(context, job.refId)
            }
            AlarmsApplication.lastProcessingRefId = -1L
            return
        }

        // Failure handling: do not trip circuit breaker on rate limits (429) or local 2G SMTP deferral
        val isLocalSmtp2gDefer = job.channel == ChannelType.SMTP &&
            result.httpOrSmtpCode == 421 &&
            result.message.startsWith("SMTP deferred on 2G")
        val isLocalDeferOrRateLimit = result.httpOrSmtpCode == 429 || isLocalSmtp2gDefer
        if (!isLocalDeferOrRateLimit) {
            val tripped = cb.onFailure(SystemClock.elapsedRealtime())
            if (tripped) {
                db.recordFlight("CB", "OPEN_${job.channel.id}", result.httpOrSmtpCode, result.message, urgent = true)
            }
        }

        val effectiveAttemptCount = if (isLocalSmtp2gDefer) job.attemptCount else attemptNum
        val exhausted = effectiveAttemptCount >= cfg.maxRetries
        val terminalFail = !result.transient || exhausted
        val newState = if (terminalFail) JobState.PERMANENT_FAIL else JobState.RETRY_WAIT
        val nextMono = if (terminalFail) 0L else computeNextRetryMonoMs(effectiveAttemptCount.coerceAtLeast(1), result.retryAfterSec)

        db.updateJobAfterAttempt(
            jobId = job.id,
            refId = job.refId,
            channel = job.channel,
            newState = newState,
            attemptCount = effectiveAttemptCount,
            nextAttemptMonoMs = nextMono,
            bytesSent = result.bytesL3L4,
            latencyMs = result.latencyMs,
            lastError = result.message
        )

        if (terminalFail) {
            db.recordTelemetryDelta(0L, 1L, 0L, 0L, 0L)
        }

        // Optional Fallback check (never loops recursively if job is already fallback)
        if (!job.isFallback && shouldTriggerFallback(cfg, job, result, attemptNum, terminalFail)) {
            val fbCh = cfg.fallbackChannel
            if (fbCh != null && fbCh != job.channel) {
                db.enqueueFallbackJob(job, fbCh)
                db.recordFlight("FALLBACK", "${job.channel.id}->${fbCh.id}", result.httpOrSmtpCode, "ref=${job.refId}")
            }
        }
        AlarmsApplication.lastProcessingRefId = -1L
    }

    private fun shouldTriggerFallback(
        cfg: ConfigSnapshot,
        job: DeliveryJob,
        result: ChannelResult,
        attemptNum: Int,
        terminalFail: Boolean
    ): Boolean {
        return when (cfg.fallbackTrigger) {
            FallbackTrigger.NONE -> false
            FallbackTrigger.ON_PERMANENT_ERROR -> terminalFail
            FallbackTrigger.AFTER_N_RETRIES -> attemptNum >= cfg.fallbackAfterRetries
            FallbackTrigger.OTP_TIMEOUT_4S -> job.priority == PriorityLane.P0_OTP && (result.latencyMs >= 4_000L || terminalFail)
        }
    }

    companion object {
        private val BACKOFF_SEC = longArrayOf(4L, 10L, 25L, 60L, 180L, 300L)

        fun computeNextRetryMonoMs(attemptNum: Int, retryAfterSec: Long, nowMono: Long = SystemClock.elapsedRealtime()): Long {
            val baseSec = if (retryAfterSec > 0L) {
                retryAfterSec
            } else {
                val idx = (attemptNum - 1).coerceIn(0, BACKOFF_SEC.lastIndex)
                BACKOFF_SEC[idx]
            }
            val jitterMs = Random.nextLong(200L, 1_500L)
            return nowMono + (baseSec * 1000L) + jitterMs
        }
    }
}
