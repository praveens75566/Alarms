package com.alarms.sync.engine.capture

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import com.alarms.sync.core.model.ThreadRegistry
import com.alarms.sync.core.model.WakeLockManager
import com.alarms.sync.core.storage.AlarmsDatabase
import com.alarms.sync.core.storage.DeStateStore
import com.alarms.sync.engine.routing.AutoDeleteManager
import com.alarms.sync.engine.routing.RoutingEngine

/**
 * Standard SMS_RECEIVED capture receiver (exits immediately when ROLE_SMS is held or Full Shutdown is active).
 * Acquires synchronous non-ref-counted PARTIAL_WAKE_LOCK before calling goAsync().
 */
class SmsReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        if (DeStateStore.isFullShutdown(context)) return
        if (AutoDeleteManager.isDefaultSmsApp(context)) return

        val leaseId = WakeLockManager.acquire(context, "sms_rx", 10_000L)
        val pending = goAsync()
        val unlocked = DeStateStore.isUserUnlocked(context)
        val ignoreClass0 = if (unlocked) AlarmsDatabase.peekConfigSafe(context).ignoreClass0 else true

        ThreadRegistry.dbWriter.execute {
            try {
                PduParser.parseFromIntent(context, intent, ignoreClass0) { parsed ->
                    if (!unlocked) {
                        DeStateStore.spoolSmsBfu(
                            context = context,
                            sender = parsed.sender,
                            body = parsed.body,
                            simSlot = parsed.simSlot,
                            subId = parsed.subId,
                            smscTs = parsed.smscTimestampMs,
                            recvTs = parsed.recvTimestampMs,
                            systemSmsId = 0L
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
                            systemSmsId = 0L
                        )
                    }
                }
            } finally {
                WakeLockManager.release(leaseId)
                pending.finish()
            }
        }
    }
}
