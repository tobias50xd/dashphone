# Dashphone

Dashphone turns a second Android phone into a Bluetooth-controlled camera. Install the same APK on both phones, choose **Master** on the controller and **Client** on the camera phone, pair them once, and control recording while the client screen is off.

Dashphone uses Bluetooth Classic RFCOMM only. It does not need internet access, Wi-Fi, a hotspot, or both phones on the same network.

## Features

- One APK with selectable Master and Client roles.
- Secure Android Bluetooth bonding plus an attended six-digit in-app verification code.
- Trusted-peer enforcement: the client rejects RFCOMM connections from every device except the saved master.
- Start and stop the rear camera remotely.
- Start and stop video recording remotely.
- Take JPEG photos, including during recording when the client camera supports that use-case combination.
- Show the live rear-camera feed on the client for the full recording, or for 10 seconds after a standalone photo.
- Choose from the recording qualities reported by the client: 4K, 1080p, 720p, or 480p.
- Select 1× or the detected ultrawide factor, such as 0.5× or 0.6×. Separate rear camera IDs are supported.
- Target 30 fps with quality-oriented bitrates (48 Mbps at 4K SDR) and offer optional electronic video stabilization where the camera reports support.
- Optionally record HLG 10-bit HDR only on lens/quality combinations advertised by the client camera.
- Follow the phone's physical orientation, even when display rotation is locked, so a landscape mount produces correctly oriented media.
- Use a full 16:9 client preview instead of the camera's default 4:3 stream; when stabilization is enabled, match its stabilized recording crop where supported.
- Split long recording sessions into sequential one-hour files.
- Automatically enable CameraX Low Light Boost for brighter night video when the selected camera and Android camera HAL support it.
- Enable or disable microphone audio from the master.
- Client battery, free-storage, connection, camera, recording, and error status on the master.
- Screen-off client operation through an Android foreground service.
- Standby restoration after reboot, subject to Android and phone-manufacturer restrictions.
- Photos saved to `Pictures/Dashphone` and videos to `Movies/Dashphone` through MediaStore, so they appear in the client Gallery.

Live video preview and media transfer to the master are intentionally not included. Bluetooth provides enough bandwidth for commands and status, but not a dependable camera-quality live stream.

## Safety and Android behavior

Dashphone does not silently activate a camera after installation or reboot.

- The client user must grant camera permission and tap **Arm client** while the app is visible.
- Android displays an ongoing foreground-service notification while the client is waiting or armed.
- Android displays its camera/microphone privacy indicators while those sensors are in use.
- The notification contains local **Stop recording** and **Disarm** actions.
- Disarming stops active recording, releases the camera, and prevents further remote camera commands.
- After a reboot or if Android kills the service, Bluetooth standby may return automatically, but the camera remains unarmed until the user opens the client and taps **Arm client** again.

This arming behavior is required by current Android background camera and microphone restrictions.

## Requirements

- Two Android phones with Bluetooth Classic support.
- Android 10/API 29 or newer on both phones.
- Bluetooth, camera, notification, and **Show capture preview** permissions on the client.
- Nearby-device permissions on both phones.
- Microphone permission on the client only if recorded audio is wanted.
- Java 17 and Android SDK 36 to build the project.

The project targets Android 16/API 36 and uses Kotlin, Jetpack Compose, CameraX, coroutines, DataStore, MediaStore, and Kotlin serialization.

## Build

Open the repository in a recent Android Studio release, allow it to install SDK 36, and build the `app` configuration. From a terminal with `JAVA_HOME` and `ANDROID_SDK_ROOT` configured:

```bash
./gradlew testDebugUnitTest lintDebug assembleDebug
```

The debug APK is generated at:

```text
app/build/outputs/apk/debug/app-debug.apk
```

Install that same APK on both phones with Android Studio or ADB:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Create and protect a release signing configuration before distributing a release build. The repository does not contain release signing keys.

### GitHub Actions artifacts and releases

Every push to `main` or `master`, every pull request, and every manual workflow run executes the tests and release lint checks, builds a release APK, and uploads a `dashphone-<commit>` artifact. Download it from the workflow run's **Artifacts** section and install `dashphone.apk` on both phones.

Pushing a version tag such as `v0.2.0` additionally creates a GitHub Release named **Dashphone 0.2.0** with `dashphone.apk` and its SHA-256 checksum attached.

