# Dashphone Android App

## Summary

Build a greenfield Kotlin Android app installed on both phones. During onboarding, each installation is assigned either the **Master** controller role or the **Client** camera role.

The phones communicate exclusively through bonded Bluetooth Classic RFCOMM—no internet, Wi-Fi, or shared network. The client can remain responsive with its screen off through a foreground service, but Android requires the user to tap **Arm client** after each reboot or service termination before background camera commands can work.

## Implementation Changes

- Create a single Android application using Kotlin, Jetpack Compose, Material 3, coroutines/StateFlow, CameraX, and MediaStore.
- Support Android 10+ (`minSdk 29`) and target Android 16/API 36.
- Persist the selected role, paired device, preferences, and last configuration with DataStore.

### Pairing and Bluetooth protocol

- Make the client the secure RFCOMM server and the master the reconnecting initiator.
- Use Android system Bluetooth bonding followed by a one-time matching-code confirmation inside the app.
- Trust only the saved peer; reject commands from other Bluetooth devices.
- Use a versioned, length-prefixed command protocol containing message ID, type, payload, and correlation ID.
- Support acknowledgements, timeouts, duplicate-command protection, heartbeat/status updates, reconnect with bounded backoff, and protocol-version rejection.
- Commands include:
  - `GET_CAPABILITIES`
  - `START_CAMERA` / `STOP_CAMERA`
  - `START_RECORDING` / `STOP_RECORDING`
  - `TAKE_PHOTO`
  - `SET_LENS`
  - `SET_QUALITY`
  - `SET_AUDIO`
  - `SET_HDR`
  - `GET_STATUS`
- Status reports include connection, armed/camera/recording state, elapsed recording time, selected settings, battery level, free storage, last media result, and actionable errors.

### Client behavior

- Run a `connectedDevice` foreground service for Bluetooth standby, with a persistent notification and disconnect/stop action.
- Restore Bluetooth standby after reboot where Android permits it, but show **Not armed** until the user opens the app and taps **Arm client**.
- Arming starts the correctly typed camera/microphone foreground service while the activity is visible. It remains usable after the screen is turned off.
- Require camera, Bluetooth, notification, and display-over-other-apps approval before arming; silent recording remains available if optional microphone permission is declined.
- Expose an explicit **Disarm** notification action that stops any recording, releases the camera, and prevents further remote capture.
- Use CameraX for rear-camera capture:
  - Enumerate supported recording qualities per lens and report them to the master.
  - Query HLG 10-bit qualities per lens and expose HDR only for combinations reported by the device.
  - Provide an electronic-stabilization switch that defaults off to preserve field of view. When enabled, prefer matching CameraX preview/video stabilization, fall back to video-only stabilization, then to unstabilized capture if the camera HAL rejects both modes.
  - Record at a deterministic 30 fps target and use higher quality-oriented bitrates.
  - Follow physical device orientation so a landscape-mounted client writes correctly oriented video and photo metadata even with rotation lock enabled.
  - Split long recordings into sequential one-hour MediaStore files while keeping one logical recording session active.
  - Request a stabilized 16:9 preview so the client shows the same aspect ratio and stabilized crop as the recorded video.
  - Enable automatic Low Light Boost on camera implementations that expose it for brighter night driving video.
  - Default to the highest supported quality; allow selection only while not recording.
  - Offer 1× and the detected ultrawide factor when Android exposes either a logical zoom range or a separate ultrawide rear camera.
  - Lock lens and quality controls during recording.
  - Attempt a VideoCapture + ImageCapture binding for each selected configuration. Allow photos during recording only when that combination succeeds; otherwise report the limitation and disable the button.
  - Bind a Preview use case to the service-owned camera session. Show it on the client for the full recording or at least 10 seconds after a standalone photo, without transferring video over Bluetooth.
- Save videos under `Movies/Dashphone` and photos under `Pictures/Dashphone` through MediaStore so they appear in the client Gallery.
- Reject recording when storage is critically low, stop safely on an insufficient-storage event, and return the finalized media name/result to the master.

### Master and client interfaces

- Master screen:
  - Paired-device and connection state.
  - Client armed/camera/recording state.
  - Start/stop camera and recording controls.
  - Photo shutter control.
  - 1×/ultrawide selector with unsupported options disabled and explained.
  - Supported-quality selector, defaulting to highest.
  - Recording-audio toggle.
  - Capability-aware 10-bit HLG HDR toggle and stabilization status.
  - Recording timer, client battery/free-space indicators, and command feedback.
- Client screen:
  - Initial role selection and pairing workflow.
  - Permission checklist.
  - Prominent Arm/Disarm control.
  - Trusted-master identity and unpair option.
  - Current camera/recording status and local Stop action.
  - Guidance for unrestricted battery settings when an OEM aggressively terminates background services.
- The client shows a local live preview during capture; no live preview or media is transferred to the master, and captured files remain on the client.

## Public Interfaces and State

- Define serializable protocol models for command, acknowledgement, capability report, client status, and structured error.
- Model the client as an explicit state machine: `Unpaired`, `Standby`, `ArmedIdle`, `CameraActive`, `Recording`, and `Error`.
- Reject invalid transitions—for example, changing lens while recording—and return a structured error rather than silently ignoring commands.
- Treat recording commands as idempotent so retransmission cannot accidentally start multiple recordings.

## Test Plan

- Unit-test protocol framing, malformed input, version negotiation, command correlation, duplicate IDs, timeout handling, and reconnect backoff.
- Unit-test every client state transition and invalid-command response.
- Test capability mapping, quality ordering, ultrawide availability, storage thresholds, and audio-permission fallback.
- Instrument permission, onboarding, role persistence, foreground notification, reboot recovery, MediaStore output, and Disarm behavior.
- Run CameraX tests for video, still capture, insufficient storage, screen-off recording, concurrent photo capability, and lens/quality rebinding.
- Validate on two physical Android phones for initial bonding, reconnect, Bluetooth loss during recording, client process termination, reboot, screen-off commands, and out-of-range recovery.
- Acceptance criteria:
  - After pairing and arming, the master can control camera, recording, audio, quality, lens, and photos while the client screen is off.
  - No untrusted device can issue commands.
  - Active/armed operation is always represented by Android’s foreground notification and privacy indicators.
  - Recordings survive Bluetooth disconnection and finalize safely on local or remote stop.

## Assumptions

- “Works all the time” means best-effort foreground operation; Android or manufacturer battery management can still terminate an app.
- The client must be manually armed once after reboot or service termination because current Android versions prohibit silently starting camera/microphone access from a background Bluetooth command.
- Initial Bluetooth bonding and one-time app pairing require both phones to be unlocked and attended.
- Commands operate only within practical Bluetooth range.
- This release controls the rear camera only, keeps the live preview local to the client, and does not copy media to the master.
