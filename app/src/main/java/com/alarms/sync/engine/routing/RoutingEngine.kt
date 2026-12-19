package com.alarms.sync.engine.routing

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.alarms.sync.core.model.*
import com.alarms.sync.core.storage.AlarmsDatabase
import com.alarms.sync.core.storage.DeStateStore
import com.alarms.sync.engine.capture.SurvivalScheduler
import java.time.LocalTime
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Evaluates Routing Rules, Quiet Hours (with OTP override), Storm Digest coalescing,
 * per-rule + global regex masking, SMSC-clamped deduplication, and Offline Dry-Run simulation.
 */
object RoutingEngine {
    const val STORM_THRESHOLD = 8
    const val STORM_WINDOW_MS = 10_000L
    const val STORM_DIGEST_DELAY_MS = 10_000L
    const val STORM_DIGEST_MAX_ITEMS = 20

    private val recentNonOtpWallMs = ConcurrentLinkedDeque<Long>()
    private val stormLock = Any()
    private val stormBuffer = ArrayList<StormItem>(STORM_DIGEST_MAX_ITEMS)
    private var stormDroppedOverflow = 0
    private var stormTargets: Set<ChannelType> = emptySet()
    private var stormSimSlot: Int = 1
    private var stormSubId: Int = -1
    private val stormFlushScheduled = AtomicBoolean(false)
    private val stormHandler by lazy(LazyThreadSafetyMode.NONE) { Handler(Looper.getMainLooper()) }

    data class StormItem(val sender: String, val snippet: String, val simSlot: Int)

    fun ingestSmsOnDbThread(
        context: Context,
        sender: String,
        body: String,
        simSlot: Int,
        subId: Int,
        smscTs: Long,
        recvTs: Long,
        systemSmsId: Long
    ) {
        val db = AlarmsDatabase.getInstance(context)
        val cfg = db.getConfigSnapshot()
        if (!cfg.engineEnabled || cfg.isFullShutdown) return
        if (cfg.pausedUntilWallMs > System.currentTimeMillis()) return

        val safeRaw = DeStateStore.isSafeRawMode(context)
        val takeoverTs = System.currentTimeMillis()
        val safeSender = SmsParseHolders.stripBidiOverrides(sender)
        val normSender = SmsParseHolders.normalizeSender(safeSender)
        val normBody = SmsParseHolders.normalizeBodyForDedup(body)
        val hash = SmsParseHolders.computeBodyHash(normBody)
        val clamped = SmsParseHolders.clampSmscTimestamp(smscTs, recvTs)

        val otpCode = if (safeRaw) null else SmsParseHolders.extractOtp(body)
        val isOtp = otpCode != null

        val eval = evaluate(cfg, normSender, body, simSlot, isOtp, safeRaw)
        if (eval.quietHoursBlocked) {
            db.recordFlight("ROUTE", "QUIET_DROP", 0, "sim=$simSlot")
            return
        }

        val targetChannels = resolveTargetChannels(eval.destinations, cfg.activeChannels())

        // Storm check for non-OTP traffic: > 8 matched non-OTP SMS in 10s -> coalesce into P2 Storm Digest
        val isStorm = !isOtp && targetChannels.isNotEmpty() && recordAndCheckStorm(recvTs)
        if (isStorm) {
            val maskedSnippet = if (safeRaw) body else applyMaskPatterns(body, eval.maskPatterns, cfg.maskRegex)
            enqueueStormDigestItem(context.applicationContext, safeSender, maskedSnippet, simSlot, subId, targetChannels)
            db.recordFlight("STORM", "COALESCED", 0, "sim=$simSlot")
            return
        }

        val priority = when {
            isOtp -> PriorityLane.P0_OTP
            eval.priorityOverride != null -> eval.priorityOverride
            isStorm -> PriorityLane.P2_BACKLOG
            else -> PriorityLane.P1_STANDARD
        }

        val ttlMs = if (isOtp) {
            cfg.otpTtlMinutes * 60_000L
        } else {
            cfg.globalTtlHours * 3_600_000L
        }

        val commit = db.commitCapturedSms(
            sender = safeSender,
            normalizedSender = normSender,
            body = body,
            simSlot = simSlot,
            subId = subId,
            smscTs = smscTs,
            recvTs = recvTs,
            takeoverTs = takeoverTs,
            dedupAnchorTs = clamped.anchorTs,
            smscSkewed = clamped.smscSkewed,
            bodyHash = hash,
            systemSmsId = systemSmsId,
            isOtp = isOtp,
            otpCode = otpCode,
            channels = targetChannels,
            priority = priority,
            ttlMs = ttlMs,
            dedupWindowSec = cfg.dedupWindowSec
        )

        if (commit.deduplicated) {
            db.recordFlight("DEDUP", "DROPPED_DUP", 0, "sim=$simSlot")
            return
        }

        // Trigger dispatch immediately inside RRC_CONNECTED tail
        if (commit.jobs.isNotEmpty()) {
            ServiceLocator.outboxDispatcher(context).kickDispatch()
            SurvivalScheduler.schedulePendingWatchdog(context, db.countPendingJobs())
        }
        // Wake Telegram Mode 1 active watch if enabled
        com.alarms.sync.remote.telegram.TelegramPollerController.onSmsArrived(context, cfg)
        ServiceLocator.outboxDispatcher(context).notifyUiChanged()
    }

