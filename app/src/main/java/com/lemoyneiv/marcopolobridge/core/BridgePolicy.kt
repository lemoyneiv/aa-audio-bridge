package com.lemoyneiv.marcopolobridge.core

import java.util.Locale

/**
 * Pure Kotlin policy & state machine deciding when to hold Android Auto media focus,
 * when to route speech/communication audio to the car's Bluetooth hands-free channel,
 * and how the Android Auto player card Play/Pause/Release controls interact with Marco Polo.
 *
 * Free of Android framework imports so all foreground transitions, transient overlays,
 * lockscreen suppression, sequential video switches, car-screen Play/Pause, background TTS
 * continuity, cellular call yields, and speakerphone anti-hijack sliding windows are
 * deterministically unit-tested on the host JVM.
 */
class BridgePolicy {
    companion object {
        const val PKG_MARCO_POLO = "co.happybits.marcopolo"
        const val PKG_SPEECHIFY = "com.cliffweitzman.speechify2"

        // Mirrors android.media.AudioManager mode constants
        const val AUDIO_MODE_NORMAL = 0
        const val AUDIO_MODE_RINGTONE = 1
        const val AUDIO_MODE_IN_CALL = 2
        const val AUDIO_MODE_IN_COMMUNICATION = 3

        const val MAX_REASSERTIONS_IN_WINDOW = 8
        const val REASSERT_WINDOW_MS = 4_000L
        const val MIN_REASSERT_GAP_MS = 120L

        const val CAR_CARD_PAUSE_TIMEOUT_MS = 180_000L
        const val CAR_CARD_RESUME_WARM_MS = 3_500L
        const val AA_STARTUP_AUTORESUME_GUARD_MS = 8_000L

        private val TRANSIENT_OVERLAY_PREFIXES = listOf(
            "com.android.systemui",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.google.android.inputmethod",
            "com.samsung.android.honeyboard",
            "com.touchtype.swiftkey",
            "com.android.inputmethod"
        )

        fun isTransientOverlay(packageName: String?): Boolean {
            if (packageName.isNullOrBlank()) return true
            val lower = packageName.lowercase(Locale.US)
            if (TRANSIENT_OVERLAY_PREFIXES.any { lower.startsWith(it) }) return true
            if (lower.contains("inputmethod") || lower.contains(".keyboard")) return true
            return false
        }
    }

    private var config: BridgeConfig = BridgeConfig()
    private var foregroundApp: WatchedApp? = null
    private var foregroundEnteredAtMs: Long = 0L
    private var backgroundLatchedApp: WatchedApp? = null
    private var graceApp: WatchedApp? = null
    private var manualHoldActive: Boolean = false
    private var carCardPaused: Boolean = false
    private var carCardPausedUntilMs: Long = 0L
    private var carCardPausedApp: WatchedApp? = null
    private var suppressedForCurrentVisit: Boolean = false
    private var suppressedUntilPlayback: Boolean = false
    private var aaConnected: Boolean = false
    private var aaConnectedAtMs: Long = 0L
    /** True strictly when the phone screen is interactive AND unlocked (not on Keyguard). */
    private var screenInteractive: Boolean = true
    private var externalAudioPlaying: Boolean = false
    private var playbackStreamActive: Boolean = false
    private var awaitingPausePlaybackStop: Boolean = false
    private var watchedAppMediaStreamActive: Boolean = false
    private var concurrentOtherMediaActive: Boolean = false
    private var lastKnownPlaybacks: List<ActivePlaybackStream> = emptyList()
    private var lastKnownRecordings: List<ActiveRecordingStream> = emptyList()
    private var baselineMarcoPoloMediaCount: Int = 0
    private var audioMode: Int = AUDIO_MODE_NORMAL
    private var exitGraceUntilMs: Long = 0L
    private var scoHoldUntilMs: Long = 0L

    private val reassertionTimestamps = ArrayDeque<Long>()

    private fun clearCarCardPause() {
        carCardPaused = false
        carCardPausedUntilMs = 0L
        carCardPausedApp = null
        awaitingPausePlaybackStop = false
    }

    @Synchronized
    fun updateConfig(newConfig: BridgeConfig, nowMs: Long): PolicySnapshot {
        config = newConfig
        val bg = backgroundLatchedApp
        if (bg != null && (!newConfig.keepPlayingInBackground || !newConfig.isAppEnabled(bg))) {
            backgroundLatchedApp = null
        }
        val ga = graceApp
        if (ga != null && !newConfig.isAppEnabled(ga)) {
            graceApp = null
            exitGraceUntilMs = 0L
            scoHoldUntilMs = 0L
        }
        val pausedApp = carCardPausedApp
        if (pausedApp != null && !newConfig.isAppEnabled(pausedApp)) {
            clearCarCardPause()
        }
        return evaluate(nowMs)
    }

