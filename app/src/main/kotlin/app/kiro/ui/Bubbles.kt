package app.kiro.ui

import app.kiro.i18n.text
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.kiro.R
import app.kiro.i18n.Lang
import app.kiro.media.MediaActions
import app.kiro.media.MediaCache
import app.kiro.protocol.uiText
import app.kiro.protocol.ChatItem
import app.kiro.protocol.MediaKind
import app.kiro.protocol.MediaParser
import app.kiro.protocol.MediaRef
import app.kiro.protocol.PromptState
import app.kiro.protocol.QueueStatus
import app.kiro.protocol.QueuedMessage
import app.kiro.protocol.SendState
import app.kiro.protocol.ToolState
import kotlinx.coroutines.launch
import java.io.File

@Composable
fun UserBubble(item: ChatItem.User, onRetry: () -> Unit) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        Column(
            Modifier.widthIn(max = 320.dp).background(KiroColors.UserBubble, RoundedCornerShape(20.dp, 20.dp, 4.dp, 20.dp)).padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            if (item.attachmentNames.isNotEmpty()) {
                FlowRowOf(item.attachmentNames) { AttachmentChip(it) }
                Spacer(Modifier.size(6.dp))
            }
            // Part of the text can be selected and copied (long press, handles, "Kopieren").
            if (item.text.isNotBlank()) SelectableText(onFill = true) { Text(item.text, color = KiroColors.OnUser, style = MaterialTheme.typography.bodyLarge) }
        }
        when (item.sendState) {
            SendState.SENDING -> Hint(stringResource(R.string.bubble_sending))
            SendState.QUEUED -> Hint(stringResource(R.string.bubble_queued_hint))
            SendState.FAILED -> Row(verticalAlignment = Alignment.CenterVertically) {
                Text(item.error?.text() ?: stringResource(R.string.bubble_send_failed), color = KiroColors.Danger, style = MaterialTheme.typography.labelMedium)
                TextButton(onClick = onRetry) { Text(stringResource(R.string.bubble_resend)) }
            }
            SendState.SENT -> Unit
        }
        // 0.9.4: a message that was planned; says when it went out and whether that was later than planned.
        item.note?.let { Hint("⏰ $it") }
    }
}

/**
 * A message that waits for a connection (0.5): looks like a sent bubble, but dimmed and with its state below. 0.12: a long press on
 * the text selects it (handles, "Kopieren"); the menu Ganze Nachricht kopieren / Jetzt senden / Bearbeiten / Verwerfen opens with
 * the small ⋮ next to the bubble. One that is too old asks "Noch senden?" with Senden / Verwerfen at once.
 */
@Composable
fun QueuedBubble(m: QueuedMessage, onSendNow: () -> Unit, onEdit: () -> Unit, onDiscard: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val context = LocalContext.current
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        Box {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BubbleMenuButton { menu = true }
                Column(
                    Modifier.widthIn(max = 320.dp)
                        .background(KiroColors.UserBubble.copy(alpha = 0.55f), RoundedCornerShape(20.dp, 20.dp, 4.dp, 20.dp))
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                ) {
                    if (m.attachments.isNotEmpty()) {
                        FlowRowOf(m.attachments.map { it.displayName }) { AttachmentChip(it) }
                        Spacer(Modifier.size(6.dp))
                    }
                    if (m.text.isNotBlank()) SelectableText(onFill = true) { Text(m.text, color = KiroColors.OnUser, style = MaterialTheme.typography.bodyLarge) }
                }
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                if (m.text.isNotBlank()) DropdownMenuItem(text = { Text(stringResource(R.string.bubble_copy_all)) }, onClick = { menu = false; CopyText.toClipboard(context, m.text) })
                DropdownMenuItem(text = { Text(stringResource(if (m.status == QueueStatus.ASK) R.string.chat_send else R.string.bubble_send_now)) }, onClick = { menu = false; onSendNow() })
                if (m.status != QueueStatus.ASK) DropdownMenuItem(text = { Text(stringResource(R.string.bubble_edit)) }, onClick = { menu = false; onEdit() })
                DropdownMenuItem(text = { Text(stringResource(R.string.bubble_discard), color = KiroColors.Danger) }, onClick = { menu = false; onDiscard() })
            }
        }
        when (m.status) {
            QueueStatus.ASK -> {
                Hint(stringResource(R.string.bubble_queued_ask))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onSendNow) { Text(stringResource(R.string.chat_send)) }
                    TextButton(onClick = onDiscard) { Text(stringResource(R.string.bubble_discard), color = KiroColors.Danger) }
                }
            }
            QueueStatus.FORCED, QueueStatus.WAITING -> {
                Hint(QueueText.status(m))
                m.error?.let { Text(it.text(), color = KiroColors.Danger, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(end = 6.dp)) }
            }
        }
    }
}

