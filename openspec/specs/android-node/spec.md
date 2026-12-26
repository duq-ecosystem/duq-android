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
`go-bridge/` SHALL import `github.com/duq-ecosystem/duq/pkg/node` and `github.com/duq-ecosystem/duq/pkg/node/local`, perform invite claiming and TLS-pinned gRPC dialing, wire `Files` and `Actions`, and export `gomobile`-compatible types (`ParseInvite`, `ClaimInvite`, `StartSession`, `Session`, `AudioBridge`, `StatusListener`).

#### Scenario: Bridge claims invites and wraps pkg/node session lifecycle
- **WHEN** `ParseInvite` and `ClaimInvite` run against an HTTP server and `StartSession` validates inputs
- **THEN** valid `duq://pair` and `/node-install/{token}` links claim credentials and invalid inputs return explicit errors

### Requirement: Native Android audio, call-only locks, and signed APK updater
`app/` SHALL stream 20 ms 16 kHz mono Opus (`AudioRecord` + AEC, `AudioTrack` flush), keep `NodeForegroundService` in `connectedDevice`-only idle (zero wake/wifi locks, zero open `AudioRecord`s) until `onCallActive(true)`, release audio and locks on `onCallActive(false)`, store credentials in Android Keystore, and verify SHA-256 in `ApkUpdater`.

#### Scenario: Opus round-trip, encrypted config store, and SHA-256 update verification pass unit tests
- **WHEN** `./gradlew testDebugUnitTest` executes
- **THEN** `OpusAudioCodecTest`, `NodeConfigStoreTest`, and `ApkUpdaterTest` pass