    @Synchronized
    fun onAndroidAutoConnectionChanged(connected: Boolean, nowMs: Long): PolicySnapshot {
        val wasConnected = aaConnected
        aaConnected = connected
        if (connected && !wasConnected) {
            aaConnectedAtMs = nowMs
            // If the phone is locked or screen-off in the driver's pocket when Android Auto
            // connects, discard any stale foreground app left behind from earlier at home.
            if (!screenInteractive && !externalAudioPlaying) {
                foregroundApp = null
                foregroundEnteredAtMs = 0L
                backgroundLatchedApp = null
                graceApp = null
                exitGraceUntilMs = 0L
                scoHoldUntilMs = 0L
                baselineMarcoPoloMediaCount = 0
                clearCarCardPause()
            }
        } else if (!connected) {
            aaConnectedAtMs = 0L
            scoHoldUntilMs = 0L
            clearCarCardPause()
            if (wasConnected) {
                // End of Android Auto session -> never carry Manual Hold into next car start
                manualHoldActive = false
            }
            if (config.onlyWhenAndroidAutoConnected && !manualHoldActive) {
                backgroundLatchedApp = null
                graceApp = null
                exitGraceUntilMs = 0L
            }
        }
        return evaluate(nowMs)
    }

    /**
     * @param interactive true strictly when the display is on AND Keyguard lockscreen is dismissed.
     */
    @Synchronized
    fun onScreenInteractiveChanged(interactive: Boolean, nowMs: Long): PolicySnapshot {
        val wasHolding = computeAutoHold(nowMs) || carCardPaused
        val prevInteractive = screenInteractive
        screenInteractive = interactive
        val fg = foregroundApp
        if (!interactive && prevInteractive) {
            if (carCardPaused) {
                val pausedApp = carCardPausedApp ?: fg
                clearCarCardPause()
                if (pausedApp != null && config.exitGraceMs > 0L) {
                    graceApp = pausedApp
                    exitGraceUntilMs = nowMs + config.exitGraceMs
                }
            }
            if (fg != null) {
                if (externalAudioPlaying) {
                    // Active Polo or non-AA TTS continues seamlessly with the screen locked
                    if (config.keepPlayingInBackground) {
                        graceApp = fg
                    }
                } else if (wasHolding) {
                    // Shorten any remaining 10s inter-clip hold to quick exitGraceMs (2s) on lock
                    val quickExpiry = nowMs + config.exitGraceMs
                    graceApp = fg
                    exitGraceUntilMs = if (exitGraceUntilMs > 0L) {
                        minOf(exitGraceUntilMs, quickExpiry)
                    } else {
                        quickExpiry
                    }
                    if (scoHoldUntilMs > quickExpiry) {
                        scoHoldUntilMs = quickExpiry
                    }
                } else {
                    // Phone locked while watched app was sitting idle -> clear stale foreground state
                    foregroundApp = null
                    foregroundEnteredAtMs = 0L
                    baselineMarcoPoloMediaCount = 0
                }
            }
        } else if (interactive && !prevInteractive && fg != null) {
            foregroundEnteredAtMs = nowMs
        }
        return evaluate(nowMs)
    }

