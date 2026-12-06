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
| `keywords.txt` (von uns erzeugt, **0.7: 8 Schreibweisen**; 0.6 hatte 4: `f915b010…25dd`) | `75d51c82a5c5a4d3aee50e95744641a2e4f3bc9349f3ca4b4c44954eb568ce0b` |

Die drei `.onnx` und `tokens.txt` sind unverändert aus dem offiziellen Archiv. `keywords.txt` enthält „HEY KIRO“ in vier
BPE-Schreibweisen (KIRO / KEE RO / KIRRO / CIRO) – seit 0.7 acht, siehe unten –, erzeugt mit dem `bpe.model` des Archivs, alle mit Namen `@HEY_KIRO`.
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

## 0.7: Testmodus, mehr Schreibweisen, Statuszeile, Assistent-Taste

Umsetzung von `docs/SPEC-0.7.md` (Punkte 1 und 3; Update, Suche und „Heute“ stehen im Code unter `update/`, `search/`, `heute/`).

### `keywords.txt` (0.7)

Neue Zeilen zu den vier aus 0.6 – erzeugt mit **`bpe.model` des Archivs** (`sentencepiece`, `sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01/bpe.model`,
SHA-256 `c8a2a0129c4ab8e463164c142f82d25649661b122c8cd0b7aab5c9e80b90ad24`; Eingabe großgeschrieben), jedes Stück gegen `tokens.txt` geprüft
(`KeywordsFileTest` prüft das bei jedem Lauf nach):

| Schreibweise | Stücke |
|---|---|
| HE KIRO | `▁HE ▁K IR O` |
| HEI KIRO | `▁HE I ▁K IR O` |
| HAY KIRO | `▁HA Y ▁K IR O` |
| HEY KEERO | `▁HE Y ▁K E ER O` |

Zusammen mit den vier bisherigen („HEY KIRO“, „HEY KEE RO“, „HEY KIRRO“, „HEY CIRO“) acht Zeilen, alle `@HEY_KIRO`. Geladen und gegen
`keywordsThreshold` 0.10 / 0.18 / 0.30 mit sherpa-onnx 2.0.3 (Python) auf Rauschen getestet: Modell lädt, 0 Fehltreffer. Eine echte
Trefferquote mit deutscher/österreichischer Stimme ist **nicht gemessen** (geht nur am Gerät, dafür gibt es jetzt den Testmodus).

### Entscheidung zum KWS-Modell

Geprüft wurden die offiziellen Releases von `k2-fsa/sherpa-onnx` (kein Konto nötig), Release `kws-models` (Stand 2026-12-06):

| Modell | Sprache | Größe | Befund |
|---|---|---|---|
| `…-gigaspeech-3.3M-2024-01-01` (**in Gebrauch**) | Englisch | 17,6 MB (int8-Teile im APK ca. 5 MB) | läuft, Apache-2.0 |
| `…-wenetspeech-3.3M-2024-01-01` | Chinesisch | 32,7 MB | für „Hey Kiro“ ungeeignet |
| `…-zh-en-3M-2025-12-20` (neuer) | Chinesisch + Englisch | 32,9 MB (SHA-256 `68447f4f…16a6`) | kein Deutsch; liefert kein `bpe.model`, dafür ein Phonem-Lexikon `en.phone` (3,3 MB) – also ein anderer Weg, Schlüsselwörter zu bauen als unser `bpe.model`-Weg. Das Archiv enthält weder README noch LICENSE: die Lizenz ist aus dem Download **nicht belegbar** (sherpa-onnx selbst steht unter Apache-2.0) |

Es gibt in den offiziellen Releases **kein deutsches und kein mehrsprachiges Modell mit Deutsch**. Das neue zh-en-Modell würde das
Aussprache-Problem („Hey Kiro“ mit österreichischer Aussprache gegen ein englisches Modell) nicht lösen, wäre ohne Gerätemessung nicht
zu vergleichen, bräuchte einen anderen Weg für die Schlüsselwörter (Phonem-Lexikon statt `bpe.model`) und würde die Modell-Assets von ca. 5 MB auf ca. 9 MB vergrößern. **Entscheidung: bei Gigaspeech
bleiben**, mehr Schreibweisen (siehe oben) und ein Testmodus mit drei Schwellen nebeneinander. Wenn der Test am Gerät zeigt, dass keine
Stufe trifft, ist das der Hinweis, dass das englische Modell nicht zur Aussprache passt – dann wäre ein eigenes Modell (Training) der nächste
Schritt, nicht ein Tausch gegen ein anderes offizielles.

### Testmodus (Einstellungen → Hey Kiro → „Testen“)

