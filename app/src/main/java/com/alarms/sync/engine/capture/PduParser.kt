package com.alarms.sync.engine.capture

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.telephony.SmsMessage
import android.telephony.SubscriptionManager
import com.alarms.sync.core.model.ThreadRegistry
import com.alarms.sync.core.model.WakeLockManager
import java.util.concurrent.ConcurrentHashMap

/**
 * Multi-OEM Dual-SIM PDU parser with Class-0 Flash SMS detection and 3GPP-only UDH multipart
 * cross-broadcast buffering (1.5s window).
 */
object PduParser {
    private const val SUB_KEY_STD = "android.telephony.extra.SUBSCRIPTION_INDEX"

    data class ParsedSms(
        val sender: String,
        val body: String,
        val simSlot: Int,
        val subId: Int,
        val smscTimestampMs: Long,
        val recvTimestampMs: Long,
        val isClass0: Boolean
    )

    private data class ConcatKey(val sender: String, val refNum: Int, val subId: Int)
    private class ConcatBucket(
        val totalParts: Int,
        val simSlot: Int,
        val smscTs: Long,
        val recvTs: Long,
        val parts: Array<String?>,
        var receivedCount: Int = 0
    )

    private val concatBuckets = ConcurrentHashMap<ConcatKey, ConcatBucket>()
    private val mainHandler by lazy(LazyThreadSafetyMode.NONE) { Handler(Looper.getMainLooper()) }

    fun extractSubId(intent: Intent): Int {
        val keys = arrayOf(SUB_KEY_STD, "subscription", "sub_id", "slot", "phone")
        for (k in keys) {
            if (intent.hasExtra(k)) {
                val v = intent.getIntExtra(k, -1)
                if (v >= 0) return v
                val lv = intent.getLongExtra(k, -1L)
                if (lv >= 0L) return lv.toInt()
            }
        }
        return -1
    }

