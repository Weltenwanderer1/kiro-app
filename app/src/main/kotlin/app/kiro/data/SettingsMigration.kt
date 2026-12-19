package app.kiro.data

import android.content.SharedPreferences
import app.kiro.i18n.Lang
import app.kiro.protocol.ChatOffer
import app.kiro.push.NtfyEndpoint

/**
 * First start of a new version on an install that existed before: nothing may change for it.
 *
 * Schema 1 (0.10): until 0.9.12 a few things were never written down because they had a built-in default: push on, the ntfy
 * port and topics, and the three agents. (The server address is not among them: every sign-in has stored it since the first version, and no
 * server address is built into the app, so there is nothing to write down for it.) From 0.10 on the defaults are those of a fresh install (no server, push off, every agent of the
 * server). So the first start of 0.10 writes the old defaults into the preferences of an install that already existed, once;
 * after that the stored values are the truth and the code never guesses again.
 *
 * Schema 2 (0.11): several servers. The one server of an earlier install becomes server "1" ([ServerIds.FIRST]), the active one. It
 * keeps the storage names it always had (see [ServerIds.name]), so no cookie, queue, inbox, schedule or push state is moved or copied. What
 * is written down: the list of servers, a label, the phone-actions switch (it was on unless the owner had switched it off; for a
 * new server it is off) and "updates from this server" (the owner's own update source was used before, so it stays).
 *
 * Schema 3 (0.13): the chat offers every authenticated provider of a server ("Offer in chat"), not only the old allow-list. Every
 * server that is set up at this moment existed before the update: it is marked "pending", and its first model catalogue decides
 * (an allow-listed provider is signed in: exactly the old allow-list stays; none is: every provider). Servers added later and fresh
 * installs have no mark and offer every authenticated provider.
 *
 * "An install that existed" is: the settings file holds something other than the language layer's own keys (which the app
 * writes before anything else, on every start), or the sign-in cookie file is not empty. A fresh install has neither.
 */
object SettingsMigration {
    const val KEY_SCHEMA = "settings_schema"
    const val SCHEMA = 3

    /** Keys the app writes by itself on every first start; they say nothing about an earlier install. */
    private val OWN_KEYS = setOf(KEY_SCHEMA, Lang.KEY_LANGUAGE, "app_language_migrated", "app_language_mirrored")

    /** The agents of an install before 0.10, in their order (see [app.kiro.AgentDirectory.LEGACY_PROFILES]). */
    const val LEGACY_AGENTS = "default,willie,batman"

    fun run(prefs: SharedPreferences, hadSession: Boolean) {
        val schema = prefs.getInt(KEY_SCHEMA, 0)
        if (schema >= SCHEMA) return
        if (schema < 1) toSchema1(prefs, hadSession)
        if (schema < 2) toSchema2(prefs)
        toSchema3(prefs)
    }

    private fun toSchema3(prefs: SharedPreferences) {
        val e = prefs.edit()
        val ids = prefs.getString(Settings.KEY_SERVER_IDS, null)?.split(',')?.filter { ServerIds.valid(it) }.orEmpty()
        for (id in ids) {
            val key = ServerIds.key(ChatOffer.KEY, id)
            if (!prefs.contains(key)) e.putString(key, ChatOffer(ChatOffer.Base.PENDING).encode())
        }
        e.putInt(KEY_SCHEMA, SCHEMA).apply()
    }

    private fun toSchema1(prefs: SharedPreferences, hadSession: Boolean) {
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
        e.putInt(KEY_SCHEMA, 1).apply()
    }

    private fun toSchema2(prefs: SharedPreferences) {
        val e = prefs.edit()
        val url = prefs.getString("server_url", null)
        if (!url.isNullOrBlank() && !prefs.contains(Settings.KEY_SERVER_IDS)) {
            e.putString(Settings.KEY_SERVER_IDS, ServerIds.FIRST)
            e.putString(Settings.KEY_ACTIVE, ServerIds.FIRST)
            e.putInt(Settings.KEY_SEQ, 1)
            if (!prefs.contains("actions_enabled")) e.putBoolean("actions_enabled", true) // the 0.10 default; a stored choice stays
            if (!prefs.contains(Settings.KEY_UPDATES)) e.putString(Settings.KEY_UPDATES, ServerIds.FIRST)
        }
        e.putInt(KEY_SCHEMA, 2).apply()
    }
}
