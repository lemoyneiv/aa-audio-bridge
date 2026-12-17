package com.lemoyneiv.marcopolobridge.car

import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarColor
import androidx.car.app.model.CarIcon
import androidx.car.app.model.Pane
import androidx.car.app.model.PaneTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.car.app.versioning.CarAppApiLevels
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.lemoyneiv.marcopolobridge.R
import com.lemoyneiv.marcopolobridge.audio.AudioBridgeController
import com.lemoyneiv.marcopolobridge.audio.BridgeRuntimeStatus
import com.lemoyneiv.marcopolobridge.core.RoutingMode
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class BridgeCarScreen(
    carContext: CarContext,
    private val controller: AudioBridgeController
) : Screen(carContext) {

    private var statusJob: Job? = null

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                statusJob?.cancel()
                statusJob = owner.lifecycleScope.launch {
                    controller.status.collect {
                        invalidate()
                    }
                }
            }

            override fun onStop(owner: LifecycleOwner) {
                statusJob?.cancel()
                statusJob = null
            }
        })
    }

    override fun onGetTemplate(): Template {
        val st = controller.status.value
        val pauseIcon = buildResourceCarIcon(R.drawable.ic_action_pause)
        val playIcon = buildResourceCarIcon(R.drawable.ic_action_play)
        val releaseIcon = buildResourceCarIcon(R.drawable.ic_action_release)

        return buildPaneTemplate(
            status = st,
            carApiLevel = carContext.carAppApiLevel,
            pauseIcon = pauseIcon,
            playIcon = playIcon,
            releaseIcon = releaseIcon,
            onPause = { controller.onCarCardPauseRequested("carApp.pause") },
            onResume = { controller.onCarCardPlayRequested("carApp.resume") },
            onHold = { controller.setManualHold(true, source = "carApp.hold") },
            onRelease = { controller.onCarCardReleaseRequested("carApp.release") },
            onToggleMode = {
                val nextMode = if (st.config.routingMode == RoutingMode.SMART_AUTO) {
                    RoutingMode.AA_MEDIA_HOLD_ONLY
                } else {
                    RoutingMode.SMART_AUTO
                }
                controller.preferences.setRoutingMode(nextMode)
            },
            onMarkLog = {
                controller.recordDiagnosticMarker("AndroidAutoCarScreen")
                runCatching {
                    CarToast.makeText(
                        carContext,
                        "Saved audio snapshot to diagnostic log",
                        CarToast.LENGTH_SHORT
                    ).show()
                }
            }
        )
    }

    private fun buildResourceCarIcon(resId: Int): CarIcon? {
        return runCatching {
            CarIcon.Builder(IconCompat.createWithResource(carContext, resId)).build()
        }.getOrNull()
    }

    companion object {
        fun buildPaneTemplate(
            status: BridgeRuntimeStatus,
            carApiLevel: Int,
            pauseIcon: CarIcon? = null,
            playIcon: CarIcon? = null,
            releaseIcon: CarIcon? = null,
            onPause: () -> Unit,
            onResume: () -> Unit,
            onHold: () -> Unit,
            onRelease: () -> Unit,
            onToggleMode: () -> Unit,
            onMarkLog: () -> Unit
        ): PaneTemplate {
            val snap = status.snapshot
            val active = snap.shouldHoldBridge
            val paused = snap.carCardPaused
            val appName = snap.activeApp?.displayName ?: snap.foregroundApp?.displayName
            val btName = status.activeBtDeviceName ?: "Car Bluetooth"
            val supportsPrimaryFlag = carApiLevel >= CarAppApiLevels.LEVEL_4

            val headline = when {
                active && paused -> "${appName ?: "Car Audio"} (Paused)"
                active -> "${appName ?: "Car Audio Hold"} Audio Active"
                status.androidAutoConnected -> "Armed — Ready for Marco Polo & Speechify"
                else -> "Standby — Waiting for Android Auto"
            }
            val subline = when {
                active && paused -> "Car Bluetooth call mode off • Tap Resume to continue"
                active -> "Routing to $btName • ${snap.reason}"
                else -> "Target: $btName • ${snap.reason}"
            }

            val modeText = if (status.config.routingMode == RoutingMode.SMART_AUTO) {
                "Car Bluetooth (HFP) + Pause AA Music"
            } else {
                "Pause AA Media Only"
            }

            val paneBuilder = Pane.Builder()
                .addRow(
                    Row.Builder()
                        .setTitle(headline)
                        .addText(subline)
                        .build()
                )
                .addRow(
                    Row.Builder()
                        .setTitle("Routing Mode")
                        .addText(modeText)
                        .build()
                )

            if (active && paused) {
                val resumeBtn = Action.Builder()
                    .setTitle("Resume")
                    .apply {
                        if (playIcon != null) setIcon(playIcon)
                        if (supportsPrimaryFlag) {
                            setFlags(Action.FLAG_PRIMARY)
                            setBackgroundColor(CarColor.GREEN)
                        }
                    }
                    .setOnClickListener(onResume)
                    .build()
                val releaseBtn = Action.Builder()
                    .setTitle("Release Audio")
                    .apply { if (releaseIcon != null) setIcon(releaseIcon) }
                    .setOnClickListener(onRelease)
                    .build()
                paneBuilder.addAction(resumeBtn)
                paneBuilder.addAction(releaseBtn)
            } else if (active) {
                val pauseBtn = Action.Builder()
                    .setTitle("Pause")
                    .apply {
                        if (pauseIcon != null) setIcon(pauseIcon)
                        if (supportsPrimaryFlag) {
                            setFlags(Action.FLAG_PRIMARY)
                        }
                    }
                    .setOnClickListener(onPause)
                    .build()
                val releaseBtn = Action.Builder()
                    .setTitle("Release Audio")
                    .apply { if (releaseIcon != null) setIcon(releaseIcon) }
                    .setOnClickListener(onRelease)
                    .build()
                paneBuilder.addAction(pauseBtn)
                paneBuilder.addAction(releaseBtn)
            } else {
                val holdBtn = Action.Builder()
                    .setTitle("Hold Audio Now")
                    .apply {
                        if (playIcon != null) setIcon(playIcon)
                        if (supportsPrimaryFlag) {
                            setFlags(Action.FLAG_PRIMARY)
                        }
                    }
                    .setOnClickListener(onHold)
                    .build()
                val modeBtn = Action.Builder()
                    .setTitle("Switch Mode")
                    .setOnClickListener(onToggleMode)
                    .build()
                paneBuilder.addAction(holdBtn)
                paneBuilder.addAction(modeBtn)
            }

            val actionStrip = ActionStrip.Builder()
                .addAction(
                    Action.Builder()
                        .setTitle("Log Issue")
                        .setOnClickListener(onMarkLog)
                        .build()
                )
                .build()

            return PaneTemplate.Builder(paneBuilder.build())
                .setTitle("Car Audio Bridge")
                .setHeaderAction(Action.APP_ICON)
                .setActionStrip(actionStrip)
                .build()
        }
    }
}
