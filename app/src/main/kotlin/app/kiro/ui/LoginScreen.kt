package app.kiro.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.WindowManager
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import app.kiro.LoginFailure
import app.kiro.R
import app.kiro.i18n.Lang
import app.kiro.i18n.text
import app.kiro.net.Tailscale
import app.kiro.protocol.ServerCheck
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/** What the "Test connection" says, as a sentence in the chosen language; [ok] colours it. Pure, so a test can read every case. */
data class CheckLine(val text: String, val ok: Boolean, val vpnRequired: Boolean = false)

object SetupText {
    fun line(c: ServerCheck): CheckLine = when (c) {
        ServerCheck.Ok -> CheckLine(Lang.s(R.string.setup_check_ok), ok = true)
        ServerCheck.FoundNoLogin -> CheckLine(Lang.s(R.string.setup_check_found), ok = true)
        is ServerCheck.Unreachable -> CheckLine(
            if (c.cleartextRefused || c.vpnRequired) c.text.text() else Lang.s(R.string.setup_err_unreachable),
            ok = false, vpnRequired = c.vpnRequired,
        )
        ServerCheck.NotHermes -> CheckLine(Lang.s(R.string.setup_err_not_hermes), ok = false)
        ServerCheck.TooOld -> CheckLine(Lang.s(R.string.setup_err_too_old), ok = false)
        ServerCheck.NoPasswordLogin -> CheckLine(Lang.s(R.string.setup_err_no_password), ok = false)
        is ServerCheck.BadLogin -> CheckLine(c.text.text(), ok = false)
        is ServerCheck.Failed -> CheckLine(c.text.text(), ok = false)
    }
}

/**
 * Server, user, password. The password is held only in this composable's memory and never saved. With [setup] (no server stored yet:
 * a fresh install) the screen explains what Kiro needs and offers "Test connection" ([onTest]); the address field starts empty.
 */
@Composable
fun LoginScreen(
    initialServer: String,
    initialUser: String,
    notice: String?,
    setup: Boolean = false,
    onTest: (suspend (server: String, user: String, password: String) -> ServerCheck)? = null,
    /** 0.11: the screen adds another server (title, note and a way back) instead of signing in to the active one. */
    addMode: Boolean = false,
    onCancel: (() -> Unit)? = null,
    /** 0.11: the other servers, so a signed-out one can be left for another; empty when there is only one. */
    otherServers: List<app.kiro.data.ServerInfo> = emptyList(),
    onSwitch: (String) -> Unit = {},
    /** 0.11: the server is already set up (it only signed out): address and user stay as they are, only the password is typed. */
    lockIdentity: Boolean = false,
    /** With [lockIdentity]: another address or user is another server, set up through "Add server". */
    onAddServer: (() -> Unit)? = null,
    onAppUpdates: (() -> Unit)? = null,
    onLogin: suspend (server: String, user: String, password: String) -> LoginFailure?,
) {
    if (onCancel != null) androidx.activity.compose.BackHandler(onBack = onCancel)
    val context = LocalContext.current
    // No screenshots or recent-apps thumbnail of the login form (password field). Only here: chat screenshots stay possible.
    DisposableEffect(Unit) {
        val window = context.findActivity()?.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
    var server by rememberSaveable { mutableStateOf(initialServer) }
    var user by rememberSaveable { mutableStateOf(initialUser) }
    var password by remember { mutableStateOf("") }
    var error by remember { mutableStateOf(notice?.let { LoginFailure(it) }) }
    var busy by remember { mutableStateOf(false) }
    var checkLine by remember { mutableStateOf<CheckLine?>(null) }
    val scope = rememberCoroutineScope()

    fun test() {
        if (busy || onTest == null) return
        busy = true
        error = null
        checkLine = null
        scope.launch {
            val r = onTest(server, user, password)
            busy = false
            checkLine = SetupText.line(r)
        }
    }

    fun submit() {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            val result = onLogin(server, user, password)
            busy = false
            if (result != null) error = result else password = ""
        }
    }

    Column(
        Modifier.fillMaxSize().statusBarsPadding().imePadding().verticalScroll(rememberScrollState()).padding(28.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp, androidx.compose.ui.Alignment.CenterVertically),
    ) {
        Text("Kiro", style = MaterialTheme.typography.displayMedium, color = KiroColors.Accent)
        Text(stringResource(if (addMode) R.string.servers_add_title else if (setup) R.string.setup_title else R.string.login_intro), color = KiroColors.TextDim)
        if (addMode) Text(stringResource(R.string.servers_add_note), color = KiroColors.TextDim, style = MaterialTheme.typography.bodyMedium)
        if (setup) Text(stringResource(R.string.setup_help), color = KiroColors.TextDim, style = MaterialTheme.typography.bodyMedium)
        OutlinedTextField(
            value = server, onValueChange = { if (!lockIdentity) server = it }, readOnly = lockIdentity, label = { Text(stringResource(R.string.login_server)) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            placeholder = if (setup) ({ Text(stringResource(R.string.setup_server_example), color = KiroColors.TextDim) }) else null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
        )
        OutlinedTextField(
            value = user, onValueChange = { if (!lockIdentity) user = it }, readOnly = lockIdentity, label = { Text(stringResource(R.string.login_user)) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
        )
        if (lockIdentity) Text(stringResource(R.string.login_identity_locked), color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
        OutlinedTextField(
            value = password, onValueChange = { password = it }, label = { Text(stringResource(R.string.login_password)) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Go),
            keyboardActions = KeyboardActions(onGo = { submit() }),
        )
        error?.let { e ->
            Text(e.message, color = KiroColors.Danger)
            if (e.vpnRequired) SecondaryButton(onClick = { Tailscale.open(context) }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.login_open_tailscale)) }
        }
        checkLine?.let { c ->
            Text(c.text, color = if (c.ok) KiroColors.Accent else KiroColors.Danger)
            if (c.vpnRequired) SecondaryButton(onClick = { Tailscale.open(context) }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.login_open_tailscale)) }
        }
        if (onTest != null) SecondaryButton(onClick = ::test, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.setup_test)) }
        PrimaryButton(onClick = ::submit, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
            if (busy) CircularProgressIndicator(Modifier.padding(2.dp), strokeWidth = 2.dp, color = KiroColors.Ground) else Text(stringResource(R.string.login_submit))
        }
        if (lockIdentity && onAddServer != null) TextButton(onClick = onAddServer, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.servers_add)) }
        if (onCancel != null) TextButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.servers_cancel)) }
        otherServers.forEach { o ->
            TextButton(onClick = { onSwitch(o.id) }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.servers_switch_to, o.label)) }
        }
        if (onAppUpdates != null) TextButton(onClick = onAppUpdates, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.update_settings_title))
        }
        Text(
            stringResource(R.string.login_privacy),
            color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium,
        )
    }
}

internal tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
fun LockScreen(onUnlock: () -> Unit, hint: String?) {
    Column(Modifier.fillMaxSize().padding(32.dp), verticalArrangement = Arrangement.spacedBy(14.dp, androidx.compose.ui.Alignment.CenterVertically), horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
        Text("Kiro", style = MaterialTheme.typography.displayMedium, color = KiroColors.Accent)
        Text(stringResource(R.string.lock_locked), color = KiroColors.TextDim)
        hint?.let { Text(it, color = KiroColors.Danger, style = MaterialTheme.typography.labelMedium) }
        PrimaryButton(onClick = onUnlock) { Text(stringResource(R.string.lock_unlock)) }
    }
}
