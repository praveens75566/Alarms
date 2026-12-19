package com.alarms.sync.channels

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.telephony.SmsManager
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import com.alarms.sync.core.model.*
import com.alarms.sync.engine.routing.PayloadFormatter
import com.alarms.sync.engine.routing.SmsParseHolders

class SmsChannel(private val context: Context) {

    fun sendForwardedSms(
        cfg: ConfigSnapshot,
        job: DeliveryJob,
        msg: InboundMessage,
        bodyUntouched: String,
        attemptNum: Int,
        isFallback: Boolean
    ): ChannelResult {
        val targets = parseTargets(cfg.smsFwdTargets)
        if (targets.isEmpty()) {
            return ChannelResult(false, false, 400, 0L, 0L, 0L, "No SMS target numbers configured")
        }
        val formatted = PayloadFormatter.formatSmsForward(cfg, msg, bodyUntouched, attemptNum, isFallback)
        if (formatted.isBlank()) {
            return ChannelResult(false, false, 400, 0L, 0L, 0L, "Empty SMS payload")
        }

        val (primarySubId, primarySlot) = resolveTargetSubId(cfg, msg.simSlot, msg.subId)
        val selfNumbers = readDevicePhoneNumbers()

        var sentCount = 0
        var anyMultipart = false
        var lastErr = ""
        val t0 = SystemClock.elapsedRealtime()
        for ((targetIndex, target) in targets.withIndex()) {
            if (isSelfLoopNumber(target, selfNumbers)) {
                return ChannelResult(false, false, 400, 0L, 0L, 0L, "Self-loop blocked: $target")
            }
            val res = dispatchRawSms(
                jobId = job.id,
                destination = target,
                text = formatted,
                subId = primarySubId,
                simSlot = primarySlot,
                isP0Otp = msg.isOtp,
                allowAltSimFailover = cfg.smsFwdFailoverAltSim,
                targetIndex = targetIndex
            )
            if (res.success || res.pendingPartsMask) {
                sentCount++
                if (res.pendingPartsMask) anyMultipart = true
            } else {
                lastErr = res.message
                if (!res.transient) return res
            }
        }

        val lat = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
        return if (sentCount == targets.size) {
            ChannelResult(true, false, 200, 0L, 0L, lat, "Queued $sentCount SMS target(s)", pendingPartsMask = anyMultipart)
        } else {
            ChannelResult(false, true, 503, 0L, 0L, lat, lastErr.ifEmpty { "SMS dispatch partial failure" })
        }
    }

    fun sendDirectSms(
        destination: String,
        text: String,
        simSlotRequested: Int? = null,
        isP0Otp: Boolean = false
    ): ChannelResult {
        if (destination.isBlank() || text.isBlank()) {
            return ChannelResult(false, false, 400, 0L, 0L, 0L, "Invalid number or empty body")
        }
        val selfNumbers = readDevicePhoneNumbers()
        if (isSelfLoopNumber(destination, selfNumbers)) {
            return ChannelResult(false, false, 400, 0L, 0L, 0L, "Self-loop blocked")
        }
        val cfg = com.alarms.sync.core.storage.AlarmsDatabase.getInstance(context).getConfigSnapshot()
        val desiredSlot = simSlotRequested ?: when (cfg.smsFwdSimPref) {
            SmsSimSelection.SIM_2 -> 2
            else -> 1
        }
        val subId = findSubIdForSlot(desiredSlot)
        return dispatchRawSms(
            jobId = -1L,
            destination = destination.trim(),
            text = text,
            subId = subId,
            simSlot = desiredSlot,
            isP0Otp = isP0Otp,
            allowAltSimFailover = cfg.smsFwdFailoverAltSim,
            targetIndex = 0
        )
    }

