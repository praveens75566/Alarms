package com.alarms.sync.channels

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.alarms.sync.core.model.ThreadRegistry
import com.alarms.sync.core.storage.AlarmsDatabase

class SmsDeliveredReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val jobId = intent.getLongExtra("job_id", -1L)
        val partIdx = intent.getIntExtra("part_index", 0)
        if (jobId <= 0L) return
        val ok = resultCode == Activity.RESULT_OK
        val code = resultCode
        val pending = goAsync()
        ThreadRegistry.dbWriter.execute {
            try {
                AlarmsDatabase.getInstance(context).recordFlight(
                    "SMS_DELIV",
                    if (ok) "ACK" else "NACK",
                    code,
                    "job=$jobId part=$partIdx"
                )
            } finally {
                pending.finish()
            }
        }
    }
}
