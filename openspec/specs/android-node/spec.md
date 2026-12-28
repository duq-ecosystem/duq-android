# android-node Specification

## Purpose

The Android node (`ai.duq.node`) pairs with a Duq core via `duq://pair?origin=...&token=...` or an invite URL, maintains a persistent reverse gRPC tunnel with SPKI pinning inside a foreground service, runs directly on the shared `pkg/node` and `pkg/node/local` libraries (including file transfer and device actions), activates 20 ms 16 kHz mono Opus voice with hardware AEC and wake/wifi locks only during active calls, and updates via signed APKs from `duq-ecosystem/duq-android`.

## Requirements

### Requirement: Separate Android CI/CD repository
`duq-android` SHALL build, test, lint, sign, and publish `duq-node.apk` in its own repository workflow `.github/workflows/ci.yaml` without touching `duq-ecosystem/duq` CI jobs.

#### Scenario: Android CI builds and signs release APK independently
- **WHEN** a commit is pushed to `master` in `duq-ecosystem/duq-android`
- **THEN** `.github/workflows/ci.yaml` runs `go test -race` in `go-bridge/`, builds `nodemobile.aar` with `gomobile bind`, runs `./gradlew testDebugUnitTest lintDebug assembleRelease`, verifies the APK signature, and publishes `duq-node.apk`, `duq-node.apk.sha256`, and `version.json` to the `edge` release

### Requirement: Mobile Go bridge reuses pkg/node and pkg/node/local directly
`go-bridge/` SHALL import current `github.com/duq-ecosystem/duq/pkg/node` and `pkg/node/local`, reuse a bounded HTTP client in `ClaimInvite`, emit redacted `slog` diagnostics to `os.Stderr` without secrets, cancel capture cleanly on context completion or JNI EOF, and expose idempotent `Session.Stop` and `gomobile` bindings.

#### Scenario: Bridge claims invites and wraps pkg/node session lifecycle
- **WHEN** `ParseInvite`, `ClaimInvite`, `bridgeRecorder.Capture`, and `Session.Stop` run under `go test -race ./...`
- **THEN** valid `duq://pair` and `/node-install/{token}` links claim credentials via a bounded response reader, secret attributes are redacted in logs, context cancellation unblocks `pcmReader` with idempotent `StopCapture`, JNI EOF maps to `io.EOF`, and repeated `Session.Stop` calls return cleanly

### Requirement: Native Android audio, call-only locks, and signed APK updater
`app/` SHALL stream 20 ms 16 kHz mono Opus with preallocated codec buffers and low-latency `AudioTrack` flush, keep `NodeForegroundService` in `connectedDevice`-only idle (zero locks, zero open audio streams, `MODE_NORMAL`) until `onCallActive(true)`, seal credentials strictly via 256-bit AES-GCM in `AndroidKeyStore` without plaintext fallback, and verify APK SHA-256 in a single streaming pass.

#### Scenario: Opus round-trip, encrypted config store, and SHA-256 update verification pass unit tests
- **WHEN** `./gradlew testDebugUnitTest` executes
- **THEN** `OpusAudioCodecTest`, `NodeConfigStoreTest` (including malformed/empty/tampered ciphertexts and unavailable keystore failure), and `ApkUpdaterTest` (including streaming SHA-256 and invalid manifests) pass

### Requirement: Communication audio routing, notification deduplication, and runtime permission upgrade
During active calls, `AndroidAudioBridge` SHALL acquire transient `VOICE_COMMUNICATION` audio focus, enter `MODE_IN_COMMUNICATION` for hardware AEC, route output to external headsets or speakerphone/earpiece preference, and restore audio state on hang-up; `NodeForegroundService` SHALL deduplicate notification updates across mic-level frames and upgrade `session` when `RECORD_AUDIO` is granted.

#### Scenario: Call audio routing, notification throttling, and permission upgrade work deterministically
- **WHEN** an active voice call starts, streams high-rate `micLevel` HUD updates, switches speaker/earpiece routing, and ends—or `RECORD_AUDIO` is granted after initial service startup
- **THEN** `AudioManager` enters `MODE_IN_COMMUNICATION` with the selected output route during the call and restores `MODE_NORMAL` and abandoned audio focus on hang-up, `NotificationManager` is notified only when notification-visible state changes, and the service upgrades a mic-less session to attach `AndroidAudioBridge`
