package com.alarms.sync.engine.capture

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.alarms.sync.core.model.PowerMode
import com.alarms.sync.core.model.ServiceLocator
import com.alarms.sync.core.model.ThreadRegistry
import com.alarms.sync.core.model.WakeLockManager
import com.alarms.sync.core.storage.AlarmsDatabase
import com.alarms.sync.core.storage.DeStateStore

/**
 * Handles AlarmManager triggers:
 * - ACTION_REVIVE_ANCHOR (1s swipe-revival)
 * - ACTION_PENDING_WATCHDOG (setWindow 3m pending retry watchdog)
 * - ACTION_POLL_MODE2 (Telegram Mode 2 continuous poll tick)
 * - ACTION_DEADMAN_HEARTBEAT (non-wakeup 12h/24h radio-piggybacked heartbeat)
 */
class AlarmTriggerReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (DeStateStore.isFullShutdown(context)) return
        val action = intent.action ?: return
        val leaseId = WakeLockManager.acquire(context, "alarm_trig", 10_000L)
        val pending = goAsync()

        ThreadRegistry.dbWriter.execute {
            try {
                if (!DeStateStore.isUserUnlocked(context)) return@execute
                val db = AlarmsDatabase.getInstance(context)
                val cfg = db.getConfigSnapshot()
                if (!cfg.engineEnabled || cfg.isFullShutdown) return@execute

                when (action) {
                    ACTION_REVIVE_ANCHOR -> {
                        if (cfg.powerMode == PowerMode.ANCHOR) {
                            SurvivalScheduler.startAnchorServiceSafe(context)
                        }
                        if (db.countPendingJobs() > 0L) {
                            ServiceLocator.outboxDispatcher(context).kickDispatch()
                        }
                    }
                    ACTION_PENDING_WATCHDOG -> {
                        val count = db.countPendingJobs()
                        if (count > 0L) {
                            ServiceLocator.outboxDispatcher(context).kickDispatch()
                            SurvivalScheduler.schedulePendingWatchdog(context, count)
                        }
                    }
                    ACTION_POLL_MODE1 -> {
                        com.alarms.sync.remote.telegram.TelegramPollerController.onMode1AlarmTick(context)
                    }
                    ACTION_POLL_MODE2 -> {
                        com.alarms.sync.remote.telegram.TelegramPollerController.onMode2AlarmTick(context)
                    }
                    ACTION_DEADMAN_HEARTBEAT -> {
                        com.alarms.sync.diagnostics.LifecycleNotifier.sendDeadmanHeartbeat(context)
                        SurvivalScheduler.scheduleDeadmanHeartbeat(context, cfg.deadmanHours)
                    }
                }
            } finally {
                WakeLockManager.release(leaseId)
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_REVIVE_ANCHOR = "com.alarms.sync.ALARM_REVIVE"
        const val ACTION_PENDING_WATCHDOG = "com.alarms.sync.ALARM_WATCHDOG"
        const val ACTION_POLL_MODE1 = "com.alarms.sync.ALARM_POLL_MODE1"
        const val ACTION_POLL_MODE2 = "com.alarms.sync.ALARM_POLL_MODE2"
        const val ACTION_DEADMAN_HEARTBEAT = "com.alarms.sync.ALARM_DEADMAN"
    }
}
