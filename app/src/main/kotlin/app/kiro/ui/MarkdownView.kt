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
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withLink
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
 * One text block. Links are [LinkAnnotation]s, not a tap handler of their own, so the block can sit inside a selection container
 * (long press selects, a tap on a link opens it). An address no app can open is ignored instead of crashing.
 */
@Composable
private fun SpanText(spans: List<Span>, style: TextStyle, modifier: Modifier = Modifier) {
    val base = LocalUriHandler.current
    val safe = remember(base) { object : UriHandler { override fun openUri(uri: String) { runCatching { base.openUri(uri) } } } }
    val annotated = remember(spans) { toAnnotated(spans) }
    CompositionLocalProvider(LocalUriHandler provides safe) {
        Text(text = annotated, style = style.copy(color = KiroColors.Text), modifier = modifier)
    }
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
        if (s.link != null) withLink(LinkAnnotation.Url(s.link)) { withStyle(style) { append(s.text) } }
        else withStyle(style) { append(s.text) }
    }
}
