# Kiro 0.16 — newest models first, updates that install themselves

## Newest models

- The model lists open on a **Newest** tab: of every model line a provider offers, only the newest version (Opus 5.6 hides Opus 5.5, 5, 4.8; Sonnet, Haiku and Fable each keep their own newest). The **All** tab shows everything the server reported, newest first, then the older ones. Same tabs in the chat, for live conversations and for an agent's default; the search in the settings always looks through everything.
- `model.options` carries no release dates, so the line and the version are read from the model id (`ModelLines`). Provider prefixes, dates, context sizes (`[1m]`, `-900k`) and speed or price variants (`-fast`, `:free`, `:batch`) do not make a line; words such as `pro`, `mini`, `flash` do. Different sizes of the same newest version (`gpt-oss:20b`, `gpt-oss:120b`) stay next to each other. An id that cannot be read is its own line and is never hidden.
- No hard-coded list of favourite models. A model that ships tomorrow appears without an app update.
- There is no age limit: a line whose newest version is old is still shown. Hiding by age would need dates from the server.
- The model a chat runs with now is always visible, also when it is an older one.
- The quick picker of an empty chat replaces an older recent or recommended model by the newest of its line. Nothing is switched in existing conversations and no agent default is changed.

## Automatic updates

- Switch "Install updates automatically" in Settings, Updates; on by default. Off = the behaviour up to 0.15 (a dialog asks).
- Check when the app starts and throttle subsequent checks when it returns to the foreground. An unreachable server does not show a message.
- On an unmetered network the file is loaded quietly. On mobile data nothing is loaded by itself; the button in the settings still works.
- The file goes through the unchanged chain (size, SHA-256, package, version, signing certificate) after the download and again right before the install; the bytes handed to Android are hashed once more while they are copied.
- Installing ends the app and Android does not reopen it. It is scheduled no sooner than two minutes after leaving the app; the installer does not submit the update while the app is on screen, in a live conversation or while a running answer is being watched. A platform job does it, so it also works when the process was ended meanwhile.
- `PackageInstaller` session with `USER_ACTION_NOT_REQUIRED`; new normal permission `UPDATE_PACKAGES_WITHOUT_USER_ACTION`. If Android wants a confirmation anyway, or the install fails, that version is not tried again by itself: the next start offers it with the usual dialog.
- After an update "Hey Kiro" cannot listen until the app was opened once (Android rule for the microphone). If it was switched on for the background, a notification says so.
- The next start says once which version is running now.

## Checks

Unit tests with the recorded catalogue and real id lists; manager tests for quiet download, metered network, switch off, refusal and restart; APK manifest inspection for the permission and the unexported receiver. Only on a device: the install without a question on One UI.