    @Synchronized
    fun onForegroundPackageChanged(packageName: String?, nowMs: Long): PolicySnapshot {
        if (isTransientOverlay(packageName)) {
            return evaluate(nowMs)
        }
        val matchedApp = WatchedApp.fromPackage(packageName)
        if (matchedApp != null) {
            if (foregroundApp != matchedApp) {
                val alreadyBridgingMatched =
                    backgroundLatchedApp == matchedApp ||
                        carCardPausedApp == matchedApp ||
                        (graceApp == matchedApp && nowMs < exitGraceUntilMs)
                if (!matchedApp.usesNativeAaMedia && !alreadyBridgingMatched) {
                    // Snapshot any pre-existing USAGE_MEDIA speech stream (e.g. Speechify AA or
                    // an audiobook already playing on Android Auto) so merely opening Marco Polo
                    // to read text chat never hijacks pre-existing AA speech playback.
                    baselineMarcoPoloMediaCount = countMarcoPoloEligibleMediaStreams(lastKnownPlaybacks)
                }
                if (carCardPaused && carCardPausedApp != matchedApp) {
                    clearCarCardPause()
                }
                foregroundApp = matchedApp
                foregroundEnteredAtMs = nowMs
                backgroundLatchedApp = null
                graceApp = null
                suppressedForCurrentVisit = false
                suppressedUntilPlayback = false
                exitGraceUntilMs = 0L
                resetReassertionBudget()
            }
        } else {
            val prevFg = foregroundApp
            val wasPausedOnCard = carCardPaused
            if (wasPausedOnCard) {
                clearCarCardPause()
            }
            if (prevFg != null) {
                val wasAutoHolding = computeAutoHold(nowMs) || wasPausedOnCard
                foregroundApp = null
                foregroundEnteredAtMs = 0L
                suppressedForCurrentVisit = false
                suppressedUntilPlayback = false
                resetReassertionBudget()
                if (wasAutoHolding) {
                    if (externalAudioPlaying && config.keepPlayingInBackground) {
                        // Non-AA speech/Polo stream is actively playing when the user swipes
                        // Home or switches to Maps -> latch in background until audio stops!
                        backgroundLatchedApp = prevFg
                        graceApp = prevFg
                        exitGraceUntilMs = 0L
                    } else if (config.exitGraceMs > 0L) {
                        backgroundLatchedApp = null
                        graceApp = prevFg
                        val quickExpiry = nowMs + config.exitGraceMs
                        exitGraceUntilMs = if (exitGraceUntilMs > 0L) {
                            minOf(exitGraceUntilMs, quickExpiry)
                        } else {
                            quickExpiry
                        }
                        if (scoHoldUntilMs > quickExpiry) {
                            scoHoldUntilMs = quickExpiry
                        }
                    } else {
                        backgroundLatchedApp = null
                        graceApp = null
                        exitGraceUntilMs = 0L
                        scoHoldUntilMs = 0L
                        baselineMarcoPoloMediaCount = 0
                    }
                } else {
                    backgroundLatchedApp = null
                    graceApp = null
                    exitGraceUntilMs = 0L
                    scoHoldUntilMs = 0L
                    baselineMarcoPoloMediaCount = 0
                }
            }
        }
        return evaluate(nowMs)
    }

    /**
     * Classifies active `AudioPlaybackConfiguration` and `AudioRecordingConfiguration` streams:
     * 1. `USAGE_VOICE_COMMUNICATION`, `USAGE_VOICE_COMMUNICATION_SIGNALLING`, and
     *    `USAGE_ASSISTANCE_ACCESSIBILITY` are never captured by Wireless Android Auto's Wi-Fi mix.
     * 2. Marco Polo (`0.605.0+`, `usesNativeAaMedia == false`) plays video messages on
     *    `USAGE_MEDIA` + `CONTENT_TYPE_SPEECH` (with `ALLOW_CAPTURE_BY_NONE`, which causes
     *    Android Auto's `TYPE_REMOTE_SUBMIX` to skip it and drop it onto `TYPE_BUILTIN_SPEAKER`,
     *    while AOSP `PlaybackActivityMonitor` anonymizes `mCapturePolicy` to `ALLOW_ALL(1)`).
     *    When `MODE_IN_COMMUNICATION` + `setCommunicationDevice(carBtSco)` is engaged, AOSP
     *    `Engine::remapStrategyFromContext` remaps `STRATEGY_MEDIA` -> `STRATEGY_PHONE`, routing
     *    Marco Polo's `USAGE_MEDIA` stream through Car Bluetooth HFP (`TYPE_BLUETOOTH_SCO`).
     * 3. Active Marco Polo video recording (`CAMCORDER` / `MIC` / `VOICE_COMMUNICATION`) holds
     *    the bridge open so Android Auto music stays paused and car hands-free mic remains stable
     *    for the entire recording.
     */
    @Synchronized
    fun onAudioActivityChanged(
        playbacks: List<ActivePlaybackStream>,
        recordings: List<ActiveRecordingStream>,
        nowMs: Long
    ): PolicySnapshot {
        pruneExpiredBackgroundState(nowMs)
        lastKnownPlaybacks = playbacks
        lastKnownRecordings = recordings

        val hasVoiceOrA11y = playbacks.any { stream ->
            !stream.isOwnSilentTrack && (
                stream.usage == ActivePlaybackStream.USAGE_VOICE_COMMUNICATION ||
                    stream.usage == ActivePlaybackStream.USAGE_VOICE_COMMUNICATION_SIGNALLING ||
                    stream.usage == ActivePlaybackStream.USAGE_ASSISTANCE_ACCESSIBILITY
                )
        }

        val nonNativeContextAllowed =
            screenInteractive || externalAudioPlaying || carCardPaused || backgroundLatchedApp != null || nowMs < exitGraceUntilMs
        val mpContextApp = if (nonNativeContextAllowed) {
            listOfNotNull(
                foregroundApp,
                backgroundLatchedApp,
                carCardPausedApp.takeIf { carCardPaused },
                graceApp.takeIf { nowMs < exitGraceUntilMs }
            ).firstOrNull { !it.usesNativeAaMedia && config.isAppEnabled(it) }
        } else {
            null
        }

        val mpMediaCount = countMarcoPoloEligibleMediaStreams(playbacks)
        if (mpMediaCount < baselineMarcoPoloMediaCount) {
            baselineMarcoPoloMediaCount = mpMediaCount
        }
        val hasMpMedia = mpContextApp != null && mpMediaCount > baselineMarcoPoloMediaCount
        if (hasMpMedia) {
            baselineMarcoPoloMediaCount = 0
        }

        val hasMpRecording = mpContextApp != null && recordings.any { rec ->
            !rec.isSilenced && isMarcoPoloRecordingSource(rec.audioSource)
        }

        watchedAppMediaStreamActive = hasMpMedia
        concurrentOtherMediaActive = playbacks.any { stream ->
            !stream.isOwnSilentTrack &&
                stream.usage == ActivePlaybackStream.USAGE_MEDIA &&
                stream.contentType != ActivePlaybackStream.CONTENT_TYPE_SPEECH &&
                stream.contentType != ActivePlaybackStream.CONTENT_TYPE_MOVIE
        }

        val hasPlayback = hasVoiceOrA11y || hasMpMedia
        return applyAudioActivityState(
            active = hasPlayback || hasMpRecording,
            playbackActive = hasPlayback,
            nowMs = nowMs
        )
    }

