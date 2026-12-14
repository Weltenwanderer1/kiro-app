# Kiro 0.11 – Several Hermes servers

Version 0.11.0, versionCode 1100. Base: v0.10.0 (`8de44b7`) plus the docs commit `f776b46`.

## Goal

One app, several Hermes servers. The owner adds a second (or third) Hermes server, for example a friend's or a test server, and switches between them like between accounts in a mail app. Everything that belongs to a server stays with that server. Nothing the owner set up before has to be entered again.

## Model: one active server, quick switch

- Exactly **one server is active** at a time. Chat, conversation list, agents, bell ("Today done"), live mode, "Hey Kiro", the quick settings tile, the widget, Android Auto and the share target always work with the active server.
- No merged conversation list across servers (non-goal, see below).
- At most **5 servers**.

## Servers screen

Settings → **Servers** (new entry at the top of the settings):

- List of servers: label, address, username, a mark for the active one.
- **Add server**: opens the existing setup screen (address, username, password, "Test connection", "Sign in"). Same checks and same cleartext rules as the first start. After signing in the new server becomes active.
- Per server: **Make active**, **Rename** (label, default: host name), **Sign out** (keeps the server, drops its login), **Remove**.
- **Remove** asks for confirmation. If the server still has scheduled or unsent messages, the dialog says how many will be dropped. Removing the active server switches to the next one; removing the last one leads to the setup screen.
- Per server switches: **Phone actions allowed** and **Updates from this server** (see below).

## Quick switch

When more than one server is set up, the active server's label is shown where the agents are listed (top of the home screen / contact list). Tapping it opens a short list of servers; picking one switches. With a single server nothing changes in the UI.

Switching closes the connection to the old server, connects to the new one and shows its last conversation. Drafts stay with their conversation.

## What belongs to a server (separate per server)

- Address, username, **login cookies** (one cookie jar per server, also when two servers share a host with different ports: cookies of server A are never sent to server B).
- Agent list and its offline cache, "show all server agents", selected agent, last conversation per agent.
- Seen-conversations cache, bell ("Today done") state, pinned list cache.
- Scheduled messages and the offline outbox.
- Live model and live effort (models are server specific; a missing model falls back like today).
- Push settings: on/off, ntfy address and port, report topic, action topic.
- Inbox entries from push reports (tagged with their server; the inbox shows a small server label when more than one server exists).
- Phone action ledger (dedupe key includes the server).

Global (same for all servers): app lock, language, speech and voice settings, "Hey Kiro" settings, update state, notification permission flags, theme.

## Push

- Every server with push switched on gets its own ntfy stream (same rules as today, derived from that server's settings). Identical ntfy URL + topics are subscribed only once.
- Lock-screen texts stay the fixed sentences ("New message" / "Neue Nachricht"), never a server or agent name.
- Tapping a notification switches to that notification's server and opens the conversation.

## Phone actions

- Phone actions (timer, alarm, navigation, …) are only executed when they come from a server with **Phone actions allowed** switched on.
- For a newly added server this switch is **off**. Turning it on shows a one-line warning ("This server can then set timers, alarms and similar on this phone.").
- Actions from a server without permission are dropped silently (logged locally, no notification).
- The confirmation rules for risky actions stay as they are.

## Scheduled and unsent messages

Always delivered to **the server they were written for**, also when another server is active (short connection to that server just for the delivery). Never to another server. If that server cannot be reached, the existing retry and failure paths apply.

## Updates

- GitHub stays a source for everyone.
- The own-server update source (`:8766/latest.json` on the server host) is used only for servers with **Updates from this server** on. At most one server can have it; turning it on for one turns it off for the others. Default: on for the migrated server, off for new servers.
- APK signature checks stay as they are.

## Migration from 0.10

- The existing configuration becomes server #1, label = host name, active, **Phone actions allowed** = its current actions setting, **Updates from this server** = on.
- All existing data (cookies, caches, bell, scheduled, outbox, inbox, push, ledger, live model) is assigned to server #1 without re-login and without losing anything.
- New test `UpgradeFrom0100Test` (same idea as `UpgradeFrom0912Test`): a 0.10 install starts on 0.11 signed in, with the same agents, push on, scheduled messages kept, no setup screen. `UpgradeFrom0912Test` stays green.

## Tests (main flow and important failures)

- Add a second server, switch both ways, each shows its own agents and conversations.
- Cookie isolation: two servers on the same host with different ports, each keeps its own login.
- A scheduled message for server A is sent to A while B is active.
- An action from a server without permission is not executed; with permission it is.
- Remove a server: its cookies, caches, scheduled messages and push stream are gone; the other server is untouched.
- Notification tap from the non-active server switches to it.
- Migration test above.

## Constraints

- No new Android permissions (`aapt2` permission diff empty).
- No personal data in code, tests, fixtures or docs (`redact-private.py --check` = 0). Example servers use `100.64.0.1` / `100.64.0.2` and `/home/user`.
- No change on the Hermes side.
- Strings in EN, DE, ES.
- Memory: at most 5 servers, at most one live WebSocket at a time (plus the push streams and short delivery connections).

## Non-goals

- A merged conversation list or bell across all servers.
- Syncing settings between servers.
- Different language or voice settings per server.
