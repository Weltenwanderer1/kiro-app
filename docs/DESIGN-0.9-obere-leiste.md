# 0.9 – Obere Leiste: ein Agent + Live-Gespräch

Bild: `docs/screens/0.9-obere-leiste-agentenmenue.png` (Robolectric, Kiro gewählt, Willie arbeitet, Batman mit neuer Antwort, Liste offen; echte Unschärfe der Glas-Leiste nur am Gerät beurteilbar).

## 1. Ein Agent mit Auswahlliste
- `ContactBar` zeigt nur den zuletzt gewählten Agenten: Avatar (32 dp), Name (titleSmall), Chevron (20 dp, TextSoft; dreht bei offener Liste um 180°). Die ganze Zeile ist eine Pille mit Mindesthöhe 48 dp. Ein langer Name kürzt, der Chevron bleibt.
- Tipp öffnet ein `DropdownMenu` (Surface `#16181C`, 16-dp-Ecken, Mindestbreite 232 dp). Je Agent eine Zeile (≥ 48 dp): Avatar, Name, zweite Zeile (`arbeitet gerade` / `neue Antwort` / sonst die Rolle) in TextSoft (6:1 auf Surface), rechts: ✓ beim gewählten Agenten, sonst ein Punkt in der Agentenfarbe (arbeitet) bzw. Weiß (neue Antwort). Die Farbe ist nie der einzige Hinweis, der Text steht daneben.
- Hinweis für die anderen Agenten: Punkt (11 dp, schwarzer Ring) an der oberen rechten Ecke des Avatars, wenn ein anderer Agent arbeitet oder eine neue Antwort hat. Ein Agent: dessen Farbe, mehrere: Weiß. Arbeitet der gezeigte Agent selbst: Punkt hinter dem Namen.
- „Neue Antwort“ = der Zug eines Agenten endete, während ein anderer auf dem Schirm war (`AgentAttention`). Gelöscht, sobald man ihn öffnet. Nur im Speicher: nach App-Neustart leer.
- TalkBack: Leiste „Kiro, Agent wechseln. Willie: arbeitet. Batman: neue Antwort“, Zustand „Liste geöffnet/geschlossen“; Listenzeilen als Auswahl (RadioButton, `selected`) mit „Willie, arbeitet gerade“.
- Die Wahl bleibt (`Settings.selectedContact`, schon vor 0.9; jetzt per Test belegt).

## 2. Live-Gespräch-Knopf
- Helle Scheibe (`Cta`, 36 dp sichtbar, 48 dp Ziel) mit schwarzem Mikrofon-mit-Wellen-Symbol (`ic_live`), `contentDescription` „Live-Gespräch starten“. Direkt rechts neben dem Agenten, vor Gespräche/Mitteilungen/⋮. Kontrast Symbol auf Scheibe 15:1, Scheibe gegen die hellste mögliche Leiste 12:1.
- Der Mikrofon-Knopf im Eingabefeld bleibt unverändert (sprechen im offenen Gespräch). Der Knopf oben ist immer ein **neues** Gespräch.
- Ablauf: Katalog laden (höchstens 2,5 s, sonst ohne) → `LiveModel.resolve` → `ChatHub.openLive` (neuer leerer Chat des gewählten Agenten, Modell + Denktiefe als Vormerkung, kein `interrupt`, kein `config.set`) → Mikrofon/TalkMode öffnen → im Hintergrund wird die Session sofort angelegt und Modell, dann Denktiefe per `session.mutate` gesetzt (≈ 1,8–2,5 s am echten Gateway, läuft während das Mikrofon aufgeht und der Nutzer anfängt zu sprechen). Klappt das nicht, gehen die Vormerkungen vor der ersten gesprochenen Nachricht raus.
- Läuft im bisherigen Chat ein Zug, wird er nicht angefasst. Er läuft am Server weiter, die App folgt nur dem neuen Chat. Der alte steht unter „Gespräche“.
- Endet das Gespräch, ohne dass etwas gesagt wurde, löscht die App die leere Session wieder (sonst bliebe ein „Neues Gespräch“ in der Liste, der Server führt offene Sessions). Mikrofon verweigert: ebenso.

## 3. Einstellungen: „Modell für Live-Gespräche“
- Block „Live-Gespräche“ direkt unter „Spracherkennung im Live-Chat“. Zeile (Mindesthöhe 56 dp, Chevron): „Modell für Live-Gespräche“ + Zusammenfassung „Claude Haiku 5.5 (schnell) · Denktiefe niedrig“. Tipp öffnet dieselbe Auswahl wie das Modell-Chip-Blatt (`ModelSheetContent`): Server-Standard oben, Claude-Abo, Mistral-API, „Weitere“, Denktiefe Niedrig/Mittel/Hoch. Es ist genau die Liste, die der Server meldet.
- Standard: Haiku (das erste Haiku der Claude-Gruppe des Servers, also auch ein neueres ohne App-Update) mit „niedrig“.
- Gespeichert: `live_model` = `provider|id` (leer = nie gewählt), `live_effort`.
- Gibt es das gespeicherte Modell am Server nicht mehr: es wird nicht gesendet, das neue Gespräch startet auf dem Standardmodell des Servers (Denktiefe gilt weiter). Hinweis kurz als Snackbar beim Start und dauerhaft als Warnzeile in den Einstellungen: „‚…‘ gibt es am Server nicht mehr – das Live-Gespräch nutzt das Standardmodell.“

## Nicht Teil von 0.9
- Hey Kiro, Assistent-Taste, Kopfhörer-Taste, Kachel und Widgets starten weiter im offenen Chat mit dessen Modell. Das Live-Modell dort zu nutzen bräuchte eine Session ohne Bildschirm (kein Trivialfall), Frage an Günther im Handoff.