    private fun countMarcoPoloEligibleMediaStreams(playbacks: List<ActivePlaybackStream>): Int {
        return playbacks.count { stream ->
            !stream.isOwnSilentTrack &&
                stream.usage == ActivePlaybackStream.USAGE_MEDIA &&
                (stream.contentType == ActivePlaybackStream.CONTENT_TYPE_SPEECH ||
                    stream.contentType == ActivePlaybackStream.CONTENT_TYPE_MOVIE)
        }
    }

    private fun isMarcoPoloRecordingSource(source: Int): Boolean = when (source) {
        ActiveRecordingStream.SOURCE_DEFAULT,
        ActiveRecordingStream.SOURCE_MIC,
        ActiveRecordingStream.SOURCE_CAMCORDER,
        ActiveRecordingStream.SOURCE_VOICE_COMMUNICATION,
        ActiveRecordingStream.SOURCE_UNPROCESSED -> true
        else -> false
    }

    @Synchronized
    fun onExternalAudioActiveChanged(active: Boolean, nowMs: Long): PolicySnapshot {
        if (!active) {
            watchedAppMediaStreamActive = false
        }
        return applyAudioActivityState(active = active, playbackActive = active, nowMs = nowMs)
    }

    private fun applyAudioActivityState(
        active: Boolean,
        playbackActive: Boolean,
        nowMs: Long
    ): PolicySnapshot {
        val previouslyActive = externalAudioPlaying
        val previouslyPlaybackActive = playbackStreamActive
        externalAudioPlaying = active
        playbackStreamActive = playbackActive

        if (!playbackActive) {
            awaitingPausePlaybackStop = false
        }

        val phonePlaybackJustResumedWhilePaused =
            carCardPaused && playbackActive && !previouslyPlaybackActive && !awaitingPausePlaybackStop

        if (active) {
            if (phonePlaybackJustResumedWhilePaused) {
                // User tapped Play directly on the phone while paused from the car card ->
                // automatically clear car-card pause and re-engage Car Bluetooth!
                clearCarCardPause()
            }
            if (!carCardPaused) {
                suppressedUntilPlayback = false
                scoHoldUntilMs = 0L
                foregroundEnteredAtMs = nowMs
                if (!previouslyActive || (!previouslyPlaybackActive && playbackActive)) {
                    resetReassertionBudget()
                }
                if (backgroundLatchedApp != null || foregroundApp != null) {
                    exitGraceUntilMs = 0L
                }
            }
        } else if (previouslyActive) {
            if (carCardPaused) {
                // Stream just paused due to tapping Pause on the car card -> keep SCO off while paused
                scoHoldUntilMs = 0L
                exitGraceUntilMs = 0L
            } else {
                val fg = foregroundApp
                val bg = backgroundLatchedApp
                when {
                    fg != null && !fg.usesNativeAaMedia && screenInteractive && config.isAppEnabled(fg) -> {
                        // User just finished a Marco Polo clip while still inside Marco Polo on an
                        // unlocked screen: keep Car BT SCO & AA focus warm for marcoPoloClipHoldMs
                        // (10s) so tapping the next video has zero 1.23s Gen5W call-mute, then
                        // automatically release both if the user stops watching videos!
                        val holdMs = maxOf(config.playbackGapGraceMs, config.marcoPoloClipHoldMs)
                        graceApp = fg
                        exitGraceUntilMs = nowMs + holdMs
                        scoHoldUntilMs = nowMs + holdMs
                    }
                    bg != null && config.isAppEnabled(bg) -> {
                        graceApp = bg
                        exitGraceUntilMs = nowMs + config.playbackGapGraceMs
                        scoHoldUntilMs = nowMs + config.playbackGapGraceMs
                    }
                    fg != null && config.isAppEnabled(fg) -> {
                        graceApp = fg
                        exitGraceUntilMs = nowMs + config.playbackGapGraceMs
                        scoHoldUntilMs = nowMs + config.playbackGapGraceMs
                    }
                }
            }
        }
        return evaluate(nowMs)
    }

