# Lokale Spracherkennung und Latenz (0.9)

## Was es ist
Der Live-Chat erkennt Sprache jetzt auf dem Handy mit sherpa-onnx (Parakeet oder Whisper) und Silero-VAD. Kein Audio verlässt das Handy.
Die Einstellung „Spracherkennung“ hat drei Stufen: **Lokal** (Standard, sobald ein Modell geladen ist), **Android** (wie bisher), **Server** (Aufnahme → Gateway).
Fehlt das Modell oder lässt es sich nicht laden, hört die App ohne Zutun des Nutzers über die Android-Erkennung weiter (`FailoverListener`, `VoiceEvent.ListenFailed.unavailable`).

## Modelle (nie im APK; Download ohne Nachfrage, HTTPS, SHA-256, feste Commits)
| Modell | Größe | Lizenz | Hinweis |
|---|---|---|---|
| Parakeet-TDT-0.6B-v3 int8 (Standard) | 671 MB | CC-BY-4.0 | Deutsch, erkennt Sprache selbst |
| Whisper small int8 | 375 MB | MIT | Deutsch fest |
| Whisper base int8 | 160 MB | MIT | klein, ungenau bei Eigennamen („Kiro“ → „Kier“) |

**Download ohne Nachfrage (Entscheidung Günther 07.12.):** kein Größenhinweis, kein Bestätigungsdialog, kein WLAN-Zwang. Das Modell kommt von allein, wenn „Lokal“ gewählt oder Standard ist und es fehlt:
1. beim Öffnen der Einstellung „Spracherkennung“ (Modus Lokal, gewähltes Modell fehlt),
2. beim Antippen von „Lokal“,
3. beim Start des ersten Live-Gesprächs (`AndroidVoice.kit` → `LocalSpeechDeps.onModelMissing`); dieses Gespräch läuft noch mit der Android-Erkennung, das nächste lokal.
„Laden“ / „Erneut versuchen“ starten sofort. Der Fortschritt steht in den Einstellungen (Balken, Prozent). Nach „Abbrechen“ oder „Löschen“ lädt nichts mehr von allein (`Settings.speechAutoDownload = false`), bis „Laden“ oder „Lokal“ gewählt wird. Ein fehlgeschlagener Download (z. B. falsche Prüfsumme) wird nie automatisch wiederholt (`SpeechModelManager.ensure` startet nur aus „fehlt“), sonst würde ein falsch liefernder Spiegel bei jedem Gespräch 671 MB kosten. Der Download läuft im App-Scope, nicht in einem eigenen Dienst: stirbt der Prozess, setzt der nächste Start per Range fort.

Die Dateinamen auf dem Handy kommen aus dem Katalog (`voice/local/SpeechModels.kt`), nie aus dem Netz. Ein Teil-Download wird fortgesetzt, bei falscher Prüfsumme gelöscht.
Silero VAD (0,6 MB) liegt im APK (`assets/vad/silero_vad.onnx`).

## Messung am Rechner (2 Kerne x86, 2 Threads, 5 deutsche Edge-TTS-Sätze)
| Modell | Wortfehler | Echtzeitfaktor | Laden | Zeit für 4,8 s Audio |
|---|---|---|---|---|
| Parakeet v3 | 12,7 % | 0,13 | 5,0 s | 0,75 s |
| Whisper small | 12,7 % | 0,50 | 2,3 s | 2,72 s |
| Whisper base | 21,1 % | 0,15 | 1,0 s | 0,80 s |

Whisper small und Parakeet sind gleich genau, Parakeet ist rund viermal schneller → Standard. Auf dem S25 (nicht gemessen) ist mit gleichem oder besserem Faktor zu rechnen.

## Ende der Äußerung
Silero meldet Sprache erst ca. 0,3–0,4 s nach dem Einsatz. Deshalb werden 700 ms vor und 400 ms nach dem erkannten Bereich mit dekodiert. Die Stille-Schwelle (`speechSilenceMs`, Standard 800 ms, 400–2500) steuert ein eigener Zähler (`UtteranceEndpointer`), weil Silero bei kurzen Pausen mitten im Satz sein Flag fallen lässt.

## Latenz-Trace
Jeder Voice-Turn schreibt eine Zeile (nur Zeiten, kein Text, kein Audio) in `VoiceLatencyLog` (Logcat-Tag `KiroVoice`, Anzeige in den Einstellungen unter „Spracherkennung“):
`Erkennen · Senden · 1. Token · Satz→TTS · 1. Ton · gesamt`.

## Live-Messung gegen das Gateway (`spike/probe_latency.py`, Haiku 5.5, Aufwand low, eigene Probe-Sessions, danach gelöscht)
Sekunden ab `prompt.submit`:
| Lauf | 1. Token | 1. Satz fertig | 1. Ton | komplett |
|---|---|---|---|---|
| frische Session, 1. Turn (Kaltstart) | 4,2 (2. Messung: 8,8, mit Tool-Aufruf) | 4,6 | 7,1 | 4,9 |
| frische Session, 2. Turn, Socket vorgewärmt | 1,5 | 1,7 | 3,5 | 2,1 |
| frische Session, 3. Turn, Socket beim 1. Satz | 1,9 | 2,2 | 3,6 | 2,6 |
| Session mit 250 KB Kontext, 1. Turn (ohne Cache) | 6,3 | – | – | 9,4 |
| lange Session, danach kurze Frage | 2,1 | 2,2 | 3,9 | 3,5 |
| lange Session, nochmal, vorgewärmt | 2,0 | 2,2 | 3,6 | 3,7 |

