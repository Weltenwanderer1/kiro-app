# Nachricht planen (0.9.4)

Senden-Knopf gedrückt halten → Uhrzeit wählen → die Nachricht geht zu diesem Zeitpunkt an Kiro, in das Gespräch, in dem du sie
geschrieben hast. Auch bei geschlossener App, im Doze und nach Neustart des Handys. Server und Hermes bleiben unverändert.

## Bedienung

- **Kurzer Tipp** auf Senden: wie bisher. **Gedrückt halten** (mit kurzem Vibrieren): Sheet „Senden planen an <Agent>“ mit der
  Vorschau des Textes.
- **Schnellwahl** (nur, was noch in der Zukunft liegt): *In 1 Stunde* (volle Minute), *Heute früh* (8:00), *Heute Abend* (20:00),
  *Morgen früh* (8:00). Darunter **Datum und Uhrzeit wählen …** (Datumsauswahl ab heute, dann Uhrzeit, 24 h).
- Eine Zeit in der Vergangenheit (auch „genau jetzt“) wird mit „Dieser Zeitpunkt liegt in der Vergangenheit. Wähle einen späteren.“
  abgelehnt. Das gilt auch, wenn das Sheet lange offen war und eine Schnellwahl inzwischen vorbei ist.
- Befehle mit „/“ lassen sich nicht planen (sie wirken sofort; wie in der Offline-Warteschlange). Der Text bleibt im Eingabefeld.
- Der Eingabetext wird erst geleert, wenn die Nachricht sicher auf der Liste steht. Anhänge werden dabei verschlüsselt gesichert.
- Der Knopf ist nur sichtbar, wenn etwas zu senden da ist (sonst steht dort wie bisher das Mikrofon). TalkBack bekommt die Aktion
  „Senden planen“ als Langdruck-Beschriftung.

## Anzeige

- Im Chat unter den wartenden Nachrichten: abgedunkelte Blase mit Uhr-Symbol und „geplant für heute 20:00 / morgen 08:00 /
  Do, 24.12. 18:30“. Antippen oder Halten: **Zeit ändern · Jetzt senden · Bearbeiten · Löschen**.
- **Bearbeiten** nimmt die Nachricht von der Liste zurück ins Eingabefeld (mit Anhängen; was nicht mehr lesbar ist, fällt weg, der Text bleibt).
- **Übersicht „Geplante Nachrichten“**: Menü oben (mit Anzahl) und Einstellungen → „Öffnen“. Alle Agenten, früheste zuerst, dieselben vier
  Aktionen, Antippen springt ins Gespräch. Darunter „Zuletzt gesendet“ (die letzten 20, mit „verspätet“, wo es so war).
- Ist eine geplante Nachricht ausgegangen: Zeile unter der Blase („Geplante Nachricht gesendet (heute 20:00)“ bzw. „… verspätet gesendet
  (geplant …, gesendet …)“). „Verspätet“ heißt: mehr als 5 Minuten nach der Zeit (ein ungenauer Alarm im Doze ist keine Verspätung).
- Ausgang bei geschlossener App: Benachrichtigung „Geplante Nachricht an <Agent> (verspätet) gesendet“, **nie mit dem Text** (auch nicht
  auf dem Sperrbildschirm). Bei offener App eine Snackbar-Zeile.
- Kann eine fällige Nachricht gar nicht raus (nicht angemeldet, vom Server abgelehnt), sagt das eine Benachrichtigung. Die Nachricht
  bleibt dann in der App, nichts geht still verloren.

## Ablauf und Speicherung

1. **Planen**: Die Nachricht steht in einer eigenen Liste (`files/scheduled.bin`, verschlüsselt mit demselben Keystore-Schlüssel wie die
   Offline-Warteschlange, atomar ersetzt, bleibt bei App-Updates). Ein neuer, noch nicht angelegter Chat bekommt sofort eine Sitzung
   (`scheduleTarget`), damit „in diesem Gespräch“ stimmt; ohne Verbindung geht die Nachricht später in einen neuen Chat.
