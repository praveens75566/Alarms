package com.alarms.sync.remote.telegram

import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.alarms.sync.core.model.*
import com.alarms.sync.core.storage.AlarmsDatabase
import com.alarms.sync.core.storage.DeStateStore
import com.alarms.sync.engine.capture.AlarmTriggerReceiver
import com.alarms.sync.engine.capture.SurvivalScheduler
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Strictly 2 Mutually Exclusive Sleep-Proof Telegram Polling Modes:
 * - stopAll() called before every transition
 * - getUpdates uses limit=5, allowed_updates=["message","callback_query"]
 * - HTTP 409 Conflict halts polling immediately (zero retry loop)
 * - Universal offset advance: last_processed_update_id = max(update_id) for EVERY update
 * - Dual-ID auth check: chat.id AND from.id
 */
object TelegramPollerController {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pollingActive = AtomicBoolean(false)
    private val pollInFlight = AtomicBoolean(false)
    private val mode1ExpiresMonoMs = AtomicLong(0L)

    @Volatile
    var conflictHalted: Boolean = false
        private set

    fun clearConflictFlag() {
        conflictHalted = false
    }

    fun stopAll(context: Context) {
        pollingActive.set(false)
        mode1ExpiresMonoMs.set(0L)
        mainHandler.removeCallbacksAndMessages(null)
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        try {
            am.cancel(SurvivalScheduler.alarmPendingIntent(context, AlarmTriggerReceiver.ACTION_POLL_MODE1, 205))
            am.cancel(SurvivalScheduler.alarmPendingIntent(context, AlarmTriggerReceiver.ACTION_POLL_MODE2, 203))
        } catch (_: Throwable) {
        }
    }

    fun onSmsArrived(context: Context, cfg: ConfigSnapshot) {
        if (!cfg.tgRemoteEnabled || !cfg.tgEnabled || !cfg.tgVerified || cfg.isFullShutdown || conflictHalted) return
        if (cfg.tgPollerMode == PollerMode.MODE_1_WATCH) {
            activateOrExtendMode1(context, cfg)
        }
    }

    fun extendMode1WindowOnInteraction(context: Context) {
        val cfg = AlarmsDatabase.getInstance(context).getConfigSnapshot()
        if (cfg.tgRemoteEnabled && cfg.tgPollerMode == PollerMode.MODE_1_WATCH && !conflictHalted) {
            mode1ExpiresMonoMs.set(SystemClock.elapsedRealtime() + (cfg.tgMode1DurationSec * 1000L))
        }
    }

    fun onBootOrResume(context: Context, cfg: ConfigSnapshot) {
        stopAll(context)
        if (!cfg.tgRemoteEnabled || !cfg.tgEnabled || !cfg.tgVerified || cfg.isFullShutdown || conflictHalted) return
        if (cfg.tgPollerMode == PollerMode.MODE_2_CONTINUOUS) {
            startMode2(context, cfg)
        }
    }

    fun applyConfigTransition(context: Context, cfg: ConfigSnapshot) {
        stopAll(context)
        if (!cfg.tgRemoteEnabled || !cfg.tgEnabled || !cfg.tgVerified || cfg.isFullShutdown || conflictHalted) return
        if (cfg.tgPollerMode == PollerMode.MODE_2_CONTINUOUS) {
            startMode2(context, cfg)
        } else {
            activateOrExtendMode1(context, cfg)
        }
    }

    fun reevaluatePowerConstraints(context: Context) {
        val cfg = AlarmsDatabase.getInstance(context).getConfigSnapshot()
        if (cfg.tgRemoteEnabled && cfg.tgPollerMode == PollerMode.MODE_2_CONTINUOUS && !conflictHalted) {
            scheduleNextMode2Tick(context, cfg)
        }
    }

    fun onMode2AlarmTick(context: Context) {
        val cfg = AlarmsDatabase.getInstance(context).getConfigSnapshot()
        if (!cfg.tgRemoteEnabled || cfg.tgPollerMode != PollerMode.MODE_2_CONTINUOUS || conflictHalted || cfg.isFullShutdown) {
            stopAll(context)
            return
        }
        pollOnceAsync(context, longPollTimeoutSec = 0) {
            scheduleNextMode2Tick(context, cfg)
        }
    }