    fun sendNotice(cfg: ConfigSnapshot, text: String): ChannelResult {
        val targets = parseTargets(cfg.smsFwdTargets)
        if (targets.isEmpty()) return ChannelResult(false, false, 400, 0L, 0L, 0L, "No SMS targets")
        val clean = SmsParseHolders.sanitizeGsm7Basic(text)
        return sendDirectSms(targets.first(), clean, isP0Otp = false)
    }

    private fun dispatchRawSms(
        jobId: Long,
        destination: String,
        text: String,
        subId: Int,
        simSlot: Int,
        isP0Otp: Boolean,
        allowAltSimFailover: Boolean,
        targetIndex: Int = 0
    ): ChannelResult {
        if (context.checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            return ChannelResult(false, false, 403, 0L, 0L, 0L, "SEND_SMS permission denied")
        }
        val t0 = SystemClock.elapsedRealtime()
        var activeSubId = subId
        var activeSlot = simSlot
        var mgr = getSmsManagerForSub(activeSubId)
        var parts = mgr.divideMessage(text) ?: ArrayList()
        if (parts.isEmpty()) {
            return ChannelResult(false, false, 400, 0L, 0L, 0L, "Empty SMS segments")
        }

        var quota = SmsUsageMonitor.checkAndReserve(context, activeSlot, parts.size, isP0Otp)
        if (!quota.allowed && allowAltSimFailover) {
            val altSlot = if (activeSlot == 1) 2 else 1
            val altSub = findSubIdForSlot(altSlot)
            if (altSub >= 0 && altSub != activeSubId) {
                val altQuota = SmsUsageMonitor.checkAndReserve(context, altSlot, parts.size, isP0Otp)
                if (altQuota.allowed) {
                    activeSlot = altSlot
                    activeSubId = altSub
                    mgr = getSmsManagerForSub(activeSubId)
                    parts = mgr.divideMessage(text) ?: ArrayList()
                    if (parts.isEmpty()) {
                        return ChannelResult(false, false, 400, 0L, 0L, 0L, "Empty SMS segments")
                    }
                    quota = altQuota
                }
            }
        }

        if (!quota.allowed) {
            return ChannelResult(
                success = false,
                transient = true,
                httpOrSmtpCode = 429,
                bytesL7 = 0L,
                bytesL3L4 = 0L,
                latencyMs = SystemClock.elapsedRealtime() - t0,
                message = quota.reason,
                retryAfterSec = (quota.waitMs / 1000L).coerceAtLeast(3L)
            )
        }

        return try {
            val total = parts.size
            if (total == 1) {
                val sentPi = buildPartPendingIntent(SmsSentReceiver::class.java, jobId, 0, total, targetIndex)
                val delivPi = buildPartPendingIntent(SmsDeliveredReceiver::class.java, jobId, 0, total, targetIndex)
                mgr.sendTextMessage(destination, null, parts[0], sentPi, delivPi)
            } else {
                val sentPis = ArrayList<PendingIntent>(total)
                val delivPis = ArrayList<PendingIntent>(total)
                for (i in 0 until total) {
                    sentPis.add(buildPartPendingIntent(SmsSentReceiver::class.java, jobId, i, total, targetIndex))
                    delivPis.add(buildPartPendingIntent(SmsDeliveredReceiver::class.java, jobId, i, total, targetIndex))
                }
                mgr.sendMultipartTextMessage(destination, null, parts, sentPis, delivPis)
            }
            val lat = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
            ChannelResult(true, false, 200, 0L, 0L, lat, "Dispatched $total part(s) via SIM$activeSlot", pendingPartsMask = total > 1)
        } catch (se: SecurityException) {
            ChannelResult(false, false, 403, 0L, 0L, 0L, "SecurityException: ${se.message}")
        } catch (t: Throwable) {
            ChannelResult(false, true, 503, 0L, 0L, 0L, "SMS send failed: ${t.message}")
        }
    }

