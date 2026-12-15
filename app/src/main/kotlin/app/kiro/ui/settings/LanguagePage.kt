package app.kiro.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.kiro.R
import app.kiro.ui.KiroColors
import app.kiro.ui.KiroDivider
import app.kiro.ui.SecondaryButton
import app.kiro.i18n.AppLanguage
import app.kiro.i18n.Lang
import androidx.compose.ui.platform.LocalContext
import app.kiro.ui.findActivity

/**
 * 0.9.12 "App language": system default, English, Deutsch, Español - every name in its own language. The choice is stored by
 * [Lang.set]; Android 13+ recreates the activity itself (per-app language), below that we do it.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LanguageSetting() {
    val context = LocalContext.current
    var chosen by remember { mutableStateOf(Lang.current) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        AppLanguage.entries.forEach { language ->
            FilterChip(
                selected = chosen == language,
                onClick = {
                    if (language == Lang.current) return@FilterChip
                    Lang.set(language)
                    chosen = language
                    if (!Lang.systemRecreates) context.findActivity()?.recreate()
                },
                label = {
                    Text(
                        stringResource(languageNameRes(language)),
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                },
            )
        }
    }
}

fun languageNameRes(language: AppLanguage): Int = when (language) {
    AppLanguage.SYSTEM -> R.string.language_system
    AppLanguage.ENGLISH -> R.string.language_name_en
    AppLanguage.GERMAN -> R.string.language_name_de
    AppLanguage.SPANISH -> R.string.language_name_es
}
