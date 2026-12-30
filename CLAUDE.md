# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Repository context

This is a **fork** of [mobile-dev-inc/maestro](https://github.com/mobile-dev-inc/maestro). The active branch `feat/run-shell-command` adds a `runShellCommand` YAML command that runs a host command (no shell is involved) from a flow and exposes the output via the `COMMAND_LINE_OUTPUT` environment variable. Note that upstream `CONTRIBUTING.md` explicitly forbids executing bash scripts from Maestro commands ("code should assume that it is running in a sandbox environment"); this branch deliberately diverges from that constraint. Keep that tension in mind when reasoning about scope.

Branch-specific code lives in:
- `maestro-utils/src/main/kotlin/CommandLine.kt` — process execution (no shell) + output normalization
- `maestro-orchestra-models/.../Commands.kt` — `RunShellCommand`
- `maestro-orchestra/.../Orchestra.kt` — handler
- `maestro-orchestra/.../yaml/YamlRunShellCommand.kt` + `YamlFluentCommand.kt` — YAML mapping

Other branch features:
- `reboot` (Android only) - `yaml/YamlReboot.kt`, `RebootCommand`, `AndroidDriver.reboot`
- Android auto-reconnect after a lost device - `AndroidDriver.withRecovery` / `reconnect`, 10 minute budget and timeouts in `drivers/DeviceLink.kt`. New device calls go through `runDeviceCall` or `deviceShell`, with `readOnly = true` only if repeating them is harmless. Code that sets up or rebuilds the driver runs inside `locked { }` and talks to the device through `step`. A driver served by another Maestro process on the same port is attached to (`attachToOwner`), never replaced
- `${...}` label interpolation - `orchestra/util/Env.kt`, `Orchestra.preEvaluateLabels`
- `repeat` with `trackIterations` - `orchestra/RepeatProgress.kt`, `Orchestra.kt`
- Per-device sessions and driver port locking - `maestro-cli/.../session/` (`SessionStore`, `DriverHostPort`, `DriverHostPortLock`)
- JS `console.log` `NAME=value` markers mirrored to stderr - `Orchestra.JS_MARKER_REGEX`

## Build, run, test

JDK requirement: **Java 17** for development (toolchain is set to 17 in `build.gradle.kts`). Upstream targets JVM 17 as the minimum since #2586.

```sh
# Build & install the CLI locally; produces ./maestro-cli/build/install/maestro/bin/maestro
./gradlew :maestro-cli:installDist

# Run your local build instead of the globally installed maestro
./maestro <args>                  # wrapper script — rebuilds installDist then forwards args
./installLocally.sh               # copies the built CLI into ~/.maestro/{bin,lib}

# Full unit test suite (all subprojects)
./gradlew test

# Integration tests — use FakeDriver, not real devices
./gradlew :maestro-test:test

# Run a single test class / method
./gradlew :maestro-orchestra:test --tests "maestro.orchestra.yaml.YamlCommandReaderTest"
./gradlew :maestro-utils:test --tests "*CommandLine*"

# Lint (detekt with autoCorrect=true; config at detekt.yml)
./gradlew detekt
```

Android test-runner artifacts (regenerate when touching `maestro-android`):
```sh
./gradlew :maestro-android:assemble
./gradlew :maestro-android:assembleAndroidTest
# outputs land in maestro-android/build/outputs/apk and are copied into maestro-client/src/main/resources
```

iOS XCTest-runner artifacts (regenerate when touching `maestro-ios-xctest-runner`):
```sh
./maestro-ios-xctest-runner/build-maestro-ios-runner.sh
# Run the runner standalone (HTTP server on :22087):
./maestro-ios-xctest-runner/run-maestro-ios-runner.sh
```

Runtime logs: `~/.maestro/tests/*/maestro.log` (CLI), `~/Library/Logs/maestro/xctest_runner_logs` (iOS).

## Architecture — the layers that matter

Maestro is a multi-project Gradle build. The dependency graph image lives at `assets/project-dependency-graph.svg`. The conceptual stack, top to bottom:

1. **YAML flow file** — user-authored test, parsed by `maestro-orchestra` (`YamlFluentCommand` maps each YAML key to a `MaestroCommand` variant).
2. **`MaestroCommand`** (in `maestro-orchestra-models`) — a JSON-serializable wrapper holding *one* concrete `Command`. It is intentionally **not** a `sealed class` so it stays JSON-friendly; every new command adds a nullable field to this wrapper.
3. **`Orchestra`** (in `maestro-orchestra`) — interpreter that walks the command list and translates each `MaestroCommand` into calls against the `Maestro` API. This is where conditionals, retries, `runFlow` scoping, and environment-variable resolution live.
4. **`Maestro`** (in `maestro-client`) — target-agnostic device API (tap, swipe, find element, etc.).
5. **`Driver`** interface (in `maestro-client`, Android/iOS/Web implementations in `maestro-client/src/main/java/maestro/drivers`) — the only place platform-specific code is allowed.

**Invariants to preserve:**
- `Maestro` and `Orchestra` must stay platform-agnostic. Platform branching belongs behind the `Driver` interface.
- `Maestro` should not know about the concept of a "command" — that's `Orchestra`'s job.
- `MaestroCommand` must remain JSON-serializable.
- The CLI is cross-platform (macOS / Linux / Windows) — avoid POSIX-only assumptions in `maestro-cli`.
- **Tests use fakes (e.g. `FakeDriver`), not mocks.**

## Adding a new YAML command (the standard recipe)

1. Define a `*Command` data class implementing `Command` in `maestro-orchestra-models/.../Commands.kt`.
2. Add a nullable field for it on `MaestroCommand`.
3. Add the YAML mapping in `maestro-orchestra/.../yaml/YamlFluentCommand.kt` (often with a dedicated `YamlXxxCommand` data class).
4. Handle execution in `Orchestra.kt`. If new device behavior is needed, extend `Maestro` and `Driver` (and every `Driver` implementation).
5. Add an integration test in `maestro-test` (`IntegrationTest`) and a YAML parsing test in `maestro-orchestra` (`YamlCommandReaderTest`, with a fixture YAML under `src/test/resources/YamlCommandReaderTest/`).

The `runShellCommand` work on this branch is a worked example of the full path — use it as a reference when adding commands.

## CLI module map

`maestro-cli/src/main/java/maestro/cli/command/` holds the picocli entrypoints (`test`, `studio`, `cloud`, `record`, `mcp`, `chat`, `query`, `print-hierarchy`, `start-device`, `download-samples`, `bug-report`, `check-syntax`, `driver`, `login`/`logout`, `upload`). MCP server code is under `maestro-cli/.../mcp/` and `maestro-studio/` provides the web UI (`server` + `web` Vite project).

## Conventions called out by upstream

- Don't refactor adjacent code "while you're there" — see `CONTRIBUTING.md`. Maestro's stance is "don't fix it if it isn't broken."
- The minimum JVM is 17, both to compile and to run the CLI (Java 17 toolchain and `-Xjdk-release=17`).
- A forked `kotlin-sdk` is wired via `sourceControl` in `settings.gradle.kts` (producing `io.modelcontextprotocol:kotlin-sdk`) — don't replace it with a Maven coordinate without checking why the fork exists.
