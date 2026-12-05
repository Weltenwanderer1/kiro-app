# SPEC 0.5 – Widget, Offline-Warteschlange, Berichte

Stand 05.12.2026. Basis: v0.4.1 (`904eef6`). Günthers Auftrag: „Alles umsetzen ohne Nachtmodus und Rückkanal.“

## 0. Bereits vorhanden bzw. serverseitig erledigt (keine App-Arbeit)
- **Schnelleinstellungs-Kachel „Kiro“** gibt es schon (`voice/TalkTileService.kt`, öffnet den Gesprächsmodus, App-Sperre gilt).
- **Cron-Berichte in der App:** Seit 05.12. spiegelt `~/.hermes/scripts/kiro-report-push.py` (systemd-User-Timer `kiro-report-push.timer`, jede Minute) jeden tatsächlich zugestellten Cron-Bericht zusätzlich auf ntfy `kiro`: `title` = Jobname, `message` = Bericht (Markdown, max. 3800 B, sonst gekürzt mit Hinweis), `tags: ["bericht"]`, `priority` 3; fehlgeschlagene Läufe `priority` 4 und Titel „⚠️ <Job> fehlgeschlagen“. Ohne Hermes-Config-Änderung, Telegram unverändert. Die App zeigt das schon heute im Posteingang (MarkdownView) und als Mitteilung im Kanal „Berichte“.
- App-Seite dazu nur: siehe 3.

## 1. Homescreen-Widget „Kiro“
- Größen 2×1 (Standard) bis 4×2, skalierbar. Inhalt: Drachen-Icon, Knopf **„Reden“** (öffnet Gesprächsmodus mit Kontakt Kiro, gleicher Intent wie die Kachel), Knopf **„Schreiben“** (öffnet Kiro-Chat mit Tastatur). Ab 3 Spalten zusätzlich Zeile „N neue Mitteilungen“ (Tippen → Posteingang).
- **Nie Inhalte im Widget** (keine Titel, keine Texte) – nur die Anzahl. App-Sperre gilt bei jedem Öffnen.
- Umsetzung frei (RemoteViews oder Glance); keine neuen Berechtigungen. Zähler aktualisieren, wenn der Posteingang sich ändert (kein Polling-Timer).
- Widget-Vorschaubild für die Auswahlliste.

## 2. Offline-Warteschlange
- Ist keine Verbindung zum Gateway da (kein Netz, Tailscale aus, Server weg), wird eine geschriebene Nachricht – inkl. Anhängen und geteilten Inhalten aus `ShareActivity` – **nicht verworfen**, sondern lokal eingereiht.
- Blase mit Status „⏳ wartet auf Verbindung“; Langdruck: **Jetzt senden / Bearbeiten / Verwerfen**.
- Sobald die Verbindung wieder da ist (`NetworkWatcher`/Verbindungsstatus), automatisch in Reihenfolge pro Gespräch senden; ein Fehler stoppt die Reihe dieses Gesprächs (kein Überholen), Retry mit Backoff.
- **Älter als 12 h:** nicht automatisch senden, sondern Blase „Noch senden?“ mit Senden/Verwerfen.
- Slash-Befehle werden **nicht** eingereiht (Hinweis „Befehle gehen nur online“); `/new` lokal wie bisher.
- Persistenz: app-privat, **verschlüsselt** (bestehendes `SecureBox`-Muster); geteilte Dateien vorher ins app-private Verzeichnis kopieren (URI-Rechte verfallen). Abmelden löscht die Warteschlange mit.
- Kein doppeltes Senden: jede Nachricht bekommt eine lokale ID; nach erfolgreichem Senden sofort aus der Warteschlange.
- Benachrichtigung „N Nachrichten gesendet“ nur, wenn die App beim Senden im Hintergrund war; Sperrbildschirm ohne Inhalt.

## 3. Kleinigkeit Posteingang
- Mitteilungen mit Tag `bericht` bekommen ein kleines Bericht-Symbol und sind im Posteingang per Filter-Chip „Berichte“ filterbar. Sonst keine Änderung (Format aus 0.3 bleibt).

## Nicht dabei
Nachtmodus, Rückkanal Handy→Server (Günther: nicht gewünscht). Gesprächsmodus bei aus­geschaltetem Bildschirm und „Hey Kiro“ → SPEC-0.6.

## Tests / Abnahme
- Unit-Tests: Warteschlange (Reihenfolge, Stopp bei Fehler, 12-h-Grenze, keine Slash-Befehle, kein Doppelsenden nach Neustart, Abmelden leert), Widget-Zählerlogik (keine Inhalte), Bericht-Filter.
- Gate grün, `LoginFlowTest` grün, kein Netzwerk-I/O am Main-Thread, keine neuen Berechtigungen (`aapt2 dump permissions` unverändert ggü. 0.4.1).
- Liste „nur am Gerät prüfbar“ (Widget-Optik/Launcher, echtes Offline→Online).
