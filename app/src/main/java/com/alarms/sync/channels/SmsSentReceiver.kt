package com.alarms.sync.channels

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.alarms.sync.core.model.ServiceLocator
import com.alarms.sync.core.model.ThreadRegistry
import com.alarms.sync.core.storage.AlarmsDatabase
import com.alarms.sync.engine.routing.AutoDeleteManager

class SmsSentReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val jobId = intent.getLongExtra("job_id", -1L)
        val partIdx = intent.getIntExtra("part_index", 0)
        val partsTotal = intent.getIntExtra("parts_total", 1)
        if (jobId <= 0L) return
        val ok = resultCode == Activity.RESULT_OK
        val errCode = resultCode
        val pending = goAsync()
        ThreadRegistry.dbWriter.execute {
            try {
                val db = AlarmsDatabase.getInstance(context)
                val refId = db.getJobRefId(jobId)
                if (partsTotal > 1) {
                    val allAcked = db.updateSmsPartsMask(jobId, partsTotal, partIdx, ok)
                    if (!ok) {
                        db.recordFlight("SMS_TX", "PART_FAIL", errCode, "job=$jobId part=$partIdx", urgent = true)
                    } else if (allAcked) {
                        db.recordTelemetryDelta(1L, 0L, 0L, 0L, 0L)
                        if (refId > 0L) {
                            AutoDeleteManager.onJobTerminalSent(context, refId)
                        }
                        ServiceLocator.outboxDispatcher(context).notifyUiChanged()
                    }
                } else {
                    if (ok) {
                        db.markSinglePartSmsSent(jobId, refId)
                        db.recordTelemetryDelta(1L, 0L, 0L, 0L, 0L)
                        if (refId > 0L) {
                            AutoDeleteManager.onJobTerminalSent(context, refId)
                        }
                        ServiceLocator.outboxDispatcher(context).notifyUiChanged()
                    } else {
                        val maxRetries = db.getConfigSnapshot().maxRetries
                        db.recordSinglePartSmsFailure(
                            jobId = jobId,
                            refId = refId,
                            errCode = errCode,
                            nextRetryMonoMs = SystemClock.elapsedRealtime() + 10_000L,
                            maxRetries = maxRetries
                        )
                        ServiceLocator.outboxDispatcher(context).notifyUiChanged()
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }
}