/** The ⋮ beside a bubble that has a menu (menu no longer on the long press, which belongs to the text selection): a 48 dp touch target around a small icon. */
@Composable
fun BubbleMenuButton(onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.size(48.dp)) {
        Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.bubble_menu), tint = KiroColors.TextDim, modifier = Modifier.size(20.dp))
    }
}

/** The words under a queued bubble. */
object QueueText {
    val WAITING: String get() = Lang.s(R.string.bubble_waiting)
    fun status(m: QueuedMessage): String = if (m.status == QueueStatus.FORCED && m.error == null) Lang.s(R.string.bubble_sending_now) else WAITING
}

@Composable
private fun Hint(text: String) = Text(text, color = KiroColors.TextDim, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(top = 2.dp, end = 6.dp))

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> FlowRowOf(items: List<T>, content: @Composable (T) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) { items.forEach { content(it) } }
}

@Composable
fun AttachmentChip(name: String, onRemove: (() -> Unit)? = null) {
    Row(
        Modifier.background(KiroColors.SurfaceHigh, RoundedCornerShape(50)).padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("📎 $name", color = KiroColors.OnUser, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 200.dp))
        if (onRemove != null) {
            val remove = stringResource(R.string.chat_attach_remove, name)
            Text("  ✕", color = KiroColors.OnUser, modifier = Modifier.clickable(onClick = onRemove).semantics { contentDescription = remove })
        }
    }
}

@Composable
fun AssistantBubble(item: ChatItem.Assistant, media: MediaCache) {
    val parsed = remember(item.text) { MediaParser.parse(item.text) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (parsed.text.isNotBlank()) {
            Column(
                Modifier.widthIn(max = 560.dp).padding(horizontal = 4.dp, vertical = 2.dp),
            ) {
                SelectableText { MarkdownView(parsed.text) } // part of an answer can be selected and copied; links still open on a tap
            }
        } else if (item.streaming && parsed.media.isEmpty()) {
            Box(Modifier.padding(4.dp)) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = KiroColors.Accent)
            }
        }
        parsed.media.forEach { MediaCard(it, media) }
        if (item.status == "error") Text(stringResource(R.string.bubble_error_ended), color = KiroColors.Danger, style = MaterialTheme.typography.labelSmall)
    }
}

/**
 * The answer to a "/" command, or a note from the app itself: a quiet, outlined block (not a chat message) so it is never
 * mistaken for something Kiro said. Markdown, because command output is Markdown.
 */
