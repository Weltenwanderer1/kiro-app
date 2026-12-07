# Android Auto (0.9.3)

Kiros Antworten erscheinen im Auto, werden vorgelesen, und du antwortest per Sprache. Umgesetzt nach Googles Vorgabe
„Extend messaging notifications to Android Auto“ (developer.android.com/training/cars/communication/notification-messaging):
Kiro ist dort eine ganz normale Nachrichten-App, keine Auto-App. Es gibt keinen eigenen Auto-Bildschirm und kein neues Recht.

## Einrichtung (einmalig, am Handy)

Die App kommt nicht aus dem Play Store. Android Auto zeigt Benachrichtigungen solcher Apps nur, wenn „Unbekannte Quellen“ an ist.

1. Handy: **Einstellungen → Verbundene Geräte → Verbindungseinstellungen → Android Auto** (der Eintrag kann je nach Version
   etwas anders heißen; er steht auch in der Android-Auto-App).
2. Ganz nach unten zu **Version**. **10-mal darauf tippen**, die Frage „Entwicklermodus aktivieren?“ mit **OK** bestätigen.
3. Oben rechts **⋮ → Entwickleroptionen**.
4. **Unbekannte Quellen** einschalten (in manchen Versionen auch „Apps aus unbekannten Quellen“).
5. Handy mit dem Auto verbinden (Kabel oder kabellos) und die Kiro-App einmal geöffnet haben, damit sie läuft.

In der Kiro-App muss **Push-Nachrichten** an sein (Standard: an). Der Push-Dienst hält die App im Hintergrund am Leben, bis
Kiros Antwort da ist.

## Wie es im Auto läuft

- Kiro hat im Hintergrund etwas fertig (ein Turn, der lief, als du die App verlassen hast) oder du hast gerade per Sprache
  geantwortet: Im Auto erscheint eine Nachricht **von „Kiro“** (bzw. Willie, Batman). Android Auto liest sie vor.
- **Antworten**: Der Auto-Knopf „Antworten“ oder „Hey Google, antworte …“ sendet deinen gesprochenen Text **in dasselbe Gespräch**,
  zu dem die Nachricht gehört, als Sprach-Turn. Kiro antwortet dann kurz und gesprochen.
- Kiros Antwort kommt als **nächste Nachricht im selben Auto-Gespräch**. Es gibt immer nur eine Benachrichtigung pro Agent,
  keine doppelten.
- **Gelesen**: Wenn Android Auto die Nachricht als gelesen meldet (oder du sie wegwischst oder die App öffnest), verschwindet sie.
- **Länge**: Lange Antworten werden auf etwa 500 Zeichen gekürzt, am liebsten am Satzende, mit „Den Rest findest du in der App.“
  Markdown, Codeblöcke und Tabellen werden nicht vorgelesen; ist Code dabei, sagt die Nachricht „Code und Tabellen siehst du in der App.“
- **Im normalen Handybetrieb**: Ist die App offen, kommt keine Benachrichtigung (du siehst die Antwort live). Ist sie im Hintergrund,
  ersetzt die Nachricht die frühere „Kiro ist fertig“-Meldung. Es kommt nie beides.
- **Sperrbildschirm**: Wie bisher zeigt das gesperrte Handy keinen Inhalt („Neue Nachricht von Kiro“). Im Auto zeigt und liest das
  Display den Text, das ist der Zweck. Auch bei gesperrtem Handy geschickte Sätze, die nach Neustart des Servers klingen, werden
  nicht gesendet (dieselbe Regel wie beim Live-Gespräch).
- Geht etwas schief (keine Verbindung, nicht angemeldet, Nachricht nicht angekommen), kommt eine Nachricht von „Kiro App“:
  „Das hat nicht geklappt: …“. Nichts geht stumm verloren.

## Was nicht geht (bewusst)

- Nur Antworten, die entstehen, solange die App im Hintergrund ist und ihr Push-Dienst läuft. Was Telegram, Desktop oder ein
  Cron-Job schickt, kommt nicht als Auto-Nachricht (Cron-Berichte weiter wie bisher als Bericht).
