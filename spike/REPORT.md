# kiro-app – Protokoll-Spike gegen Hermes-Dashboard (04.12.2026)

Stand: Hermes v0.23.5 (`fba62c01e1`). Testziel war eine temporäre zweite Instanz `hermes dashboard --host 127.0.0.1 --port 9198 --skip-build --isolated` mit den echten Profilen und `state.db`. Produktion (:9119) und das Gateway liefen unverändert weiter. Die Instanz ist beendet, die Ports 9198/9197 sind zu, und `dashboard --status` zeigt nur noch die Produktion.
Skript: `spike.py` (`--auth loopback|basic`, Passwort nur per Env-Variable). Fixtures: `fixtures/*.json` mit echten, redigierten Frames.

## Sicherheitsvorprüfung (Code)
- Eine Standalone-`hermes dashboard`-Instanz startet **keinen** Cron-Ticker; der läuft nur bei Desktop-eigenen Backends (`HERMES_DESKTOP=1` + Token). Gestartet werden: Auto-Archive-Ticker, Selftest, Hosted-Rooms-Service und PTY-Reaper.
- Ohne `--isolated` hängt sich eine zweite Instanz an den Host-Owner an oder verweigert den Start (Exit 78).
- Mit `--isolated` arbeitet sie nur beobachtend. Der Orphan-Reaper tötet nur Owner mit PPID 1; die Produktion hängt an `systemd --user`.

## Verifiziert (echt ausgeführt)
1. **Verbindung**: `ws://…/api/ws?token=<REDACTED>`. Auf Loopback steht das Token in `window.__HERMES_SESSION_TOKEN__` aus `GET /`, REST nutzt den Header `X-Hermes-Session-Token`. Ohne Token antwortet REST mit 401.
   - Erstes Frame: `{"method":"event","params":{"type":"gateway.ready","payload":{skin, change_events, heartbeat, replay_epoch}}}`
   - `client.capabilities {server_requests:true}` liefert `{server_requests:[approval, clarify, sudo, secret, …], canonical_clarify_batch:true, …}`.
   - `gateway.ping` → `{ok:true}`.
   - **`runtime.describe` → -32601.** Der Server handelt keinen Subprotokoll-Wert aus (`null`). Das Standalone-Dashboard spricht den **Legacy-TUI-Katalog** (`tui_gateway`), nicht den kanonischen `hermes-gateway-v1`-Vertrag des Gateway-Listeners.
2. **Turn pro Profil** (`default`, `willie`, `batman`):
   - Aufruf: `session.create {profile, title}` → `{session_id (8 Hex, Laufzeit-ID), stored_session_id (DB), info:{model, profile_name, desktop_contract:8, lazy:true}}`.
   - **`client:{name,kind:"mobile"}` wird mit Code 4000 abgelehnt** („Extra inputs are not permitted“).
   - `prompt.submit {session_id,text}` → `{status:"streaming", user_row_id}` nach ca. 50 ms.
   - Events: `session.info` → `message.start{turn_id}` → `session.title` → `thinking.delta`* → `message.delta{text,turn_id,segment,offset}`* → `message.complete{text,usage,status:"complete",persisted_turn}`. Dazu kommen globale Events `sessions.changed`, `projects.changed`, `cron.changed` und `session.reclaimed` mit leerer `session_id`.
   - Session-Events tragen ein `seq`.
   - Erstes `message.delta` nach 7,9 s (default/Claude), 11,5 s (willie) und 6,9 s (batman), jeweils inklusive Kaltaufbau des Agents. Warme Folgeturns liegen bei ca. 4–5 s.
3. **Clarify**:
   - Anfrage: `{"id":"srq-…","method":"clarify","params":{session_id,questions:[{qid:"q0",question,choices:["Rot (Recommended)","Blau"],multi_select:false}]}}`
   - Antwort: `{"id":"srq-…","result":{"answers":{"q0":"Blau"}}}`
   - Danach kommt `tool.complete` mit `outcome:"submitted"`, das Agentenergebnis war „Blau“.
   - Achtung: Der Server hängt an `choices` „(Recommended)“ an; als Antwort funktioniert der Originaltext.
