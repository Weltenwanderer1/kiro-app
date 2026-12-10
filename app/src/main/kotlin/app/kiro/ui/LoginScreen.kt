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
import app.kiro.net.Tailscale
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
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

/** Server, user, password. The password is held only in this composable's memory and never saved. */
@Composable
fun LoginScreen(
    initialServer: String,
    initialUser: String,
    notice: String?,
    onLogin: suspend (server: String, user: String, password: String) -> LoginFailure?,
) {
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
    val scope = rememberCoroutineScope()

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
        Text(stringResource(R.string.login_intro), color = KiroColors.TextDim)
        OutlinedTextField(
            value = server, onValueChange = { server = it }, label = { Text(stringResource(R.string.login_server)) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
        )
        OutlinedTextField(
            value = user, onValueChange = { user = it }, label = { Text(stringResource(R.string.login_user)) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
        )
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
        PrimaryButton(onClick = ::submit, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
            if (busy) CircularProgressIndicator(Modifier.padding(2.dp), strokeWidth = 2.dp, color = KiroColors.Ground) else Text(stringResource(R.string.login_submit))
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
