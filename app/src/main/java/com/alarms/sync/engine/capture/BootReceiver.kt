package com.alarms.sync.engine.capture

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.alarms.sync.core.model.PowerMode
import com.alarms.sync.core.model.ServiceLocator
import com.alarms.sync.core.model.ThreadRegistry
import com.alarms.sync.core.model.WakeLockManager
import com.alarms.sync.core.security.SecretCache
import com.alarms.sync.core.storage.AlarmsDatabase
import com.alarms.sync.core.storage.DeStateStore
import com.alarms.sync.engine.routing.RoutingEngine

/**
 * Handles LOCKED_BOOT_COMPLETED, BOOT_COMPLETED, MY_PACKAGE_REPLACED, and ACTION_SHUTDOWN.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action == Intent.ACTION_SHUTDOWN) {
            if (DeStateStore.isUserUnlocked(context)) {
                try {
                    AlarmsDatabase.getInstance(context).checkpointOnShutdown()
                } catch (_: Throwable) {
                }
            }
            return
        }

        if (DeStateStore.isFullShutdown(context)) return

        val leaseId = WakeLockManager.acquire(context, "boot_rx", 10_000L)
        val pending = goAsync()
        ThreadRegistry.dbWriter.execute {
            try {
                if (!DeStateStore.isUserUnlocked(context)) {
                    // Direct Boot (BFU): only start anchor if safe, zero CE DB or Keystore calls
                    return@execute
                }
                val db = AlarmsDatabase.getInstance(context)
                SecretCache.ensureLoaded(context)
                DeStateStore.flushDeSpoolToCe(context) { spooled ->
                    RoutingEngine.ingestSmsOnDbThread(
                        context = context,
                        sender = spooled.sender,
                        body = spooled.body,
                        simSlot = spooled.simSlot,
                        subId = spooled.subId,
                        smscTs = spooled.smscTs,
                        recvTs = spooled.recvTs,
                        systemSmsId = spooled.systemSmsId
                    )
                }

                db.reapExpiredLeases()
                val cfg = db.getConfigSnapshot()
                OemSurvivalHelper.ensureAnchorNotificationChannel(context)
                if (cfg.engineEnabled && !cfg.isFullShutdown) {
                    if (cfg.powerMode == PowerMode.ANCHOR) {
                        SurvivalScheduler.startAnchorServiceSafe(context)
                    }
                    SurvivalScheduler.ensureAllJobsArmed(context, cfg)
                    if (db.countPendingJobs() > 0L) {
                        ServiceLocator.outboxDispatcher(context).kickDispatch()
                    }
                    com.alarms.sync.remote.telegram.TelegramPollerController.onBootOrResume(context, cfg)

                    val eventTag = if (action == Intent.ACTION_MY_PACKAGE_REPLACED) "APK Updated" else "Device Boot"
                    com.alarms.sync.diagnostics.LifecycleNotifier.notifyWarmup(context, eventTag)
                }
            } finally {
                WakeLockManager.release(leaseId)
                pending.finish()
            }
        }
    }
}
