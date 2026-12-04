# Kiro App — Spezifikation 0.1.4 (Modellwahl) und 0.2.0 (Sprache)

Stand 2026-12-05, Kiro. Alle Server-Verträge unten sind **live gegen Hermes 0.23.5 am VPS geprüft**
(Fixture `spike/fixtures/canonical/13_model.json`, Probes in dieser Nacht). Nicht geraten.

Gerätestand 0.1.3 (Günther, S25 Ultra, Android 17): Login, Chat, Teilen, Import, Fingerabdruck,
WLAN↔Mobil funktionieren.

## Allgemeine Regeln (beide Teile)

- Repo `/home/gsus/kiro/kiro-app`, Branch `main`. Kotlin/Compose, Module `protocol` (reines JVM) und `app`.
- Build/Tests lokal: `export ANDROID_HOME=/home/gsus/android-sdk` (kein `local.properties`), dann
  `./gradlew --no-daemon -q :protocol:test :app:testDebugUnitTest :app:assembleDebug`. Exitcode sichern,
  Testzahlen aus `*/build/test-results/**/*.xml` summieren.
- **Android-Fallen, die schon einmal am Gerät gecrasht sind:** Kein Netzwerk-I/O auf dem Main-Thread —
  auch nicht Body lesen/schließen (`GatewayHttp.exchange()` benutzen, `MainThreadNetworkTest` als Muster).
  Keine Exception aus OkHttp-/Audio-Callbacks entkommen lassen (killt die App). `LoginFlowTest` muss grün bleiben.
- Keine Versionsnummer ändern, kein Tag, kein Push, kein Release — das macht Kiro in der Lieferkarte.
  Lokal committen ist erwünscht (kleine, sprechende Commits, Autor beliebig).
- Server nie umkonfigurieren: kein `config.set` für `model`, keine Änderung an `~/.hermes/config.yaml`/`.env`,
  keine Dienste neu starten. Session-Token aus `~/.hermes/.env` (`HERMES_DASHBOARD_SESSION_TOKEN`) nur für
  Server-Proben, nie in Code/Fixtures/Logs (Fixtures über `spike/spike_canonical.py`, das redigiert).
- R8 bleibt aus. Keine neuen kostenpflichtigen Dienste. Keine Google-Cloud-Spracherkennung.
- Sprache der UI: Deutsch (Österreich), kurz, freundlich.

---

## Teil A — 0.1.4 Modellwahl pro Chat

### Ziel
Günther wählt im Chat (Kiro, Willie, Batman) das Modell und die Denktiefe für **diesen Chat**.
Profil-Standard und `config.yaml` bleiben unberührt.

### Server-Vertrag (geprüft)
- Katalog: `model.options {profile}` →
  `{provider, model, providers:[{slug, name, models:[id…], is_current, authenticated, …}]}`.
  `provider`/`model` oben = Profil-Standard. Antwort ist groß (OpenRouter/Nous: hunderte Modelle) — nur filtern, nicht alles rendern.
- Wählen: `session.mutate {session_id, profile, request_id:<uuid>, expected_revision, expected_generation,
  operation:"model", payload:{model, provider}}` → `result {session_id, revision, execution_generation,
  operation:"model", model, provider}`.
- Denktiefe: gleiche Methode, `operation:"reasoning"`, `payload:{effort:"low"|"medium"|"high"}` →
  `result {…, operation:"reasoning", effort}`.
- Zäune: `revision` und `execution_generation` kommen aus dem `session.create`/`session.resume`-Ergebnis
  und **steigen mit jedem Turn**. Bei Fehler `code 4001`, `data.reason == "revision_conflict"` stehen die
  frischen Werte in `error.data.revision` / `error.data.execution_generation` → **einmal** damit wiederholen.
  Läuft gerade ein Turn (Antwort kommt noch), Wahl vormerken und nach `message.complete` anwenden
  (der Server kann dann `session_busy`/Konflikt melden — nicht als Fehler anzeigen).
- `config.set key=model` wird vom Server mit `use_session_mutation_model` abgelehnt — nicht benutzen.
- Der Server **prüft Modellnamen nicht** (`gibtsnicht-1` wurde angenommen) → nur Einträge aus dem Katalog anbieten.
- Aktuelles Modell der Sitzung: `info.model` / `info.provider` / `info.reasoning_effort` im
  `session.create`/`session.resume`-Ergebnis; nach jedem Turn `message.complete.payload.usage.model`.
- `prompt.submit` mit `voice_turn:true` respektiert die Wahl (geprüft: Antwort kam von DeepSeek).

