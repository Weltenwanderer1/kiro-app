# Kiro App 0.14 — Readable settings text and a voice picker

Status: planned. Two parts, one release.

## 1. Bug: dark text on settings pages (P1, visible)

**Symptom (device, 0.13.1):** on Settings → Models the page title ("Models") and the provider names next to the switches
("Claude subscription", "Mistral API", …) are near-black on the black background and unreadable. Texts with an explicit
color (accent group label, dim notes, the "model · provider" line) are fine.

**Root cause:** `KiroTheme` (`ui/Theme.kt`) only installs `MaterialTheme`; nothing provides `LocalContentColor`, and the
settings screen is hosted in a plain `Box` (`MainActivity`), not a `Surface`. Every `Text(...)` without `color =` therefore
falls back to Material's default content color (black). Affected at least: `SettingsPage` title, `SettingToggleRow` title,
`ModelsPageContent` header and agent names, and any other `Text` without a color under a non-`Surface` parent.

**Fix the class, not the row:** `KiroTheme` provides `LocalContentColor provides KiroColors.Text` around its content
(dialogs, buttons and surfaces keep setting their own content colors). Then grep for screens that relied on the black
default (there should be none; a `Text` on a light `Cta` button gets its color from the button).

**Test:** a Compose test that renders `SettingsPage` + `SettingToggleRow` inside `KiroTheme` without a `Surface` and asserts
the resolved text color is `KiroColors.Text` (not black). Keep it small.

## 2. Feature: choose the speaking voice per agent

**Wish (owner):** pick the voice the agent speaks with in live conversations and read-aloud, from a list that stays current.

**Important framing:** Parakeet and Whisper (Settings → Speech) only *listen* (speech recognition on the phone). They have
no voices. The voice that speaks is the server's TTS (`tts.provider` + `tts.<provider>.voice|voice_id` in the agent
profile's `config.yaml`). The picker therefore lives on the same page ("Speech & live mode"), as its own group "Voice".

### Where the data comes from (no Hermes change)

- **Read:** `GET api/config?profile=<p>` (REST, same login as the other admin pages). Parse **only** the `tts` block:
  `provider`, and the provider's voice key. Never log, store or keep the rest of the response (other blocks may hold
  secrets on foreign servers). Nothing of it is persisted.
- **Write:** `PUT api/config?profile=<p>` with the minimal body
  `{"config": {"tts": {"<provider>": {"<voice key>": "<value>"}}}}`. The server deep-merges it (Hermes Desktop uses the
  same route for this field). Read back with the GET afterwards and show the stored value. Errors: 401/403 → login
  problem text, 409 (locked/managed config) → "managed on the server", others → generic failure; nothing changes locally.
- Voice key per provider: `edge` → `voice`; `elevenlabs` → `voice_id`. Other providers (openai, gemini, mistral, xai,
  piper, …): show the current value read-only with the note "this provider's voices can be changed in Hermes Desktop".
  Reason: their voice lists need the vendor key, which stays on the server, and Hermes has no list route for them; a
  hard-coded list would go stale.

### Lists that stay current

- **Edge (default TTS of Hermes):** the phone fetches Microsoft's public Edge voice list over HTTPS
  (`https://speech.platform.bing.com/consumer/speech/synthesize/readaloud/voices/list?trustedclienttoken=6A5AA1D4EAFF4E9FB37E23D68491D6F4`,
  the constant edge-tts itself uses). Nothing is sent but the request. Only fetched when the picker opens; cached in memory
  (and at most once per day in a small app-global cache file is fine, no server data in it). Show `FriendlyName`-derived
  label, locale and gender. Default filter: voices of the app language (German → `de-*`), a switch "All languages".
  If the fetch fails: show the current voice plus a note "list not reachable, try again" — never a hard-coded list.
- **ElevenLabs:** `GET api/audio/elevenlabs/voices?profile=<p>` (server route, key stays on the server). `available:false`
  → "no ElevenLabs key on this server".
- **The current voice is always shown and selectable**, even if the list does not contain it (e.g. `de-DE-FlorianMultilingualNeural`
  works with edge-tts but is missing from Microsoft's list).

### UI

- Settings → "Speech & live mode" gets a group "Voice": one row per agent (same agent list as the Models page) with
  "voice name · provider". Tap → picker sheet with search, list, the current voice marked (same look as the model picker).
- Choosing a voice: no confirm dialog (low risk, reversible), but the app-lock write unlock applies like other admin writes.
  After the read-back: a "Listen" button speaks one fixed short sample sentence through the existing speak-stream path for
  that agent (app language), so the owner hears the new voice.
- A note under the group: "Changes the agent's voice on this server, also for voice replies in Telegram and other chats."
- Active server only; a server switch while a request runs must not write to the wrong server (same rule as Models).

### Out of scope

- No local Android TTS, no voice cloning, no per-conversation voice, no change of the TTS provider itself.
- No Hermes change.

## Acceptance

- Gate green (protocol + app + assembleDebug + `lintDebug` with 0 `NewApi`), `redact-private.py --check` = 0.
- No new permissions (INTERNET already present). Manifest diff empty.
- Tests (MockWebServer, no live writes): read tts block for edge/elevenlabs/other; PUT body is exactly the minimal block;
  read-back shown; 409 → managed text; Edge list parse + language filter + current voice kept when missing; Edge fetch
  failure → no fallback list; the contrast test from part 1.
