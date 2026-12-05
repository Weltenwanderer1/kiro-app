package app.kiro.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.kiro.media.MediaActions
import app.kiro.media.MediaCache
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
            Modifier.widthIn(max = 320.dp).background(KiroColors.UserBubble, RoundedCornerShape(18.dp, 18.dp, 4.dp, 18.dp)).padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            if (item.attachmentNames.isNotEmpty()) {
                FlowRowOf(item.attachmentNames) { AttachmentChip(it) }
                Spacer(Modifier.size(6.dp))
            }
            if (item.text.isNotBlank()) Text(item.text, color = KiroColors.OnUser, style = MaterialTheme.typography.bodyLarge)
        }
        when (item.sendState) {
            SendState.SENDING -> Hint("Wird gesendet …")
            SendState.QUEUED -> Hint("In Warteschlange – kommt nach der laufenden Antwort")
            SendState.FAILED -> Row(verticalAlignment = Alignment.CenterVertically) {
                Text(item.error ?: "Senden fehlgeschlagen", color = KiroColors.Danger, style = MaterialTheme.typography.labelMedium)
                TextButton(onClick = onRetry) { Text("Erneut senden") }
            }
            SendState.SENT -> Unit
        }
    }
}

/**
 * A message that waits for a connection (0.5): looks like a sent bubble, but dimmed and with its state below. Long press:
 * Jetzt senden / Bearbeiten / Verwerfen. One that is too old asks "Noch senden?" with Senden / Verwerfen at once.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun QueuedBubble(m: QueuedMessage, onSendNow: () -> Unit, onEdit: () -> Unit, onDiscard: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        Box {
            Column(
                Modifier.widthIn(max = 320.dp)
                    .background(KiroColors.UserBubble.copy(alpha = 0.55f), RoundedCornerShape(18.dp, 18.dp, 4.dp, 18.dp))
                    .combinedClickable(onClick = {}, onLongClick = { menu = true })
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                if (m.attachments.isNotEmpty()) {
                    FlowRowOf(m.attachments.map { it.displayName }) { AttachmentChip(it) }
                    Spacer(Modifier.size(6.dp))
                }
                if (m.text.isNotBlank()) Text(m.text, color = KiroColors.OnUser, style = MaterialTheme.typography.bodyLarge)
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text(if (m.status == QueueStatus.ASK) "Senden" else "Jetzt senden") }, onClick = { menu = false; onSendNow() })
                if (m.status != QueueStatus.ASK) DropdownMenuItem(text = { Text("Bearbeiten") }, onClick = { menu = false; onEdit() })
                DropdownMenuItem(text = { Text("Verwerfen", color = KiroColors.Danger) }, onClick = { menu = false; onDiscard() })
            }
        }
        when (m.status) {
            QueueStatus.ASK -> {
                Hint("Noch senden? Die Nachricht ist über 12 Stunden alt.")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onSendNow) { Text("Senden") }
                    TextButton(onClick = onDiscard) { Text("Verwerfen", color = KiroColors.Danger) }
                }
            }
            QueueStatus.FORCED, QueueStatus.WAITING -> {
                Hint(QueueText.status(m))
                m.error?.let { Text(it, color = KiroColors.Danger, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(end = 6.dp)) }
            }
        }
    }
}

/** The words under a queued bubble. */
object QueueText {
    const val WAITING = "⏳ wartet auf Verbindung"
    fun status(m: QueuedMessage): String = if (m.status == QueueStatus.FORCED && m.error == null) "⏳ wird gesendet …" else WAITING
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
        Modifier.background(KiroColors.Ground.copy(alpha = 0.35f), RoundedCornerShape(12.dp)).padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("📎 $name", color = KiroColors.OnUser, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 200.dp))
        if (onRemove != null) Text("  ✕", color = KiroColors.OnUser, modifier = Modifier.clickable(onClick = onRemove))
    }
}

