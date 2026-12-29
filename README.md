# Kiro – Android client for Hermes Agent

Kiro is a native Android app (Kotlin, Jetpack Compose) for chatting and talking with your own [Hermes Agent](https://hermes-agent.nousresearch.com/) server. It connects to the Hermes gateway over your private network (e.g. Tailscale) and turns your self-hosted AI agents into a messenger that fits in your pocket, including hands-free voice and Android Auto.

> **Status:** actively developed. Releases are signed APKs under [Releases](../../releases). Since 0.10 the app works with any Hermes server: nothing about a particular server is built in, and a first-run setup asks for yours. See [Setup guide](#setup-guide).

## Features

- **Chat with all your Hermes profiles.** Separate conversations per agent, busy/new-reply indicators, pinning, search, renaming, archived and open sessions.
- **Live voice conversations.** Talk to your agent hands-free, with streamed text-to-speech from the server. Speech recognition runs **on the device** (sherpa-onnx with Parakeet TDT 0.6B v3 or Whisper, Silero VAD). No cloud speech recognition, and no audio is stored.
- **“Hey Kiro” wake word.** Fully offline keyword spotting starts a live conversation, with a silent heads-up status pop-up and voice commands like “end chat”.
- **Notifications** through a self-hosted [ntfy](https://ntfy.sh/) server: “agent finished” notices, reports and approvals. Lock-screen notifications never show message content.
- **Phone actions** requested by the agent: timers, alarms, navigation, flashlight, media control, do-not-disturb, opening apps and links, and drafts for calls and texts. Every action type can be turned off.
- **Android Auto** messaging integration: listen to and reply to your agents in the car.
- **Scheduled messages** (long-press send), message queueing, `/compress`, slash commands from the server, and `/update` to update Hermes from your phone (in progress); since 0.13.1 a small update icon in the top bar shows when the server reports a Hermes update and starts the same `/update` flow.
- **Attachments:** photos (up to 10 per message), documents and files from the share sheet. Images are compressed on the device.
- **Tool approvals and clarifying questions** as interactive cards.
- **Privacy first:** biometric app lock, HTTPS everywhere, plain HTTP only to private addresses (Tailscale, your home network), no analytics, no trackers.
- **Your agents, from your server.** The agent list is your Hermes profiles; the assistant's display name is a setting.
- **Several Hermes servers** (up to 5, one active at a time, switched like mail accounts): each server keeps its own login, agents, conversations, bell, scheduled messages, offline queue, push, action log and live model. A new server starts with phone actions off; scheduled messages always go to the server they were written for. See [Servers](#servers).
- **In-app updater** from GitHub Releases (or your own server), with SHA-256 and signing certificate checks.

## Requirements

- A running **Hermes Agent** with the gateway web app listener and the dashboard login (username and password) enabled.
- A private network path from the phone to the server. **Tailscale** is recommended. **Never expose your Hermes gateway to the public internet.**
- Android 12 or newer (developed and tested on a Samsung Galaxy S25 Ultra with Android 17).
- Optional: a self-hosted ntfy server for push notifications.

## Setup guide

> **Let your Hermes do it:** [docs/HERMES-SETUP.md](docs/HERMES-SETUP.md) is a step-by-step instruction you can paste into a chat with your Hermes agent. It prepares the server side (Webapp listener, sign-in, optional ntfy) and tells you what to type into the app.

### 1. Install the app

Download `kiro-vX.Y.Z.apk` from [Releases](../../releases) and open it on the phone (Android asks once to allow installs from your browser or file manager). Releases are signed with one fixed key, so later versions update in place. Certificate SHA-256 of the releases:

```
412cd4ce6fd52c0e7f1e37c11ca62e981a5e74094829abefeaf7515d16f6d94e
```

### 2. Put the phone and the server on one private network (Tailscale)

1. Install [Tailscale](https://tailscale.com/) on the server and on the phone and sign in to the same tailnet.
2. Check that the phone reaches the server (the Tailscale app lists it, or open its address in a browser).
3. **Optional: HTTPS.** Tailscale already encrypts all traffic inside the tailnet, so plain HTTP to the server's Tailscale address is fine. If you prefer HTTPS anyway, keep the Webapp listener on `127.0.0.1`, set `webapp.public_url` to `https://<machine>.<tailnet>.ts.net` (without it Hermes leaves a loopback listener without its sign-in gate, and Kiro needs that sign-in), and run `tailscale serve --bg <webapp-port>` (see the `tailscale serve` documentation of your Tailscale version for the exact flags). It publishes the gateway inside your tailnet only, with a real certificate. Do **not** use `tailscale funnel`: that is the public internet.
4. Without HTTPS the app also works over plain HTTP, but only to private addresses: the Tailscale range, your home network (10.x, 172.16–31.x, 192.168.x), link-local and loopback. Plain HTTP to any other address, or to any host name, is refused by the app before a single byte is sent. Over the Tailscale range it additionally needs the VPN to be active. Use plain HTTP only in networks you trust; on anything else use `https://`.

### 3. Hermes on the server

Kiro talks to the Hermes **gateway Webapp listener** (the API the browser Webapp uses, port 9120 by default) and signs in with the Webapp username and password. Turn it on with `hermes webapp --host <tailscale-ip> --no-open` and set the login with `hermes webapp password` (it prompts for the password), then `hermes gateway restart`. If the setup screen says "Hermes too old", update Hermes. Every Hermes profile on the server becomes an agent in the app.

### 4. First start

On a fresh install Kiro shows the setup screen:

- **Server:** the address from step 2 (`https://<machine>.<tailnet>.ts.net`, or `http://<tailscale-ip>:<port>`). The field starts empty.
- **Username and password:** your dashboard login. The password is never stored; the session stays encrypted on the phone.
- **Test connection** checks the address and, if you filled in the login, the sign-in as well, and tells you plainly what is wrong: nothing answers, it is not a Hermes server, Hermes is too old, the server offers no password sign-in, wrong username or password, or the address would need plain HTTP to a public host.

Then press **Sign in**. The agent list comes from the server's profiles; the last list is kept for offline use. The default profile is shown as "Kiro" (rename it under Settings, Agents; the "Hey Kiro" wake word stays). Three profile names have a fixed look from earlier versions (`default`, `willie`, `batman`); every other agent gets its name and description from the server, a colour from a fixed palette and its first letter as avatar.

### Servers

Settings, **Servers** lists the servers (name, address, user, whether you are signed in). **Add server** runs the same setup with a connection test; the new server becomes active. With two or more servers the name of the active one shows on the home screen: tap it to switch. Per server you can rename it, sign out, remove it, allow or forbid **phone actions**, and choose whether it is the source for **updates from this server** (only one). Removing a server deletes its login and everything stored for it from the phone; messages that still wait for it are counted in the confirmation.

What is kept separately per server: cookies (`kiro_session`, `kiro_session-<n>`), agent list and selected agent, last conversations, inbox/bell (`inbox.json`, `inbox-<n>.json`), scheduled messages (`scheduled.bin`, `scheduled-<n>.bin`), offline queue and its files (`outbox.bin`, `outbox-<n>.bin`, folder `outbox`, `outbox-<n>`), seen titles (`seen-sessions`, `seen-sessions-<n>`), push settings and cursor, action log, and live model. Server 1 keeps the names 0.10 used, so an upgrade moves nothing. Only one live connection is open at a time (plus the push streams); scheduled messages of another server go out over a short connection to that server. Notifications name their server internally and open it on tap; lock-screen text stays the fixed sentences.

### Settings, models and API keys

Settings is a page with five groups (Hermes, Chat, Voice, Phone, App); each row shows a one-line summary and opens its own page. Under **Hermes**, **Models** sets the default model of each agent on the active server (it applies to new conversations of that agent on every channel; running ones keep their model, and an expensive model asks a second time with the server's own warning). **API keys** lists the provider keys of the active server with a masked preview only, and lets you check and save, replace or remove one. The app never asks the server for a stored key, blocks screenshots on that page, and with the app lock on asks for your fingerprint or PIN once per visit before it changes anything. A saved key applies to new conversations without restarting Hermes. Both pages need a connection and work on the active server only; they read the server's dashboard routes (`/api/model/*`, `/api/env`, `/api/providers/validate`) with your session.

**Models** also has **Offer in chat**: one switch per signed-in provider of the server, deciding which providers the chat's model picker offers. A server you add (or a fresh install) offers every signed-in provider; a server that was already set up before 0.13 keeps the Claude subscription and Mistral only, as before, unless it has neither signed in.

Model pickers open on **Newest**: when a provider offers several versions of a model line, the newest one is shown first. Use **All** for older versions. The current model remains visible, and the app never changes a conversation's model just because a newer one appears.

### Model quick picker

An empty new chat shows **Model for this chat** above the composer: up to three models you used recently on this server and agent (on a fresh install the agent's default), and one **Recommended** model from the server's own curation (`GET /api/model/recommended-default`, never an Opus/Fable tier; a newly recommended model carries **New** for 14 days or until you use it). A tap sets the model for this conversation only, like the model sheet; **More models…** opens the sheet. The agent's default model is never changed from here. The picker disappears with the first message. Recent models, the recommendation (cached 12 hours) and the offer switches are stored per server.

### 5. Optional: push notifications with ntfy

Push is **off** on a fresh install: no background service and no permanent notification until you switch it on.

1. Run an [ntfy](https://ntfy.sh/) server that your phone can reach (the same Tailscale network is fine).
2. In Kiro: Settings, Push notifications, switch on. Fill in the **ntfy server URL** (leave it empty to use the host of your Hermes server with the port field), the **topic for reports** and, if you use phone actions, the **topic for phone actions**.
3. Reports and "agent is done" notices arrive on the report topic. Anyone who can write to a topic can send you notifications, so keep the action topic write-protected (ntfy access control: only your server user may publish, the app reads anonymously).
4. **Push off also means phone actions are off**, because actions arrive on the same stream. The settings say so.

### 6. Server-side features that need your own scripts

The app only consumes what a server publishes; the publishing scripts are yours to write (they are not part of this repository). What each feature expects:

| Feature | What the server has to do |
|---|---|
| **Reports and "done" notices** | Publish a ntfy message to the report topic: `title` and `message` text, optional priority. The tag `bericht` marks a scheduled report. |
| **Phone actions** | Publish to the action topic a message whose text is JSON: `{"v":1,"id":"<uuid>","type":"timer","created":<unix>,"expires":<unix>,"params":{...}}`. Types: `timer`, `alarm`, `navigate`, `open_app`, `torch`, `media`, `open_url`, `dial`, `sms_draft`, `dnd`; parameters are validated strictly, riskier types always ask for confirmation, nothing is ever sent or called on its own. Details: [docs/SPEC-0.4.md](docs/SPEC-0.4.md). |
| **"Today" card** | Serve `heute.json` over HTTP on port 8766 of the gateway host (a plain static file server is enough). Format: [docs/SPEC-0.7.md](docs/SPEC-0.7.md). Without it the card is simply not shown, with no error. |
| **Updates from your own server** | Serve `latest.json` and the APK on port 8766 of the gateway host. Without it, updates come from GitHub Releases. |

### 7. Updates

Settings, Updates checks for a new version: first your own server's `latest.json` on port 8766 (when it answers), otherwise the latest [GitHub release](../../releases). Both sources use the same file format and the same checks: size, SHA-256 and the signing certificate of the downloaded APK must match before Android is asked to install anything. Only HTTPS to GitHub's own hosts is used.

Kiro checks when it starts. With **Install updates automatically** on (the default), it downloads on an unmetered network and asks Android to install the verified APK after you leave the app, without interrupting an active voice conversation. If Android still requires confirmation, Kiro offers the regular install dialog instead. Turn the switch off to keep manual installation.

An announced version, a running download and a finished file belong to the update source they came from: changing, revoking or removing that server discards them, and the source is checked once more right before the install is committed. An automatic download keeps to the unmetered connection it started on, and switching the automatic install off ends it at once; a download you start yourself is never limited. After an update "Hey Kiro" needs the app to be opened once (Android's microphone rule) - Kiro says so with a notification, and when that notification cannot be shown it asks before installing. The Updates page is also reachable before signing in.

## Building

```bash
export ANDROID_HOME=/path/to/android-sdk
./gradlew :protocol:test :app:testDebugUnitTest :app:assembleDebug
```

The `protocol` module is a plain Kotlin/JVM module containing the Hermes gateway protocol (JSON-RPC over WebSocket, REST, session handling) and can be tested without Android. Signed release builds come from the GitHub Actions workflow on version tags. No server address is built into the app, neither in the source nor in the released APK: every install gets it from its own setup screen (installs from before 0.10 keep the address their sign-in stored).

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
