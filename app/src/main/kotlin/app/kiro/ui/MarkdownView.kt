package app.kiro.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withAnnotation
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.kiro.markdown.Align
import app.kiro.markdown.Block
import app.kiro.markdown.Markdown
import app.kiro.markdown.Span

@Composable
fun MarkdownView(text: String, modifier: Modifier = Modifier) {
    val blocks = remember(text) { Markdown.parse(text) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        blocks.forEach { BlockView(it) }
    }
}

@Composable
private fun BlockView(b: Block) {
    when (b) {
        is Block.Heading -> SpanText(
            b.spans,
            MaterialTheme.typography.bodyLarge.copy(
                fontWeight = FontWeight.Bold,
                fontSize = when (b.level) { 1 -> 20.sp; 2 -> 18.sp; 3 -> 17.sp; else -> 15.sp },
            ),
        )
        is Block.Paragraph -> SpanText(b.spans, MaterialTheme.typography.bodyLarge)
        is Block.ListItem -> Row(Modifier.padding(start = (b.depth * 14).dp)) {
            Text(b.marker, color = KiroColors.Accent, modifier = Modifier.width(24.dp), style = MaterialTheme.typography.bodyLarge)
            SpanText(b.spans, MaterialTheme.typography.bodyLarge)
        }
        is Block.Quote -> Row(Modifier.height(IntrinsicSize.Min)) {
            Box(Modifier.width(3.dp).fillMaxHeight().background(KiroColors.Accent, RoundedCornerShape(2.dp)))
            SpanText(b.spans, MaterialTheme.typography.bodyLarge.copy(fontStyle = FontStyle.Italic), Modifier.padding(start = 10.dp))
        }
        Block.Rule -> KiroDivider()
        is Block.Code -> CodeBlock(b)
        is Block.Table -> TableView(b)
    }
}

@Composable
private fun CodeBlock(b: Block.Code) {
    Column(
        Modifier.fillMaxWidth().background(KiroColors.CodeBg, RoundedCornerShape(12.dp)).border(1.dp, KiroColors.Outline, RoundedCornerShape(12.dp)),
    ) {
        if (b.lang.isNotBlank()) {
            Text(b.lang, color = KiroColors.TextSoft, style = CodeStyle.copy(fontSize = 11.sp), modifier = Modifier.padding(start = 12.dp, top = 6.dp))
        }
        Box(Modifier.horizontalScroll(rememberScrollState()).padding(12.dp)) {
            Text(b.text, style = CodeStyle, color = KiroColors.Text, softWrap = false)
        }
    }
}

@Composable
private fun TableView(t: Block.Table) {
    val cols = t.header.size
    Box(Modifier.horizontalScroll(rememberScrollState())) {
        Column(Modifier.border(1.dp, KiroColors.Outline, RoundedCornerShape(8.dp))) {
            @Composable
            fun row(cells: List<List<Span>>, header: Boolean) {
                Row(Modifier.background(if (header) KiroColors.SurfaceHigh else KiroColors.Ground.copy(alpha = 0f))) {
                    for (c in 0 until cols) {
                        val align = t.aligns.getOrElse(c) { Align.START }
                        SpanText(
                            cells.getOrElse(c) { emptyList() },
                            MaterialTheme.typography.bodyMedium.copy(
                                fontWeight = if (header) FontWeight.Bold else FontWeight.Normal,
                                textAlign = when (align) { Align.CENTER -> TextAlign.Center; Align.END -> TextAlign.End; else -> TextAlign.Start },
                            ),
                            Modifier.widthIn(min = 72.dp, max = 240.dp).padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                    }
                }
                KiroDivider()
            }
            row(t.header, true)
            t.rows.forEach { row(it, false) }
        }
    }
}

/**
 * One text block. A link is a tag on its range ([LINK_TAG]), not a [androidx.compose.ui.text.LinkAnnotation]: the click of a
 * LinkAnnotation also fires when a long press ends and keeps the press from starting the selection of the container around it.
 * Here the gesture is only watched (never consumed): a link opens when the finger lifts before the long-press time, without
 * moving past the touch slop, on the link's own glyphs. A long press, a swipe or a second finger opens nothing, and the
 * selection (long press) and scrolling (swipe) work as on any other text. An address no app can open is ignored instead of crashing.
 */
@Composable
private fun SpanText(spans: List<Span>, style: TextStyle, modifier: Modifier = Modifier) {
    val uri = LocalUriHandler.current
    val annotated = remember(spans) { toAnnotated(spans) }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val hasLink = remember(annotated) { annotated.getStringAnnotations(LINK_TAG, 0, annotated.length).isNotEmpty() }
    val tapModifier = if (!hasLink) Modifier else Modifier.pointerInput(annotated) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            var up: PointerInputChange? = null
            withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.changes.size > 1) break // a second finger: a zoom or a scroll, no tap
                    val c = event.changes.firstOrNull { it.id == down.id } ?: break
                    if ((c.position - down.position).getDistance() > viewConfiguration.touchSlop) break
                    if (c.changedToUp()) { up = c; break }
                    if (!c.pressed) break
                }
            }
            up?.let { linkAt(layout, annotated, it.position) }?.let { url -> runCatching { uri.openUri(url) } }
        }
    }
    Text(text = annotated, style = style.copy(color = KiroColors.Text), onTextLayout = { layout = it }, modifier = modifier.then(tapModifier))
}

private const val LINK_TAG = "kiro-link"

/**
 * The address under [at], only when the finger is on a glyph of the link (not the gap after a line, a line's padding or the text beside it).
 * [TextLayoutResult.getOffsetForPosition] returns the nearest cursor position, so the glyph before it is tried as well: that is the one
 * hit on the right half of a character.
 */
private fun linkAt(layout: TextLayoutResult?, text: AnnotatedString, at: Offset): String? {
    layout ?: return null
    if (text.isEmpty()) return null
    val cursor = layout.getOffsetForPosition(at)
    for (i in intArrayOf(cursor, cursor - 1)) {
        if (i !in 0 until text.length) continue
        if (!layout.getBoundingBox(i).contains(at)) continue
        return text.getStringAnnotations(LINK_TAG, i, i + 1).firstOrNull()?.item
    }
    return null
}

fun toAnnotated(spans: List<Span>): AnnotatedString = buildAnnotatedString {
    for (s in spans) {
        val style = SpanStyle(
            fontWeight = if (s.bold) FontWeight.Bold else null,
            fontStyle = if (s.italic) FontStyle.Italic else null,
            fontFamily = if (s.code) FontFamily.Monospace else null,
            background = if (s.code) KiroColors.CodeBg else androidx.compose.ui.graphics.Color.Unspecified,
            color = if (s.link != null) KiroColors.Accent else androidx.compose.ui.graphics.Color.Unspecified,
            textDecoration = when {
                s.link != null -> TextDecoration.Underline
                s.strike -> TextDecoration.LineThrough
                else -> null
            },
        )
        if (s.link != null) withAnnotation(LINK_TAG, s.link) { withStyle(style) { append(s.text) } }
        else withStyle(style) { append(s.text) }
    }
}