- Kein Gesprächsverlauf im Auto, nur was während der Fahrt neu kommt (so arbeitet Android Auto bei Nachrichten-Apps).
- Rückfragen und Freigaben („braucht dich“) bleiben normale Benachrichtigungen; beantwortet wird sie in der App.

## Testliste fürs Auto

Vorher: Einrichtung oben gemacht, Kiro-App einmal offen gehabt, Handy gesperrt oder App im Hintergrund.

1. [ ] Einsteigen, Android Auto startet. Tippe in der Kiro-App eine Frage („Wie spät ist es in Tokio?“), sperre das Handy.
       **Kommt die Antwort als Nachricht von „Kiro“ im Auto?** Wird sie vorgelesen?
2. [ ] Auf die Nachricht **per Sprache antworten** („Und in New York?“). Steht im Auto sofort deine Antwort?
3. [ ] **Kommt Kiros Antwort als nächste Nachricht im selben Gespräch** (nicht als zweite Karte)? Wird sie vorgelesen, kurz und
       ohne Sonderzeichen?
4. [ ] Danach in der Kiro-App öffnen: Steht deine gesprochene Frage **im selben Gespräch** wie vorher, nicht in einem neuen?
5. [ ] Frage nach etwas Langem („Erkläre mir ausführlich …“) oder mit Code/Tabelle: Wird gekürzt vorgelesen, ohne
       „Stern Stern“, „Backtick“ oder Tabellenstrichen?
6. [ ] Nach dem Vorlesen: **Verschwindet die Nachricht** (Gelesen)? Bietet Android Auto danach noch „Antworten“ an?
7. [ ] **Mit Kabel und kabellos** je einmal wiederholen (Schritt 1–3).
8. [ ] Flugmodus/Funkloch bei einer Antwort: Kommt „Das hat nicht geklappt: …“ im Auto statt Schweigen?
9. [ ] Telefon wieder in der Hand, App öffnen: Sind alle Auto-Benachrichtigungen weg, und kommt bei offener App **keine** zweite
       Benachrichtigung?
10. [ ] Zwei Agenten (z. B. Kiro und Willie) nacheinander: Antwortet jede Antwort in den **richtigen** Agenten?

Fehlt Kiro im Auto ganz: „Unbekannte Quellen“ noch an? In Android Auto unter Benachrichtigungen prüfen, ob Nachrichten-Apps
zugelassen sind, und in den Handy-Einstellungen unter Apps → Kiro → Benachrichtigungen den Kanal **„Antworten“** (nicht stumm) ansehen.

## Für Entwickler

- Manifest: `meta-data com.google.android.gms.car.application` → `res/xml/automotive_app_desc.xml` (`<uses name="notification"/>`).
- `car/CarNotifications` baut `MessagingStyle` (Absender = Agent als `Person`), die Antwort-Aktion (`RemoteInput`,
  `SEMANTIC_ACTION_REPLY`, `setShowsUserInterface(false)`) und die unsichtbare Gelesen-Aktion (`SEMANTIC_ACTION_MARK_AS_READ`).
- `car/CarReplyReceiver` (nicht exportiert, kein Screen) → `AppContainer.replyFromNotification`: Verbindung halten, Gespräch der
  Benachrichtigung öffnen, als `voice_turn` senden, den Turn mit `TurnTracker.watch` beobachten. Die Antwort kommt über
  `TurnTracker → AndroidNotifier.turnDone → CarConversation` wieder als Nachricht (gleiche Notification-ID).
- `car/CarText` formt die Antwort zum Vorlesen (Basis `SpeechText`) und kürzt sie.
- Getestet mit Unit- und Robolectric-Tests (`CarTextTest`, `CarNotificationTest`, `CarFlowTest`). Der **Desktop Head Unit** läuft
  hier nicht: Er braucht ein Handy oder einen Emulator mit Android Auto und Play-Diensten, auf dem VPS gibt es weder `/dev/kvm`
  noch ein Gerät. Ob das Auto die Nachricht zeigt, vorliest und die Antwort zurückgibt, zeigt erst der Test am Leapmotor B10.
