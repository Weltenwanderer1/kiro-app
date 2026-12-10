# SPEC 0.10 – Kiro for every Hermes owner

Request (Günther, 2026-12-09/10): friends who run their own Hermes should be able to install Kiro, log in to *their* server and use it. The repository is public, and releases are on GitHub.

**Hard rule: nothing changes for existing installs.** Günther's server address, login, agents, push, phone actions, update source, wake word and name keep working after the update with no new setup. A migration test simulates an upgrade from 0.9.12 with real preferences.

## 1. First-run setup
- On a fresh install with no saved server, a setup screen asks for:
  - the server address,
  - the username and password (dashboard login),
  - and offers a “Test connection” button.
- Short help text: Hermes with the gateway web app listener, reachable over Tailscale. Recommend HTTPS via `tailscale serve`, and say plainly: never expose Hermes to the public internet.
- Error messages must be clear: unreachable, wrong login, not a Hermes server, Hermes too old.
- The default server address (the author's Tailscale IP) is removed for fresh installs. The address field starts empty.

## 2. Network security
- Today clear text is allowed only to `100.89.227.22` (`network_security_config.xml`).
- New rule: HTTPS everywhere. Plain HTTP only to private addresses: Tailscale CGNAT `100.64.0.0/10`, RFC 1918, link-local, and `*.ts.net` is HTTPS anyway. Enforce this in an OkHttp interceptor next to `VpnGuardInterceptor` (the network security config can't express IP ranges).
- HTTP to public addresses is refused with a clear message.
- Unit tests cover the address classifier.

## 3. Agents from the server
- The agent list comes from the server (`profiles.list`; probe its format read-only and add a fixture) instead of the hard-coded `Contacts`.
- Known profiles keep their current name, tagline and colour (default→Kiro, willie, batman). Unknown profiles get their name from the server, a colour derived from a palette and their first letter as the avatar.
- Fall back to the cached list when offline.

## 4. Optional server extras
- **Push (ntfy):** a setting with “ntfy server URL”, topic(s) and an on/off switch.
  - Existing installs keep today's values (gateway host, port 2586, topics `kiro` / `kiro-act`).
  - Fresh installs start with push **off**: no foreground push service, no permanent notification.
  - Push off also means phone actions are off. The settings explain this.
- **Heute card / `heute.json` / own update server (port 8766):** used only when reachable, with no errors otherwise.
- **Display name of the assistant:** a setting, default “Kiro”. The “Hey Kiro” wake word stays. **Assess (don't build)** whether a custom wake word is feasible with the sherpa-onnx KWS model (text→token conversion on the device) and report back.

## 5. Updates from GitHub Releases
- Update sources:
  1. the own server's `latest.json` on port 8766 when it is reachable (Günther, unchanged),
  2. otherwise the GitHub Releases API: `https://api.github.com/repos/Weltenwanderer1/kiro-app/releases/latest`.
- From now on every release also gets a `latest.json` asset in the same format (versionName, versionCode, apk, size, sha256, certSha256, notes). The release step attaches it.
- The APK SHA-256 and the signing certificate check (`412cd4ce…d94e`) stay mandatory for both sources.
- Only HTTPS to `api.github.com` / `github.com` / `objects.githubusercontent.com` (follow the redirects).

## 6. No personal data in the APK
- Remove the author-specific defaults from code that runs on fresh installs: server IP, topics, names in texts.
- A test scans `app/src/main` for `100.89.227.22` and similar values; allowed only in the migration code, which reads existing prefs.

## 7. README
Add a setup guide in English: install the APK, Tailscale, the Hermes gateway web app and dashboard login, an optional ntfy setup, and which features need server-side scripts (phone actions, reports, Heute card).

## Tests
- Fresh install: setup flow with MockWebServer (success, wrong password, unreachable, HTTP to a public IP refused).
- Upgrade from 0.9.12 preferences: no setup screen, identical server, contacts and push settings.
- Agent list from `profiles.list` (fixture), offline fallback.
- Updater: GitHub release JSON and `latest.json` asset parsing, certificate/SHA mismatch rejected, own server preferred when reachable.
- Address classifier for the clear-text rule.

Version 0.10.0 / 1000.
