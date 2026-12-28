## 1. Go Bridge Upgrade & Error Telemetry

- [x] 1.1 Upgrade `go-bridge/go.mod` `github.com/duq-ecosystem/duq` to the merged `master` commit with `HangUp` and `VoiceController.ReportError`.
- [x] 1.2 Expose `Session.ReportError(msg string)` in `go-bridge/bridge.go` and cover nil/active session calls in `go-bridge/bridge_test.go`.

## 2. Foreground Service Hang-Up & Client Error Forwarding

- [x] 2.1 Update `NodeForegroundService` `ACTION_HANG_UP` to clear call-active state immediately, invoke `session.stopListen()` and `audioBridge.stopCallAudio()`, release call locks, and demote microphone foreground type.
- [x] 2.2 Add `ACTION_REPORT_ERROR` / `NodeForegroundService.reportClientError` and forward permission, startup, and updater errors to `session.reportError`; verify in `NodeForegroundServiceTest`.

## 3. Anti-Cache Auto-Check APK Updater

- [x] 3.1 Add cache-busting query parameters, `Cache-Control: no-cache` headers, and `isUpdateAvailable` helper in `ApkUpdater.kt`, verified in `ApkUpdaterTest`.
- [x] 3.2 Auto-check for updates in `MainActivity.onResume`, display a top update banner when a newer build is available, preflight `canRequestPackageInstalls()` before launching package install, and apply `.systemBarsPadding()` on `DuqNodeScreen`.
- [x] 3.3 Omit `PERFORMANCE_MODE_LOW_LATENCY` on `AudioTrack` so hardware VoIP DSP AEC/NS keeps its reference tap, and set `MicrophoneDirection.MIC_DIRECTION_TOWARDS_USER` on API 29+ in `AndroidAudioBridge`.
