# Kiro 0.12 – Settings rework, models and API keys

Version 0.12.0 (code 1200). Base: v0.11.0 (`444c060`).

## Goal

1. Settings are one long bottom sheet with ~15 blocks today. Turn them into a clear, grouped settings screen.
2. New: manage the AI models of the agents on the active server.
3. New: enter, replace and remove provider API keys on the active server.

The owner should be able to do from the phone what they would otherwise do in Hermes Desktop on the
"Models" and "Keys" pages, for the main cases only.

## 1. Settings structure

A full-screen settings page (not a bottom sheet) with a top bar, the active server as a header card
and grouped rows. Each row opens a sub-page with back navigation (system back works). No new design
language: tokens and wrappers from `ui/Theme.kt` only.

Main page (order):

| Group | Row | Contents (existing code moves, behaviour unchanged) |
|---|---|---|
| Server | header card | active server label + address + user; tap → existing servers screen |
| Hermes | **Models** | new, section 2 |
| Hermes | **API keys** | new, section 3 |
| Hermes | Agents | `AgentSettings` |
| Chat | Chat display | `ChatDisplaySettings` |
| Chat | Planned messages | `ScheduledSettings` |
| Voice | Speech & live mode | `SpeechSettings`, `LiveModelSettings` |
| Voice | "Hey Kiro" & assistant | `WakeSettings`, `AssistSettings` |
| Phone | Notifications | `PushSettings` |
| Phone | Phone actions | `ActionSettings` |
| App | Security | app lock |
| App | Language | `LanguageSetting` |
| App | Updates | `UpdateSettings` |
| App | About | version, licences |
| – | Sign out (bottom) | unchanged confirm dialog |

- Each row shows a one-line summary in dim text (e.g. "On · 2 topics", "Claude Sonnet 5.5", "3 keys set").
- Rows that need the server (Models, API keys, Agents) are disabled with "Offline" when signed out
  or unreachable.
- With one server the header card looks like today's server row; no extra clutter.
- Move the settings UI out of `HomeScreen.kt` into `ui/settings/` (one file per sub-page).
  Do not grow `AppContainer.kt` (already ~1190 lines): new server calls go into
  `protocol` (`ServerAdmin.kt`), the state into its own small controller.

## 2. Models

Server API (Hermes `hermes_cli/web_routers/models.py`, all behind the existing session cookie on
the webapp listener):

- `GET /api/model/info?profile=<p>` → `{model, provider, effective_context_length, capabilities}`
- `GET /api/model/options?profile=<p>` (`&refresh=true` for "Refresh") → providers with model lists
  (same shape as the `model.options` RPC that `ModelSheet.kt` already parses – reuse that parser)
- `POST /api/model/set?profile=<p>` body `{scope:"main", provider, model}` →
  `{ok:true}` or `{ok:false, confirm_required:true, confirm_message}`; then resend with
  `confirm_expensive_model:true` only after the user confirms. `503` with "Restart required" → show
  that text.

UI:
- One row per agent (= Hermes profile, from the existing agent list) with its current default model
  and provider.
- Tap → picker (providers as sections, models as rows, current one marked, search field, "Refresh").
- Before saving: dialog "Default model for <agent> on <server>. Applies to new conversations of this
  agent on all channels (also Telegram). Running conversations keep their model." Then save, re-read
  `/api/model/info` and show the result.
- Show `confirm_message` (expensive model) as a second dialog.
- Out of scope: auxiliary models, MoA, custom endpoints, context-length override, OAuth logins.
  The per-chat model switch (`ModelSheet`) stays as it is.

## 3. API keys

Server API (`hermes_cli/web_routers/config_env.py`):

- `GET /api/env?profile=<p>` → map `KEY → {is_set, redacted_value, description, url, category,
  is_password, provider, provider_label, provider_primary, advanced, channel_managed, custom}`
- `POST /api/providers/validate` body `{key, value}` → `{ok, reachable, message}`
- `PUT /api/env` body `{key, value, provider_setup:true}` → save
- `DELETE /api/env` body `{key}` → remove
- **Never call `POST /api/env/reveal`.** The app never shows a stored key, only `redacted_value`.

UI:
- List of providers (grouped by `provider_label`, only rows with `provider_primary` or `is_set`;
  `channel_managed` and `advanced` hidden behind "Show all"). Each row: provider name, "Set ·
  sk-…a1b2" or "Not set", link to `url` ("Get a key").
- Tap → sheet with a single masked field (password keyboard, no autocorrect/suggestions, no
  autofill-save, "show" toggle while typing only), buttons "Check & save", "Remove".
- "Check & save": validate first; `ok:false, reachable:true` → show message, do not save;
  `reachable:false` → "Could not check the key. Save anyway?"; then `PUT`.
- "Remove": confirm dialog naming the provider and the server.
- Agent scope: keys belong to the profile. Default is the `default` profile; a small agent selector on
  the page switches `profile=`.
- Result line after save: "Saved. New conversations use it." If the server needs a gateway restart for
  the key to apply, say so (check Hermes code).

## Security rules (blocking)

- The key value lives only in the text field state and the one request body. Not in prefs, files,
  logs, crash reports, `toString()`, analytics, clipboard, saved instance state or the draft store.
  Clear the field after send and when the sheet closes.
- `FLAG_SECURE` on the API-key sheet (no screenshots, not in the recents preview).
- If the app lock is on, require biometric/device unlock before saving or removing a key and before
  changing a model (one unlock per settings visit is enough).
- Only the active server; the page header names it. No cross-server copying of keys.
- Plain HTTP only where the app already allows it (private/Tailscale addresses); unchanged rules.
- No new Android permissions.
- Lock screen / notifications never mention keys or models.

## Tests

- Navigation: every old setting reachable from the new structure (one test per sub-page).
- Models: list, pick, confirm dialog, `confirm_required` path, 503 text, re-read after save,
  `profile=` sent.
- Keys: redacted display, validate → reject/unreachable/ok paths, PUT/DELETE bodies, `reveal`
  never called, field cleared after send, value absent from any persisted state.
- Multi-server: both pages always talk to the active server only; switching server reloads them.
- `UpgradeFrom0100Test`, `UpgradeFrom0912Test`, `MultiServerTest` stay green.

## Not live-probed

The write endpoints are not exercised against the real server (it is the owner's live config). Shapes
come from the Hermes code; tests use a fake server. Read-only probes need a signed-in session.
