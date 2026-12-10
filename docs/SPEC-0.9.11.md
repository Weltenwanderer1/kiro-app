# SPEC 0.9.11 – `/update`: Hermes aus der App aktualisieren

Wunsch Günther (10.12.): `/update` soll in der App gehen wie in Telegram.

## Warum nicht der Hermes-Slashbefehl
`/update` aus `hermes_cli/commands.py` hat `desktop="terminal"`, deshalb blendet ihn die App aus. Der Gateway-Handler (`gateway/slash_commands.py` `_handle_update_command`) lässt ihn außerdem nur auf Messaging-Plattformen zu. Hermes bleibt unverändert. Stattdessen nutzt die App die offiziellen Dashboard-Routen, die der Listener :9120 hinter derselben Anmeldung ausliefert (`hermes_cli/web_routers/actions.py`).

## Server-Routen (am 10.12. per Live-Probe geprüft, nur GET)
- `GET /api/hermes/update/check` liefert `{install_method, current_version, behind, update_available, can_apply, update_command, message, branch, commits[]}`. Bedeutung von `behind`: `0` = aktuell, `-1` = Anzahl unbekannt, `null` = Prüfung lief nicht. Beispiel: `{"install_method":"git","current_version":"1.0.0+394.gde69cdd.dirty","behind":-1,"update_available":true,"can_apply":true,"update_command":"hermes update","message":null,"commits":[]}`
- `GET /api/hermes/update/active-work` liefert `{active_work:[{kind, title, profile, current_tool, elapsed_s, waiting_for_user, …}], count}`.
- `POST /api/hermes/update` mit dem Body `{}` liefert bei Erfolg `{ok:true, pid, name:"hermes-update", action_id}`. Bei einer Ablehnung kommt ein anderes Format. Die Form von `_update_refused` und die Fälle „läuft schon“ bzw. „Gate wartet“ im Quellcode nachlesen und als Fixture übernehmen.
- `GET /api/actions/hermes-update/status` liefert `{name, running, exit_code, pid, lines[]}`.
- `GET /api/hermes/update/receipt` liefert `{receipt:{outcome, started_at, finished_at, pre_update:{version, short_sha}, post_update:{version, short_sha}, steps, skips}}`. `outcome` ist beim letzten echten Lauf `"success"`.

**Achtung:** Die Probe lief mit dem Header `X-Hermes-Session-Token`, die App nutzt aber den Cookie-Login. Forge prüft per Live-Probe mit Cookie-Login, dass die GET-Routen damit 200 liefern. **Bei Proben nie `POST /api/hermes/update` aufrufen**, denn das startet ein echtes Update samt Gateway-Neustart.

## Ablauf in der App
1. `/update` wird ein LOCAL-Befehl in `protocol/.../Slash.kt` mit der Beschreibung „Hermes auf dem Server aktualisieren“ und taucht in den Vorschlägen auf. Er geht nicht ans Modell und erzeugt keine Nachricht in der Session.
2. Die App ruft `check` auf und zeigt das Ergebnis als lokale Systemzeile im Chat:
   - Kein Update verfügbar: „Hermes ist aktuell (Version X).“ X ist `current_version` ohne `+…`-Anhang.
   - `can_apply` ist false: „Update über die App nicht möglich.“, dahinter `message`, falls vorhanden.
   - `behind` ist null oder es kommt ein Netz-/HTTP-Fehler: „Update-Prüfung fehlgeschlagen.“
   - 401, 403 oder 404: „Dieser Server bietet kein Update über die App an.“
3. Ist ein Update verfügbar und `can_apply` true, folgt `active-work`, danach ein Bestätigungsdialog im Stil von `ui/Theme.kt`:
   - Titel: „Hermes aktualisieren?“
   - Text: „Aktuell Version X. Hermes startet dabei neu, laufende Antworten und Agenten-Arbeit brechen ab.“
   - Bei `count > 0` zusätzlich: „Gerade aktiv: n“ mit bis zu 3 Titeln. Das eigene Gespräch nicht mitzählen, wenn es gerade nicht läuft.
   - Knöpfe: „Aktualisieren“ (`PrimaryButton`) und „Abbrechen“.
4. Nach „Aktualisieren“ folgt `POST /api/hermes/update`, die App merkt sich die Startzeit.
   - `ok`: Systemzeile „Update läuft … Hermes startet am Ende neu.“
   - Ablehnung: den Grund knapp als Systemzeile zeigen, z. B. „Es läuft schon ein Update.“ Das ist der Fall, wenn der Cronjob „System-Updates“ gerade läuft.
