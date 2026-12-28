# Proposal: android-voice-hardening

## Why

An industrial audit of `duq-android` identified several critical blockers for real-world voice calls on Android hardware:
1. `go-bridge/go.mod` pins an outdated `duq` revision prior to the `NodeVoiceService` protocol/keepalive/HUD hardening, swallows all tunnel and voice diagnostics via `slog.DiscardHandler`, can deadlock on repeated `Session.Stop()`, and does not unblock `ReadPCM` on context cancellation or map JNI `EOFException` to `io.EOF`.
2. `AndroidKeystoreCipherProvider` contains an insecure `xorFallback` branch that silently writes `nodeKey` in plaintext (`0x00 || plain`) when `AndroidKeyStore` is unavailable.
3. `AndroidAudioBridge` never requests `AudioFocusRequest`, never enters `AudioManager.MODE_IN_COMMUNICATION`, lacks `MODIFY_AUDIO_SETTINGS`, and never selects speakerphone or headset routing — leaving hardware DSP AEC inactive and routing speech quietly to the earpiece.
4. `NodeForegroundService` calls `NotificationManager.notify` on every 20–40 ms `micLevel` HUD frame, permanently leaves `audio = null` when `RECORD_AUDIO` is granted after initial service start, and uses raw `Executors` and non-atomic state updates.
5. `OpusAudioCodec` allocates fresh PCM/packet buffers on every 20 ms frame, `ApkUpdater` lacks HTTP timeouts and re-reads downloaded APKs from disk to hash them, and `MainActivity` lacks live phase badges, mic level metering, speaker/earpiece switching, and scrollable transcripts.

## What Changes

- Upgrade `go-bridge` to current `github.com/duq-ecosystem/duq` (`1300c61f3474c9fb16f41238ea06a365915c399e`), enable redacted `slog` diagnostics on `os.Stderr`, reuse a bounded `http.Client` in `ClaimInvite`, harden `pcmReader` cancellation/EOF semantics, and make `Session.Stop()` idempotent.
- Remove `xorFallback` from `AndroidKeystoreCipherProvider` and enforce strict 256-bit `AES/GCM/NoPadding` framing (`[version=1, ivLen, iv, ciphertext+tag]`) with explicit header/size validation.
- Declare `MODIFY_AUDIO_SETTINGS` and implement full call-session audio management in `AndroidAudioBridge`: transient `USAGE_VOICE_COMMUNICATION` audio focus, `MODE_IN_COMMUNICATION`, automatic external headset preference with speakerphone/earpiece toggle (`setCommunicationDevice` on API 31+, `isSpeakerphoneOn` on API 26–30), low-latency `AudioTrack`, race-safe `EOFException` handling, and complete restoration on `onCallActive(false)` / `close()`.
- Deduplicate `NodeForegroundService` notifications by notification-relevant state fields (`setOnlyAlertOnce(true)`, `setSilent(true)`), automatically upgrade/recreate `session` when `RECORD_AUDIO` is granted or credentials change, request `RECORD_AUDIO` before starting a call when missing, and migrate `MainActivity` and `NodeForegroundService` from `Executors` to Kotlin Coroutines.
- Preallocate working buffers in `OpusAudioCodec`, stream SHA-256 verification via `DigestInputStream` with configured HTTP timeouts and manifest validation in `ApkUpdater`, polish the `VOICE` card in `MainActivity` for live voice testing, and remove stale `pkg/nodemobile` references from project docs.

## Impact

- Affected specs: `android-node`
- Affected code: `go-bridge/`, `app/src/main/`, `app/src/test/`, `AGENTS.md`, `README.md`, `openspec/config.yaml`, `settings.gradle.kts`