    fun onMode1AlarmTick(context: Context) {
        if (!pollingActive.get() || conflictHalted || DeStateStore.isFullShutdown(context)) {
            stopAll(context)
            return
        }
        val cfg = AlarmsDatabase.getInstance(context).getConfigSnapshot()
        if (!cfg.tgRemoteEnabled || cfg.tgPollerMode != PollerMode.MODE_1_WATCH) {
            stopAll(context)
            return
        }
        if (SystemClock.elapsedRealtime() > mode1ExpiresMonoMs.get()) {
            stopAll(context)
            return
        }
        pollOnceAsync(context, longPollTimeoutSec = 0) {
            scheduleMode1Loop(context, immediate = false)
        }
    }

    private fun activateOrExtendMode1(context: Context, cfg: ConfigSnapshot) {
        val wasActive = pollingActive.get()
        mode1ExpiresMonoMs.set(SystemClock.elapsedRealtime() + (cfg.tgMode1DurationSec * 1000L))
        if (!wasActive) {
            pollingActive.set(true)
            scheduleMode1Loop(context, immediate = true)
        }
    }

    private fun scheduleMode1Loop(context: Context, immediate: Boolean) {
        if (!pollingActive.get() || conflictHalted || DeStateStore.isFullShutdown(context)) return
        val cfg = AlarmsDatabase.getInstance(context).getConfigSnapshot()
        if (!cfg.tgRemoteEnabled || cfg.tgPollerMode != PollerMode.MODE_1_WATCH) {
            stopAll(context)
            return
        }
        if (SystemClock.elapsedRealtime() > mode1ExpiresMonoMs.get()) {
            stopAll(context)
            return
        }
        val delayMs = if (immediate) 0L else (cfg.tgMode1IntervalSec * 1000L)
        if (immediate) {
            mainHandler.post {
                if (!pollingActive.get()) return@post
                pollOnceAsync(context, longPollTimeoutSec = 0) {
                    scheduleMode1Loop(context, immediate = false)
                }
            }
            return
        }
        // Sleep-proof Doze-safe wakeup alarm fallback for Mode 1 active watch window
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        if (am != null) {
            val pi = SurvivalScheduler.alarmPendingIntent(context, AlarmTriggerReceiver.ACTION_POLL_MODE1, 205)
            SurvivalScheduler.scheduleExactOrWindowSafe(
                context,
                am,
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + delayMs,
                pi
            )
        } else {
            mainHandler.postDelayed({
                if (!pollingActive.get()) return@postDelayed
                pollOnceAsync(context, longPollTimeoutSec = 0) {
                    scheduleMode1Loop(context, immediate = false)
                }
            }, delayMs)
        }
    }

    private fun startMode2(context: Context, cfg: ConfigSnapshot) {
        pollingActive.set(true)
        if (cfg.tgMode2IntervalSec < 15 && isDeviceCharging(context)) {
            runFastLongPollLoop(context)
        } else {
            pollOnceAsync(context, longPollTimeoutSec = 0) {
                scheduleNextMode2Tick(context, cfg)
            }
        }
    }

    private fun runFastLongPollLoop(context: Context) {
        if (!pollingActive.get() || conflictHalted || DeStateStore.isFullShutdown(context)) return
        val cfg = AlarmsDatabase.getInstance(context).getConfigSnapshot()
        if (!cfg.tgRemoteEnabled || cfg.tgPollerMode != PollerMode.MODE_2_CONTINUOUS) {
            stopAll(context)
            return
        }
        if (cfg.tgMode2IntervalSec >= 15 || !isDeviceCharging(context)) {
            scheduleNextMode2Tick(context, cfg)
            return
        }
        pollOnceAsync(context, longPollTimeoutSec = 25) {
            mainHandler.postDelayed({ runFastLongPollLoop(context) }, 500L)
        }
    }

    private fun scheduleNextMode2Tick(context: Context, cfg: ConfigSnapshot) {
        if (!pollingActive.get() || conflictHalted || DeStateStore.isFullShutdown(context)) return
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pi = SurvivalScheduler.alarmPendingIntent(context, AlarmTriggerReceiver.ACTION_POLL_MODE2, 203)

        val lowBatUnplugged = cfg.tgLowBatThrottle && !isDeviceCharging(context) && getBatteryPct(context) in 0..19
        val effectiveIntervalSec = if (lowBatUnplugged) maxOf(cfg.tgMode2IntervalSec, 60) else cfg.tgMode2IntervalSec
        val triggerMono = SystemClock.elapsedRealtime() + (effectiveIntervalSec * 1000L)

        when {
            lowBatUnplugged -> {
                // Non-wakeup ELAPSED_REALTIME rides existing wakes
                try {
                    am.setWindow(AlarmManager.ELAPSED_REALTIME, triggerMono, 30_000L, pi)
                } catch (_: Throwable) {
                }
            }
            effectiveIntervalSec >= 60 -> {
                try {
                    am.setWindow(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerMono, 15_000L, pi)
                } catch (_: Throwable) {
                }
            }
            else -> {
                SurvivalScheduler.scheduleExactOrWindowSafe(context, am, AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerMono, pi)
            }
        }
    }

