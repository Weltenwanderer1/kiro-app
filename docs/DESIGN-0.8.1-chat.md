# 0.8.1 – Chat: Glas-Leisten, Auto-Scroll, Nach-unten-Knopf

Nur der Chat-Bildschirm. Heute-Karte, Morgen-Brief, Posteingang und Einstellungen sind unverändert.

## Heute-Karte
Wird im Chat nicht mehr gezeichnet (`MainActivity`). `HeuteCard.kt`, `Ui07Test`, Daten (`container.heute`) und die Einstellung `heuteCollapsed` bleiben; die Karte wird nirgends mehr angezeigt.

## Glas-Leisten
- `ChatScreen` ist die ganze Fläche: die Liste füllt sie und ist die Unschärfe-Quelle (`hazeSource`). Obere Leiste (ContactBar, Verbindungsbanner, Modell-Chip) und untere Leiste (Eingabe, Fehlerleiste, „Hier weitermachen“) liegen darüber (`glassBar`).
- Die Leisten werden gemessen; `contentPadding` der Liste = Leistenhöhe (oben samt Statusleiste, unten samt Navigationsleiste und Tastatur) + 8 dp / 4 dp.
- Fläche: Schwarz mit 80 % Deckkraft plus Hintergrund-Unschärfe 16 dp (Haze 1.7.2, Apache-2.0). Ohne Unschärfe: Schwarz mit 96 %.
- Lesbarkeit: Läge hinter der Leiste reines Weiß (schlimmster Fall), wäre sie `#333333`. Text `#E7E9EA` hat dann 10:1, Icons in `TextSoft` 4,3:1 (nötig 3:1). In den Leisten gibt es deshalb kein `TextDim` und keine graue Tab-Beschriftung. `GlassTest` hält das fest.
- Tastatur: `imePadding` sitzt auf dem ganzen unteren Stapel (Knopf, Snackbar, Befehls-Popup, Leiste). Die Unschärfe deckt nur die Leiste, nicht den Bereich unter der Tastatur.
- Von unten nach oben: Leiste, Befehls-Popup, Snackbar, Nach-unten-Knopf. Sie schieben die Liste nicht.

## Scrollen
- Die Liste endet mit einem 1-dp-Element „end“. Dorthin wird gescrollt, so landet auch eine sehr hohe letzte Nachricht mit ihrem Ende am unteren Rand. „Unten“ heißt `!canScrollForward`.
- Folgen (`stick`): an, solange der Nutzer nicht selbst hochscrollt. Ein Wisch aus der Position „unten“ heraus schaltet es aus, Zurückscrollen oder der Knopf schaltet es wieder ein. Eigene programmatische Scrolls zählen nicht als Nutzer-Scroll.
- Eigene Nachricht gesendet (Text, Sprache, /queue, Anhang, Offline-Warteschlange): immer ganz nach unten. Sanft (`animateScrollToItem`), wenn das Ende höchstens 4 Zeilen entfernt ist, sonst direkt. Ältere Seiten (oben angefügt), ein Neuladen mit anderen IDs und das Ausliefern einer wartenden Nachricht zählen nicht als Senden (`SentTracker`).
- Ein anderes Gespräch oder ein anderer Kontakt öffnet am Ende. Die Suche (`findText`) hat Vorrang: solange sie läuft oder gerade gesprungen ist, wird nichts nach unten gezogen.

## Nach-unten-Knopf
48 dp, rund, `#16181C` mit 1 dp `OutlineStrong`, Chevron in `Text`, unten rechts über der Leiste. Erscheint erst, wenn die Liste 180 ms nicht unten war (beim Streaming blitzt er sonst für ein, zwei Bilder auf), verschwindet sofort, Ein-/Ausblenden per fade + scale. Beschreibung „Zur neuesten Nachricht“. Ein blauer Punkt (Zustand „Neue Nachrichten“) zeigt, dass unten eine neue Zeile kam, während man weiter oben gelesen hat.
