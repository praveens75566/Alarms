package com.alarms.sync.engine.capture

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.alarms.sync.core.model.PowerMode
import com.alarms.sync.core.storage.DeStateStore

/**
 * Re-posts the minimal "Alarms" ongoing notification if an OEM allows swiping it away
 * while !is_full_shutdown && power_mode == ANCHOR.
 */
class NotificationReanchorReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (DeStateStore.isFullShutdown(context)) return
        if (DeStateStore.getPowerMode(context) != PowerMode.ANCHOR) return
        SurvivalScheduler.startAnchorServiceSafe(context, AlarmsSyncService.ACTION_REANCHOR_NOTIF)
    }
}
