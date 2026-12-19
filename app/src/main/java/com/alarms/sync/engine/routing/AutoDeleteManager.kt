package com.alarms.sync.engine.routing

import android.app.role.RoleManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Telephony
import com.alarms.sync.core.model.ThreadRegistry
import com.alarms.sync.core.storage.AlarmsDatabase

/**
 * Auto-Delete Forwarded SMS (Default: OFF):
 * Runs ONLY after all assigned destinations reach terminal SENT.
 * - Immediate if system_sms_id was captured by SmsDeliverReceiver
 * - 2.5s delay if caught via inbox sync
 * - Wipes local body (retaining redacted line in 100-log buffer) and deletes content://sms/<id> when ROLE_SMS is active.
 */
object AutoDeleteManager {

    fun isDefaultSmsApp(context: Context): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val rm = context.getSystemService(RoleManager::class.java)
                rm?.isRoleHeld(RoleManager.ROLE_SMS) == true
            } else {
                Telephony.Sms.getDefaultSmsPackage(context) == context.packageName
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun onJobTerminalSent(context: Context, refId: Long) {
        val db = AlarmsDatabase.getInstance(context)
        val cfg = db.getConfigSnapshot()
        if (!cfg.autoDeleteEnabled) return
        if (!db.areAllJobsTerminalSentForRef(refId)) return

        val msg = db.getInboundByRefId(refId) ?: return
        if (msg.isDeleted) return

        val delayMs = if (msg.systemSmsId > 0L) 0L else 2_500L
        val appCtx = context.applicationContext
        val wipeTask = Runnable {
            ThreadRegistry.dbWriter.execute {
                try {
                    val innerDb = AlarmsDatabase.getInstance(appCtx)
                    if (!innerDb.areAllJobsTerminalSentForRef(refId)) return@execute
                    innerDb.wipeLocalMessageBody(refId)
                    if (isDefaultSmsApp(appCtx)) {
                        deleteFromSystemInbox(appCtx, msg.systemSmsId, msg.sender, msg.receivedTimestampMs)
                    }
                    innerDb.recordFlight("AUTODEL", "WIPED", 200, "ref=$refId sysId=${msg.systemSmsId}")
                } catch (t: Throwable) {
                    AlarmsDatabase.getInstance(appCtx).recordFlight("AUTODEL", "ERR", 500, "${t.javaClass.simpleName}: ${t.message}")
                }
            }
        }
        if (delayMs > 0L) {
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(wipeTask, delayMs)
        } else {
            wipeTask.run()
        }
    }

    fun deleteFromSystemInbox(context: Context, systemSmsId: Long, sender: String, recvTs: Long): Int {
        if (!isDefaultSmsApp(context)) return 0
        return try {
            if (systemSmsId > 0L) {
                context.contentResolver.delete(Uri.parse("content://sms/$systemSmsId"), null, null)
            } else {
                // Best-effort match by address & timestamp window when captured via SMS_RECEIVED
                val minT = recvTs - 5_000L
                val maxT = recvTs + 5_000L
                context.contentResolver.delete(
                    Telephony.Sms.Inbox.CONTENT_URI,
                    "address = ? AND date BETWEEN ? AND ?",
                    arrayOf(sender, minT.toString(), maxT.toString())
                )
            }
        } catch (_: Throwable) {
            0
        }
    }
}
