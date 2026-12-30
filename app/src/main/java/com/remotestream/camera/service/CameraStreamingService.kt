package com.remotestream.camera.service

import android.Manifest
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.remotestream.camera.CameraApp
import com.remotestream.camera.MainActivity
import com.remotestream.camera.R
import com.remotestream.camera.data.model.StreamState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class CameraStreamingService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var heartbeatJob: Job? = null
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val sessionManager get() = (application as CameraApp).sessionManager
    private val locationReporter by lazy { LocationReporter(this, sessionManager) }
    private var standbyMedia = false
    private var foregroundReady = false
    private var locationForeground = false
    private var locationStatus: String? = null
    private var streamingViewer: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "[${System.currentTimeMillis()}] CameraStreamingService.onCreate()")
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CamGuard::SocketWakeLock").apply {
            setReferenceCounted(false)
            acquire()
        }
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val wifiMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wifiLock = wm?.createWifiLock(wifiMode, "CamGuard::WifiLock")?.apply {
            setReferenceCounted(false)
            acquire()
        }

    }

    private fun registerNetworkWatchdog() {
        try {
            connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    Log.i(TAG, "[${System.currentTimeMillis()}] Network available — checking signaling socket")
                    sessionManager.connectIfNeeded()
                }
                override fun onLost(network: Network) {
                    Log.w(TAG, "[${System.currentTimeMillis()}] Network lost")
                }
            }
            networkCallback = cb
            connectivityManager?.registerDefaultNetworkCallback(cb)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register network callback: ${e.message}")
        }
    }

    private fun startHeartbeatLoop() {
        heartbeatJob?.cancel()
        heartbeatJob = serviceScope.launch {
            while (isActive) {
                delay(10_000L)
                try {
                    sessionManager.sendHeartbeatOrReconnect()
                    refreshLocation()
                } catch (e: Exception) {
                    Log.w(TAG, "Heartbeat error: ${e.message}")
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(TAG, "[${System.currentTimeMillis()}] CameraStreamingService.onStartCommand(action=${intent?.action})")
        when {
            intent?.action == ACTION_STOP -> {
                stopStreamingService()
                return START_STICKY
            }
            intent?.action == ACTION_START_STREAM -> {
                val viewerName = intent.getStringExtra(EXTRA_VIEWER_NAME) ?: "Authorized Viewer"
                val ok = startForegroundStreaming(viewerName)
                pendingForegroundReady?.complete(ok)
                pendingForegroundReady = null
            }
            intent?.action == ACTION_REFRESH_LOCATION && foregroundReady -> refreshLocation(force = true)
            else -> if (streamingViewer == null) {
                if (intent?.action == ACTION_STANDBY && sessionManager.streamState.value != StreamState.STREAMING) {
                    standbyMedia = hasCameraAndMicPermissions()
                }
                startStandbyForeground()
            }
        }
        if (!foregroundReady) {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        if (networkCallback == null) registerNetworkWatchdog()
        if (heartbeatJob == null) startHeartbeatLoop()
        sessionManager.connectIfNeeded()
        locationReporter.refresh(locationStatus ?: "off", locationForeground)
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        Log.i(TAG, "[${System.currentTimeMillis()}] CameraStreamingService.onTaskRemoved() — keeping socket & service alive")
        (application as? CameraApp)?.sessionManager?.connectIfNeeded()
    }

    private fun hasCameraAndMicPermissions(): Boolean {
        val cam = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val mic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        return cam && mic
    }

    private fun startStandbyForeground() {
        streamingViewer = null
        createNotificationChannel()
        locationStatus = locationReporter.status()
        val openIntent = PendingIntent.getActivity(
            this, 1002,
            Intent(this, MainActivity::class.java).apply { flags = Intent.FLAG_ACTIVITY_SINGLE_TOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("CamGuard • Ready")
            .setContentText(standbyText())
            .setSmallIcon(android.R.drawable.presence_online)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openIntent)
            .build()

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && standbyMedia && hasCameraAndMicPermissions()) {
                try {
                    publishForeground(notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    )
                    return
                } catch (e: SecurityException) {
                    standbyMedia = false
                    Log.w(TAG, "[${System.currentTimeMillis()}] Background camera|mic FGS not eligible yet (${e.message}), falling back to DATA_SYNC")
                }
            }
            publishForeground(notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } catch (e: Exception) {
            Log.e(TAG, "[${System.currentTimeMillis()}] startStandbyForeground failed: ${e.message}", e)
        }
    }

    private fun startForegroundStreaming(viewerName: String): Boolean {
        createNotificationChannel()
        locationStatus = locationReporter.status()

        val stopIntent = Intent(this, CameraStreamingService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this, 1001, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val openActivityPendingIntent = PendingIntent.getActivity(
            this, 1002,
            Intent(this, MainActivity::class.java).apply { flags = Intent.FLAG_ACTIVITY_SINGLE_TOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("🔴 CamGuard Live Streaming")
            .setContentText("Streaming video/audio to $viewerName" + locationNotificationText())
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openActivityPendingIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop Streaming", stopPendingIntent)
            .build()

        return try {
            lastForegroundError = null
            val types = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE
            }
            publishForeground(notification, types)
            streamingViewer = viewerName
            true
        } catch (e: Exception) {
            // Android 14+ blocks promoting a closed background app to CAMERA/MICROPHONE FGS; stay online in standby
            lastForegroundError = e.message ?: e.javaClass.simpleName
            startStandbyForeground()
            false
        }
    }

    private fun publishForeground(notification: Notification, types: Int) {
        val sharing = locationStatus == "ready"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val locationType = if (sharing) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
                startForeground(NOTIFICATION_ID, notification, types or locationType)
                locationForeground = sharing
            } catch (e: SecurityException) {
                if (!sharing) throw e
                startForeground(NOTIFICATION_ID, notification, types)
                locationForeground = false
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
            locationForeground = sharing
        }
        foregroundReady = true
    }

    private fun refreshLocation(force: Boolean = false) {
        val status = locationReporter.status()
        if (force || status != locationStatus || (status == "ready" && !locationForeground)) {
            val viewer = streamingViewer
            if (viewer == null) {
                startStandbyForeground()
            } else if (!startForegroundStreaming(viewer)) {
                sessionManager.stopStreaming()
            }
        }
        locationReporter.refresh(status, locationForeground)
    }

    private fun locationNotificationText() = when (locationStatus) {
        "ready" -> " · Live location sharing enabled"
        "off" -> ""
        else -> " · Location sharing paused"
    }

    private fun standbyText() = "Waiting for a viewer" + locationNotificationText()

    private fun stopStreamingService() {
        sessionManager.stopStreaming()
        startStandbyForeground()
    }

    override fun onDestroy() {
        Log.w(TAG, "[${System.currentTimeMillis()}] CameraStreamingService.onDestroy()")
        super.onDestroy()
        heartbeatJob?.cancel()
        locationReporter.stop()
        serviceScope.cancel()
        try {
            networkCallback?.let { connectivityManager?.unregisterNetworkCallback(it) }
        } catch (_: Exception) {}
        pendingForegroundReady?.complete(false)
        pendingForegroundReady = null
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {}
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_desc)
            }
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    companion object {
        private const val TAG = "CameraStreamingService"
        const val CHANNEL_ID = "camera_streaming_channel"
        const val NOTIFICATION_ID = 4001
        const val ACTION_STOP = "com.remotestream.camera.ACTION_STOP"
        const val ACTION_STANDBY = "com.remotestream.camera.ACTION_STANDBY"
        private const val ACTION_BOOT_STANDBY = "com.remotestream.camera.ACTION_BOOT_STANDBY"
        private const val ACTION_REFRESH_LOCATION = "com.remotestream.camera.ACTION_REFRESH_LOCATION"
        const val ACTION_START_STREAM = "com.remotestream.camera.ACTION_START_STREAM"
        const val EXTRA_VIEWER_NAME = "extra_viewer_name"

        @Volatile
        private var pendingForegroundReady: CompletableDeferred<Boolean>? = null

        @Volatile
        var lastForegroundError: String? = null
            private set

        fun startStandby(context: Context, fromBoot: Boolean = false) {
            startService(context, if (fromBoot) ACTION_BOOT_STANDBY else ACTION_STANDBY)
        }

        fun refreshLocation(context: Context) {
            startService(context, ACTION_REFRESH_LOCATION)
        }

        private fun startService(context: Context, serviceAction: String) {
            try {
                val intent = Intent(context, CameraStreamingService::class.java).apply {
                    action = serviceAction
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                Log.i(TAG, "[${System.currentTimeMillis()}] startStandby() dispatched")
            } catch (e: Exception) {
                Log.e(TAG, "[${System.currentTimeMillis()}] startStandby() blocked by OS: ${e.message}", e)
            }
        }

        suspend fun startAndAwait(context: Context, viewerName: String): Boolean {
            val deferred = CompletableDeferred<Boolean>()
            pendingForegroundReady = deferred
            lastForegroundError = null
            return try {
                val intent = Intent(context, CameraStreamingService::class.java).apply {
                    action = ACTION_START_STREAM
                    putExtra(EXTRA_VIEWER_NAME, viewerName)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                withTimeoutOrNull(2500L) { deferred.await() } ?: run {
                    if (lastForegroundError == null) lastForegroundError = "Foreground service timeout"
                    false
                }
            } catch (e: Exception) {
                lastForegroundError = e.message ?: e.javaClass.simpleName
                pendingForegroundReady = null
                false
            }
        }

        fun start(context: Context, viewerName: String) {
            try {
                val intent = Intent(context, CameraStreamingService::class.java).apply {
                    action = ACTION_START_STREAM
                    putExtra(EXTRA_VIEWER_NAME, viewerName)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: Exception) {}
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, CameraStreamingService::class.java))
        }
    }
}