Android refuses to install a literally unsigned APK. The workflow therefore signs each release build with a disposable certificate generated inside that CI job. It uses no repository signing key or signing secret. Because every run receives a different certificate, uninstall a previous CI build before installing an APK from another run. A permanent protected signing key is required if future builds must install as in-place upgrades or be distributed through an app store.

## Pair the phones

Pairing is attended and requires both phones to be unlocked.

1. Open Dashphone on the camera phone and choose **Client**.
2. Tap **Make discoverable and find master** and approve Android's discoverability request.
3. Open Dashphone on the controller phone, choose **Master**, and tap **Find client phones**.
4. Select the client. Approve Android's Bluetooth bonding prompt on both phones.
5. On the client, tap **Make discoverable and find master**. Select the master from the live nearby-phone list; unpaired devices are included when Android reports them as discoverable.
6. Wait for the same six-digit verification code to appear on both phones.
7. Compare the codes and tap **Codes match** on both phones.

Dashphone then saves the other phone as its only trusted peer. Use **Unpair** in the app to clear that trust before pairing a different phone. Android's system Bluetooth bond can be removed separately in system settings if desired.

## Use Dashphone

On the Client:

1. Grant Nearby devices, Camera, Notifications, and **Show capture preview**. Grant Microphone if audio recording is needed.
2. Tap **Arm client** while the app is visible.
3. Confirm that the persistent Dashphone notification is present.
4. The client screen can now be locked or turned off while waiting. It wakes to show the live view when capture begins.

On the Master:

1. Wait for the connection badge to show **Connected** and the client state to show **Armed**.
2. Select a lens, recording quality, HDR, and audio setting.
3. Tap **Start camera**.
4. Use **Start recording**, **Stop recording**, or **Take photo**.
5. Tap **Stop camera** after recording is finished.

Lens and quality controls are locked during recording. Dashphone calculates the ultrawide label from the system camera metadata, so phones such as Fairphone Gen 6 can show 0.6× while other devices show 0.5×. If the Photo button is disabled during recording, that camera cannot bind CameraX video and still-image capture together at the selected configuration.

Starting a recording opens the live feed on the client and keeps its display awake until recording stops. A photo taken outside recording shows the live feed for at least 10 seconds. The preview is fitted without center-cropping, so an ultrawide stream may be letterboxed on a portrait display but retains the recorded field of view. It also shows the active lens label and has a local **Stop recording** button; the recording itself remains owned by the foreground service and is not interrupted by activity recreation.

Android treats a foreground service as background when deciding whether it may open an activity. Dashphone therefore asks the client user for Android's **Display over other apps** approval, labeled **Show capture preview** in the app. It uses that approval only to bring this visible full-screen capture preview forward over the lock screen; Dashphone does not create an invisible overlay.

Dashphone opens the same system camera devices and camera HAL used by the phone's stock camera. Android does not provide an API for embedding or remotely controlling the stock camera application itself; launching that app would require a visible screen and would break background capture.

### Road-trip quality recommendations

- Prefer the **1× main camera at 4K** in daylight for the best Fairphone Gen 6 detail and stabilization. Its main sensor is larger and has OIS plus EIS; the ultrawide has a smaller sensor and EIS only.
- Use the **0.6× ultrawide** for the wider scenic field of view when there is plenty of light. Select the highest quality that the client actually reports; fall back to 1080p if 4K is not exposed for that camera ID.
- Leave **HDR off** for the easiest editing and sharing. Enable HLG 10-bit for bright sky/land contrast only when the editing and delivery workflow is HDR-aware; HDR provides more tonal range, not extra optical detail.
- Mount the client in landscape, keep it powered, avoid direct sun on the phone, and leave airflow around it. Sustained 4K encoding is thermally demanding on every phone.
- Electronic stabilization is **off by default** to retain the ultrawide lens's widest field of view. Turn it on from the master for rough roads, preferably at 1080p/30 fps.
- One press of **Start recording** remains one logical session, but the Gallery receives numbered files such as `part001`, `part002`, and so on. A very short gap can occur while CameraX finalizes an hour-long segment and opens the next.

Dashphone requests 48 Mbps for 4K SDR, 20 Mbps for 1080p, 10 Mbps for 720p, and 4 Mbps for 480p; HDR requests 20% more. These are quality targets, and Android may adjust them to values supported by the hardware encoder. Before every segment Dashphone reserves enough free space for a full hour plus a 250 MiB safety margin. That is approximately 21.6 GB for 4K SDR, 25.9 GB for 4K HDR, or 9 GB for 1080p.

