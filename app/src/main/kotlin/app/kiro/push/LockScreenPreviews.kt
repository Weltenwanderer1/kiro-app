package app.kiro.push

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import app.kiro.R
import app.kiro.data.Settings
import app.kiro.i18n.Lang
import org.json.JSONArray

/**
 * Owns lock-screen eligibility of content, never reads or deletes an inbox or conversation.
 *
 * Android only queues what notify() hands over: until its worker has run, the notification is in no list an app can ask for. So a
 * revocation cannot rely on [NotificationManager.getActiveNotifications]; it withdraws every preview this app ever handed over and
 * still remembers. cancel() goes through the same first-in-first-out queue as notify() and drops the posted as well as the queued copy
 * of its tag and id, so whatever was handed over before it cannot appear after it, however late the worker is.
 */
object LockScreenPreviews {
    private const val EXTRA_PREVIEW_ALLOWED = "app.kiro.notification.PREVIEW_ALLOWED"
    private const val LEDGER = "kiro_notification_previews"
    private const val KEY_HANDED_OVER = "handed_over"

    /** Android itself holds at most 50 notifications of one app. */
    private const val REMEMBERED = 100
    private val protectedChannels = setOf(PushChannels.REPORTS, PushChannels.IMPORTANT, PushChannels.REPLIES, PushChannels.ACTIONS)
    private val postingLock = Any()

    private data class Key(val tag: String?, val id: Int)

    /** The newest content per notification, also if Android has not shown it yet: the redacted copy must not fall back to an older text. */
    private val newest = LinkedHashMap<Key, Notification>()

    fun enabled(context: Context): Boolean = Settings.devicePrefs(context)
        .getBoolean(Settings.KEY_LOCK_SCREEN_MESSAGE_PREVIEWS, false)

    /** Serialize revocation with every content post, including ntfy arrivals on the background IO scope. */
    @SuppressLint("ApplySharedPref") // The choice must survive the process ending right after the tap.
    fun setEnabled(context: Context, enabled: Boolean) = synchronized(postingLock) {
        Settings.devicePrefs(context).edit().putBoolean(Settings.KEY_LOCK_SCREEN_MESSAGE_PREVIEWS, enabled).commit()
        if (!enabled) withdraw(context, keepPreviews = false)
    }

    /** Builds against the current setting and remembers a preview before Android gets it, so a later revocation always knows it. */
    internal fun handOver(context: Context, tag: String?, id: Int, build: () -> Notification, post: (Notification) -> Unit) =
        synchronized(postingLock) {
            val n = build()
            val key = Key(tag, id)
            newest.remove(key)
            newest[key] = n
            if (newest.size > REMEMBERED) newest.remove(newest.keys.first())
            val before = ledger(context)
            val after = (before - key).let { if (isPreview(n)) (it + key).takeLast(REMEMBERED) else it }
            if (after != before) saveLedger(context, after)
            post(n)
        }

    /** After upgrading, old PRIVATE notifications may still have lock-screen eligibility without opt-in. Also finishes an interrupted revocation. */
    internal fun protectPreviouslyPosted(context: Context) = synchronized(postingLock) {
        withdraw(context, keepPreviews = enabled(context))
    }

    internal fun applyToContent(context: Context, builder: NotificationCompat.Builder, channel: String) {
        NotificationFactory.hideOnLockScreen(builder, context, channel, headline(channel))
        if (enabled(context)) {
            // PRIVATE permits the original only if Android allows sensitive content. Its public copy is always redacted.
            builder.setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            builder.extras.putBoolean(EXTRA_PREVIEW_ALLOWED, true)
        }
    }

    private fun headline(channel: String) = if (channel == PushChannels.REPLIES) {
        Lang.s(R.string.car_public_new_message)
    } else NotificationFactory.PUBLIC_TEXT_KIRO

    private fun isPreview(n: Notification) = n.visibility == Notification.VISIBILITY_PRIVATE

    private fun withdraw(context: Context, keepPreviews: Boolean) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val shown = runCatching { manager.activeNotifications }.getOrNull().orEmpty().associate { Key(it.tag, it.id) to it.notification }
        val readable = shown.filterValues { n ->
            n.channelId in protectedChannels && isPreview(n) && !(keepPreviews && n.extras?.getBoolean(EXTRA_PREVIEW_ALLOWED) == true)
        }.keys
        val keys = if (keepPreviews) readable else readable + ledger(context) + newest.filterValues(::isPreview).keys
        for (key in keys) {
            // Cancel first, never only overwrite: Android may silently drop an update of an existing notification (rate limit).
            runCatching { manager.cancel(key.tag, key.id) }
            // What is not on show was dismissed long ago or is still on its way. It must not come back; the inbox and chat have it.
            val old = shown[key] ?: continue
            repost(context, manager, key, newest[key] ?: old)
        }
        if (!keepPreviews) {
            newest.clear()
            saveLedger(context, emptyList())
        }
    }

    /** Same id/tag, content intent, timestamp and Auto actions, but secret and without a second alert. */
    @SuppressLint("MissingPermission", "NotificationPermission") // Without the permission nothing is shown, and that is fine here.
    private fun repost(context: Context, manager: NotificationManager, key: Key, original: Notification) {
        runCatching {
            val secret = Notification.Builder.recoverBuilder(context, original.clone())
                .setVisibility(Notification.VISIBILITY_SECRET)
                .setOnlyAlertOnce(true)
                // After the cancel this counts as new. A group of its own whose (absent) summary would alert is the platform's way to stay silent.
                .setGroup("quiet:${key.id}:${key.tag.orEmpty()}")
                .setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)
                .build()
            secret.extras.remove(EXTRA_PREVIEW_ALLOWED)
            manager.notify(key.tag, key.id, secret)
        }
    }

    @androidx.annotation.VisibleForTesting internal fun forgetMemoryForTest() = synchronized(postingLock) { newest.clear() }

    // Tags and ids only, never content. Needed when the process ends between the hand-over and the revocation.
    private fun ledgerPrefs(context: Context) = context.getSharedPreferences(LEDGER, Context.MODE_PRIVATE)

    private fun ledger(context: Context): List<Key> = runCatching {
        val rows = JSONArray(ledgerPrefs(context).getString(KEY_HANDED_OVER, null) ?: return emptyList())
        (0 until rows.length()).map { i -> rows.getJSONArray(i).let { Key(if (it.isNull(1)) null else it.getString(1), it.getInt(0)) } }
    }.getOrDefault(emptyList())

    @SuppressLint("ApplySharedPref") // Written before notify(), so the entry can never be missing for something Android already has.
    private fun saveLedger(context: Context, keys: List<Key>) {
        val prefs = ledgerPrefs(context)
        if (keys.isEmpty()) {
            if (prefs.contains(KEY_HANDED_OVER)) prefs.edit().remove(KEY_HANDED_OVER).commit()
            return
        }
        val rows = JSONArray()
        for (k in keys) rows.put(JSONArray().put(k.id).put(k.tag ?: org.json.JSONObject.NULL))
        prefs.edit().putString(KEY_HANDED_OVER, rows.toString()).commit()
    }
}
