package com.lemoyneiv.marcopolobridge.audio

import android.Manifest
import android.app.KeyguardManager
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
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
        onDiagnosticEvent = { msg -> diagnostics.log("SILENT_TRACK", msg) }
    )

    val projectionMonitor = CarProjectionMonitor(appContext) { connected ->
        policy.onScreenInteractiveChanged(readAndLogScreenUnlocked("projectionChange"), now())
        policy.onAndroidAutoConnectionChanged(connected, now())
        reconcile()
    }

    private var activeFocusRequest: AudioFocusRequest? = null
    private var focusYieldedToApp: WatchedApp? = null
    private var commRouteEngaged: Boolean = false
    private var accessibilityServiceBound: Boolean = false
    private var wakeLock: PowerManager.WakeLock? = null

    private var lastLoggedPolicySig: String = ""
    private var lastLoggedPlaybackSig: String = ""
    private var lastLoggedRecordingSig: String = ""
    private var lastLoggedScreenSig: String = ""
    private var lastLoggedConfig: BridgeConfig? = null
    private var lastNullTargetLogAtMs: Long = 0L

    private val graceReconcileRunnable = Runnable { reconcile() }
    private val debouncedSpeakerRecoveryRunnable = Runnable { recoverFromSpeakerOverride() }
    private val followUpEarlyRunnable = Runnable { verifyAndReassertBtRoute("followUp180ms") }
    private val followUpLateRunnable = Runnable { verifyAndReassertBtRoute("followUp550ms") }
    private val postRouteDiagnosticRunnable = Runnable {
        diagnostics.log(
            "ROUTE_VERIFY",
            "+850ms post-route check: ${diagnostics.compactLiveAudioSummary(silentPlayer.describeTracks())}"
        )
    }
    private val focusLossVerifyRunnable = Runnable {
        // If permanent AUDIOFOCUS_LOSS occurred and no non-AA voice/accessibility stream is
        // actively playing 300ms later, an Android Auto media app (e.g. Spotify) claimed focus.
        val stillPlaying = policy.isExternalAudioPlaying()
        diagnostics.log("FOCUS", "+300ms focusLossVerify: externalAudioPlaying=$stillPlaying")
        if (!stillPlaying) {
            focusYieldedToApp = null
            policy.onMediaAudioFocusLost(now())
            reconcile()
        }
    }

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        val snapBefore = policy.evaluate(now())
        diagnostics.log(
            "FOCUS",
            "onAudioFocusChange=${DiagnosticFormat.audioFocusName(focusChange)} (hold=${snapBefore.shouldHoldBridge}, btComm=${snapBefore.shouldEngageBtCommRoute}, fg=${snapBefore.foregroundApp}, manual=${snapBefore.manualHold}, extAudio=${policy.isExternalAudioPlaying()})"
        )
        if (focusChange == AudioManager.AUDIOFOCUS_LOSS) {
            abandonMediaFocus("AUDIOFOCUS_LOSS")
            val snap = policy.evaluate(now())
            if (!snap.manualHold && snap.foregroundApp != null && policy.isExternalAudioPlaying()) {
                // Watched app is actively playing a non-AA voice stream and claimed focus itself ->
                // keep Car Bluetooth routing open, and verify in 300ms that voice playback is still live
                // (so tapping Play on Spotify on Android Auto still yields HFP SCO cleanly!).
                focusYieldedToApp = snap.foregroundApp
                Log.i(TAG, "${snap.foregroundApp.displayName} claimed media focus during active voice bridge")
                diagnostics.log(
                    "FOCUS",
                    "${snap.foregroundApp.displayName} claimed media focus while voice stream active -> keeping BT route and verifying in 300ms"
                )
                mainHandler.removeCallbacks(focusLossVerifyRunnable)
                mainHandler.postDelayed(focusLossVerifyRunnable, 300L)
            } else {
                // Driver started an Android Auto media app (e.g. tapped Play on Spotify or Speechify AA) ->
                // always yield cleanly, including Manual Hold or inter-clip grace!
                diagnostics.log("FOCUS", "Yielding bridge hold to external media focus owner")
                mainHandler.removeCallbacks(focusLossVerifyRunnable)
                focusYieldedToApp = null
                policy.onMediaAudioFocusLost(now())
                reconcile()
            }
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
                    // Coalesce back-to-back speakerphone resets (Marco Polo fires 2-3 during video
                    // switches within ~50ms) into a single clean HFP route assertion so the car's
                    // 1.23s MicomAudioService call-mute is never retriggered mid-clip.
                    mainHandler.removeCallbacks(debouncedSpeakerRecoveryRunnable)
                    mainHandler.postDelayed(debouncedSpeakerRecoveryRunnable, 80L)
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
            val externalActive = hasExternalRelevantPlayback(configs)
            val decoded = configs.joinToString(", ") { diagnostics.describePlaybackConfig(it) }
            val sig = "$externalActive|$decoded"
            if (sig != lastLoggedPlaybackSig) {
                lastLoggedPlaybackSig = sig
                diagnostics.log(
                    "PLAYBACK",
                    "count=${configs.size}, externalRelevant=$externalActive, streams=[$decoded]"
                )
            }

            val prevSnap = policy.evaluate(now())
            val nextSnap = policy.onExternalAudioActiveChanged(externalActive, now())
            reconcile()

            // Whenever Marco Polo starts or switches to a new video clip (even if the previous
            // clip was still active), re-assert MODE_IN_COMMUNICATION so our SetModeDeathHandler
            // stays at index 0 above Marco Polo's, and verify again after first-frame render.
            if (externalActive && nextSnap.shouldEngageBtCommRoute) {
                val target = resolveTargetBtDevice()
                if (target != null) {
                    applyBtCommunicationRoute(target.second, forceSet = false, source = "playbackActiveRefresh")
                    scheduleFollowUpRouteChecks()
                } else {
                    logNullTargetIfNeeded("playbackActiveRefresh")
                }
            } else if (prevSnap.shouldHoldBridge != nextSnap.shouldHoldBridge) {
                publishStatus()
            }
        }
    }

    private val recordingCallback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) {
            val decoded = configs.joinToString(", ") { diagnostics.describeRecordingConfig(it) }
            if (decoded != lastLoggedRecordingSig) {
                lastLoggedRecordingSig = decoded
                diagnostics.log("RECORDING", "count=${configs.size}, active=[$decoded]")
            }
        }
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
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

    private fun isScreenInteractiveAndUnlocked(): Boolean {
        val interactive = runCatching { powerManager.isInteractive }.getOrDefault(true)
        if (!interactive) return false
        val locked = runCatching { keyguardManager.isKeyguardLocked }.getOrDefault(false)
        return !locked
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
            policy.setManualHold(enabled, now())
            reconcile()
        }
    }

    fun toggleManualHold(source: String = "app") {
        mainHandler.post {
            val nextSnap = policy.toggleManualHold(now())
            diagnostics.log(
                "MANUAL",
                "toggleManualHold from source=$source -> manualHold=${nextSnap.manualHold}, shouldHold=${nextSnap.shouldHoldBridge}"
            )
            reconcile()
        }
    }

    fun refreshState() {
        mainHandler.post {
            diagnostics.ensureBtProfileProxies()
            policy.onScreenInteractiveChanged(readAndLogScreenUnlocked("refresh"), now())
            policy.onAudioModeChanged(audioManager.mode, now())
            reconcile()
        }
    }

    fun recordDiagnosticMarker(source: String) {
        mainHandler.post {
            val t = now()
            val snap = policy.evaluate(t)
            diagnostics.log(
                "MARKER",
                "User diagnostic snapshot ($source) | hold=${snap.shouldHoldBridge}, btComm=${snap.shouldEngageBtCommRoute}, fg=${snap.foregroundApp}, manual=${snap.manualHold}, reason=\"${snap.reason}\" | ${policy.debugStateSummary(t)} | ${diagnostics.compactLiveAudioSummary(silentPlayer.describeTracks())}"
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

    private fun reconcile() {
        val t = now()
        val cfg = preferences.config.value
        val snap = policy.evaluate(t)

        val policySig =
            "${snap.shouldHoldBridge}|${snap.shouldEngageBtCommRoute}|${snap.shouldPlaySilentMediaKeepalive}|" +
                "${snap.activeApp}|${snap.foregroundApp}|${snap.backgroundLatchedApp}|${snap.manualHold}|" +
                "${snap.inExitGrace}|${snap.yieldingToPhoneCall}|${snap.reason}"
        if (policySig != lastLoggedPolicySig) {
            lastLoggedPolicySig = policySig
            diagnostics.log(
                "POLICY",
                "hold=${snap.shouldHoldBridge}, btComm=${snap.shouldEngageBtCommRoute}, silentMedia=${snap.shouldPlaySilentMediaKeepalive}, active=${snap.activeApp}, fg=${snap.foregroundApp}, bg=${snap.backgroundLatchedApp}, manual=${snap.manualHold}, inGrace=${snap.inExitGrace}(${snap.graceRemainingMs}ms), inCall=${snap.yieldingToPhoneCall}, reason=\"${snap.reason}\" | ${policy.debugStateSummary(t)}"
            )
        }

        mainHandler.removeCallbacks(graceReconcileRunnable)
        if (snap.graceRemainingMs > 0L) {
            mainHandler.postDelayed(graceReconcileRunnable, snap.graceRemainingMs + 60L)
        }

        if (snap.shouldHoldBridge) {
            if (snap.manualHold || (focusYieldedToApp != null && snap.activeApp != focusYieldedToApp)) {
                focusYieldedToApp = null
            }
            acquireWakeLockIfNeeded()
            if (focusYieldedToApp == null) {
                requestMediaFocusIfNeeded(cfg)
            }
        } else {
            focusYieldedToApp = null
            cancelPendingRouteChecks()
            mainHandler.removeCallbacks(focusLossVerifyRunnable)
            releaseBtCommunicationRoute("bridgeInactive")
            silentPlayer.stopAll()
            abandonMediaFocus("bridgeInactive")
            releaseWakeLock()
        }

        if (snap.shouldHoldBridge) {
            silentPlayer.setMediaKeepaliveActive(snap.shouldPlaySilentMediaKeepalive)

            if (snap.shouldEngageBtCommRoute) {
                val wasEngaged = commRouteEngaged
                val target = resolveTargetBtDevice()
                silentPlayer.setVoicePrimerActive(true)
                if (target == null) {
                    logNullTargetIfNeeded("reconcile")
                }
                applyBtCommunicationRoute(
                    target?.second,
                    forceSet = !wasEngaged,
                    source = if (wasEngaged) "reconcileMaintain" else "reconcileEngage"
                )
                commRouteEngaged = true
                if (!wasEngaged) {
                    mainHandler.removeCallbacks(postRouteDiagnosticRunnable)
                    mainHandler.postDelayed(postRouteDiagnosticRunnable, 850L)
                }
            } else {
                cancelPendingRouteChecks()
                releaseBtCommunicationRoute("btCommNotNeeded")
            }
        }

        BridgeMediaBrowserService.syncWithBridgeState(
            appContext,
            snap.shouldHoldBridge,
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
                    mainHandler.removeCallbacks(postRouteDiagnosticRunnable)
                    mainHandler.postDelayed(postRouteDiagnosticRunnable, 850L)
                } else if (modeChanged) {
                    val afterMode = audioManager.mode
                    diagnostics.log(
                        "ROUTE",
                        "applyBtRoute($source): setMode ${DiagnosticFormat.audioModeName(currentMode)} -> ${DiagnosticFormat.audioModeName(afterMode)} (commDevice already [${diagnostics.describeAudioDevice(currentComm)}], hfp=${diagnostics.describeHfpAudioLinks()})"
                    )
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
        if (!commRouteEngaged) return
        commRouteEngaged = false
        mainHandler.removeCallbacks(postRouteDiagnosticRunnable)
        runCatching {
            val prevComm = audioManager.communicationDevice
            val prevMode = audioManager.mode
            audioManager.clearCommunicationDevice()
            if (audioManager.mode == AudioManager.MODE_IN_COMMUNICATION) {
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

    private fun requestMediaFocusIfNeeded(cfg: BridgeConfig) {
        if (activeFocusRequest != null) return
        requestMediaFocus(cfg, "reconcileHold")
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
            val req = AudioFocusRequest.Builder(gainType)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(false)
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener(focusChangeListener, mainHandler)
                .build()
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

    /**
     * Detects active audio streams that Wireless Android Auto does NOT capture over Wi-Fi:
     * `USAGE_VOICE_COMMUNICATION` (`STRATEGY_PHONE`, Marco Polo) and
     * `USAGE_ASSISTANCE_ACCESSIBILITY` (`STRATEGY_ACCESSIBILITY`, screen/accessibility TTS).
     *
     * `USAGE_MEDIA` (Speechify's Android Auto player, Spotify, etc.) and `USAGE_ASSISTANT`
     * (Google Assistant) are already routed natively over Android Auto Wi-Fi, and opening
     * Bluetooth HFP SCO (`call = 1`) would mute and pause them on the car head unit.
     */
    private fun hasExternalRelevantPlayback(configs: List<AudioPlaybackConfiguration>): Boolean {
        for (cfg in configs) {
            val attrs = cfg.audioAttributes
            if (SilentTrackPlayer.isOwnSilentTrack(attrs)) continue
            when (attrs.usage) {
                AudioAttributes.USAGE_VOICE_COMMUNICATION,
                AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING,
                AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY -> return true
            }
        }
        return false
    }

    private fun resolveTargetBtDevice(): Pair<CommDeviceCandidate, AudioDeviceInfo>? {
        val rawDevices = runCatching { audioManager.availableCommunicationDevices }
            .getOrElse { emptyList() }
        val byId = rawDevices.associateBy { it.id }
        val candidates = rawDevices.map { toCandidate(it) }
        val chosen = policy.selectTargetCommDevice(candidates) ?: return null
        val info = byId[chosen.id] ?: return null
        return chosen to info
    }

    fun listBluetoothCommCandidates(): List<CommDeviceCandidate> {
        val rawDevices = runCatching { audioManager.availableCommunicationDevices }
            .getOrElse { emptyList() }
        return rawDevices.map { toCandidate(it) }.filter { it.isBluetoothComm }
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
