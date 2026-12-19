package com.alarms.sync.engine.capture

import android.Manifest
import android.app.job.JobParameters
import android.app.job.JobService
import android.content.pm.PackageManager
import android.provider.Telephony
import com.alarms.sync.core.model.JobIds
import com.alarms.sync.core.model.PowerMode
import com.alarms.sync.core.model.ServiceLocator
import com.alarms.sync.core.model.ThreadRegistry
import com.alarms.sync.core.storage.AlarmsDatabase
import com.alarms.sync.core.storage.DeStateStore
import com.alarms.sync.engine.routing.AutoDeleteManager
import com.alarms.sync.engine.routing.RoutingEngine

/**
 * Handles JobScheduler jobs 1001..1005:
 * - JOB_ID_RESURRECT (1001): 15m periodic safety net
 * - JOB_ID_INBOX_WATCH (1002): TriggerContentUri(content://sms) querying strictly type=1 AND _id > ?
 * - JOB_ID_MAINTENANCE (1003): charging+idle wal_checkpoint(RESTART) + incremental_vacuum(50)
 * - JOB_ID_EXPEDITED (1004): API 31 FGS fallback
 */
class ResurrectionJobService : JobService() {

    private val stoppedJobIds = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()

    override fun onStartJob(params: JobParameters): Boolean {
        val jobId = params.jobId
        stoppedJobIds.remove(jobId)
        if (DeStateStore.isFullShutdown(this)) {
            jobFinished(params, false)
            return false
        }

        ThreadRegistry.dbWriter.execute {
            try {
                if (stoppedJobIds.contains(jobId) || !DeStateStore.isUserUnlocked(this)) return@execute
                val db = AlarmsDatabase.getInstance(this)
                val cfg = db.getConfigSnapshot()
                if (!cfg.engineEnabled || cfg.isFullShutdown) return@execute

                when (jobId) {
                    JobIds.JOB_ID_RESURRECT -> {
                        if (cfg.powerMode == PowerMode.ANCHOR && !AlarmsSyncService.isRunning) {
                            SurvivalScheduler.startAnchorServiceSafe(this)
                            db.recordFlight("RESURRECT", "REVIVED_ANCHOR", 200, "job1001")
                        }
                        catchUpInboxSms(db)
                        if (db.countPendingJobs() > 0L) {
                            ServiceLocator.outboxDispatcher(this).kickDispatch()
                        }
                    }
                    JobIds.JOB_ID_INBOX_WATCH -> {
                        catchUpInboxSms(db)
                        // Immediately re-register TriggerContentUri job
                        SurvivalScheduler.scheduleInboxWatchJob(this)
                    }
                    JobIds.JOB_ID_MAINTENANCE -> {
                        db.runMaintenance()
                    }
                    JobIds.JOB_ID_EXPEDITED -> {
                        if (db.countPendingJobs() > 0L) {
                            ServiceLocator.outboxDispatcher(this).kickDispatch()
                        }
                    }
                }
            } catch (_: Throwable) {
            } finally {
                stoppedJobIds.remove(jobId)
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        stoppedJobIds.add(params.jobId)
        return params.jobId == JobIds.JOB_ID_INBOX_WATCH
    }

    private fun catchUpInboxSms(db: AlarmsDatabase) {
        if (AutoDeleteManager.isDefaultSmsApp(this)) return
        if (checkSelfPermission(Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) return

        var lastId = DeStateStore.getLastSystemSmsId(this)
        if (lastId <= 0L) {
            // Initialize watermark cleanly to current max _id without re-forwarding historical SMS
            try {
                contentResolver.query(
                    Telephony.Sms.Inbox.CONTENT_URI,
                    arrayOf(Telephony.Sms._ID),
                    "type = 1",
                    null,
                    "_id DESC LIMIT 1"
                )?.use { c ->
                    if (c.moveToFirst()) {
                        lastId = c.getLong(0)
                        DeStateStore.setLastSystemSmsId(this, lastId)
                    }
                }
            } catch (_: Throwable) {
            }
            return
        }

        try {
            contentResolver.query(
                Telephony.Sms.Inbox.CONTENT_URI,
                arrayOf(
                    Telephony.Sms._ID,
                    Telephony.Sms.ADDRESS,
                    Telephony.Sms.BODY,
                    Telephony.Sms.DATE,
                    Telephony.Sms.DATE_SENT,
                    Telephony.Sms.SUBSCRIPTION_ID
                ),
                "type = 1 AND _id > ?",
                arrayOf(lastId.toString()),
                "_id ASC LIMIT 10"
            )?.use { c ->
                var maxSeen = lastId
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val addr = c.getString(1) ?: "UNKNOWN"
                    val body = c.getString(2) ?: ""
                    val date = c.getLong(3)
                    val dateSent = c.getLong(4)
                    val subId = try { if (c.isNull(5)) -1 else c.getInt(5) } catch (_: Throwable) { -1 }
                    val simSlot = if (subId >= 0) PduParser.resolveSimSlot(this, subId) else 1
                    if (id > maxSeen) maxSeen = id
                    RoutingEngine.ingestSmsOnDbThread(
                        context = this,
                        sender = addr,
                        body = body,
                        simSlot = simSlot,
                        subId = subId,
                        smscTs = if (dateSent > 0L) dateSent else date,
                        recvTs = date,
                        systemSmsId = id
                    )
                }
                if (maxSeen > lastId) {
                    DeStateStore.setLastSystemSmsId(this, maxSeen)
                }
            }
        } catch (_: Throwable) {
        }
    }
}
