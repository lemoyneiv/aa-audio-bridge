package com.lemoyneiv.marcopolobridge.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.lemoyneiv.marcopolobridge.audio.AudioBridgeController

/**
 * Handles 1-tap Pause / Resume / Release / Log actions from both the Android Auto
 * Coolwalk [androidx.car.app.notification.CarAppExtender] notification card and
 * the phone's foreground notification without touching Android Auto's `MediaSession`
 * or Wi-Fi `GAL AUDIO_CHANNEL_MEDIA`.
 */
class BridgeActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val controller = AudioBridgeController.getInstance(context)
        controller.diagnostics.log("AA_CARD", "BridgeActionReceiver.onReceive(action=$action)")
        when (action) {
            ACTION_PAUSE -> controller.onCarCardPauseRequested("notifAction.pause")
            ACTION_RESUME -> controller.onCarCardPlayRequested("notifAction.resume")
            ACTION_TOGGLE_PAUSE -> controller.onCarCardTogglePlayPauseRequested("notifAction.togglePause")
            ACTION_RELEASE -> controller.onCarCardReleaseRequested("notifAction.release")
            ACTION_HOLD -> controller.setManualHold(true, source = "notifAction.hold")
            ACTION_MARK_LOG -> controller.recordDiagnosticMarker("NotificationAction")
        }
    }

    companion object {
        const val ACTION_PAUSE = "com.lemoyneiv.marcopolobridge.ACTION_PAUSE"
        const val ACTION_RESUME = "com.lemoyneiv.marcopolobridge.ACTION_RESUME"
        const val ACTION_TOGGLE_PAUSE = "com.lemoyneiv.marcopolobridge.ACTION_TOGGLE_PAUSE"
        const val ACTION_RELEASE = "com.lemoyneiv.marcopolobridge.ACTION_RELEASE"
        const val ACTION_HOLD = "com.lemoyneiv.marcopolobridge.ACTION_HOLD"
        const val ACTION_MARK_LOG = "com.lemoyneiv.marcopolobridge.ACTION_MARK_LOG"
    }
}
