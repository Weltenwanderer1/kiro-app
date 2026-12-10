package app.kiro

import app.kiro.i18n.Lang
import androidx.annotation.StringRes
import androidx.compose.ui.graphics.Color

/** The three agents the user talks to; each is a Hermes profile with its own history. */
data class Contact(val profile: String, val name: String, @StringRes val taglineRes: Int, val color: Color) {
    val initial: String get() = name.take(1)

    /** The short role line, in the chosen language (resolved when it is read). */
    val tagline: String get() = Lang.s(taglineRes)
}

object Contacts {
    val all = listOf(
        Contact("default", "Kiro", R.string.sys_contact_tagline_default, Color(0xFF1D9BF0)),
        Contact("willie", "Willie", R.string.sys_contact_tagline_willie, Color(0xFF00BA7C)),
        Contact("batman", "Batman", R.string.sys_contact_tagline_batman, Color(0xFFFFD400)),
    )

    /** Profile name from an Intent extra: null stays null (no request), anything unknown falls back to Kiro. */
    fun sanitize(profile: String?): String? =
        if (profile == null) null else all.firstOrNull { it.profile == profile }?.profile ?: all.first().profile

    fun byProfile(profile: String): Contact = all.firstOrNull { it.profile == profile } ?: all.first()
}
