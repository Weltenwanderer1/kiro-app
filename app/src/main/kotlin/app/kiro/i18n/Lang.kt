package app.kiro.i18n

import android.app.LocaleManager
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import androidx.annotation.PluralsRes
import androidx.annotation.RequiresApi
import androidx.annotation.StringRes
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/** The phone's per-app language setting (Android 13+): read and written through [LocaleManager]. A seam for tests. */
interface SystemLocales {
    /** The language the system holds for this app; [AppLanguage.SYSTEM] when none is set. */
    fun get(): AppLanguage

    fun set(language: AppLanguage)
}

/**
 * Only created on Android 13+ ([Lang.init] checks the version), so [LocaleManager] (API 33) is never loaded on Android 12/12L; there the
 * stored in-app choice ([Lang.KEY_LANGUAGE], applied by [Lang.wrap]) is the only language setting.
 */
@RequiresApi(33)
private class AndroidSystemLocales(context: Context) : SystemLocales {
    private val manager: LocaleManager? = context.getSystemService(LocaleManager::class.java)

    override fun get(): AppLanguage {
        val list = manager?.applicationLocales ?: return AppLanguage.SYSTEM
        if (list.isEmpty) return AppLanguage.SYSTEM
        return AppLanguage.ofTag(list[0].toLanguageTag()) ?: AppLanguage.SYSTEM
    }

    override fun set(language: AppLanguage) {
        manager?.applicationLocales = language.tag?.let { LocaleList.forLanguageTags(it) } ?: LocaleList.getEmptyLocaleList()
    }
}

/**
 * The language layer of the app (0.9.12): which [AppLanguage] is active, and the one way to get a localized text outside of a
 * composable ([s], [n]). Inside a composable `stringResource` does the same, because every activity wraps its context with [wrap].
 *
 * How the language reaches the resources:
 * - The choice is stored in the settings file (`app_language`). On Android 13+ it is mirrored into the system's per-app language
 *   ([SystemLocales]), so it shows up in the phone's own per-app language settings, and a change made there is taken over.
 * - On every Android version (minSdk is 31, so 12 as well) [context] / [wrap] build a configuration context with the chosen
 *   locale. [AppLanguage.SYSTEM] changes nothing: the resources resolve against the phone's language and fall back to English
 *   (`res/values`) for a language the app does not have.
 * - What the system itself reads (app label, launcher shortcut labels, widget picker text) follows the system / per-app language only.
 */
object Lang {
    const val KEY_LANGUAGE = "app_language"
    private const val KEY_MIGRATED = "app_language_migrated"
    private const val KEY_MIRRORED = "app_language_mirrored"
    private const val PREFS_NAME = "kiro_settings"

    @Volatile private var appContext: Context? = null
    @Volatile private var prefs: SharedPreferences? = null
    @Volatile var current: AppLanguage = AppLanguage.SYSTEM
        private set
    private val cache = java.util.concurrent.ConcurrentHashMap<String, Context>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    /** Android 13+ per-app language; null below. Replaced in tests. */
    internal var systemLocales: SystemLocales? = null

    /**
     * Called first thing in `Application.onCreate` (also in the `:crash` process). Runs the one-time migration, loads the choice
     * and, on Android 13+, reconciles it with the system's per-app language.
     *
     * [updatedInstall] says that this install existed before (an update, not a fresh install); null = ask the package manager.
     */
    fun init(app: Context, updatedInstall: Boolean? = null, system: SystemLocales? = null) {
        val ctx = app.applicationContext ?: app
        appContext = ctx
        val p = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs = p
        systemLocales = system ?: if (Build.VERSION.SDK_INT >= 33) AndroidSystemLocales(ctx) else null
        migrate(p, updatedInstall ?: isUpdate(ctx))
        current = AppLanguage.of(p.getString(KEY_LANGUAGE, null))
        syncWithSystem()
        cache.clear()
    }

    /**
     * 0.9.12: installs that existed before the language setting (an update from 0.9.11 or older) stay German, so nothing changes
     * for them; fresh installs follow the phone. Runs once; a stored choice is never overwritten.
     */
    internal fun migrate(p: SharedPreferences, updatedInstall: Boolean) {
        if (p.contains(KEY_LANGUAGE) || p.getBoolean(KEY_MIGRATED, false)) return
        p.edit().putString(KEY_LANGUAGE, initialLanguage(prefsWereEmpty = p.all.isEmpty(), updatedInstall = updatedInstall).code)
            .putBoolean(KEY_MIGRATED, true).apply()
    }

    /** The language of an install that has no stored choice yet. */
    fun initialLanguage(prefsWereEmpty: Boolean, updatedInstall: Boolean): AppLanguage =
        if (updatedInstall || !prefsWereEmpty) AppLanguage.GERMAN else AppLanguage.SYSTEM

    private fun isUpdate(ctx: Context): Boolean = try {
        val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        info.lastUpdateTime > info.firstInstallTime
    } catch (e: Exception) {
        false
    }

