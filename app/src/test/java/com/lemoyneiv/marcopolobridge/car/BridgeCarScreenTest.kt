package com.lemoyneiv.marcopolobridge.car

import androidx.car.app.versioning.CarAppApiLevels
import com.lemoyneiv.marcopolobridge.audio.BridgeRuntimeStatus
import com.lemoyneiv.marcopolobridge.core.BridgeConfig
import com.lemoyneiv.marcopolobridge.core.PolicySnapshot
import com.lemoyneiv.marcopolobridge.core.WatchedApp
import org.junit.Assert.assertEquals
import org.junit.Test

class BridgeCarScreenTest {

    @Test
    fun `buildPaneTemplate satisfies Jetpack Car App constraints across API levels and bridge states`() {
        val levels = listOf(CarAppApiLevels.LEVEL_1, CarAppApiLevels.LEVEL_4, CarAppApiLevels.getLatest())

        for (apiLevel in levels) {
            // 1. Active & Playing state
            val playingStatus = sampleStatus(
                shouldHold = true,
                paused = false,
                activeApp = WatchedApp.MARCO_POLO,
                reason = "Marco Polo voice audio routed to car"
            )
            val playingTemplate = BridgeCarScreen.buildPaneTemplate(
                status = playingStatus,
                carApiLevel = apiLevel,
                onPause = {},
                onResume = {},
                onHold = {},
                onRelease = {},
                onToggleMode = {},
                onMarkLog = {}
            )
            assertEquals("Car Audio Bridge", playingTemplate.title?.toString())
            assertEquals(2, playingTemplate.pane.actions.size)
            assertEquals("Pause", playingTemplate.pane.actions[0].title?.toString())
            assertEquals("Release Audio", playingTemplate.pane.actions[1].title?.toString())

            // 2. Active & Paused state
            val pausedStatus = sampleStatus(
                shouldHold = true,
                paused = true,
                activeApp = WatchedApp.MARCO_POLO,
                reason = "Marco Polo paused — tap Play on car screen to resume"
            )
            val pausedTemplate = BridgeCarScreen.buildPaneTemplate(
                status = pausedStatus,
                carApiLevel = apiLevel,
                onPause = {},
                onResume = {},
                onHold = {},
                onRelease = {},
                onToggleMode = {},
                onMarkLog = {}
            )
            assertEquals(2, pausedTemplate.pane.actions.size)
            assertEquals("Resume", pausedTemplate.pane.actions[0].title?.toString())
            assertEquals("Release Audio", pausedTemplate.pane.actions[1].title?.toString())

            // 3. Armed / Idle state
            val idleStatus = sampleStatus(
                shouldHold = false,
                paused = false,
                activeApp = null,
                reason = "Armed — Android Auto connected"
            )
            val idleTemplate = BridgeCarScreen.buildPaneTemplate(
                status = idleStatus,
                carApiLevel = apiLevel,
                onPause = {},
                onResume = {},
                onHold = {},
                onRelease = {},
                onToggleMode = {},
                onMarkLog = {}
            )
            assertEquals(2, idleTemplate.pane.actions.size)
            assertEquals("Hold Audio Now", idleTemplate.pane.actions[0].title?.toString())
            assertEquals("Switch Mode", idleTemplate.pane.actions[1].title?.toString())
        }
    }

    private fun sampleStatus(
        shouldHold: Boolean,
        paused: Boolean,
        activeApp: WatchedApp?,
        reason: String
    ): BridgeRuntimeStatus {
        return BridgeRuntimeStatus(
            snapshot = PolicySnapshot(
                shouldHoldBridge = shouldHold,
                shouldEngageBtCommRoute = shouldHold && !paused,
                shouldPlaySilentMediaKeepalive = false,
                activeApp = activeApp,
                foregroundApp = activeApp,
                backgroundLatchedApp = null,
                manualHold = false,
                inExitGrace = false,
                graceRemainingMs = 0L,
                yieldingToPhoneCall = false,
                reason = reason,
                carCardPaused = paused
            ),
            config = BridgeConfig(),
            androidAutoConnected = true,
            accessibilityEnabled = true,
            activeBtDeviceName = "Ioniq 5",
            availableBtDevices = emptyList(),
            currentCommDeviceLabel = "Ioniq 5"
        )
    }
}
