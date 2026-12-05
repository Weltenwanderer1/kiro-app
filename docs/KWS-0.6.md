# „Hey Kiro“ und Gespräch bei Bildschirm aus – Technik, Herkunft, Grenzen (0.6)

Umsetzung von `docs/SPEC-0.6.md`. Stand der Arbeit: lokal committed, nicht veröffentlicht, Version unverändert (0.5.0 / 500).

## Entscheidung: KWS-Bibliothek

**sherpa-onnx 2.0.3** (k2-fsa, Apache-2.0), Keyword Spotting mit kleinem Streaming-Zipformer. Gründe: kein Konto, kein Schlüssel,
keine Cloud, offizielles Release-Artefakt mit Java-API (`KeywordSpotter`, Assets direkt aus dem APK ladbar), freie Lizenz.
Verworfen: Porcupine (Konto/Schlüssel), openWakeWord (keine Android-Bibliothek mit sauberem Gradle-Weg), JitPack-Abhängigkeit
(Repos sind auf `google()` + `mavenCentral()` festgenagelt, `FAIL_ON_PROJECT_REPOS`).

**Einbindung:** kein Binär im Repo. `app/build.gradle.kts` (Task `fetchSherpaOnnx`) lädt das offizielle Release-Asset
`sherpa-onnx-static-link-onnxruntime-2.0.3.aar` von `github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.3/` einmal in
`<GRADLE_USER_HOME>/kiro-cache/`, prüft **SHA-256**, entpackt `classes.jar` und `jni/arm64-v8a/libsherpa-onnx-jni.so` nach
`app/build/sherpa/`. Nur `arm64-v8a` (`abiFilters`). onnxruntime ist statisch eingelinkt (eine .so, 24.914.464 Byte).

| Datei | SHA-256 |
|---|---|
| `sherpa-onnx-static-link-onnxruntime-2.0.3.aar` | `7744a3a8f08f017d59c2d8ed8d9b700345561f5abe9f4e06dc6eaef3a0b977b4` |
| Modellarchiv `sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01.tar.bz2` (Release `kws-models`) | `f170013b4716e41b62b9bfd809687c207cef798ef9bc6534d524e17af9b6561a` |

## Modell (in `app/src/main/assets/kws/`, zusammen ca. 5 MB, int8)

| Datei | SHA-256 |
|---|---|
| `encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx` | `1e721676515bcd42a186979733981213c66c80db680e1cc582dfedf3be76e678` |
| `decoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx` | `e40ff43297abe815e8898494c17e71bba2152d9d40fa3eb803f75d0f7533329a` |
| `joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx` | `eae9da0c7e1e6c6a3f4cc42d167899c388f6c6701b94cb96320e4f55df79624c` |
| `tokens.txt` | `fd2ded4050a55d2b1578870ba8697d02371980217806b7558bd0a5cc60f3ba53` |
| `keywords.txt` (von uns erzeugt) | `f915b010ebc5806991c78d6314bd101650f798698b263cd05fa04864563425dd` |

Die drei `.onnx` und `tokens.txt` sind unverändert aus dem offiziellen Archiv. `keywords.txt` enthält „HEY KIRO“ in vier
BPE-Schreibweisen (KIRO / KEE RO / KIRRO / CIRO), erzeugt mit dem `bpe.model` des Archivs, alle mit Namen `@HEY_KIRO`.
Die `-mobile`-Variante läuft nicht (Reshape-Fehler im Encoder) und wird nicht verwendet.

## Schwelle (niedrig / mittel / hoch)

`keywordsScore = 1.5`, `keywordsThreshold`: niedrig 0.10, **mittel 0.18 (Standard)**, hoch 0.30. Niedrig = Kiro springt leichter an
(mehr Fehlstarts). Messung am Schreibtisch mit synthetischer englischer Sprache (Piper „lessac“), 3 Treffer-Sätze, 5 Gegenbeispiele:
0.10 und 0.15: 3/3, 0 Fehltreffer; 0.18: 2/3, 0 Fehltreffer; 0.25–0.40: 1/3, 0 Fehltreffer. **Mit echter deutscher Stimme am
Handy nicht gemessen** – die Werte sind eine Startannahme (siehe unten).

## Architektur

- `voice/ConversationHost`: das *eine* Gespräch des Prozesses. App-Gesprächsmodus und „Hey Kiro“ sind dasselbe, nur anders gestartet
  (`Origin.APP` / `Origin.WAKE`). Hält Gateway-Verbindung und Dienst, beendet sich bei: Beenden-Knopf, „Tschüss Kiro“/„Ende“,
  2 Minuten ohne Sprache im Hintergrund, Anruf (Audio-Modus RINGTONE/IN_CALL/IN_COMMUNICATION), Abmelden, Fehler (Ton + Hinweis).
