package com.lemoyneiv.marcopolobridge.car

import android.content.Intent
import androidx.car.app.CarAppService
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.SessionInfo
import androidx.car.app.validation.HostValidator
import com.lemoyneiv.marcopolobridge.audio.AudioBridgeController

/**
 * Jetpack Car App Library (`<uses name="template" />`, `CATEGORY_IOT_APP`) entry point providing
 * distraction-safe Marco Polo / Speechify Pause, Resume, Release, and diagnostic controls on the
 * Android Auto screen WITHOUT registering an active `MediaSession` or opening Android Auto's
 * Wi-Fi `GAL AUDIO_CHANNEL_MEDIA` (which would contend with Bluetooth HFP eSCO audio).
 */
class BridgeCarAppService : CarAppService() {

    override fun createHostValidator(): HostValidator = HostValidator.ALLOW_ALL_HOSTS_VALIDATOR

    override fun onCreateSession(sessionInfo: SessionInfo): Session {
        val controller = AudioBridgeController.getInstance(applicationContext)
        controller.diagnostics.log(
            "AA_CARD",
            "BridgeCarAppService.onCreateSession(displayType=${sessionInfo.displayType}, host=${hostInfo?.packageName})"
        )
        return object : Session() {
            override fun onCreateScreen(intent: Intent): Screen {
                return BridgeCarScreen(carContext, controller)
            }
        }
    }
}