### Welche Modelle angezeigt werden
Nur Provider auf einer festen Erlaubt-Liste (Konstante, leicht erweiterbar):
`claude-subscription-directsdk-experimental` (Anzeige „Claude-Abo“) und `mistral` (Anzeige „Mistral-API“).
Alle anderen (OpenRouter = kostet pro Token, OpenCode Go/Codex/Nous/CommandCode = abgelaufen) ausblenden,
auch wenn `authenticated:true` gemeldet wird.
Hauptliste mit freundlichen Namen, Rest unter „Weitere“:
- `claude-opus-5-5[1m]` „Claude Opus 5.5“, `claude-sonnet-5-5[1m]` „Claude Sonnet 5.5“,
  `claude-haiku-5-5[1m]` „Claude Haiku 5.5 (schnell)“
- `deepseek-v4-1-flash-1017` „DeepSeek V4.1 Flash“, `mistral-large-4` „Mistral Large 4“
- Unbekannte IDs: ID als Name. Profil-Standard markieren („Standard für Kiro“ usw.) und oben anbieten
  (= zurück zum Standard, technisch ein normaler Pick auf `model.options.provider/model`).

### UI
- Im Chat-Kopf ein kleiner Chip mit dem aktuellen Modell-Kurznamen (z. B. „Sonnet 5.5 · hoch“).
- Tippen → Bottom-Sheet: Gruppen je Provider, Haken beim aktiven, darunter Denktiefe Niedrig/Mittel/Hoch.
- Nach Wahl: Chip aktualisiert sich erst mit der Serverbestätigung; Fehler als kurzer Snackbar-Text.
- Katalog pro Profil im Speicher cachen (pro App-Start einmal laden reicht, „Neu laden“ beim Öffnen des Sheets ok).

### Akzeptanz
1. Unit-/Contract-Tests im `protocol`-Modul gegen `13_model.json`: Katalog-Parsing + Filter, Mutate-Request-Form,
   Konflikt-Retry mit Fences aus `error.data`, Vormerken während laufendem Turn.
2. Robolectric-Test: Chip zeigt Modell aus `info`, Sheet zeigt nur erlaubte Provider, Pick sendet `session.mutate`
   (gescripteter Server wie in `LoginFlowTest`).
3. Live-Probe gegen den echten Server (Mistral-Modelle verwenden, Claude-Kontingent sparen): Pick → Turn →
   `usage.model` stimmt; `md5sum ~/.hermes/config.yaml` vorher = nachher.
4. Alle bisherigen Tests grün, `assembleDebug` grün.

---

## Teil B — 0.2.0 Sprache

### Ziel
Mit Kiro (und Willie/Batman) sprechen: Gesprochenes wird am Handy erkannt und geschickt, die Antwort
wird mit der österreichischen Stimme vorgelesen — sobald der erste Satz da ist. Unterbrechen per Tipp.
Optional freihändig im Wechsel (nach der Antwort hört die App automatisch wieder zu).

### Entscheidung Spracherkennung (Abweichung vom alten Plan, bewusst)
Statt Parakeet/sherpa-onnx (640-MB-Download, unerprobte Android-Integration) für 0.2 die
**Android-On-Device-Spracherkennung**: `SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx)` +
`SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx)` (API 31+), Sprache `de-AT`, Fallback `de-DE`,
`EXTRA_PARTIAL_RESULTS`. Bleibt komplett am Gerät, gratis, kein Modell-Download durch uns.
Fehlt das deutsche Offline-Modell: über `SpeechRecognizer.checkRecognitionSupport` /
`triggerModelDownload` (API 33+) anbieten. Ist On-Device gar nicht verfügbar: Fallback
**Server-Transkription** am eigenen VPS (`POST /api/audio/transcribe {data_url:"data:audio/wav;base64,…"}`,
WAV 16 kHz mono s16le → `{ok, transcript}`; privat, aber langsam ≈ 1× Echtzeit) mit eigener
`AudioRecord`-Aufnahme und einfacher Energie-Stille-Erkennung (≈ 1,2 s Stille = Ende, max. 60 s).
**Niemals** den Standard-(Cloud-)Recognizer verwenden.

### Sprachausgabe (geprüft)
- `WS /api/audio/speak-stream`. Verbindungsaufbau wie `/api/ws`: frisches Ticket per
  `POST /api/auth/ws-ticket` (Cookie-Session, einmal verwendbar) und **beide** Subprotokolle
  `["hermes-gateway-v1", "hermes-gateway-ticket.<ticket>"]` (nur das Ticket → HTTP 403).
- Client → `{"text":"…"}` beliebig oft (Deltas), dann `{"done":true}`; `{"stop":true}` bricht ab.
- Server → `{"type":"start","sample_rate":24000,"channels":1}`, dann **ein binäres s16le-PCM-Frame pro Satz**
  (z. B. 145 KB), dann `{"type":"end"}`. Erster Ton gemessen nach ≈1,5 s.
