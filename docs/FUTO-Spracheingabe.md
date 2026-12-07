# FUTO-Tastatur: Spracheingabe im Chatfeld (0.9)

## Beobachtung
Günther nutzt FUTO Keyboard. In anderen Apps geht die Spracheingabe der Tastatur, in Kiro ist sie „ausgegraut“ (Mikro-Kreis ohne Ausschlag).

## Was ausgeschlossen ist (Quellcode FUTO Keyboard, Stand `e9f169b`, 02.12.2026, `github.com/futo-org/android-keyboard`)
- **Kein Editor-Flag sperrt die Sprachtaste.** `InputAttributes` wertet nur Passwort-/URI-/Code-Felder, `IME_FLAG_NO_PERSONALIZED_LEARNING` (nur Lernen aus) und `privateImeOptions` mit den Schlüsseln `NoSuggestions`, `ForceLocale`, `ForceLayout`, `ResizeMode` aus. Die Voice-Aktion (`uix/actions/VoiceInputAction.kt`, `Action.shownInEditor` nur für den Editor der Leiste) hat keinen Zustand „deaktiviert“, und `ActionItemSmall` kennt keinen ausgegrauten Zustand. Das Chatfeld (`KeyboardOptions(capitalization = Sentences)`) ist ein normales Textfeld. Ein anderes `imeOptions`/`privateImeOptions` würde nichts ändern.
- FUTO fragt nirgends ab, ob eine andere App das Mikrofon hält (kein `AudioRecordingConfiguration`/`getActiveRecordingConfigurations`).

## Was FUTO tatsächlich tut
`voiceinput-shared/.../AudioRecognizer.kt` öffnet eine eigene `AudioRecord` (Quelle `VOICE_RECOGNITION`, 16 kHz) und liest Frames. Kommt zwei Sekunden lang nur Stille (`rms <= 0.0001`) und kann das Gerät den Mikrofon-Schalter (`SensorPrivacyManager.supportsSensorToggle`, Android 12+), zeigt `ui/RecognizeViews.kt` den Zustand `MIC_MAY_BE_BLOCKED`: „No audio detected, is your microphone blocked?“ (flacher Kreis, Mikro-Symbol, keine Bewegung). Das ist das „ausgegraut“.

## Ursache
Android liefert bei zwei gleichzeitig aufnehmenden normalen Apps nur einer Audio, der anderen Stille (Android-Doku „Sharing audio input“): *„If neither app is privacy-sensitive, the app with a UI on top receives audio.“* Kiro hält über „Hey Kiro“ (`WakeController` → Mikrofon-Foreground-Service, `AudioRecord` des Schlüsselwort-Erkenners) dauerhaft das Mikrofon, solange es eingeschaltet ist (Standard: nur beim Laden). In anderen Apps liegt Kiros Dienst im Hintergrund, die Oberfläche oben gehört der Fremd-App/Tastatur, und FUTO hört. Im Vordergrund ist Kiro die App oben: Kiros Erkenner bekommt das Audio, FUTO nur Stille. Außerhalb von „Hey Kiro“ hält die App das Mikrofon nur im Live-Gespräch (Vollbild-Overlay `TalkMode`, dort gibt es kein Textfeld) und im „Testen“-Blatt der Einstellungen.

Gerätebestätigung steht aus (am Handy prüft Günther): ob „Hey Kiro“ bei ihm an ist und die Sprachtaste im Chatfeld danach geht.

## Fix
`WakeController.setKeyboardOpen(on)` hält den Schlüsselwort-Erkenner an, solange die Bildschirmtastatur offen ist, und nimmt ihn wieder auf, wenn sie zugeht oder die App den Bildschirm verlässt. `ui/KeyboardMicrophoneYield.kt` meldet aus dem Compose-Root `WindowInsets.ime` (gilt für jedes Textfeld der App, nicht nur das Chatfeld). Die Einstellung zeigt dabei „Die Tastatur ist offen – das Zuhören ist solange angehalten, damit ihr Mikrofon frei ist“. Tests: `WakeControllerTest` (3 neu), `KeyboardMicrophoneYieldTest`.
