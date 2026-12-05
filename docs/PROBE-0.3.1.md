# Live-Proben 0.3.1 (Befehle + Chatliste)

Aufgezeichnet gegen das echte Gateway (`http://100.89.227.22:9120`, Hermes 0.23.6), nur Mistral-Modelle, nur eigene Probe-Sessions
(danach gelöscht). Recorder: `spike/spike_slash.py` (Szenarien `catalog,sessions,slash,telegram,turn,paging`), `spike/probe_delete.py`,
`spike/probe_mutate_fence.py`. Fixtures: `spike/fixtures/canonical/14`–`21`. Aufruf: `PYTHONPATH=. ~/.hermes/hermes-agent/venv/bin/python spike_slash.py --base URL --scenarios …`.

## Befehle

| Frage | Befund (Fixture) |
|---|---|
| Liste | `commands.catalog` (14): `pairs`, `categories`, `commands` (je Name `slash_exec`, `desktop`), `canon` (Alias → Name), `skills` (`{/name:{usage,origin}}`, im Fixture entfernt). `pairs` ist nicht vollständig: lauffähige Befehle wie `/status`, `/context`, `/approve` stehen nur in `commands` → die App bietet sie mit dem Namen allein an; Aliase (`/ctx`, `/v`) nicht. |
| Ausführen | `slash.exec` (15): `{type:"exec", output}`; bei Befehlen, die einen Turn starten (`/plan`, Skills): `{type:"send"\|"skill", message, display, notice?}` → die App schickt `message` per `prompt.submit`, die Nutzer-Bubble zeigt `display`. |
| Nicht ausführbar | Fehler **4001 `unsupported_command`** (`/model`, `/queue`, `/new`, unbekannte Namen). 4018 kam in den Proben nicht vor (Skills und `/plan` antworteten direkt mit `type:"skill"`/`"send"`); laut Code (`methods_tools.py`) gibt es 4018 z. B. bei `/backup snapshot restore`. Der Rückfall auf `command.dispatch` ist deshalb nach SPEC eingebaut und mit gespielter 4018 getestet. `command.dispatch` liefert dieselben Formen (18). |
| Session nötig | `slash.exec` braucht eine Session; in einem leeren Entwurf wird sie für den ersten Befehl angelegt. |
| Nachladen | Nach einem Neuladen steht der volle Skill-/Modus-Prompt als Nutzerzeile im Transkript (`display` fehlt in `display_metadata`). Die App erkennt `[/<name> — …` und `[IMPORTANT: The user has invoked the "<name>" skill` und zeigt `/<name>`. |
| `/restart` | Nur für Messaging registriert (`desktop:"messaging"`, `slash_exec:false`); kein RPC zum Neustart. Einziger Weg: `POST /api/gateway/restart` (Dashboard-Route „Gateway neu starten, laufende Turns unterbrechen“). **Nicht aufgerufen** (Regel: kein echter Neustart während der Arbeit); `GET`/`OPTIONS` sagen auf :9120/:9119 nichts über die Route aus. Die App behandelt 404/405/401 mit klarer Meldung. |

## Chatliste

| Frage | Befund |
|---|---|
| Quellen | `session.list` (16, 20): `source` ∈ `local`, `gui`, `tui`, `telegram`, `cron`; `running`, `last_active_at`, `last_reply`, `preview`. Kanban/Tool sind serverseitig ausgefiltert. |
| Paging | `next_cursor` (opak) + Parameter `cursor`; derselbe `limit` pro Seite, anderer Wert wird akzeptiert (20). Cron-Zeilen können eine Seite fast füllen → die App lädt bis zu 4 Seiten nach, bis genug sichtbar ist. |
| Telegram lesen | `session.transcript` eines Telegram-Eintrags geht (17), ohne ihn zu übernehmen. |
| Telegram fortsetzen | **Riskant**: `session.resume` hängt die Zeile in die Telegram-Lane ein (`gateway/session_route_recovery.py`); Antworten gingen über den gepinnten Bot in Günthers echten Chat zurück. Deshalb nie resumed (auch nicht zur Probe): Telegram-Einträge nur lesend + „Hier weitermachen“ (neuer App-Chat, Entwurf „Weiter von Telegram-Chat „<Titel>“: “). |
| Umbenennen / Löschen | `session.mutate` mit `operation:"rename"` (`payload.title`) bzw. `"delete"`. Beide brauchen `expected_revision` **und** `expected_generation` (sonst `invalid_params`, 19). Ohne vorheriges Resume: Start mit 0/0, die Antwort `revision_conflict` trägt die echten Werte, ein zweiter Versuch gelingt (21). Die App erlaubt beides nur für eigene Chats (`local`/`gui`). |
