# App-Icon-Varianten (0.8.1)

Eingebaut ist **A – K mit Horn** (`ic_launcher_foreground.xml`, `ic_launcher_monochrome.xml`, `ic_kiro_mark.xml` für Widgets).
Alle Entwürfe: 108-dp-Canvas, Motiv innerhalb des 66-dp-Kreises, Farben nur `#000000`, `#E7E9EA`, `#1D9BF0`.
Vergleichsbild: `vergleich.png` (groß, 48 dp, Kreis-/Squircle-Maske, Themen-Icon).

| Ordner | Idee |
|---|---|
| `A-k-horn/` | K, dessen Arme zwei Hörner sind (oberes blau). Eingebaut. |
| `B-schuppen/` | Pyramide aus sechs Schuppen, oberste blau. Ruhig, aber im Themen-Icon und bei 48 dp weniger markant. |
| `C-kopf/` | Drachenkopf frontal mit Hörnern und blauen Augen. Am meisten Charakter, Details (Augen, Brauen) gehen bei 48 dp verloren. |

## Wechseln
1. `ic_launcher_foreground.xml` und `ic_launcher_monochrome.xml` aus dem Variantenordner nach `app/src/main/res/drawable/` kopieren (überschreiben).
2. Widget-Marke `ic_kiro_mark.xml` ist ein Ausschnitt (66×66) derselben Pfade: Inhalt von `ic_launcher_foreground.xml` in eine `<group android:translateX="-21" android:translateY="-21">` setzen, `viewportWidth/Height` 66, `width/height` 66dp.
3. `icon.svg` ist dieselbe Zeichnung zur Ansicht im Browser (schwarzer Grund, 108 × 108).
