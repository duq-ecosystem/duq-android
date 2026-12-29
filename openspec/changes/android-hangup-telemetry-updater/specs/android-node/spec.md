## MODIFIED Requirements

### Requirement: Mobile Go bridge reuses pkg/node and pkg/node/local directly
`go-bridge/` SHALL import current `github.com/duq-ecosystem/duq/pkg/node` and `pkg/node/local`, dial `CoreAddr` with `local.DialOptions(creds)` (preserving `15s` / `5s` HTTP/2 PING keepalives across mobile CGNAT), reuse a bounded HTTP client in `ClaimInvite`, emit redacted `slog` diagnostics to `os.Stderr` without secrets, cancel capture cleanly on context completion or JNI EOF, forward bounded client errors via `Session.ReportError`, and expose idempotent `Session.Stop` and `gomobile` bindings.

#### Scenario: Bridge claims invites and wraps pkg/node session lifecycle
- **WHEN** `ParseInvite`, `ClaimInvite`, `bridgeRecorder.Capture`, `Session.ReportError`, and `Session.Stop` run under `go test -race ./...`
- **THEN** valid `duq://pair` and `/node-install/{token}` links claim credentials via a bounded response reader, secret attributes are redacted in logs, context cancellation unblocks `pcmReader` with idempotent `StopCapture`, JNI EOF maps to `io.EOF`, `Session.ReportError` safely delegates on nil and active sessions, and repeated `Session.Stop` calls return cleanly

## ADDED Requirements

### Requirement: Immediate hang-up teardown, client error telemetry, and cache-busted update detection
`NodeForegroundService` SHALL immediately clear `callActive`, invoke `session.stopListen()` and `audioBridge.stopCallAudio()`, and release call locks on `ACTION_HANG_UP`, and SHALL forward runtime/permission/updater client errors via `session.reportError`. `ApkUpdater` and `MainActivity` SHALL bypass CDN caches when checking/downloading `edge` releases, surface an update banner when a newer build is detected, and preflight `canRequestPackageInstalls()`.

#### Scenario: Hang-up teardown, error forwarding, and cache-busted update checks pass unit tests
- **WHEN** `NodeForegroundServiceTest` and `ApkUpdaterTest` run under `./gradlew testDebugUnitTest`
- **THEN** `ACTION_HANG_UP` synchronously clears `callActive`, invokes `stopListen`, and restores `MODE_NORMAL`, `ACTION_REPORT_ERROR` forwards messages to `session.reportError`, and `ApkUpdater` appends cache-busting query parameters with `Cache-Control: no-cache` and evaluates `isUpdateAvailable` accurately

### Requirement: VoIP communication mixer DSP alignment and system-bar padding
`AndroidAudioBridge` SHALL keep `AudioTrack` on Android's VoIP communication mixer (omitting `PERFORMANCE_MODE_LOW_LATENCY` so hardware DSP AEC/NS retains its playback reference tap). `DuqNodeScreen` SHALL apply `.systemBarsPadding()` inside the root screen column.

#### Scenario: Audio bridge and Compose screen compile and pass unit and lint checks
- **WHEN** `./gradlew testDebugUnitTest lintDebug` runs
- **THEN** `AndroidAudioBridgeTest` passes and `lintDebug` reports zero errors
