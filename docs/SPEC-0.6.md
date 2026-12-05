# SPEC 0.6 – Gespräch bei ausgeschaltetem Bildschirm + „Hey Kiro“

Stand 05.12.2026. Basis: Stand nach 0.5. Günther hat beides am 05.12. ausdrücklich beauftragt; damit wird die bisherige Regel „Mikro nur im sichtbaren Gesprächsmodus“ **bewusst und nur in der unten beschriebenen Form** gelockert. Alles andere (keine Cloud-Spracherkennung, kein Audio auf der Platte, keine Inhalte am Sperrbildschirm) bleibt.

## 1. Gespräch läuft weiter, wenn der Bildschirm ausgeht
- Ein **in der App gestartetes** Gespräch (Gesprächsmodus/Freihändig) läuft weiter, wenn Bildschirm ausgeht oder das Handy sperrt: Vordergrunddienst Typ `microphone` (+ ggf. `mediaPlayback` für die Sprachausgabe), gestartet **solange die App sichtbar ist** (Android-14+-Regel für Mikro-FGS).
- Dauerhafte Benachrichtigung „Gespräch mit Kiro läuft“ mit Knopf **Beenden**; am Sperrbildschirm nur dieser Text, keine Gesprächsinhalte.
- Ende: Knopf Beenden, Sprachbefehl („Tschüss Kiro“/„Ende“), **2 min ohne Sprache**, Anruf kommt rein (Audio-Fokus verloren), Abmelden.
- Spracherkennung weiter nur `createOnDeviceSpeechRecognizer`. Falls der im Hintergrund/gesperrt nicht arbeitet: sauber erkennen, Gespräch mit Ton + Hinweis beenden (kein Absturz), Befund im Handoff.
- Bluetooth-Headset wie bisher.

## 2. Aktivierungswort „Hey Kiro“
- **Ganz lokal**, keine Cloud, kein Konto/Key. Bevorzugt sherpa-onnx Keyword-Spotting (offenes Vokabular, Apache-2.0) mit dem Schlüsselwort „Hey Kiro“; Alternative frei (z. B. Vosk-Grammatik). Kein Porcupine (braucht Konto/Key). Modell im APK, nur `arm64-v8a`.
- **Schalter, Standard AUS.** Modi: „Nur beim Laden“ (Vorgabe beim Einschalten) / „Immer“.
- Läuft im Mikro-Vordergrunddienst mit dauerhafter Benachrichtigung „Kiro hört auf ‚Hey Kiro‘“ (Pause/Aus). Start nur aus der sichtbaren App (Android-Regel); nach Neustart des Handys muss die App einmal geöffnet werden – in der App klar sagen.
- Erkannt → kurzer Bestätigungston → Gespräch wie in 1 (headless, ohne Activity-Start aus dem Hintergrund). Nach Gesprächsende zurück ins Lauschen.
- **Gesperrtes Handy:** Schalter „Auch bei gesperrtem Handy“, **Standard AUS**. Wenn aus und gesperrt: Erkennung → Ton + Benachrichtigung „Entsperren, um mit Kiro zu reden“, kein Gespräch. Wenn an: Gespräch erlaubt, aber Handy-Aktionen der Bestätigungsstufe und `/restart` bleiben gesperrt, bis entsperrt.
- Audio wird nur im RAM in kurzen Ringpuffern verarbeitet, nichts gespeichert, nichts gesendet, bis das Wort erkannt ist.
- Fehlalarme: Schwelle konfigurierbar (niedrig/mittel/hoch, Vorgabe mittel); Zähler „Fehlstarts“ nur lokal.
- Akku: CPU-schonend (kleines Modell, 16 kHz, kein Dauer-Wakelock außer dem, den der FGS braucht). Grobe Messung im Handoff, falls am Server möglich, sonst als „nur am Gerät prüfbar“.

## Rechte
Neu erlaubt: `FOREGROUND_SERVICE_MICROPHONE` (+ `FOREGROUND_SERVICE_MEDIA_PLAYBACK` falls nötig), ggf. `WAKE_LOCK`. Sonst nichts Neues. Weiter verboten: Accessibility, Overlay, CALL_PHONE, SEND_SMS, Standort, Kontakte, Kamera.

## Tests / Abnahme
- Unit-Tests: Zustandsmaschine Lauschen→Gespräch→Lauschen, Ende-Bedingungen (Timeout, Befehl, Audio-Fokus), Sperr-Logik (gesperrt + Schalter aus → kein Gespräch; Schalter an → Bestätigungsaktionen gesperrt), Modus „Nur beim Laden“, Schalter Standard aus, kein Persistieren von Audio.
- Gate grün, `LoginFlowTest` grün, `aapt2 dump permissions` nur die genannten neuen Rechte.
- **Sentinel-Review Pflicht** (Mikro im Hintergrund, Sperrbildschirm-Umgehung, Kinder im Haushalt).
- Liste „nur am Gerät prüfbar“: Erkennungsqualität, Akku, Samsung-Hintergrundregeln, SpeechRecognizer im gesperrten Zustand.
