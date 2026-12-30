package com.remotestream.camera.service

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat

internal class LocationReporter(
    private val context: Context,
    private val sessionManager: StreamSessionManager
) : LocationListener {
    private val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private var providers = emptyList<String>()
    private var latest: Location? = null

    fun status(): String = when {
        !sessionManager.shareLocation.value -> "off"
        !sessionManager.canSendLocation() -> "unavailable"
        !canShareInBackground(context) -> "permission-required"
        !LocationManagerCompat.isLocationEnabled(manager) -> "location-off"
        else -> "ready"
    }

    @SuppressLint("MissingPermission")
    fun refresh(status: String, foregroundReady: Boolean) {
        if (status != "ready" || !foregroundReady) {
            stop()
            sessionManager.sendLocationStatus(if (status == "ready") "unavailable" else status)
            return
        }

        val enabledProviders = manager.getProviders(true).filter {
            it == LocationManager.GPS_PROVIDER || it == LocationManager.NETWORK_PROVIDER ||
                it == LocationManager.FUSED_PROVIDER
        }
        if (providers != enabledProviders) {
            stop()
            providers = enabledProviders.filter { provider ->
                try {
                    manager.requestLocationUpdates(provider, 10_000L, 0f, this, Looper.getMainLooper())
                    true
                } catch (_: SecurityException) {
                    false
                } catch (_: IllegalArgumentException) {
                    false
                }
            }
        }
        val fix = latest?.takeIf {
            SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos <= 45_000_000_000L
        }
        sessionManager.sendLocationStatus(if (fix == null) "waiting" else "live", fix)
    }

    override fun onLocationChanged(location: Location) {
        if (location.provider?.let(providers::contains) == true && status() == "ready" &&
            location.elapsedRealtimeNanos > (latest?.elapsedRealtimeNanos ?: 0L)
        ) {
            latest = location
            if (SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos <= 45_000_000_000L) {
                sessionManager.sendLocationStatus("live", location)
            }
        }
    }

    override fun onProviderEnabled(provider: String) = Unit
    override fun onProviderDisabled(provider: String) {
        if (latest?.provider == provider) latest = null
        if (status() == "location-off") sessionManager.sendLocationStatus("location-off")
    }
    @Deprecated("Deprecated by Android")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit

    fun stop() {
        if (providers.isNotEmpty()) manager.removeUpdates(this)
        providers = emptyList()
        latest = null
    }

    companion object {
        fun hasForegroundPermission(context: Context): Boolean =
            granted(context, Manifest.permission.ACCESS_COARSE_LOCATION) ||
                granted(context, Manifest.permission.ACCESS_FINE_LOCATION)

        fun canShareInBackground(context: Context): Boolean =
            hasForegroundPermission(context) &&
                (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
                    granted(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION)) &&
                NotificationManagerCompat.from(context).areNotificationsEnabled()

        private fun granted(context: Context, permission: String): Boolean =
            ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }
}
