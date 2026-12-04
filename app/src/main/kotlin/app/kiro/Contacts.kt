package app.kiro

import androidx.compose.ui.graphics.Color

/** The three people Günther talks to; each is a Hermes profile with its own history. */
data class Contact(val profile: String, val name: String, val tagline: String, val color: Color) {
    val initial: String get() = name.take(1)
}

object Contacts {
    val all = listOf(
        Contact("default", "Kiro", "Assistent", Color(0xFFF97316)),
        Contact("willie", "Willie", "Willhaben", Color(0xFF14B8A6)),
        Contact("batman", "Batman", "Fitness", Color(0xFFFACC15)),
    )

    /** Profile name from an Intent extra: null stays null (no request), anything unknown falls back to Kiro. */
    fun sanitize(profile: String?): String? =
        if (profile == null) null else all.firstOrNull { it.profile == profile }?.profile ?: all.first().profile

    fun byProfile(profile: String): Contact = all.firstOrNull { it.profile == profile } ?: all.first()
}