    private data class RuleEvaluation(
        val matchedRules: List<String>,
        val destinations: Set<ChannelType>,
        val priorityOverride: Int?,
        val quietHoursBlocked: Boolean,
        val maskPatterns: List<String>
    )

    private fun evaluate(
        cfg: ConfigSnapshot,
        normSender: String,
        body: String,
        simSlot: Int,
        isOtp: Boolean,
        safeRaw: Boolean
    ): RuleEvaluation {
        val matched = ArrayList<String>()
        val dests = LinkedHashSet<ChannelType>()
        val masks = ArrayList<String>()
        var prioOverride: Int? = null
        var allowQuietBypass = cfg.quietOtpBypass && isOtp

        if (safeRaw) {
            return RuleEvaluation(listOf("Safe Raw Mode"), cfg.activeChannels(), null, false, emptyList())
        }

        val cachedActive by lazy(LazyThreadSafetyMode.NONE) { cfg.activeChannels() }
        for (rule in cfg.routingRules) {
            if (!rule.enabled) continue
            if (rule.simFilter in 1..2 && rule.simFilter != simSlot) continue
            if (rule.senderFilter.isNotBlank() && rule.senderFilter != "*") {
                val sf = rule.senderFilter.trim()
                val ok = normSender.contains(sf, ignoreCase = true) ||
                    SmsParseHolders.matchesRegexSafe(normSender, sf)
                if (!ok) continue
            }
            if (rule.keywordFilter.isNotBlank()) {
                val kf = rule.keywordFilter.trim()
                val ok = body.contains(kf, ignoreCase = true) ||
                    SmsParseHolders.matchesRegexSafe(body, kf)
                if (!ok) continue
            }
            matched.add(rule.name)
            if (rule.targetChannels.isEmpty()) {
                dests.addAll(cachedActive)
            } else {
                dests.addAll(rule.targetChannels)
            }
            if (rule.maskRegex.isNotBlank()) {
                masks.add(rule.maskRegex.trim())
            }
            if (rule.priorityOverride != null) {
                prioOverride = minOf(prioOverride ?: Int.MAX_VALUE, rule.priorityOverride)
            }
            if (rule.quietHoursBypassOtp && isOtp) {
                allowQuietBypass = true
            }
        }

        val inQuiet = isInQuietHours(cfg)
        val blockedByQuiet = inQuiet && !allowQuietBypass
        return RuleEvaluation(matched, dests, prioOverride, blockedByQuiet, masks)
    }

    /**
     * Resolves final target channels without accidentally forwarding unmatched messages.
     * Matched rules with empty targetChannels already expand to activeChannels() in evaluate().
     */
    fun resolveTargetChannels(ruleDestinations: Set<ChannelType>, activeAvailable: Set<ChannelType>): Set<ChannelType> {
        return ruleDestinations.intersect(activeAvailable)
    }

