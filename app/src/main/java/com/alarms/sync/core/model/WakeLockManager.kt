package com.alarms.sync.core.model

import android.content.Context
import android.os.PowerManager
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Synchronous non-ref-counted PARTIAL_WAKE_LOCK handoff registry using integer lease IDs
 * so WakeLocks acquired inside BroadcastReceivers can be released unconditionally in finally blocks.
 */
object WakeLockManager {
    private val nextLeaseId = AtomicInteger(1)
    private val activeLeases = ConcurrentHashMap<Int, PowerManager.WakeLock>()

    fun acquire(context: Context, tag: String, timeoutMs: Long = 10_000L): Int {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return -1
        val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "alarms:$tag").apply {
            setReferenceCounted(false)
        }
        val leaseId = nextLeaseId.getAndIncrement()
        activeLeases[leaseId] = wl
        try {
            wl.acquire(timeoutMs.coerceIn(1_000L, 120_000L))
        } catch (_: Throwable) {
            activeLeases.remove(leaseId)
            return -1
        }
        return leaseId
    }

    fun release(leaseId: Int) {
        if (leaseId <= 0) return
        val wl = activeLeases.remove(leaseId) ?: return
        try {
            if (wl.isHeld) wl.release()
        } catch (_: Throwable) {
        }
    }

    fun releaseAll() {
        val keys = activeLeases.keys.toList()
        for (k in keys) {
            release(k)
        }
    }
}