- Stimme ist serverseitig `de-AT-JonasNeural` (Edge TTS) — nichts in der App konfigurieren.
- Antwort streamen: `message.delta`-Text der laufenden Antwort fortlaufend an speak-stream schicken, bei
  `message.complete` `{"done":true}`. Vorher filtern: Codeblöcke, `MEDIA:`-Zeilen, URLs, Tabellen,
  Markdown-Zeichen (`**`, `#`, `` ` ``) entfernen; Emojis weglassen.
- Wiedergabe: `AudioTrack` (MODE_STREAM, 24 kHz mono 16 bit), `AudioAttributes` USAGE_ASSISTANT +
  CONTENT_TYPE_SPEECH, Audio-Fokus `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK`; Bluetooth-Kopfhörer bekommen den
  Ton dann vom System.

### Turn
`prompt.submit` mit `text` = Transkript, `voice_turn:true` (Server antwortet kürzer/sprechbar, nutzt die
Modellwahl des Chats). Bei Unterbrechung: speak-stream `{"stop":true}`, `session.interrupt` (wie der
bestehende Stop-Knopf), und der **nächste** gesprochene Turn mit `interrupted:true`.
Der Text erscheint normal im Chatverlauf (Nutzer- und Kiro-Nachricht) — Sprache ist nur ein weiterer Weg.

### UI
- Mikro-Knopf im Eingabefeld (wenn Feld leer): Tippen → Gesprächsmodus für den aktuellen Chat.
- Gesprächsmodus (Vollbild-Overlay oder eigener Screen): großer Zustand „Ich höre…“ (mit Live-Teiltext),
  „Denkt nach…“, „Spricht…“; ein großer Knopf = je nach Zustand Senden/Unterbrechen; „Beenden“.
  Schalter **Freihändig** (Standard an): nach dem Vorlesen automatisch wieder zuhören; nach 2× nichts gehört
  in Folge → Pause-Zustand „Tippen zum Weitersprechen“.
- Während Gesprächsmodus Bildschirm anlassen (`FLAG_KEEP_SCREEN_ON`). Kein Hintergrund-Mikro in 0.2:
  App in den Hintergrund / Bildschirm aus → Zuhören und Vorlesen sauber beenden, Mikro freigeben.
- Schnellstart: App-Shortcut (Lange auf Icon drücken → „Mit Kiro sprechen“) und eine
  Schnelleinstellungs-Kachel „Kiro“, beide öffnen den Gesprächsmodus im Kiro-Chat. Fingerabdruck-Sperre
  greift wie immer zuerst.
- Berechtigung `RECORD_AUDIO` erst beim ersten Tippen auf das Mikro anfragen, mit verständlichem Text bei Ablehnung.

### Datenschutz
Keine Audiodaten speichern (auch nicht im Cache). Fallback-Upload nur der einen Äußerung an den eigenen
VPS. Mikro ist nur im sichtbaren Gesprächsmodus offen. Kein Inhalt am Sperrbildschirm.

### Bewusst NICHT in 0.2 (später nach Gerätetest)
Unterbrechen per Stimme während Kiro spricht (Barge-in über Lautsprecher braucht Echo-Test am S25),
Hintergrund-Gespräch mit Bildschirm aus, Wake-Word, Widget.

### Akzeptanz
1. `protocol`: speak-stream-Client mit Tests gegen MockWebServer (start/PCM/end, stop, Fehler, Ticket-Subprotokolle),
   Text-Filter fürs Vorlesen (Code/URLs/MEDIA/Markdown), Satz-Streaming aus Deltas.
2. `app`: Zustandsmaschine des Gesprächsmodus als reine Logik mit Unit-Tests (Hören → Senden → Denkt → Spricht →
   Hören; Unterbrechen; 2× Stille → Pause; Hintergrund → Ende; Fehler je Zustand → verständliche Meldung, kein Absturz).
   Recognizer und AudioTrack hinter Interfaces, damit testbar.
3. Robolectric: Mikro-Knopf öffnet Gesprächsmodus; ohne Berechtigung kommt die Anfrage; Shortcut/Kachel-Intent
   landet im Kiro-Chat-Gesprächsmodus; `MainThreadNetworkTest`-Prinzip auch für den speak-stream-Client.
4. Live-Probe am Server: speak-stream mit Ticket-Dial liefert PCM; ein `voice_turn` wird beantwortet.
5. Alle bisherigen Tests grün, `assembleDebug` grün. Handoff nennt ehrlich, was nur am Gerät prüfbar ist
   (Erkennungsqualität, Bluetooth, Lautstärke, Latenz).
