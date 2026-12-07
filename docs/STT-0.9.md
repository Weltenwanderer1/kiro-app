# Lokale Spracherkennung und Latenz (0.9)

## Was es ist
Der Live-Chat erkennt Sprache jetzt auf dem Handy mit sherpa-onnx (Parakeet oder Whisper) und Silero-VAD. Kein Audio verlässt das Handy.
Die Einstellung „Spracherkennung“ hat drei Stufen: **Lokal** (Standard, sobald ein Modell geladen ist), **Android** (wie bisher), **Server** (Aufnahme → Gateway).
Fehlt das Modell oder lässt es sich nicht laden, hört die App ohne Zutun des Nutzers über die Android-Erkennung weiter (`FailoverListener`, `VoiceEvent.ListenFailed.unavailable`).

## Modelle (nie im APK; Download nur auf Nachfrage, HTTPS, SHA-256, feste Commits)
| Modell | Größe | Lizenz | Hinweis |
|---|---|---|---|
| Parakeet-TDT-0.6B-v3 int8 (Standard) | 671 MB | CC-BY-4.0 | Deutsch, erkennt Sprache selbst |
| Whisper small int8 | 375 MB | MIT | Deutsch fest |
| Whisper base int8 | 160 MB | MIT | klein, ungenau bei Eigennamen („Kiro“ → „Kier“) |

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
