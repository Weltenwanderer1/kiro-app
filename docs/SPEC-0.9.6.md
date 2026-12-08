# Kiro App 0.9.6 — Glocke = „Heute erledigt“

Stand: 2026-12-08. Wunsch von Günther (Kiro-App-Chat): In der Glocke nur sehen, was **fertig** ist (Auftrag erledigt, Frage beantwortet), keine Cron-/Testberichte; gut erkennbar; nur für den aktuellen Tag.

## Ist-Zustand
- Die Glocke (`HomeScreen` → `InboxScreen`, Badge = ungelesen) zeigt den ntfy-Topic `kiro`. Am 06.–08.12. waren das 15 Nachrichten, **alle** Cron-Berichte (Tag `bericht`: Wissen-Abgleich, Usage Watchdog, Morgenbrief, Tests …).
- „Kiro ist fertig“ gibt es nur als Android-Benachrichtigung über `TurnTracker`, und nur solange die App die Verbindung hält (max. 30 min). In der Glocke landet es nicht.

## Neu: Glocke zeigt „Heute erledigt“
**Eintrag** = ein eigenes Gespräch (`source` local/gui, aller angemeldeten Agenten/Profile), in dem Kiro seit Günthers letztem Blick geantwortet hat und das gerade nicht läuft.
- Quelle ist ohne Server-Änderung die Picker-Zeile von `session.list` (live + stored, live geprüft 08.12.): `running`, `last_active_at`, `last_reply`, `title`. Bedingung: `running == false`, `last_reply` vorhanden, `last_active_at` > „zuletzt angesehen“ dieses Gesprächs, `last_active_at` liegt heute (lokale Zeit).
- „Zuletzt angesehen“ pro Gespräch speichert die App (passt zum Zeilen-Speicher aus 0.9.5, nur Zeitstempel). Gesetzt wird es, wenn das Gespräch sichtbar offen ist, auch wenn eine Antwort fertig wird, während Günther zuschaut. Was er live gesehen hat, erscheint also nie.
- Zusätzlich: Endet ein Turn, während die App läuft, aber ein anderes Gespräch offen ist oder die App im Hintergrund liegt (`TurnTracker.onDone`), entsteht der Eintrag sofort, ohne auf das nächste Listen-Laden zu warten.
- Aktualisieren beim Öffnen der App, beim Zurückkommen in den Vordergrund, beim Öffnen der Glocke und auf `sessions.changed`. Kein Polling im Hintergrund.
- Telegram und Cron zählen **nicht** (Telegram sieht Günther dort, Cron sind Berichte).

**Darstellung** (Tokens aus `ui/Theme.kt`):
- Karte je Gespräch: Häkchen-Symbol, Titel, erste Zeile von `last_reply` (1–2 Zeilen), Uhrzeit, Agent-Name, falls nicht Kiro. Tippen öffnet das Gespräch und hakt den Eintrag ab.
- Neue Einträge oben und klar hervorgehoben (Akzentrand/Punkt); abgehakte bleiben bis Mitternacht gedimmt sichtbar.
- Badge an der Glocke = Anzahl nicht angesehener Erledigt-Einträge. Berichte zählen nicht mehr mit.
- **Um Mitternacht (lokal) ist die Liste leer.** Nichts davon braucht eine Datei außer den Zeitstempeln.
- Leerer Zustand: „Heute ist noch nichts fertig geworden.“
- Kurz-Hinweis beim Fertigwerden, wenn die App offen ist, Günther aber in einem anderen Gespräch steht: kleiner Hinweis oben („Fertig: <Titel>“, ~4 s, antippbar). Keine neue Android-Benachrichtigung, die bestehenden bleiben, wie sie sind.

## Berichte
- Kommen weiter per ntfy, landen aber **nicht** mehr in der Glocke und nicht im Badge.
- Erreichbar über eine unauffällige Zeile ganz unten im Glocken-Bildschirm: „Berichte (n)“ → die bisherige Liste (bestehender `InboxScreen` mit Berichte-Filter, Lesen/Löschen unverändert).
- Die Android-Benachrichtigungen für Berichte bleiben unverändert (Kanal „Berichte“, in Android abschaltbar).

## Nicht in 0.9.6
- Keine Server-Änderung, kein neuer ntfy-Typ.
- „Kiro braucht dich“ (Rückfrage/Freigabe) bleibt Android-Benachrichtigung und kommt nicht in die Glocke.

## Tests (schlank)
Reine Logik ohne Android: Eintrag ja/nein (running, kein last_reply, vor Mitternacht/gestern, schon angesehen, Telegram/Cron), Mitternachtsgrenze mit fester Uhr und Zeitzone Europe/Vienna, Badge zählt nur nicht angesehene Erledigt-Einträge, Berichte zählen nicht mehr. Dazu ein Compose-Test: Glocke zeigt Erledigt-Karte und die Zeile „Berichte (n)“.
