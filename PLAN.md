# Kiro App — Plan (Stand 2026-12-04)

Private Android-App (nur Günthers S25 Ultra, Sideload über GitHub-Release), die Telegram als Hauptkanal zu Kiro ablöst:
Text + **Live-Sprache in beide Richtungen** + Dateien + Push. Nur Kommunikation, kein Agent-Admin-Dashboard.

## 0. Ausgangslage (recherchiert, nicht geraten)

- **Es gibt schon Clients:** Hermes-Relay (Codename-11, MIT, Play + Sideload, Freisprech-Voice, Tailscale-Routen),
  hermes-android-app (avifenesh, eigener `mobile`-Serverplugin), offizielle **Hermes Mobile**-Beta (Nous, Login über Nous Portal, Beta voll).
  → Eigene App lohnt sich trotzdem: schlank, auf Günthers Ablauf zugeschnitten, **kein fremder Code mit Vollzugriff auf den VPS**,
  österreichische Stimme, Kiro/Willie/Batman als „Kontakte“. Relay dient als Referenz/Benchmark.
- **Backend-Vertrag (geprüft im Quellcode v0.23.5):** Dashboard-REST + WebSocket `/api/ws` (JSON-RPC 2.0, Subprotokoll `hermes-gateway-v1`).
  Liefert: Streaming (`message.delta`, `tool.*`, `reasoning.delta`), Freigaben und Rückfragen als Server→Client-Requests
  (nach `client.capabilities {server_requests:true}`), `session.interrupt|steer|create|list|resume|transcript`,
  `profile`-Parameter pro Frame, Anhänge rein (`file.attach`, `image.attach_bytes`, `pdf.attach`, `/api/files/upload`)
  und raus (`/api/media`, `/api/fs/download`). Doku: `website/docs/developer-guide/programmatic-integration.md`,
  Vertrag: `apps/shared/src/gateway-contract.openrpc.json`. Upstream testet bereits einen Android-Client (ktor) gegen `/api/ws`.
- **Voice-Endpunkte:** `WS /api/audio/transcribe-stream` (PCM rein, Partials raus), `WS /api/audio/speak-stream`
  (Text-Deltas rein, PCM raus, `{stop}` = Barge-in), `POST /api/audio/transcribe|speak`, `GET /api/audio/voice-config`.
  Barge-in-Logik ist bei Desktop komplett clientseitig — so auch bei uns.
- **Auth:** Basic-Login `POST /auth/password-login` → Cookies (Access 12 h, Refresh 30 Tage) → pro Socket `POST /api/auth/ws-ticket` (30 s, einmalig).
  Kein neues Geheimnis nötig; Günther meldet sich einmal mit den Dashboard-Zugangsdaten an.
- **Push:** Hermes hat kein Web-Push. Gebündeltes **ntfy**-Plattformplugin (Text ≤4096 Zeichen) + Cron `deliver: "telegram,ntfy"` bzw. `"inbox,ntfy"`.
- **Risiken:** `/api/ws` ist dokumentiert, ändert sich aber oft (Breaking Changes) → Contract-Tests + Feature-Erkennung.
  9119 ist der Standalone-Dashboard-Prozess (älterer Dispatch-Pfad, `inbox.*` evtl. nicht verfügbar);
  der Gateway-eigene Listener (Webapp) wäre der kanonische Besitzer.

## 1. Zugeschnitten auf Günthers Ablauf

| Ablauf heute (Telegram) | In der Kiro-App |
|---|---|
| Kiro, Willie, Batman = getrennte Spezialisten | Drei „Kontakte“ oben (Profil-Wechsel in einem Tipp), je eigener Verlauf |
| Fotos/Screenshots/PDFs schicken (Willhaben-Artikel, Belege, Schulsachen) | Android-**Teilen-Ziel** „An Kiro / Willie / Batman“, Kamera-Knopf, Mehrfachauswahl |
| Kiro schickt PDFs, DOCX, APKs, Bilder | Inline-Vorschau, „Öffnen mit“, **APK-Installieren-Knopf** (eigene Releases) |
| Auswahl-Buttons (clarify), „wie empf“ | Native Buttons, empfohlene Option zuerst und markiert |
| Freigaben (gefährliche Befehle) | Freigabe-Karte mit Befehl/Ziel, Fingerabdruck optional |
| Morgen-News, Cron-Berichte, „Forge ist fertig“ | Push (ntfy, selbst gehostet), Tipp öffnet den passenden Verlauf/Inbox |
| Lange Aufträge per Sprache („bau mir…“, „recherchier…“) | Stimme bestätigt kurz („mach ich, ich meld mich“), Ergebnis kommt als Push + Text |
| Kinder im Haushalt | App-Sperre per Biometrie, Inhalte nicht in Benachrichtigungen auf dem Sperrbildschirm |
| Auto (Leapmotor B10), unterwegs | Freisprechen über Bluetooth (Freisprech-Profil), Start über Seitentaste/Kachel/Widget |

## 2. Live-Sprache — Architektur

```
Mikro (VOICE_COMMUNICATION + AEC + NS) ─► Silero-VAD (on-device, läuft dauerhaft)
   └─► STT on-device: Parakeet v3 int8 (sherpa-onnx)  [Fallback: /api/audio/transcribe → Voxtral Batch]
          └─► Text als normaler Turn ins selbe Gespräch (/api/ws prompt.submit)
                 └─► message.delta ─► /api/audio/speak-stream (Edge TTS de-AT-JonasNeural) ─► Wiedergabe als Communication-Stream
Barge-in: VAD erkennt Sprache während Wiedergabe → {stop} an speak-stream + session.interrupt → neue Äußerung wird nächster Turn
```