    /**
     * Pauses or resumes the active watched session from the Android Auto car controls.
     * While `paused == true`, `shouldHoldBridge` remains true (keeping the Marco Polo card live on
     * Android Auto with a `Resume` button and keeping background AA music paused), while
     * `shouldEngageBtCommRoute` drops to false so the car exits HFP call mode.
     */
    @Synchronized
    fun setCarCardPaused(paused: Boolean, nowMs: Long): PolicySnapshot {
        if (paused) {
            val snapBefore = evaluate(nowMs)
            val app = snapBefore.activeApp
                ?: foregroundApp?.takeIf { config.isAppEnabled(it) }
                ?: backgroundLatchedApp
                ?: graceApp
            carCardPaused = true
            carCardPausedUntilMs = nowMs + CAR_CARD_PAUSE_TIMEOUT_MS
            carCardPausedApp = app
            awaitingPausePlaybackStop = playbackStreamActive
            scoHoldUntilMs = 0L
            exitGraceUntilMs = 0L
        } else if (carCardPaused) {
            val resumedApp = carCardPausedApp ?: foregroundApp
            clearCarCardPause()
            suppressedForCurrentVisit = false
            suppressedUntilPlayback = false
            resetReassertionBudget()
            if (resumedApp != null) {
                graceApp = resumedApp
            }
            exitGraceUntilMs = maxOf(exitGraceUntilMs, nowMs + CAR_CARD_RESUME_WARM_MS)
            scoHoldUntilMs = maxOf(scoHoldUntilMs, nowMs + CAR_CARD_RESUME_WARM_MS)
        }
        return evaluate(nowMs)
    }

    @Synchronized
    fun isCarCardPaused(): Boolean = carCardPaused

    /**
     * Guards `onPlay()` against automatic startup media auto-resume (`t < 8s` after AA connect
     * when no watched app is open), while allowing genuine Play/Resume taps whenever a watched app
     * is open, paused, or after startup has completed.
     */
    @Synchronized
    fun shouldAcceptCarCardPlay(nowMs: Long): Boolean {
        pruneExpiredBackgroundState(nowMs)
        if (carCardPaused) return true
        if (foregroundApp != null || backgroundLatchedApp != null || nowMs < exitGraceUntilMs) {
            return true
        }
        if (!aaConnected) return true
        return (nowMs - aaConnectedAtMs) >= AA_STARTUP_AUTORESUME_GUARD_MS
    }

    /**
     * Called when another media app (e.g. user tapping Play on Spotify or Speechify on the
     * Android Auto screen) claims permanent `AUDIOFOCUS_GAIN`. Always yields cleanly — including
     * clearing Manual Hold, car-card pause, or inter-clip grace.
     */
    @Synchronized
    fun onMediaAudioFocusLost(nowMs: Long): PolicySnapshot {
        manualHoldActive = false
        clearCarCardPause()
        backgroundLatchedApp = null
        graceApp = null
        exitGraceUntilMs = 0L
        scoHoldUntilMs = 0L
        if (foregroundApp != null && !externalAudioPlaying) {
            suppressedUntilPlayback = true
        }
        return evaluate(nowMs)
    }

    @Synchronized
    fun isExternalAudioPlaying(): Boolean = externalAudioPlaying

    @Synchronized
    fun isPlaybackStreamActive(): Boolean = playbackStreamActive

    @Synchronized
    fun isWatchedAppMediaStreamActive(): Boolean = watchedAppMediaStreamActive

    @Synchronized
    fun hasConcurrentOtherMediaPlayback(): Boolean = concurrentOtherMediaActive

    @Synchronized
    fun onAudioModeChanged(newMode: Int, nowMs: Long): PolicySnapshot {
        audioMode = newMode
        return evaluate(nowMs)
    }

