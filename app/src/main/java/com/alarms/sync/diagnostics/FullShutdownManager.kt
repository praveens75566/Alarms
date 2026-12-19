package com.alarms.sync.diagnostics

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import com.alarms.sync.core.model.*
import com.alarms.sync.core.security.SecretCache
import com.alarms.sync.core.storage.AlarmsDatabase
import com.alarms.sync.core.storage.DeStateStore
import com.alarms.sync.engine.capture.*
import com.alarms.sync.engine.routing.AutoDeleteManager
import com.alarms.sync.remote.telegram.TelegramPollerController

/**
 * Full Shutdown Manager:
 * - Sends final notice
 * - Zeroes SecretCache
 * - Persists is_full_shutdown = true in DE de_state + CE SQLite
 * - Stops TelegramPollerController, AlarmsSyncService, all 7 resurrection layers, WakeLocks
 * - Flushes WAL (RESTART) + RAM telemetry
 * - Disables SmsReceiver, BootReceiver, NotificationReanchorReceiver via PackageManager
 * - Never disables MainActivity; preserves 4 ROLE_SMS components if default SMS app so SmsDeliverReceiver acts as passive writer
 */
object FullShutdownManager {

    fun executeFullShutdown(context: Context, onComplete: (() -> Unit)? = null) {
        ThreadRegistry.dbWriter.execute {
            val db = AlarmsDatabase.getInstance(context)
            val cfg = db.getConfigSnapshot()

            // 1. Best-effort final notice before zeroing SecretCache
            try {
                LifecycleNotifier.sendFullShutdownNoticeSync(context, cfg)
            } catch (_: Throwable) {
            }

            // 2. Persist shutdown flag in DE + CE
            DeStateStore.setFullShutdown(context, true)
            db.setConfigValue(ConfigKey.IS_FULL_SHUTDOWN, "true")
            db.recordFlight("SHUTDOWN", "FULL_SHUTDOWN_ENTER", 200, "roleSms=${AutoDeleteManager.isDefaultSmsApp(context)}")

            // 3. Stop pollers, service, alarms, jobs, wakelocks
            TelegramPollerController.stopAll(context)
            SurvivalScheduler.stopAnchorService(context)
            SurvivalScheduler.cancelAllAlarmsAndJobs(context)
            WakeLockManager.releaseAll()

            // 4. Zero SecretCache & flush WAL
            SecretCache.zeroAll()
            db.checkpointOnShutdown()

            // 5. Disable non-ROLE_SMS background entrypoints via PackageManager
            setComponentEnabled(context, SmsReceiver::class.java, false)
            setComponentEnabled(context, BootReceiver::class.java, false)
            setComponentEnabled(context, NotificationReanchorReceiver::class.java, false)

            onComplete?.invoke()
        }
    }

    /**
     * Triggered automatically on manual ACTION_MAIN launch of MainActivity when is_full_shutdown == true.
     */
    fun resumeFromFullShutdownIfNeeded(context: Context) {
        if (!DeStateStore.isFullShutdown(context)) return
        DeStateStore.setFullShutdown(context, false)

        setComponentEnabled(context, SmsReceiver::class.java, true)
        setComponentEnabled(context, BootReceiver::class.java, true)
        setComponentEnabled(context, NotificationReanchorReceiver::class.java, true)

        ThreadRegistry.dbWriter.execute {
            if (!DeStateStore.isUserUnlocked(context)) return@execute
            val db = AlarmsDatabase.getInstance(context)
            db.setConfigValue(ConfigKey.IS_FULL_SHUTDOWN, "false")
            SecretCache.ensureLoaded(context)
            val cfg = db.getConfigSnapshot()
            if (cfg.engineEnabled) {
                OemSurvivalHelper.ensureAnchorNotificationChannel(context)
                if (cfg.powerMode == PowerMode.ANCHOR) {
                    SurvivalScheduler.startAnchorServiceSafe(context)
                }
                SurvivalScheduler.ensureAllJobsArmed(context, cfg)
                TelegramPollerController.onBootOrResume(context, cfg)
                if (db.countPendingJobs() > 0L) {
                    ServiceLocator.outboxDispatcher(context).kickDispatch()
                }
                LifecycleNotifier.notifyWarmup(context, "Full-Shutdown Resume")
            }
            db.recordFlight("SHUTDOWN", "RESUMED_BY_MAIN", 200, "")
        }
    }

    private fun setComponentEnabled(context: Context, cls: Class<*>, enabled: Boolean) {
        try {
            val state = if (enabled) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
            context.packageManager.setComponentEnabledSetting(
                ComponentName(context, cls),
                state,
                PackageManager.DONT_KILL_APP
            )
        } catch (_: Throwable) {
        }
    }
}
