package com.lemoyneiv.marcopolobridge.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.MediaDescriptionCompat
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media.MediaBrowserServiceCompat
import androidx.media.app.NotificationCompat.MediaStyle
import androidx.media.session.MediaButtonReceiver
import com.lemoyneiv.marcopolobridge.R
import com.lemoyneiv.marcopolobridge.audio.AudioBridgeController
import com.lemoyneiv.marcopolobridge.core.RoutingMode
import com.lemoyneiv.marcopolobridge.ui.MainActivity

/**
 * Surfaces the active Android Auto Coolwalk media player card (`"Marco Polo Audio Active"` /
 * `"Marco Polo (Paused)"`) with live **Pause / Play** and **Release Audio** controls whenever
 * Marco Polo or non-AA speech is bridged, and immediately resets `mediaSession.isActive = false`
 * (`STATE_NONE`, without `ACTION_PLAY`) whenever idle or released so Spotify / Speechify AA
 * reclaim the Coolwalk player card and Android Auto startup auto-resume never hijacks the next drive.
 */
class BridgeMediaBrowserService : MediaBrowserServiceCompat() {

    private lateinit var mediaSession: MediaSessionCompat
    private lateinit var controller: AudioBridgeController
    private var inForeground = false

    private val sessionCallback = object : MediaSessionCompat.Callback() {
        override fun onPlay() {
            controller.diagnostics.log("AA_CARD", "MediaSession.onPlay()")
            controller.onCarCardPlayRequested("aaCard.onPlay")
        }

        override fun onPause() {
            controller.diagnostics.log("AA_CARD", "MediaSession.onPause()")
            controller.onCarCardPauseRequested("aaCard.onPause")
        }

        override fun onStop() {
            controller.diagnostics.log("AA_CARD", "MediaSession.onStop()")
            controller.onCarCardReleaseRequested("aaCard.onStop")
        }

        override fun onCustomAction(action: String?, extras: Bundle?) {
            controller.diagnostics.log("AA_CARD", "MediaSession.onCustomAction(action=$action)")
            if (action == CUSTOM_ACTION_RELEASE) {
                controller.onCarCardReleaseRequested("aaCard.customRelease")
            }
        }

        override fun onPlayFromSearch(query: String?, extras: Bundle?) {
            val q = query.orEmpty().trim()
            controller.diagnostics.log("AA_CARD", "MediaSession.onPlayFromSearch(query=\"$q\")")
            when {
                q.contains("pause", ignoreCase = true) ->
                    controller.onCarCardPauseRequested("aaCard.voiceSearchPause")
                q.contains("release", ignoreCase = true) ||
                    q.contains("stop", ignoreCase = true) ||
                    q.contains("off", ignoreCase = true) ->
                    controller.onCarCardReleaseRequested("aaCard.voiceSearchRelease")
                q.contains("resume", ignoreCase = true) ||
                    q.contains("play", ignoreCase = true) ->
                    controller.onCarCardPlayRequested("aaCard.voiceSearchPlay")
                q.isNotEmpty() ->
                    controller.setManualHold(true, source = "aaCard.voiceSearchHold")
            }
        }

        override fun onPlayFromMediaId(mediaId: String?, extras: Bundle?) {
            controller.diagnostics.log("AA_CARD", "MediaSession.onPlayFromMediaId(mediaId=$mediaId)")
            when (mediaId) {
                MEDIA_ID_HOLD -> controller.setManualHold(true, source = "aaBrowse.hold")
                MEDIA_ID_PAUSE -> controller.onCarCardPauseRequested("aaBrowse.pause")
                MEDIA_ID_RESUME -> controller.onCarCardPlayRequested("aaBrowse.resume")
                MEDIA_ID_RELEASE -> controller.onCarCardReleaseRequested("aaBrowse.release")
                MEDIA_ID_MARK_LOG -> controller.recordDiagnosticMarker("AndroidAutoBrowseCard")
                MEDIA_ID_MODE_SMART -> {
                    controller.preferences.setRoutingMode(RoutingMode.SMART_AUTO)
                    notifyChildrenChanged(ROOT_ID)
                }
                MEDIA_ID_MODE_AA_ONLY -> {
                    controller.preferences.setRoutingMode(RoutingMode.AA_MEDIA_HOLD_ONLY)
                    notifyChildrenChanged(ROOT_ID)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        controller = AudioBridgeController.getInstance(this)
        ensureNotificationChannel()

        val launchIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        mediaSession = MediaSessionCompat(this, "MarcoPoloBridgeSession").apply {
            setSessionActivity(launchIntent)
            setCallback(sessionCallback)
            isActive = false
        }
        sessionToken = mediaSession.sessionToken

        val st = controller.status.value
        updateMediaSession(
            active = st.snapshot.shouldHoldBridge,
            paused = st.snapshot.carCardPaused,
            appName = st.snapshot.activeApp?.displayName,
            subtitle = st.snapshot.reason
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        MediaButtonReceiver.handleIntent(mediaSession, intent)
        when (intent?.action) {
            ACTION_RELEASE_HOLD -> {
                controller.onCarCardReleaseRequested("notification.release")
            }
            ACTION_TOGGLE_PAUSE -> {
                controller.onCarCardTogglePlayPauseRequested("notification.togglePause")
            }
            ACTION_ACTIVATE_HOLD -> {
                controller.setManualHold(true, source = "notification.activate")
            }
            ACTION_SYNC_STATE -> {
                val active = intent.getBooleanExtra(EXTRA_ACTIVE, false)
                val paused = intent.getBooleanExtra(EXTRA_PAUSED, false)
                val appName = intent.getStringExtra(EXTRA_APP_NAME)
                val reason = intent.getStringExtra(EXTRA_REASON) ?: "Car Audio Bridge"
                applyForegroundAndSession(active, paused, appName, reason)
            }
        }
        return if (inForeground) START_STICKY else START_NOT_STICKY
    }

    private fun applyForegroundAndSession(
        active: Boolean,
        paused: Boolean,
        appName: String?,
        reason: String
    ) {
        updateMediaSession(active, paused, appName, reason)
        notifyChildrenChanged(ROOT_ID)
        if (active) {
            val notification = buildNotification(paused, appName, reason)
            runCatching {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
                if (!inForeground) {
                    controller.diagnostics.log(
                        "AA_CARD",
                        "Foreground mediaPlayback service active (app=$appName, paused=$paused, reason=\"$reason\")"
                    )
                }
                inForeground = true
            }.onFailure { e ->
                Log.w(TAG, "Unable to enter foreground mediaPlayback state", e)
                controller.diagnostics.log("AA_CARD", "Failed startForeground: ${e.javaClass.simpleName}: ${e.message}")
            }
        } else {
            if (inForeground) {
                inForeground = false
                controller.diagnostics.log("AA_CARD", "Stopping foreground mediaPlayback service")
                runCatching {
                    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                }
            }
            stopSelf()
        }
    }

    private fun updateMediaSession(
        active: Boolean,
        paused: Boolean,
        appName: String?,
        subtitle: String
    ) {
        mediaSession.isActive = active
        val stateBuilder = PlaybackStateCompat.Builder()
        if (active) {
            stateBuilder
                .setActions(
                    PlaybackStateCompat.ACTION_PLAY or
                        PlaybackStateCompat.ACTION_PAUSE or
                        PlaybackStateCompat.ACTION_PLAY_PAUSE or
                        PlaybackStateCompat.ACTION_STOP or
                        PlaybackStateCompat.ACTION_PLAY_FROM_SEARCH
                )
                .addCustomAction(
                    PlaybackStateCompat.CustomAction.Builder(
                        CUSTOM_ACTION_RELEASE,
                        "Release Audio",
                        R.drawable.ic_action_release
                    ).build()
                )
                .setState(
                    if (paused) PlaybackStateCompat.STATE_PAUSED else PlaybackStateCompat.STATE_PLAYING,
                    PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN,
                    if (paused) 0.0f else 1.0f
                )
        } else {
            // While idle/released, advertise STATE_NONE and omit ACTION_PLAY so Gearhead
            // immediately hands the Coolwalk media card back to Spotify / Speechify AA and
            // never treats Car Audio Bridge as the last-paused player on the next car start.
            stateBuilder
                .setActions(
                    PlaybackStateCompat.ACTION_STOP or
                        PlaybackStateCompat.ACTION_PLAY_FROM_SEARCH
                )
                .setState(
                    PlaybackStateCompat.STATE_NONE,
                    PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN,
                    0.0f
                )
        }
        mediaSession.setPlaybackState(stateBuilder.build())

        val btName = controller.status.value.activeBtDeviceName ?: "Car Bluetooth"
        val label = appName?.takeIf { it.isNotBlank() }
        val title = when {
            active && paused -> "${label ?: "Car Audio"} (Paused)"
            active -> "${label ?: "Car Audio Hold"} Audio Active"
            else -> "Car Audio Bridge (Standby)"
        }
        val artist = when {
            active && paused -> "Tap Play to resume • Tap Release for AA Music"
            active -> "Routing to $btName • AA Music Paused"
            else -> subtitle
        }
        val metadata = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title)
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, artist)
            .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, "Marco Polo & Speechify Bridge")
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, -1L)
            .build()
        mediaSession.setMetadata(metadata)
    }