    @Synchronized
    fun setManualHold(enabled: Boolean, nowMs: Long): PolicySnapshot {
        manualHoldActive = enabled
        clearCarCardPause()
        if (enabled) {
            suppressedForCurrentVisit = false
            suppressedUntilPlayback = false
            resetReassertionBudget()
        } else {
            backgroundLatchedApp = null
            graceApp = null
            exitGraceUntilMs = 0L
            scoHoldUntilMs = 0L
            if (foregroundApp != null) {
                // User explicitly tapped Release while inside Marco Polo / Speechify ->
                // stay out of the way for the rest of this foreground visit.
                suppressedForCurrentVisit = true
            }
        }
        return evaluate(nowMs)
    }

    @Synchronized
    fun toggleManualHold(nowMs: Long): PolicySnapshot {
        val snap = evaluate(nowMs)
        val currentlyHoldingOrArmed = snap.shouldHoldBridge || manualHoldActive
        return setManualHold(!currentlyHoldingOrArmed, nowMs)
    }

    @Synchronized
    fun resetReassertionBudget() {
        reassertionTimestamps.clear()
    }

    /**
     * Selects the best Bluetooth communication device (e.g. Ioniq 5 HFP SCO or BLE Headset)
     * from AudioManager.getAvailableCommunicationDevices().
     */
    @Synchronized
    fun selectTargetCommDevice(candidates: List<CommDeviceCandidate>): CommDeviceCandidate? {
        val btDevices = candidates.filter { it.isBluetoothComm }
        if (btDevices.isEmpty()) return null

        val pref = config.preferredBtIdentifier.trim()
        if (pref.isNotEmpty()) {
            val exactAddr = btDevices.firstOrNull { it.address.equals(pref, ignoreCase = true) }
            if (exactAddr != null) return exactAddr
            val byName = btDevices.firstOrNull { it.name.contains(pref, ignoreCase = true) }
            if (byName != null) return byName
        }

        // Prefer classic car HFP SCO (non-watch) over smartwatches, then BLE headsets, then any BT comm
        return btDevices.sortedWith(
            compareBy<CommDeviceCandidate> { isLikelyWatch(it.name) }
                .thenBy { deviceTypePriority(it.type) }
        ).firstOrNull()
    }

    private fun isLikelyWatch(name: String): Boolean {
        val lower = name.lowercase(Locale.US)
        return lower.contains("watch") || lower.contains("fitbit") || lower.contains("garmin")
    }

    private fun deviceTypePriority(type: Int): Int = when (type) {
        CommDeviceCandidate.TYPE_BLUETOOTH_SCO -> 0
        CommDeviceCandidate.TYPE_BLE_HEADSET -> 1
        CommDeviceCandidate.TYPE_BLE_SPEAKER -> 2
        else -> 3
    }

    /**
     * Pure self-healing sliding-window check deciding whether to re-assert
     * `setMode(MODE_IN_COMMUNICATION)` + `setCommunicationDevice(targetBt)` after an app
     * switches back to speakerphone. Never latches permanently, so sequential Marco Polo
     * video switches continue routing to Car Bluetooth across any number of clips.
     */
    @Synchronized
    fun shouldReassertBtRoute(
        currentActiveDeviceId: Int?,
        targetDevice: CommDeviceCandidate?,
        nowMs: Long
    ): Boolean {
        val snap = evaluate(nowMs)
        if (!snap.shouldEngageBtCommRoute || targetDevice == null) return false
        if (currentActiveDeviceId == targetDevice.id) return false

        while (reassertionTimestamps.isNotEmpty() &&
            nowMs - reassertionTimestamps.first() > REASSERT_WINDOW_MS
        ) {
            reassertionTimestamps.removeFirst()
        }

        val lastAt = reassertionTimestamps.lastOrNull()
        if (lastAt != null && nowMs - lastAt < MIN_REASSERT_GAP_MS) {
            return false
        }

        if (reassertionTimestamps.size >= MAX_REASSERTIONS_IN_WINDOW) {
            return false
        }

        reassertionTimestamps.addLast(nowMs)
        return true
    }

