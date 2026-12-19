package com.alarms.sync.engine.capture

import android.app.AlarmManager
import android.app.ForegroundServiceStartNotAllowedException
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import com.alarms.sync.core.model.ConfigSnapshot
import com.alarms.sync.core.model.JobIds
import com.alarms.sync.core.model.PowerMode
import com.alarms.sync.core.storage.DeStateStore

/**
 * Coordinates the 7-layer survival mesh:
 * - Safe API 31+ startForegroundService() with ForegroundServiceStartNotAllowedException -> JOB_ID_EXPEDITED
 * - 15m persisted JOB_ID_RESURRECT
 * - TriggerContentUri JOB_ID_INBOX_WATCH (content://sms, never persisted)
 * - Charging+idle JOB_ID_MAINTENANCE
 * - Pending-only AlarmManager.setWindow(3m) watchdog (cancelled completely at 0 pending)
 * - Non-wakeup ELAPSED_REALTIME Dead Man's Switch heartbeat (12h/24h)
 */
object SurvivalScheduler {

    fun startAnchorServiceSafe(context: Context, action: String? = null) {
        if (DeStateStore.isFullShutdown(context)) return
        val intent = Intent(context, AlarmsSyncService::class.java).apply {
            if (action != null) this.action = action
        }
        try {
            context.startForegroundService(intent)
        } catch (e: Throwable) {
            if ((Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && e is ForegroundServiceStartNotAllowedException) ||
                e is SecurityException
            ) {
                scheduleExpeditedFallback(context)
            }
        }
    }

    fun stopAnchorService(context: Context) {
        try {
            context.stopService(Intent(context, AlarmsSyncService::class.java))
        } catch (_: Throwable) {
        }
    }

    fun ensureAllJobsArmed(context: Context, cfg: ConfigSnapshot) {
        if (DeStateStore.isFullShutdown(context) || !cfg.engineEnabled) return
        scheduleResurrectJob(context)
        scheduleInboxWatchJob(context)
        scheduleMaintenanceJob(context)
        if (cfg.deadmanHours > 0) {
            scheduleDeadmanHeartbeat(context, cfg.deadmanHours)
        }
    }

    fun scheduleResurrectJob(context: Context) {
        val js = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
        val comp = ComponentName(context, ResurrectionJobService::class.java)
        val info = JobInfo.Builder(JobIds.JOB_ID_RESURRECT, comp)
            .setPeriodic(15 * 60_000L)
            .setPersisted(true)
            .build()
        try {
            js.schedule(info)
        } catch (_: Throwable) {
        }
    }

    fun scheduleInboxWatchJob(context: Context) {
        val js = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
        val comp = ComponentName(context, ResurrectionJobService::class.java)
        val trigger = JobInfo.TriggerContentUri(
            Uri.parse("content://sms"),
            JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS
        )
        val info = JobInfo.Builder(JobIds.JOB_ID_INBOX_WATCH, comp)
            .addTriggerContentUri(trigger)
            .setTriggerContentUpdateDelay(2_000L)
            .setTriggerContentMaxDelay(4_000L)
            // Never call setPersisted(true) with TriggerContentUri
            .build()
        try {
            js.schedule(info)
        } catch (_: Throwable) {
        }
    }

    fun scheduleMaintenanceJob(context: Context) {
        val js = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
        val comp = ComponentName(context, ResurrectionJobService::class.java)
        val info = JobInfo.Builder(JobIds.JOB_ID_MAINTENANCE, comp)
            .setRequiresCharging(true)
            .setRequiresDeviceIdle(true)
            .setPeriodic(24 * 60 * 60_000L)
            .setPersisted(true)
            .build()
        try {
            js.schedule(info)
        } catch (_: Throwable) {
        }
    }

    fun scheduleExpeditedFallback(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val js = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
        val comp = ComponentName(context, ResurrectionJobService::class.java)
        val info = JobInfo.Builder(JobIds.JOB_ID_EXPEDITED, comp)
            .setExpedited(true)
            .build()
        try {
            js.schedule(info)
        } catch (_: Throwable) {
        }
    }

    fun scheduleOneSecondRevival(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pi = alarmPendingIntent(context, AlarmTriggerReceiver.ACTION_REVIVE_ANCHOR, 201)
        val triggerAt = SystemClock.elapsedRealtime() + 1_000L
        scheduleExactOrWindowSafe(context, am, AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
    }

    /**
     * Pending-only Watchdog: armed via setWindow() 3 min ahead strictly while pending > 0; cancelled at 0.
     */
    fun schedulePendingWatchdog(context: Context, pendingCount: Long) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pi = alarmPendingIntent(context, AlarmTriggerReceiver.ACTION_PENDING_WATCHDOG, 202)
        if (pendingCount <= 0L) {
            am.cancel(pi)
            return
        }
        val start = SystemClock.elapsedRealtime() + 3 * 60_000L
        try {
            am.setWindow(AlarmManager.ELAPSED_REALTIME_WAKEUP, start, 60_000L, pi)
        } catch (_: Throwable) {
        }
    }

    fun scheduleDeadmanHeartbeat(context: Context, intervalHours: Int) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pi = alarmPendingIntent(context, AlarmTriggerReceiver.ACTION_DEADMAN_HEARTBEAT, 204)
        if (intervalHours <= 0) {
            am.cancel(pi)
            return
        }
        // Non-wakeup ELAPSED_REALTIME rides existing AP wakes (0 extra radio wakeups)
        val triggerAt = SystemClock.elapsedRealtime() + (intervalHours * 3_600_000L)
        try {
            am.setWindow(AlarmManager.ELAPSED_REALTIME, triggerAt, 30 * 60_000L, pi)
        } catch (_: Throwable) {
        }
    }

    fun scheduleExactOrWindowSafe(
        context: Context,
        am: AlarmManager,
        type: Int,
        triggerAtMonoMs: Long,
        pi: PendingIntent
    ) {
        if (OemSurvivalHelper.canScheduleExactAlarms(context)) {
            try {
                am.setExactAndAllowWhileIdle(type, triggerAtMonoMs, pi)
                return
            } catch (_: SecurityException) {
            }
        }
        try {
            am.setAndAllowWhileIdle(type, triggerAtMonoMs, pi)
        } catch (_: Throwable) {
        }
    }

    fun cancelAllAlarmsAndJobs(context: Context) {
        val js = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
        js?.cancelAll()
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val actions = listOf(
            AlarmTriggerReceiver.ACTION_REVIVE_ANCHOR to 201,
            AlarmTriggerReceiver.ACTION_PENDING_WATCHDOG to 202,
            AlarmTriggerReceiver.ACTION_POLL_MODE2 to 203,
            AlarmTriggerReceiver.ACTION_DEADMAN_HEARTBEAT to 204,
            AlarmTriggerReceiver.ACTION_POLL_MODE1 to 205
        )
        for ((act, req) in actions) {
            try {
                am.cancel(alarmPendingIntent(context, act, req))
            } catch (_: Throwable) {
            }
        }
    }

    fun alarmPendingIntent(context: Context, action: String, reqCode: Int): PendingIntent {
        val intent = Intent(context, AlarmTriggerReceiver::class.java).setAction(action)
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        return PendingIntent.getBroadcast(context, reqCode, intent, flags)
    }

    fun applyPowerMode(context: Context, mode: PowerMode) {
        DeStateStore.setPowerMode(context, mode)
        if (mode == PowerMode.ANCHOR && !DeStateStore.isFullShutdown(context)) {
            startAnchorServiceSafe(context)
        } else {
            stopAnchorService(context)
        }
    }
}