    /**
     * Android 13+: the system keeps the per-app language too. What we mirrored last tells a change made in the phone's settings
     * (system differs from the mirror) from a first start on this Android version (nothing mirrored yet: push our choice).
     */
    private fun syncWithSystem() {
        val sys = systemLocales ?: return
        val p = prefs ?: return
        try {
            val mirrored = p.getString(KEY_MIRRORED, null)
            val now = sys.get()
            if (mirrored == null) {
                if (now != current) sys.set(current)
            } else if (now.code != mirrored) {
                current = now
                p.edit().putString(KEY_LANGUAGE, now.code).apply()
                cache.clear()
            }
            p.edit().putString(KEY_MIRRORED, current.code).apply()
        } catch (e: Exception) {
            // A failing LocaleManager must never keep the app from starting; the stored choice still works.
        }
    }

    /** The user picked a language in the settings. The caller recreates the activity on Android 12 (the system does it on 13+). */
    fun set(language: AppLanguage) {
        val p = prefs ?: error("Lang.init was not called")
        p.edit().putString(KEY_LANGUAGE, language.code).putBoolean(KEY_MIGRATED, true).apply()
        current = language
        cache.clear()
        try {
            systemLocales?.set(language)
            p.edit().putString(KEY_MIRRORED, language.code).apply()
        } catch (e: Exception) {
            // The in-app choice is stored either way.
        }
        listeners.forEach { it() }
    }

    /** True when the system recreates the activities itself after [set] (Android 13+ per-app language). */
    val systemRecreates: Boolean get() = systemLocales != null

    /** Called after [set] (the notification channels, the widget, the shortcut: whatever caches a localized text). */
    fun addListener(l: () -> Unit) { listeners.add(l) }

    fun removeListener(l: () -> Unit) { listeners.remove(l) }

    /** A context whose resources use the active language. Application-wide, safe from any thread. */
    fun context(): Context {
        val base = appContext ?: error("Lang.init was not called")
        return localized(base, current)
    }

    /** [base] with the active language, for `attachBaseContext` of activities; [base] itself for [AppLanguage.SYSTEM]. */
    fun wrap(base: Context): Context {
        if (appContext == null) return base
        // A change made in the phone's per-app language settings recreates the activity: read it before wrapping.
        if (systemLocales != null) syncWithSystem()
        return localized(base, current)
    }

    private fun localized(base: Context, language: AppLanguage): Context {
        val locale = language.locale ?: return base
        val build = {
            val cfg = Configuration(base.resources.configuration)
            cfg.setLocale(locale)
            cfg.setLayoutDirection(locale)
            base.createConfigurationContext(cfg)
        }
        // Only the application context is worth caching; an activity context is wrapped afresh.
        return if (base === appContext) cache.getOrPut(locale.toLanguageTag()) { build() } else build()
    }

    /** The text of a string resource in the active language. */
    fun s(@StringRes id: Int, vararg args: Any?): String {
        val ctx = context()
        return ctx.getString(id, *resolveArgs(ctx, args))
    }

    /** A [app.kiro.protocol.UiText] among the format arguments becomes its words in the same language. */
    private fun resolveArgs(ctx: Context, args: Array<out Any?>): Array<Any?> =
        Array(args.size) { i -> (args[i] as? app.kiro.protocol.UiText)?.let { UiTexts.resolve(it, ctx) } ?: args[i] }

    /** The text of a plurals resource in the active language; [count] picks the form and is also the first format argument. */
    fun n(@PluralsRes id: Int, count: Int, vararg args: Any?): String =
        context().let { ctx -> ctx.resources.getQuantityString(id, count, count, *resolveArgs(ctx, args)) }

    /**
     * The language texts are really shown in: the chosen one, or for [AppLanguage.SYSTEM] the phone's first supported language,
     * else English. For things that depend on the language but are not resources (voice commands, date and number formats).
     */
    fun effective(): AppLanguage {
        if (current != AppLanguage.SYSTEM) return current
        val base = appContext ?: return AppLanguage.ENGLISH
        val list = base.resources.configuration.locales
        return AppLanguage.resolveSystem((0 until list.size()).map { list[it] })
    }

    /** The locale for dates and numbers: the chosen language, or the phone's locale when it is a supported language, else English. */
    fun locale(): Locale {
        current.locale?.let { return it }
        val base = appContext ?: return Locale.ENGLISH
        val list = base.resources.configuration.locales
        for (i in 0 until list.size()) if (AppLanguage.ofTag(list[i].toLanguageTag()) != null) return list[i]
        return Locale.ENGLISH
    }

    /** Test seam: forget everything (a new application in the next test). */
    internal fun reset() {
        appContext = null
        prefs = null
        current = AppLanguage.SYSTEM
        systemLocales = null
        cache.clear()
        listeners.clear()
    }
}