    override fun onGetRoot(
        clientPackageName: String,
        clientUid: Int,
        rootHints: Bundle?
    ): BrowserRoot {
        controller.diagnostics.log("AA_CARD", "onGetRoot(clientPkg=$clientPackageName, uid=$clientUid)")
        return BrowserRoot(ROOT_ID, null)
    }

    override fun onLoadChildren(
        parentId: String,
        result: Result<MutableList<MediaBrowserCompat.MediaItem>>
    ) {
        if (parentId != ROOT_ID) {
            result.sendResult(mutableListOf())
            return
        }
        val st = controller.status.value
        val active = st.snapshot.shouldHoldBridge
        val paused = st.snapshot.carCardPaused
        val appLabel = st.snapshot.activeApp?.displayName ?: "Marco Polo / Speechify"
        val mode = st.config.routingMode

        val primaryControlItem = when {
            active && paused -> buildPlayableItem(
                id = MEDIA_ID_RESUME,
                title = "Resume $appLabel Audio",
                subtitle = "Re-opens Car Bluetooth & unpauses $appLabel playback"
            )
            active -> buildPlayableItem(
                id = MEDIA_ID_PAUSE,
                title = "Pause $appLabel Audio",
                subtitle = "Pauses $appLabel & exits Car Bluetooth call mode while keeping card ready"
            )
            else -> buildPlayableItem(
                id = MEDIA_ID_HOLD,
                title = "Hold Car Audio Now",
                subtitle = "Pauses Android Auto music & routes Marco Polo / Speechify to car speakers"
            )
        }

        val items = mutableListOf(
            primaryControlItem,
            buildPlayableItem(
                id = MEDIA_ID_RELEASE,
                title = "Release Audio & Resume Music",
                subtitle = "Hands audio focus back to your previous Android Auto app"
            ),
            buildPlayableItem(
                id = MEDIA_ID_MARK_LOG,
                title = "Log Audio Issue Snapshot",
                subtitle = "Records live audio & Bluetooth routing state into the app's diagnostic log"
            ),
            buildPlayableItem(
                id = MEDIA_ID_MODE_SMART,
                title = if (mode == RoutingMode.SMART_AUTO) {
                    "✓ Mode: Car Bluetooth + Pause AA"
                } else {
                    "Switch to: Car Bluetooth + Pause AA"
                },
                subtitle = "Recommended for Pixel + Wireless Android Auto"
            ),
            buildPlayableItem(
                id = MEDIA_ID_MODE_AA_ONLY,
                title = if (mode == RoutingMode.AA_MEDIA_HOLD_ONLY) {
                    "✓ Mode: Pause AA Media Only"
                } else {
                    "Switch to: Pause AA Media Only"
                },
                subtitle = "Holds AA media focus without forcing Bluetooth HFP"
            )
        )
        result.sendResult(items)
    }

