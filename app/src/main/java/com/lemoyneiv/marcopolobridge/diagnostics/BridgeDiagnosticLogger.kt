package com.lemoyneiv.marcopolobridge.diagnostics

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecordingConfiguration
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.lemoyneiv.marcopolobridge.audio.SilentTrackPlayer
import com.lemoyneiv.marcopolobridge.core.BridgeConfig
import com.lemoyneiv.marcopolobridge.core.DiagnosticFormat
import com.lemoyneiv.marcopolobridge.core.DiagnosticLogStats
import com.lemoyneiv.marcopolobridge.core.PolicySnapshot
import com.lemoyneiv.marcopolobridge.core.RotatingLogStore
import com.lemoyneiv.marcopolobridge.service.MarcoPoloAccessibilityService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Persistent, 100% offline flight-recorder logger and live audio/Bluetooth state inspector.
 * All file I/O runs on a single background thread so audio and UI callbacks never block.
 */
class BridgeDiagnosticLogger private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val store = RotatingLogStore(File(appContext.filesDir, "diagnostics"))

    private val writerExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "BridgeDiagWriter").apply { isDaemon = true }
    }

    private val _stats = MutableStateFlow(store.snapshotStats())
    val stats: StateFlow<DiagnosticLogStats> = _stats.asStateFlow()

    @Volatile
    private var btHeadsetProxy: BluetoothHeadset? = null

    @Volatile
    private var btA2dpProxy: BluetoothA2dp? = null

    @Volatile
    private var btProxyRequested: Boolean = false

    private val profileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            when (profile) {
                BluetoothProfile.HEADSET -> {
                    btHeadsetProxy = proxy as? BluetoothHeadset
                    log("BT_PROXY", "BluetoothHeadset proxy connected: ${describeHfpAudioLinks()}")
                }
                BluetoothProfile.A2DP -> {
                    btA2dpProxy = proxy as? BluetoothA2dp
                    log("BT_PROXY", "BluetoothA2dp proxy connected: ${describeA2dpLinks()}")
                }
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            when (profile) {
                BluetoothProfile.HEADSET -> {
                    btHeadsetProxy = null
                    log("BT_PROXY", "BluetoothHeadset proxy disconnected")
                }
                BluetoothProfile.A2DP -> {
                    btA2dpProxy = null
                    log("BT_PROXY", "BluetoothA2dp proxy disconnected")
                }
            }
        }
    }

    init {
        ensureBtProfileProxies()
    }

    fun ensureBtProfileProxies() {
        if (btProxyRequested || !hasBtConnectPermission()) return
        val adapter = (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            ?: return
        btProxyRequested = true
        runCatching {
            adapter.getProfileProxy(appContext, profileListener, BluetoothProfile.HEADSET)
            adapter.getProfileProxy(appContext, profileListener, BluetoothProfile.A2DP)
        }.onFailure { e ->
            btProxyRequested = false
            Log.w(TAG, "Unable to request Bluetooth profile proxies", e)
        }
    }

    fun log(category: String, message: String) {
        val nowWall = ZonedDateTime.now()
        val wallShort = WALL_SHORT_FMT.format(nowWall)
        val wallFull = WALL_LINE_FMT.format(nowWall)
        val monoSec = String.format(Locale.US, "+%.3fs", SystemClock.elapsedRealtime() / 1000.0)
        val cleanMsg = DiagnosticFormat.redactMacAddress(message)
        val fullLine = "$wallFull [$monoSec] [$category] $cleanMsg"

        Log.i(TAG, "[$category] $cleanMsg")

        writerExecutor.execute {
            _stats.value = store.appendLine(fullLine, wallShort)
        }
    }

    fun clearLogs() {
        writerExecutor.execute {
            _stats.value = store.clear()
        }
        log("SYSTEM", "Diagnostic event history cleared by user")
    }

    private fun flushPendingWrites(timeoutMs: Long = 2_000L) {
        runCatching {
            writerExecutor.submit {}.get(timeoutMs, TimeUnit.MILLISECONDS)
        }
    }

    fun describeAudioDevice(info: AudioDeviceInfo?): String {
        if (info == null) return "null"
        val name = runCatching { info.productName?.toString()?.trim().orEmpty() }.getOrDefault("")
        val typeStr = DiagnosticFormat.audioDeviceTypeName(info.type)
        val addr = if (hasBtConnectPermission()) {
            runCatching {
                val rawAddr = info.address.orEmpty()
                if (rawAddr.isNotBlank()) " addr=${DiagnosticFormat.redactMacAddress(rawAddr)}" else ""
            }.getOrDefault("")
        } else {
            ""
        }
        return "id=${info.id} $typeStr name=\"$name\"$addr"
    }

    fun describePlaybackConfig(cfg: AudioPlaybackConfiguration): String {
        val attrs = cfg.audioAttributes
        val own = SilentTrackPlayer.isOwnSilentTrack(attrs)
        return buildString {
            append("{usage=").append(DiagnosticFormat.audioUsageName(attrs.usage))
            append(", content=").append(DiagnosticFormat.audioContentTypeName(attrs.contentType))
            append(", flags=0x").append(Integer.toHexString(attrs.flags))
            append(", capture=").append(DiagnosticFormat.capturePolicyName(attrs.allowedCapturePolicy))
            if (own) append(", ownSilent=true")
            append("}")
        }
    }

    fun describeRecordingConfig(cfg: AudioRecordingConfiguration): String {
        val dev = runCatching { cfg.audioDevice }.getOrNull()
        val silenced = runCatching { cfg.isClientSilenced }.getOrDefault(false)
        val src = runCatching { cfg.clientAudioSource }.getOrDefault(-1)
        return "{source=${DiagnosticFormat.audioSourceName(src)}, silenced=$silenced, inputDev=${describeAudioDevice(dev)}}"
    }

    @SuppressLint("MissingPermission")
    fun describeBluetoothDevice(device: BluetoothDevice?): String {
        if (device == null) return "null"
        if (!hasBtConnectPermission()) return "(BLUETOOTH_CONNECT not granted)"
        val name = runCatching { device.name.orEmpty() }.getOrDefault("?")
        val addr = runCatching { DiagnosticFormat.redactMacAddress(device.address) }.getOrDefault("?")
        return "\"$name\" ($addr)"
    }

    @SuppressLint("MissingPermission")
    fun describeHfpAudioLinks(): String {
        if (!hasBtConnectPermission()) return "no_bt_perm"
        ensureBtProfileProxies()
        val proxy = btHeadsetProxy ?: return "proxy_not_connected_yet"
        return runCatching {
            val devices = proxy.connectedDevices.orEmpty()
            if (devices.isEmpty()) {
                "connectedDevices=[]"
            } else {
                devices.joinToString(", ", prefix = "[", postfix = "]") { dev ->
                    val name = runCatching { dev.name.orEmpty() }.getOrDefault("?")
                    val addr = DiagnosticFormat.redactMacAddress(runCatching { dev.address }.getOrNull())
                    val audioOn = runCatching { proxy.isAudioConnected(dev) }.getOrDefault(false)
                    "\"$name\"($addr, eSCO=$audioOn)"
                }
            }
        }.getOrElse { "err=${it.javaClass.simpleName}" }
    }

    @SuppressLint("MissingPermission")
    fun describeA2dpLinks(): String {
        if (!hasBtConnectPermission()) return "no_bt_perm"
        ensureBtProfileProxies()
        val proxy = btA2dpProxy ?: return "proxy_not_connected_yet"
        return runCatching {
            val devices = proxy.connectedDevices.orEmpty()
            if (devices.isEmpty()) {
                "connectedDevices=[]"
            } else {
                devices.joinToString(", ", prefix = "[", postfix = "]") { dev ->
                    val name = runCatching { dev.name.orEmpty() }.getOrDefault("?")
                    val addr = DiagnosticFormat.redactMacAddress(runCatching { dev.address }.getOrNull())
                    val playing = runCatching { proxy.isA2dpPlaying(dev) }.getOrDefault(false)
                    "\"$name\"($addr, a2dpPlaying=$playing)"
                }
            }
        }.getOrElse { "err=${it.javaClass.simpleName}" }
    }

    @Suppress("DEPRECATION")
    fun compactLiveAudioSummary(silentTracksSummary: String): String {
        val mode = runCatching { DiagnosticFormat.audioModeName(audioManager.mode) }.getOrDefault("?")
        val commDev = runCatching { describeAudioDevice(audioManager.communicationDevice) }.getOrDefault("?")
        val scoOn = runCatching { audioManager.isBluetoothScoOn }.getOrDefault(false)
        val spkOn = runCatching { audioManager.isSpeakerphoneOn }.getOrDefault(false)
        val musicActive = runCatching { audioManager.isMusicActive }.getOrDefault(false)
        val musicVol = runCatching {
            "${audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)}/${audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}"
        }.getOrDefault("?")
        val voiceVol = runCatching {
            "${audioManager.getStreamVolume(AudioManager.STREAM_VOICE_CALL)}/${audioManager.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)}"
        }.getOrDefault("?")
        val playbacks = runCatching {
            audioManager.activePlaybackConfigurations.joinToString(", ") { describePlaybackConfig(it) }
        }.getOrDefault("?")
        return "mode=$mode, commDev=[$commDev], btScoOn=$scoOn, speakerOn=$spkOn, musicActive=$musicActive, musicVol=$musicVol, voiceVol=$voiceVol, hfp=${describeHfpAudioLinks()}, a2dp=${describeA2dpLinks()}, tracks=[$silentTracksSummary], playbacks=[$playbacks]"
    }

    @Suppress("DEPRECATION")
    fun buildFullReport(
        snapshot: PolicySnapshot,
        config: BridgeConfig,
        policyDebugSummary: String,
        androidAutoConnected: Boolean,
        accessibilityBound: Boolean,
        silentTracksSummary: String
    ): String {
        flushPendingWrites()
        ensureBtProfileProxies()

        val nowZoned = ZonedDateTime.now(ZoneId.systemDefault())
        val pkgInfo = runCatching {
            appContext.packageManager.getPackageInfo(appContext.packageName, 0)
        }.getOrNull()
        val versionName = pkgInfo?.versionName ?: "unknown"
        val versionCode = pkgInfo?.longVersionCode ?: -1L

        val btPerm = hasBtConnectPermission()
        val notifPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val a11ySettingsEnabled = MarcoPoloAccessibilityService.isEnabledInSettings(appContext)
        val batteryUnrestricted = powerManager.isIgnoringBatteryOptimizations(appContext.packageName)
        val keyguardLocked = runCatching {
            (appContext.getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager)?.isKeyguardLocked
        }.getOrNull()

        val mpPkgInfo = queryInstalledVersion("co.happybits.marcopolo")
        val spPkgInfo = queryInstalledVersion("com.cliffweitzman.speechify2")
        val ghPkgInfo = queryInstalledVersion("com.google.android.projection.gearhead")

        val availComm = runCatching { audioManager.availableCommunicationDevices }
            .getOrElse { emptyList() }
        val outDevices = runCatching { audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList() }
            .getOrElse { emptyList() }
        val playbacks = runCatching { audioManager.activePlaybackConfigurations }
            .getOrElse { emptyList() }
        val recordings = runCatching { audioManager.activeRecordingConfigurations }
            .getOrElse { emptyList() }

        return buildString(64 * 1024) {
            appendLine("==================================================================")
            appendLine("CAR AUDIO BRIDGE — DIAGNOSTIC REPORT")
            appendLine("==================================================================")
            appendLine("Generated: ${ ISO_OFFSET_FMT.format(nowZoned) }")
            appendLine("Uptime (elapsedRealtime): ${String.format(Locale.US, "%.3f s", SystemClock.elapsedRealtime() / 1000.0)}")
            appendLine("App Version: $versionName (code $versionCode) [${appContext.packageName}]")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.PRODUCT} / ${Build.DEVICE})")
            appendLine("Android OS: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}) — ${Build.DISPLAY}")
            appendLine()
            appendLine("--- Companion App Versions ---")
            appendLine("Marco Polo (co.happybits.marcopolo): $mpPkgInfo")
            appendLine("Speechify (com.cliffweitzman.speechify2): $spPkgInfo")
            appendLine("Android Auto / Gearhead: $ghPkgInfo")
            appendLine()
            appendLine("--- Permissions & System Setup ---")
            appendLine("BLUETOOTH_CONNECT granted: $btPerm")
            appendLine("POST_NOTIFICATIONS granted: $notifPerm")
            appendLine("Accessibility enabled in Settings: $a11ySettingsEnabled")
            appendLine("Accessibility service currently bound: $accessibilityBound")
            appendLine("Battery optimization unrestricted: $batteryUnrestricted")
            appendLine("Screen interactive (awake): ${powerManager.isInteractive}, Keyguard locked: $keyguardLocked")
            appendLine()
            appendLine("--- Active Bridge Configuration ---")
            appendLine("autoDetectEnabled=${config.autoDetectEnabled}, enableMarcoPolo=${config.enableMarcoPolo}, enableSpeechify=${config.enableSpeechify}")
            appendLine("routingMode=${config.routingMode}, scoTiming=${config.scoTiming}")
            appendLine("keepPlayingInBackground=${config.keepPlayingInBackground}, onlyWhenAaConnected=${config.onlyWhenAndroidAutoConnected}, resumeMediaOnExit=${config.resumeMediaOnExit}")
            appendLine("preferredBtIdentifier=\"${DiagnosticFormat.redactMacAddress(config.preferredBtIdentifier)}\"")
            appendLine("exitGraceMs=${config.exitGraceMs}, playbackGapGraceMs=${config.playbackGapGraceMs}, marcoPoloClipHoldMs=${config.marcoPoloClipHoldMs}, idleForegroundTimeoutMs=${config.idleForegroundTimeoutMs}, aaConnectSettleMs=${config.aaConnectSettleMs}")
            appendLine()
            appendLine("==================================================================")
            appendLine("LIVE POLICY, AUDIO & BLUETOOTH SNAPSHOT")
            appendLine("==================================================================")
            appendLine("Android Auto connected: $androidAutoConnected")
            appendLine("PolicySnapshot: hold=${snapshot.shouldHoldBridge}, btComm=${snapshot.shouldEngageBtCommRoute}, silentMedia=${snapshot.shouldPlaySilentMediaKeepalive}, activeApp=${snapshot.activeApp}, fgApp=${snapshot.foregroundApp}, bgApp=${snapshot.backgroundLatchedApp}, manual=${snapshot.manualHold}, inGrace=${snapshot.inExitGrace} (${snapshot.graceRemainingMs}ms), inCall=${snapshot.yieldingToPhoneCall}, reason=\"${snapshot.reason}\"")
            appendLine("Policy Internals: $policyDebugSummary")
            appendLine("SilentTrackPlayer: $silentTracksSummary")
            appendLine()
            appendLine("AudioManager.mode: ${runCatching { DiagnosticFormat.audioModeName(audioManager.mode) }.getOrDefault("err")}")
            appendLine("AudioManager.communicationDevice: ${runCatching { describeAudioDevice(audioManager.communicationDevice) }.getOrDefault("err")}")
            appendLine("AudioManager.isBluetoothScoOn: ${runCatching { audioManager.isBluetoothScoOn }.getOrDefault(false)}")
            appendLine("AudioManager.isBluetoothScoAvailableOffCall: ${runCatching { audioManager.isBluetoothScoAvailableOffCall }.getOrDefault(false)}")
            appendLine("AudioManager.isSpeakerphoneOn: ${runCatching { audioManager.isSpeakerphoneOn }.getOrDefault(false)}")
            appendLine("AudioManager.isMusicActive: ${runCatching { audioManager.isMusicActive }.getOrDefault(false)}")
            appendLine("Bluetooth HFP Headset Profile: ${describeHfpAudioLinks()}")
            appendLine("Bluetooth A2DP Media Profile: ${describeA2dpLinks()}")
            appendLine()
            appendLine("--- Stream Volumes ---")
            appendLine(describeStreamVolume("STREAM_VOICE_CALL(0)", AudioManager.STREAM_VOICE_CALL))
            appendLine(describeStreamVolume("STREAM_BLUETOOTH_SCO(6)", 6))
            appendLine(describeStreamVolume("STREAM_MUSIC(3)", AudioManager.STREAM_MUSIC))
            appendLine(describeStreamVolume("STREAM_ACCESSIBILITY(10)", AudioManager.STREAM_ACCESSIBILITY))
            appendLine(describeStreamVolume("STREAM_NOTIFICATION(5)", AudioManager.STREAM_NOTIFICATION))
            appendLine()
            appendLine("--- Available Communication Devices (${availComm.size}) ---")
            if (availComm.isEmpty()) {
                appendLine("  (none)")
            } else {
                availComm.forEach { dev -> appendLine("  - ${describeAudioDevice(dev)}") }
            }
            appendLine()
            appendLine("--- All Output Audio Devices (${outDevices.size}) ---")
            if (outDevices.isEmpty()) {
                appendLine("  (none)")
            } else {
                outDevices.forEach { dev -> appendLine("  - ${describeAudioDevice(dev)}") }
            }
            appendLine()
            appendLine("--- Active AudioPlaybackConfigurations (${playbacks.size}) ---")
            if (playbacks.isEmpty()) {
                appendLine("  (none)")
            } else {
                playbacks.forEachIndexed { idx, p ->
                    appendLine("  [$idx] ${describePlaybackConfig(p)}")
                }
            }
            appendLine()
            appendLine("--- Active AudioRecordingConfigurations (${recordings.size}) ---")
            if (recordings.isEmpty()) {
                appendLine("  (none)")
            } else {
                recordings.forEachIndexed { idx, r ->
                    appendLine("  [$idx] ${describeRecordingConfig(r)}")
                }
            }
            appendLine()
            appendLine("==================================================================")
            appendLine("PERSISTENT EVENT TIMELINE")
            appendLine("==================================================================")
            appendLine(store.readAllChronological())
            appendLine()
            appendLine("==================================================================")
            appendLine("OWN-PROCESS LOGCAT TAIL (PID ${Process.myPid()})")
            appendLine("==================================================================")
            appendLine(captureOwnPidLogcat())
        }
    }

    private fun describeStreamVolume(label: String, streamType: Int): String {
        return runCatching {
            val cur = audioManager.getStreamVolume(streamType)
            val min = audioManager.getStreamMinVolume(streamType)
            val max = audioManager.getStreamMaxVolume(streamType)
            val muted = audioManager.isStreamMute(streamType)
            "  $label: vol=$cur/$max (min=$min, muted=$muted)"
        }.getOrElse {
            "  $label: unavailable (${it.javaClass.simpleName})"
        }
    }

    private fun queryInstalledVersion(pkg: String): String {
        return runCatching {
            val info = appContext.packageManager.getPackageInfo(pkg, 0)
            "${info.versionName ?: "?"} (code ${info.longVersionCode})"
        }.getOrDefault("not installed / not visible")
    }

    private fun captureOwnPidLogcat(): String {
        return runCatching {
            val pid = Process.myPid().toString()
            val proc = ProcessBuilder(
                "logcat",
                "-d",
                "-t",
                "250",
                "-v",
                "time",
                "--pid=$pid"
            ).redirectErrorStream(true).start()

            val lines = mutableListOf<String>()
            proc.inputStream.bufferedReader(StandardCharsets.UTF_8).useLines { seq ->
                seq.forEach { line ->
                    lines.add(DiagnosticFormat.redactMacAddress(line))
                    if (lines.size > 300) {
                        lines.removeAt(0)
                    }
                }
            }
            if (!proc.waitFor(1_500L, TimeUnit.MILLISECONDS)) {
                proc.destroyForcibly()
            }
            if (lines.isEmpty()) "(logcat empty)" else lines.joinToString("\n")
        }.getOrElse { e ->
            "(logcat unavailable: ${e.javaClass.simpleName}: ${e.message})"
        }
    }

    private fun hasBtConnectPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.BLUETOOTH_CONNECT
        ) == PackageManager.PERMISSION_GRANTED

    companion object {
        private const val TAG = "CABDiag"

        private val WALL_LINE_FMT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        private val WALL_SHORT_FMT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)
        private val ISO_OFFSET_FMT: DateTimeFormatter =
            DateTimeFormatter.ISO_OFFSET_DATE_TIME
        private val FILE_TS_FMT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.US)

        fun exportTimestampSuffix(): String =
            FILE_TS_FMT.format(Instant.now().atZone(ZoneId.systemDefault()))

        @Volatile
        private var instance: BridgeDiagnosticLogger? = null

        fun getInstance(context: Context): BridgeDiagnosticLogger {
            return instance ?: synchronized(this) {
                instance ?: BridgeDiagnosticLogger(context.applicationContext).also {
                    instance = it
                }
            }
        }
    }
}
