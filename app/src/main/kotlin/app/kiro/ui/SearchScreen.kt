package app.kiro.ui

import androidx.compose.ui.res.stringResource
import app.kiro.R
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import app.kiro.Contacts
import app.kiro.search.HitKind
import app.kiro.search.IndexProgress
import app.kiro.search.SearchHit
import app.kiro.search.SearchText
import app.kiro.search.Snippet
import kotlinx.coroutines.delay

/**
 * Search over the titles and (the newest) contents of the conversations and the local reports (0.7). The index lives in memory
 * only; a tap on a hit opens the conversation at that message or the report. Typing waits a moment before it searches.
 */
@Composable
fun SearchScreen(
    progress: IndexProgress,
    search: (String) -> List<SearchHit>,
    onOpen: (SearchHit) -> Unit,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    var query by rememberSaveable { mutableStateOf("") }
    var settled by remember { mutableStateOf("") }
    LaunchedEffect(query) { delay(220); settled = query }
    // The result is rebuilt when the query settles and whenever more of the index arrives.
    val hits = remember(settled, progress.version) { search(settled) }
    val tokens = remember(settled) { SearchText.tokens(settled) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }

    Column(Modifier.fillMaxSize().background(KiroColors.Ground)) {
        Row(Modifier.fillMaxWidth().background(KiroColors.Ground).statusBarsPadding().hairlineBottom().padding(start = 4.dp, end = 8.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.ui_back), tint = KiroColors.TextDim) }
            OutlinedTextField(
                value = query, onValueChange = { query = it.take(100) }, singleLine = true,
                placeholder = { Text(stringResource(R.string.search_placeholder)) },
                trailingIcon = { if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(Icons.Default.Clear, contentDescription = stringResource(R.string.search_clear), tint = KiroColors.TextDim) } },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { settled = query }),
                // X's search field: a grey pill that gets the blue border while typing.
                shape = androidx.compose.foundation.shape.CircleShape,
                colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(
                    unfocusedContainerColor = KiroColors.SurfaceHigh, focusedContainerColor = KiroColors.Ground,
                    unfocusedBorderColor = androidx.compose.ui.graphics.Color.Transparent, focusedBorderColor = KiroColors.Accent,
                ),
                modifier = Modifier.weight(1f).focusRequester(focus),
            )
        }
        Status(progress)
        Box(Modifier.fillMaxSize().navigationBarsPadding()) {
            when {
                SearchText.tokens(settled).sumOf { it.length } < 2 ->
                    Hint(stringResource(R.string.search_min_letters))
                hits.isEmpty() -> Hint(stringResource(if (progress.finished) R.string.search_none else R.string.search_none_partial))
                else -> LazyColumn(Modifier.fillMaxSize()) {
                    // Index as key: the same message text twice in one chat must not collide.
                    items(hits.size, key = { it }) { i -> HitRow(hits[i], tokens) { onOpen(hits[i]) }; KiroDivider() }
                }
            }
        }
    }
}

@Composable
private fun Status(p: IndexProgress) {
    when {
        !p.titlesLoaded -> {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(stringResource(R.string.search_loading_list), color = KiroColors.TextDim, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
        }
        p.loaded < p.total -> {
            LinearProgressIndicator(progress = { if (p.total > 0) p.loaded.toFloat() / p.total else 0f }, modifier = Modifier.fillMaxWidth())
            Text(stringResource(R.string.search_progress, p.loaded, p.total), color = KiroColors.TextDim, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
        }
        p.incomplete -> Text(stringResource(R.string.search_incomplete), color = KiroColors.Warn, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
        else -> Text(stringResource(R.string.search_scope, app.kiro.search.SearchIndex.PER_CONTACT), color = KiroColors.TextDim, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
    }
}

@Composable
private fun Hint(text: String) {
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.TopCenter) { Text(text, color = KiroColors.TextDim, style = MaterialTheme.typography.bodyMedium) }
}

@Composable
private fun HitRow(h: SearchHit, tokens: List<String>, onClick: () -> Unit) {
    // byProfile falls back to the default agent. Only exact matches may display real artwork.
    val contact = h.profile?.let { profile -> Contacts.all.firstOrNull { it.profile == profile } }
    val who = when (h.kind) {
        HitKind.INBOX -> stringResource(R.string.search_hit_inbox)
        else -> h.profile?.let { Contacts.byProfile(it).name } ?: ""
    }
    val whoColor = h.profile?.let { Contacts.byProfile(it).color } ?: KiroColors.Accent
    // Timeline row, flat on black (0.8): round avatar (the contact, or a bell for a message) on the left.
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp)) {
        if (h.kind == HitKind.INBOX || h.profile == null) {
            Box(Modifier.size(40.dp).background(KiroColors.SurfaceHigh, androidx.compose.foundation.shape.CircleShape), contentAlignment = Alignment.Center) {
                Icon(Icons.Default.Notifications, contentDescription = null, tint = KiroColors.Accent, modifier = Modifier.size(20.dp))
            }
        } else if (contact != null) {
            AgentAvatar(contact)
        } else {
            Avatar(Contacts.byProfile(h.profile).initial, whoColor)
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(who, color = whoColor, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                Text(" · " + Format.whenShort(h.timeSec), color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
                if (h.kind == HitKind.SESSION_TEXT) Text(" · " + if (h.role == "user") stringResource(R.string.search_you) else who, color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
            }
            Text(h.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (h.kind != HitKind.SESSION_TITLE || h.snippet.text != h.title) {
                Text(highlighted(h.snippet), style = MaterialTheme.typography.bodyMedium, color = KiroColors.TextDim, maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** The snippet with the search words in the accent colour and bold. */
fun highlighted(s: Snippet): AnnotatedString = buildAnnotatedString {
    var at = 0
    for (r in s.ranges.sortedBy { it.first }) {
        val a = r.first.coerceIn(0, s.text.length); val b = (r.last + 1).coerceIn(a, s.text.length)
        if (a < at) continue
        append(s.text.substring(at, a))
        withStyle(SpanStyle(color = KiroColors.Accent, fontWeight = FontWeight.Bold)) { append(s.text.substring(a, b)) }
        at = b
    }
    append(s.text.substring(at))
}
