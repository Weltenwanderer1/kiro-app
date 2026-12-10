# SPEC 0.9.12 – App language: English, German, Spanish

Request (Günther, 2026-12-10): a language setting that shows the whole app, including menus, dialogs and notifications, in English, German or Spanish.

## Scope
- **Setting** “App language” in Settings with the options *System default*, *English*, *Deutsch* and *Español*. Each option is labelled in its own language.
  - Implement it as a per-app locale: `LocaleManager` / `AppCompatDelegate.setApplicationLocales` plus `res/xml/locales_config.xml`, so it also appears in Android's per-app language settings on Android 13 and newer.
  - minSdk is 31, so check that 31 and 32 work too (`autoStoreLocales` or a stored pref applied at startup).
  - Switching takes effect immediately (activity recreate), without restarting the app.
- **Migration:** existing installs (upgrading from ≤ 0.9.11) get *Deutsch* set explicitly, so nothing changes for Günther. Fresh installs use *System default*. Unsupported system languages fall back to English.
- **Resources:**
  - Every user-visible string moves from Kotlin literals into `res/values/strings.xml` (English, the default), `values-de/` (German, the current texts unchanged) and `values-es/` (Spanish).
  - Use plurals and format arguments where numbers or names appear.
  - This covers screens, menus, dialogs, snackbars, slash command descriptions, the settings, the lock screen, the updater, the crash screen, the Quick Settings tile, the widget, Android Auto texts, notification channel names and all notification texts, including the fixed voice status texts from 0.9.9 and 0.9.10.
- **`protocol` module** (pure Kotlin, no Android resources): it must not produce finished German UI sentences any more. It returns typed results (enums or sealed classes with values, e.g. `CompressResult`) that the app formats with resources. Wire formats and server requests stay unchanged.
- **Voice:**
  - The voice end commands (`VoiceCommands`) get English and Spanish equivalents, following the same rules: whole-utterance match, filler words, and a negative list such as “stop the timer” / “parar el temporizador”, which goes to the agent instead of ending the conversation.
  - The language of the active app locale and German are always both accepted.
  - The Android speech recognizer fallback uses the app language. Parakeet and Whisper are multilingual, so pass the language hint where the API allows it.
- **Not in scope:**
  - Texts written by the agents or the server (answers, reports, push messages from server scripts) stay as the server sends them.
  - The TTS voice is server configuration.
  - The “Hey Kiro” keyword stays the same.

## Rules
- No new permissions, no network calls on the main thread, and no change to what is shown on the lock screen.
- German texts must stay word-for-word identical. Spanish uses neutral, informal *tú*; English is short and plain.
- The X design and the existing layouts stay. Check that longer English or Spanish texts don't overflow buttons and bars (ellipsis or wrapping, no clipping).

## Tests
- Resource completeness: every key in `values/` exists in `values-de/` and `values-es/` and vice versa, with matching format placeholders.
- A source check that fails on new hard-coded user-visible literals in `Text(...)`, `contentDescription`, `setContentTitle` / `setContentText` and the snackbar calls in `app/src/main`. Document an allowlist for brand names and technical strings.
- Migration: preferences from 0.9.11 lead to German. A fresh install with a Spanish system locale leads to Spanish, and a French one to English.
- Voice end commands: positive and negative examples for EN and ES.
- The existing tests stay green. Update assertions that compare German texts so they use the resource or run with the German locale.

Version 0.9.12 / 912.