Server-TTS (`/api/audio/speak-stream`, ohne LLM): vom Senden des Texts bis zum ersten PCM-Frame 0,9–1,0 s, unabhängig von der Satzlänge (12–210 Zeichen). Ein offener Socket verträgt mindestens 60 s Leerlauf (`spike/probe_speak_idle.py`).

## Was die App jetzt besser macht
- Stille-Schwelle 0,8 s statt 1,5 s (einstellbar), eigene VAD, keine Netzwerk-Runde für die Erkennung.
- Der Sprech-Socket (Ticket + WebSocket) wird beim Senden geöffnet statt erst beim ersten Satz (`Speaker.warmUp`, 20 s Verfallszeit). Auf dem Loopback spart das wenig (10–25 ms), über Tailscale/Mobilfunk die zwei Verbindungs-Runden.

## Was am Server liegt (nur gemessen, nicht geändert)
Siehe Handoff der Karte t_8e9c565a: Zeit bis zum ersten Token (1,5–2 s auch bei Haiku/low), Kaltstart der ersten Antwort einer Session, 250-KB-Kontext ohne Cache (6,3 s bis zum ersten Token), TTS-Anlauf von 0,9 s je Antwort.

## Live-Gespräche: Denken aus (07.12.) – Standard seit 0.9.1 wieder „low“
Günther hat nach der Messung unten entschieden: Standard ist wieder `LiveModel.DEFAULT_EFFORT = "low"`, „Aus“ bleibt wählbar. Der Rest dieses Abschnitts beschreibt 0.9.0.
`"none"` (Server-Wort für Thinking aus, `session.mutate reasoning`). In der Einstellung „Modell für Live-Gespräche“ steht „Aus“ als erste Tiefe (`ModelNames.liveEfforts`); die Tiefen-Chips im Chat bleiben bei Niedrig/Mittel/Hoch, zeigen „Aus“ nur, wenn die Sitzung so läuft.
Messung gegen :9120 (`spike/probe_thinking.py`, je Lauf eine frische Haiku-5.5-Session, ein kurzer Turn, Sekunden bis zum ersten Token, 3 Läufe je Wert, abwechselnd):
| Frage | low | none |
|---|---|---|
| Haferflocken (2 Sätze) | 2,53 / 2,67 / 2,49 (Ø 2,56) | 2,81 / 2,66 / 2,57 (Ø 2,68) |
| 17×23 (1 Satz) | 2,15 / 2,62 / 2,71 (Ø 2,50) | 2,60 / 2,55 / 2,58 (Ø 2,58) |
Ergebnis: Der Wert kommt an (Session meldet `reasoning_effort=none`, `reasoning_effort_wire` leer = Thinking aus), aber **kein messbarer Gewinn** bei Haiku (Unterschied im Rauschen, none eher +0,1 s). Haiku emittiert bei low auf solche Fragen ohnehin keine Reasoning-Tokens (`reasoning_tokens: 0`). `thinking.delta` kommt weiter: das sind keine Gedanken des Modells, sondern Spinner-Texte des Gateways („musing…“) und kommen bei jedem Wert. Echte Gedanken wären `reasoning.delta`; die kamen weder bei low noch bei none.

## 0.9.1: Reinreden standardmäßig aus, Stand der Echounterdrückung
`Settings.talkBargeIn` (Pref `talk_barge_in`) hat den Standard `false`. Die Pref wird nur vom Schalter „Reinreden unterbricht“ im Live-Fenster geschrieben (`TalkMode.kt`); ein gespeicherter Wert ist also eine bewusste Wahl und bleibt, ohne Eintrag gilt der neue Standard. Keine Migration nötig.
Befund zur Echounterdrückung (nur Codeprüfung, nicht am Gerät gemessen):
- Reinreden-Detektor (`AndroidBargeDetector`): Quelle `VOICE_COMMUNICATION`, dazu `AcousticEchoCanceler` und `NoiseSuppressor`, wenn das Gerät sie hat (`isAvailable()`, sonst still ohne). Er läuft nur in der Phase SPEAKING und nur bei eingeschaltetem Reinreden. Der Audiomodus bleibt unverändert (kein `MODE_IN_COMMUNICATION`, kein `setCommunicationDevice`). Die Wiedergabe (`AndroidAudio`, AudioTrack) ist `USAGE_ASSISTANT`/`CONTENT_TYPE_SPEECH`, nicht `USAGE_VOICE_COMMUNICATION`.
- Erkennung nach dem Sprechen (`AudioRecordSource`, auch für die lokale Parakeet/Whisper-Erkennung): Quelle `VOICE_RECOGNITION`, **ohne** AEC und NS.
- Folge: Ob der AEC am S25 mit Lautsprecher die TTS wirklich als Gegenstelle sieht, ist ungeprüft. Der Detektor hat keine Rückmeldung, ob der AEC aktiv wurde. Basis für ein späteres Reinreden mit Lautsprecher wäre: AEC-Status prüfen/loggen, Wiedergabe als `USAGE_VOICE_COMMUNICATION` oder Audiomodus kommunikativ, Messung am Gerät.
