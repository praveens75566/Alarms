package com.alarms.sync.remote.telegram

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import com.alarms.sync.core.model.ThreadRegistry
import com.alarms.sync.engine.capture.AlarmsSyncService
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Native LocationManager GPS Collector:
 * - API 30-31: getCurrentLocation()
 * - API 28-29: requestSingleUpdate() on ephemeral alarms-gps HandlerThread (quitSafely() in finally)
 * - 5s-guarded Geocoder for --addr
 * - Temporarily elevates running AlarmsSyncService to FOREGROUND_SERVICE_TYPE_LOCATION when permitted
 */
object LocationCollector {

    data class LocationOutcome(
        val ok: Boolean,
        val lat: Double = 0.0,
        val lon: Double = 0.0,
        val accuracyM: Float = 0f,
        val provider: String = "",
        val address: String = "",
        val summary: String
    )

    fun hasLocationPermission(context: Context): Boolean {
        return context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }

    @SuppressLint("MissingPermission")
    fun readLastKnownSummary(context: Context): String {
        if (!hasLocationPermission(context)) return "Permission not granted"
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return "Unavailable"
        val loc = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
            .mapNotNull { p -> try { lm.getLastKnownLocation(p) } catch (_: Throwable) { null } }
            .maxByOrNull { it.time }
            ?: return "No cached fix"
        return "${"%.5f".format(Locale.US, loc.latitude)},${"%.5f".format(Locale.US, loc.longitude)} (~${loc.accuracy.toInt()}m)"
    }

    @SuppressLint("MissingPermission")
    fun fetchLocation(context: Context, deep: Boolean, withAddress: Boolean): LocationOutcome {
        if (!hasLocationPermission(context)) {
            return LocationOutcome(false, summary = "Location permission denied")
        }
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return LocationOutcome(false, summary = "LocationManager unavailable")

        val gpsEnabled = try { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) } catch (_: Throwable) { false }
        val netEnabled = try { lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) } catch (_: Throwable) { false }
        if (!gpsEnabled && !netEnabled) {
            return LocationOutcome(false, summary = "Device Location/GPS is turned off")
        }

        val provider = when {
            deep && gpsEnabled -> LocationManager.GPS_PROVIDER
            netEnabled -> LocationManager.NETWORK_PROVIDER
            else -> LocationManager.GPS_PROVIDER
        }

        val elevated = AlarmsSyncService.isRunning
        if (elevated) {
            try {
                context.startService(Intent(context, AlarmsSyncService::class.java).setAction(AlarmsSyncService.ACTION_ELEVATE_GPS))
            } catch (_: Throwable) {
            }
        }

        val ref = AtomicReference<Location?>()
        val latch = CountDownLatch(1)
        val timeoutSec = if (deep) 18L else 8L

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val cs = CancellationSignal()
                lm.getCurrentLocation(provider, cs, context.mainExecutor) { loc ->
                    ref.set(loc)
                    latch.countDown()
                }
                latch.await(timeoutSec, TimeUnit.SECONDS)
                if (ref.get() == null) cs.cancel()
            } else {
                ThreadRegistry.withEphemeralGpsThread { handler ->
                    val listener = object : LocationListener {
                        override fun onLocationChanged(location: Location) {
                            ref.compareAndSet(null, location)
                            latch.countDown()
                        }
                        @Deprecated("Deprecated in Java")
                        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
                        override fun onProviderEnabled(provider: String) {}
                        override fun onProviderDisabled(provider: String) {}
                    }
                    @Suppress("DEPRECATION")
                    lm.requestSingleUpdate(provider, listener, handler.looper)
                    latch.await(timeoutSec, TimeUnit.SECONDS)
                    try { lm.removeUpdates(listener) } catch (_: Throwable) {}
                }
            }
        } catch (t: Throwable) {
            return LocationOutcome(false, summary = "GPS error: ${t.message}")
        } finally {
            if (elevated) {
                try {
                    context.startService(Intent(context, AlarmsSyncService::class.java).setAction(AlarmsSyncService.ACTION_RESTORE_DATA_SYNC))
                } catch (_: Throwable) {
                }
            }
        }

        val loc = ref.get() ?: listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .mapNotNull { p -> try { lm.getLastKnownLocation(p) } catch (_: Throwable) { null } }
            .maxByOrNull { it.time }
            ?: return LocationOutcome(false, summary = "No GPS fix within ${timeoutSec}s")

        val addrText = if (withAddress) resolveAddressGuarded(context, loc.latitude, loc.longitude) else ""
        val latStr = "%.6f".format(Locale.US, loc.latitude)
        val lonStr = "%.6f".format(Locale.US, loc.longitude)
        val mapsLink = "https://maps.google.com/?q=$latStr,$lonStr"
        val summary = buildString {
            append("$latStr, $lonStr (±${loc.accuracy.toInt()}m, ${loc.provider})\n$mapsLink")
            if (addrText.isNotEmpty()) append("\n$addrText")
        }
        return LocationOutcome(true, loc.latitude, loc.longitude, loc.accuracy, loc.provider ?: provider, addrText, summary)
    }

    private fun resolveAddressGuarded(context: Context, lat: Double, lon: Double): String {
        if (!Geocoder.isPresent()) return ""
        val ref = AtomicReference("")
        val latch = CountDownLatch(1)
        ThreadRegistry.netExecutor.execute {
            try {
                val gc = Geocoder(context, Locale.getDefault())
                @Suppress("DEPRECATION")
                val list = gc.getFromLocation(lat, lon, 1)
                val first = list?.firstOrNull()
                if (first != null) {
                    ref.set(first.getAddressLine(0) ?: "")
                }
            } catch (_: Throwable) {
            } finally {
                latch.countDown()
            }
        }
        latch.await(5L, TimeUnit.SECONDS)
        return ref.get()
    }
}