    private fun pruneExpiredBackgroundState(nowMs: Long) {
        if (carCardPaused && carCardPausedUntilMs > 0L && nowMs >= carCardPausedUntilMs) {
            clearCarCardPause()
        }
        if (scoHoldUntilMs > 0L && nowMs >= scoHoldUntilMs) {
            scoHoldUntilMs = 0L
        }
        if (backgroundLatchedApp != null && !externalAudioPlaying && !carCardPaused && nowMs >= exitGraceUntilMs) {
            backgroundLatchedApp = null
        }
        if (exitGraceUntilMs > 0L && nowMs >= exitGraceUntilMs) {
            exitGraceUntilMs = 0L
            if (!screenInteractive && !externalAudioPlaying && !carCardPaused) {
                // Screen locked and grace finished -> clear stale foreground state too
                foregroundApp = null
                foregroundEnteredAtMs = 0L
            }
            if (foregroundApp == null && backgroundLatchedApp == null && !carCardPaused) {
                graceApp = null
            }
        }
    }

    private fun withinForegroundIdleWindow(nowMs: Long): Boolean {
        val limit = config.idleForegroundTimeoutMs
        if (limit <= 0L) return true
        return nowMs - foregroundEnteredAtMs < limit
    }

    private fun computeAutoHold(nowMs: Long): Boolean {
        pruneExpiredBackgroundState(nowMs)
        if (!config.autoDetectEnabled) return false
        if (suppressedForCurrentVisit) return false
        if (suppressedUntilPlayback && !externalAudioPlaying) return false
        if (config.onlyWhenAndroidAutoConnected && !aaConnected) return false

        val fg = foregroundApp
        if (fg != null && config.isAppEnabled(fg)) {
            if (externalAudioPlaying || nowMs < exitGraceUntilMs) {
                return true
            }
            if (!fg.usesNativeAaMedia &&
                config.scoTiming == ScoTiming.ON_FOREGROUND &&
                screenInteractive &&
                withinForegroundIdleWindow(nowMs)
            ) {
                return true
            }
        }

        val bg = backgroundLatchedApp
        if (bg != null && config.keepPlayingInBackground && config.isAppEnabled(bg)) {
            if (externalAudioPlaying || nowMs < exitGraceUntilMs) {
                return true
            }
        }

        return nowMs < exitGraceUntilMs
    }

