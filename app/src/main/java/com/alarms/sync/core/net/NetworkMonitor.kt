package com.alarms.sync.core.net

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import android.telephony.TelephonyManager
import com.alarms.sync.core.model.NetworkProfileMode
import com.alarms.sync.core.storage.AlarmsDatabase
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicLong

/**
 * Inspects active transport, validated capability, upstream bandwidth, cellular 2G/EDGE radio,
 * diffed LinkProperties for ConnectionPool eviction, and HTTPS Date clock skew.
 */
class NetworkMonitor(private val context: Context) {

    @Volatile
    private var lastLinkSignature: String = ""

    @Volatile
    var clockSkewMs: Long = 0L
        private set

    @Volatile
    var clockSkewDetected: Boolean = false
        private set

    private val lastClockSyncMonoMs = AtomicLong(0L)

    enum class TransportKind {
        NONE,
        WIFI,
        CELLULAR,
        ETHERNET,
        OTHER
    }

    data class NetworkState(
        val connected: Boolean,
        val validated: Boolean,
        val transport: TransportKind,
        val upstreamKbps: Int,
        val is2gRadio: Boolean,
        val is2gSurvivalActive: Boolean,
        val networkFingerprint: String
    )

    fun inspect(): NetworkState {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return NetworkState(false, false, TransportKind.NONE, 0, false, false, "none")

        val activeNet = cm.activeNetwork
            ?: return NetworkState(false, false, TransportKind.NONE, 0, false, false, "none")
        val caps = cm.getNetworkCapabilities(activeNet)
            ?: return NetworkState(false, false, TransportKind.NONE, 0, false, false, "none")

        val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        val upKbps = caps.linkUpstreamBandwidthKbps

        val transport = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> TransportKind.WIFI
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> TransportKind.CELLULAR
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> TransportKind.ETHERNET
            else -> TransportKind.OTHER
        }

        val is2gRadio = if (transport == TransportKind.CELLULAR) {
            isCellular2gRadio()
        } else {
            false
        }

        val snap = AlarmsDatabase.peekConfigSafe(context)
        val forced2g = snap.force2gSurvival || snap.networkProfile == NetworkProfileMode.MANUAL_2G
        val auto2g = (upKbps in 1..99) || is2gRadio
        val survival = forced2g || auto2g

        val fp = buildFingerprint(transport, cm.getLinkProperties(activeNet))
        return NetworkState(
            connected = hasInternet,
            validated = validated,
            transport = transport,
            upstreamKbps = upKbps,
            is2gRadio = is2gRadio,
            is2gSurvivalActive = survival,
            networkFingerprint = fp
        )
    }

    fun isValidated(): Boolean = inspect().validated

    fun isConnected(): Boolean = inspect().connected

    fun currentNetworkFingerprint(): String = inspect().networkFingerprint

    fun isWifi(): Boolean = inspect().transport == TransportKind.WIFI

    fun is2gSurvivalActive(): Boolean = inspect().is2gSurvivalActive

    /**
     * Diffed onLinkPropertiesChanged check: returns true ONLY when interfaceName or sorted
     * global unicast LinkAddresses actually change (prevents churning ConnectionPool on IPv6 RA refreshes).
     */
    fun didLinkChangeSignificantly(lp: LinkProperties): Boolean {
        val iface = lp.interfaceName ?: ""
        val addrs = lp.linkAddresses
            .mapNotNull { it.address }
            .filter { !it.isLinkLocalAddress && !it.isLoopbackAddress }
            .mapNotNull { it.hostAddress }
            .sorted()
            .joinToString(",")
        val sig = "$iface|$addrs"
        val prev = lastLinkSignature
        return if (sig != prev) {
            lastLinkSignature = sig
            prev.isNotEmpty()
        } else {
            false
        }
    }

    fun resetLinkSignature() {
        lastLinkSignature = ""
    }

    /**
     * Measures RTC clock skew strictly via HTTPS Date headers (never carrier SMSC alone).
     * Flags > 5 min skew to freeze TTL expiration until corrected.
     */
    fun updateClockSkewFromHttpsDate(dateHeader: String?) {
        if (dateHeader.isNullOrBlank()) return
        try {
            val serverMs = ZonedDateTime.parse(dateHeader, DateTimeFormatter.RFC_1123_DATE_TIME)
                .toInstant()
                .toEpochMilli()
            val localMs = System.currentTimeMillis()
            val diff = localMs - serverMs
            clockSkewMs = diff
            clockSkewDetected = kotlin.math.abs(diff) > 5 * 60_000L
            lastClockSyncMonoMs.set(SystemClock.elapsedRealtime())
        } catch (_: Throwable) {
        }
    }

    fun clearClockSkewFlag() {
        clockSkewDetected = false
        clockSkewMs = 0L
    }

    fun readRadioName(): String {
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return "Unknown"
        if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            return "Restricted"
        }
        return try {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) tm.dataNetworkType else @Suppress("DEPRECATION") tm.networkType
            networkTypeName(type)
        } catch (_: SecurityException) {
            "Restricted"
        }
    }

    private fun isCellular2gRadio(): Boolean {
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return false
        if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            return false
        }
        return try {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) tm.dataNetworkType else @Suppress("DEPRECATION") tm.networkType
            type == TelephonyManager.NETWORK_TYPE_GPRS ||
                type == TelephonyManager.NETWORK_TYPE_EDGE ||
                type == TelephonyManager.NETWORK_TYPE_CDMA ||
                type == TelephonyManager.NETWORK_TYPE_1xRTT ||
                type == TelephonyManager.NETWORK_TYPE_IDEN
        } catch (_: SecurityException) {
            false
        }
    }

    private fun buildFingerprint(transport: TransportKind, lp: LinkProperties?): String {
        return when (transport) {
            TransportKind.CELLULAR -> {
                val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
                val op = try { tm?.networkOperator ?: "cell" } catch (_: Throwable) { "cell" }
                "cell_${op.ifBlank { "unknown" }}"
            }
            TransportKind.WIFI -> {
                val gw = lp?.routes?.firstOrNull { it.isDefaultRoute }?.gateway?.hostAddress ?: "gw"
                "wifi_${gw.hashCode()}"
            }
            TransportKind.ETHERNET -> "eth"
            TransportKind.OTHER -> "other"
            TransportKind.NONE -> "none"
        }
    }

    private fun networkTypeName(type: Int): String = when (type) {
        TelephonyManager.NETWORK_TYPE_GPRS -> "2G GPRS"
        TelephonyManager.NETWORK_TYPE_EDGE -> "2G EDGE"
        TelephonyManager.NETWORK_TYPE_UMTS -> "3G UMTS"
        TelephonyManager.NETWORK_TYPE_HSDPA,
        TelephonyManager.NETWORK_TYPE_HSUPA,
        TelephonyManager.NETWORK_TYPE_HSPA -> "3G HSPA"
        TelephonyManager.NETWORK_TYPE_HSPAP -> "3G HSPA+"
        TelephonyManager.NETWORK_TYPE_LTE -> "4G LTE"
        TelephonyManager.NETWORK_TYPE_NR -> "5G NR"
        else -> "Cellular"
    }
}