    private fun buildPlayableItem(
        id: String,
        title: String,
        subtitle: String
    ): MediaBrowserCompat.MediaItem {
        val desc = MediaDescriptionCompat.Builder()
            .setMediaId(id)
            .setTitle(title)
            .setSubtitle(subtitle)
            .build()
        return MediaBrowserCompat.MediaItem(desc, MediaBrowserCompat.MediaItem.FLAG_PLAYABLE)
    }

    private fun buildNotification(paused: Boolean, appName: String?, reason: String): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val togglePauseIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, BridgeMediaBrowserService::class.java).apply {
                action = ACTION_TOGGLE_PAUSE
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val releaseIntent = PendingIntent.getService(
            this,
            3,
            Intent(this, BridgeMediaBrowserService::class.java).apply {
                action = ACTION_RELEASE_HOLD
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val btLabel = controller.status.value.activeBtDeviceName ?: "Car Speakers"
        val title = when {
            paused && !appName.isNullOrBlank() -> "$appName Car Audio (Paused)"
            paused -> "Car Audio Bridge (Paused)"
            !appName.isNullOrBlank() -> "$appName Car Audio Active"
            else -> "Car Audio Bridge Active"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_bridge_status)
            .setContentTitle(title)
            .setContentText("$btLabel • $reason")
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(
                if (paused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause,
                if (paused) "Resume" else "Pause",
                togglePauseIntent
            )
            .addAction(
                R.drawable.ic_action_release,
                "Release / Resume AA",
                releaseIntent
            )
            .setStyle(
                MediaStyle()
                    .setMediaSession(mediaSession.sessionToken)
                    .setShowActionsInCompactView(0, 1)
            )
            .build()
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

    override fun onDestroy() {
        mediaSession.isActive = false
        mediaSession.release()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "BridgeMediaService"
        private const val CHANNEL_ID = "marcopolo_bridge_active"
        private const val NOTIFICATION_ID = 4105

        private const val ROOT_ID = "root"
        private const val MEDIA_ID_HOLD = "action_hold"
        private const val MEDIA_ID_PAUSE = "action_pause"
        private const val MEDIA_ID_RESUME = "action_resume"
        private const val MEDIA_ID_RELEASE = "action_release"
        private const val MEDIA_ID_MARK_LOG = "action_mark_log"
        private const val MEDIA_ID_MODE_SMART = "mode_smart"
        private const val MEDIA_ID_MODE_AA_ONLY = "mode_aa_only"
        private const val CUSTOM_ACTION_RELEASE = "com.lemoyneiv.marcopolobridge.CUSTOM_RELEASE"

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
