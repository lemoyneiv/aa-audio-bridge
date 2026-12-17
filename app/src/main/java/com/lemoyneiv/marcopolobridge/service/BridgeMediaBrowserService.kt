package com.lemoyneiv.marcopolobridge.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import androidx.car.app.notification.CarAppExtender
import androidx.car.app.notification.CarPendingIntent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.lemoyneiv.marcopolobridge.R
import com.lemoyneiv.marcopolobridge.audio.AudioBridgeController
import com.lemoyneiv.marcopolobridge.car.BridgeCarAppService
import com.lemoyneiv.marcopolobridge.ui.MainActivity

/**
 * Hosts the local `mediaPlayback` foreground service while Marco Polo or non-AA speech is bridged
 * to Car Bluetooth, and projects an interactive Android Auto notification card via
 * [CarAppExtender] (`Pause` / `Resume` and `Release` buttons + 1-tap launch into
 * [BridgeCarAppService]) **without** registering any `MediaSessionCompat` or `MediaStyle`.
 *
 * Avoiding `MediaSessionCompat` / `STATE_PLAYING` ensures Android Auto (`Gearhead`) never starts
 * Wi-Fi `GAL AUDIO_CHANNEL_MEDIA` or demands head-unit media focus while Bluetooth HFP eSCO is
 * active — eliminating Wi-Fi+eSCO audio choppiness and head-unit `CarAudioFocus` focus revocations
 * while preserving Spotify / Speechify AA in Coolwalk's media slot.
 */
class BridgeMediaBrowserService : Service() {

    private lateinit var controller: AudioBridgeController
    private var inForeground = false
    private var lastForegroundPaused = false

