package com.alarms.sync.remote.telegram

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import com.alarms.sync.channels.SmsUsageMonitor
import com.alarms.sync.core.model.ServiceLocator
import com.alarms.sync.core.storage.AlarmsDatabase
import com.alarms.sync.engine.capture.AlarmsSyncService
import com.alarms.sync.engine.capture.OemSurvivalHelper

object DeviceInfoCollector {

    @SuppressLint("MissingPermission")
    fun collect(context: Context, freshLoc: Boolean = false): String {
        val db = AlarmsDatabase.getInstance(context)
        val cfg = db.getConfigSnapshot()
        val stats = db.getStatsSnapshot()
        val nm = ServiceLocator.networkMonitor(context)
        val netState = nm.inspect()

        val sb = StringBuilder(1024)
        sb.append("DEVICE TELEMETRY: ").append(cfg.deviceTag).append('\n')
        sb.append("---\n")

        // Hardware & OS
        val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MODEL.ifBlank { Build.HARDWARE }
        } else {
            "${Build.HARDWARE}/${Build.BOARD}"
        }
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val mi = ActivityManager.MemoryInfo().also { am?.getMemoryInfo(it) }
        val availRamMb = mi.availMem / (1024L * 1024L)
        val totalRamMb = mi.totalMem / (1024L * 1024L)
        val statFs = StatFs(context.filesDir.absolutePath)
        val freeDiskMb = statFs.availableBytes / (1024L * 1024L)
        val uptimeMin = SystemClock.elapsedRealtime() / 60_000L

        sb.append("Model   : ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
            .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
        sb.append("SoC     : ").append(soc).append('\n')
        sb.append("Memory  : ").append(availRamMb).append("/").append(totalRamMb).append(" MB free | Disk ")
            .append(freeDiskMb).append(" MB free\n")
        sb.append("Uptime  : ").append(uptimeMin).append("m | ClockSkew: ")
            .append(if (nm.clockSkewDetected) "${nm.clockSkewMs}ms" else "OK").append('\n')

        // Battery & Thermal
        val batIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
        val plugged = (batIntent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        val tempC = (batIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && pm != null) {
            "Thermal=${pm.currentThermalStatus}"
        } else "Thermal=N/A"
        sb.append("Battery : ").append(pct).append("% (").append(if (plugged) "Charging" else "Unplugged")
            .append(", ").append(tempC).append("C) | ").append(thermal)
            .append(" | Whitelist=").append(OemSurvivalHelper.isBatteryOptimizationIgnored(context)).append('\n')

        // SIM 1 / 2
        val simInfo = readSimSummary(context)
        sb.append("SIMs    : ").append(simInfo).append('\n')

        // Network & Radio
        val radio = nm.readRadioName()
        val signalDbm = readSignalDbm(context)
        sb.append("Network : ").append(netState.transport).append(" (").append(radio).append(" ")
            .append(signalDbm).append(") | Up=").append(netState.upstreamKbps).append("Kbps | 2G=")
            .append(netState.is2gSurvivalActive).append('\n')

        // Engine & Quota
        val q1 = SmsUsageMonitor.getStatus(context, 1)
        val q2 = SmsUsageMonitor.getStatus(context, 2)
        sb.append("Engine  : ").append(if (cfg.engineEnabled) "ON" else "OFF")
            .append(" | Anchor=").append(AlarmsSyncService.isRunning)
            .append(" | Queue=").append(stats.queuedCount)
            .append(" | Retry=").append(stats.retryCount).append('\n')
        sb.append("Traffic : L3/L4 Today=").append(stats.todayBytesL3L4 / 1024L)
            .append(" KB | Sent=").append(stats.totalSent)
            .append(" | Avg=").append(stats.avgLatencyMs).append("ms\n")
        sb.append("SMS Cap : SIM1(").append(q1.segmentsLast60s).append("/").append(q1.maxPer60s)
            .append(" 60s) SIM2(").append(q2.segmentsLast60s).append("/").append(q2.maxPer60s).append(" 60s)\n")

        // Location (cached or fresh)
        val locText = if (freshLoc) {
            LocationCollector.fetchLocation(context, deep = false, withAddress = false).summary
        } else {
            LocationCollector.readLastKnownSummary(context)
        }
        sb.append("GPS     : ").append(locText)
        return sb.toString()
    }

    @SuppressLint("MissingPermission")
    private fun readSimSummary(context: Context): String {
        if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            return "READ_PHONE_STATE denied"
        }
        return try {
            val sm = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
                ?: return "Unavailable"
            val list = sm.activeSubscriptionInfoList ?: return "No active SIMs"
            if (list.isEmpty()) return "No active SIMs"
            list.joinToString(" ; ") { info ->
                val slot = info.simSlotIndex + 1
                val carrier = info.carrierName?.toString()?.ifBlank { "Carrier" } ?: "Carrier"
                @Suppress("DEPRECATION")
                val num = if (context.checkSelfPermission(Manifest.permission.READ_PHONE_NUMBERS) == PackageManager.PERMISSION_GRANTED) {
                    info.number?.takeIf { it.isNotBlank() } ?: "NoMSISDN"
                } else "Masked"
                "SIM$slot($carrier,$num)"
            }
        } catch (_: Throwable) {
            "Unavailable"
        }
    }

    @SuppressLint("MissingPermission")
    private fun readSignalDbm(context: Context): String {
        if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            return "N/A"
        }
        return try {
            val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return "N/A"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val ss = tm.signalStrength ?: return "N/A"
                val first = ss.cellSignalStrengths.firstOrNull()
                if (first != null) "${first.dbm} dBm" else "Lv${ss.level}/4"
            } else {
                val ss = tm.signalStrength
                if (ss != null) "Lv${ss.level}/4" else "N/A"
            }
        } catch (_: Throwable) {
            "N/A"
        }
    }
}