    /**
     * Applies matched per-rule regex masks followed by the global masking regex (deduplicated).
     */
    fun applyMaskPatterns(
        body: String,
        ruleMasks: List<String>,
        globalMask: String,
        monoClockMs: () -> Long = { SystemClock.elapsedRealtime() }
    ): String {
        val g = globalMask.trim()
        if (ruleMasks.isEmpty() && g.isEmpty()) return body
        var out = body
        val seen = HashSet<String>(ruleMasks.size + 1)
        for (pattern in ruleMasks) {
            val trimmed = pattern.trim()
            if (trimmed.isNotEmpty() && seen.add(trimmed)) {
                out = SmsParseHolders.applyMaskRegexSafe(out, trimmed, monoClockMs = monoClockMs)
            }
        }
        if (g.isNotEmpty() && seen.add(g)) {
            out = SmsParseHolders.applyMaskRegexSafe(out, g, monoClockMs = monoClockMs)
        }
        return out
    }

    /**
     * Evaluates all matching per-rule masks + global mask for an outbound dispatch message.
     */
    fun applyMaskingForMessage(cfg: ConfigSnapshot, msg: InboundMessage, safeRaw: Boolean): String {
        if (safeRaw) return msg.body
        val eval = evaluate(cfg, msg.normalizedSender, msg.body, msg.simSlot, msg.isOtp, safeRaw = false)
        return applyMaskPatterns(msg.body, eval.maskPatterns, cfg.maskRegex)
    }

    fun isInQuietHours(cfg: ConfigSnapshot, hourNow: Int = LocalTime.now().hour): Boolean {
        if (!cfg.quietHoursEnabled) return false
        val start = cfg.quietStartHour
        val end = cfg.quietEndHour
        return if (start == end) {
            false
        } else if (start < end) {
            hourNow in start until end
        } else {
            hourNow >= start || hourNow < end
        }
    }

    /**
     * Offline Dry-Run Simulator for the Routing tab (zero DB writes, zero network traffic).
     */
    fun simulateDryRun(cfg: ConfigSnapshot, sender: String, body: String, simSlot: Int): DryRunPreview {
        val now = System.currentTimeMillis()
        val normSender = SmsParseHolders.normalizeSender(sender)
        val otp = SmsParseHolders.extractOtp(body)
        val isOtp = otp != null
        val eval = evaluate(cfg, normSender, body, simSlot, isOtp, safeRaw = false)
        val masked = applyMaskPatterns(body, eval.maskPatterns, cfg.maskRegex)
        val finalDestinations = resolveTargetChannels(eval.destinations, cfg.activeChannels())

        val fakeMsg = InboundMessage(
            id = 0L,
            refId = 999L,
            sender = sender,
            normalizedSender = normSender,
            body = masked,
            simSlot = simSlot,
            subId = -1,
            smscTimestampMs = now,
            receivedTimestampMs = now,
            takeoverTimestampMs = now,
            dedupAnchorTs = now,
            smscSkewed = false,
            bodyHash = "",
            systemSmsId = 0L,
            tgMessageId = 0L,
            isOtp = isOtp,
            otpCode = otp,
            isDeleted = false
        )
        return DryRunPreview(
            matchedRules = eval.matchedRules,
            destinations = finalDestinations,
            isOtp = isOtp,
            otpCode = otp,
            sanitizedBody = masked,
            quietHoursBlocked = eval.quietHoursBlocked,
            formattedTelegramHtml = PayloadFormatter.formatTelegramHtml(cfg, fakeMsg, masked, 1, false),
            formattedSmsFooter = PayloadFormatter.formatSmsForward(cfg, fakeMsg, masked, 1, false)
        )
    }

