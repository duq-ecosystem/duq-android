# Duq Android Node

Standalone Android node client (`ai.duq.node`) for [Duq](https://github.com/duq-ecosystem/duq).

## Architecture

- `go-bridge/`: Go composition root importing `github.com/duq-ecosystem/duq/pkg/nodemobile`, compiled via `gomobile bind` into `nodemobile.aar` (reverse gRPC tunnel with ECDSA SPKI pinning, `NodeService`, bidirectional Opus voice stream `NodeVoiceService.Stream`, and `FileStore`).
- `app/`: Native Kotlin + Jetpack Compose application (`NodeForegroundService`, `AndroidAudioBridge` with `AudioRecord` AEC + `AudioTrack` + Concentus 20 ms Opus codec, `NodeConfigStore` backed by Android Keystore, `duq://pair` deep-link pairing, and signed APK self-updater).
- `.github/workflows/ci.yaml`: Dedicated Android CI/CD pipeline, completely separate from `duq-ecosystem/duq` so Gradle/NDK/`gomobile` builds never slow down core CI.
