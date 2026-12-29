package app.kiro.ui.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.View
import android.view.WindowManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.maxLength
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.FillableData
import androidx.compose.ui.autofill.createFromText
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.editableText
import androidx.compose.ui.semantics.fillableData
import androidx.compose.ui.semantics.inputText
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onFillData
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.kiro.Contact
import app.kiro.R
import app.kiro.protocol.HttpProviderOAuth
import app.kiro.protocol.OAuthAccount
import app.kiro.protocol.OAuthOutcome
import app.kiro.protocol.ProviderSignIn
import app.kiro.protocol.Secret
import app.kiro.protocol.WriteGate
import app.kiro.ui.KiroColors
import app.kiro.ui.KiroDivider
import app.kiro.ui.PrimaryButton
import app.kiro.ui.SecondaryButton
import app.kiro.ui.findActivity

class ProviderSignInUi(
    val controller: ProviderSignIn,
    val serverLabel: String,
    val agents: List<Contact>,
    val preferredProfile: String,
    val gate: WriteGate,
    val temporarilyLocked: () -> Boolean,
)

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun ProviderSignInContent(ui: ProviderSignInUi, online: Boolean) {
    val context = LocalContext.current
    val controller = ui.controller
    val s by controller.state.collectAsState()
    DisposableEffect(controller) {
        val window = context.findActivity()?.window
        val secure = (window?.attributes?.flags ?: 0) and WindowManager.LayoutParams.FLAG_SECURE != 0
        val view = window?.decorView
        val autofill = view?.importantForAutofill
        val contentCapture = view?.importantForContentCapture
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        view?.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        view?.importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        onDispose {
            // Taking time in the browser can lock the app. Discard the input field, but allow resuming the in-memory
            // attempt from this page after unlocking. Rotation, Back and closing Settings discard the whole attempt.
            if (!ui.temporarilyLocked()) controller.leave()
            if (!secure) window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            if (autofill != null) view?.importantForAutofill = autofill
            if (contentCapture != null) view?.importantForContentCapture = contentCapture
        }
    }
    LaunchedEffect(controller, ui.agents.map { it.profile }) {
        val available = ui.agents.map { it.profile }
        val profile = ui.preferredProfile.takeIf { it in available } ?: available.firstOrNull() ?: return@LaunchedEffect
        if (controller.state.value.profile == null) controller.open(profile)
        else if (controller.state.value.profile !in available) controller.select(profile)
    }

    Text(stringResource(R.string.st_keys_server, ui.serverLabel), style = MaterialTheme.typography.titleSmall)
    SettingNote(stringResource(R.string.oauth_intro))
    if (ui.agents.size > 1) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ui.agents.forEach { a ->
                FilterChip(selected = s.profile == a.profile, onClick = { controller.select(a.profile) }, label = { Text(a.name) })
            }
        }
    }
    if (!online) SettingNote(stringResource(R.string.st_offline))
    s.outcome?.let { status ->
        val color = when (status) {
            OAuthOutcome.Approved -> KiroColors.Ok
            OAuthOutcome.Pending, OAuthOutcome.Cancelling -> KiroColors.TextSoft
            else -> KiroColors.Warn
        }
        Text(stringResource(status.label()), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = color)
    }
    if (s.loading || s.working || s.cleaning) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp, color = KiroColors.Accent)
    val challenge = s.challenge
    if (challenge != null) {
        Text(s.provider?.label.orEmpty(), style = MaterialTheme.typography.titleMedium)
        challenge.deviceCode?.let { code ->
            SettingNote(stringResource(R.string.oauth_device_instructions))
            Text(code.reveal(), style = MaterialTheme.typography.headlineSmall)
        }
        var browserFailed by remember(challenge) { mutableStateOf(false) }
        PrimaryButton(onClick = {
            val target = controller.browserUrl(challenge)
            browserFailed = target == null || !openProviderBrowser(context, target)
        }, modifier = Modifier.fillMaxWidth(), enabled = !s.working) { Text(stringResource(R.string.oauth_open_browser)) }
        if (browserFailed) SettingNote(stringResource(R.string.oauth_browser_failed), KiroColors.Warn)
        if (challenge.needsCallback) {
            // SecureTextField disables copy/cut and uses a no-learning IME. It is not created with rememberTextFieldState
            // (which would save the text on rotation), and neither the value nor a callback URL is displayed unmasked.
            val input = remember(challenge) { TextFieldState() }
            SettingNote(stringResource(R.string.oauth_callback_instructions))
            OutlinedSecureTextField(
                state = input,
                modifier = Modifier.fillMaxWidth().semantics {
                    // This Compose version masks rendering but otherwise publishes the original string in its semantics.
                    val masked = AnnotatedString("•".repeat(input.text.length))
                    editableText = masked
                    inputText = masked
                    FillableData.createFromText("•")?.let { fillableData = it }
                    onFillData { false }
                },
                enabled = !s.working && online,
                label = { Text(stringResource(R.string.oauth_callback_label)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                inputTransformation = InputTransformation.maxLength(HttpProviderOAuth.MAX_CALLBACK),
                textObfuscationMode = TextObfuscationMode.Hidden,
            )
            SecondaryButton(onClick = {
                val code = Secret(input.text.toString())
                input.edit { replace(0, length, "") }
                controller.submit(challenge, code, ui.gate)
            }, enabled = !s.working && online && input.text.isNotBlank(), modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.oauth_submit))
            }
        }
    }
    if (s.working || challenge != null) {
        SecondaryButton(onClick = controller::cancel, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.ui_cancel)) }
    } else if (!s.loading && !s.cleaning) {
        if (s.providers.isEmpty() && s.outcome == null) SettingNote(stringResource(R.string.oauth_empty))
        s.providers.forEach { provider ->
            val label = when {
                provider.account == OAuthAccount.Connected -> R.string.oauth_connected
                provider.changesSetup -> R.string.oauth_changes_setup
                !provider.supported -> R.string.oauth_external
                provider.account == OAuthAccount.Unknown -> R.string.oauth_status_unknown
                else -> R.string.oauth_signed_out
            }
            if (provider.canStart) {
                SettingsNavRow(provider.label, stringResource(label), { controller.start(provider, ui.gate) }, enabled = online)
            } else {
                Text(provider.label, style = MaterialTheme.typography.bodyLarge)
                SettingNote(stringResource(label))
            }
            KiroDivider()
        }
        SecondaryButton(onClick = controller::reload, enabled = online, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.oauth_refresh))
        }
    }
}