    private fun buildPartPendingIntent(
        receiverCls: Class<*>,
        jobId: Long,
        partIndex: Int,
        partsTotal: Int,
        targetIndex: Int
    ): PendingIntent {
        val intent = Intent(context, receiverCls).apply {
            putExtra("job_id", jobId)
            putExtra("part_index", partIndex)
            putExtra("parts_total", partsTotal)
            putExtra("target_index", targetIndex)
        }
        val reqCode = computePartRequestCode(jobId, targetIndex, partIndex)
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        return PendingIntent.getBroadcast(context, reqCode, intent, flags)
    }

    companion object {
        internal fun computePartRequestCode(jobId: Long, targetIndex: Int, partIndex: Int): Int {
            var h = jobId.hashCode()
            h = 31 * h + targetIndex
            h = 31 * h + partIndex
            return h and 0x7FFFFFFF
        }
    }

    private fun getSmsManagerForSub(subId: Int): SmsManager {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val base = context.getSystemService(SmsManager::class.java)
                if (base != null && subId >= 0) base.createForSubscriptionId(subId)
                else base ?: @Suppress("DEPRECATION") SmsManager.getDefault()
            } else {
                @Suppress("DEPRECATION")
                if (subId >= 0) SmsManager.getSmsManagerForSubscriptionId(subId)
                else SmsManager.getDefault()
            }
        } catch (_: Throwable) {
            @Suppress("DEPRECATION")
            SmsManager.getDefault()
        }
    }

    private fun resolveTargetSubId(cfg: ConfigSnapshot, incomingSlot: Int, incomingSubId: Int): Pair<Int, Int> {
        return when (cfg.smsFwdSimPref) {
            SmsSimSelection.MATCH_INCOMING -> {
                if (incomingSubId >= 0) incomingSubId to incomingSlot
                else findSubIdForSlot(incomingSlot) to incomingSlot
            }
            SmsSimSelection.SIM_2 -> findSubIdForSlot(2) to 2
            SmsSimSelection.SIM_1 -> findSubIdForSlot(1) to 1
        }
    }

    @SuppressLint("MissingPermission")
    fun findSubIdForSlot(slotOneBased: Int): Int {
        if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            return -1
        }
        return try {
            val sm = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
                ?: return -1
            val list: List<SubscriptionInfo> = sm.activeSubscriptionInfoList ?: return -1
            val zeroBased = (slotOneBased - 1).coerceAtLeast(0)
            list.firstOrNull { it.simSlotIndex == zeroBased }?.subscriptionId
                ?: list.firstOrNull()?.subscriptionId
                ?: -1
        } catch (_: Throwable) {
            -1
        }
    }

    @SuppressLint("MissingPermission")
    fun readDevicePhoneNumbers(): Set<String> {
        val out = HashSet<String>()
        val hasPhoneState = context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
        val hasPhoneNums = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.checkSelfPermission(Manifest.permission.READ_PHONE_NUMBERS) == PackageManager.PERMISSION_GRANTED
        } else hasPhoneState
        if (!hasPhoneState && !hasPhoneNums) return out
        return try {
            val sm = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
                ?: return out
            val list = sm.activeSubscriptionInfoList ?: return out
            for (info in list) {
                @Suppress("DEPRECATION")
                val num = info.number
                if (!num.isNullOrBlank()) {
                    out.add(normalizeDigits(num))
                }
            }
            out
        } catch (_: SecurityException) {
            out
        }
    }

    fun isSelfLoopNumber(candidate: String, selfNumbers: Set<String>): Boolean {
        val norm = normalizeDigits(candidate)
        if (norm.length < 7) return false
        val tail = norm.takeLast(10)
        return selfNumbers.any { it.endsWith(tail) || tail.endsWith(it.takeLast(10)) }
    }

    private fun normalizeDigits(num: String): String = num.filter { it.isDigit() }

    private fun parseTargets(raw: String): List<String> =
        raw.split(',', ';', '\n').map { it.trim() }.filter { it.isNotEmpty() }
}
