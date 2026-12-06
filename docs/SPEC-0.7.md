# SPEC 0.7 – Hey-Kiro-Testmodus, Updates in der App, Assistent-/Kopfhörer-Taste, Suche, Heute-Karte

Stand 06.12.2026. Basis: v0.6.0 (`b791870`). Günther hat am 06.12. die Vorschläge 1–6 beauftragt. Nr. 5 („Antwort-Knöpfe“) gibt es schon (`Bubbles.kt`: `ClarifyInput`/`ApprovalButtons` zeigen `choices` als Knöpfe) → **nicht anfassen**.
Unverändert gilt alles aus SPEC-0.6 und dem Skill `kiro-app`: nur Tailscale, Fingerabdrucksperre, keine Inhalte am Sperrbildschirm (Kinder im Haushalt), keine Cloud-Spracherkennung, kein Audio auf der Platte, kein Netz-I/O am Main-Thread, keine Exceptions aus OkHttp-/Audio-Callbacks, `LoginFlowTest` grün. Kein Nachtmodus, kein Rückkanal Handy→Server.

## Server (von Kiro gebaut, läuft schon)
- `kiro-dist.service`: statischer HTTP-Server **nur auf der Tailscale-IP**, Port **8766**, gleicher Host wie das Gateway in den App-Einstellungen. Inhalt `~/.local/share/kiro-dist/`:
  - `latest.json` → `{"versionName":"0.6.0","versionCode":600,"apk":"kiro-v0.6.0.apk","size":56815534,"sha256":"<hex>","certSha256":"412cd4ce…d94e","notes":"…"}`
  - `kiro-v<x.y.z>.apk`
  - `heute.json` (alle 10 min neu, `kiro-heute.timer`) → `{"version":1,"erstellt":ISO,"datum":"YYYY-MM-DD","termine_heute":[{"zeit","titel","kalender"?,"ort"?}],"termine_morgen":[…],"aufgaben_aktuell":[{"nr","titel"}],"aufgaben_warten":[…],"fehler":[str]}`
- Fixtures: echte Antworten mit `curl http://100.89.227.22:8766/latest.json` bzw. `/heute.json` holen und als Testdaten ablegen (kennzeichnen).

## 1. „Hey Kiro“ – Testmodus und bessere Trefferquote
- Günther meldet: „Hey Kiro“ reagiert nicht (Ursache unbekannt: Modus „Nur beim Laden“, Schwelle, englisches Gigaspeech-Modell vs. österreichische Aussprache).
- In den Einstellungen Knopf **„Testen“**: lauscht nur, solange der Bildschirm sichtbar ist (kein FGS nötig), zeigt live einen Pegel, ob gerade Sprache ankommt, und pro Versuch, **ob und bei welcher Schwelle** (niedrig/mittel/hoch) „Hey Kiro“ erkannt worden wäre. Liefert die Engine keine Scores, Schwellen parallel oder nacheinander auswerten – Hauptsache, Günther sieht, welche Stufe bei ihm greift. Nichts speichern, nichts senden.
- Mehr Schreibweisen in `keywords.txt` (österreichisch/deutsch ausgesprochen, z. B. „HE KIRO“, „HEI KIRO“, „HAY KIRO“, „HEY KEERO“) – nur mit dem `bpe.model` des Archivs erzeugt, Hash in `docs/KWS-0.6.md` nachtragen.
- Prüfen (nur offizielle sherpa-onnx-Releases, ohne Konto): gibt es ein besser passendes KWS-Modell (mehrsprachig/deutsch)? Wenn ja und Lizenz frei: einbauen; sonst begründet beim Gigaspeech-Modell bleiben.
- Statuszeile in den Einstellungen nennt den Grund, warum gerade **nicht** gelauscht wird (aus, wartet auf Ladegerät, kein Mikro-Recht, Mitteilungen aus, App nach Neustart nicht geöffnet, Engine-Fehler) plus Knopf direkt zur passenden Android-Einstellung.

## 2. Updates direkt in der App
- Beim Öffnen der App (höchstens alle 6 h) und per Knopf **„Nach Updates suchen“** in den Einstellungen: `GET http://<gateway-host>:8766/latest.json`.
- `versionCode` > installiert → Hinweis „Neue Version x.y.z“ mit `notes` und Knopf **Laden & installieren**. Kein Hintergrund-Download, keine automatische Installation.
- Download in den App-Cache mit Fortschritt; danach Pflichtprüfungen: Größe = `size`, SHA-256 = `sha256`, Paketname `app.kiro`, `versionCode` im APK = angekündigt, **Signaturzertifikat = eigenes installiertes Zertifikat = `certSha256`** (`getPackageArchiveInfo` mit Signing-Certificates). Jede Abweichung → Datei löschen, klare Meldung, nichts installieren.
- Installation über den bestehenden Installationsweg (`MediaActions.installApk`, Recht `REQUEST_INSTALL_PACKAGES` ist schon da). Nach erfolgreichem Update Cache-Datei löschen.
- Einstellungen zeigen installierte Version und Stand der letzten Prüfung. Server nicht erreichbar → leise, kein Fehler-Popup beim Start.

