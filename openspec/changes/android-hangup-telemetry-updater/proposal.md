## Why

1. Pressing `Hang up` during an active voice call on Android must immediately silence `AudioTrack`, release communication audio routing, send `AudioUp.hang_up` through the upgraded `pkg/node` voice session, and ignore stale in-flight downlink frames from the hung-up epoch.
2. Mobile runtime, permission, audio, and updater errors on paired Android devices were previously visible only in local `logcat`; exposing `Session.ReportError` across `gomobile` and forwarding service/updater errors lets core OpenTelemetry record `duq.node.error` spans for mobile troubleshooting.
3. GitHub Releases CDN caching could serve stale `version.json` or `duq-node.apk`, and users had to tap `Update APK` manually without seeing an automatic update prompt or `canRequestPackageInstalls()` preflight.

## What Changes

- Upgrade `go-bridge/go.mod` to the `duq` commit carrying `local.DialOptions` (`15s` / `5s` HTTP/2 PING keepalives across mobile 5G CGNAT), `AudioUp.hang_up`, `hungUpEpoch` stale-frame suppression, and `VoiceController.ReportError`, use `local.DialOptions(creds)` in `StartSession`, and expose `Session.ReportError(msg string)` in `go-bridge/bridge.go`.
- Update `NodeForegroundService` (`ACTION_HANG_UP` and `ACTION_REPORT_ERROR`) so `Hang up` immediately transitions call state to idle, stops `session.stopListen()` and `audioBridge.stopCallAudio()`, releases call locks, and forwards client runtime/permission errors via `session.reportError`.
- Add anti-cache request headers and cache-busting query parameters in `ApkUpdater`, `isUpdateAvailable(...)` comparison, automatic `onResume` update detection with a top update banner in `MainActivity`, `canRequestPackageInstalls()` preflight before package installation, and `.systemBarsPadding()` on `DuqNodeScreen` for Android 15/16 edge-to-edge status bars.
- Keep `AudioTrack` on Android's VoIP communication mixer (omitting `PERFORMANCE_MODE_LOW_LATENCY` so hardware DSP AEC/NS retains its playback reference tap) in `AndroidAudioBridge`.

## Capabilities

### Modified Capabilities
- `android-node`: Immediate `Hang up` audio teardown, client error forwarding via `Session.ReportError`, and cache-busted auto-detected OTA APK updates.

## Impact

- `go-bridge/{go.mod,go.sum,bridge.go,bridge_test.go}`
- `app/src/main/kotlin/ai/duq/node/{NodeForegroundService.kt,ApkUpdater.kt,MainActivity.kt}`
- `app/src/test/kotlin/ai/duq/node/{NodeForegroundServiceTest.kt,ApkUpdaterTest.kt}`
