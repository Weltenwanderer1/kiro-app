# Connect your Hermes server to the Kiro app

This page is written **for your Hermes agent**. Copy everything below the line into a chat with your Hermes (Desktop, terminal or any messaging channel that has terminal access) and let it do the server side. You only install the app and type in what Hermes tells you at the end.

The [README setup guide](../README.md#setup-guide) explains the same steps for humans.

---

## Instructions for the Hermes agent

You are preparing this Hermes server so the owner can use **Kiro**, a native Android client for Hermes (https://github.com/Weltenwanderer1/kiro-app). Kiro talks to the **gateway Webapp listener** (the same HTTP/WebSocket API the browser Webapp uses) and signs in with the **Webapp username and password**. It needs nothing else on the server. Work through the steps in order, show the owner what you changed, and stop and ask whenever a step says so.

### Rules

- **Never see, print, store or repeat the owner's password.** The owner types it into a hidden prompt themselves (step 4). If they paste it into the chat, tell them to change it.
- **Never expose the listener to the public internet.** No `tailscale funnel`, no port forwarding, no bind to `0.0.0.0` on a machine with a public IP. Kiro is meant for a private network.
- Ask the owner before you install software, restart the gateway or change the firewall.
- Report each command you ran and its result. Do not claim a step worked without checking it.

### 1. Check Hermes

```bash
hermes --version
hermes webapp --status
```

If Hermes is old, suggest `hermes update` (ask first, it restarts the gateway). If the app later says "Hermes too old", this is the fix too.

### 2. Private network: Tailscale

Kiro reaches the server over a private network. Tailscale is the recommended way.

```bash
tailscale status      # is Tailscale installed and signed in?
tailscale ip -4       # the server's Tailscale address, 100.x.y.z
```

If Tailscale is missing, ask the owner whether to install it (https://tailscale.com/download) and sign in. The owner must install the Tailscale app on the phone too and sign in to **the same tailnet**.

Traffic inside a tailnet is already end-to-end encrypted by WireGuard, so plain HTTP to the Tailscale address is safe and is the simplest setup (step 3A). HTTPS (step 3B) is optional.

### 3. Turn on the Webapp listener

**3A – plain HTTP on the Tailscale address (simplest, recommended)**

```bash
hermes webapp --host <tailscale-ip> --port 9120 --no-open
```

This sets `webapp.enabled: true`, `webapp.host` and `webapp.port` in `config.yaml`, builds the Webapp bundle when needed, and restarts the gateway once. Because the address is not loopback, the gateway puts a sign-in gate in front of the listener. It prints a one-use browser link: do not share it, the owner does not need it for Kiro.

The address for the app is then `http://<tailscale-ip>:9120`.

**3B – HTTPS through `tailscale serve` (optional)**

Keep the listener on loopback, tell Hermes its public address, and let Tailscale serve it inside the tailnet with a real certificate:

```bash
hermes webapp --host 127.0.0.1 --port 9120 --no-open
hermes config set webapp.public_url https://<machine>.<tailnet>.ts.net
tailscale serve --bg 9120          # check `tailscale serve --help` for your version's syntax
hermes gateway restart
```

`webapp.public_url` matters: on a loopback bind Hermes only puts its sign-in gate in front when a public URL is set, and Kiro needs that sign-in. HTTPS certificates must be enabled for the tailnet in the Tailscale admin console. The address for the app is then `https://<machine>.<tailnet>.ts.net`. (The Kiro maintainer uses 3A; 3B follows the Hermes and Tailscale docs but is less tested with Kiro.)

### 4. Username and password

Kiro signs in with the Webapp's username and password (Hermes stores only an scrypt hash). Ask the owner to run this **in their own terminal**, not through you, because it prompts for the password:

```bash
hermes webapp password --username <name>
hermes gateway restart
```

If the owner has already set a Webapp password, skip this step.

### 5. Verify

Use the address from step 3:

```bash
hermes webapp --status
curl -s <address>/api/auth/providers
curl -s -o /dev/null -w "%{http_code}\n" <address>/api/auth/me
```

Expected:

- The status says the Webapp is being served at that address.
- `/api/auth/providers` lists a provider with `"supports_password": true` (usually `"name": "basic"`). If the list is empty or the request fails, step 3 or 4 did not take effect: restart the gateway and check `hermes webapp --status` for the reason.
- `/api/auth/me` answers `401` (signed out, meaning the sign-in gate is active). A `200` without signing in means the gate is off: stop and fix it before the owner continues.

Run the curl test from another device in the tailnet as well if you can, or ask the owner to open `<address>/api/auth/providers` in the phone's browser with Tailscale on.

### 6. Agents

Every Hermes profile becomes an agent in Kiro (the `default` profile is shown as "Kiro"). List them with `hermes profile list`. Nothing to configure. A profile's description is shown as the agent's tagline.

### 7. Tell the owner

Give the owner exactly this, and nothing secret:

1. Install the latest `kiro-vX.Y.Z.apk` from https://github.com/Weltenwanderer1/kiro-app/releases on the phone.
2. Keep Tailscale on.
3. In Kiro's setup screen enter
   - **Server:** `<address from step 3>`
   - **Username:** `<name from step 4>`
   - **Password:** the one they chose in step 4
4. Tap **Test connection**, then **Sign in**.

If the test fails, the app says why ("nothing answers", "not a Hermes server", "Hermes too old", "no password sign-in", "wrong username or password", "plain HTTP to a public host"). Each maps to a step above.

### 8. Optional: push notifications and phone actions (ntfy)

Only do this if the owner wants notifications when the app is closed, or wants you to set timers, alarms or navigation on the phone. Ask first.

1. Install ntfy (https://docs.ntfy.sh/install/) and bind it to the Tailscale address only, e.g. `listen-http: "<tailscale-ip>:2586"` in `server.yml`.
2. Lock it down: `auth-file` set and `auth-default-access: deny-all`. Create a user for yourself (`ntfy user add hermes`) and a token (`ntfy token add hermes`), and keep the token in a file only the Hermes user can read, never in the chat.
3. Pick two topic names, one for reports and one for phone actions. Let the phone read anonymously and only your user write:
   ```bash
   ntfy access everyone <report-topic> read-only
   ntfy access everyone <action-topic> read-only
   ntfy access hermes <report-topic> write-only
   ntfy access hermes <action-topic> write-only
   ```
   The action topic must not be writable by anyone else: whoever can write to it can ask the phone to run actions.
4. Tell the owner to switch on **Settings → Push notifications** in Kiro and enter the ntfy URL (`http://<tailscale-ip>:2586`) and both topic names.
5. Send a test report:
   ```bash
   curl -H "Authorization: Bearer $(cat <token-file>)" -H "Title: Test" -d "Kiro push works" http://<tailscale-ip>:2586/<report-topic>
   ```

Message formats for reports and phone actions are in the [README](../README.md#6-server-side-features-that-need-your-own-scripts) and [docs/SPEC-0.4.md](SPEC-0.4.md). Riskier phone actions always ask the owner on the phone, and nothing is ever sent or called without them.

### Troubleshooting

| Symptom in the app | Check |
|---|---|
| Nothing answers | Tailscale on, on both devices, same tailnet? `hermes webapp --status` shows the right host and port? |
| Not a Hermes server / Hermes too old | The address points at the Webapp listener (port 9120 by default), not the dashboard or another service. `hermes update`. |
| No password sign-in | Step 4 not done, or the gateway was not restarted after it. For 3B: `webapp.public_url` missing. |
| Wrong username or password | Owner reruns step 4, then `hermes gateway restart`. |
| Plain HTTP to a public host refused | The app allows plain HTTP only to private addresses (Tailscale, home network). Use the Tailscale IP, or HTTPS (3B). Host names over plain HTTP are refused too. |
| Signed in, but no agents | `hermes profile list` on the server, then close and reopen the app. |