`wake/WakeProbe.kt`: eigene Mikrofon-Schleife (`AudioWakeProbe`, Thread `kiro-wake-test`), **nur solange das Test-Fenster offen und die App im
Vordergrund ist** (kein Dienst; `onBackground` beendet sie). Während des Tests tritt der Dauer-Zuhörer zur Seite (`WakeController.setTesting`),
es gibt immer nur ein Mikrofon. Drei Spotter (niedrig / mittel / hoch) hören dieselben 100-ms-Frames; je Versuch steht da, bei welchen Stufen
„Hey Kiro“ erkannt worden wäre, dazu eine Pegelanzeige. Audio bleibt im RAM-Puffer; nichts wird gespeichert oder gesendet, kein Gespräch startet.
Der Test ist bei laufendem Gespräch gesperrt.

### Statuszeile („warum hört Kiro nicht zu?“)

`WakeStatusText.diagnose(WakeFacts)` (rein, getestet): aus · nicht angemeldet · Gespräch läuft · **kein Mikrofon-Recht** · **Engine-/Mikrofonfehler** (mit
dem letzten Fehlertext) · pausiert · **wartet auf Ladegerät** („Nur beim Laden“) · **App seit Neustart nicht geöffnet** · **Mitteilungen aus** ·
Dienst startet · Test läuft · hört zu. Passender Knopf: App-Info (Mikrofon), „Nochmal versuchen“, „Weiter“, „Auf Immer stellen“, Benachrichtigungs-Einstellung.

### Assistent- und Kopfhörer-Taste

Kleinste Lösung nach Android-Doku: **keine** `VoiceInteractionService`, keine neue Berechtigung. `MainActivity` bekommt zwei Intent-Filter
(`android.intent.action.ASSIST`, `android.intent.action.VOICE_COMMAND`, jeweils `DEFAULT`). Android bietet Kiro damit unter *Standard-Apps →
Digitaler Assistent* an; ein langer Druck auf die Samsung-Seitentaste (wenn auf „Digitaler Assistent“ gestellt) bzw. die Kopfhörer-Taste öffnet die App.
Laut Android-Doku (`RoleManager.ROLE_ASSISTANT`) genügt zum Qualifizieren, `ACTION_ASSIST` zu behandeln *oder* einen `VoiceInteractionService` zu haben; `RoleManager.createRequestRoleIntent` gibt es für diese Rolle nicht, daher der Weg über die Systemeinstellung. Ob Samsung One UI Kiro dann tatsächlich in der Liste anbietet, ist am Gerät zu prüfen (siehe unten). Hinweis: Wer die Assistenten-Rolle hält, bekommt von Android Zugriff auf Anrufliste/SMS *für diese Funktion* – Kiro fragt diese Rechte nirgends an und nutzt sie nicht. Der Knopf in den Einstellungen springt zu `ACTION_VOICE_INPUT_SETTINGS`, sonst zur App-Info.

Sperre (`AssistPolicy`): Handy gesperrt **oder** App-Sperre würde fragen → nur Entsperren (Android zeigt den Sperrbildschirm, weil die Activity
nicht über ihm erscheinen darf), **kein** Gespräch, auch nicht nach dem Entsperren. Sonst startet der Gesprächsmodus mit Kiro. Es gibt dafür
keinen Schalter, der die Sperre lockert.

Im Gespräch: `AndroidHeadsetButtons` hält eine `MediaSession` (nur aktiv, solange das Gespräch läuft, keine Berechtigung nötig); ein kurzer Druck auf
Play/Pause/Headset-Taste = Tipp auf den Sprechbildschirm (unterbricht Kiro bzw. hört weiter zu). Lautstärke, Weiter und Zurück bleiben beim System.

## Nur am Gerät prüfbar (0.7)

1. Trefferquote „Hey Kiro“ mit echter Stimme: Testmodus, drei Stufen, Abstand/Raum.
2. Samsung-Seitentaste lang (One UI: Einstellungen → Erweiterte Funktionen → Seitentaste) und Kopfhörer-Taste lang: ob Kiro in der Liste *Digitaler Assistent* erscheint und die Taste die App öffnet; Verhalten bei gesperrtem Handy.
3. Kopfhörer-Taste kurz im Gespräch (je Kopfhörer/Hersteller unterschiedlich: manche melden `HEADSETHOOK`, manche `PLAY_PAUSE`).
4. Der Android-Installationsdialog beim App-Update („Unbekannte Apps installieren“ erlauben, dann installieren).
5. Update-Download über Tailscale mit echtem Handy (Fortschritt, Abbruch, Wiederholung).