- Alles läuft in einem **Foreground-Service (Typ microphone)** → weiter bei Bildschirm aus und in der Hosentasche.
- Modi: **Gespräch** (freihändig, Standard), **Gegensprechen** (halten zum Sprechen, für laute Umgebung), Stopp per „Stopp“/Tippen/Headset-Taste.
- Gespräch = derselbe Verlauf wie Text: alles Gesagte steht danach als Text da.
- Sofort-Quittung (kurzer Ton) nach Sprechende, damit 2–4 s Denkzeit nicht wie ein Hänger wirken.
- Sprachantworten: Hermes schaltet bei Voice-Turns schon Reasoning ab; Antwortstil kurz/sprechbar über einen Voice-Hinweis pro Turn.
- Erwartete Latenz (Schätzung, nicht gemessen): **~2,5–5 s** Sprechende → erstes Wort; mit Werkzeugen mehr. Größter Hebel ist das Modell.
- Kostenpfad: **0 €** (on-device STT, Edge TTS, ntfy selbst gehostet). Optionale Upgrades nur mit Freigabe:
  Voxtral Realtime (~0,50 $/h) für Live-Untertitel, GPT-Live (~3 $/h) für echtes Telefongefühl.

## 3. Technik-Entscheidungen

- **Kotlin + Jetpack Compose (nativ), nicht Flutter.** Das Herz ist ein Audio-Hintergrunddienst mit AEC, Bluetooth-Routing,
  Assistent-Integration und sherpa-onnx — in Flutter läge genau das trotzdem in Kotlin, plus Brücke. Keine Persistenz-Migrationsfallen: Verlauf kommt vom Server, lokal nur Cache.
- Netzwerk: OkHttp/ktor WebSocket, Feature-Erkennung beim Verbinden (`client.capabilities`, `runtime.describe`), Reconnect + `session.resume`.
- Zugang: nur über Tailscale (`100.89.227.22`), Tokens im Android Keystore, Abmelden = Tokens weg.
- Repo: privat `Weltenwanderer1/kiro-app`, APK über GitHub-Actions → **Release-Anhang** (kein upload-artifact, Kontingent).
  Eigener Signierschlüssel als Actions-Secret, von Anfang an gleich (Updates ohne Neuinstallation).

## 4. Phasen (jede endet mit installierbarer APK)

0. **Spike (vor dem Bauen, 1 Tag):** Skript am VPS prüft echt: Login → ws-ticket → `/api/ws` → Turn mit Streaming für default/willie/batman,
   Freigabe- und Rückfrage-Roundtrip, Datei rauf/runter, `speak-stream` mit de-AT-Stimme. Ergebnis entscheidet 9119 vs. Gateway-Listener.
1. **0.1 Chat:** Login, Kontakte Kiro/Willie/Batman, Streaming + Markdown, Werkzeug-Aktivität, Rückfragen/Freigaben, Unterbrechen,
   Verläufe, Anhänge rein/raus, Teilen-Ziel, APK-Install, Biometrie-Sperre.
2. **0.2 Sprache:** Voice-Service, VAD, Parakeet on-device (Modell-Download beim ersten Start, ~640 MB), speak-stream, Barge-in,
   Bluetooth/Auto, Schnellstart: Schnelleinstellungs-Kachel, Widget, Benachrichtigung mit Sprech-Knopf. **Geräte-Spike zuerst:** Echo/Barge-in über Lautsprecher am S25.
3. **0.3 Push:** ntfy auf dem VPS (nur Tailscale), Hermes-ntfy-Plattform, Cron-Ziele ergänzen (Telegram läuft parallel weiter),
   „Turn fertig“-Push bei geschlossener App.
4. **Später/optional:** App als Standard-Assistent (Seitentaste lang — am S25 erst testen), Wake-Word „Hey Kiro“ on-device,
   Live-Untertitel (Voxtral Realtime), Android Auto nur falls wirklich gebraucht.

## 5. Team & Prüfung

- Forge baut (dev-team Board), Pixel nur für das kompakte UI-/Icon-Konzept am Anfang (Hausdrache-Icon), Sentinel einmal vor 0.1-Release
  (Auth/Tokens/Dateizugriff) — konkretes Risiko: App steuert ein Profil mit Shell-Rechten.
- Prüfungen: Contract-Tests gegen aufgezeichnete echte Frames, Unit-Tests für VAD/Barge-in-Zustandsmaschine, CI-Build. Hörtest/Gerätetest macht Günther.

## 6. Serverseitige Änderungen (brauchen Freigabe, alle umkehrbar)

- ggf. Gateway-Listener/Webapp aktivieren (Config + Gateway-Neustart) — nur falls Spike zeigt, dass 9119 nicht reicht.
- ntfy-Server (Docker/Binary, nur Tailscale) + `NTFY_*` in `.env` + Cron-Ziele erweitern.
- TTS-Stimme: de-AT-JonasNeural (würde auch Telegram-Sprachantworten österreichisch machen).
- `auxiliary.voice_chat` bleibt auf `auto` (Günthers Regel: Hilfsmodelle auf Standard).