    fun resolveSimSlot(context: Context, subId: Int, intent: Intent? = null): Int {
        val explicitSlot = intent?.getIntExtra("slot", -1) ?: -1
        if (explicitSlot in 0..1) return explicitSlot + 1
        if (subId < 0) return 1
        if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            return 1
        }
        return try {
            val sm = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
            val info = sm?.activeSubscriptionInfoList?.firstOrNull { it.subscriptionId == subId }
            if (info != null) (info.simSlotIndex + 1).coerceIn(1, 2) else 1
        } catch (_: Throwable) {
            1
        }
    }

    /**
     * Parses PDUs from SMS_RECEIVED or SMS_DELIVER intent.
     * Immediately concatenates same-sender PDUs within the same broadcast, and buffers missing
     * cross-broadcast 3GPP UDH segments for 1.5s before emitting.
     */
    fun parseFromIntent(
        context: Context,
        intent: Intent,
        ignoreClass0: Boolean,
        onCompleteSms: (ParsedSms) -> Unit
    ) {
        val extras = intent.extras ?: return
        @Suppress("DEPRECATION")
        val pdusObj = extras.get("pdus") as? Array<*> ?: return
        if (pdusObj.isEmpty()) return

        val format = intent.getStringExtra("format")
        val subId = extractSubId(intent)
        val simSlot = resolveSimSlot(context, subId, intent)
        val recvTs = System.currentTimeMillis()

        val grouped = LinkedHashMap<String, MutableList<Pair<SmsMessage, ByteArray>>>()
        var anyClass0 = false
        var smscTs = 0L

        for (raw in pdusObj) {
            val bytes = raw as? ByteArray ?: continue
            val msg = try {
                SmsMessage.createFromPdu(bytes, format)
            } catch (_: Throwable) {
                null
            } ?: continue
            if (msg.messageClass == SmsMessage.MessageClass.CLASS_0) {
                anyClass0 = true
            }
            if (smscTs == 0L && msg.timestampMillis > 0L) {
                smscTs = msg.timestampMillis
            }
            val addr = msg.displayOriginatingAddress ?: msg.originatingAddress ?: "UNKNOWN"
            grouped.getOrPut(addr) { ArrayList(pdusObj.size) }.add(msg to bytes)
        }

        if (ignoreClass0 && anyClass0) return

        for ((sender, pairs) in grouped) {
            if (format == "3gpp" && pairs.size == 1) {
                val (singleMsg, rawPdu) = pairs[0]
                val udhInfo = parseGsmUdhConcat(singleMsg.userData) ?: parseRaw3gppTpUdhi(rawPdu)
                if (udhInfo != null && udhInfo.totalParts > 1) {
                    handleCrossBroadcastMultipart(
                        appContext = context.applicationContext,
                        sender = sender,
                        subId = subId,
                        simSlot = simSlot,
                        smscTs = if (smscTs > 0L) smscTs else recvTs,
                        recvTs = recvTs,
                        isClass0 = anyClass0,
                        udh = udhInfo,
                        partBody = singleMsg.displayMessageBody ?: singleMsg.messageBody ?: "",
                        onCompleteSms = onCompleteSms
                    )
                    continue
                }
            }
            val bodySb = StringBuilder(pairs.size * 160)
            for ((m, _) in pairs) {
                bodySb.append(m.displayMessageBody ?: m.messageBody ?: "")
            }
            onCompleteSms(
                ParsedSms(
                    sender = sender,
                    body = bodySb.toString(),
                    simSlot = simSlot,
                    subId = subId,
                    smscTimestampMs = if (smscTs > 0L) smscTs else recvTs,
                    recvTimestampMs = recvTs,
                    isClass0 = anyClass0
                )
            )
        }
    }

    data class UdhConcat(val refNum: Int, val totalParts: Int, val seqNum: Int)

    /**
     * Inspects GSM User Data Header IEI 0x00 (8-bit ref) or 0x08 (16-bit ref) for 3GPP PDUs.
     */
    fun parseGsmUdhConcat(userData: ByteArray?): UdhConcat? {
        if (userData == null || userData.size < 6) return null
        val udhl = userData[0].toInt() and 0xFF
        if (udhl <= 0 || udhl + 1 > userData.size) return null
        var idx = 1
        while (idx + 1 < udhl + 1) {
            val iei = userData[idx].toInt() and 0xFF
            val iedl = userData[idx + 1].toInt() and 0xFF
            if (idx + 2 + iedl > udhl + 1) break
            if (iei == 0x00 && iedl == 3) {
                val ref = userData[idx + 2].toInt() and 0xFF
                val total = userData[idx + 3].toInt() and 0xFF
                val seq = userData[idx + 4].toInt() and 0xFF
                if (total > 1 && seq in 1..total) return UdhConcat(ref, total, seq)
            } else if (iei == 0x08 && iedl == 4) {
                val ref = ((userData[idx + 2].toInt() and 0xFF) shl 8) or (userData[idx + 3].toInt() and 0xFF)
                val total = userData[idx + 4].toInt() and 0xFF
                val seq = userData[idx + 5].toInt() and 0xFF
                if (total > 1 && seq in 1..total) return UdhConcat(ref, total, seq)
            }
            idx += 2 + iedl
        }
        return null
    }

    /**
     * Fallback parser inspecting raw 3GPP SMS-DELIVER TP-UDHI (bit 0x40) directly from PDU bytes
     * when vendor telephony frameworks omit the UDH header from SmsMessage.userData.
     */
    fun parseRaw3gppTpUdhi(rawPdu: ByteArray?): UdhConcat? {
        if (rawPdu == null || rawPdu.size < 18) return null
        val smscLen = rawPdu[0].toInt() and 0xFF
        var idx = 1 + smscLen
        if (idx >= rawPdu.size) return null
        val firstOctet = rawPdu[idx].toInt() and 0xFF
        val hasUdhi = (firstOctet and 0x40) != 0
        if (!hasUdhi) return null
        idx += 1 // TP-MTI / flags
        if (idx >= rawPdu.size) return null
        val oaDigits = rawPdu[idx].toInt() and 0xFF
        val oaBytes = (oaDigits + 1) / 2
        idx += 1 + 1 + oaBytes // oaLen + toa + oaAddr
        idx += 1 + 1 + 7 + 1 // TP-PID + TP-DCS + TP-SCTS(7) + TP-UDL
        if (idx >= rawPdu.size) return null
        val udSlice = rawPdu.copyOfRange(idx, rawPdu.size)
        return parseGsmUdhConcat(udSlice)
    }

    private fun handleCrossBroadcastMultipart(
        appContext: Context,
        sender: String,
        subId: Int,
        simSlot: Int,
        smscTs: Long,
        recvTs: Long,
        isClass0: Boolean,
        udh: UdhConcat,
        partBody: String,
        onCompleteSms: (ParsedSms) -> Unit
    ) {
        val key = ConcatKey(sender, udh.refNum, subId)
        if (!concatBuckets.containsKey(key) && concatBuckets.size >= 32) {
            val firstKey = concatBuckets.keys.firstOrNull()
            if (firstKey != null) concatBuckets.remove(firstKey)
        }
        val bucket = concatBuckets.computeIfAbsent(key) {
            ConcatBucket(udh.totalParts, simSlot, smscTs, recvTs, arrayOfNulls(udh.totalParts))
        }
        var emitNow = false
        var shouldScheduleTimeout = false
        synchronized(bucket) {
            val firstPart = bucket.receivedCount == 0
            val slotIdx = (udh.seqNum - 1).coerceIn(0, bucket.totalParts - 1)
            if (bucket.parts[slotIdx] == null) {
                bucket.parts[slotIdx] = partBody
                bucket.receivedCount++
            }
            if (bucket.receivedCount >= bucket.totalParts) {
                emitNow = true
            } else if (firstPart) {
                shouldScheduleTimeout = true
            }
        }
        if (emitNow) {
            concatBuckets.remove(key)
            val full = bucket.parts.joinToString("") { it ?: "" }
            onCompleteSms(ParsedSms(sender, full, bucket.simSlot, subId, bucket.smscTs, bucket.recvTs, isClass0))
        } else if (shouldScheduleTimeout) {
            mainHandler.postDelayed({
                val expired = concatBuckets.remove(key) ?: return@postDelayed
                val partial = expired.parts.joinToString("") { it ?: "" }
                if (partial.isNotEmpty()) {
                    val sms = ParsedSms(sender, partial, expired.simSlot, subId, expired.smscTs, expired.recvTs, isClass0)
                    ThreadRegistry.dbWriter.execute {
                        val wl = WakeLockManager.acquire(appContext, "alarms:concat_timeout", 5_000L)
                        try {
                            onCompleteSms(sms)
                        } finally {
                            WakeLockManager.release(wl)
                        }
                    }
                }
            }, 1_500L)
        }
    }
}
