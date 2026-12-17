package com.lemoyneiv.marcopolobridge.audio

import android.Manifest
import android.app.KeyguardManager
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecordingConfiguration
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.lemoyneiv.marcopolobridge.core.ActivePlaybackStream
import com.lemoyneiv.marcopolobridge.core.ActiveRecordingStream
import com.lemoyneiv.marcopolobridge.core.BridgeConfig
import com.lemoyneiv.marcopolobridge.core.BridgePolicy
import com.lemoyneiv.marcopolobridge.core.BridgePreferences
import com.lemoyneiv.marcopolobridge.core.CommDeviceCandidate
import com.lemoyneiv.marcopolobridge.core.DiagnosticFormat
import com.lemoyneiv.marcopolobridge.core.PolicySnapshot
import com.lemoyneiv.marcopolobridge.core.WatchedApp
import com.lemoyneiv.marcopolobridge.diagnostics.BridgeDiagnosticLogger
import com.lemoyneiv.marcopolobridge.service.BridgeMediaBrowserService
import com.lemoyneiv.marcopolobridge.service.BridgeTileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class BridgeRuntimeStatus(
    val snapshot: PolicySnapshot,
    val config: BridgeConfig,
    val androidAutoConnected: Boolean,
    val accessibilityEnabled: Boolean,
    val activeBtDeviceName: String?,
    val availableBtDevices: List<CommDeviceCandidate>,
    val currentCommDeviceLabel: String?
)