2. **Alarm**: ein Alarm für die früheste Nachricht. `setExactAndAllowWhileIdle`, wenn Android es erlaubt, sonst `setAndAllowWhileIdle`
   (Android darf um einige Minuten verschieben, läuft aber auch im Doze). Dazu ein WorkManager-Auftrag 20 s später als Sicherheitsnetz.
3. **Fällig**: Die Nachricht wandert in die **bestehende Offline-Warteschlange** (Status FORCED, Feld `scheduledForMs`). Erst wenn die
   Warteschlange auf der Platte steht, verlässt sie die Planliste. Stürzt der Prozess dazwischen ab, steht sie in beiden, und die
   Submission-ID (= Nachrichten-ID) sorgt dafür, dass der Gateway sie nicht zweimal ausführt. Ab da gelten Reihenfolge, Wiederholung und
   „Verbindung weg“ der Warteschlange: **offline zur Zeit → geht raus, sobald die Verbindung da ist, markiert als verspätet**. Eine geplante
   Nachricht wird nie wegen ihres Alters (12 h) zurückgehalten.
4. **Zustellen bei geschlossener App**: Der Alarm-Receiver weckt die App, bewegt, was fällig ist, hält die Verbindung (bis ~6 s) und übergibt
   sonst an einen WorkManager-Auftrag (wartet auf Netz, wiederholt). Beim App-Start und beim Vordergrund wird ebenfalls nachgesehen.
5. **Neustart / Update / Zeit- oder Zeitzonenänderung / geänderte Alarm-Erlaubnis**: derselbe Receiver setzt den Alarm neu und holt
   Überfälliges nach.
6. **Abmelden**: Liste, Anhänge und Alarm werden mit der Warteschlange gelöscht.

## Alarm-Erlaubnis (Android 12+)

`SCHEDULE_EXACT_ALARM` („Wecker & Erinnerungen“) ist in der Manifest-Liste, `USE_EXACT_ALARM` bewusst nicht (das ist für Wecker-/Kalender-Apps).
Die Frage kommt **einmal**, direkt nach der ersten geplanten Nachricht, wenn die Erlaubnis fehlt („Auf die Minute genau senden?“ –
Erlauben / Ohne Erlaubnis, mit dem Hinweis auf die Folge: bis ~10 Minuten später bei ruhendem Handy). Danach nie wieder von selbst; die Übersicht
zeigt den Zustand und hat „Erlauben / Ändern“ als Weg zurück. Ohne Erlaubnis wird trotzdem geplant (ungenauer Alarm).

## Zeitregeln

- Alle Zeiten sind Uhrzeiten der Handy-Zeitzone. „Morgen früh“ bleibt 8:00 auch über die Sommerzeit-Umstellung (an dem Tag 10 bzw. 12 echte Stunden).
- Eine Uhrzeit, die es wegen der Umstellung nicht gibt (z. B. 02:30 am Umstellungstag), rückt vor (03:30), nicht zurück.
- Fällig heißt: Zeit ≤ jetzt. Eine überfällige Nachricht, die nicht bewegt werden konnte, wird nach 30 s erneut versucht, nicht in einer Schleife.

## Was nicht geprüft ist

Die Tests (JVM, Robolectric) belegen Logik, Speicherung, UI und dass der richtige Alarm-Aufruf gemacht wird. Doze, echtes Aufwecken,
Boot-Receiver und WorkManager auf einem Gerät sind **nicht** geprüft (kein Emulator auf dem VPS).

## Mögliche Server-Lösung (nicht gebaut)

Ein serverseitiger Zeitplan (Hermes-Cron oder Gateway-Endpunkt) wäre robuster gegen Akku-Sparmodi und ein ausgeschaltetes Handy: die
Nachricht ginge auch dann zur Zeit raus. Dafür bräuchte es eine Server-Änderung (Endpunkt, Speicher, Authentifizierung) und eine Entscheidung,
wo der Text liegt (er läge unverschlüsselt auf dem Server). Entscheidung bei Günther/Kiro.
