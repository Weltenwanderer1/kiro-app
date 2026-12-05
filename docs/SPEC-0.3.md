# Kiro App 0.3.0 — Push (verbindlich)

Stand 2026-12-05, Kiro. Basis: `main` nach v0.2.1. Gerät: Galaxy S25 Ultra, Android 17, nur Sideload, kein Google/FCM.

## Server (steht bereits, live geprüft von Kiro)

- ntfy 2.38.3 als User-Dienst `kiro-ntfy.service`, lauscht **nur** auf `100.89.227.22:2586` (Tailscale), kein Web-UI, keine Anmeldung/Registrierung.
- Topic **`kiro`**: anonym **nur lesen** (Tailscale ist die Grenze), schreiben nur der Server-Benutzer `hermes` per Token. Alle anderen Topics: 403. Cache 48 h.
- Die App braucht **kein Token und kein Geheimnis**. Host = derselbe Host wie das Gateway (aus den bestehenden Einstellungen), Port 2586 (einstellbar).
- Live-Format (geprüft): `GET http://100.89.227.22:2586/kiro/json?poll=1` →
  `{"id":"wZgH7geLabFq","time":1796454285,"expires":…,"event":"message","topic":"kiro","title":"Kiro-Push Test","message":"Testnachricht vom Server"}`
  Stream ohne `poll`: zusätzlich `event` = `open` / `keepalive` (alle 45 s). Optionale Felder: `title`, `priority` (1–5), `tags`, `click`.
- Hermes schickt später Cron-Berichte (Morgenbrief usw.) dorthin; das richtet Kiro serverseitig ein, nicht Teil dieser Karte.

## App — Umfang

1. **Push-Dienst**: Foreground-Service, der `GET /kiro/json?since=<letzte id>` streamt (OkHttp, readTimeout ≥ 90 s, eigener Thread/Coroutine, nie Main). Reconnect mit Backoff 2→5→10→30→60 s, Reset nach stabiler Verbindung; `ConnectivityManager.NetworkCallback` triggert sofortigen Reconnect. Nach Neustart/Verbindungsverlust lückenlos über `since=<id>` (ID persistent speichern); Erstverbindung `since=` = jetzt (keine alten Nachrichten als neu melden). Duplikate per ID verwerfen.
   - FGS-Typ sauber wählen und begründen: **nicht `dataSync`** (Android 15+ Tageslimit 6 h). Kandidaten `remoteMessaging` oder `specialUse` (mit Property). Start beim App-Start und nach `BOOT_COMPLETED`/`MY_PACKAGE_REPLACED`, soweit Android 17 das für den gewählten Typ erlaubt; sonst beim nächsten App-Start, ohne Absturz.
   - Dauer-Benachrichtigung „Kiro verbunden“ in eigenem Kanal mit minimaler Wichtigkeit (Günther kann den Kanal ausblenden).
   - Keine Exceptions aus Callbacks/Threads; fehlendes Tailscale/Netz = stilles Warten, kein Fehlerspam.
2. **Benachrichtigungen**: Kanal „Berichte“ (Standard-Wichtigkeit). Titel = `title` oder „Kiro“, Text = `message` (BigText). **Sperrbildschirm ohne Inhalt**: `VISIBILITY_PRIVATE` + `publicVersion` „Neue Nachricht von Kiro“ (Kinder im Haushalt). `priority` ≥ 4 → Kanal „Wichtig“ (hohe Wichtigkeit). Tippen öffnet die App (Fingerabdrucksperre gilt) direkt auf der Nachricht im Posteingang.
3. **Posteingang „Mitteilungen“**: lokal in app-privatem Speicher, letzte 100 / 14 Tage, neueste oben, Markdown wie im Chat rendern, Ungelesen-Zähler. Erreichbar aus der Kontaktliste. Einzelne löschen / alle gelesen.
4. **„Kiro ist fertig“**: Läuft gerade ein Turn (in irgendeinem Chat) und die App geht in den Hintergrund, hält derselbe Dienst die Gateway-Verbindung bis zum Ende des Turns (max. 30 min), dann lokale Benachrichtigung „<Kontakt> ist fertig“ + erste Zeile der Antwort (gleiche Sperrbildschirm-Regel); Tippen öffnet genau diesen Chat. Freigabe-/Rückfrage-Ereignisse während des Hintergrunds → Benachrichtigung „<Kontakt> braucht dich“. Kein Mikro im Hintergrund (Gesprächsmodus endet weiterhin bei ON_STOP).
5. **Einstellungen**: Schalter „Push-Nachrichten“ (Standard an), Port, Statuszeile (verbunden / wartet auf Netz / Fehler + Zeit der letzten Nachricht), Hinweis + Knopf zu Akku „Nicht eingeschränkt“. `POST_NOTIFICATIONS` sauber anfragen (Ablehnung = Hinweis, kein Absturz).

## Nicht in 0.3

Antworten/Schreiben über ntfy (Topic ist für die App read-only), Anhänge, UnifiedPush/FCM, Telefon-Steuerung, Smart Home.

## Regeln

- Nur lokal committen; keine Version/Tag/Push/Release (macht Kiro).
- Kein Netzwerk-I/O am Main-Thread; keine Exceptions aus OkHttp-/Service-Callbacks; `LoginFlowTest` bleibt grün.
- Keine Inhalte in Logs/CrashLog außer IDs.
- Android-Fallen: `~/.hermes/skills/software-development/development-workflow/references/android-kotlin-apps.md`.
- Build: `export ANDROID_HOME=/home/gsus/android-sdk; ./gradlew --no-daemon -q :protocol:test :app:testDebugUnitTest :app:assembleDebug` (Exitcode + Testzahlen aus den XML-Reports).

## Fertig heißt

Tests für: Stream-Parser (message/open/keepalive/kaputte Zeile), `since`-Persistenz + Duplikate, Backoff-Folge, Notification-Builder (Sichtbarkeit privat + publicVersion, Wichtig-Kanal), Posteingang (Limit/Alter/gelesen), Fertig-Logik (Hintergrund + Turn-Ende → genau eine Benachrichtigung; Vordergrund → keine). Live-Probe hinter `KIRO_LIVE_PROBE` gegen den echten Server (Poll auf `kiro`, Publish geht dort nur mit Server-Token → Probe nur lesend). Alle Gates grün, `git status` sauber, Handoff mit SHA, Testzahlen und Liste „nur am Gerät prüfbar“.
