package com.lemoyneiv.marcopolobridge.core

enum class WatchedApp(
    val displayName: String,
    val primaryPackage: String,
    val packageNames: Set<String>,
    /**
     * True when the app exposes its own native Android Auto MediaSession / USAGE_MEDIA playback
     * (e.g. Speechify's AA player), so Car Audio Bridge must stay passive unless a non-AA
     * voice/accessibility stream (USAGE_VOICE_COMMUNICATION / USAGE_ASSISTANCE_ACCESSIBILITY) plays.
     */
    val usesNativeAaMedia: Boolean
) {
    MARCO_POLO(
        displayName = "Marco Polo",
        primaryPackage = "co.happybits.marcopolo",
        packageNames = setOf("co.happybits.marcopolo"),
        usesNativeAaMedia = false
    ),
    SPEECHIFY(
        displayName = "Speechify",
        primaryPackage = "com.cliffweitzman.speechify2",
        packageNames = setOf(
            "com.cliffweitzman.speechify2",
            "com.cliffweitzman.speechify"
        ),
        usesNativeAaMedia = true
    );

    companion object {
        fun fromPackage(packageName: String?): WatchedApp? {
            if (packageName.isNullOrBlank()) return null
            val trimmed = packageName.trim()
            return entries.firstOrNull { trimmed in it.packageNames }
        }
    }
}

enum class RoutingMode {
    /**
     * Pauses Android Auto media (holding transient AudioFocus) AND routes
     * Marco Polo / non-AA speech streams from the phone speaker to Car Bluetooth (HFP/BLE).
     */
    SMART_AUTO,

    /**
     * Pauses Android Auto media and holds AA's media audio channel with silent PCM,
     * without changing Bluetooth communication device routing.
     */
    AA_MEDIA_HOLD_ONLY
}

enum class ScoTiming {
    /** Opens car Bluetooth route as soon as Marco Polo enters the foreground. */
    ON_FOREGROUND,

    /** Opens car Bluetooth route only while non-AA voice/TTS audio is actively playing. */
    ON_AUDIO_PLAYBACK
}

data class BridgeConfig(
    val autoDetectEnabled: Boolean = true,
    val enableMarcoPolo: Boolean = true,
    val enableSpeechify: Boolean = true,
    val keepPlayingInBackground: Boolean = true,
    val onlyWhenAndroidAutoConnected: Boolean = true,
    val routingMode: RoutingMode = RoutingMode.SMART_AUTO,
    val scoTiming: ScoTiming = ScoTiming.ON_AUDIO_PLAYBACK,
    val resumeMediaOnExit: Boolean = true,
    val preferredBtIdentifier: String = "",
    val exitGraceMs: Long = 2_000L,
    val playbackGapGraceMs: Long = 2_500L,
    val marcoPoloClipHoldMs: Long = 10_000L,
    val idleForegroundTimeoutMs: Long = 45_000L,
    val aaConnectSettleMs: Long = 3_000L
) {
    fun isAppEnabled(app: WatchedApp): Boolean = when (app) {
        WatchedApp.MARCO_POLO -> enableMarcoPolo
        WatchedApp.SPEECHIFY -> enableSpeechify
    }
}

data class CommDeviceCandidate(
    val id: Int,
    val type: Int,
    val name: String,
    val address: String = ""
) {
    val isBluetoothComm: Boolean
        get() = type == TYPE_BLUETOOTH_SCO || type == TYPE_BLE_HEADSET || type == TYPE_BLE_SPEAKER

    companion object {
        // Mirrors android.media.AudioDeviceInfo constants for pure-JVM testability
        const val TYPE_BUILTIN_EARPIECE = 1
        const val TYPE_BUILTIN_SPEAKER = 2
        const val TYPE_BLUETOOTH_SCO = 7
        const val TYPE_BLUETOOTH_A2DP = 8
        const val TYPE_BLE_HEADSET = 26
        const val TYPE_BLE_SPEAKER = 27
    }
}

data class PolicySnapshot(
    val shouldHoldBridge: Boolean,
    val shouldEngageBtCommRoute: Boolean,
    val shouldPlaySilentMediaKeepalive: Boolean,
    val activeApp: WatchedApp?,
    val foregroundApp: WatchedApp?,
    val backgroundLatchedApp: WatchedApp?,
    val manualHold: Boolean,
    val inExitGrace: Boolean,
    val graceRemainingMs: Long,
    val yieldingToPhoneCall: Boolean,
    val reason: String,
    val carCardPaused: Boolean = false
) {
    val targetAppForeground: Boolean
        get() = foregroundApp != null
}

data class ActivePlaybackStream(
    val usage: Int,
    val contentType: Int,
    val isOwnSilentTrack: Boolean = false
) {
    companion object {
        // Mirrors android.media.AudioAttributes constants for pure-JVM testability
        const val USAGE_UNKNOWN = 0
        const val USAGE_MEDIA = 1
        const val USAGE_VOICE_COMMUNICATION = 2
        const val USAGE_VOICE_COMMUNICATION_SIGNALLING = 3
        const val USAGE_ASSISTANCE_ACCESSIBILITY = 11

        const val CONTENT_TYPE_UNKNOWN = 0
        const val CONTENT_TYPE_SPEECH = 1
        const val CONTENT_TYPE_MUSIC = 2
        const val CONTENT_TYPE_MOVIE = 3
        const val CONTENT_TYPE_SONIFICATION = 4
    }
}

data class ActiveRecordingStream(
    val audioSource: Int,
    val isSilenced: Boolean = false
) {
    companion object {
        // Mirrors android.media.MediaRecorder.AudioSource constants for pure-JVM testability
        const val SOURCE_DEFAULT = 0
        const val SOURCE_MIC = 1
        const val SOURCE_CAMCORDER = 5
        const val SOURCE_VOICE_RECOGNITION = 6
        const val SOURCE_VOICE_COMMUNICATION = 7
        const val SOURCE_UNPROCESSED = 9
    }
}
