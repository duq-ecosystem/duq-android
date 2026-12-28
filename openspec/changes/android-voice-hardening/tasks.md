## 1. Specification and Documentation Hygiene

- [x] 1.1 Create and validate OpenSpec change `android-voice-hardening` with `--strict`
- [x] 1.2 Update stale `pkg/nodemobile` references in `AGENTS.md`, `README.md`, and `openspec/config.yaml` to `pkg/node` and `pkg/node/local`, and remove unused `flatDir` in `settings.gradle.kts`

## 2. Go Bridge Hardening (`go-bridge/`)

- [x] 2.1 Write failing Go unit tests for redacted `slog` output, bounded `ClaimInvite`, `pcmReader` context cancellation / idempotent `Close` / JNI EOF translation, and idempotent `Session.Stop`
- [x] 2.2 Upgrade `github.com/duq-ecosystem/duq` to `1300c61f3474c9fb16f41238ea06a365915c399e` and implement `go-bridge/bridge.go` fixes so `go test -race -v ./...` passes

## 3. Security, Audio Routing, Lifecycle, and UI (`app/`)

- [x] 3.1 Write failing Kotlin/Robolectric unit tests covering strict AES-GCM `AndroidKeystoreCipherProvider` (no plaintext fallback), `AndroidAudioBridge` call-audio mode/focus/routing lifecycle, `NodeForegroundService` notification deduplication and `RECORD_AUDIO` session upgrade, `OpusAudioCodec` buffer reuse, and `ApkUpdater` streaming SHA-256 + manifest validation
- [x] 3.2 Remove `xorFallback` in `NodeConfigStore.kt` and enforce `[version=1, ivLen, iv, ciphertext+tag]` AES-256-GCM validation
- [x] 3.3 Add `MODIFY_AUDIO_SETTINGS` to `AndroidManifest.xml` and implement call-session `AudioFocusRequest`, `MODE_IN_COMMUNICATION`, headset/speaker/earpiece routing, low-latency `AudioTrack`, and race-safe `EOFException` handling in `AndroidAudioBridge.kt`
- [x] 3.4 Harden `NodeForegroundService.kt` and `MainActivity.kt` with Kotlin Coroutines, notification deduplication, `RECORD_AUDIO` session upgrade and call-time permission prompt, preallocated `OpusAudioCodec` buffers, single-pass `ApkUpdater` hashing, and live voice testing UI (`PhaseBadge`, `MicLevelBar`, `Speaker`/`Earpiece`, `Mute`, scrollable `You`/`Duq` transcripts)

## 4. Verification, CI, Archive, and Signed Edge APK Release

- [x] 4.1 Pass `openspec validate --all --strict`, `go test -race -v ./...`, and `./gradlew --no-daemon testDebugUnitTest lintDebug assembleDebug`
- [ ] 4.2 Open PR, pass `Android CI`, merge to `master`, archive `android-voice-hardening`, and verify signed `edge` release (`duq-node.apk`, `duq-node.apk.sha256`, `version.json`)
