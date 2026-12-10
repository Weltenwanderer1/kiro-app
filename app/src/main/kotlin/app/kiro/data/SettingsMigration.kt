package app.kiro.data

import android.content.SharedPreferences
import app.kiro.i18n.Lang
import app.kiro.push.NtfyEndpoint

/**
 * 0.10 first start: nothing may change for an install that existed before.
 *
 * Until 0.9.12 a few things were never written down because they had a built-in default: push on, the ntfy
 * port and topics, and the three agents. (The server address is not among them: every sign-in has stored it since the first version, and no
 * server address is built into the app, so there is nothing to write down for it.) From 0.10 on the defaults are those of a fresh install (no server, push off, every agent of the
 * server). So the first start of 0.10 writes the old defaults into the preferences of an install that already existed, once;
 * after that the stored values are the truth and the code never guesses again.
 *
 * "An install that existed" is: the settings file holds something other than the language layer's own keys (which the app
 * writes before anything else, on every start), or the sign-in cookie file is not empty. A fresh install has neither.
 */
object SettingsMigration {
    const val KEY_SCHEMA = "settings_schema"
    const val SCHEMA = 1

    /** Keys the app writes by itself on every first start; they say nothing about an earlier install. */
    private val OWN_KEYS = setOf(KEY_SCHEMA, Lang.KEY_LANGUAGE, "app_language_migrated", "app_language_mirrored")

    /** The agents of an install before 0.10, in their order (see [app.kiro.AgentDirectory.LEGACY_PROFILES]). */
    const val LEGACY_AGENTS = "default,willie,batman"

    fun run(prefs: SharedPreferences, hadSession: Boolean) {
        if (prefs.getInt(KEY_SCHEMA, 0) >= SCHEMA) return
        val existed = hadSession || prefs.all.keys.any { it !in OWN_KEYS }
        val e = prefs.edit()
        if (existed) {
            // What the old defaults gave, written down. A value that is stored already is never touched.
            if (!prefs.contains("push_enabled")) e.putBoolean("push_enabled", true)
            if (!prefs.contains("push_topic")) e.putString("push_topic", NtfyEndpoint.TOPIC)
            if (!prefs.contains("push_action_topic")) e.putString("push_action_topic", NtfyEndpoint.ACTION_TOPIC)
            // The ntfy URL stays empty: "the gateway's host with the port" is exactly what the old code did. The port is stored as it was.
            if (!prefs.contains("agents_all")) e.putBoolean("agents_all", false)
        } else {
            e.putBoolean("push_enabled", false)
            e.putBoolean("agents_all", true)
        }
        e.putInt(KEY_SCHEMA, SCHEMA).apply()
    }
}
