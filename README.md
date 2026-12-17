# Car Audio Bridge (`aa-audio-bridge`)

A lightweight, 100% offline Android companion app built for **Pixel 8 + Wireless Android Auto** (and Hyundai Ioniq 5 / `gen5w-suite` head units) so **Marco Polo** video messages and **Speechify** text-to-speech / AI voice reading play cleanly through the car speakers while keeping Wireless Android Auto connected.

## Why This Exists

When connected to Wireless Android Auto on a Pixel phone:
1. **Android Auto (`Gearhead`)** captures `USAGE_MEDIA` streams over its `CarVirtualDevice` / `TYPE_REMOTE_SUBMIX` Wi-Fi mix (`192.168.0.1`, fixed full-scale volume) and suppresses Bluetooth A2DP (`Media audio`), so Spotify / YouTube Music / Speechify AA play through the car speakers even when the phone speaker's `STREAM_MUSIC` volume is `0/25`.
2. **Marco Polo (`co.happybits.marcopolo` `0.605.0+`)** plays video messages on `USAGE_MEDIA` (`CONTENT_TYPE_SPEECH`, with capture blocked via `ALLOW_CAPTURE_BY_NONE`), and **Speechify (`com.cliffweitzman.speechify2`)** plays screen-reader TTS on `USAGE_ASSISTANCE_ACCESSIBILITY` (`STRATEGY_ACCESSIBILITY`) alongside its native Android Auto `USAGE_MEDIA` player. Because Android Auto's Wi-Fi mix cannot capture Marco Polo's privacy-protected stream, Marco Polo falls back to the Pixel's built-in speaker (`TYPE_BUILTIN_SPEAKER`—or complete silence if phone `STREAM_MUSIC` is `0/25`) unless bridged to Car Bluetooth.

## How It Works

1. **Unlocked Phone-Display & Projection-Scoped Detection (`Display.DEFAULT_DISPLAY` + Keyguard Check)**:
   - Uses a privacy-minimal `AccessibilityService` (`canRetrieveWindowContent="false"`, `TYPE_WINDOW_STATE_CHANGED` with `notificationTimeout="0"`) filtered strictly to `Display.DEFAULT_DISPLAY` alongside `KeyguardManager` and Jetpack `CarConnection` (`content://androidx.car.app.connection`) so Android Auto's virtual car display (`CarVirtualDeviceActivity` / car-screen Maps & Gearhead overlays), lockscreen wakes, and floating bubbles never clobber the phone's foreground app state.
2. **Zero-Interference Android Auto Car Controls (`CarAppService` + `CarAppExtender`, No `MediaSession` Contention)**:
   - Deliberately avoids registering an Android Auto `<uses name="media" />` `MediaSession` or `STATE_PLAYING` (which would command Gearhead to stream Wi-Fi `GAL AUDIO_CHANNEL_MEDIA` simultaneously with Bluetooth HFP eSCO, causing choppy audio and head-unit `CarAudioFocus` focus revocations).
   - Instead uses Jetpack Car App Library (`<uses name="template" />`, `BridgeCarAppService` + `CarAppExtender`) to surface a **Marco Polo Audio Active** car notification card (with 1-tap **Pause / Resume** and **Release** buttons) and a live-updating **Car Audio Bridge** car screen (`PaneTemplate`) while keeping Spotify / YouTube Music / Speechify AA undisturbed in Coolwalk's media slot:
     - **Pause** pauses Marco Polo playback in place (via transient `AudioFocusRequest` overlay) and exits Car Bluetooth HFP call mode.
     - **Resume** re-opens Car Bluetooth HFP and unpauses Marco Polo right where it left off (or auto-syncs if resumed directly on the phone).
     - **Release** stops/yields the bridge immediately so Android Auto music resumes.
   - **Speechify** exposes its own native Android Auto `USAGE_MEDIA` player (`CONTENT_TYPE_SPEECH`, streamed over AA Wi-Fi at 48 kHz), so `Car Audio Bridge` stays completely passive for Speechify's `USAGE_MEDIA` streams and only bridges non-AA accessibility/voice streams.