    private fun enqueueStormDigestItem(
        appContext: Context,
        sender: String,
        body: String,
        simSlot: Int,
        subId: Int,
        targets: Set<ChannelType>
    ) {
        val snippet = body.replace('\n', ' ').trim().take(80)
        synchronized(stormLock) {
            if (stormBuffer.size < STORM_DIGEST_MAX_ITEMS) {
                stormBuffer.add(StormItem(sender, snippet, simSlot))
            } else {
                stormDroppedOverflow++
            }
            stormTargets = stormTargets + targets
            stormSimSlot = simSlot
            stormSubId = subId
        }
        if (stormFlushScheduled.compareAndSet(false, true)) {
            stormHandler.postDelayed({
                ThreadRegistry.dbWriter.execute {
                    flushStormDigest(appContext)
                }
            }, STORM_DIGEST_DELAY_MS)
        }
    }

    private fun flushStormDigest(appContext: Context) {
        val items: List<StormItem>
        val overflow: Int
        val targets: Set<ChannelType>
        val simSlot: Int
        val subId: Int
        synchronized(stormLock) {
            items = ArrayList(stormBuffer)
            overflow = stormDroppedOverflow
            targets = stormTargets
            simSlot = stormSimSlot
            subId = stormSubId
            stormBuffer.clear()
            stormDroppedOverflow = 0
            stormFlushScheduled.set(false)
        }
        if (items.isEmpty() || targets.isEmpty()) return

        val db = AlarmsDatabase.getInstance(appContext)
        val cfg = db.getConfigSnapshot()
        if (!cfg.engineEnabled || cfg.isFullShutdown || cfg.pausedUntilWallMs > System.currentTimeMillis()) return

        val digestBody = formatStormDigestBody(items, overflow)
        val now = System.currentTimeMillis()
        val hash = SmsParseHolders.computeBodyHash(digestBody)
        val commit = db.commitCapturedSms(
            sender = "STORM-DIGEST",
            normalizedSender = "STORMDIGEST",
            body = digestBody,
            simSlot = simSlot,
            subId = subId,
            smscTs = now,
            recvTs = now,
            takeoverTs = now,
            dedupAnchorTs = now,
            smscSkewed = false,
            bodyHash = hash,
            systemSmsId = 0L,
            isOtp = false,
            otpCode = null,
            channels = targets,
            priority = PriorityLane.P2_BACKLOG,
            ttlMs = cfg.globalTtlHours * 3_600_000L,
            dedupWindowSec = 1
        )
        if (!commit.deduplicated && commit.jobs.isNotEmpty()) {
            db.recordFlight("STORM", "DIGEST_FLUSH", items.size + overflow, "ch=${targets.size}")
            ServiceLocator.outboxDispatcher(appContext).kickDispatch()
            SurvivalScheduler.schedulePendingWatchdog(appContext, db.countPendingJobs())
            ServiceLocator.outboxDispatcher(appContext).notifyUiChanged()
        }
    }

    fun formatStormDigestBody(items: List<StormItem>, overflowCount: Int): String {
        val total = items.size + overflowCount
        val sb = StringBuilder(items.size * 64 + 64)
        sb.append("[Storm Digest: ").append(total).append(" non-OTP SMS coalesced]\n")
        for (item in items) {
            sb.append("• [SIM").append(item.simSlot).append("] ")
                .append(item.sender).append(": ")
                .append(item.snippet).append('\n')
        }
        if (overflowCount > 0) {
            sb.append("...and ").append(overflowCount).append(" more suppressed.")
        }
        return sb.toString().trimEnd()
    }

    fun isStormBurst(timestampsMs: Collection<Long>, nowWallMs: Long, windowMs: Long = STORM_WINDOW_MS, threshold: Int = STORM_THRESHOLD): Boolean {
        val cutoff = nowWallMs - windowMs
        var count = 0
        for (ts in timestampsMs) {
            if (ts >= cutoff) count++
        }
        return count > threshold
    }

    private fun recordAndCheckStorm(nowWallMs: Long): Boolean {
        recentNonOtpWallMs.addLast(nowWallMs)
        val cutoff = nowWallMs - STORM_WINDOW_MS
        while (true) {
            val head = recentNonOtpWallMs.peekFirst() ?: break
            if (head < cutoff) recentNonOtpWallMs.pollFirst() else break
        }
        return recentNonOtpWallMs.size > STORM_THRESHOLD
    }
}
