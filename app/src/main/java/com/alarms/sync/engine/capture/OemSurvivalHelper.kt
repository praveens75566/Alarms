package com.alarms.sync.engine.capture

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import com.alarms.sync.R
import com.alarms.sync.core.model.NotifIds
import java.util.Locale

/**
 * OEM survival helper:
 * - Creates silent IMPORTANCE_MIN anchor channel
 * - Checks Battery Optimization, Exact Alarm (API 31+), Notification channel state
 * - Provides 1-tap deep-links for Xiaomi MIUI, Vivo/iQOO, Oppo/Realme, OnePlus, Huawei/Honor, Samsung
 */
object OemSurvivalHelper {

    fun ensureAnchorNotificationChannel(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(NotifIds.ANCHOR_CHANNEL_ID) != null) return
        val ch = NotificationChannel(
            NotifIds.ANCHOR_CHANNEL_ID,
            context.getString(R.string.anchor_channel_name),
            NotificationManager.IMPORTANCE_MIN
        ).apply {
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
            lockscreenVisibility = Notification.VISIBILITY_SECRET
        }
        nm.createNotificationChannel(ch)
    }

    fun isBatteryOptimizationIgnored(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun canScheduleExactAlarms(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
        return am.canScheduleExactAlarms()
    }

    fun areAnchorNotificationsHealthy(context: Context): Boolean {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false
        if (!nm.areNotificationsEnabled()) return false
        ensureAnchorNotificationChannel(context)
        val ch = nm.getNotificationChannel(NotifIds.ANCHOR_CHANNEL_ID) ?: return false
        return ch.importance != NotificationManager.IMPORTANCE_NONE
    }

    fun buildBatteryOptimizationIntent(context: Context): Intent {
        return Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:${context.packageName}")
        )
    }

    fun buildExactAlarmSettingsIntent(context: Context): Intent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Intent(
                Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                Uri.parse("package:${context.packageName}")
            )
        } else {
            buildAppDetailsIntent(context)
        }
    }

    fun buildNotificationSettingsIntent(context: Context): Intent {
        return Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        }
    }

    fun buildAppDetailsIntent(context: Context): Intent {
        return Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:${context.packageName}")
        )
    }

    fun openOemAutostartSettings(context: Context) {
        val mfg = Build.MANUFACTURER.lowercase(Locale.ROOT)
        val candidates = when {
            mfg.contains("xiaomi") || mfg.contains("redmi") || mfg.contains("poco") -> listOf(
                ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")
            )
            mfg.contains("vivo") || mfg.contains("iqoo") -> listOf(
                ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
                ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity")
            )
            mfg.contains("oppo") || mfg.contains("realme") -> listOf(
                ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
                ComponentName("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity")
            )
            mfg.contains("oneplus") -> listOf(
                ComponentName("com.oneplus.security", "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity")
            )
            mfg.contains("huawei") || mfg.contains("honor") -> listOf(
                ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
                ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity")
            )
            mfg.contains("samsung") -> listOf(
                ComponentName("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity"),
                ComponentName("com.samsung.android.sm_cn", "com.samsung.android.sm.battery.ui.BatteryActivity")
            )
            else -> emptyList()
        }

        for (comp in candidates) {
            try {
                val i = Intent().setComponent(comp).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (i.resolveActivity(context.packageManager) != null) {
                    context.startActivity(i)
                    return
                }
            } catch (_: Throwable) {
            }
        }
        try {
            context.startActivity(buildAppDetailsIntent(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Throwable) {
        }
    }

    fun getOemRecentsLockHint(): String {
        val mfg = Build.MANUFACTURER.lowercase(Locale.ROOT)
        return when {
            mfg.contains("xiaomi") || mfg.contains("redmi") || mfg.contains("poco") ->
                "MIUI: Open Recents -> Long-press Alarms -> Tap Lock icon + enable Autostart."
            mfg.contains("vivo") || mfg.contains("iqoo") ->
                "FunTouchOS: Open Recents -> Pull down Alarms -> Lock + enable High Background Power."
            mfg.contains("oppo") || mfg.contains("realme") || mfg.contains("oneplus") ->
                "ColorOS/OxygenOS: Open Recents -> Tap '...' on Alarms -> Lock + Allow Background Activity."
            mfg.contains("samsung") ->
                "OneUI: Settings -> Apps -> Alarms -> Battery -> Unrestricted + Lock in Recents."
            mfg.contains("huawei") || mfg.contains("honor") ->
                "EMUI/MagicOS: App Launch -> Manage Manually (Auto-launch, Secondary, Background)."
            else ->
                "Set Battery usage to Unrestricted and Lock Alarms in Recents if available."
        }
    }
}
