# AGENTS.md

## Overview

`duq-android` is the Android node client for Duq. It lives in its own repository with its own `.github/workflows/ci.yaml` so Android Gradle/NDK/`gomobile` builds remain completely isolated from `duq-ecosystem/duq`'s 3-minute CI/CD pipeline.

## Structure

- `go-bridge/`: Go module (`github.com/duq-ecosystem/duq-android/bridge`) importing `github.com/duq-ecosystem/duq/pkg/node` and `github.com/duq-ecosystem/duq/pkg/node/local` and compiled via `gomobile bind`.
- `app/`: Native Kotlin Android application (`ai.duq.node`).
- `openspec/`: OpenSpec specifications for the Android node.

## Rules

- Keep protocol logic (gRPC tunnel, SPKI pinning, voice framing state machine, file transfer, device actions) in `github.com/duq-ecosystem/duq/pkg/node` and `github.com/duq-ecosystem/duq/pkg/node/local`, not reimplemented in Kotlin.
- Run `go test -race ./...` in `go-bridge/` and `./gradlew testDebugUnitTest lintDebug` in root before pushing.
- Never commit signing keystores, passwords, or private server addresses.
