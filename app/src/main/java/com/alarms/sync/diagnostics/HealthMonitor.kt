package com.alarms.sync.diagnostics

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import com.alarms.sync.core.model.HealthIssue
import com.alarms.sync.core.model.PowerMode
import com.alarms.sync.core.model.ServiceLocator
import com.alarms.sync.core.model.SystemHealthReport
import com.alarms.sync.core.security.KeystoreHelper
import com.alarms.sync.core.storage.AlarmsDatabase
import com.alarms.sync.engine.capture.AlarmsSyncService
import com.alarms.sync.engine.capture.OemSurvivalHelper
import com.alarms.sync.remote.telegram.TelegramPollerController

object HealthMonitor {

    fun inspect(context: Context): SystemHealthReport {
        val db = AlarmsDatabase.getInstance(context)
        val cfg = db.getConfigSnapshot()
        val issues = ArrayList<HealthIssue>()

        val hasSmsRx = context.checkSelfPermission(Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED
        val hasSmsRead = context.checkSelfPermission(Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED
        val hasSmsSend = context.checkSelfPermission(Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED
        if (!hasSmsRx || !hasSmsRead || !hasSmsSend) {
            issues.add(
                HealthIssue(
                    key = "perm_sms",
                    title = "SMS Permissions Missing",
                    detail = "Grant Receive, Read, and Send SMS to capture and forward messages.",
                    actionLabel = "Fix"
                )
            )
        }

        if (!OemSurvivalHelper.isBatteryOptimizationIgnored(context)) {
            issues.add(
                HealthIssue(
                    key = "battery_opt",
                    title = "Battery Optimization Active",
                    detail = "Exclude Alarms from Doze restrictions for reliable background delivery.",
                    actionLabel = "Fix"
                )
            )
        }

        if (!OemSurvivalHelper.canScheduleExactAlarms(context)) {
            issues.add(
                HealthIssue(
                    key = "exact_alarm",
                    title = "Exact Alarm Permission Needed",
                    detail = "Android 12 requires Alarms & Reminders permission for reliable watchdog timers.",
                    actionLabel = "Fix"
                )
            )
        }

        if (cfg.powerMode == PowerMode.ANCHOR && !OemSurvivalHelper.areAnchorNotificationsHealthy(context)) {
            issues.add(
                HealthIssue(
                    key = "anchor_notif",
                    title = "Anchor Notification Blocked",
                    detail = "Enable Alarms Anchor notification channel so Android keeps the service alive.",
                    actionLabel = "Fix"
                )
            )
        }

        if (TelegramPollerController.conflictHalted) {
            issues.add(
                HealthIssue(
                    key = "tg_409",
                    title = "Telegram Bot Token Conflict (409)",
                    detail = "Bot Token conflict: use one unique Bot Token per device. Polling halted.",
                    actionLabel = "Fix"
                )
            )
        }

        if (KeystoreHelper.safeCaptureOnlyMode) {
            issues.add(
                HealthIssue(
                    key = "keystore_safe",
                    title = "Safe Capture-Only Mode",
                    detail = "Keystore TEE was unavailable at boot. Re-enter credentials or restart Alarms.",
                    actionLabel = "Fix"
                )
            )
        }

        if (ServiceLocator.networkMonitor(context).clockSkewDetected) {
            issues.add(
                HealthIssue(
                    key = "clock_skew",
                    title = "Device Clock Skew Detected",
                    detail = "RTC differs from HTTPS Date by > 5 min. Job TTL expiration is safely frozen.",
                    actionLabel = "Fix"
                )
            )
        }

        if (!cfg.hasAnyActiveChannel()) {
            issues.add(
                HealthIssue(
                    key = "no_channel",
                    title = "No Forwarding Channel Active",
                    detail = "Enable and test at least one channel (Webhook, Telegram, SMS, or SMTP).",
                    actionLabel = "Fix"
                )
            )
        }

        return SystemHealthReport(
            nominal = issues.isEmpty(),
            anchorActive = AlarmsSyncService.isRunning || cfg.powerMode == PowerMode.ZERO_IDLE,
            issues = issues
        )
    }
}