private fun OAuthOutcome.label() = when (this) {
    OAuthOutcome.Pending -> R.string.oauth_waiting
    OAuthOutcome.Approved -> R.string.oauth_approved
    OAuthOutcome.Expired -> R.string.oauth_expired
    OAuthOutcome.Cancelling -> R.string.oauth_cancelling
    OAuthOutcome.Cancelled -> R.string.oauth_cancelled
    OAuthOutcome.Unclear -> R.string.oauth_unclear
    OAuthOutcome.Denied -> R.string.oauth_denied
    OAuthOutcome.NotOffered -> R.string.oauth_not_offered
    OAuthOutcome.Locked -> R.string.st_locked
    OAuthOutcome.Failed -> R.string.oauth_failed
}

/** A browser selector, not a WebView, app link or generic external intent. Nothing from the dashboard client is attached. */
internal fun providerBrowserIntent(target: Secret): Intent = Intent(Intent.ACTION_VIEW, Uri.parse(target.reveal()))
    .addCategory(Intent.CATEGORY_BROWSABLE).apply {
        selector = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_BROWSER)
    }

private fun openProviderBrowser(context: Context, target: Secret): Boolean {
    val activity = context.findActivity() ?: return false
    return try {
        activity.startActivity(providerBrowserIntent(target))
        true
    } catch (_: android.content.ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }
}