@Composable
fun SystemBubble(item: ChatItem.System) {
    Column(
        Modifier.fillMaxWidth().widthIn(max = 560.dp)
            .background(KiroColors.Ground, RoundedCornerShape(16.dp))
            .border(1.dp, if (item.isError) KiroColors.Danger.copy(alpha = 0.6f) else KiroColors.Outline, RoundedCornerShape(16.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        item.title?.let { Text(it, color = if (item.isError) KiroColors.Danger else KiroColors.Accent, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(bottom = 4.dp)) }
        if (item.isError) Text(item.text.text(), color = KiroColors.TextDim, style = MaterialTheme.typography.bodyMedium) else MarkdownView(item.text.text())
    }
}

@Composable
fun NoticeRow(text: String) {
    Text(text, color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium, modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ToolChips(tools: List<ChatItem.Tool>) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        tools.forEach { t ->
            Row(
                Modifier.background(KiroColors.SurfaceHigh, RoundedCornerShape(50)).padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                when (t.state) {
                    ToolState.RUNNING -> CircularProgressIndicator(Modifier.size(11.dp), strokeWidth = 1.5.dp, color = KiroColors.Accent)
                    ToolState.DONE -> Text("✓", color = KiroColors.Ok, fontSize = 11.sp)
                    ToolState.ERROR -> Text("!", color = KiroColors.Danger, fontSize = 12.sp)
                }
                Text(
                    "  " + t.name + (t.context?.takeIf { it.isNotBlank() }?.let { " · " + it.lineSequence().first().take(40) } ?: ""),
                    color = KiroColors.TextSoft, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 260.dp),
                )
            }
        }
    }
}

// ---- questions and approvals -------------------------------------------------------------------------------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PromptCard(item: ChatItem.Prompt, onAnswer: (String) -> Unit) {
    val open = item.state == PromptState.OPEN
    val border = if (item.isApproval) KiroColors.Accent else KiroColors.Outline
    Column(
        Modifier.fillMaxWidth().background(KiroColors.Surface, RoundedCornerShape(16.dp)).border(1.dp, if (open) border else KiroColors.Outline, RoundedCornerShape(16.dp)).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(if (item.isApproval) "🔐 ${item.title.text()}" else "❓ ${item.title.text()}", style = MaterialTheme.typography.titleSmall, color = if (item.isApproval) KiroColors.Accent else KiroColors.Text)
        val detail = item.detail
        if (item.isApproval && detail != null) {
            val parts = detail.split("\n", limit = 2)
            Text(
                parts[0], fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = KiroColors.Text,
                modifier = Modifier.fillMaxWidth().background(KiroColors.Ground, RoundedCornerShape(8.dp)).padding(10.dp),
            )
            parts.getOrNull(1)?.takeIf { it.isNotBlank() }?.let { Text(it, color = KiroColors.TextSoft, style = MaterialTheme.typography.bodyMedium) }
        }
        when (item.state) {
            PromptState.OPEN -> if (item.isApproval) ApprovalButtons(item, onAnswer) else ClarifyInput(item, onAnswer)
            PromptState.ANSWERED -> Text(stringResource(R.string.bubble_prompt_answer, item.answer?.let { if (item.isApproval) Format.approvalLabel(it) else it }.toString()), color = KiroColors.Ok, style = MaterialTheme.typography.labelLarge)
            PromptState.SETTLED -> Text(stringResource(R.string.bubble_prompt_settled), color = KiroColors.TextSoft, style = MaterialTheme.typography.labelLarge)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ApprovalButtons(item: ChatItem.Prompt, onAnswer: (String) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item.choices.forEach { c ->
            val label = Format.approvalLabel(c)
            if (c == "deny") {
                SecondaryButton(onClick = { onAnswer(c) }, colors = ButtonDefaults.outlinedButtonColors(contentColor = KiroColors.Danger)) { Text(label) }
            } else if (c == "once") {
                PrimaryButton(onClick = { onAnswer(c) }) { Text(label) }
            } else {
                SecondaryButton(onClick = { onAnswer(c) }) { Text(label) }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ClarifyInput(item: ChatItem.Prompt, onAnswer: (String) -> Unit) {
    var free by remember(item.id) { mutableStateOf("") }
    val picked = remember(item.id) { mutableStateListOf<String>() }
    val recommended = item.choices.firstOrNull { Format.isRecommended(it) } ?: item.choices.firstOrNull()
    if (item.choices.isNotEmpty()) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item.choices.forEach { raw ->
                val label = Format.stripRecommended(raw)
                if (item.multiSelect) {
                    Row(Modifier.clickable { if (label in picked) picked.remove(label) else picked.add(label) }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = label in picked, onCheckedChange = { if (it) picked.add(label) else picked.remove(label) })
                        Text(label)
                    }
                } else if (raw == recommended) {
                    PrimaryButton(onClick = { onAnswer(label) }) { Text(label) }
                } else {
                    SecondaryButton(onClick = { onAnswer(label) }) { Text(label) }
                }
            }
        }
        if (item.multiSelect) PrimaryButton(onClick = { onAnswer(picked.joinToString(", ")) }, enabled = picked.isNotEmpty()) { Text(stringResource(R.string.bubble_prompt_send_choice)) }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = free, onValueChange = { free = it }, modifier = Modifier.weight(1f), singleLine = false, maxLines = 4,
            placeholder = { Text(stringResource(if (item.choices.isEmpty()) R.string.bubble_prompt_answer_hint else R.string.bubble_prompt_own_hint)) },
        )
        TextButton(onClick = { onAnswer(free.trim()) }, enabled = free.isNotBlank()) { Text(stringResource(R.string.chat_send)) }
    }
}

// ---- files the agent sends ----------------------------------------------------------------------------------------------

private data class ApkCheck(val file: File, val sha256: String?)

private sealed interface MediaState {
    data object Idle : MediaState
    data object Loading : MediaState
    data class Ready(val file: File, val bitmap: Bitmap?) : MediaState
    data class Failed(val message: String) : MediaState
}

@Composable
fun MediaCard(ref: MediaRef, media: MediaCache) {
    val context = LocalContext.current
    var state by remember(ref.path) { mutableStateOf<MediaState>(MediaState.Idle) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var apkCheck by remember(ref.path) { mutableStateOf<ApkCheck?>(null) }

    apkCheck?.let { c ->
        AlertDialog(
            onDismissRequest = { apkCheck = null },
            title = { Text(stringResource(R.string.bubble_apk_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(c.file.name, style = MaterialTheme.typography.bodyMedium)
                    Text(MediaActions.formatSize(c.file.length()), style = MaterialTheme.typography.labelMedium)
                    Text("SHA-256", style = MaterialTheme.typography.labelMedium)
                    Text(c.sha256 ?: stringResource(R.string.bubble_apk_calculating), fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                    Text(stringResource(R.string.bubble_apk_warning), style = MaterialTheme.typography.labelMedium)
                }
            },
            confirmButton = {
                PrimaryButton(enabled = c.sha256 != null, onClick = { apkCheck = null; MediaActions.installApk(context, c.file) }) { Text(stringResource(R.string.bubble_install)) }
            },
            dismissButton = { TextButton(onClick = { apkCheck = null }) { Text(stringResource(R.string.ui_cancel)) } },
        )
    }

    fun askInstall(file: File) {
        apkCheck = ApkCheck(file, null)
        scope.launch {
            val hash = MediaActions.sha256(file)
            if (apkCheck?.file == file) apkCheck = ApkCheck(file, hash)
        }
    }

    fun load() {
        state = MediaState.Loading
        scope.launch {
            state = try {
                val f = media.fetch(ref.path)
                MediaState.Ready(f, if (ref.kind == MediaKind.IMAGE) media.preview(f) else null)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                MediaState.Failed(e.uiText(app.kiro.protocol.verbatim(Lang.s(R.string.bubble_download_failed))).text())
            }
        }
    }
    // Pictures show up on their own; other files wait for a tap (no surprise downloads of big files).
    LaunchedEffect(ref.path) {
        val cached = media.cached(ref.path)
        if (cached != null) state = MediaState.Ready(cached, if (ref.kind == MediaKind.IMAGE) media.preview(cached) else null)
        else if (ref.kind == MediaKind.IMAGE) load()
    }

    Column(
        Modifier.widthIn(max = 420.dp).background(KiroColors.Ground, RoundedCornerShape(16.dp)).border(1.dp, KiroColors.Outline, RoundedCornerShape(16.dp)).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val s = state
        if (s is MediaState.Ready && s.bitmap != null) {
            Image(
                bitmap = s.bitmap.asImageBitmap(), contentDescription = ref.fileName, contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp).clickable { MediaActions.open(context, s.file) },
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(icon(ref.kind) + " " + ref.fileName, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            when (s) {
                MediaState.Loading -> CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                is MediaState.Ready -> {
                    if (ref.kind == MediaKind.APK) PrimaryButton(onClick = { askInstall(s.file) }) { Text(stringResource(R.string.bubble_install)) }
                    else TextButton(onClick = { MediaActions.open(context, s.file) }) { Text(stringResource(R.string.bubble_open_with)) }
                    TextButton(onClick = { MediaActions.share(context, s.file) }) { Text(stringResource(R.string.bubble_share)) }
                }
                is MediaState.Failed -> TextButton(onClick = { load() }) { Text(stringResource(R.string.bubble_again)) }
                MediaState.Idle -> TextButton(onClick = { load() }) { Text(stringResource(R.string.bubble_load)) }
            }
        }
        (s as? MediaState.Failed)?.let { Text(it.message, color = KiroColors.Danger, style = MaterialTheme.typography.labelSmall) }
    }
}

private fun icon(k: MediaKind) = when (k) {
    MediaKind.IMAGE -> "🖼️"; MediaKind.APK -> "📦"; MediaKind.PDF -> "📄"; MediaKind.AUDIO -> "🎵"; MediaKind.VIDEO -> "🎬"; MediaKind.OTHER -> "📎"
}
