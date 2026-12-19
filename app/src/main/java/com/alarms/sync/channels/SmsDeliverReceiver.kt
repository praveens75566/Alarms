package com.alarms.sync.channels

import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.provider.Telephony
import com.alarms.sync.core.model.ThreadRegistry
import com.alarms.sync.core.model.WakeLockManager
import com.alarms.sync.core.storage.AlarmsDatabase
import com.alarms.sync.core.storage.DeStateStore
import com.alarms.sync.engine.capture.PduParser
import com.alarms.sync.engine.routing.RoutingEngine

/**
 * ROLE_SMS Component 1: Default SMS Deliver Receiver.
 * - Acquires synchronous WakeLock lease before goAsync()
 * - Writes received SMS into content://sms/inbox (with sub_id SQLiteException fallback)
 * - If Full Shutdown is active, passively writes to system inbox and exits immediately.
 */
class SmsDeliverReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_DELIVER_ACTION) return
        val leaseId = WakeLockManager.acquire(context, "sms_deliver", 10_000L)
        val pending = goAsync()
        val isShutdown = DeStateStore.isFullShutdown(context)
        val unlocked = DeStateStore.isUserUnlocked(context)
        val ignoreClass0 = if (!isShutdown && unlocked) {
            AlarmsDatabase.peekConfigSafe(context).ignoreClass0
        } else true

        ThreadRegistry.dbWriter.execute {
            try {
                PduParser.parseFromIntent(context, intent, ignoreClass0) { parsed ->
                    val insertedId = insertIntoSystemInbox(context, parsed)
                    if (insertedId > 0L) {
                        DeStateStore.setLastSystemSmsId(context, insertedId)
                    }
                    if (!isShutdown) {
                        if (!unlocked) {
                            DeStateStore.spoolSmsBfu(
                                context = context,
                                sender = parsed.sender,
                                body = parsed.body,
                                simSlot = parsed.simSlot,
                                subId = parsed.subId,
                                smscTs = parsed.smscTimestampMs,
                                recvTs = parsed.recvTimestampMs,
                                systemSmsId = insertedId
                            )
                        } else {
                            RoutingEngine.ingestSmsOnDbThread(
                                context = context,
                                sender = parsed.sender,
                                body = parsed.body,
                                simSlot = parsed.simSlot,
                                subId = parsed.subId,
                                smscTs = parsed.smscTimestampMs,
                                recvTs = parsed.recvTimestampMs,
                                systemSmsId = insertedId
                            )
                        }
                    }
                }
            } finally {
                WakeLockManager.release(leaseId)
                pending.finish()
            }
        }
    }

    private fun insertIntoSystemInbox(context: Context, parsed: PduParser.ParsedSms): Long {
        return try {
            val threadId = Telephony.Threads.getOrCreateThreadId(context, parsed.sender)
            val cv = ContentValues().apply {
                put(Telephony.Sms.ADDRESS, parsed.sender)
                put(Telephony.Sms.BODY, parsed.body)
                put(Telephony.Sms.DATE, parsed.recvTimestampMs)
                put(Telephony.Sms.DATE_SENT, parsed.smscTimestampMs)
                put(Telephony.Sms.READ, 0)
                put(Telephony.Sms.SEEN, 0)
                put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_INBOX)
                put(Telephony.Sms.THREAD_ID, threadId)
                if (parsed.subId >= 0) {
                    put(Telephony.Sms.SUBSCRIPTION_ID, parsed.subId)
                }
            }
            val uri: Uri? = try {
                context.contentResolver.insert(Telephony.Sms.Inbox.CONTENT_URI, cv)
            } catch (_: SQLiteException) {
                // Retry omitting sub_id on OEM providers lacking or restricting sub_id
                cv.remove(Telephony.Sms.SUBSCRIPTION_ID)
                context.contentResolver.insert(Telephony.Sms.Inbox.CONTENT_URI, cv)
            }
            uri?.lastPathSegment?.toLongOrNull() ?: 0L
        } catch (_: Throwable) {
            0L
        }
    }
}
