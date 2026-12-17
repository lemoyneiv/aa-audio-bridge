package com.lemoyneiv.marcopolobridge.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgePolicyTest {

    @Test
    fun `stays idle when Marco Polo or Speechify opens at home without Android Auto`() {
        val policy = BridgePolicy()
        policy.onAndroidAutoConnectionChanged(false, 1_000L)

        val mpSnap = policy.onForegroundPackageChanged(BridgePolicy.PKG_MARCO_POLO, 1_500L)
        assertFalse(mpSnap.shouldHoldBridge)
        assertFalse(mpSnap.shouldEngageBtCommRoute)
        assertEquals(WatchedApp.MARCO_POLO, mpSnap.foregroundApp)

        val spSnap = policy.onForegroundPackageChanged(BridgePolicy.PKG_SPEECHIFY, 2_000L)
        assertFalse(spSnap.shouldHoldBridge)
        assertEquals(WatchedApp.SPEECHIFY, spSnap.foregroundApp)
    }

    @Test
    fun `Speechify stays passive for native Android Auto media and bridges only non-AA speech streams`() {
        val policy = BridgePolicy()
        policy.onAndroidAutoConnectionChanged(true, 1_000L)

        val spOpen = policy.onForegroundPackageChanged(BridgePolicy.PKG_SPEECHIFY, 5_000L)
        assertFalse(spOpen.shouldHoldBridge)
        assertFalse(spOpen.shouldEngageBtCommRoute)
        assertEquals(WatchedApp.SPEECHIFY, spOpen.foregroundApp)
        assertEquals("Speechify playing natively via Android Auto", spOpen.reason)

        val spSpeech = policy.onExternalAudioActiveChanged(true, 6_000L)
        assertTrue(spSpeech.shouldHoldBridge)
        assertTrue(spSpeech.shouldEngageBtCommRoute)
        assertEquals(WatchedApp.SPEECHIFY, spSpeech.activeApp)

        val gap = policy.onExternalAudioActiveChanged(false, 10_000L)
        assertTrue(gap.shouldHoldBridge)
        assertTrue(gap.shouldEngageBtCommRoute)
        assertTrue(gap.graceRemainingMs > 0L)

        val released = policy.evaluate(12_600L)
        assertFalse(released.shouldHoldBridge)
        assertFalse(released.shouldEngageBtCommRoute)
    }

    @Test
    fun `Marco Polo stays passive while reading chat, bridges clips seamlessly across 10s hold, and auto-releases when done`() {
        val policy = BridgePolicy()
        policy.onAndroidAutoConnectionChanged(true, 1_000L)

        // Opening Marco Polo just to read text / react does NOT mute Android Auto music
        val mpOpen = policy.onForegroundPackageChanged(BridgePolicy.PKG_MARCO_POLO, 5_000L)
        assertFalse(mpOpen.shouldHoldBridge)
        assertFalse(mpOpen.shouldEngageBtCommRoute)
        assertEquals("Marco Polo open (waiting for voice playback)", mpOpen.reason)

        // Video 1 starts playing -> immediately pauses AA music & opens Car BT HFP SCO
        val playing1 = policy.onExternalAudioActiveChanged(true, 6_000L)
        assertTrue(playing1.shouldHoldBridge)
        assertTrue(playing1.shouldEngageBtCommRoute)
        assertEquals(WatchedApp.MARCO_POLO, playing1.activeApp)

        // Video 1 finishes while Marco Polo remains open -> keeps Car BT SCO & AA focus warm
        // for 10s so tapping Video 2 five seconds later has zero 1.23s Gen5W call-mute!
        val clip1Ended = policy.onExternalAudioActiveChanged(false, 15_000L)
        assertTrue(clip1Ended.shouldHoldBridge)
        assertTrue(clip1Ended.shouldEngageBtCommRoute)
        assertEquals(10_000L, clip1Ended.graceRemainingMs)

        // User taps Video 2 at +5s (t = 20_000L) -> SCO was already open!
        val stillWarmAt5s = policy.evaluate(20_000L)
        assertTrue(stillWarmAt5s.shouldHoldBridge)
        assertTrue(stillWarmAt5s.shouldEngageBtCommRoute)

        val playing2 = policy.onExternalAudioActiveChanged(true, 20_100L)
        assertTrue(playing2.shouldHoldBridge)
        assertTrue(playing2.shouldEngageBtCommRoute)

        // Video 2 finishes at t = 28_000L, and user leaves phone open on dash mount ->
        // auto-releases BOTH HFP SCO and AudioFocus 10s later so AA music resumes!
        policy.onExternalAudioActiveChanged(false, 28_000L)
        val autoReleased = policy.evaluate(38_100L)
        assertFalse(autoReleased.shouldHoldBridge)
        assertFalse(autoReleased.shouldEngageBtCommRoute)
    }

    @Test
    fun `swiping Home or locking screen after a Marco Polo clip shortens 10s hold to 2s quick release`() {
        val policy = BridgePolicy()
        policy.onAndroidAutoConnectionChanged(true, 1_000L)
        policy.onForegroundPackageChanged(BridgePolicy.PKG_MARCO_POLO, 5_000L)
        policy.onExternalAudioActiveChanged(true, 6_000L)

        // Clip finishes at t = 10_000L (starts 10s inter-clip hold until 20_000L)
        val clipEnded = policy.onExternalAudioActiveChanged(false, 10_000L)
        assertEquals(10_000L, clipEnded.graceRemainingMs)

        // User swipes Home at t = 11_000L -> shortens remaining hold to 2_000L (until 13_000L)!
        val swipedHome = policy.onForegroundPackageChanged(
            "com.google.android.apps.nexuslauncher",
            11_000L
        )
        assertTrue(swipedHome.shouldHoldBridge)
        assertEquals(2_000L, swipedHome.graceRemainingMs)

        val released = policy.evaluate(13_100L)
        assertFalse(released.shouldHoldBridge)
        assertFalse(released.shouldEngageBtCommRoute)
    }

    @Test
    fun `switching across many Marco Polo videos mid-playback never locks out Car Bluetooth to phone speaker`() {
        val policy = BridgePolicy()
        policy.onAndroidAutoConnectionChanged(true, 1_000L)
        policy.onForegroundPackageChanged(BridgePolicy.PKG_MARCO_POLO, 5_000L)
        // Continuous active AudioTrack while user taps rapidly through Videos 1..10
        policy.onExternalAudioActiveChanged(true, 5_100L)

        val ioniq = CommDeviceCandidate(
            id = 25,
            type = CommDeviceCandidate.TYPE_BLUETOOTH_SCO,
            name = "IONIQ 5"
        )

        // Simulate 8 rapid video-switch speakerphone overrides within 3 seconds
        var t = 5_200L
        repeat(8) {
            assertTrue("Expected reassertion at t=$t", policy.shouldReassertBtRoute(2, ioniq, t))
            t += 300L
        }

        // 9th override inside same 4s window is rate-limited...
        assertFalse(policy.shouldReassertBtRoute(2, ioniq, t))

        // ...AND once the 4s sliding window advances (withoutexternalAudioPlaying ever dropping
        // to false!), Videos 4, 5, 6, ... immediately route to Car Bluetooth again!
        assertTrue(policy.shouldReassertBtRoute(2, ioniq, 9_500L))
        assertTrue(policy.shouldReassertBtRoute(2, ioniq, 11_000L))
        assertTrue(policy.shouldReassertBtRoute(2, ioniq, 13_000L))
    }

    @Test
    fun `clears stale pre-drive foreground app when entering car with locked phone and ignores lockscreen wakes`() {
        val policy = BridgePolicy()
        policy.updateConfig(BridgeConfig(scoTiming = ScoTiming.ON_FOREGROUND), 500L)

        // At home (AA disconnected): user opens Marco Polo, then locks phone in pocket
        policy.onAndroidAutoConnectionChanged(false, 1_000L)
        policy.onForegroundPackageChanged(BridgePolicy.PKG_MARCO_POLO, 2_000L)
        policy.onScreenInteractiveChanged(false, 3_000L)
        assertNull(policy.evaluate(3_100L).foregroundApp)

        // Even if foregroundApp was somehow reported while locked, connecting AA while locked clears it
        policy.onForegroundPackageChanged(BridgePolicy.PKG_MARCO_POLO, 3_500L)
        val aaConnectedLocked = policy.onAndroidAutoConnectionChanged(true, 10_000L)
        assertNull(aaConnectedLocked.foregroundApp)
        assertFalse(aaConnectedLocked.shouldHoldBridge)

        // Bumpy wireless charger wakes display on Keyguard (still locked -> interactive=false)
        val lockscreenWake = policy.onScreenInteractiveChanged(false, 20_000L)
        assertFalse(lockscreenWake.shouldHoldBridge)
        assertFalse(lockscreenWake.shouldEngageBtCommRoute)
    }

    @Test
    fun `enforces 3s AA startup settle for BOTH focus and HFP SCO and clears manual hold on AA disconnect`() {
        val policy = BridgePolicy()

        val armedBeforeAa = policy.setManualHold(true, 500L)
        assertFalse(armedBeforeAa.shouldHoldBridge)
        assertFalse(armedBeforeAa.shouldEngageBtCommRoute)
        assertTrue(armedBeforeAa.manualHold)

        // AA connects at t=1000ms -> waits full 3000ms settle before grabbing focus OR opening SCO
        // so FocusGuard's 400ms & 1800ms startup reclaims and AA music handshake finish undisturbed!
        val justConnected = policy.onAndroidAutoConnectionChanged(true, 1_000L)
        assertFalse(justConnected.shouldHoldBridge)
        assertFalse(justConnected.shouldEngageBtCommRoute)
        assertEquals(3_000L, justConnected.graceRemainingMs)

        // At t=4000ms settle completes -> Manual Hold engages cleanly
        val settled = policy.evaluate(4_000L)
        assertTrue(settled.shouldHoldBridge)
        assertTrue(settled.shouldEngageBtCommRoute)

        // Drive ends (AA disconnects) -> clears Manual Hold so next drive never starts in a fake call
        val disconnected = policy.onAndroidAutoConnectionChanged(false, 60_000L)
        assertFalse(disconnected.shouldHoldBridge)
        assertFalse(disconnected.shouldEngageBtCommRoute)
        assertFalse(disconnected.manualHold)
    }

    @Test
    fun `tapping Play on Android Auto media yields cleanly even from Manual Hold or inter-clip grace`() {
        val policy = BridgePolicy()
        policy.onAndroidAutoConnectionChanged(true, 1_000L)
        policy.setManualHold(true, 5_000L)
        assertTrue(policy.evaluate(5_100L).shouldHoldBridge)

        // User taps Play on Spotify on Android Auto -> yields Manual Hold instead of fighting back!
        val yieldedManual = policy.onMediaAudioFocusLost(8_000L)
        assertFalse(yieldedManual.manualHold)
        assertFalse(yieldedManual.shouldHoldBridge)
        assertFalse(yieldedManual.shouldEngageBtCommRoute)

        // Also yields immediately during 10s Marco Polo inter-clip hold, then re-engages on next Polo
        policy.onForegroundPackageChanged(BridgePolicy.PKG_MARCO_POLO, 10_000L)
        policy.onExternalAudioActiveChanged(true, 11_000L)
        policy.onExternalAudioActiveChanged(false, 15_000L)
        assertTrue(policy.evaluate(16_000L).shouldHoldBridge)

        val yieldedClipHold = policy.onMediaAudioFocusLost(16_500L)
        assertFalse(yieldedClipHold.shouldHoldBridge)
        assertFalse(yieldedClipHold.shouldEngageBtCommRoute)

        val nextPolo = policy.onExternalAudioActiveChanged(true, 22_000L)
        assertTrue(nextPolo.shouldHoldBridge)
        assertTrue(nextPolo.shouldEngageBtCommRoute)
    }

    @Test
    fun `ignores keyboard and systemui overlays while Marco Polo is playing`() {
        val policy = BridgePolicy()
        policy.onAndroidAutoConnectionChanged(true, 1_000L)
        policy.onForegroundPackageChanged(BridgePolicy.PKG_MARCO_POLO, 5_000L)
        policy.onExternalAudioActiveChanged(true, 5_200L)

        val keyboardSnap = policy.onForegroundPackageChanged(
            "com.google.android.inputmethod.latin",
            5_500L
        )
        assertTrue(keyboardSnap.shouldHoldBridge)
        assertEquals(WatchedApp.MARCO_POLO, keyboardSnap.foregroundApp)

        val shadeSnap = policy.onForegroundPackageChanged("com.android.systemui", 6_000L)
        assertTrue(shadeSnap.shouldHoldBridge)
        assertEquals(WatchedApp.MARCO_POLO, shadeSnap.foregroundApp)
    }

    @Test
    fun `keeps playing long Polo or non-AA TTS stream if screen locks mid-playback and bridges paragraph gaps`() {
        val policy = BridgePolicy()
        policy.onAndroidAutoConnectionChanged(true, 1_000L)
        policy.onForegroundPackageChanged(BridgePolicy.PKG_SPEECHIFY, 5_000L)
        policy.onExternalAudioActiveChanged(true, 5_500L)

        val screenOffSnap = policy.onScreenInteractiveChanged(false, 10_000L)
        assertTrue(screenOffSnap.shouldHoldBridge)
        assertTrue(screenOffSnap.shouldEngageBtCommRoute)

        val gapStart = policy.onExternalAudioActiveChanged(false, 30_000L)
        assertTrue(gapStart.shouldHoldBridge)
        assertTrue(gapStart.shouldEngageBtCommRoute)
        assertTrue(gapStart.inExitGrace)

        val nextParagraph = policy.onExternalAudioActiveChanged(true, 31_200L)
        assertTrue(nextParagraph.shouldHoldBridge)
        assertTrue(nextParagraph.shouldEngageBtCommRoute)
        assertFalse(nextParagraph.inExitGrace)

        assertTrue(policy.evaluate(330_000L).shouldHoldBridge)

        val endSnap = policy.onExternalAudioActiveChanged(false, 345_000L)
        assertTrue(endSnap.shouldHoldBridge)
        assertFalse(policy.evaluate(347_600L).shouldHoldBridge)
        assertFalse(policy.evaluate(347_600L).shouldEngageBtCommRoute)
    }

    @Test
    fun `latches non-AA speech in background when swiping Home and yields if user starts AA media`() {
        val policy = BridgePolicy()
        policy.onAndroidAutoConnectionChanged(true, 1_000L)
        policy.onForegroundPackageChanged(BridgePolicy.PKG_MARCO_POLO, 5_000L)
        policy.onExternalAudioActiveChanged(true, 5_500L)

        val homeSnap = policy.onForegroundPackageChanged(
            "com.google.android.apps.nexuslauncher",
            6_000L
        )
        assertTrue(homeSnap.shouldHoldBridge)
        assertTrue(homeSnap.shouldEngageBtCommRoute)
        assertNull(homeSnap.foregroundApp)
        assertEquals(WatchedApp.MARCO_POLO, homeSnap.backgroundLatchedApp)
        assertEquals(WatchedApp.MARCO_POLO, homeSnap.activeApp)

        val yielded = policy.onMediaAudioFocusLost(10_000L)
        assertFalse(yielded.shouldHoldBridge)
        assertFalse(yielded.shouldEngageBtCommRoute)
        assertNull(yielded.backgroundLatchedApp)
    }

    @Test
    fun `respects per-app enable toggles for Marco Polo and Speechify`() {
        val policy = BridgePolicy()
        policy.onAndroidAutoConnectionChanged(true, 1_000L)
        policy.updateConfig(BridgeConfig(enableSpeechify = false, enableMarcoPolo = true), 1_200L)

        val speechifySnap = policy.onForegroundPackageChanged(BridgePolicy.PKG_SPEECHIFY, 5_000L)
        policy.onExternalAudioActiveChanged(true, 5_200L)
        assertFalse(policy.evaluate(5_300L).shouldHoldBridge)
        assertEquals(WatchedApp.SPEECHIFY, speechifySnap.foregroundApp)

        val marcoSnap = policy.onForegroundPackageChanged(BridgePolicy.PKG_MARCO_POLO, 6_000L)
        assertTrue(marcoSnap.shouldHoldBridge)
        assertEquals(WatchedApp.MARCO_POLO, marcoSnap.activeApp)
    }

    @Test
    fun `manual release suppresses auto-hold only for current foreground visit`() {
        val policy = BridgePolicy()
        policy.onAndroidAutoConnectionChanged(true, 1_000L)
        policy.onForegroundPackageChanged(BridgePolicy.PKG_MARCO_POLO, 5_000L)
        policy.onExternalAudioActiveChanged(true, 5_200L)
        assertTrue(policy.evaluate(5_300L).shouldHoldBridge)

        val released = policy.setManualHold(false, 6_000L)
        assertFalse(released.shouldHoldBridge)

        policy.onExternalAudioActiveChanged(false, 6_500L)
        policy.onForegroundPackageChanged("com.google.android.apps.nexuslauncher", 7_000L)
        policy.onForegroundPackageChanged(BridgePolicy.PKG_MARCO_POLO, 9_000L)
        val reopenedPlaying = policy.onExternalAudioActiveChanged(true, 9_500L)
        assertTrue(reopenedPlaying.shouldHoldBridge)
    }

    @Test
    fun `yields immediately to cellular phone call and resumes afterward`() {
        val policy = BridgePolicy()
        policy.onAndroidAutoConnectionChanged(true, 1_000L)
        policy.onForegroundPackageChanged(BridgePolicy.PKG_MARCO_POLO, 5_000L)
        policy.onExternalAudioActiveChanged(true, 5_500L)

        val ringing = policy.onAudioModeChanged(BridgePolicy.AUDIO_MODE_RINGTONE, 6_000L)
        assertFalse(ringing.shouldHoldBridge)
        assertFalse(ringing.shouldEngageBtCommRoute)
        assertTrue(ringing.yieldingToPhoneCall)

        val inCall = policy.onAudioModeChanged(BridgePolicy.AUDIO_MODE_IN_CALL, 8_000L)
        assertFalse(inCall.shouldHoldBridge)

        val callEnded = policy.onAudioModeChanged(BridgePolicy.AUDIO_MODE_NORMAL, 20_000L)
        assertTrue(callEnded.shouldHoldBridge)
        assertTrue(callEnded.shouldEngageBtCommRoute)
    }

    @Test
    fun `selects car HFP device over smartwatch and honors preferred identifier`() {
        val policy = BridgePolicy()
        val watch = CommDeviceCandidate(
            id = 10,
            type = CommDeviceCandidate.TYPE_BLUETOOTH_SCO,
            name = "Pixel Watch 2",
            address = "AA:BB:CC:11:22:33"
        )
        val speaker = CommDeviceCandidate(
            id = 2,
            type = CommDeviceCandidate.TYPE_BUILTIN_SPEAKER,
            name = "Phone Speaker"
        )
        val ioniq = CommDeviceCandidate(
            id = 25,
            type = CommDeviceCandidate.TYPE_BLUETOOTH_SCO,
            name = "IONIQ 5",
            address = "11:22:33:44:55:66"
        )

        val chosen = policy.selectTargetCommDevice(listOf(speaker, watch, ioniq))
        assertNotNull(chosen)
        assertEquals(25, chosen?.id)

        policy.updateConfig(BridgeConfig(preferredBtIdentifier = "Watch"), 1_000L)
        val explicit = policy.selectTargetCommDevice(listOf(speaker, watch, ioniq))
        assertEquals(10, explicit?.id)

        assertNull(policy.selectTargetCommDevice(listOf(speaker)))
    }

    @Test
    fun `ON_FOREGROUND timing opens BT route immediately after AA settle and auto-releases if left idle on mount`() {
        val policy = BridgePolicy()
        policy.updateConfig(
            BridgeConfig(
                routingMode = RoutingMode.SMART_AUTO,
                scoTiming = ScoTiming.ON_FOREGROUND,
                idleForegroundTimeoutMs = 45_000L
            ),
            500L
        )
        policy.onAndroidAutoConnectionChanged(true, 1_000L)

        val opened = policy.onForegroundPackageChanged(BridgePolicy.PKG_MARCO_POLO, 5_000L)
        assertTrue(opened.shouldHoldBridge)
        assertTrue(opened.shouldEngageBtCommRoute)
        assertFalse(opened.shouldPlaySilentMediaKeepalive)

        // Sitting idle on dash mount for >45s without playing a video -> auto-releases!
        val idleExpired = policy.evaluate(50_100L)
        assertFalse(idleExpired.shouldHoldBridge)
        assertFalse(idleExpired.shouldEngageBtCommRoute)

        // Playing a video later immediately re-engages
        val playing = policy.onExternalAudioActiveChanged(true, 55_000L)
        assertTrue(playing.shouldHoldBridge)
        assertTrue(playing.shouldEngageBtCommRoute)
    }

    @Test
    fun `bridges Marco Polo 0_605_0 USAGE_MEDIA CONTENT_SPEECH playback and CAMCORDER recording while keeping Speechify AA passive`() {
        val policy = BridgePolicy()
        policy.onAndroidAutoConnectionChanged(true, 1_000L)

        // Spotify / Chrome playing USAGE_MEDIA + CONTENT_UNKNOWN before Marco Polo opens -> stays idle
        val spotifyStream = ActivePlaybackStream(
            usage = ActivePlaybackStream.USAGE_MEDIA,
            contentType = ActivePlaybackStream.CONTENT_TYPE_UNKNOWN
        )
        val idleWithSpotify = policy.onAudioActivityChanged(listOf(spotifyStream), emptyList(), 4_500L)
        assertFalse(idleWithSpotify.shouldHoldBridge)

        // User opens Marco Polo while Spotify is still playing -> stays passive until a Polo plays!
        val mpOpened = policy.onForegroundPackageChanged(BridgePolicy.PKG_MARCO_POLO, 5_000L)
        assertFalse(mpOpened.shouldHoldBridge)
        assertFalse(policy.onAudioActivityChanged(listOf(spotifyStream), emptyList(), 5_100L).shouldHoldBridge)

        // User taps a Marco Polo video message ({USAGE_MEDIA, CONTENT_TYPE_SPEECH}) -> immediately bridges!
        val mpStream = ActivePlaybackStream(
            usage = ActivePlaybackStream.USAGE_MEDIA,
            contentType = ActivePlaybackStream.CONTENT_TYPE_SPEECH
        )
        val mpPlaying = policy.onAudioActivityChanged(listOf(mpStream), emptyList(), 6_000L)
        assertTrue(mpPlaying.shouldHoldBridge)
        assertTrue(mpPlaying.shouldEngageBtCommRoute)
        assertTrue(policy.isWatchedAppMediaStreamActive())
        assertFalse(policy.hasConcurrentOtherMediaPlayback())
        assertEquals(WatchedApp.MARCO_POLO, mpPlaying.activeApp)

        // User transitions straight into recording a Marco Polo reply (CAMCORDER) for 25s ->
        // keeps Car Bluetooth route & AA music hold alive past the 10s inter-clip timeout!
        val camcorder = ActiveRecordingStream(audioSource = ActiveRecordingStream.SOURCE_CAMCORDER)
        val recordingStart = policy.onAudioActivityChanged(emptyList(), listOf(camcorder), 12_000L)
        assertTrue(recordingStart.shouldHoldBridge)
        assertTrue(recordingStart.shouldEngageBtCommRoute)
        assertFalse(policy.isWatchedAppMediaStreamActive())

        val stillRecordingAt25s = policy.evaluate(35_000L)
        assertTrue(stillRecordingAt25s.shouldHoldBridge)
        assertTrue(stillRecordingAt25s.shouldEngageBtCommRoute)

        // Recording stops and user swipes Home -> releases cleanly after 2s exitGraceMs
        policy.onAudioActivityChanged(emptyList(), emptyList(), 36_000L)
        policy.onForegroundPackageChanged("com.google.android.apps.nexuslauncher", 36_500L)
        val afterHome = policy.evaluate(38_600L)
        assertFalse(afterHome.shouldHoldBridge)

        // User opens Speechify and plays Speechify AA ({USAGE_MEDIA, CONTENT_TYPE_SPEECH}) ->
        // MUST stay completely passive so Speechify streams natively over Android Auto Wi-Fi!
        policy.onForegroundPackageChanged(BridgePolicy.PKG_SPEECHIFY, 40_000L)
        val speechifyNative = policy.onAudioActivityChanged(listOf(mpStream), emptyList(), 41_000L)
        assertFalse(speechifyNative.shouldHoldBridge)
        assertFalse(speechifyNative.shouldEngageBtCommRoute)
        assertEquals("Speechify playing natively via Android Auto", speechifyNative.reason)
    }

    @Test
    fun `opening Marco Polo while Speechify AA CONTENT_SPEECH is already playing does not hijack until Marco Polo starts its clip`() {
        val policy = BridgePolicy()
        policy.onAndroidAutoConnectionChanged(true, 1_000L)

        val speechifyStream = ActivePlaybackStream(
            usage = ActivePlaybackStream.USAGE_MEDIA,
            contentType = ActivePlaybackStream.CONTENT_TYPE_SPEECH
        )
        // Speechify AA is already playing in background before Marco Polo opens
        policy.onAudioActivityChanged(listOf(speechifyStream), emptyList(), 4_500L)

        // User opens Marco Polo just to read text chat -> baseline=1 protects Speechify AA!
        val mpOpen = policy.onForegroundPackageChanged(BridgePolicy.PKG_MARCO_POLO, 5_000L)
        assertFalse(mpOpen.shouldHoldBridge)
        val readingChat = policy.onAudioActivityChanged(listOf(speechifyStream), emptyList(), 5_500L)
        assertFalse(readingChat.shouldHoldBridge)

        // User taps a Marco Polo clip -> brief overlap (2 streams) or stop-then-start (0 -> 1) engages bridge!
        val overlap = policy.onAudioActivityChanged(listOf(speechifyStream, speechifyStream), emptyList(), 7_000L)
        assertTrue(overlap.shouldHoldBridge)
        assertTrue(overlap.shouldEngageBtCommRoute)

        // Speechify pauses 40ms later leaving only Marco Polo's 1 stream -> bridge stays engaged!
        val soloPolo = policy.onAudioActivityChanged(listOf(speechifyStream), emptyList(), 7_040L)
        assertTrue(soloPolo.shouldHoldBridge)
        assertTrue(soloPolo.shouldEngageBtCommRoute)
    }

    @Test
    fun `Android Auto player card Pause drops BT HFP while keeping card live, and Play re-opens BT HFP`() {
        val policy = BridgePolicy()
        policy.onAndroidAutoConnectionChanged(true, 1_000L)
        policy.onForegroundPackageChanged(BridgePolicy.PKG_MARCO_POLO, 5_000L)
        val playing = policy.onExternalAudioActiveChanged(true, 6_000L)
        assertTrue(playing.shouldHoldBridge)
        assertTrue(playing.shouldEngageBtCommRoute)
        assertFalse(playing.carCardPaused)

        // Driver taps Pause on the Android Auto player card -> pauses Marco Polo stream,
        // keeps AA card visible in STATE_PAUSED (shouldHoldBridge=true, carCardPaused=true),
        // and drops Car Bluetooth HFP call mode (shouldEngageBtCommRoute=false)!
        val paused = policy.setCarCardPaused(true, 9_000L)
        policy.onExternalAudioActiveChanged(false, 9_050L)
        val pausedAfterStreamStops = policy.evaluate(9_100L)
        assertTrue(paused.carCardPaused)
        assertTrue(pausedAfterStreamStops.shouldHoldBridge)
        assertTrue(pausedAfterStreamStops.carCardPaused)
        assertFalse(pausedAfterStreamStops.shouldEngageBtCommRoute)
        assertFalse(pausedAfterStreamStops.shouldPlaySilentMediaKeepalive)
        assertEquals(WatchedApp.MARCO_POLO, pausedAfterStreamStops.activeApp)

        // Still paused 25s later (past normal 10s inter-clip timeout)
        val stillPaused25s = policy.evaluate(34_000L)
        assertTrue(stillPaused25s.shouldHoldBridge)
        assertTrue(stillPaused25s.carCardPaused)
        assertFalse(stillPaused25s.shouldEngageBtCommRoute)

        // Driver taps Play on the Android Auto player card -> immediately re-opens BT HFP route
        // for 3.5s warm window while Marco Polo resumes playback!
        val resumed = policy.setCarCardPaused(false, 35_000L)
        assertTrue(resumed.shouldHoldBridge)
        assertFalse(resumed.carCardPaused)
        assertTrue(resumed.shouldEngageBtCommRoute)
        assertEquals(WatchedApp.MARCO_POLO, resumed.activeApp)
    }

    @Test
    fun `carCardPaused clears automatically on phone resume, Home or lockscreen exit, manual release, or Spotify focus claim`() {
        val policy = BridgePolicy()
        policy.onAndroidAutoConnectionChanged(true, 1_000L)
        policy.onForegroundPackageChanged(BridgePolicy.PKG_MARCO_POLO, 5_000L)
        policy.onExternalAudioActiveChanged(true, 6_000L)

        // 1. Resuming playback directly on the phone clears carCardPaused and re-engages BT HFP
        policy.setCarCardPaused(true, 8_000L)
        policy.onExternalAudioActiveChanged(false, 8_040L)
        assertTrue(policy.isCarCardPaused())
        val phoneResumed = policy.onExternalAudioActiveChanged(true, 12_000L)
        assertFalse(phoneResumed.carCardPaused)
        assertTrue(phoneResumed.shouldHoldBridge)
        assertTrue(phoneResumed.shouldEngageBtCommRoute)

        // 2. Swiping Home while paused exits cleanly after 2s exitGraceMs
        policy.setCarCardPaused(true, 14_000L)
        policy.onExternalAudioActiveChanged(false, 14_040L)
        val swipedHome = policy.onForegroundPackageChanged("com.google.android.apps.nexuslauncher", 15_000L)
        assertFalse(swipedHome.carCardPaused)
        assertEquals(2_000L, swipedHome.graceRemainingMs)
        assertFalse(policy.evaluate(17_100L).shouldHoldBridge)

        // 3. Pressing Play on Spotify while paused yields immediately
        policy.onForegroundPackageChanged(BridgePolicy.PKG_MARCO_POLO, 20_000L)
        policy.onExternalAudioActiveChanged(true, 20_500L)
        policy.setCarCardPaused(true, 22_000L)
        policy.onExternalAudioActiveChanged(false, 22_050L)
        val yieldedToSpotify = policy.onMediaAudioFocusLost(25_000L)
        assertFalse(yieldedToSpotify.carCardPaused)
        assertFalse(yieldedToSpotify.shouldHoldBridge)
        assertFalse(yieldedToSpotify.shouldEngageBtCommRoute)
    }

    @Test
    fun `shouldAcceptCarCardPlay blocks Gearhead automatic startup onPlay within 8s when idle but accepts genuine Play taps`() {
        val policy = BridgePolicy()
        policy.onAndroidAutoConnectionChanged(true, 10_000L)

        // Automatic startup onPlay() from Gearhead at +1s and +7.5s with no watched app open -> rejected!
        assertFalse(policy.shouldAcceptCarCardPlay(11_000L))
        assertFalse(policy.shouldAcceptCarCardPlay(17_500L))

        // After 8s startup window -> accepted (enables Manual Hold if explicitly requested)
        assertTrue(policy.shouldAcceptCarCardPlay(18_000L))

        // Even within 8s of AA connection, if Marco Polo is open or paused on the car card -> accepted!
        val policyWithMp = BridgePolicy()
        policyWithMp.onAndroidAutoConnectionChanged(true, 20_000L)
        policyWithMp.onForegroundPackageChanged(BridgePolicy.PKG_MARCO_POLO, 22_000L)
        assertTrue(policyWithMp.shouldAcceptCarCardPlay(22_500L))
    }

    @Test
    fun `carCardPaused stays paused while Marco Polo chat-screen CAMCORDER recording remains open and clears when phone playback resumes`() {
        val policy = BridgePolicy()
        policy.onAndroidAutoConnectionChanged(true, 1_000L)
        policy.onForegroundPackageChanged(BridgePolicy.PKG_MARCO_POLO, 5_000L)

        val mpStream = ActivePlaybackStream(
            usage = ActivePlaybackStream.USAGE_MEDIA,
            contentType = ActivePlaybackStream.CONTENT_TYPE_SPEECH
        )
        val chatCamcorder = ActiveRecordingStream(
            audioSource = ActiveRecordingStream.SOURCE_CAMCORDER
        )

        // Marco Polo chat thread has CAMCORDER open continuously while playing a video clip
        val playing = policy.onAudioActivityChanged(
            playbacks = listOf(mpStream),
            recordings = listOf(chatCamcorder),
            nowMs = 6_000L
        )
        assertTrue(playing.shouldHoldBridge)
        assertTrue(playing.shouldEngageBtCommRoute)
        assertTrue(policy.isPlaybackStreamActive())

        // Driver taps Pause on the Android Auto notification card
        val pausedImmediate = policy.setCarCardPaused(true, 9_000L)
        assertTrue(pausedImmediate.carCardPaused)
        assertFalse(pausedImmediate.shouldEngageBtCommRoute)

        // 50ms later, Marco Polo's video player pauses (playbacks = empty), while chat-screen
        // CAMCORDER recording stays open -> MUST remain paused with BT HFP disengaged!
        val afterPlayerStops = policy.onAudioActivityChanged(
            playbacks = emptyList(),
            recordings = listOf(chatCamcorder),
            nowMs = 9_050L
        )
        assertTrue(afterPlayerStops.shouldHoldBridge)
        assertTrue(afterPlayerStops.carCardPaused)
        assertFalse(afterPlayerStops.shouldEngageBtCommRoute)
        assertFalse(policy.isPlaybackStreamActive())
        assertTrue(policy.isExternalAudioPlaying())

        // Subsequent recording callback while still paused also preserves carCardPaused
        val stillPaused = policy.onAudioActivityChanged(
            playbacks = emptyList(),
            recordings = listOf(chatCamcorder),
            nowMs = 15_000L
        )
        assertTrue(stillPaused.carCardPaused)
        assertFalse(stillPaused.shouldEngageBtCommRoute)

        // User taps Play directly on the phone -> playback stream resumes, automatically clearing
        // carCardPaused and re-engaging Car Bluetooth HFP!
        val resumedOnPhone = policy.onAudioActivityChanged(
            playbacks = listOf(mpStream),
            recordings = listOf(chatCamcorder),
            nowMs = 18_000L
        )
        assertFalse(resumedOnPhone.carCardPaused)
        assertTrue(resumedOnPhone.shouldHoldBridge)
        assertTrue(resumedOnPhone.shouldEngageBtCommRoute)
        assertTrue(policy.isPlaybackStreamActive())
    }
}