    override fun onCreate() {
        super.onCreate()
        controller = AudioBridgeController.getInstance(this)
        ensureNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_RELEASE_HOLD -> {
                controller.onCarCardReleaseRequested("service.release")
            }
            ACTION_TOGGLE_PAUSE -> {
                controller.onCarCardTogglePlayPauseRequested("service.togglePause")
            }
            ACTION_ACTIVATE_HOLD -> {
                controller.setManualHold(true, source = "service.activate")
            }
            ACTION_SYNC_STATE -> {
                val active = intent.getBooleanExtra(EXTRA_ACTIVE, false)
                val paused = intent.getBooleanExtra(EXTRA_PAUSED, false)
                val appName = intent.getStringExtra(EXTRA_APP_NAME)
                val reason = intent.getStringExtra(EXTRA_REASON) ?: "Car Audio Bridge"
                applyForegroundState(active, paused, appName, reason)
            }
        }
        return if (inForeground) START_STICKY else START_NOT_STICKY
    }

    private fun applyForegroundState(
        active: Boolean,
        paused: Boolean,
        appName: String?,
        reason: String
    ) {
        if (active) {
            val justActivated = !inForeground
            val pauseToggled = !justActivated && paused != lastForegroundPaused
            val notification = buildNotification(
                paused = paused,
                appName = appName,
                reason = reason,
                carHeadsUpAlert = justActivated
            )
            runCatching {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
                if (justActivated || pauseToggled) {
                    controller.diagnostics.log(
                        "AA_CARD",
                        "Foreground service & CarAppExtender card ${if (justActivated) "active" else "updated"} (app=$appName, paused=$paused, reason=\"$reason\")"
                    )
                }
                inForeground = true
                lastForegroundPaused = paused
            }.onFailure { e ->
                Log.w(TAG, "Unable to enter foreground mediaPlayback state", e)
                controller.diagnostics.log("AA_CARD", "Failed startForeground: ${e.javaClass.simpleName}: ${e.message}")
            }
        } else {
            if (inForeground) {
                inForeground = false
                lastForegroundPaused = false
                controller.diagnostics.log("AA_CARD", "Stopping foreground service & dismissing car card")
                runCatching {
                    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                }
            }
            stopSelf()
        }
    }

    private fun buildNotification(
        paused: Boolean,
        appName: String?,
        reason: String,
        carHeadsUpAlert: Boolean
    ): Notification {
        val openPhoneAppIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val togglePauseAction = if (paused) {
            BridgeActionReceiver.ACTION_RESUME
        } else {
            BridgeActionReceiver.ACTION_PAUSE
        }
        val togglePauseIntent = PendingIntent.getBroadcast(
            this,
            if (paused) 21 else 20,
            Intent(this, BridgeActionReceiver::class.java).apply {
                action = togglePauseAction
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val releaseIntent = PendingIntent.getBroadcast(
            this,
            22,
            Intent(this, BridgeActionReceiver::class.java).apply {
                action = BridgeActionReceiver.ACTION_RELEASE
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val btLabel = controller.status.value.activeBtDeviceName ?: "Car Speakers"
        val title = when {
            paused && !appName.isNullOrBlank() -> "$appName (Paused)"
            paused -> "Car Audio Bridge (Paused)"
            !appName.isNullOrBlank() -> "$appName Audio Active"
            else -> "Car Audio Bridge Active"
        }
        val carSubtitle = if (paused) {
            "Tap Resume to continue • Release for AA Music"
        } else {
            "Routing to $btLabel"
        }
        val toggleIcon = if (paused) R.drawable.ic_action_play else R.drawable.ic_action_pause
        val toggleLabel = if (paused) "Resume" else "Pause"

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_bridge_status)
            .setContentTitle(title)
            .setContentText("$btLabel • $reason")
            .setContentIntent(openPhoneAppIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(toggleIcon, toggleLabel, togglePauseIntent)
            .addAction(R.drawable.ic_action_release, "Release", releaseIntent)

        runCatching {
            val openCarAppIntent = CarPendingIntent.getCarApp(
                this,
                30,
                Intent(Intent.ACTION_VIEW).setComponent(
                    ComponentName(this, BridgeCarAppService::class.java)
                ),
                0
            )
            // Gearhead dispatches CarAppExtender notification action PendingIntents with a
            // non-null fillInIntent (mirroring CarPendingIntent.getCarApp, which forces
            // FLAG_MUTABLE). Explicit ComponentName + action keeps FLAG_MUTABLE safe on API 34+.
            val carTogglePauseIntent = PendingIntent.getBroadcast(
                this,
                if (paused) 41 else 40,
                Intent(togglePauseAction).setComponent(
                    ComponentName(this, BridgeActionReceiver::class.java)
                ),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
            val carReleaseIntent = PendingIntent.getBroadcast(
                this,
                42,
                Intent(BridgeActionReceiver.ACTION_RELEASE).setComponent(
                    ComponentName(this, BridgeActionReceiver::class.java)
                ),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
            val carExtender = CarAppExtender.Builder()
                .setContentTitle(title)
                .setContentText(carSubtitle)
                .setSmallIcon(R.drawable.ic_bridge_status)
                .setContentIntent(openCarAppIntent)
                .addAction(toggleIcon, toggleLabel, carTogglePauseIntent)
                .addAction(R.drawable.ic_action_release, "Release", carReleaseIntent)
                .setImportance(
                    if (carHeadsUpAlert) {
                        NotificationManagerCompat.IMPORTANCE_HIGH
                    } else {
                        NotificationManagerCompat.IMPORTANCE_LOW
                    }
                )
                .build()
            builder.extend(carExtender)
        }.onFailure { e ->
            controller.diagnostics.log(
                "AA_CARD",
                "CarAppExtender attach skipped: ${e.javaClass.simpleName}: ${e.message}"
            )
        }

        return builder.build()
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Car Audio Bridge",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shows when car audio is being held for Marco Polo or Speechify"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    companion object {
        private const val TAG = "BridgeFgService"
        private const val CHANNEL_ID = "marcopolo_bridge_active"
        private const val NOTIFICATION_ID = 4105

        const val ACTION_SYNC_STATE = "com.lemoyneiv.marcopolobridge.SYNC_STATE"
        const val ACTION_RELEASE_HOLD = "com.lemoyneiv.marcopolobridge.RELEASE_HOLD"
        const val ACTION_TOGGLE_PAUSE = "com.lemoyneiv.marcopolobridge.TOGGLE_PAUSE"
        const val ACTION_ACTIVATE_HOLD = "com.lemoyneiv.marcopolobridge.ACTIVATE_HOLD"
        private const val EXTRA_ACTIVE = "extra_active"
        private const val EXTRA_PAUSED = "extra_paused"
        private const val EXTRA_APP_NAME = "extra_app_name"
        private const val EXTRA_REASON = "extra_reason"

        private var lastSyncedActive: Boolean = false
        private var lastSyncedPaused: Boolean = false
        private var lastSyncedAppName: String? = null
        private var lastSyncedReason: String = ""

        @Synchronized
        fun syncWithBridgeState(
            context: Context,
            active: Boolean,
            paused: Boolean,
            appName: String?,
            reason: String
        ) {
            if (!active && !lastSyncedActive) return
            if (active &&
                lastSyncedActive &&
                paused == lastSyncedPaused &&
                appName == lastSyncedAppName &&
                reason == lastSyncedReason
            ) {
                return
            }
            lastSyncedActive = active
            lastSyncedPaused = paused
            lastSyncedAppName = appName
            lastSyncedReason = reason

            val intent = Intent(context, BridgeMediaBrowserService::class.java).apply {
                action = ACTION_SYNC_STATE
                putExtra(EXTRA_ACTIVE, active)
                putExtra(EXTRA_PAUSED, paused)
                putExtra(EXTRA_APP_NAME, appName)
                putExtra(EXTRA_REASON, reason)
            }
            runCatching {
                if (active) {
                    ContextCompat.startForegroundService(context, intent)
                } else {
                    context.startService(intent)
                }
            }.onFailure { e ->
                Log.w(TAG, "Service sync skipped: ${e.message}")
            }
        }
    }
}
