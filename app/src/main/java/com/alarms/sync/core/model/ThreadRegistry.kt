package com.alarms.sync.core.model

import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Enforces the fixed 4-thread concurrency budget:
 * 1. alarms-db-writer (single serialized SQLite writer)
 * 2. alarms-net-1 / alarms-net-2 (bound directly to OkHttp Dispatcher)
 * 3. alarms-cmd (single serial Telegram CmdExecutor)
 * 4. alarms-gps (ephemeral HandlerThread created only per /get location and quitSafely() in finally)
 */
object ThreadRegistry {
    val dbWriter: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "alarms-db-writer").apply { isDaemon = false }
    }

    private val netCounter = AtomicInteger(1)
    val netExecutor: ExecutorService = Executors.newFixedThreadPool(2) { r ->
        val idx = netCounter.getAndIncrement()
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT)
            r.run()
        }, "alarms-net-$idx").apply { isDaemon = false }
    }

    val cmdExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "alarms-cmd").apply { isDaemon = false }
    }

    inline fun <T> withEphemeralGpsThread(block: (Handler) -> T): T {
        val ht = HandlerThread("alarms-gps", Process.THREAD_PRIORITY_BACKGROUND)
        ht.start()
        return try {
            block(Handler(ht.looper))
        } finally {
            ht.quitSafely()
        }
    }
}
