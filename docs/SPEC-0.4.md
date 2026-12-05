# Kiro App 0.4.0 — Handy-Aktionen (verbindlich)

Stand 2026-12-05, Kiro. Wunsch Günther: Kiro soll am Handy Dinge tun können — einfache zuerst. Keine Accessibility-/Bildschirmsteuerung (Shell-Rechte am Server + Kinder im Haushalt).

## Transport (Server fertig, live geprüft)

- ntfy-Topic **`kiro-act`** am gleichen Server (`http://100.89.227.22:2586`). Nur Server-User `hermes` darf schreiben (anonym → 403, geprüft), App liest anonym — wie `kiro`.
- Server-Seite: `~/.hermes/scripts/kiro-phone.py` (validiert, publiziert) + Skill `kiro-phone-actions`. Kiro löst Aktionen aus Telegram, App-Chat und Gesprächsmodus aus.
- App abonniert zusätzlich `kiro-act` im bestehenden Push-Dienst (ntfy erlaubt `/kiro,kiro-act/json` in einem Stream; Reconnect/`since` wie bisher, getrennt nach Topic auswerten).
- Nachricht: ntfy-`message` ist ein JSON-String:
  ```json
  {"v":1,"id":"<uuid>","type":"timer","created":1796481346,"expires":1796481946,"params":{"seconds":600,"label":"Nudeln"}}
  ```
  Live-Beispiel (echte Probe): `{"id":"1rj5adXUWbqK","time":1796481346,"event":"message","topic":"kiro-act","title":"Kiro-Aktion","message":"{\"v\": 1, \"id\": \"39e1…\", \"type\": \"media\", \"created\": 1796481346, \"expires\": 1796481946, \"params\": {\"cmd\": \"pause\"}}","tags":["kiro-act"]}`

## Typen und Parameter (Quelle der Wahrheit: `kiro-phone.py`)

| type | params | Stufe |
|---|---|---|
| timer | seconds (1..86400), label | direkt |
| alarm | hour, minute, days ["mo".."so"], label | direkt |
| navigate | to (≤300), mode drive/walk/transit/bike | direkt |
| open_app | app (Name; Paket nur, wenn installierte Launcher-App) | direkt |
| torch | on (bool) | direkt |
| media | cmd play/pause/next/prev | direkt |
| open_url | url (nur http/https) | Bestätigung |
| dial | number → `ACTION_DIAL` (nie `ACTION_CALL`, keine CALL_PHONE-Permission) | Bestätigung |
| sms_draft | to, text → `ACTION_SENDTO smsto:` (Entwurf, nie selbst senden, keine SEND_SMS-Permission) | Bestätigung |
| dnd | on, minutes? (braucht Notification-Policy-Zugriff; fehlt er → Hinweis mit Knopf zu den Einstellungen) | Bestätigung |

## Ausführung

1. **Prüfen**: `v==1`, bekannter Typ, Parameter streng validieren (gleiche Grenzen wie das Skript), `expires` > jetzt (Gerätezeit; 2 min Toleranz), `id` noch nicht gesehen (persistente Dedupe-Liste, z. B. letzte 200). Sonst verwerfen und im Posteingang als „abgelaufen/ungültig“ vermerken — nie ausführen. Kaputtes JSON darf nie abstürzen.
2. **„direkt“ + App sichtbar** → sofort ausführen, kleine Karte/Snackbar „⏱ Timer 10 min gestellt“.
3. **„direkt“ + App im Hintergrund/gesperrt** → torch/media direkt im Dienst ausführen (keine Activity nötig); Typen, die eine Activity brauchen (timer/alarm über System-Uhr `AlarmClock.ACTION_SET_TIMER/SET_ALARM` mit `EXTRA_SKIP_UI`, navigate, open_app), als Mitteilung mit Knopf „Ausführen“ (Android blockiert Hintergrund-Starts). Antippen am Sperrbildschirm → Entsperren nötig (Fingerabdruck), dann ausführen.
4. **„Bestätigung“** → immer Dialog/Mitteilung mit „Ausführen“ / „Ablehnen“ und klarem Text was passiert (z. B. „SMS-Entwurf an +43… öffnen“). Auch bei offener App.
5. Sperrbildschirm privat: publicVersion „Kiro hat eine Aktion“, keine Nummern/Texte/Ziele sichtbar.
6. Posteingang „Mitteilungen“: Eintrag je Aktion mit Status ausgeführt/abgelehnt/abgelaufen/fehlgeschlagen.
7. Navigation: `google.navigation:q=…&mode=d|w|b` bzw. Transit → `geo:0,0?q=` / Maps-Directions-URL; Fallback, wenn keine Maps-App da.
8. open_app: Name gegen installierte Launcher-Apps auflösen (Label, Groß/Klein egal, eindeutig); mehrdeutig/nicht gefunden → Mitteilung „App ‚X‘ nicht gefunden“. Nie beliebige Activities/Intents/Pakete aus der Nachricht starten.
9. Benachrichtigungskanal eigener Kanal „Aktionen“ (hohe Wichtigkeit), getrennt von Nachrichten.

## Einstellungen

- Schalter „Handy-Aktionen erlauben“ (Standard an). Aus → Aktionen nur im Posteingang als „ignoriert“.
- Schalter „Harmlose Aktionen direkt ausführen“ (Standard an). Aus → alles mit Bestätigung.
- Hinweiszeile, falls „Nicht stören“-Zugriff fehlt, mit Knopf.

## Regeln

- Nur lokal committen, keine Version/Tag/Push/Release (macht Kiro).
- Kein Netzwerk-I/O am Main-Thread, keine Exceptions aus Callbacks, `LoginFlowTest` grün, keine Aktionsinhalte in Logs.
- Neue Permissions nur, wenn nötig (`SET_ALARM` normal; Taschenlampe ohne CAMERA via `CameraManager.setTorchMode`; `ACCESS_NOTIFICATION_POLICY`). **Kein** CALL_PHONE, SEND_SMS, READ_CONTACTS, Standort, Accessibility, SYSTEM_ALERT_WINDOW.
- Server-Proben nur mit `kiro-phone.py … --dry-run` oder eigenen Testnachrichten; nichts am Server-Setup ändern.
- Build: `export ANDROID_HOME=/home/gsus/android-sdk; ./gradlew --no-daemon -q :protocol:test :app:testDebugUnitTest :app:assembleDebug`.

## Fertig heißt

Tests: Parser (gültig/kaputt/unbekannt/v≠1), Validierung je Typ inkl. Grenzen, Ablauf + Dedupe (auch nach Neustart), Stufenlogik (direkt vs. Bestätigung, Schalter), Intent-Bau je Typ (richtige Action/Extras, nie ACTION_CALL), open_app-Auflösung, Posteingang-Status, Multi-Topic-Stream trennt `kiro`/`kiro-act`. Fixtures aus der echten Probe oben. Gates grün, `git status` sauber, Handoff mit SHA, Testzahlen und ehrlicher Liste „nur am Gerät prüfbar“ (Samsung-Uhr-Intents, Hintergrundstart, Taschenlampe gesperrt, DND-Zugriff).
