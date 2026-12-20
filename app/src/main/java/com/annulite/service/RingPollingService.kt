package com.annulite.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.annulite.MainActivity
import com.annulite.R
import com.annulite.notifications.BatteryNotifications
import com.annulite.ring.AnnuliteEvent
import com.annulite.ring.AnnuliteEventBus
import com.annulite.ring.RingConnectionState
import com.annulite.settings.ApiKeyStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.launch

/**
 * Long-running foreground service that keeps the ring synced in near real-time.
 *
 * - Polls for a full sync every [SYNC_INTERVAL_MS].
 * - Shows a persistent notification so the user knows the app is working.
 * - Listens to battery events and fires a local notification when the ring battery
 *   drops below the configured low/critical thresholds.
 *
 * The service is started from [MainActivity] once BLE + notification permissions are granted.
 * It shares the process-wide [AppServices] BLE client/coordinator so the UI and the service
 * never open two GATT connections at once.
 */
class RingPollingService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { ApiKeyStore(applicationContext) }
    private var batteryJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastBatteryPercent: Int? = null

    private val syncRunnable = object : Runnable {
        override fun run() {
            runSync()
            handler.postDelayed(this, SYNC_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        try {
            startForeground(NOTIFICATION_ID, buildNotification(connected = false, battery = null))
        } catch (e: SecurityException) {
            android.util.Log.e("RingPollingService", "startForeground failed due to missing permissions", e)
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val services = com.annulite.AppServices.get(applicationContext)

        // Keep the CPU awake briefly during each sync window. The lock is reference-counted
        // and released immediately after the sync request is issued; the BLE stack keeps the
        // radio up from there.
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager).run {
            newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "annulite::RingPollingService").apply {
                setReferenceCounted(true)
            }
        }

        // Wire the BLE callback so the first connect (or reconnect) runs the startup sync.
        services.bleClient.onConnected = {
            services.coordinator.runStartupSequence()
        }

        if (services.bleClient.hasPermissions()) {
            services.bleClient.connectLastKnown()
        }

        // Update the persistent notification as connection state changes.
        serviceScope.launch {
            AnnuliteEventBus.events.collect { event ->
                when (event) {
                    is AnnuliteEvent.DeviceStateChanged -> {
                        updateNotification(
                            connected = event.state == RingConnectionState.CONNECTED,
                            battery = lastBatteryPercent
                        )
                    }
                    is AnnuliteEvent.BatteryLevel -> {
                        lastBatteryPercent = event.percent
                        updateNotification(
                            connected = services.bleClient.isConnected,
                            battery = event.percent
                        )
                        if (prefs.batteryAlertsEnabled) {
                            BatteryAlertMonitor(applicationContext).handle(event.percent, BatteryAlertEngine.currentDateKey())
                        }
                    }
                    else -> {}
                }
            }
        }

        // One sync right away, then every minute.
        handler.post(syncRunnable)
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(syncRunnable)
        batteryJob?.cancel()
        serviceScope.cancel()
        wakeLock?.let { if (it.isHeld) it.release() }
    }

    private fun runSync() {
        val services = com.annulite.AppServices.peek() ?: return
        wakeLock?.acquire(10_000L)
        services.coordinator.runStartupSequence()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.channel_sync),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.channel_sync_desc)
                setShowBadge(false)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(connected: Boolean, battery: Int?): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val status = when {
            connected && battery != null -> getString(R.string.sync_status_connected_battery, battery)
            connected -> getString(R.string.sync_status_connected)
            else -> getString(R.string.sync_status_polling)
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(status)
            .setSmallIcon(android.R.drawable.ic_popup_sync)
            .setOngoing(true)
            .setContentIntent(pending)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun updateNotification(connected: Boolean, battery: Int?) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(connected, battery))
    }

    companion object {
        private const val CHANNEL_ID = "annulite_sync"
        private const val NOTIFICATION_ID = 1001
        private const val SYNC_INTERVAL_MS = 60_000L

        fun start(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val hasConnect = androidx.core.content.ContextCompat.checkSelfPermission(
                    context, android.Manifest.permission.BLUETOOTH_CONNECT
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                if (!hasConnect) return
            }
            try {
                val intent = Intent(context, RingPollingService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                android.util.Log.e("RingPollingService", "Failed to start service", e)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, RingPollingService::class.java))
        }
    }
}
