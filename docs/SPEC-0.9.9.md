# Kiro App 0.9.9 – „Hey Kiro“ sichtbar machen, Live-Gespräch per Sprache beenden

Version 0.9.9 / versionCode 909. Basis v0.9.8 (`bdb7677`). Wunsch Günther 08.12.2026.

## Problem
- „Hey Kiro“ bei geschlossener App oder Bildschirm aus: Es gibt nur einen Piepton. Die Dauer-Mitteilung wechselt still
  auf „Gespräch mit Kiro läuft“. Der Kanal `voice_service` ist `IMPORTANCE_LOW`, deshalb erscheint kein Pop-up.
  Günther weiß nicht sicher, ob „Hey Kiro“ erkannt wurde und wann er losreden kann. Zwischen dem Erkennen und dem
  offenen Mikro liegen bis zu 2,5 s, weil zuerst die Modell-Liste geladen wird.
- Beenden per Sprache geht heute nur, wenn die ganze Äußerung exakt einer der Sätze in `VoiceCommands.END` ist
  (`voice/VoiceMachine.kt`). „Live-Chat beenden“ fehlt. „Kiro, Gespräch beenden bitte“ geht nicht durch, weil
  Füllwörter dabei sind.

## 1. Sichtbarer Status (Pop-up) bei „Hey Kiro“
- Sobald „Hey Kiro“ erkannt wird und ein Gespräch startet (`WakeAction.Converse`), erscheint **sofort** (Ziel < 0,5 s)
  eine Heads-up-Mitteilung oben am Bildschirm. Das gilt auch bei geschlossener App, gesperrtem Handy (falls „Auch bei
  gesperrtem Handy“ an ist) und Bildschirm aus. Bei Bildschirm aus genügt es, wenn sie beim Einschalten bzw. am
  Sperrbildschirm sichtbar ist. Kein Vollbild-Intent, kein Overlay-Recht.
- Umsetzung: ein neuer Kanal (z. B. `voice_live`, „Live-Gespräch“, `IMPORTANCE_HIGH`, ohne Ton und ohne Vibration,
  denn der eigene Piepton reicht). Die Status-Mitteilung ist entweder die Dauer-Mitteilung des Foreground-Dienstes
  oder eine eigene. Forge entscheidet, Hauptsache es gibt **keine zwei** gleichzeitigen Kiro-Gesprächszeilen in der
  Leiste.
- Der Text folgt der Phase, nur feste Sätze und nie Gesprochenes oder Antworttext (Kinder im Haushalt):
  - Start bis Mikro offen: „Kiro startet …“
  - `LISTENING`: „Kiro hört zu – sprich jetzt“
  - `THINKING`: „Kiro denkt nach …“
  - `SPEAKING`: „Kiro spricht …“
  - `PAUSED`: „Gespräch pausiert“
- Das Pop-up kommt **genau einmal** pro Gesprächsstart. Phasenwechsel aktualisieren den Text still
  (`setOnlyAlertOnce`), ohne erneutes Aufpoppen.
- Knopf „Beenden“ (bestehende `ServiceAction.END`). Tippen auf die Mitteilung öffnet das Live-Fenster
  (`TalkIntent`). Die App-Fingerabdrucksperre bleibt davor.
- Ist die App sichtbar und das Live-Fenster offen, kommt **kein** Pop-up, nur die stille Dauerzeile wie bisher.
  Live-Knopf, Kachel, Assistent-Taste und Widget bekommen das Pop-up nur, wenn die App dabei nicht sichtbar ist. Am
  einfachsten gilt dieselbe Regel für alle Startwege.
- Der Ton zum Losreden: prüfen, wann `chime.ack()` heute kommt. Kommt er schon beim Erkennen, also vor dem offenen
  Mikro, dann beim Übergang nach `LISTENING` einen kurzen zweiten Ton „jetzt sprechen“ ergänzen (nur beim ersten
  Zuhören nach dem Start, nicht in jeder Runde). Befund im Handoff nennen.

## 2. Beenden per Sprache
- `VoiceCommands.isEnd` erweitern. Bestehende Sätze bleiben gültig. Neu kommen dazu:
  - Ziele: „live chat beenden“, „livechat beenden“, „live gespräch beenden“, „live modus beenden“, „chat beenden“,
    „unterhaltung beenden“, „gespräch beenden“ (alle mit „beenden“ und auch mit „stoppen“), dazu „stopp“, „stop“.
  - Füllwörter vorn und hinten sind erlaubt: „ok“, „okay“, „hey“, „kiro“, „bitte“, „jetzt“, „danke“, „so“.
    Beispiele: „Kiro, Gespräch beenden bitte“, „Okay, Live-Chat beenden“, „Live Chat beenden, danke“.
  - Bindestriche zählen als Leerzeichen, das tut die Normalisierung schon.
- Bleibt **kein** Ende (Negativ-Tests): „Timer beenden“, „Navigation beenden“, „Wie kann ich das Gespräch beenden?“,
  „das Ende der Welt“, „beende den Wecker“. Dinge, die Kiro für Günther beenden soll, gehen weiter an den Server.
- Nach dem Ende: Endton wie bisher (`chime.ending()`). Ist die App nicht sichtbar, ersetzt eine kurze Mitteilung
  „Live-Gespräch beendet“ das Status-Pop-up und verschwindet nach etwa 4 s von selbst (`setTimeoutAfter`). Kein
  zweites Pop-up, nur die Textänderung der bestehenden Zeile genügt, wenn das sauberer ist.
- Grenze, bleibt so: Solange Kiro spricht und „Reinreden“ aus ist, hört das Mikro nicht zu. Dann geht nur der Knopf
  „Beenden“ in der Mitteilung oder warten, bis Kiro fertig ist.

## Nicht ändern
- Keine neuen Rechte (`aapt2 dump permissions` gleich 0.9.8). Kein `USE_FULL_SCREEN_INTENT`, kein
  `SYSTEM_ALERT_WINDOW`.
- Glocke und Badge unberührt. Keine Gesprächsinhalte in Mitteilungen.
- Kein Hermes- oder Server-Eingriff.

## Tests
- `VoiceCommands`: Positiv- und Negativliste von oben.
- Status-Modell: Phase ergibt Text, das Pop-up kommt genau einmal pro Start und gar nicht bei sichtbarem Live-Fenster.
  Reine Logik, kein Gerätetest nötig.
- Bestehendes Gate grün.

## Nur am Gerät prüfbar
- Ob Samsung das Heads-up bei Bildschirm aus bzw. am Sperrbildschirm wie erwartet zeigt (One UI „Pop-up-Stil“).
- Ob der Ton „jetzt sprechen“ zum tatsächlich offenen Mikro passt.
