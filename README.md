# Car Audio Bridge (`aa-audio-bridge`)

A lightweight, 100% offline Android companion app built for **Pixel 8 + Wireless Android Auto** (and Hyundai Ioniq 5 / `gen5w-suite` head units) so **Marco Polo** video messages and **Speechify** text-to-speech / AI voice reading play cleanly through the car speakers while keeping Wireless Android Auto connected.

## Why This Exists

When connected to Wireless Android Auto on a Pixel phone:
1. **Android Auto (`Gearhead`)** captures `USAGE_MEDIA` streams over Wi-Fi (`192.168.0.1`) and suppresses Bluetooth A2DP (`Media audio`), so Spotify / YouTube Music / Audible keeps playing through the car.
2. **Marco Polo (`co.happybits.marcopolo`)** plays video messages on `USAGE_VOICE_COMMUNICATION` (`STRATEGY_PHONE`), and **Speechify (`com.cliffweitzman.speechify2`)** plays screen-reader TTS on `USAGE_ASSISTANCE_ACCESSIBILITY` (`STRATEGY_ACCESSIBILITY`) alongside its native Android Auto `USAGE_MEDIA` player. Non-AA voice/accessibility streams are not captured by Android Auto's Wi-Fi media mix, so without bridging they fall back to the Pixel's built-in speaker (`TYPE_BUILTIN_SPEAKER`) while Android Auto music keeps playing in the car.

## How It Works

1. **Unlocked-Screen & Projection-Scoped Detection (`notificationTimeout="0"` + Keyguard Check)**:
   - Uses a privacy-minimal `AccessibilityService` (`canRetrieveWindowContent="false"`, `TYPE_WINDOW_STATE_CHANGED` with zero event coalescing) paired with `KeyguardManager` lockscreen state and Jetpack `CarConnection` (`content://androidx.car.app.connection`) so it **only activates while Android Auto is projecting and the phone is unlocked**—ignoring lockscreen notification wakes, wireless charger bumps, and stale pre-drive apps.
   - Filters out non-Activity floating overlays (such as Speechify's optional floating Voice Keyboard dictation bubble) so typing in other apps never triggers car audio.
2. **Preserves Android Auto's Active Media Card & Instant Auto-Resume**:
   - Pauses Spotify / YouTube Music / Audible strictly via `AUDIOFOCUS_GAIN_TRANSIENT` without claiming `PlaybackStateCompat.STATE_PLAYING` on an Android Auto `MediaSession`, so Gearhead never evicts your music app from the car screen, never auto-resumes `Car Audio Bridge` on the next drive, and resumes music automatically on release.
   - **Speechify** exposes its own native Android Auto `MediaSession` over `USAGE_MEDIA` (streamed directly over Android Auto Wi-Fi at 48 kHz), so the bridge stays completely passive unless a non-AA speech stream (`USAGE_ASSISTANCE_ACCESSIBILITY` / `USAGE_VOICE_COMMUNICATION`) plays.
3. **Seamless Multi-Video Marco Polo Routing (`SMART_AUTO`)**:
   - Stays passive while reading Marco Polo text chat, opens Car Bluetooth (`TYPE_BLUETOOTH_SCO` / `TYPE_BLE_HEADSET`) as soon as a video message plays, keeps HFP SCO warm for `10 s` between clips while Marco Polo stays on screen (avoiding Gen5W's `1.23 s` `MicomAudioService` call-mute when switching videos), coalesces per-clip speakerphone resets with a self-healing sliding window so back-to-back videos never fall back to the phone speaker, and auto-releases `10 s` after the last video ends (`2 s` when swiping Home or locking the screen).
   - Compatible out-of-the-box with `gen5w-suite`'s `ParkSession` and `FocusGuard` (`3.0 s` startup settle).
4. **Long-Form Background & Screen-Off Continuity**:
   - Keeps Car Bluetooth routing alive if the Pixel screen locks mid-Polo or mid-TTS stream, **and** if you swipe Home or switch to another app while non-AA speech continues playing in the background (bridging inter-paragraph synthesis gaps), yielding immediately if you press Play on any Android Auto media app.

## Zero Network / Minimal Permissions

- **No `INTERNET` permission** — 100% offline.
- **No `RECORD_AUDIO` or `CAMERA` permission**.
- **No screen-reading capability** (`canRetrieveWindowContent="false"`).

## One-Time Pixel 8 Setup (~60 Seconds)

1. **Install the APK** (`car-audio-bridge-v1.4.0.apk`) on the Pixel 8 (or run `adb install -r app/build/outputs/apk/release/app-release.apk`).
2. Open **Car Audio Bridge** and follow the setup card:
   - **Step 1 — Grant Permissions**: Tap **Grant Permissions** to allow **Nearby devices** (`BLUETOOTH_CONNECT`) and **Notifications**.
   - **Step 2 — Enable Auto-Detect (Accessibility)**:
     - *Note for sideloaded APKs on Pixel (Android 13+)*: If the Accessibility toggle says **"Restricted setting"**, tap **1. App Info** in the app → tap the top-right **⋮** menu → tap **Allow restricted settings**, then tap **2. Accessibility** and turn on **Car Audio Bridge**. *(Installing via `adb install` skips Android's restricted-setting step automatically.)*
   - **Step 3 — Unrestricted Battery**: Tap **Open App Battery Settings** → **App battery usage** → select **Unrestricted**.
   - **Step 4 — Optional Android Auto Car Screen Tile**: To also show manual Hold/Release browse items directly on the Ioniq 5's Android Auto screen, open **Android Auto Settings** → scroll to the bottom and tap **Version** 10 times → tap top-right **⋮** → **Developer settings** → check **Unknown sources**.

You can also add the **Car Audio Bridge** Quick Settings tile in the Pixel notification shade for 1-tap manual control anytime.

## Offline Diagnostics & Flight Recorder (`v1.4.0+`)

- Continuously records a bounded (`1 MB` rotating) local event timeline covering:
  - Decoded `AudioPlaybackConfiguration` and `AudioRecordingConfiguration` stream attributes (`usage`, `contentType`, `flags`, `allowedCapturePolicy`)
  - Physical `AudioTrack` output routing (`AudioRouting.OnRoutingChangedListener`) for both `USAGE_VOICE_COMMUNICATION` and `USAGE_MEDIA`
  - `AudioManager` mode, `communicationDevice` changes, speakerphone override re-assertions, stream volumes, and `AudioFocus` transitions
  - Bluetooth HFP eSCO (`ACTION_SCO_AUDIO_STATE_UPDATED` / `BluetoothHeadset.isAudioConnected`) and A2DP profile states (with hardware MAC octets automatically redacted)
  - `CarConnection` projection states, `KeyguardManager` lockscreen state, `AccessibilityService` foreground transitions, and Android Auto `MediaSession` actions
- **Capture & Export**:
  - Tap **Log Audio Issue Snapshot** directly on the Android Auto browse screen (or **Mark Issue** in the phone app) to stamp a live audio/Bluetooth routing dump at the exact moment an issue occurs.
  - Tap **Share Log** (or **Save** / **Copy**) in the **Diagnostics & Flight Recorder** card to export `car-audio-bridge-log-<timestamp>.txt` completely offline via Android's system share sheet.

## Building & Testing

```bash
./gradlew testDebugUnitTest lintDebug assembleDebug assembleRelease
```

Output APKs:
- `app/build/outputs/apk/debug/app-debug.apk`
- `app/build/outputs/apk/release/app-release.apk`
