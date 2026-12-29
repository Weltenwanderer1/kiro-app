package app.kiro.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kiro.AppContainer
import app.kiro.BuildConfig
import app.kiro.R
import app.kiro.i18n.Lang
import app.kiro.update.UpdateInfo
import app.kiro.update.UpdateState

/** Shared by setup and the signed-in, unlocked screen. Retains the exact offer until an action is accepted. */
@Composable
fun AppUpdatePanel(container: AppContainer, showPrompts: Boolean, snackbar: SnackbarHostState, showAutoSwitch: Boolean = true): UpdateUi {
    val updates = container.updates
    val state by updates.state.collectAsStateWithLifecycle()
    val lastCheck by updates.lastCheckAtMs.collectAsStateWithLifecycle()
    val refused by updates.refusedCode.collectAsStateWithLifecycle()
    var autoInstall by remember { mutableStateOf(container.settings.autoInstall) }
    var dismissed by remember { mutableStateOf<UpdateInfo?>(null) }
    var confirmWake by remember { mutableStateOf<UpdateInfo?>(null) }

    val offered = when (val s = state) {
        is UpdateState.Available -> s.info
        is UpdateState.Ready -> s.info
        else -> null
    }
    fun accept(info: UpdateInfo) {
        if (updates.downloadAndInstall(info)) dismissed = info
    }
    fun request(info: UpdateInfo) {
        if (container.updateNeedsWakeWarning()) confirmWake = info else accept(info)
    }

    if (showPrompts && confirmWake == null && offered != null && dismissed != offered &&
        (!autoInstall || refused == offered.versionCode || !updates.handledQuietly(offered))) {
        UpdateDialog(offered, BuildConfig.VERSION_NAME, onInstall = { request(offered) }, onLater = { dismissed = offered }, loaded = state is UpdateState.Ready)
    }
    confirmWake?.let { info ->
        AlertDialog(
            onDismissRequest = { confirmWake = null },
            title = { Text(stringResource(R.string.update_new_version, info.versionName)) },
            text = { Text(stringResource(R.string.update_wake_confirm)) },
            confirmButton = {
                TextButton(onClick = { confirmWake = null; accept(info) }) { Text(stringResource(R.string.update_wake_continue)) }
            },
            dismissButton = { TextButton(onClick = { confirmWake = null }) { Text(stringResource(R.string.ui_cancel)) } },
        )
    }

    val quietly = (state as? UpdateState.Downloading)?.quiet == true || (state as? UpdateState.Verifying)?.quiet == true
    if (showPrompts && !quietly && (state is UpdateState.Downloading || state is UpdateState.Verifying)) {
        UpdateProgressDialog(state, onCancel = updates::cancel)
    }
    LaunchedEffect(updates) {
        if (updates.takeQuietlyUpdated()) snackbar.showSnackbar(Lang.s(R.string.update_auto_done, BuildConfig.VERSION_NAME))
    }
    LaunchedEffect(state, showPrompts) {
        if (showPrompts) (state as? UpdateState.Failed)?.let { snackbar.showSnackbar(it.message) }
    }

    return UpdateUi(
        installed = BuildConfig.VERSION_NAME, state = state, lastCheckAtMs = lastCheck,
        onCheck = { dismissed = null; updates.checkNow() },
        onInstall = { (offered ?: (state as? UpdateState.Failed)?.info)?.let(::request) },
        onCancel = updates::cancel, autoInstall = autoInstall,
        onAutoInstall = if (showAutoSwitch) { on -> autoInstall = on; container.setAutoAppUpdates(on) } else null,
    )
}