class AudioBridgeController private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val keyguardManager = appContext.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainExecutor = ContextCompat.getMainExecutor(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val diagnostics = BridgeDiagnosticLogger.getInstance(appContext)
    val preferences = BridgePreferences(appContext)
    private val policy = BridgePolicy()
    private val silentPlayer = SilentTrackPlayer(
        callbackHandler = mainHandler,
        describeDevice = diagnostics::describeAudioDevice,
        onDiagnosticEvent = { msg -> diagnostics.log("SILENT_TRACK", msg) },
        onVoiceRouteChanged = { routed ->
            mainHandler.post {
                if (routed != null && isBtCommDeviceType(routed.type) && commRouteEngaged) {
                    btScoAudioConnected = true
                    ensureAudibleBtCommVolume("voicePrimerRoutedToBt")
                }
            }
        }
    )

    val projectionMonitor = CarProjectionMonitor(appContext) { connected ->
        policy.onScreenInteractiveChanged(readAndLogScreenUnlocked("projectionChange"), now())
        policy.onAndroidAutoConnectionChanged(connected, now())
        reconcile()
    }

    private var activeFocusRequest: AudioFocusRequest? = null
    private var pauseOverlayFocusRequest: AudioFocusRequest? = null
    private var pausedActiveStream: Boolean = false
    private var suppressMediaFocusUntilMs: Long = 0L
    private var focusYieldedToApp: WatchedApp? = null
    private var commRouteEngaged: Boolean = false
    private var btScoAudioConnected: Boolean = false
    private var accessibilityServiceBound: Boolean = false
    private var wakeLock: PowerManager.WakeLock? = null

    private var lastLoggedPolicySig: String = ""
    private var lastLoggedPlaybackSig: String = ""
    private var lastLoggedRecordingSig: String = ""
    private var lastLoggedScreenSig: String = ""
    private var lastLoggedConfig: BridgeConfig? = null
    private var lastNullTargetLogAtMs: Long = 0L

    private val graceReconcileRunnable = Runnable { reconcile() }
    private val unsuppressFocusRunnable = Runnable {
        if (suppressMediaFocusUntilMs > 0L && now() >= suppressMediaFocusUntilMs) {
            suppressMediaFocusUntilMs = 0L
            reconcile()
        }
    }
    private val debouncedSpeakerRecoveryRunnable = Runnable { recoverFromSpeakerOverride() }
    private val followUpEarlyRunnable = Runnable { verifyAndReassertBtRoute("followUp180ms") }
    private val followUpLateRunnable = Runnable {
        verifyAndReassertBtRoute("followUp550ms")
        if (isBtCommAudioLive()) {
            ensureAudibleBtCommVolume("followUp550ms")
        }
    }
    private val postRouteDiagnosticRunnable = Runnable {
        if (isBtCommAudioLive()) {
            ensureAudibleBtCommVolume("postRoute850ms")
        }
        diagnostics.log(
            "ROUTE_VERIFY",
            "+850ms post-route check: ${diagnostics.compactLiveAudioSummary(silentPlayer.describeTracks())}"
        )
    }
    private val competingMediaFocusRunnable = Runnable {
        val snap = policy.evaluate(now())
        if (snap.shouldHoldBridge &&
            !snap.carCardPaused &&
            focusYieldedToApp == null &&
            policy.isWatchedAppMediaStreamActive() &&
            policy.hasConcurrentOtherMediaPlayback()
        ) {
            diagnostics.log(
                "FOCUS",
                "Competing background USAGE_MEDIA still playing 280ms into Marco Polo clip -> requesting transient media focus to pause background music"
            )
            requestMediaFocusIfNeeded(preferences.config.value, "pauseCompetingMedia")
        }
    }
    private val focusLossVerifyRunnable = Runnable {
        // If permanent AUDIOFOCUS_LOSS occurred and no watched voice/speech/recording stream is
        // actively running 450ms later, an Android Auto media app (e.g. Spotify) claimed focus.
        val stillPlaying = policy.isExternalAudioPlaying()
        diagnostics.log("FOCUS", "+450ms focusLossVerify: externalAudioPlaying=$stillPlaying")
        if (!stillPlaying) {
            focusYieldedToApp = null
            policy.onMediaAudioFocusLost(now())
            reconcile()
        }
    }

    private fun handleActiveFocusChange(focusChange: Int) {
        val snapBefore = policy.evaluate(now())
        diagnostics.log(
            "FOCUS",
            "onAudioFocusChange=${DiagnosticFormat.audioFocusName(focusChange)} (hold=${snapBefore.shouldHoldBridge}, carPaused=${snapBefore.carCardPaused}, btComm=${snapBefore.shouldEngageBtCommRoute}, fg=${snapBefore.foregroundApp}, manual=${snapBefore.manualHold}, extAudio=${policy.isExternalAudioPlaying()})"
        )
        if (focusChange == AudioManager.AUDIOFOCUS_LOSS) {
            abandonMediaFocus("AUDIOFOCUS_LOSS")
            val snap = policy.evaluate(now())
            val fg = snap.foregroundApp
            if (!snap.manualHold && !snap.carCardPaused && fg != null && (!fg.usesNativeAaMedia || policy.isExternalAudioPlaying())) {
                // Either Marco Polo just requested AUDIOFOCUS_GAIN ~50ms before starting its next
                // video clip, or a watched app claimed focus mid-stream -> keep Car Bluetooth warm
                // and verify in 450ms whether watched playback/recording is active (so pressing
                // Play on Spotify on Android Auto still yields HFP SCO cleanly after 450ms!).
                focusYieldedToApp = fg
                Log.i(TAG, "${fg.displayName} or external player claimed media focus; verifying in 450ms")
                diagnostics.log(
                    "FOCUS",
                    "Focus claimed while ${fg.displayName} in foreground -> keeping BT route warm and verifying active stream in 450ms"
                )
                mainHandler.removeCallbacks(focusLossVerifyRunnable)
                mainHandler.postDelayed(focusLossVerifyRunnable, 450L)
            } else {
                // Driver started an Android Auto media app (e.g. tapped Play on Spotify or Speechify AA) ->
                // always yield cleanly, including Manual Hold, car-card pause, or background grace!
                diagnostics.log("FOCUS", "Yielding bridge hold to external media focus owner")
                mainHandler.removeCallbacks(focusLossVerifyRunnable)
                pausedActiveStream = false
                abandonPauseOverlayFocus("activeFocus.AUDIOFOCUS_LOSS")
                focusYieldedToApp = null
                policy.onMediaAudioFocusLost(now())
                reconcile()
            }
        }
    }

    private fun handlePauseOverlayFocusChange(focusChange: Int) {
        val snapBefore = policy.evaluate(now())
        diagnostics.log(
            "FOCUS",
            "pauseOverlay onAudioFocusChange=${DiagnosticFormat.audioFocusName(focusChange)} (carPaused=${snapBefore.carCardPaused}, pausedActiveStream=$pausedActiveStream)"
        )
        if (focusChange == AudioManager.AUDIOFOCUS_LOSS) {
            // Driver pressed Play on an Android Auto media app (e.g. Spotify) while Marco Polo was paused
            pausedActiveStream = false
            abandonPauseOverlayFocus("pauseOverlay.AUDIOFOCUS_LOSS")
            abandonMediaFocus("pauseOverlay.AUDIOFOCUS_LOSS")
            mainHandler.removeCallbacks(focusLossVerifyRunnable)
            focusYieldedToApp = null
            policy.onMediaAudioFocusLost(now())
            reconcile()
        }
    }

    private val commDeviceChangedListener =
        AudioManager.OnCommunicationDeviceChangedListener { device ->
            mainHandler.post {
                val t = now()
                val snap = policy.evaluate(t)
                val target = resolveTargetBtDevice()
                val mismatch = snap.shouldEngageBtCommRoute && target != null && device?.id != target.first.id
                diagnostics.log(
                    "COMM_DEV",
                    "Changed -> [${diagnostics.describeAudioDevice(device)}], target=[${target?.first?.name ?: "none"}(id=${target?.first?.id})], schedule80msRecovery=$mismatch | ${policy.debugStateSummary(t)}"
                )
                if (mismatch) {
                    // Coalesce back-to-back speakerphone resets into a single clean HFP route
                    // assertion so the car's 1.23s MicomAudioService call-mute is never retriggered.
                    mainHandler.removeCallbacks(debouncedSpeakerRecoveryRunnable)
                    mainHandler.postDelayed(debouncedSpeakerRecoveryRunnable, 80L)
                } else if (device != null && isBtCommDeviceType(device.type) && isBtCommAudioLive()) {
                    ensureAudibleBtCommVolume("commDeviceConfirmedBt")
                }
                publishStatus()
            }
        }

    private val modeChangedListener = AudioManager.OnModeChangedListener { mode ->
        mainHandler.post {
            diagnostics.log("MODE", "AudioManager.mode -> ${DiagnosticFormat.audioModeName(mode)}")
            policy.onAudioModeChanged(mode, now())
            reconcile()
        }
    }

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: List<AudioPlaybackConfiguration>) {
            val prevSnap = policy.evaluate(now())
            val nextSnap = syncAudioActivityWithPolicy(
                playbackConfigs = configs,
                recordingConfigs = null,
                logPlayback = true,
                logRecording = false
            )
            if (policy.isPlaybackStreamActive() && suppressMediaFocusUntilMs > 0L) {
                suppressMediaFocusUntilMs = 0L
                mainHandler.removeCallbacks(unsuppressFocusRunnable)
            }
            reconcile()

            // Whenever Marco Polo starts or switches to a new video clip (even if the previous
            // clip was still active), re-assert MODE_IN_COMMUNICATION so our SetModeDeathHandler
            // stays at index 0 above Marco Polo's, and verify again after first-frame render.
            if (policy.isExternalAudioPlaying() && nextSnap.shouldEngageBtCommRoute) {
                val target = resolveTargetBtDevice()
                if (target != null) {
                    applyBtCommunicationRoute(target.second, forceSet = false, source = "playbackActiveRefresh")
                    scheduleFollowUpRouteChecks()
                } else {
                    logNullTargetIfNeeded("playbackActiveRefresh")
                }
            } else if (prevSnap.shouldHoldBridge != nextSnap.shouldHoldBridge ||
                prevSnap.carCardPaused != nextSnap.carCardPaused
            ) {
                publishStatus()
            }
        }
    }

    private val recordingCallback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) {
            syncAudioActivityWithPolicy(
                playbackConfigs = null,
                recordingConfigs = configs,
                logPlayback = false,
                logRecording = true
            )
            reconcile()
        }
    }

    private val disconnectingBtAddresses = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            for (dev in addedDevices) {
                if (isBtCommDeviceType(dev.type) && hasBtConnectPermission()) {
                    val addr = runCatching { dev.address?.trim()?.uppercase().orEmpty() }.getOrDefault("")
                    if (addr.isNotEmpty()) {
                        disconnectingBtAddresses.remove(addr)
                    }
                }
            }
            val list = addedDevices.joinToString(", ") { diagnostics.describeAudioDevice(it) }
            diagnostics.log("DEVICES", "Added (${addedDevices.size}): [$list]")
            reconcile()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            val list = removedDevices.joinToString(", ") { diagnostics.describeAudioDevice(it) }
            diagnostics.log("DEVICES", "Removed (${removedDevices.size}): [$list]")
            reconcile()
        }
    }

    private val btScoReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            when (action) {
                AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED -> {
                    val state = intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -99)
                    val prev = intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_PREVIOUS_STATE, -99)
                    diagnostics.log(
                        "BT_SCO",
                        "ACTION_SCO_AUDIO_STATE_UPDATED: ${DiagnosticFormat.scoAudioStateName(prev)} -> ${DiagnosticFormat.scoAudioStateName(state)}"
                    )
                    if (state == AudioManager.SCO_AUDIO_STATE_CONNECTED) {
                        btScoAudioConnected = true
                        if (commRouteEngaged) {
                            ensureAudibleBtCommVolume("scoStateConnected")
                        }
                    } else if (state == AudioManager.SCO_AUDIO_STATE_DISCONNECTED ||
                        state == AudioManager.SCO_AUDIO_STATE_ERROR
                    ) {
                        btScoAudioConnected = false
                    }
                }
                BluetoothHeadset.ACTION_AUDIO_STATE_CHANGED -> {
                    val state = intent.getIntExtra(BluetoothHeadset.EXTRA_STATE, -99)
                    val prev = intent.getIntExtra(BluetoothHeadset.EXTRA_PREVIOUS_STATE, -99)
                    val dev = IntentCompat.getParcelableExtra(
                        intent,
                        BluetoothDevice.EXTRA_DEVICE,
                        BluetoothDevice::class.java
                    )
                    diagnostics.log(
                        "BT_SCO",
                        "HFP_AUDIO_STATE_CHANGED: ${DiagnosticFormat.btHeadsetAudioStateName(prev)} -> ${DiagnosticFormat.btHeadsetAudioStateName(state)} dev=${diagnostics.describeBluetoothDevice(dev)}"
                    )
                    if (state == BluetoothHeadset.STATE_AUDIO_CONNECTED) {
                        btScoAudioConnected = true
                        if (commRouteEngaged) {
                            ensureAudibleBtCommVolume("hfpAudioConnected")
                        }
                    } else if (state == BluetoothHeadset.STATE_AUDIO_DISCONNECTED) {
                        btScoAudioConnected = false
                    }
                }
                BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(BluetoothHeadset.EXTRA_STATE, -99)
                    val prev = intent.getIntExtra(BluetoothHeadset.EXTRA_PREVIOUS_STATE, -99)
                    val dev = IntentCompat.getParcelableExtra(
                        intent,
                        BluetoothDevice.EXTRA_DEVICE,
                        BluetoothDevice::class.java
                    )
                    diagnostics.log(
                        "BT_SCO",
                        "HFP_CONNECTION_STATE_CHANGED: ${DiagnosticFormat.btProfileConnectionStateName(prev)} -> ${DiagnosticFormat.btProfileConnectionStateName(state)} dev=${diagnostics.describeBluetoothDevice(dev)}"
                    )
                    val addr = runCatching { dev?.address?.trim()?.uppercase().orEmpty() }.getOrDefault("")
                    if (addr.isNotEmpty()) {
                        when (state) {
                            BluetoothProfile.STATE_DISCONNECTING,
                            BluetoothProfile.STATE_DISCONNECTED -> {
                                disconnectingBtAddresses.add(addr)
                                cancelPendingRouteChecks()
                                reconcile()
                            }
                            BluetoothProfile.STATE_CONNECTED -> {
                                disconnectingBtAddresses.remove(addr)
                                reconcile()
                            }
                        }
                    }
                }
            }
        }
    }

    private val _status = MutableStateFlow(buildRuntimeStatus())
    val status: StateFlow<BridgeRuntimeStatus> = _status.asStateFlow()

    init {
        val initCfg = preferences.config.value
        lastLoggedConfig = initCfg
        policy.updateConfig(initCfg, now())
        val initScreenUnlocked = readAndLogScreenUnlocked("init")
        policy.onScreenInteractiveChanged(initScreenUnlocked, now())
        policy.onAudioModeChanged(audioManager.mode, now())
        syncAudioActivityWithPolicy(
            playbackConfigs = null,
            recordingConfigs = null,
            logPlayback = false,
            logRecording = false
        )

        diagnostics.log(
            "INIT",
            "Controller initialized: btPerm=${hasBtConnectPermission()}, screenUnlocked=$initScreenUnlocked, mode=${DiagnosticFormat.audioModeName(audioManager.mode)}, config=$initCfg"
        )

        runCatching {
            audioManager.addOnCommunicationDeviceChangedListener(mainExecutor, commDeviceChangedListener)
            audioManager.addOnModeChangedListener(mainExecutor, modeChangedListener)
            audioManager.registerAudioPlaybackCallback(playbackCallback, mainHandler)
            audioManager.registerAudioRecordingCallback(recordingCallback, mainHandler)
            audioManager.registerAudioDeviceCallback(deviceCallback, mainHandler)
        }.onFailure { e ->
            Log.w(TAG, "Audio listener registration issue", e)
            diagnostics.log("INIT", "Audio listener registration failed: ${e.javaClass.simpleName}: ${e.message}")
        }

        runCatching {
            val filter = IntentFilter().apply {
                addAction(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
                addAction(BluetoothHeadset.ACTION_AUDIO_STATE_CHANGED)
                addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
            }
            ContextCompat.registerReceiver(
                appContext,
                btScoReceiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
        }.onFailure { e ->
            Log.w(TAG, "BT SCO receiver registration issue", e)
            diagnostics.log("INIT", "BT SCO receiver registration failed: ${e.javaClass.simpleName}: ${e.message}")
        }

        projectionMonitor.start()

        scope.launch {
            preferences.config.collect { cfg ->
                if (cfg != lastLoggedConfig) {
                    lastLoggedConfig = cfg
                    diagnostics.log("CONFIG", "Preferences updated -> $cfg")
                }
                policy.updateConfig(cfg, now())
                reconcile()
            }
        }
    }

    private fun syncAudioActivityWithPolicy(
        playbackConfigs: List<AudioPlaybackConfiguration>?,
        recordingConfigs: List<AudioRecordingConfiguration>?,
        logPlayback: Boolean,
        logRecording: Boolean
    ): PolicySnapshot {
        val rawPlaybacks = playbackConfigs
            ?: runCatching { audioManager.activePlaybackConfigurations }.getOrElse { emptyList() }
        val rawRecordings = recordingConfigs
            ?: runCatching { audioManager.activeRecordingConfigurations }.getOrElse { emptyList() }

        val playbackModels = rawPlaybacks.map { cfg ->
            val attrs = cfg.audioAttributes
            ActivePlaybackStream(
                usage = attrs.usage,
                contentType = attrs.contentType,
                isOwnSilentTrack = SilentTrackPlayer.isOwnSilentTrack(attrs)
            )
        }
        val recordingModels = rawRecordings.map { rec ->
            ActiveRecordingStream(
                audioSource = runCatching { rec.clientAudioSource }.getOrDefault(-1),
                isSilenced = runCatching { rec.isClientSilenced }.getOrDefault(false)
            )
        }

        val snap = policy.onAudioActivityChanged(playbackModels, recordingModels, now())
        val externalActive = policy.isExternalAudioPlaying()

        if (logPlayback) {
            val decoded = rawPlaybacks.joinToString(", ") { diagnostics.describePlaybackConfig(it) }
            val sig = "$externalActive|$decoded"
            if (sig != lastLoggedPlaybackSig) {
                lastLoggedPlaybackSig = sig
                diagnostics.log(
                    "PLAYBACK",
                    "count=${rawPlaybacks.size}, externalRelevant=$externalActive, mpMedia=${policy.isWatchedAppMediaStreamActive()}, streams=[$decoded]"
                )
            }
        }

        if (logRecording) {
            val decoded = rawRecordings.joinToString(", ") { diagnostics.describeRecordingConfig(it) }
            val sig = "$externalActive|$decoded"
            if (sig != lastLoggedRecordingSig) {
                lastLoggedRecordingSig = sig
                diagnostics.log(
                    "RECORDING",
                    "count=${rawRecordings.size}, externalRelevant=$externalActive, active=[$decoded]"
                )
            }
        }

        return snap
    }

    private fun readAndLogScreenUnlocked(source: String): Boolean {
        val interactive = runCatching { powerManager.isInteractive }.getOrDefault(true)
        val locked = runCatching { keyguardManager.isKeyguardLocked }.getOrDefault(false)
        val unlocked = interactive && !locked
        val sig = "$interactive|$locked|$unlocked"
        if (sig != lastLoggedScreenSig) {
            lastLoggedScreenSig = sig
            diagnostics.log(
                "SCREEN",
                "State ($source): displayInteractive=$interactive, keyguardLocked=$locked -> screenUnlocked=$unlocked"
            )
        }
        return unlocked
    }

    fun onAccessibilityBoundChanged(bound: Boolean) {
        mainHandler.post {
            accessibilityServiceBound = bound
            diagnostics.log("A11Y", "AccessibilityService bound=$bound")
            if (!bound) {
                policy.onForegroundPackageChanged("android.launcher", now())
            }
            reconcile()
        }
    }

    fun onForegroundWindowChanged(packageName: String?) {
        mainHandler.post {
            policy.onScreenInteractiveChanged(readAndLogScreenUnlocked("fgWindow"), now())
            policy.onForegroundPackageChanged(packageName, now())
            syncAudioActivityWithPolicy(
                playbackConfigs = null,
                recordingConfigs = null,
                logPlayback = false,
                logRecording = false
            )
            reconcile()
        }
    }

    fun syncScreenInteractiveState(source: String = "a11ySync") {
        mainHandler.post {
            policy.onScreenInteractiveChanged(readAndLogScreenUnlocked(source), now())
            reconcile()
        }
    }

    fun setManualHold(enabled: Boolean, source: String = "app") {
        mainHandler.post {
            diagnostics.log("MANUAL", "setManualHold($enabled) from source=$source")
            if (!enabled && (pausedActiveStream || policy.isWatchedAppMediaStreamActive())) {
                pausedActiveStream = false
                suppressMediaFocusUntilMs = 0L
                mainHandler.removeCallbacks(unsuppressFocusRunnable)
                evictWatchedPlayerAndAbandonPauseOverlay(source)
            }
            policy.setManualHold(enabled, now())
            reconcile()
        }
    }

    fun toggleManualHold(source: String = "app") {
        mainHandler.post {
            val snapBefore = policy.evaluate(now())
            if (snapBefore.shouldHoldBridge && (pausedActiveStream || policy.isWatchedAppMediaStreamActive())) {
                pausedActiveStream = false
                suppressMediaFocusUntilMs = 0L
                mainHandler.removeCallbacks(unsuppressFocusRunnable)
                evictWatchedPlayerAndAbandonPauseOverlay(source)
            }
            val nextSnap = policy.toggleManualHold(now())
            diagnostics.log(
                "MANUAL",
                "toggleManualHold from source=$source -> manualHold=${nextSnap.manualHold}, shouldHold=${nextSnap.shouldHoldBridge}"
            )
            reconcile()
        }
    }

    fun onCarCardPauseRequested(source: String = "aaCard.onPause") {
        mainHandler.post {
            val t = now()
            val snap = policy.evaluate(t)
            diagnostics.log(
                "AA_CARD",
                "onCarCardPauseRequested($source): hold=${snap.shouldHoldBridge}, carPaused=${snap.carCardPaused}, manual=${snap.manualHold}, playActive=${policy.isPlaybackStreamActive()}, extAudio=${policy.isExternalAudioPlaying()}, active=${snap.activeApp}"
            )
            if (snap.carCardPaused) return@post
            val canPauseWatchedSession =
                policy.isExternalAudioPlaying() ||
                    (snap.shouldHoldBridge && !snap.manualHold && snap.activeApp != null)
            if (canPauseWatchedSession) {
                pausedActiveStream = policy.isPlaybackStreamActive()
                requestPauseOverlayFocus(source)
                policy.setCarCardPaused(true, now())
                reconcile()
            } else {
                pausedActiveStream = false
                abandonPauseOverlayFocus("$source.idle")
                policy.setManualHold(false, now())
                reconcile()
            }
        }
    }

    fun onCarCardPlayRequested(source: String = "aaCard.onPlay") {
        mainHandler.post {
            val t = now()
            if (!policy.shouldAcceptCarCardPlay(t)) {
                diagnostics.log(
                    "AA_CARD",
                    "Ignored automatic AA startup onPlay($source) within ${BridgePolicy.AA_STARTUP_AUTORESUME_GUARD_MS}ms guard | ${policy.debugStateSummary(t)}"
                )
                return@post
            }
            if (policy.isCarCardPaused()) {
                diagnostics.log("AA_CARD", "Resuming car-paused session ($source, pausedActiveStream=$pausedActiveStream)")
                pausedActiveStream = false
                suppressMediaFocusUntilMs = t + 1_500L
                mainHandler.removeCallbacks(unsuppressFocusRunnable)
                mainHandler.postDelayed(unsuppressFocusRunnable, 1_550L)
                policy.setCarCardPaused(false, t)
                // Engage Car Bluetooth HFP route FIRST without pushing a new media focus request
                // above pauseOverlayFocusRequest, then pop pauseOverlayFocusRequest so Marco Polo
                // receives AUDIOFOCUS_GAIN directly onto the active Car Bluetooth route.
                reconcile(keepPauseOverlayTemporarily = true)
                abandonPauseOverlayFocus("carCardResume")
            } else {
                diagnostics.log("AA_CARD", "Activating Manual Hold via onPlay($source)")
                policy.setManualHold(true, t)
                reconcile()
            }
        }
    }

    fun onCarCardTogglePlayPauseRequested(source: String = "aaCard.toggle") {
        mainHandler.post {
            val snap = policy.evaluate(now())
            if (snap.shouldHoldBridge && !snap.carCardPaused) {
                onCarCardPauseRequested("$source.pause")
            } else {
                onCarCardPlayRequested("$source.play")
            }
        }
    }

    fun onCarCardReleaseRequested(source: String) {
        mainHandler.post {
            val shouldEvictWatchedPlayer =
                (pausedActiveStream && !policy.isPlaybackStreamActive()) ||
                    policy.isWatchedAppMediaStreamActive()
            diagnostics.log(
                "MANUAL",
                "onCarCardReleaseRequested($source): evictWatchedPlayer=$shouldEvictWatchedPlayer, pausedActiveStream=$pausedActiveStream, playActive=${policy.isPlaybackStreamActive()}, mpMedia=${policy.isWatchedAppMediaStreamActive()}"
            )
            pausedActiveStream = false
            suppressMediaFocusUntilMs = 0L
            mainHandler.removeCallbacks(unsuppressFocusRunnable)
            if (shouldEvictWatchedPlayer) {
                evictWatchedPlayerAndAbandonPauseOverlay(source)
            } else {
                abandonPauseOverlayFocus(source)
            }
            policy.setManualHold(false, now())
            reconcile()
        }
    }

    fun refreshState() {
        mainHandler.post {
            diagnostics.ensureBtProfileProxies()
            policy.onScreenInteractiveChanged(readAndLogScreenUnlocked("refresh"), now())
            policy.onAudioModeChanged(audioManager.mode, now())
            syncAudioActivityWithPolicy(
                playbackConfigs = null,
                recordingConfigs = null,
                logPlayback = false,
                logRecording = false
            )
            reconcile()
        }
    }

    fun recordDiagnosticMarker(source: String) {
        mainHandler.post {
            val t = now()
            val snap = policy.evaluate(t)
            diagnostics.log(
                "MARKER",
                "User diagnostic snapshot ($source) | hold=${snap.shouldHoldBridge}, carPaused=${snap.carCardPaused}, btComm=${snap.shouldEngageBtCommRoute}, fg=${snap.foregroundApp}, manual=${snap.manualHold}, reason=\"${snap.reason}\" | ${policy.debugStateSummary(t)} | ${diagnostics.compactLiveAudioSummary(silentPlayer.describeTracks())}"
            )
        }
    }

    fun buildDiagnosticReport(): String {
        val t = now()
        val snap = policy.evaluate(t)
        val debugSummary = policy.debugStateSummary(t)
        val cfg = preferences.config.value
        val aaConn = projectionMonitor.isConnected.value
        val a11yBound = accessibilityServiceBound
        val tracksSummary = silentPlayer.describeTracks()
        return diagnostics.buildFullReport(
            snapshot = snap,
            config = cfg,
            policyDebugSummary = debugSummary,
            androidAutoConnected = aaConn,
            accessibilityBound = a11yBound,
            silentTracksSummary = tracksSummary
        )
    }

    private fun reconcile(keepPauseOverlayTemporarily: Boolean = false) {
        val t = now()
        val cfg = preferences.config.value
        val snap = policy.evaluate(t)

        val policySig =
            "${snap.shouldHoldBridge}|${snap.carCardPaused}|${snap.shouldEngageBtCommRoute}|" +
                "${snap.shouldPlaySilentMediaKeepalive}|${snap.activeApp}|${snap.foregroundApp}|" +
                "${snap.backgroundLatchedApp}|${snap.manualHold}|${snap.inExitGrace}|" +
                "${snap.yieldingToPhoneCall}|${snap.reason}"
        if (policySig != lastLoggedPolicySig) {
            lastLoggedPolicySig = policySig
            diagnostics.log(
                "POLICY",
                "hold=${snap.shouldHoldBridge}, carPaused=${snap.carCardPaused}, btComm=${snap.shouldEngageBtCommRoute}, silentMedia=${snap.shouldPlaySilentMediaKeepalive}, active=${snap.activeApp}, fg=${snap.foregroundApp}, bg=${snap.backgroundLatchedApp}, manual=${snap.manualHold}, inGrace=${snap.inExitGrace}(${snap.graceRemainingMs}ms), inCall=${snap.yieldingToPhoneCall}, reason=\"${snap.reason}\" | ${policy.debugStateSummary(t)}"
            )
        }

        mainHandler.removeCallbacks(graceReconcileRunnable)
        if (snap.graceRemainingMs > 0L) {
            mainHandler.postDelayed(graceReconcileRunnable, snap.graceRemainingMs + 60L)
        }

        if (!snap.carCardPaused && !keepPauseOverlayTemporarily && (pauseOverlayFocusRequest != null || pausedActiveStream)) {
            val evictPaused = pausedActiveStream && !policy.isPlaybackStreamActive()
            pausedActiveStream = false
            if (evictPaused) {
                evictWatchedPlayerAndAbandonPauseOverlay("pauseCleared")
            } else {
                abandonPauseOverlayFocus("pauseCleared")
            }
        }

        if (snap.shouldHoldBridge) {
            if (snap.manualHold || (focusYieldedToApp != null && snap.activeApp != focusYieldedToApp)) {
                focusYieldedToApp = null
            }
            acquireWakeLockIfNeeded()
            if (!snap.carCardPaused && !keepPauseOverlayTemporarily && t >= suppressMediaFocusUntilMs && focusYieldedToApp == null) {
                if (!policy.isWatchedAppMediaStreamActive()) {
                    mainHandler.removeCallbacks(competingMediaFocusRunnable)
                    requestMediaFocusIfNeeded(cfg, "reconcileHold")
                } else if (policy.hasConcurrentOtherMediaPlayback()) {
                    mainHandler.removeCallbacks(competingMediaFocusRunnable)
                    mainHandler.postDelayed(competingMediaFocusRunnable, 280L)
                } else {
                    mainHandler.removeCallbacks(competingMediaFocusRunnable)
                }
            } else {
                mainHandler.removeCallbacks(competingMediaFocusRunnable)
            }
        } else {
            focusYieldedToApp = null
            suppressMediaFocusUntilMs = 0L
            mainHandler.removeCallbacks(unsuppressFocusRunnable)
            cancelPendingRouteChecks()
            mainHandler.removeCallbacks(competingMediaFocusRunnable)
            mainHandler.removeCallbacks(focusLossVerifyRunnable)
            releaseBtCommunicationRoute("bridgeInactive")
            silentPlayer.stopAll()
            abandonMediaFocus("bridgeInactive")
            releaseWakeLock()
        }

        if (snap.shouldHoldBridge) {
            silentPlayer.setMediaKeepaliveActive(snap.shouldPlaySilentMediaKeepalive)

            if (snap.shouldEngageBtCommRoute) {
                val target = resolveTargetBtDevice()
                if (target == null) {
                    logNullTargetIfNeeded("reconcile")
                    cancelPendingRouteChecks()
                    if (commRouteEngaged) {
                        releaseBtCommunicationRoute("targetUnavailable")
                    }
                } else {
                    val wasEngaged = commRouteEngaged
                    silentPlayer.setVoicePrimerActive(true)
                    commRouteEngaged = true
                    applyBtCommunicationRoute(
                        target.second,
                        forceSet = !wasEngaged,
                        source = if (wasEngaged) "reconcileMaintain" else "reconcileEngage"
                    )
                    if (!wasEngaged) {
                        mainHandler.removeCallbacks(postRouteDiagnosticRunnable)
                        mainHandler.postDelayed(postRouteDiagnosticRunnable, 850L)
                    }
                }
            } else {
                cancelPendingRouteChecks()
                releaseBtCommunicationRoute("btCommNotNeeded")
            }
        }

        BridgeMediaBrowserService.syncWithBridgeState(
            appContext,
            snap.shouldHoldBridge,
            snap.carCardPaused,
            snap.activeApp?.displayName,
            snap.reason
        )
        BridgeTileService.requestTileUpdate(appContext)
        publishStatus()
    }

    private fun cancelPendingRouteChecks() {
        mainHandler.removeCallbacks(debouncedSpeakerRecoveryRunnable)
        mainHandler.removeCallbacks(followUpEarlyRunnable)
        mainHandler.removeCallbacks(followUpLateRunnable)
        mainHandler.removeCallbacks(postRouteDiagnosticRunnable)
    }

    private fun scheduleFollowUpRouteChecks() {
        mainHandler.removeCallbacks(followUpEarlyRunnable)
        mainHandler.removeCallbacks(followUpLateRunnable)
        mainHandler.postDelayed(followUpEarlyRunnable, 180L)
        mainHandler.postDelayed(followUpLateRunnable, 550L)
    }

    private fun recoverFromSpeakerOverride() {
        val t = now()
        val snap = policy.evaluate(t)
        if (!snap.shouldEngageBtCommRoute) return
        val target = resolveTargetBtDevice()
        if (target == null) {
            logNullTargetIfNeeded("recoverFromSpeakerOverride")
            return
        }
        val current = runCatching { audioManager.communicationDevice }.getOrNull()
        if (current?.id != target.first.id) {
            val reassert = policy.shouldReassertBtRoute(current?.id, target.first, t)
            diagnostics.log(
                "ROUTE",
                "80ms speakerOverride recovery check: current=[${diagnostics.describeAudioDevice(current)}], target=[${target.first.name}(id=${target.first.id})], reassertAllowed=$reassert | ${policy.debugStateSummary(t)}"
            )
            if (reassert) {
                Log.i(TAG, "Speakerphone override (${current?.type}); restoring ${target.first.name}")
                commRouteEngaged = true
                applyBtCommunicationRoute(target.second, forceSet = true, source = "speakerOverrideRecovery80ms")
                mainHandler.removeCallbacks(followUpLateRunnable)
                mainHandler.postDelayed(followUpLateRunnable, 350L)
            }
        }
        publishStatus()
    }

    private fun verifyAndReassertBtRoute(source: String) {
        val t = now()
        val snap = policy.evaluate(t)
        if (!snap.shouldEngageBtCommRoute) return
        val target = resolveTargetBtDevice()
        if (target == null) {
            logNullTargetIfNeeded(source)
            return
        }
        val current = runCatching { audioManager.communicationDevice }.getOrNull()
        if (current?.id != target.first.id) {
            val reassert = policy.shouldReassertBtRoute(current?.id, target.first, t)
            diagnostics.log(
                "ROUTE",
                "$source mismatch: current=[${diagnostics.describeAudioDevice(current)}], target=[${target.first.name}(id=${target.first.id})], reassertAllowed=$reassert"
            )
            if (reassert) {
                commRouteEngaged = true
                applyBtCommunicationRoute(target.second, forceSet = true, source = source)
            }
        }
        publishStatus()
    }

    @Suppress("DEPRECATION")
    private fun applyBtCommunicationRoute(
        targetDevice: AudioDeviceInfo?,
        forceSet: Boolean,
        source: String
    ) {
        diagnostics.ensureBtProfileProxies()
        runCatching {
            val currentMode = audioManager.mode
            var modeChanged = false
            if (currentMode != AudioManager.MODE_IN_CALL && currentMode != AudioManager.MODE_RINGTONE) {
                if (currentMode != AudioManager.MODE_IN_COMMUNICATION) {
                    modeChanged = true
                }
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            }
            if (targetDevice != null) {
                val currentComm = audioManager.communicationDevice
                if (forceSet || currentComm?.id != targetDevice.id) {
                    val ok = audioManager.setCommunicationDevice(targetDevice)
                    val afterComm = audioManager.communicationDevice
                    val afterMode = audioManager.mode
                    Log.i(TAG, "setCommunicationDevice(${safeDeviceLabel(targetDevice)}) -> $ok")
                    diagnostics.log(
                        "ROUTE",
                        "applyBtRoute($source, force=$forceSet): setCommunicationDevice(target=[${diagnostics.describeAudioDevice(targetDevice)}], prev=[${diagnostics.describeAudioDevice(currentComm)}]) -> ok=$ok, afterComm=[${diagnostics.describeAudioDevice(afterComm)}], mode=${DiagnosticFormat.audioModeName(currentMode)}->${DiagnosticFormat.audioModeName(afterMode)}, btScoOn=${audioManager.isBluetoothScoOn}, speakerOn=${audioManager.isSpeakerphoneOn}, hfp=${diagnostics.describeHfpAudioLinks()}"
                    )
                    if (isBtCommAudioLive()) {
                        ensureAudibleBtCommVolume("applyBtRoute")
                    }
                    mainHandler.removeCallbacks(postRouteDiagnosticRunnable)
                    mainHandler.postDelayed(postRouteDiagnosticRunnable, 850L)
                } else if (modeChanged) {
                    val afterMode = audioManager.mode
                    diagnostics.log(
                        "ROUTE",
                        "applyBtRoute($source): setMode ${DiagnosticFormat.audioModeName(currentMode)} -> ${DiagnosticFormat.audioModeName(afterMode)} (commDevice already [${diagnostics.describeAudioDevice(currentComm)}], hfp=${diagnostics.describeHfpAudioLinks()})"
                    )
                    if (isBtCommAudioLive()) {
                        ensureAudibleBtCommVolume("applyBtRouteModeRefresh")
                    }
                }
            } else if (modeChanged) {
                diagnostics.log(
                    "ROUTE",
                    "applyBtRoute($source): setMode ${DiagnosticFormat.audioModeName(currentMode)} -> ${DiagnosticFormat.audioModeName(audioManager.mode)}, but targetDevice=null!"
                )
            }
        }.onFailure { e ->
            Log.w(TAG, "Failed applying BT communication route", e)
            diagnostics.log("ROUTE", "applyBtRoute($source) EXCEPTION: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    @Suppress("DEPRECATION")
    private fun isBtCommAudioLive(): Boolean {
        if (!commRouteEngaged) return false
        if (btScoAudioConnected) return true
        if (runCatching { audioManager.isBluetoothScoOn }.getOrDefault(false)) return true
        if (silentPlayer.isVoicePrimerRoutedToBt()) return true
        val commType = runCatching { audioManager.communicationDevice?.type }.getOrNull()
        return commType == AudioDeviceInfo.TYPE_BLE_HEADSET ||
            commType == AudioDeviceInfo.TYPE_BLE_SPEAKER
    }

    private fun isBtCommDeviceType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
            type == AudioDeviceInfo.TYPE_BLE_SPEAKER

    /**
     * Marco Polo `0.605.0+` plays video messages on `USAGE_MEDIA` (`STREAM_MUSIC`).
     * Even when AOSP `Engine::remapStrategyFromContext` routes `STRATEGY_MEDIA` over
     * `TYPE_BLUETOOTH_SCO` during `MODE_IN_COMMUNICATION`, `AudioFlinger` still scales the
     * track by `STREAM_MUSIC`'s volume index for `DEVICE_OUT_BLUETOOTH_SCO` (while hardware
     * volume buttons in `MODE_IN_COMMUNICATION` adjust `STREAM_VOICE_CALL` instead).
     *
     * Calling this once BT SCO/BLE audio is live raises `DEVICE_OUT_BLUETOOTH_SCO`'s
     * `STREAM_MUSIC` gain if it was muted or near zero (`0/25`), without altering the
     * phone speaker's separate `DEVICE_OUT_SPEAKER` media volume.
     */
    private fun ensureAudibleBtCommVolume(source: String) {
        if (!commRouteEngaged) return
        runCatching {
            val musicMuted = audioManager.isStreamMute(AudioManager.STREAM_MUSIC)
            if (musicMuted) {
                audioManager.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    AudioManager.ADJUST_UNMUTE,
                    0
                )
            }
            val curMusic = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            val maxMusic = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val minAudibleMusic = maxOf(1, (maxMusic * 50) / 100)
            if (maxMusic > 0 && (curMusic < minAudibleMusic || musicMuted)) {
                val targetMusic = maxOf(minAudibleMusic, (maxMusic * 80) / 100)
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetMusic, 0)
                val afterMusic = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                diagnostics.log(
                    "VOLUME",
                    "Boosted STREAM_MUSIC on BT comm route ($source): $curMusic/$maxMusic (muted=$musicMuted) -> $afterMusic/$maxMusic"
                )
            }

            val callMuted = audioManager.isStreamMute(AudioManager.STREAM_VOICE_CALL)
            if (callMuted) {
                audioManager.adjustStreamVolume(
                    AudioManager.STREAM_VOICE_CALL,
                    AudioManager.ADJUST_UNMUTE,
                    0
                )
            }
            val curCall = audioManager.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
            val maxCall = audioManager.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
            val minAudibleCall = maxOf(1, (maxCall * 40) / 100)
            if (maxCall > 0 && (curCall < minAudibleCall || callMuted)) {
                val targetCall = maxOf(minAudibleCall, (maxCall * 80) / 100)
                audioManager.setStreamVolume(AudioManager.STREAM_VOICE_CALL, targetCall, 0)
                val afterCall = audioManager.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
                diagnostics.log(
                    "VOLUME",
                    "Boosted STREAM_VOICE_CALL on BT comm route ($source): $curCall/$maxCall (muted=$callMuted) -> $afterCall/$maxCall"
                )
            }
        }.onFailure { e ->
            diagnostics.log("VOLUME", "Unable to adjust BT comm stream volume ($source): ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun logNullTargetIfNeeded(source: String) {
        val t = now()
        if (t - lastNullTargetLogAtMs < 3_000L) return
        lastNullTargetLogAtMs = t
        val raw = runCatching { audioManager.availableCommunicationDevices }.getOrElse { emptyList() }
        val desc = raw.joinToString(", ") { diagnostics.describeAudioDevice(it) }
        diagnostics.log(
            "ROUTE",
            "WARNING ($source): No Bluetooth communication device found! btPerm=${hasBtConnectPermission()}, pref=\"${DiagnosticFormat.redactMacAddress(preferences.config.value.preferredBtIdentifier)}\", availComm=[$desc]"
        )
    }

    private fun releaseBtCommunicationRoute(source: String) {
        silentPlayer.setVoicePrimerActive(false)
        btScoAudioConnected = false
        if (!commRouteEngaged) return
        commRouteEngaged = false
        mainHandler.removeCallbacks(postRouteDiagnosticRunnable)
        runCatching {
            val prevComm = audioManager.communicationDevice
            val prevMode = audioManager.mode
            audioManager.clearCommunicationDevice()
            val curMode = audioManager.mode
            if (curMode != AudioManager.MODE_IN_CALL && curMode != AudioManager.MODE_RINGTONE) {
                audioManager.mode = AudioManager.MODE_NORMAL
            }
            diagnostics.log(
                "ROUTE",
                "releaseBtRoute($source): cleared commDevice (was [${diagnostics.describeAudioDevice(prevComm)}]) & mode ${DiagnosticFormat.audioModeName(prevMode)} -> ${DiagnosticFormat.audioModeName(audioManager.mode)}"
            )
        }.onFailure { e ->
            Log.w(TAG, "Failed clearing communication device", e)
            diagnostics.log("ROUTE", "releaseBtRoute($source) EXCEPTION: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun requestMediaFocusIfNeeded(cfg: BridgeConfig, source: String) {
        if (activeFocusRequest != null) return
        requestMediaFocus(cfg, source)
    }

    private fun requestMediaFocus(cfg: BridgeConfig, source: String) {
        runCatching {
            val gainType = if (cfg.resumeMediaOnExit) {
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
            } else {
                AudioManager.AUDIOFOCUS_GAIN
            }
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            var reqRef: AudioFocusRequest? = null
            val listener = AudioManager.OnAudioFocusChangeListener { focusChange ->
                if (reqRef == null || activeFocusRequest !== reqRef) {
                    return@OnAudioFocusChangeListener
                }
                handleActiveFocusChange(focusChange)
            }
            val req = AudioFocusRequest.Builder(gainType)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(false)
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener(listener, mainHandler)
                .build()
            reqRef = req
            val res = audioManager.requestAudioFocus(req)
            if (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                activeFocusRequest = req
            }
            diagnostics.log(
                "FOCUS",
                "requestAudioFocus($source, ${DiagnosticFormat.audioFocusName(gainType)}) -> ${DiagnosticFormat.audioFocusResultName(res)}"
            )
        }.onFailure { e ->
            Log.w(TAG, "Failed requesting media audio focus", e)
            diagnostics.log("FOCUS", "requestAudioFocus($source) FAILED: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun abandonMediaFocus(source: String) {
        val req = activeFocusRequest ?: return
        activeFocusRequest = null
        runCatching {
            val res = audioManager.abandonAudioFocusRequest(req)
            diagnostics.log("FOCUS", "abandonAudioFocusRequest($source) -> ${DiagnosticFormat.audioFocusResultName(res)}")
        }
    }

    private fun requestPauseOverlayFocus(source: String) {
        abandonPauseOverlayFocus("$source.replace")
        runCatching {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            var reqRef: AudioFocusRequest? = null
            val listener = AudioManager.OnAudioFocusChangeListener { focusChange ->
                if (reqRef == null || pauseOverlayFocusRequest !== reqRef) {
                    return@OnAudioFocusChangeListener
                }
                handlePauseOverlayFocusChange(focusChange)
            }
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(false)
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener(listener, mainHandler)
                .build()
            reqRef = req
            val res = audioManager.requestAudioFocus(req)
            if (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                pauseOverlayFocusRequest = req
            }
            diagnostics.log(
                "FOCUS",
                "requestPauseOverlayFocus($source, AUDIOFOCUS_GAIN_TRANSIENT) -> ${DiagnosticFormat.audioFocusResultName(res)}"
            )
        }.onFailure { e ->
            Log.w(TAG, "Failed requesting pause overlay focus", e)
            diagnostics.log("FOCUS", "requestPauseOverlayFocus($source) FAILED: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun abandonPauseOverlayFocus(source: String) {
        val req = pauseOverlayFocusRequest ?: return
        pauseOverlayFocusRequest = null
        runCatching {
            val res = audioManager.abandonAudioFocusRequest(req)
            diagnostics.log("FOCUS", "abandonPauseOverlayFocus($source) -> ${DiagnosticFormat.audioFocusResultName(res)}")
        }
    }

    /**
     * Used when releasing the bridge while Marco Polo is actively playing or sitting in transient
     * car-card pause (`AUDIOFOCUS_LOSS_TRANSIENT`), so Marco Polo receives permanent
     * `AUDIOFOCUS_LOSS` and stays paused instead of unpausing onto the phone speaker.
     */
    private fun evictWatchedPlayerAndAbandonPauseOverlay(source: String) {
        val oldPause = pauseOverlayFocusRequest
        pauseOverlayFocusRequest = null
        val oldActive = activeFocusRequest
        activeFocusRequest = null
        runCatching {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val evictReq = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(false)
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener({ }, mainHandler)
                .build()
            val res = audioManager.requestAudioFocus(evictReq)
            if (oldPause != null) {
                audioManager.abandonAudioFocusRequest(oldPause)
            }
            if (oldActive != null) {
                audioManager.abandonAudioFocusRequest(oldActive)
            }
            audioManager.abandonAudioFocusRequest(evictReq)
            diagnostics.log(
                "FOCUS",
                "evictWatchedPlayerFocus($source, AUDIOFOCUS_GAIN) -> ${DiagnosticFormat.audioFocusResultName(res)}"
            )
        }.onFailure { e ->
            diagnostics.log("FOCUS", "evictWatchedPlayerFocus($source) FAILED: ${e.javaClass.simpleName}: ${e.message}")
            if (oldPause != null) runCatching { audioManager.abandonAudioFocusRequest(oldPause) }
            if (oldActive != null) runCatching { audioManager.abandonAudioFocusRequest(oldActive) }
        }
    }

    private fun isDisconnectingBtCandidate(candidate: CommDeviceCandidate): Boolean {
        val addr = candidate.address.trim().uppercase()
        return addr.isNotEmpty() && addr in disconnectingBtAddresses
    }

    private fun resolveTargetBtDevice(): Pair<CommDeviceCandidate, AudioDeviceInfo>? {
        val rawDevices = runCatching { audioManager.availableCommunicationDevices }
            .getOrElse { emptyList() }
        val byId = rawDevices.associateBy { it.id }
        val candidates = rawDevices.map { toCandidate(it) }.filterNot { isDisconnectingBtCandidate(it) }
        val chosen = policy.selectTargetCommDevice(candidates) ?: return null
        val info = byId[chosen.id] ?: return null
        return chosen to info
    }

    fun listBluetoothCommCandidates(): List<CommDeviceCandidate> {
        val rawDevices = runCatching { audioManager.availableCommunicationDevices }
            .getOrElse { emptyList() }
        return rawDevices
            .map { toCandidate(it) }
            .filter { it.isBluetoothComm && !isDisconnectingBtCandidate(it) }
    }

    private fun toCandidate(info: AudioDeviceInfo): CommDeviceCandidate {
        val name = safeDeviceLabel(info)
        val addr = if (hasBtConnectPermission()) {
            runCatching { info.address ?: "" }.getOrDefault("")
        } else {
            ""
        }
        return CommDeviceCandidate(
            id = info.id,
            type = info.type,
            name = name,
            address = addr
        )
    }

    private fun safeDeviceLabel(info: AudioDeviceInfo): String {
        val raw = runCatching { info.productName?.toString()?.trim().orEmpty() }.getOrDefault("")
        if (raw.isNotEmpty()) return raw
        return when (info.type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Car Bluetooth (HFP)"
            AudioDeviceInfo.TYPE_BLE_HEADSET -> "Bluetooth LE Audio"
            AudioDeviceInfo.TYPE_BLE_SPEAKER -> "Bluetooth LE Speaker"
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Phone Speaker"
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Phone Earpiece"
            else -> "Audio Device #${info.id}"
        }
    }

    fun hasBtConnectPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.BLUETOOTH_CONNECT
        ) == PackageManager.PERMISSION_GRANTED

    private fun acquireWakeLockIfNeeded() {
        val existing = wakeLock
        if (existing != null && existing.isHeld) return
        runCatching {
            val wl = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "MarcoPoloBridge:AudioSession"
            ).apply {
                setReferenceCounted(false)
                acquire(2 * 60 * 60 * 1000L) // Up to 2 hours for long Speechify audiobooks/articles
            }
            wakeLock = wl
        }
    }

    private fun releaseWakeLock() {
        val wl = wakeLock ?: return
        wakeLock = null
        runCatching {
            if (wl.isHeld) wl.release()
        }
    }

    private fun publishStatus() {
        _status.value = buildRuntimeStatus()
    }

    private fun buildRuntimeStatus(): BridgeRuntimeStatus {
        val snap = policy.evaluate(now())
        val btDevices = listBluetoothCommCandidates()
        val chosen = policy.selectTargetCommDevice(btDevices)
        val currentComm = runCatching { audioManager.communicationDevice }.getOrNull()
        return BridgeRuntimeStatus(
            snapshot = snap,
            config = preferences.config.value,
            androidAutoConnected = projectionMonitor.isConnected.value,
            accessibilityEnabled = accessibilityServiceBound,
            activeBtDeviceName = chosen?.name,
            availableBtDevices = btDevices,
            currentCommDeviceLabel = currentComm?.let { safeDeviceLabel(it) }
        )
    }

    private fun now(): Long = SystemClock.elapsedRealtime()

    companion object {
        private const val TAG = "AudioBridgeController"

        @Volatile
        private var instance: AudioBridgeController? = null

        fun getInstance(context: Context): AudioBridgeController {
            return instance ?: synchronized(this) {
                instance ?: AudioBridgeController(context.applicationContext).also {
                    instance = it
                }
            }
        }
    }
}
