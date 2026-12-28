# Duq Android Node

Standalone Android node client (`ai.duq.node`) for [Duq](https://github.com/duq-ecosystem/duq).

## Architecture

- `go-bridge/`: Go composition root importing `github.com/duq-ecosystem/duq/pkg/node` and `github.com/duq-ecosystem/duq/pkg/node/local`, compiled via `gomobile bind` into `nodemobile.aar` (reverse gRPC tunnel with ECDSA SPKI pinning, `NodeService`, bidirectional Opus voice stream `NodeVoiceService.Stream`, `FileStore`, and `ActionRunner`).
- `app/`: Native Kotlin + Jetpack Compose application (`NodeForegroundService`, `AndroidAudioBridge` with `MODE_IN_COMMUNICATION` hardware AEC + `AudioFocusRequest` + speaker/headset routing + low-latency `AudioTrack` + Concentus 20 ms Opus codec, `NodeConfigStore` backed strictly by Android Keystore AES-256-GCM, `duq://pair` deep-link pairing, and signed APK self-updater).
- `.github/workflows/ci.yaml`: Dedicated Android CI/CD pipeline, completely separate from `duq-ecosystem/duq` so Gradle/NDK/`gomobile` builds never slow down core CI.
