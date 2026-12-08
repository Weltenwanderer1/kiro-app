# Kiro App 0.9.5 — Gespräche anpinnen, verschwundene Gespräche, 40 Fotos

Stand: 2026-12-08. Auftrag von Günther (Kiro-App-Chat „Fehlendes Gespräch in Kiro App 0.9.4“).

## 1. Gespräche anpinnen
- In „Gespräche“ (Langdruck-/⋮-Menü einer Zeile, dort wo schon Umbenennen/Löschen sitzen): **„Anpinnen“ / „Lösen“**.
- Angepinnte Gespräche stehen **oben** in einem eigenen Block (Pin-Symbol, gleiche Zeilenoptik, Tokens aus `ui/Theme.kt`), darunter der Rest wie bisher nach letzter Aktivität.
- Server-Format (live geprobt am 08.12. gegen :9120, siehe unten): `session.mutate` mit `operation: "sidebar"`, `payload: {"pinned": true|false}`, gleicher Revisions-Zaun wie `rename` (`SessionBrowser.fenced`). Antwort: `{"session_id","revision","execution_generation","operation":"sidebar","pinned":true}`. Die Picker-Zeile von `session.list` (`picker:true`, live und stored) trägt danach `"pinned": true|false`. Der Pin ist derselbe wie in Hermes Desktop (DB-Spalte `sessions.pinned`), also geräteübergreifend.
- Alle Zeilen anbieten, auch Telegram/Cron (Pin ist nur Metadatum). Lehnt der Server ab, kurzer deutscher Hinweis wie bei Umbenennen; live geprobt ist nur eine `local`-Session.
- Angepinnte Gespräche fallen nicht dem Cron-Filter („Automatische Läufe ausblenden“) zum Opfer.

## 2. Verschwundene Gespräche (Server-Lücke)
Befund 08.12.: Hermes listet ein lokales Gespräch weder in `scope:"live"` noch in `scope:"stored"`, wenn es nicht mehr geladen, aber auch nicht beendet ist (`ended_at` NULL). Auslöser: der Kanban-Notifier weckt das Gespräch ohne Zuschauer, danach Idle-Evict (`gateway.log`: „Agent cache idle-TTL evict“). `stored_picker_sessions` → `_closed_local_session` → `_stored_closed` verlangt `ended_at`. Die App-Suche (`query`) findet es auch nicht. `session.resume` per ID funktioniert aber.
- Die App merkt sich pro Profil die zuletzt gesehenen Zeilen (id, Titel, Quelle, letzte Aktivität, pinned; **keine Inhalte/Previews** auf der Platte, verschlüsselt wie die übrigen App-Daten oder nur Metadaten in der bestehenden sicheren Ablage).
- Fehlt ein Gespräch, das die App in den letzten 14 Tagen gesehen hat, in beiden Feeds, bleibt es in der Liste (Anzeige wie normal, sortiert nach gemerkter Aktivität). Öffnen = `session.resume` per ID. Meldet der Server beim Öffnen „nicht gefunden“ (gelöscht), fliegt es aus dem Speicher.
- Angepinnte Gespräche bleiben immer in der Liste, auch wenn der Server sie gerade nicht liefert.
- Löschen in der App entfernt die Zeile auch aus dem Speicher.

## 3. Fotos: bis zu 40 auf einmal
- `PickMultipleVisualMedia(5)` → 40 (`MainActivity.kt`). Wenn `MediaStore.getPickImagesMaxLimit()` kleiner ist, dieses Limit nehmen (sonst wirft der Picker).
- Bestehende Grenzen bleiben: 15 MB pro Datei, Bilder auf 2048 px Kante verkleinert.
- Staging von 40 Bildern darf den Main-Thread nicht blockieren und muss als Ganzes durchlaufen (ein kaputtes Bild bricht die übrigen nicht ab — ist schon so, nur prüfen).

## Nicht in 0.9.5
- Keine Server-Änderung an Hermes. Die Listing-Lücke wird nur in der App abgefangen.
- Kein Inhalts-Cache, keine Volltextsuche.