## 3. Assistent- und Kopfhörer-Taste startet ein Gespräch
- Kiro als auswählbare **Standard-Assistenten-App** anbieten (Activity mit `android.intent.action.ASSIST` und `android.intent.action.VOICE_COMMAND`; nur wenn wirklich nötig ein minimaler `VoiceInteractionService` – Forge entscheidet nach Android-17-Doku, kleinste Lösung). Dann starten Seitentaste lang (wenn Samsung auf „Digitaler Assistent“ steht) und Bluetooth-Kopfhörer lang drücken direkt ein Gespräch mit Kiro.
- In den Einstellungen kurze Anleitung + Knopf zur Android-Einstellung „Standard-Apps → Digitaler Assistent“.
- **Sperre:** Ist das Handy gesperrt oder die App-Sperre aktiv, gilt dieselbe Regel wie bei „Hey Kiro“: erst entsperren (Fingerabdruck), sonst kein Gespräch. Keine Anzeige über dem Sperrbildschirm.
- Während eines laufenden Gesprächs: Kopfhörer-Taste kurz = Kiro unterbrechen/weiter zuhören (MediaSession), wenn ohne neue Rechte machbar.
- Kein Dauer-Mikro, keine neuen gefährlichen Rechte.

## 4. Suche in Gesprächen und Berichten
- Lupe im Kopf von „Gespräche“ und Posteingang. Durchsucht: Titel aller Gespräche der Kontakte (`session.list`), Inhalte der **letzten 30 Gespräche je Kontakt** (`session.history`, nachgeladen, abbrechbar, Netz nie am Main-Thread) und alle lokal gespeicherten Mitteilungen/Berichte.
- Treffer mit Kontakt, Datum und Textausschnitt (Suchwort hervorgehoben); Tippen öffnet das Gespräch an der Stelle bzw. den Bericht.
- Ein Inhalts-Cache auf dem Handy nur verschlüsselt (wie die Offline-Warteschlange) und beim Abmelden gelöscht; sonst nur im RAM.
- Groß-/Kleinschreibung und Umlaute tolerant (ä=ae usw.).

## 6. „Heute“-Karte
- Oben auf dem Startbildschirm (Kontakte), einklappbar: **Termine heute** (ab 18 Uhr zusätzlich „Morgen“), **Wartet auf dich** (`aufgaben_warten`), **In Arbeit** (`aufgaben_aktuell`), **letzter Morgenbrief** (aus dem lokalen Posteingang, Tippen öffnet ihn).
- Quelle `GET http://<gateway-host>:8766/heute.json` beim Öffnen und per Ziehen-zum-Aktualisieren; offline zuletzt geladene Fassung mit „Stand hh:mm“. `fehler` dezent anzeigen.
- Nur in der entsperrten App: **nicht** im Widget, nicht in Benachrichtigungen, nicht am Sperrbildschirm.

## Rechte
Keine neuen gefährlichen Rechte. Erwartet: keine neuen `uses-permission` (falls für 3 doch etwas nötig ist, im Handoff begründen). Weiter verboten: Accessibility, Overlay, CALL_PHONE, SEND_SMS, Standort, Kontakte, Kamera-Recht.

## Tests / Abnahme
- Unit-Tests: Update-Entscheidung (neuer/gleicher/älterer Code, kaputtes JSON), Prüfkette (falscher Hash, falsche Größe, falsches Zertifikat, falscher Paketname → keine Installation), Heute-JSON-Parser (leer, Fehlerfeld, unbekannte Felder), Such-Normalisierung (Umlaute) und Trefferauswahl, Assist-Einstieg bei gesperrt/App-Sperre → kein Gespräch.
- Gate grün, `LoginFlowTest` grün, `aapt2 dump permissions` unverändert gegenüber 0.6.0 (oder begründet).
- **Sentinel-Review Pflicht** (Update = Code-Installation, Assistent-Einstieg vs. Sperre, Kalenderdaten in der App).
- Nur am Gerät prüfbar: Trefferquote „Hey Kiro“, Samsung-Seitentaste/Kopfhörer, Installationsdialog von Android.
