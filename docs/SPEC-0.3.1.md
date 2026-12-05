# Kiro App 0.3.1 — Befehle + Chatliste (verbindlich)

Stand 2026-12-05, Kiro. Basis: `main` nach v0.3.0 (86a7e24). Wunsch Günther: „/“-Befehle wie in Telegram und die letzten Chats sichtbar, antippen → dort weiterschreiben (Kontext behalten).

## A. Slash-Befehle

Server kann es schon (tui_gateway): `commands.catalog` (Liste inkl. Skills/Quick/Plugin-Befehle), `command.resolve`, `slash.exec` (Ausführung im Session-Worker, routet Skill-/Pending-Input-Befehle selbst an `command.dispatch` weiter bzw. antwortet 4018 → dann `command.dispatch` mit `{name, arg, session_id}`). Quelle: `~/.hermes/hermes-agent/tui_gateway/methods_tools.py` (`commands.catalog` ~Z.429, `command.resolve` ~463, `command.dispatch` ~989, `slash.exec` ~1035). Antwortformen vorher per Live-Probe (Mistral-Modell, eigene Probe-Session) erfassen und als Fixtures ablegen; nichts raten.

1. Eingabe beginnt mit `/` → Vorschlagsliste über dem Eingabefeld (Name + Kurzbeschreibung aus dem Katalog, gefiltert beim Tippen, Katalog pro Profil gecacht, Neu laden möglich). Antippen setzt `/<name> ` ins Feld.
2. Senden einer Zeile, die mit `/<bekannter Befehl>` beginnt → **nicht** `prompt.submit`, sondern `slash.exec` (bei 4018 → `command.dispatch`). Ausgabe als eigene, dezente System-Bubble im Chat (Markdown). Unbekannter Befehl → Hinweis „Unbekannter Befehl“, nichts senden. Text, der nur zufällig mit `/` beginnt (z. B. Pfad mit weiterem `/`), geht normal als Nachricht.
3. Befehle, die einen Turn starten (Skill-Befehle wie `/plan`, `/goal`, `/grill-me`, `/loop`), laufen danach als normaler Turn mit Streaming, Busy-Punkt, Unterbrechen und „fertig“-Push wie gewohnt.
4. `/new` bzw. `/reset` → in der App wie „Neues Gespräch“ (neue Session öffnen), nicht serverseitig die aktuelle löschen.
5. `/restart` (Gateway-Neustart): vorher Bestätigungsdialog „Server neu starten? Laufende Antworten brechen ab.“; danach erwarteter Verbindungsabbruch ohne Fehlerspam, Banner „Server startet neu …“, automatischer Reconnect + Session-Resume.
6. Gesprächsmodus (Sprache) bleibt ohne Befehle.

## B. Chatliste „Gespräche“

Heute existiert nur ⋮ → „Verlauf“ (Bottom-Sheet, `session.list`, 40 Einträge). Das reicht nicht, Günther hat es nicht gefunden.

1. **Sichtbar machen**: eigenes Symbol in der Kopfzeile (neben der Glocke) **und** Wischen vom linken Rand öffnet eine Liste „Gespräche“ des aktuellen Kontakts (Navigationsschublade oder Vollbild, sauber begründen). Oben „Neues Gespräch“.
2. Einträge: Titel, letzte Zeile, relative Zeit, Kennzeichen der Herkunft (App / Telegram), aktueller Chat hervorgehoben, Busy-Punkt bei laufendem Turn. Neueste oben, Nachladen beim Scrollen (Pagination, falls Server unterstützt; sonst Limit 100).
3. Antippen → `session.resume` + Transkript, Weiterschreiben im selben Kontext (gleiches Verhalten wie heute im Verlauf; prüfen, dass Modellwahl/Revision des Chats mitkommt).
4. **Cron-Läufe** (`source == "cron"`, z. B. Morgenbrief) standardmäßig ausblenden; Schalter „Automatische Läufe zeigen“. Kanban/Tool sind serverseitig schon ausgefiltert.
5. **Telegram-Chats**: erscheinen in der Liste (Quelle `telegram`). Per Live-Probe klären, ob `session.resume` eines Telegram-Chats aus der App sauber funktioniert (Handoff-Logik `request_handoff` in `methods_session.py` ~Z.1293–1315) und ob danach Telegram im selben Chat weiter funktioniert. Wenn sauber → normal weiterschreiben. Wenn riskant/kaputt → Telegram-Einträge nur lesend öffnen mit Knopf „Hier weitermachen“ = neuer App-Chat mit kurzem Bezug („Weiter von Telegram-Chat <Titel>“), und das im Handoff klar begründen. Die Probe darf Günthers echten Telegram-Chat **nicht** übernehmen/verändern: nur gegen eine eigene Test-Session oder rein lesend.
6. Umbenennen/Löschen: Löschen nur mit Bestätigung, Umbenennen falls Server es kann (`session.mutate`/title); sonst weglassen.
7. Letzter offener Chat pro Kontakt wird beim App-Start wieder geöffnet (falls heute nicht schon so).

## Regeln

- Nur lokal committen; keine Version/Tag/Push/Release (macht Kiro).
- Kein Netzwerk-I/O am Main-Thread; keine Exceptions aus Callbacks; `LoginFlowTest` grün; keine Inhalte in Logs.
- Live-Proben nur mit Mistral-Modellen (Claude-Kontingent schonen), Probe-Sessions danach löschen.
- Kein `config.set`, keine Server-Config/.env anfassen, kein echter `/restart` am Server während der Arbeit (Dialog + Reconnect mit Fake testen).
- Build: `export ANDROID_HOME=/home/gsus/android-sdk; ./gradlew --no-daemon -q :protocol:test :app:testDebugUnitTest :app:assembleDebug`.

## Fertig heißt

Tests: Befehlserkennung (bekannt/unbekannt/Pfad), Routing slash.exec → 4018 → command.dispatch, Ausgabe-Bubble, `/new` lokal, `/restart`-Bestätigung + Reconnect, Katalog-Filter; Chatliste (Sortierung, Cron-Filter, Herkunft, Antippen → resume, Telegram-Verhalten laut Probe). Fixtures aus echter Probe. Alle Gates grün, `git status` sauber, Handoff mit SHA, Testzahlen, Probe-Ergebnis Telegram-Resume und Liste „nur am Gerät prüfbar“.
