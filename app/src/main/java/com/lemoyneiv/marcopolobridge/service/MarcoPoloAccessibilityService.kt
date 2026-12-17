package com.lemoyneiv.marcopolobridge.service

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.provider.Settings
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import androidx.core.content.ContextCompat
import com.lemoyneiv.marcopolobridge.audio.AudioBridgeController
import com.lemoyneiv.marcopolobridge.core.BridgePolicy
import com.lemoyneiv.marcopolobridge.core.WatchedApp

/**
 * Privacy-minimal foreground app detector (`canRetrieveWindowContent="false"`,
 * `notificationTimeout="0"` so Home/Launcher transitions are never coalesced away).
 * Observes `TYPE_WINDOW_STATE_CHANGED` on the phone's primary display (`Display.DEFAULT_DISPLAY`)
 * plus screen/Keyguard unlock broadcasts solely to detect when Marco Polo or Speechify enters or
 * leaves an unlocked foreground phone screen.
 */
class MarcoPoloAccessibilityService : AccessibilityService() {

    private lateinit var controller: AudioBridgeController
    private var screenReceiverRegistered = false
    private var lastLoggedWindowKey: String = ""

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            when (action) {
                Intent.ACTION_SCREEN_ON,
                Intent.ACTION_SCREEN_OFF,
                Intent.ACTION_USER_PRESENT -> {
                    val shortName = action.substringAfterLast('.')
                    controller.syncScreenInteractiveState("broadcast:$shortName")
                }
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        controller = AudioBridgeController.getInstance(this)
        controller.onAccessibilityBoundChanged(true)

        if (!screenReceiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            ContextCompat.registerReceiver(
                this,
                screenReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            screenReceiverRegistered = true
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        val cls = event.className?.toString().orEmpty()
        val displayId = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            event.displayId
        } else {
            Display.DEFAULT_DISPLAY
        }

        // Always keep Keyguard / screen-unlock state synchronized first
        controller.syncScreenInteractiveState("windowEvent")

        // Ignore Android Auto car-screen virtual display events (displayId != DEFAULT_DISPLAY)
        // and Gearhead's CarVirtualDeviceActivity host so touching the car head-unit screen or
        // Maps updating on the car screen never clobbers the phone's foreground app state!
        if ((displayId != Display.DEFAULT_DISPLAY && displayId != Display.INVALID_DISPLAY) ||
            cls.contains("CarVirtualDeviceActivity", ignoreCase = true)
        ) {
            val ignoreKey = "vdisp:$displayId/$pkg/$cls"
            if (ignoreKey != lastLoggedWindowKey) {
                lastLoggedWindowKey = ignoreKey
                controller.diagnostics.log(
                    "A11Y",
                    "Ignored car/virtual display window (displayId=$displayId): pkg=$pkg cls=$cls fullScreen=${event.isFullScreen}"
                )
            }
            return
        }

        // Ignore background Toasts or PopupWindows from other apps (e.g. Spotify/Maps toast)
        // so they never falsely look like the user switched away from Marco Polo or Speechify.
        if (cls.contains("Toast", ignoreCase = true) ||
            cls.contains("PopupWindow", ignoreCase = true)
        ) {
            return
        }

        // Ignore our own notification action trampolines if a watched app is open underneath
        if (pkg == packageName && cls.isEmpty()) return

        val watched = WatchedApp.fromPackage(pkg)
        val currentFgWatched = controller.status.value.snapshot.foregroundApp

        // Speechify has an optional floating "Voice Keyboard" dictation bubble that can appear
        // over other apps when tapping text fields. Only enter a watched app when the window
        // is full-screen or a declared Activity in its manifest.
        if (watched != null && currentFgWatched != watched) {
            if (!event.isFullScreen &&
                !cls.contains("Activity", ignoreCase = true) &&
                !isDeclaredActivity(pkg, cls)
            ) {
                controller.diagnostics.log(
                    "A11Y",
                    "Ignored non-activity window for ${watched.displayName}: pkg=$pkg cls=$cls fullScreen=${event.isFullScreen}"
                )
                return
            }
        }

        // Conversely, while a watched app IS open on the phone, ignore non-fullscreen, non-Activity
        // FrameLayout/View updates from background or projection packages (such as Gearhead or Maps)
        // so they never falsely clear foregroundApp mid-video.
        if (watched == null && currentFgWatched != null && !BridgePolicy.isTransientOverlay(pkg)) {
            if (!event.isFullScreen &&
                !cls.contains("Activity", ignoreCase = true) &&
                !isDeclaredActivity(pkg, cls)
            ) {
                val bgKey = "bgOverlay:$pkg/$cls"
                if (bgKey != lastLoggedWindowKey) {
                    lastLoggedWindowKey = bgKey
                    controller.diagnostics.log(
                        "A11Y",
                        "Ignored non-fullscreen background window while ${currentFgWatched.displayName} active: pkg=$pkg cls=$cls displayId=$displayId"
                    )
                }
                return
            }
        }

        val winKey = if (watched != null) "$pkg/$cls/${event.isFullScreen}" else pkg
        if (winKey != lastLoggedWindowKey) {
            lastLoggedWindowKey = winKey
            val overlay = BridgePolicy.isTransientOverlay(pkg)
            controller.diagnostics.log(
                "A11Y",
                "Window state -> pkg=$pkg cls=$cls displayId=$displayId fullScreen=${event.isFullScreen} watched=${watched?.name ?: "none"} transientOverlay=$overlay"
            )
        }

        controller.onForegroundWindowChanged(pkg)
    }

    private fun isDeclaredActivity(pkg: String, cls: String): Boolean {
        if (cls.isBlank()) return false
        return runCatching {
            val fqcn = if (cls.startsWith(".")) "$pkg$cls" else cls
            packageManager.getActivityInfo(ComponentName(pkg, fqcn), 0)
            true
        }.getOrDefault(false)
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onUnbind(intent: Intent?): Boolean {
        cleanup()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        cleanup()
        super.onDestroy()
    }

    private fun cleanup() {
        if (screenReceiverRegistered) {
            screenReceiverRegistered = false
            runCatching { unregisterReceiver(screenReceiver) }
        }
        if (::controller.isInitialized) {
            controller.onAccessibilityBoundChanged(false)
        }
    }

    companion object {
        fun isEnabledInSettings(context: Context): Boolean {
            val expected = ComponentName(context, MarcoPoloAccessibilityService::class.java)
            val enabledServices = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            return enabledServices.split(':')
                .mapNotNull { ComponentName.unflattenFromString(it) }
                .any { it == expected }
        }
    }
}
