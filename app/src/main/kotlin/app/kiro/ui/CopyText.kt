package app.kiro.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import app.kiro.R

/**
 * 0.12: text of a message can be selected and copied with the normal Android handles ("Kopieren"). The clipboard is only ever
 * written from a user action (a menu item), never by the app on its own.
 */
object CopyText {
    /** Puts [text] on the clipboard. Android 13+ shows its own "copied" confirmation; older versions get a short toast. */
    fun toClipboard(context: Context, text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText("Kiro", text))
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) Toast.makeText(context, R.string.bubble_copied, Toast.LENGTH_SHORT).show()
    }
}

/** Tool calls and system notes stay outside of this; message text goes inside, so a part of it can be selected. */
@Composable
fun SelectableText(onFill: Boolean = false, content: @Composable () -> Unit) {
    // On the blue bubble the app's accent would vanish: white handles and a light veil instead.
    val colors = if (onFill) TextSelectionColors(handleColor = KiroColors.OnUser, backgroundColor = KiroColors.OnUser.copy(alpha = 0.35f)) else null
    if (colors == null) SelectionContainer(content = content)
    else CompositionLocalProvider(LocalTextSelectionColors provides colors) { SelectionContainer(content = content) }
}