    @Synchronized
    fun evaluate(nowMs: Long): PolicySnapshot {
        val inCall = audioMode == AUDIO_MODE_IN_CALL || audioMode == AUDIO_MODE_RINGTONE
        val autoHold = computeAutoHold(nowMs)
        val fg = foregroundApp?.takeIf { config.isAppEnabled(it) }
        val bg = backgroundLatchedApp?.takeIf { config.isAppEnabled(it) }
        val exitGraceRemaining = maxOf(0L, exitGraceUntilMs - nowMs)
        val scoGraceRemaining = maxOf(0L, scoHoldUntilMs - nowMs)
        val pausedRemaining = if (carCardPaused) maxOf(0L, carCardPausedUntilMs - nowMs) else 0L
        val inGrace = exitGraceRemaining > 0L

        val manualAllowed = manualHoldActive && (!config.onlyWhenAndroidAutoConnected || aaConnected)
        val pausedAllowed = carCardPaused && pausedRemaining > 0L && (!config.onlyWhenAndroidAutoConnected || aaConnected)
        val rawWantHold = !inCall && (manualAllowed || autoHold || pausedAllowed)

        val settleRemaining = if (rawWantHold && config.onlyWhenAndroidAutoConnected && aaConnected) {
            maxOf(0L, (aaConnectedAtMs + config.aaConnectSettleMs) - nowMs)
        } else {
            0L
        }
        val shouldHold = rawWantHold && settleRemaining == 0L
        val activeCarPause = shouldHold && pausedAllowed

        val idleFgRemaining = if (
            shouldHold &&
            !manualAllowed &&
            !activeCarPause &&
            fg != null &&
            !fg.usesNativeAaMedia &&
            config.scoTiming == ScoTiming.ON_FOREGROUND &&
            screenInteractive &&
            !externalAudioPlaying &&
            exitGraceRemaining == 0L &&
            config.idleForegroundTimeoutMs > 0L
        ) {
            maxOf(0L, (foregroundEnteredAtMs + config.idleForegroundTimeoutMs) - nowMs)
        } else {
            0L
        }

        val activeApp = when {
            !shouldHold -> null
            activeCarPause -> carCardPausedApp ?: fg ?: bg ?: graceApp
            fg != null -> fg
            bg != null -> bg
            inGrace -> graceApp
            else -> null
        }

        val fgImmediateSco = config.scoTiming == ScoTiming.ON_FOREGROUND &&
            fg != null && !fg.usesNativeAaMedia
        val scoActiveOrGrace = externalAudioPlaying || scoGraceRemaining > 0L

        val shouldBtComm = shouldHold &&
            !activeCarPause &&
            config.routingMode == RoutingMode.SMART_AUTO &&
            (manualAllowed || fgImmediateSco || scoActiveOrGrace)

        val shouldSilentMedia = shouldHold &&
            !activeCarPause &&
            (config.routingMode == RoutingMode.AA_MEDIA_HOLD_ONLY || !shouldBtComm)

        val nextTimerMs = listOf(exitGraceRemaining, scoGraceRemaining, settleRemaining, idleFgRemaining, pausedRemaining)
            .filter { it > 0L }
            .minOrNull() ?: 0L

        val appLabel = activeApp?.displayName ?: foregroundApp?.displayName ?: "App"
        val reason = when {
            inCall -> "Paused for cellular phone call"
            manualHoldActive && !manualAllowed ->
                "Waiting for Android Auto before holding audio"
            rawWantHold && settleRemaining > 0L && manualAllowed ->
                "Manual hold armed — finishing Android Auto startup"
            rawWantHold && settleRemaining > 0L ->
                "$appLabel ready — finishing Android Auto startup"
            activeCarPause ->
                "$appLabel paused — tap Play on car screen to resume"
            manualAllowed -> "Manual hold active"
            autoHold && bg != null && externalAudioPlaying ->
                "${bg.displayName} playing in background"
            autoHold && bg != null && inGrace ->
                "Holding briefly for ${bg.displayName}"
            autoHold && fg == null && inGrace ->
                "Holding briefly after leaving ${graceApp?.displayName ?: "app"}"
            autoHold && !screenInteractive && externalAudioPlaying ->
                "$appLabel playing with screen off"
            autoHold && inGrace && !screenInteractive ->
                "Holding briefly after $appLabel finished"
            autoHold && inGrace && !externalAudioPlaying ->
                "Ready for next $appLabel clip (${(exitGraceRemaining + 999L) / 1000L}s)"
            autoHold && shouldBtComm ->
                "$appLabel voice audio routed to car"
            autoHold ->
                "$appLabel open (holding car audio)"
            fg != null && fg.usesNativeAaMedia && aaConnected ->
                "${fg.displayName} playing natively via Android Auto"
            fg != null && aaConnected && screenInteractive ->
                "${fg.displayName} open (waiting for voice playback)"
            foregroundApp != null && !config.isAppEnabled(foregroundApp!!) ->
                "${foregroundApp!!.displayName} open (auto-detect off for this app)"
            foregroundApp != null && suppressedForCurrentVisit ->
                "Released manually for current $appLabel session"
            foregroundApp != null && suppressedUntilPlayback ->
                "$appLabel open (yielded to Android Auto media)"
            foregroundApp != null && config.onlyWhenAndroidAutoConnected && !aaConnected ->
                "$appLabel open (waiting for Android Auto)"
            aaConnected -> "Armed — Android Auto connected"
            else -> "Idle"
        }

        return PolicySnapshot(
            shouldHoldBridge = shouldHold,
            shouldEngageBtCommRoute = shouldBtComm,
            shouldPlaySilentMediaKeepalive = shouldSilentMedia,
            activeApp = activeApp,
            foregroundApp = foregroundApp,
            backgroundLatchedApp = backgroundLatchedApp,
            manualHold = manualHoldActive,
            inExitGrace = inGrace,
            graceRemainingMs = nextTimerMs,
            yieldingToPhoneCall = inCall,
            reason = reason,
            carCardPaused = activeCarPause
        )
    }

    @Synchronized
    fun debugStateSummary(nowMs: Long): String {
        val recentReasserts = reassertionTimestamps.count { nowMs - it <= REASSERT_WINDOW_MS }
        val settleRem = if (aaConnectedAtMs > 0L) maxOf(0L, (aaConnectedAtMs + config.aaConnectSettleMs) - nowMs) else 0L
        val scoRem = maxOf(0L, scoHoldUntilMs - nowMs)
        val exitRem = maxOf(0L, exitGraceUntilMs - nowMs)
        return "aaConnected=$aaConnected(settleRem=${settleRem}ms), screenUnlocked=$screenInteractive, " +
            "extAudioPlaying=$externalAudioPlaying(playStream=$playbackStreamActive, mpMedia=$watchedAppMediaStreamActive, baselineSpeech=$baselineMarcoPoloMediaCount), " +
            "carCardPaused=$carCardPaused, audioMode=${DiagnosticFormat.audioModeName(audioMode)}, " +
            "suppressedVisit=$suppressedForCurrentVisit, suppressedUntilPlay=$suppressedUntilPlayback, " +
            "reassertsInWindow=$recentReasserts/$MAX_REASSERTIONS_IN_WINDOW, " +
            "scoGraceRem=${scoRem}ms, exitGraceRem=${exitRem}ms"
    }
}