One-hour files are supported by Android's internal MediaStore volume and the CameraX Media3 muxer, but they deliberately trade recovery granularity for fewer files: an unexpected process, thermal, storage, or power failure can put the currently open hour at risk. Completed earlier hours remain separate and intact.

### Stabilization research and bumpy roads

Dashphone's master has an electronic-stabilization switch that is off by default because EIS crops the field of view. When enabled, Dashphone uses the strongest suitable real-time path that Android exposes portably: CameraX video and preview stabilization, alongside any OIS the camera HAL applies. It requests a strict 16:9 preview and recording. Enabling stabilization on both streams asks the Fairphone camera HAL for Android's WYSIWYG stabilization mode, so the preview uses the same stabilized crop as the recording. If that combined mode is unavailable, Dashphone retries with video-only stabilization and labels the preview accordingly; if that also fails, it records without falsely claiming stabilization is active. The switch controls electronic stabilization; the OEM camera HAL may still operate optical stabilization automatically because CameraX does not expose a portable OIS-off control.

[Android guarantees CameraX video stabilization](https://developer.android.com/reference/androidx/camera/video/VideoCapabilities) only through 1920×1080 at 30 fps. Dashphone still requests it at 4K because some camera HALs support that combination, but **select 1080p for dependable stabilization on bumpy roads**. The master makes this limitation explicit when 4K is selected.

The open-source alternatives are better suited to offline processing than continuous capture:

- Google's [Jetpack Camera App](https://github.com/google/jetpack-camera-app) reference confirms the same CameraX preview/video stabilization mode used here. Its stronger video-only mode may not match the live preview and can crop more heavily.
- [Gyroflow](https://github.com/gyroflow/gyroflow) is the strongest researched option for gyro-assisted smoothing and rolling-shutter correction, but it needs accurately synchronized IMU data and lens calibration, is GPL-licensed, and produces a new rendered file. It is not safe to insert into the live one-hour encoding path.
- [vid.stab](https://github.com/georgmartius/vid.stab) and [OpenCV's `videostab`](https://docs.opencv.org/4.x/d5/d50/group__videostab.html) estimate motion from image features. They require expensive frame analysis and another encode; `vid.stab` normally uses two passes. They remain useful desktop options for rescuing individual clips.

For severe high-frequency road vibration, a vibration-damped physical mount still matters: electronic stabilization has limited crop margin and cannot completely remove rolling-shutter “jello” created before software receives the frame.

### Stock processing and open-source camera research

CameraX does not bypass the phone's normal camera hardware pipeline. Auto-exposure/focus/white-balance, demosaicing, color processing, noise reduction, sharpening, lens correction, stabilization, and hardware encoding are provided by the Fairphone camera HAL/ISP where exposed. Dashphone now requests maximum-quality JPEG capture, high-bitrate 30 fps video, stabilization, automatic Low Light Boost, and optional HLG. Low Light Boost automatically activates only in dark scenes on supported Android 15+ camera implementations; unsupported cameras continue to use their normal OEM auto-exposure. The Fairphone stock camera may still apply private app-specific tuning or modes that Android does not expose to third-party apps, so identical output cannot be promised.

An external app was deliberately not added:

- Android's standard `ACTION_IMAGE_CAPTURE` / `ACTION_VIDEO_CAPTURE` intents open a visible, user-confirmed camera UI and provide no portable commands for selecting the ultrawide camera or silently starting/stopping a long recording.
- [GrapheneOS Camera](https://github.com/GrapheneOS/Camera) is a good MIT-licensed CameraX app, but its intent capture is explicitly attended and would not add Fairphone-specific processing.
- [Open Camera](https://opencamera.sourceforge.io/) is GPL-licensed and user-facing; its remote options do not provide the unattended intent contract Dashphone needs.
- [MotionCam](https://github.com/Stanislav-Povolotsky/motioncam-newlife) can produce excellent RAW/computational results, but its GPL RAW workflow has much higher storage, processing, and thermal cost than a multi-hour dashcam.
- [OpenMotionFX OpenCamera](https://github.com/OpenMotionFX/OpenCamera) is an interesting MIT RAW cinema project, but its remote controller is an embedded HTTP server rather than Bluetooth and is not a drop-in stable capture backend.
- Android's open-source Media3 Transformer can color-process completed files, but doing so on the client would decode and re-encode hours of footage, increasing heat, time, storage use, and generation loss. Dashphone therefore preserves the best available source file for later grading in a desktop editor.

## Architecture

The app is divided into a few focused subsystems:

```text
Compose UI / DashphoneViewModel
        │
        ├── Master: ProtocolSession → secure RFCOMM client
        │                               │
        │                        Bluetooth Classic
        │                               │
        └── ClientForegroundService ← secure RFCOMM server
                    │
                    ├── ClientCommandProcessor / state machine
                    └── CameraXController → MediaStore / Gallery
```

- `bluetooth/` contains discovery, secure RFCOMM client/server endpoints, framing, reconnect backoff, correlation, heartbeats, timeouts, and duplicate-command response caching.
- `protocol/` contains the versioned JSON wire models and client state machine.
- `service/` contains Bluetooth standby, command execution, foreground notifications, and reboot restoration.
- `camera/` contains CameraX capability discovery, video recording, photo capture, lens/quality configuration, and MediaStore output.
- `ui/` contains role onboarding, pairing, master controls, client arming, and status displays.
- `data/` stores role, trusted peer, standby state, and capture preferences with DataStore.

Each Bluetooth frame contains a four-byte big-endian length followed by a versioned JSON envelope. Commands have unique IDs, responses use correlation IDs, and duplicate commands receive a cached response rather than being executed twice. The maximum frame size is 64 KiB.

## Client state model

The client enforces these states:

```text
UNPAIRED → STANDBY → ARMED_IDLE → CAMERA_ACTIVE → RECORDING
```

Invalid transitions are rejected with a structured error. For example, lens and quality changes are rejected while recording, and recording cannot start before the camera is active.

## Testing

The repository includes unit tests for:

- Protocol encoding, decoding, frame limits, malformed data, and version rejection.
- Client state transitions and invalid-command rejection.
- RFCOMM length-prefixed framing.
- Reconnect backoff.
- Request/response correlation, timeouts, and duplicate-command idempotence.
- Relative ultrawide-factor calculation and client-facing lens labels.

Run them with:

```bash
./gradlew testDebugUnitTest
```

Android lint and a debug APK build can be run with:

```bash
./gradlew lintDebug assembleDebug
```

Camera, Bluetooth bonding, reboot, screen-off, and manufacturer battery-management behavior must ultimately be validated on two physical phones; emulators do not accurately reproduce this hardware workflow.

## Troubleshooting

### The client is connected but says “not armed”

Open Dashphone on the client and tap **Arm client**. Android does not allow a background Bluetooth event to start new camera or microphone access.

### The phones do not connect

- Confirm Bluetooth is enabled on both phones.
- Confirm both phones still show each other as bonded in Android settings.
- Keep the phones within ordinary Bluetooth range.
- Use **Reconnect** on the master.
- If trust information no longer matches, unpair inside Dashphone and repeat the attended pairing flow.

### Only already-paired phones are listed

Approve **Nearby devices** on both phones, make the client discoverable, then tap **Find client phones** on the master. Dashphone listens for the privileged Android Bluetooth discovery broadcasts required for live unpaired-device results. If a scan still cannot start, turn Bluetooth off and on once and retry while both pairing screens remain open.

### The client service stops

Open the client's Android app settings and allow unrestricted background battery use if the manufacturer offers that option. Foreground services improve reliability, but Android and manufacturer task managers can still terminate applications; “always running” cannot be guaranteed on every phone.

### Audio is missing

Grant Microphone permission on the client before arming, then enable **Record audio** on the master. Without that permission, Dashphone records silent video and rejects attempts to enable audio.

### Recording will not start

Check the free-storage value on the master. Dashphone rejects new recordings below its safety threshold and CameraX finalizes an active recording if storage becomes insufficient.

## Known limitations

- Bluetooth range and reliability depend on both phones and the surrounding environment.
- The live preview is local to the client; it is not streamed to the master, and captured media remains on the client.
- Ultrawide requires the camera to be exposed through Android's camera service. Dashphone supports both logical zoom ranges and separate rear camera IDs.
- Some phones cannot capture a full-resolution photo while recording video.
- CameraX and OEM camera implementations may expose different quality combinations.
- Standby can resume after reboot, but camera arming cannot.
- A manufacturer can still override Android's background-launch exception; the ongoing camera notification and privacy indicator remain visible if it blocks the preview.
- The initial release controls the rear camera only.

## License

Dashphone is available under the [MIT License](LICENSE).