5. Danach fragt die App alle 3 s `status` ab, höchstens 30 min lang, im Hintergrund-Scope und nicht am Main-Thread.
   - Bricht die Verbindung ab (Gateway-Neustart), ist das normal: keine Fehlermeldung, der bestehende Reconnect übernimmt.
   - Sobald wieder verbunden oder `running == false`: `receipt` holen. Ist `receipt.started_at` mindestens so neu wie die Startzeit, zeigt die App bei `outcome == "success"` „Hermes aktualisiert: v<pre> → v<post>.“ und sonst „Update fehlgeschlagen (<outcome>).“
   - Nach 30 min ohne Ergebnis: „Update-Status unbekannt – später mit /update prüfen.“
6. Läuft das Update schon, wenn `/update` aufgerufen wird (`status.running`): kein Dialog, sondern „Es läuft gerade ein Update.“ und dann weiter wie in Schritt 5.

## Grenzen
- Nichts davon kommt in die Glocke, in den Badge oder in Benachrichtigungen. Auf dem Sperrbildschirm erscheint nichts.
- Keine neuen Rechte, keine Änderungen an Hermes, kein `config.set`.
- Die Systemzeilen sind rein lokal und müssen einen App-Neustart nicht überleben.
- Ist die App während des Updates geschlossen, braucht es nichts weiter. Ein späteres `/update` zeigt dann „aktuell“.

## Tests
- protocol: Parser für `check`, `active-work`, `status`, `receipt` und die Ablehnung. Fixtures aus der Probe oben bzw. aus dem Quellcode.
- Ablauf mit MockWebServer:
  - Hauptablauf: check (verfügbar) → Bestätigung → POST → status running → Verbindung bricht ab → receipt success → Zeile „aktualisiert“.
  - Abbrechen im Dialog: kein POST.
  - „aktuell“: kein Dialog.
  - 404: Zeile „kein Update über die App“.
  - Ablehnung „läuft schon“.
- `SlashCatalog` enthält `/update` als LOCAL-Befehl. `LoginFlowTest` bleibt grün.

Version 0.9.11/911.

## Umsetzung (Forge, 10.12.) – was die Quelle/Probe ergeben hat
- **Ablehnungsformat** (`actions.py` `_update_refused`): HTTP **200** mit `{ok:false, pid:null, name:"hermes-update", error, message, update_command}`. `error` ist `commit-build`, `dashboard_update_managed_externally`, `docker_update_unsupported`, `apt_update_required`, `nix_update_unsupported` oder `update_not_in_place`; `message` ist englischer Servertext (mehrzeilig möglich), `update_command` kann leer sein. Die App zeigt einen kurzen deutschen Grund je Code plus `update_command`, nie den englischen Text.
- **„Läuft schon“** kommt nicht als Ablehnung. Zwei Fälle: (1) Prozess der Dashboard-Aktion lebt noch → `{ok:true, …, already_running:true, action_id?}`; die App zeigt „Es läuft gerade ein Update.“ und folgt ihm. (2) Anderer Updater (Cronjob „System-Updates“) hält das Update-Lock → POST ist `ok:true`, aber `hermes update` beendet sich sofort mit Exit **2** (`UPDATE_EXIT_CONCURRENT`, „Another Hermes update is already running“) und schreibt **keinen** Receipt; `status` zeigt `running:false, exit_code:2`. Die App meldet dann nach zwei Abfragen „Es läuft schon ein Update.“ (jeder andere Exit-Code ohne Receipt: „Update fehlgeschlagen (Exit n).“).
- „Gate wartet“ (`waiting_for_idle`): Der Update wartet bis ~30 min auf laufende Arbeit; die App fragt deshalb bis zu 30 min ab und zeigt dabei nichts.
- Receipt: Zeiten sind ISO-8601 mit Offset (`2026-12-09T02:05:25.604861+00:00`), Versionen stehen in `pre_update.version`/`post_update.version`. `outcome` kann auch `running` sein (Lauf noch offen): wird abgewartet, nicht als Fehlschlag gemeldet. „Frisch“ heißt: gleiche `action_id` wie die POST-Antwort **oder** `started_at`/`finished_at` ≥ Startzeit minus 60 s (Uhrenabweichung Handy/Server).
- `/update` fragt zuerst `status` (läuft schon einer: kein Dialog), dann `check`. 401/403/404 auf `check` = „Dieser Server bietet kein Update über die App an.“
- Proben: `spike/probe_update.py` (GET-only, Token oder `--auth cookie` mit `KIRO_PROBE_USER`/`KIRO_PROBE_PASSWORD`), `spike/probe_update_cookie_inprocess.py` (Cookie-Sitzung gegen die echte `web_server.app` im Prozess). Fixtures: `spike/fixtures/rest/`.