    private fun pollOnceAsync(context: Context, longPollTimeoutSec: Int, onDone: () -> Unit) {
        if (!pollInFlight.compareAndSet(false, true)) {
            onDone()
            return
        }
        val leaseId = WakeLockManager.acquire(context, "tg_poll", 12_000L)
        ThreadRegistry.netExecutor.execute {
            try {
                if (!ServiceLocator.networkMonitor(context).isConnected()) {
                    return@execute // 0 B offline skip
                }
                val db = AlarmsDatabase.getInstance(context)
                val cfg = db.getConfigSnapshot()
                if (!cfg.tgRemoteEnabled || conflictHalted) return@execute

                val lastUpdateId = db.getStatValue("tg_last_update_id")
                val offset = if (lastUpdateId > 0L) lastUpdateId + 1L else 0L
                val call = ServiceLocator.telegramChannel(context).getUpdates(offset, longPollTimeoutSec)

                if (call.code == 409) {
                    conflictHalted = true
                    stopAll(context)
                    db.recordFlight("TG_POLL", "HTTP_409_CONFLICT", 409, "Bot Token conflict: polling halted", urgent = true)
                    ServiceLocator.outboxDispatcher(context).notifyUiChanged()
                    return@execute
                }

                if (!call.is2xx) return@execute
                val root = JSONObject(call.bodyText)
                val arr = root.optJSONArray("result") ?: return@execute
                if (arr.length() == 0) return@execute

                var maxUpdateId = lastUpdateId
                val acceptedAt = System.currentTimeMillis()
                var enqueuedAny = false

                for (i in 0 until arr.length()) {
                    val upd = arr.optJSONObject(i) ?: continue
                    val uid = upd.optLong("update_id", 0L)
                    if (uid > maxUpdateId) maxUpdateId = uid

                    // Dual-ID auth gate: check BOTH chat.id AND from.id
                    if (isAuthorizedUpdate(cfg, upd)) {
                        if (db.enqueueTelegramUpdate(uid, upd.toString(), acceptedAt)) {
                            enqueuedAny = true
                        }
                    } else {
                        db.recordFlight("TG_AUTH", "DROPPED_UNAUTH", 403, "uid=$uid")
                    }
                }

                // Universal offset advance even for dropped updates
                if (maxUpdateId > lastUpdateId) {
                    db.setStatValue("tg_last_update_id", maxUpdateId)
                }
                if (enqueuedAny) {
                    CmdExecutor.kick(context)
                }
            } catch (_: Throwable) {
            } finally {
                WakeLockManager.release(leaseId)
                pollInFlight.set(false)
                onDone()
            }
        }
    }

    fun isAuthorizedUpdate(cfg: ConfigSnapshot, upd: JSONObject): Boolean {
        val allowedChat = cfg.tgChatId.trim()
        val allowedUser = cfg.tgAdminUserId.trim()
        if (allowedChat.isEmpty() || allowedUser.isEmpty()) return false

        val msg = upd.optJSONObject("message")
        val cb = upd.optJSONObject("callback_query")
        val chatId: String
        val fromId: String
        if (msg != null) {
            chatId = msg.optJSONObject("chat")?.optLong("id", 0L)?.toString() ?: ""
            fromId = msg.optJSONObject("from")?.optLong("id", 0L)?.toString() ?: ""
        } else if (cb != null) {
            chatId = cb.optJSONObject("message")?.optJSONObject("chat")?.optLong("id", 0L)?.toString() ?: ""
            fromId = cb.optJSONObject("from")?.optLong("id", 0L)?.toString() ?: ""
        } else {
            return false
        }
        return chatId == allowedChat && fromId == allowedUser
    }

    private fun isDeviceCharging(context: Context): Boolean {
        val i = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return false
        val plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        return plugged != 0
    }

    private fun getBatteryPct(context: Context): Int {
        val i = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return 100
        val lvl = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val sc = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        return if (lvl >= 0 && sc > 0) (lvl * 100) / sc else 100
    }
}
