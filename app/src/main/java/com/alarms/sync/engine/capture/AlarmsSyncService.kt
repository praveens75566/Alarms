package com.alarms.sync.engine.capture

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.os.Build
import android.os.IBinder
import com.alarms.sync.R
import com.alarms.sync.core.model.*
import com.alarms.sync.core.storage.AlarmsDatabase
import com.alarms.sync.core.storage.DeStateStore
import com.alarms.sync.ui.MainActivity

/**
 * Persistent Silent Anchor Service ("Alarms" only, zero WakeLocks/timers/sockets while idle).
 * - Platform Notification.Builder (no NotificationCompat, no setSilent())
 * - API 28 2-arg vs API 29-31 3-arg startForeground()
 * - Passive live NetworkCallback + dynamic hardware receivers
 * - onTaskRemoved() 1s AlarmManager revival
 */
class AlarmsSyncService : Service() {

    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var hwReceiver: BroadcastReceiver? = null

    @Volatile
    private var isGpsElevationActive = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        OemSurvivalHelper.ensureAnchorNotificationChannel(this)
        promoteForeground(withLocation = false)
        registerNetworkWatcher()
        registerHardwareReceivers()
        isRunning = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (DeStateStore.isFullShutdown(this)) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        val action = intent?.action
        when (action) {
            ACTION_ELEVATE_GPS -> {
                promoteForeground(withLocation = true)
                return START_STICKY
            }
            ACTION_RESTORE_DATA_SYNC -> {
                promoteForeground(withLocation = false)
                return START_STICKY
            }
            ACTION_REANCHOR_NOTIF -> {
                promoteForeground(withLocation = isGpsElevationActive)
                return START_STICKY
            }
        }
        promoteForeground(withLocation = false)
        val snap = AlarmsDatabase.peekConfigSafe(this)
        if (snap.powerMode == PowerMode.ZERO_IDLE) {
            // In Zero-Idle mode, drain and stop when idle
            ThreadRegistry.dbWriter.execute {
                val db = AlarmsDatabase.getInstance(this)
                if (db.countPendingJobs() > 0L) {
                    ServiceLocator.outboxDispatcher(this).kickDispatch()
                }
            }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (DeStateStore.isFullShutdown(this)) return
        val cfg = AlarmsDatabase.peekConfigSafe(this)
        val pending = try {
            if (DeStateStore.isUserUnlocked(this)) AlarmsDatabase.getInstance(this).countPendingJobs() > 0L else false
        } catch (_: Throwable) { false }

        val shouldRevive = cfg.engineEnabled && (
            cfg.powerMode == PowerMode.ANCHOR ||
                pending ||
                cfg.tgRemoteEnabled
            )
        if (shouldRevive) {
            SurvivalScheduler.scheduleOneSecondRevival(this)
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android 15+ (API 35) enforces a 6-hour/24h cap on dataSync foreground services.
        // Hand off seamlessly to JobScheduler & SMS receivers instead of crashing.
        SurvivalScheduler.scheduleResurrectJob(this)
        SurvivalScheduler.scheduleInboxWatchJob(this)
        stopSelf(startId)
    }

    override fun onDestroy() {
        isRunning = false
        unregisterNetworkWatcher()
        unregisterHardwareReceivers()
        super.onDestroy()
    }

    private fun promoteForeground(withLocation: Boolean) {
        val notif = buildAnchorNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val hasLocPerm = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            val fgsType = if (withLocation && hasLocPerm) {
                isGpsElevationActive = true
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            } else {
                isGpsElevationActive = false
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
            try {
                startForeground(NotifIds.NOTIF_ID_ANCHOR, notif, fgsType)
            } catch (_: SecurityException) {
                isGpsElevationActive = false
                startForeground(
                    NotifIds.NOTIF_ID_ANCHOR,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            }
        } else {
            isGpsElevationActive = false
            startForeground(NotifIds.NOTIF_ID_ANCHOR, notif)
        }
    }

    private fun buildAnchorNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val contentPi = PendingIntent.getActivity(this, 101, openIntent, piFlags)
        val deletePi = PendingIntent.getBroadcast(
            this,
            102,
            Intent(this, NotificationReanchorReceiver::class.java),
            piFlags
        )

        val builder = Notification.Builder(this, NotifIds.ANCHOR_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_clock_anchor)
            .setContentTitle(getString(R.string.anchor_title))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setContentIntent(contentPi)
            .setDeleteIntent(deletePi)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }

    private fun registerNetworkWatcher() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (DeStateStore.isFullShutdown(this@AlarmsSyncService)) return
                ThreadRegistry.dbWriter.execute {
                    if (DeStateStore.isUserUnlocked(this@AlarmsSyncService)) {
                        val db = AlarmsDatabase.getInstance(this@AlarmsSyncService)
                        if (db.countPendingJobs() > 0L) {
                            ServiceLocator.outboxDispatcher(this@AlarmsSyncService).kickDispatch()
                        }
                    }
                }
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                val nm = ServiceLocator.networkMonitor(this@AlarmsSyncService)
                if (nm.didLinkChangeSignificantly(linkProperties)) {
                    ServiceLocator.netEngine(this@AlarmsSyncService).evictAllPools()
                }
            }

            override fun onLost(network: Network) {
                ServiceLocator.networkMonitor(this@AlarmsSyncService).resetLinkSignature()
            }
        }
        try {
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        } catch (_: Throwable) {
        }
    }

    private fun unregisterNetworkWatcher() {
        val cb = networkCallback ?: return
        networkCallback = null
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.unregisterNetworkCallback(cb)
        } catch (_: Throwable) {
        }
    }

    private fun registerHardwareReceivers() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_LOW)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction("android.intent.action.SIM_STATE_CHANGED")
            addAction(Intent.ACTION_TIME_CHANGED)
        }
        val rec = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_TIME_CHANGED -> {
                        ServiceLocator.networkMonitor(ctx).clearClockSkewFlag()
                    }
                    Intent.ACTION_BATTERY_LOW, Intent.ACTION_POWER_DISCONNECTED -> {
                        com.alarms.sync.remote.telegram.TelegramPollerController.reevaluatePowerConstraints(ctx)
                    }
                    "android.intent.action.SIM_STATE_CHANGED" -> {
                        ServiceLocator.outboxDispatcher(ctx).notifyUiChanged()
                    }
                }
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(rec, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(rec, filter)
            }
            hwReceiver = rec
        } catch (_: Throwable) {
        }
    }

    private fun unregisterHardwareReceivers() {
        val rec = hwReceiver ?: return
        hwReceiver = null
        try {
            unregisterReceiver(rec)
        } catch (_: Throwable) {
        }
    }

    companion object {
        const val ACTION_ELEVATE_GPS = "com.alarms.sync.ACTION_ELEVATE_GPS"
        const val ACTION_RESTORE_DATA_SYNC = "com.alarms.sync.ACTION_RESTORE_DATA_SYNC"
        const val ACTION_REANCHOR_NOTIF = "com.alarms.sync.ACTION_REANCHOR_NOTIF"

        @Volatile
        var isRunning: Boolean = false
            private set
    }
}