@Composable
fun AssistantBubble(item: ChatItem.Assistant, media: MediaCache) {
    val parsed = remember(item.text) { MediaParser.parse(item.text) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (parsed.text.isNotBlank()) {
            Column(
                Modifier.widthIn(max = 560.dp).background(KiroColors.Surface, RoundedCornerShape(4.dp, 18.dp, 18.dp, 18.dp)).padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                MarkdownView(parsed.text)
            }
        } else if (item.streaming && parsed.media.isEmpty()) {
            Box(Modifier.background(KiroColors.Surface, RoundedCornerShape(18.dp)).padding(14.dp)) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = KiroColors.Orange)
            }
        }
        parsed.media.forEach { MediaCard(it, media) }
        if (item.status == "error") Text("Antwort mit Fehler beendet", color = KiroColors.Danger, style = MaterialTheme.typography.labelSmall)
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
            .background(KiroColors.Ground, RoundedCornerShape(12.dp))
            .border(1.dp, if (item.isError) KiroColors.Danger.copy(alpha = 0.6f) else KiroColors.Outline, RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        item.title?.let { Text(it, color = if (item.isError) KiroColors.Danger else KiroColors.OrangeSoft, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(bottom = 4.dp)) }
        if (item.isError) Text(item.text, color = KiroColors.TextDim, style = MaterialTheme.typography.bodyMedium) else MarkdownView(item.text)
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
                Modifier.background(KiroColors.SurfaceHigh, RoundedCornerShape(12.dp)).padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                when (t.state) {
                    ToolState.RUNNING -> CircularProgressIndicator(Modifier.size(11.dp), strokeWidth = 1.5.dp, color = KiroColors.Orange)
                    ToolState.DONE -> Text("✓", color = KiroColors.Ok, fontSize = 11.sp)
                    ToolState.ERROR -> Text("!", color = KiroColors.Danger, fontSize = 12.sp)
                }
                Text(
                    "  " + t.name + (t.context?.takeIf { it.isNotBlank() }?.let { " · " + it.lineSequence().first().take(40) } ?: ""),
                    color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 260.dp),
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
    val border = if (item.isApproval) KiroColors.Orange else KiroColors.Outline
    Column(
        Modifier.fillMaxWidth().background(KiroColors.Surface, RoundedCornerShape(16.dp)).border(1.5.dp, if (open) border else KiroColors.Outline, RoundedCornerShape(16.dp)).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(if (item.isApproval) "🔐 ${item.title}" else "❓ ${item.title}", style = MaterialTheme.typography.titleSmall, color = if (item.isApproval) KiroColors.OrangeSoft else KiroColors.Text)
        val detail = item.detail
        if (item.isApproval && detail != null) {
            val parts = detail.split("\n", limit = 2)
            Text(
                parts[0], fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = KiroColors.Text,
                modifier = Modifier.fillMaxWidth().background(KiroColors.CodeBg, RoundedCornerShape(8.dp)).padding(10.dp),
            )
            parts.getOrNull(1)?.takeIf { it.isNotBlank() }?.let { Text(it, color = KiroColors.TextDim, style = MaterialTheme.typography.bodyMedium) }
        }
        when (item.state) {
            PromptState.OPEN -> if (item.isApproval) ApprovalButtons(item, onAnswer) else ClarifyInput(item, onAnswer)
            PromptState.ANSWERED -> Text("Antwort: ${item.answer?.let { if (item.isApproval) Format.approvalLabel(it) else it }}", color = KiroColors.Ok, style = MaterialTheme.typography.labelLarge)
            PromptState.SETTLED -> Text("Nicht mehr offen", color = KiroColors.TextDim, style = MaterialTheme.typography.labelLarge)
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
                OutlinedButton(onClick = { onAnswer(c) }, colors = ButtonDefaults.outlinedButtonColors(contentColor = KiroColors.Danger)) { Text(label) }
            } else if (c == "once") {
                Button(onClick = { onAnswer(c) }) { Text(label) }
            } else {
                OutlinedButton(onClick = { onAnswer(c) }) { Text(label) }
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
                    Button(onClick = { onAnswer(label) }) { Text(label) }
                } else {
                    OutlinedButton(onClick = { onAnswer(label) }) { Text(label) }
                }
            }
        }
        if (item.multiSelect) Button(onClick = { onAnswer(picked.joinToString(", ")) }, enabled = picked.isNotEmpty()) { Text("Auswahl senden") }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = free, onValueChange = { free = it }, modifier = Modifier.weight(1f), singleLine = false, maxLines = 4,
            placeholder = { Text(if (item.choices.isEmpty()) "Antwort …" else "Eigene Antwort …") },
        )
        TextButton(onClick = { onAnswer(free.trim()) }, enabled = free.isNotBlank()) { Text("Senden") }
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
            title = { Text("App installieren?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(c.file.name, style = MaterialTheme.typography.bodyMedium)
                    Text(MediaActions.formatSize(c.file.length()), style = MaterialTheme.typography.labelMedium)
                    Text("SHA-256", style = MaterialTheme.typography.labelMedium)
                    Text(c.sha256 ?: "wird berechnet …", fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                    Text("Nur installieren, wenn du diese Datei erwartest. Android zeigt danach noch die Paketdetails.", style = MaterialTheme.typography.labelMedium)
                }
            },
            confirmButton = {
                Button(enabled = c.sha256 != null, onClick = { apkCheck = null; MediaActions.installApk(context, c.file) }) { Text("Installieren") }
            },
            dismissButton = { TextButton(onClick = { apkCheck = null }) { Text("Abbrechen") } },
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
                MediaState.Failed(e.message ?: "Download fehlgeschlagen")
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
        Modifier.widthIn(max = 420.dp).background(KiroColors.Surface, RoundedCornerShape(14.dp)).border(1.dp, KiroColors.Outline, RoundedCornerShape(14.dp)).padding(10.dp),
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
                    if (ref.kind == MediaKind.APK) Button(onClick = { askInstall(s.file) }) { Text("Installieren") }
                    else TextButton(onClick = { MediaActions.open(context, s.file) }) { Text("Öffnen mit") }
                    TextButton(onClick = { MediaActions.share(context, s.file) }) { Text("Teilen") }
                }
                is MediaState.Failed -> TextButton(onClick = { load() }) { Text("Nochmal") }
                MediaState.Idle -> TextButton(onClick = { load() }) { Text("Laden") }
            }
        }
        (s as? MediaState.Failed)?.let { Text(it.message, color = KiroColors.Danger, style = MaterialTheme.typography.labelSmall) }
    }
}

private fun icon(k: MediaKind) = when (k) {
    MediaKind.IMAGE -> "🖼️"; MediaKind.APK -> "📦"; MediaKind.PDF -> "📄"; MediaKind.AUDIO -> "🎵"; MediaKind.VIDEO -> "🎬"; MediaKind.OTHER -> "📎"
}
