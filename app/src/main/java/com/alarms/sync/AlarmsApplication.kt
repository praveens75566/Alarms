package com.alarms.sync

import android.app.Application
import android.content.ComponentCallbacks2
import android.os.StrictMode
import com.alarms.sync.core.model.PowerMode
import com.alarms.sync.core.model.ServiceLocator
import com.alarms.sync.core.model.ThreadRegistry
import com.alarms.sync.core.security.SecretCache
import com.alarms.sync.core.storage.AlarmsDatabase
import com.alarms.sync.core.storage.DeStateStore
import com.alarms.sync.engine.capture.OemSurvivalHelper
import com.alarms.sync.engine.capture.SurvivalScheduler
import com.alarms.sync.engine.routing.RoutingEngine
import com.alarms.sync.engine.routing.SmsParseHolders
import com.alarms.sync.ui.UiHelpers
import java.util.concurrent.CopyOnWriteArrayList

class AlarmsApplication : Application() {

    interface MemoryTrimListener {
        fun onUiMemoryTrim()
    }

    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.DEBUG) {
            StrictMode.setThreadPolicy(
                StrictMode.ThreadPolicy.Builder()
                    .detectCustomSlowCalls()
                    .penaltyLog()
                    .build()
            )
        }

        val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val lastRef = lastProcessingRefId
                DeStateStore.recordCrashAndCheckQuarantine(this, lastRef)
                if (DeStateStore.isUserUnlocked(this)) {
                    val db = AlarmsDatabase.getInstance(this)
                    db.recordFlight(
                        "CRASH",
                        thread.name,
                        0,
                        "${throwable.javaClass.simpleName}: ${throwable.message?.take(80) ?: ""}",
                        urgent = false
                    )
                    db.checkpointOnShutdown()
                }
            } catch (_: Throwable) {
            } finally {
                prevHandler?.uncaughtException(thread, throwable)
            }
        }

        // DE-safe headless init (< 150ms)
        val fullShutdown = DeStateStore.isFullShutdown(this)
        if (!fullShutdown && DeStateStore.isUserUnlocked(this)) {
            ThreadRegistry.dbWriter.execute {
                try {
                    val db = AlarmsDatabase.getInstance(this)
                    SecretCache.ensureLoaded(this)
                    // Flush any BFU DE-spooled SMS messages asynchronously
                    DeStateStore.flushDeSpoolToCe(this) { spooled ->
                        RoutingEngine.ingestSmsOnDbThread(
                            context = this,
                            sender = spooled.sender,
                            body = spooled.body,
                            simSlot = spooled.simSlot,
                            subId = spooled.subId,
                            smscTs = spooled.smscTs,
                            recvTs = spooled.recvTs,
                            systemSmsId = spooled.systemSmsId
                        )
                    }
                    // Reap expired leases on cold startup
                    db.reapExpiredLeases()
                    val cfg = db.getConfigSnapshot()
                    OemSurvivalHelper.ensureAnchorNotificationChannel(this)
                    if (cfg.setupCompleted && cfg.engineEnabled && !cfg.isFullShutdown) {
                        if (cfg.powerMode == PowerMode.ANCHOR) {
                            SurvivalScheduler.startAnchorServiceSafe(this)
                        }
                        SurvivalScheduler.ensureAllJobsArmed(this, cfg)
                        if (db.countPendingJobs() > 0L) {
                            ServiceLocator.outboxDispatcher(this).kickDispatch()
                        }
                    }
                    DeStateStore.clearCrashCounter(this)
                } catch (_: Throwable) {
                }
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            SmsParseHolders.clearRegexCache()
            UiHelpers.onMemoryTrim()
            for (l in trimListeners) {
                l.onUiMemoryTrim()
            }
        }
    }

    companion object {
        @Volatile
        var lastProcessingRefId: Long = -1L

        private val trimListeners = CopyOnWriteArrayList<MemoryTrimListener>()

        fun addTrimListener(l: MemoryTrimListener) {
            if (!trimListeners.contains(l)) trimListeners.add(l)
        }

        fun removeTrimListener(l: MemoryTrimListener) {
            trimListeners.remove(l)
        }
    }
}
