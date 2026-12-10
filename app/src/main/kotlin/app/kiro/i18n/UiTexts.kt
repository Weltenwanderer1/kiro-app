package app.kiro.i18n

import android.content.Context
import app.kiro.protocol.UiText

/**
 * Turns the typed texts of the protocol module ([UiText]) into words in the active app language. The protocol module has no
 * resources; every [app.kiro.protocol.MsgId] has a string `p_<id>` in `values`, `values-de` and `values-es` ([resId]).
 */
object UiTexts {
    /** The words of [t] in the language of [context] (default: the active app language, see [Lang.context]). */
    fun resolve(t: UiText, context: Context? = null): String = when (t) {
        is UiText.Verbatim -> t.text // no resources needed: the text came from the server or the user
        is UiText.Joined -> t.parts.joinToString(t.separator) { resolve(it, context) }
        is UiText.Msg -> {
            val ctx = context ?: Lang.context()
            val args = t.args.map { a -> if (a is UiText) resolve(a, ctx) else a }.toTypedArray()
            ctx.getString(t.id.resId(), *args)
        }
    }
}

/** The words of this text in the active app language. */
fun UiText.text(): String = UiTexts.resolve(this)

/** [text] for a possibly absent value. */
fun UiText?.textOrNull(): String? = this?.text()
