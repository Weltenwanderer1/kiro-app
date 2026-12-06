# 0.8: X-Look „Lights out“ (nur Optik)

Quelle der Werte: `app/src/main/kotlin/app/kiro/ui/Theme.kt` (`KiroColors`, Typografie, Formen, `PrimaryButton`, `SecondaryButton`, `KiroDivider`, `Avatar`).

## Farben
| Rolle | Wert | Verwendung |
|---|---|---|
| Ground | `#000000` | Hintergrund, Leisten, Sheets, Drawer, Composer |
| Surface | `#16181C` | Karten (Heute, Rückfragen), Dialoge, Menüs, Code |
| SurfaceHigh | `#1D1F23` | geöffnetes Gespräch, Eingabefelder, Chips |
| Outline | `#2F3336` | 1-px-Linien (`Dp.Hairline`) |
| OutlineStrong | `#536471` | Rahmen von Buttons und Feldern (3,4:1) |
| Text / TextDim / TextSoft | `#E7E9EA` / `#71767B` / `#8B98A5` | TextDim nur Meta **auf Schwarz**, TextSoft auf Grau |
| Accent | `#1D9BF0` | Links, Fokus, Schalter, Fortschritt (7,0:1 auf Schwarz) |
| AccentFill | `#1976BD` | Füllung unter Weiß: eigene Blase, Senden/Mikro (4,8:1) |
| Cta | `#EFF3F4` | Haupt-Button (schwarzer Text) |
| Danger / Ok / Warn | `#F5303C` / `#00BA7C` / `#FFD400` | Fehler / Erfolg / Warnung |

Abweichungen von X, bewusst (WCAG AA): Weiß auf `#1D9BF0` hat nur 3,0:1 → AccentFill; `#F4212E` hat auf Surface nur 4,3:1 → `#F5303C`; `#71767B` hat auf Surface nur 3,9:1 → TextSoft. `XThemeTest` hält die Paare fest.

## Chat
Eigene Nachrichten: AccentFill, weißer Text, Radius 20 dp, Ecke unten rechts 4 dp. Kiro: **flach auf Schwarz** ohne Blase. Grund: Tabellen, Code, Zitate und Linien in Markdown nutzen `#2F3336`/`#16181C` und würden in einer grauen Blase verschwinden; ohne Blase bleibt lange Antwort breit und ruhig lesbar, und wer spricht, erkennt man an der blauen Blase rechts.

## Schrift
Inter (SIL OFL 1.1), Regular/Medium/Bold als TTF in `res/font`, Lizenz in `third_party/inter/OFL.txt` und in der App unter Einstellungen → Lizenzen. X' „Chirp“ ist proprietär und nicht gebündelt. Skala: Body 15/20, Titel 20 fett, Meta 13, Code bleibt Monospace.

## Nicht geändert
App-Icon und Launcher-Shortcut (warm), Funktionen, Layoutlogik, Rechte. Es gibt keinen FAB in der App; der runde blaue Senden-/Mikro-Button ist die Hauptaktion.