- `voice/VoiceMachine` (rein): `background`-Flag – Stille führt im Hintergrund nicht zur Pause, Fehler beenden statt auf Tipp zu warten.
- `voice/VoiceService`: Vordergrunddienst Typ `microphone`, `START_NOT_STICKY`, Teil-WakeLock mit Timeout (30 min, erneuert, nur solange
  Mikrofon gebraucht wird). Benachrichtigung „Gespräch mit Kiro läuft“ (Beenden) bzw. „Kiro hört auf „Hey Kiro““ (Pause/Aus); auf dem
  Sperrbildschirm nur die Überschrift (`VISIBILITY_PRIVATE` + öffentliche Fassung ohne Inhalt).
- `wake/*`: `WakeController` (wann darf das Mikro dem Spotter gehören), `AudioWakeListener` (16 kHz, 100-ms-Frames in einem
  wiederverwendeten Puffer im RAM, eigener Thread, nichts wird gespeichert oder gesendet bevor das Wort fällt, nie eine Exception nach
  außen), `SherpaKeywordEngine`, `WakePolicy` (Sperrlogik).
- Start nur aus der sichtbaren App (Android-14-Regel); nach Neustart des Handys muss die App einmal geöffnet werden, die Einstellungen
  sagen das. Kein Boot-Receiver für den Dienst.
- Sperrlogik: Die **App-Sperre hat Vorrang** (`AppLock.needsUnlock()`: App-Sperre an und gesperrt, oder ≥ Schonfrist im Hintergrund;
  `locked` allein ist im Hintergrund veraltet). Dann gilt immer: Ton + „Entsperren, um mit Kiro zu reden“, kein Gespräch, auch bei
  „Auch bei gesperrtem Handy“ AN; Rückfrage-Aktionen (Dialog *und* Benachrichtigungs-Knopf) tun nichts (`ActionEngine.locked`).
  Ein in der App nach dem Fingerabdruck begonnenes Gespräch läuft bei Bildschirm aus weiter. Handy gesperrt + Schalter AUS → wie oben;
  Schalter AN (und App-Sperre frei) → Gespräch, dann ist **jede Stimme im Raum** Kiro-Nutzer (keine Stimmerkennung) und Antworten
  werden laut vorgelesen. Der Sprach-Guard (`LockGuardedChat`/`SpokenRestart`) lässt bei gesperrtem Gerät/gesperrter App nichts durch,
  was nach Neustart klingt (normalisiert: „neustart“, „restart“, „slash restart“, „gateway neu starten“, „starte den Server neu“ …).
  Er ist eine Zusatzbremse, kein Ersatz für die Sperre.
- Lizenzen: `THIRD_PARTY_NOTICES.md` und `app/src/main/assets/licenses/THIRD_PARTY.txt` (im APK; in der App: Einstellungen → Lizenzen).
  sherpa-onnx und das KWS-Modell: Apache-2.0; ONNX Runtime (statisch eingelinkt): **MIT**.
- Neue Rechte: `FOREGROUND_SERVICE_MICROPHONE`, `WAKE_LOCK`. Sonst nichts (siehe `aapt2 dump permissions`). `MEDIA_PLAYBACK` war nicht nötig.

## Nur am Gerät prüfbar (nicht von mir verifiziert)

1. **Erkennungsqualität echt**: „Hey Kiro“ mit deutscher/österreichischer Stimme, Abstand, Raumgeräusch; richtige Schwelle; Fehlstart-Rate (Fernseher, Gespräche).
2. **`createOnDeviceSpeechRecognizer` bei ausgeschaltetem Bildschirm / gesperrtem Gerät aus dem Mikrofon-Dienst.** Fällt es aus, endet das
   Gespräch sauber (Ton + Hinweis „Gespräch mit Kiro beendet“), kein Absturz – der Pfad ist per Test abgedeckt, das Verhalten des echten
   Erkenners nicht. Falls es nicht läuft: Befund hier eintragen. Hinweis: Bietet das Gerät den Offline-Erkenner gar nicht an, gilt unverändert der bestehende Rückfall von 0.2 (`RecordingListener`, Aufnahme im RAM, Transkription über den Server) – auch für ein „Hey Kiro“-Gespräch.
3. **Akku** (Spotter dauerhaft + WakeLock im Modus „Immer“ / beim Laden).
4. **Samsung/One UI Hintergrundregeln** (App-Energiesparen „Eingeschränkt“, „Schlafende Apps“) – Dienst kann beendet werden; Knopf „Akku-Einstellungen öffnen“ in den Einstellungen.
5. Mikrofon-Konflikte (Aufnahme in anderer App, Anruf im Moment des Wortes), Bluetooth-Headset.
6. Ton-Lautstärke/-Form der Bestätigungstöne (ToneGenerator, Lautstärke 60 %).
7. Sperrbildschirm-Darstellung der Benachrichtigungen je Hersteller.

## Datenschutz

Audio läuft nur durch RAM-Puffer (`ShortArray` je 100 ms). Nichts wird auf die Platte geschrieben oder gesendet, bevor das Wort erkannt ist;
danach gilt das bekannte Gesprächsverhalten (Spracherkennung nur `createOnDeviceSpeechRecognizer`, kein Audio auf der Platte). Der Zähler
„Fehlstarts“ bleibt lokal in den Einstellungen.
