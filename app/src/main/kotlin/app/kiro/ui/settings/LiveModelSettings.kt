package app.kiro.ui.settings

import app.kiro.i18n.text
import app.kiro.ui.KiroColors
import app.kiro.ui.KiroDivider
import app.kiro.ui.PrimaryButton
import app.kiro.ui.SecondaryButton
import app.kiro.ui.ModelSheetContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.kiro.Contacts
import app.kiro.R
import app.kiro.protocol.CatalogState
import app.kiro.protocol.LiveModel
import app.kiro.protocol.LiveModelChoice
import app.kiro.protocol.ModelNames
import app.kiro.protocol.ModelOption
import app.kiro.protocol.ModelSelection

/** Everything the "Modell für Live-Gespräche" row of the settings shows and does (0.9). The model list is the one the server reports. */
data class LiveModelSettingsUi(
    val catalogState: CatalogState,
    val choice: LiveModelChoice,
    val onPickModel: (ModelOption) -> Unit,
    val onPickEffort: (String) -> Unit,
    val onRefresh: () -> Unit,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LiveModelSettings(l: LiveModelSettingsUi) {
    var sheet by remember { mutableStateOf(false) }
    val resolved = LiveModel.resolve(l.catalogState.catalog, l.choice)
    Text(stringResource(R.string.ui_live_title))
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button, onClickLabel = stringResource(R.string.ui_live_model_change)) { sheet = true },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.ui_live_model_title), style = MaterialTheme.typography.bodyMedium)
            Text(LiveModel.summary(l.catalogState.catalog, l.choice).text(), color = KiroColors.TextSoft, style = MaterialTheme.typography.labelMedium)
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = KiroColors.TextSoft)
    }
    Text(
        stringResource(R.string.ui_live_model_note),
        color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium,
    )
    resolved.notice?.let { Text(it.text(), color = KiroColors.Warn, style = MaterialTheme.typography.labelMedium) }

    if (sheet) {
        LaunchedEffect(Unit) { l.onRefresh() }
        ModalBottomSheet(
            onDismissRequest = { sheet = false },
            containerColor = KiroColors.Ground,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            ModelSheetContent(
                contact = Contacts.all.first(), catalogState = l.catalogState,
                selection = ModelSelection(model = resolved.option?.id, provider = resolved.option?.provider, effort = resolved.effort),
                pendingNote = false, onPickModel = l.onPickModel, onPickEffort = l.onPickEffort, onRetry = l.onRefresh,
                title = stringResource(R.string.ui_live_model_title),
                hint = stringResource(R.string.ui_live_model_hint),
                defaultLabel = stringResource(R.string.ui_live_model_default),
                efforts = ModelNames.liveEfforts,
            )
        }
    }
}