3. **Seamless Multi-Video & Recording Marco Polo Routing (`SMART_AUTO`)**:
   - Stays passive while reading Marco Polo text chat (even if Spotify or Speechify AA is playing in the background), then detects Marco Polo's `USAGE_MEDIA` (`CONTENT_TYPE_SPEECH` / `CONTENT_TYPE_MOVIE`) playback and `CAMCORDER` / `MIC` video recording, engaging `MODE_IN_COMMUNICATION` + `setCommunicationDevice(carBtDevice)` so AOSP `Engine::remapStrategyFromContext` routes Marco Polo over Car Bluetooth HFP (`TYPE_BLUETOOTH_SCO` / `TYPE_BLE_HEADSET`).
   - Automatically ensures `STREAM_MUSIC` on `DEVICE_OUT_BLUETOOTH_SCO` is audible (`~80%`) once Bluetooth HFP audio connects (without altering the phone speaker's `0/25` volume), avoids stealing `AudioFocus` from Marco Polo's active player mid-clip, keeps HFP SCO warm for `10 s` between clips, and auto-releases `10 s` after the last clip (`2 s` on Home or screen lock).
   - Compatible out-of-the-box with `gen5w-suite`'s `ParkSession` and `FocusGuard` (`3.0 s` startup settle).
4. **Long-Form Background & Screen-Off Continuity**:
   - Keeps Car Bluetooth routing alive if the Pixel screen locks mid-Polo or mid-TTS stream, **and** if you swipe Home or switch to another app while Marco Polo or non-AA speech continues playing in the background, yielding immediately if you press Play on any Android Auto media app.

## Zero Network / Minimal Permissions

- **No `INTERNET` permission** — 100% offline.
- **No `RECORD_AUDIO` or `CAMERA` permission**.
- **No screen-reading capability** (`canRetrieveWindowContent="false"`).

## One-Time Pixel 8 Setup (~60 Seconds)

1. **Install the APK** (`car-audio-bridge-v1.7.1.apk`) on the Pixel 8 (or run `adb install -r app/build/outputs/apk/release/app-release.apk`).
2. Open **Car Audio Bridge** and follow the setup card:
   - **Step 1 — Grant Permissions**: Tap **Grant Permissions** to allow **Nearby devices** (`BLUETOOTH_CONNECT`) and **Notifications**.
   - **Step 2 — Enable Auto-Detect (Accessibility)**:
     - *Note for sideloaded APKs on Pixel (Android 13+)*: If the Accessibility toggle says **"Restricted setting"**, tap **1. App Info** in the app → tap the top-right **⋮** menu → tap **Allow restricted settings**, then tap **2. Accessibility** and turn on **Car Audio Bridge**. *(Installing via `adb install` skips Android's restricted-setting step automatically.)*
   - **Step 3 — Unrestricted Battery**: Tap **Open App Battery Settings** → **App battery usage** → select **Unrestricted**.
   - **Step 4 — Enable Android Auto Unknown Sources**: So Android Auto displays the **Car Audio Bridge** car control app and **Marco Polo Audio Active** notification controls on the Ioniq 5 screen, open **Android Auto Settings** → scroll to the bottom and tap **Version** 10 times → tap top-right **⋮** → **Developer settings** → check **Unknown sources**.
   - **Step 5 — Turn Off Marco Polo Privacy Mode**: Open **Marco Polo** → **Settings** (gear icon) → **Advanced** → turn **OFF Privacy Mode**. *(Wireless Android Auto disconnects Bluetooth A2DP ~120 seconds into a drive while keeping Bluetooth HFP active; leaving Marco Polo's raise-to-ear Privacy Mode enabled causes its proximity sensor to auto-pause videos after ~0.4 s whenever the phone is not held to your ear.)*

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