4. **Approval** (willie, `approval_mode: manual`):
   - Anfrage: `{"method":"approval","params":{session_id,command,description,pattern_key(s),request_id,timeout_s:240,allow_session,allow_permanent,choices:["once","session","always","deny"]}}`
   - Antwort: `{"choice":"deny"}`. Danach kommt `tool.complete.result.status:"blocked"`; das Dummy-Verzeichnis blieb `0700`.
   - Erster Versuch mit `rm -rf <scratch-dummy>`: Er lief ohne Rückfrage durch, weil „recursive delete“ in der `command_allowlist` von willie/batman steht. Gelöscht wurde nur das Scratch-Dummy (Fixture `04a_…`).
   - `default` läuft mit `approvals.mode: off` (yolo) und fragt nie nach.
5. **Interrupt**:
   - Aufruf: `session.interrupt {session_id}` → `{status:"interrupted"}`.
   - Darauf folgt `message.complete{status:"interrupted", text:<Teiltext>, persisted_turn.complete:false}`, ca. 70 ms nach dem Interrupt.
6. **Sessions**:
   - `session.list {profile}` liefert pro Zeile `{id,title,preview,started_at,message_count,source:"tui"}`.
   - `session.resume {session_id:<stored>, profile}` liefert `{session_id, messages, message_count, inflight, running, status, …}`.
   - `session.history {session_id:<runtime>}` liefert `{count,messages}`.
   - **`session.transcript` → -32601.**
   - REST `GET /api/sessions?profile=` → `{sessions,total,limit,offset,storage}`.
   - Die Sessions landen in der echten `state.db` des jeweiligen Profils (`source=tui`) und sind damit auch im Prod-Dashboard sichtbar.
7. **Anhänge**:
   - `image.attach_bytes {session_id, content_base64, filename}` → `{attached, path:~/.hermes/images/upload_*.png, width, height, token_estimate}`. Das Modell erkannte „rote Fläche“.
   - **`pdf.attach` → 5028 „pdftoppm not installed“** (poppler-utils fehlt).
   - `file.attach {path | data_url+name}` → `{attached, path:~/.hermes/attachments/…, ref_text:"@file:…"}`.
   - Achtung: In beiden Läufen sagte das Modell, es sehe kein PDF. `file.attach` legt die Datei nur ab, der Client muss `ref_text` selbst in den Prompt setzen (Schlussfolgerung, nicht nachgetestet).
   - `POST /api/files/upload {path, data_url, overwrite}` → `{ok, entry{…}, path}`.
8. **Dateien vom Agenten**:
   - `message.complete.text` enthält eine rohe Zeile `MEDIA:/pfad`. Es gibt kein strukturiertes Feld, der Client muss die Zeile parsen.
   - `GET /api/fs/download?path=` → 200 mit Rohinhalt.
   - `GET /api/media?path=` funktioniert nur für Bilder unter `~/.hermes/{images,screenshots,cache}` und liefert `{data_url}`; `.txt` → 415.
9. **Audio**:
   - `GET /api/audio/voice-config` → `{ok, stt:{mode:"relay",reason:"local provider",streaming:false}, tts:{mode:"relay",reason:"provider 'edge' has no client wire"}}`. Es werden keine Keys geliefert.
   - `WS /api/audio/speak-stream?token=`: Client sendet `{text}`…, dann `{done:true}`. Server antwortet mit `{type:"start",sample_rate:24000,channels:1}`, dann **ein binäres s16le-PCM-Frame pro Satz** (z. B. 198 KB), dann `{type:"end"}`.
   - Bis zum ersten PCM: **Kaltstart 25,3 s** (erster TTS-Aufruf im frischen Prozess), danach 1,1–1,6 s.
   - `{stop:true}`: Es kommen keine weiteren Sätze, der Server schließt mit 1000. Ein `end` kommt dabei nicht.
   - `POST /api/audio/speak {text}` → `{data_url:"data:audio/ogg;base64,…", mime_type, provider:"edge"}` in ca. 0,9 s.
   - `POST /api/audio/transcribe {data_url:wav16k}` für 6,3 s Sprache: kalt 13,0 s, warm 6,2 s. Ergebnis `{ok,transcript,provider:"local_command"}`, inhaltlich korrekt bis auf „Testesprachausgabe“.
   - **`WS /api/audio/transcribe-stream` → sofort `{type:"error",message:"no live STT for the configured provider"}`**, danach schließt der Server.
