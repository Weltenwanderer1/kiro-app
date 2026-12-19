# Kiro 0.13 — Model quick picker in a new chat

Owner wish: when a new conversation starts, show a picker in the middle of the empty chat, above the composer,
with the **three models used most recently** plus **one recommended model** that is current, strong for its price
and available with the providers this server actually has. New users should discover better models without
knowing model names.

Version `0.13.0`, code `1300`.

## 1. Where and when

- Shown only in an **empty new conversation** (no message in the timeline yet), centred in the free space above the
  composer. Typing does not hide it; it disappears after the first message is sent and never comes back in that chat.
- Not shown in the live (voice) mode, in existing conversations, or when nothing can be offered (no catalogue).
- Layout: a short title ("Model for this chat"), then up to four chips/rows: three "Recent" entries and one
  "Recommended" entry, plus a small "More models…" link that opens the existing `ModelSheet`.
- The entry that is currently active for this chat is marked (same look as in `ModelSheet`).
- Uses the tokens and wrappers from `ui/Theme.kt`. Touch targets at least 48 dp. TalkBack reads model, provider and
  role ("recent" / "recommended" / "new").

## 2. What picking does

- Picking an entry sets the model **for this conversation only**, exactly like a pick in `ModelSheet` today
  (session override). It never changes the agent's default model, so no confirmation dialog is needed.
- The header chip updates the same way as after a `ModelSheet` pick (pending "…" until the server confirms).
- If the server refuses the pick, show the same error as `ModelSheet` and keep the previous model.

## 3. Recent models

- Stored **per server and per agent** (multi-server rule: server 1 keeps the plain key, server n gets `@<n>`).
- An entry is recorded when a turn has actually run with that model (model/provider confirmed by the server for the
  session), not on a mere pick. Most recent first, de-duplicated by (provider, model), up to 6 stored so that
  unavailable ones can be skipped.
- Only entries that are still offered by the current catalogue (section 5) are shown, at most 3.
- If there are fewer than 3, show fewer. On a fresh install with no history, the agent's default model is the first
  "Recent" entry.

## 4. Recommended model

Source: the server's own curation, so it stays current with every Hermes update and needs no app release.

- For each provider offered in the chat (section 5), in display order, call
  `GET /api/model/recommended-default?provider=<slug>&profile=<agent>` (session cookie, read-only for the app).
  Hermes picks a cost-safe default from the current catalogue and never returns a frontier tier (Opus/Fable).
- Take the first non-empty answer that is **not already among the shown recent entries** and that is offered by the
  catalogue. As a safety net the app also skips Anthropic frontier tiers itself (`claude-` + `opus-`/`fable-`
  token, same rule as Hermes `_is_anthropic_frontier_tier`).
- **"New" badge:** the app remembers, per server and agent, the recommended model ids it has shown before. If the
  recommendation is a model id that was never recommended before on this server/agent (and it is not the very first
  fetch, which only sets the baseline), the entry carries a "New" badge for 14 days or until it is used once.
- No recommendation (all answers empty, all already recent, endpoint missing on an older server, error, timeout):
  show no fourth entry. Never block the chat; timeout 10 s; cache the answer per server/agent for 12 h.
- The subtitle of every entry shows the provider name (as in `ModelSheet`).

## 5. Which providers are offered (fixes chat model choice for other Hermes owners)

Today the chat `ModelSheet` only offers a fixed allow-list (Claude subscription, Mistral). On another owner's server
the sheet can be empty. From 0.13:

- Settings → Models gets a per-server section "Offer in chat" with one switch per **authenticated** provider of
  the server (from `/api/model/options`).
- Defaults: a server that existed before the update and has at least one allow-listed provider authenticated keeps
  exactly the old allow-list (nothing changes for the existing owner). Every other server (new servers, fresh
  installs, existing servers without any allow-listed provider) offers all authenticated providers.
- Stored per server. `ModelSheet`, the quick picker and the recommendation all use this same set.
- Allow-listed providers keep their order on top; friendly names from `ModelNames` stay.

## 6. Rules

- No new permissions, no network destinations beyond the active Hermes server. No writes to the server besides the
  existing per-session model pick.
- Never `config.set`, never `/api/model/set` from the quick picker.
- Everything server-related is stored per server (section 3 and 4 keys, section 5 set).
- Texts in EN/DE/ES.
- Tests (main flow and key error cases, no matrices): picker shows in an empty new chat and hides after the first
  send; pick sets the session model and not the default; recents are recorded on confirmed turns only, skip
  unavailable models, max 3; recommendation skips recents and frontier tiers, handles empty/404/timeout; "New" badge
  baseline, appears on a changed recommendation, clears after use or 14 days; provider-set migration (existing
  allow-list server unchanged, server without allow-listed provider gets all); per-server separation.
- Live probes only read (`GET`) against the real server; picks only in mocked tests.

## Not included

- Prices or benchmark scores in the picker (the server does not expose them per provider).
- Changing the agent's default model from the picker (stays in Settings → Models with confirmation).
