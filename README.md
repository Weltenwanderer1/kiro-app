# Kiro – Android client for Hermes Agent

Kiro is a native Android app (Kotlin, Jetpack Compose) for chatting and talking with your own [Hermes Agent](https://hermes-agent.nousresearch.com/) server. It connects to the Hermes gateway over your private network (e.g. Tailscale) and turns your self-hosted AI agents into a messenger that fits in your pocket, including hands-free voice and Android Auto.

> **Status:** personal project, actively developed. Releases are signed APKs under [Releases](../../releases). The app still ships with defaults for the author's server. A first-run setup for any Hermes server is planned, see [Roadmap](#roadmap).

## Features

- **Chat with all your Hermes profiles.** Separate conversations per agent, busy/new-reply indicators, pinning, search, renaming, archived and open sessions.
- **Live voice conversations.** Talk to your agent hands-free, with streamed text-to-speech from the server. Speech recognition runs **on the device** (sherpa-onnx with Parakeet TDT 0.6B v3 or Whisper, Silero VAD). No cloud speech recognition, and no audio is stored.
- **“Hey Kiro” wake word.** Fully offline keyword spotting starts a live conversation, with a silent heads-up status pop-up and voice commands like “end chat”.
- **Notifications** through a self-hosted [ntfy](https://ntfy.sh/) server: “agent finished” notices, reports and approvals. Lock-screen notifications never show message content.
- **Phone actions** requested by the agent: timers, alarms, navigation, flashlight, media control, do-not-disturb, opening apps and links, and drafts for calls and texts. Every action type can be turned off.
- **Android Auto** messaging integration: listen to and reply to your agents in the car.
- **Scheduled messages** (long-press send), message queueing, `/compress`, slash commands from the server, and `/update` to update Hermes from your phone (in progress).
- **Attachments:** photos (up to 10 per message), documents and files from the share sheet. Images are compressed on the device.
- **Tool approvals and clarifying questions** as interactive cards.
- **Privacy first:** biometric app lock, plain HTTP only to the configured private address, HTTPS everywhere else, no analytics, no trackers.
- **In-app updater** with SHA-256 and signing certificate checks.

## Requirements

- A running **Hermes Agent** with the gateway web app listener and dashboard login enabled.
- A private network path from the phone to the server. **Tailscale** is recommended. Do not expose your Hermes gateway to the public internet.
- Android 12 or newer (developed and tested on a Samsung Galaxy S25 Ultra with Android 17).
- Optional: a self-hosted ntfy server for push notifications.

## Building

```bash
export ANDROID_HOME=/path/to/android-sdk
./gradlew :protocol:test :app:testDebugUnitTest :app:assembleDebug
```

The `protocol` module is a plain Kotlin/JVM module containing the Hermes gateway protocol (JSON-RPC over WebSocket, REST, session handling) and can be tested without Android. Signed release builds come from the GitHub Actions workflow on version tags.

## Roadmap

- **App language** setting: English, German and Spanish.
- **Multi-server setup:** first-run login for any Hermes server, agent list loaded from the server, optional push, configurable assistant name, updates from GitHub Releases.

## Project layout

| Path | Contents |
|---|---|
| `app/` | Android app (Compose UI, voice, wake word, push, Android Auto, updater) |
| `protocol/` | Hermes gateway client library (pure Kotlin) |
| `spike/` | Protocol probes and recorded fixtures used by the tests |
| `docs/` | Feature specifications (mostly in German) |

## Third-party software

See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) for the bundled libraries, models and fonts and their licenses.

## Disclaimer

Kiro is an independent project and is not affiliated with Nous Research.