10. **Echtes Profil**: Ohne Werkzeuge antworteten alle drei Profile „Günther“, also aus Memory oder Nutzerprofil. Modell, Provider, cwd, Toolsets und Approval-Modus stimmen mit dem jeweiligen Profil überein (default: Claude, willie/batman: DeepSeek via Mistral).
11. **Reconnect**:
    - Socket zu, neuer Socket: Die alte Laufzeit-`session_id` funktioniert innerhalb der Grace-Zeit weiter.
    - `session.resume` liefert dieselbe ID, der Kontext bleibt erhalten („4711“).
    - Nach ca. **20 s ohne Socket wird die Laufzeit-Session geschlossen** (`session.reclaimed`, `end_reason: ws_orphan_reap`). Danach ist nur `session.resume` mit `stored_session_id` möglich. Den Reap habe ich bei default, willie und batman beobachtet; den Reconnect-Ablauf nur mit default getestet.
12. **Titel**: `title` beim Create gilt nur, wenn der Titel im Profil eindeutig ist. Sonst wird er stumm verworfen und ein LLM-Titel gesetzt. `session.title` mit einem Duplikat → 4022 „already in use“. Nur die erste Session pro Profil heißt deshalb „kiro-app spike“.

## Nicht verifiziert
- **Gated-Basic-Flow** (Login → Cookies → `ws-ticket` → Subprotokoll-Ticket): Variante B wurde übersprungen, weil `~/.hermes/.env` mit `override=True` lädt (Code `env_loader.load_hermes_dotenv`). Ein temporäres Test-Passwort aus der Prozess-Env wäre von den Prod-Credentials überschrieben worden.
  - Geprüft wurde nur unauthentifiziert gegen Prod: `/api/auth/providers` → `basic`; `/api/sessions`, `/api/auth/ws-ticket` und `voice-config` → 401; `/api/ws` ohne bzw. mit ungültigem Ticket → HTTP 403; `GET /` → 302 `/login`.
  - Laut Code nimmt der Gated-Modus auf WS auch `?token=<access_token>` an. Das ist noch zu prüfen.
- Live-Streaming-STT (Provider kann es nicht), Verhalten bei Disconnect während eines laufenden Turns, `session.steer` und `session.events.since`/Replay über `seq`.
- `tool.start` ist nicht garantiert: Im willie-Approval-Lauf kam nur `tool.complete`.

## Konsequenzen für die Android-App
- Gegen den **Legacy-Katalog** auf :9119 bauen, kein `client` beim Create mitschicken. Fixtures dienen als Contract-Tests; bei einem Hermes-Update den Spike erneut laufen lassen.
- Immer `stored_session_id` persistieren. Nach einem Reconnect `session.resume`, die Laufzeit-ID ist flüchtig (20 s).
- Server-Requests `approval`/`clarify` beantworten, für unbekannte Methoden mit -32601 antworten.
- Sprache: STT auf dem Gerät erledigen (der Server-Stream fehlt, REST braucht ca. 1× Echtzeit). TTS über speak-stream, 24 kHz mono PCM pro Satz; Barge-in mit `{stop}` plus `session.interrupt`.
- PDFs: poppler-utils installieren (Freigabe nötig) oder `file.attach` + `ref_text` im Prompt.

## Nebenwirkungen
- 15 echte Test-Sessions: 9 default, 4 willie, 2 batman.
- Test-Uploads in `~/.hermes/images` und `~/.hermes/attachments`, Scratch-Dateien in `$TMPDIR`.
- Die temporäre Instanz hat einmal „Installing Python dependencies“ (pm sync, Auslöser unklar) ins Log geschrieben.
