package app.kiro.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Shapes
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.kiro.R
import dev.chrisbanes.haze.HazeInputScale
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect

/**
 * The look of X's "Lights out" (0.8): pure black ground, flat lists, hairlines instead of shadows, X blue as the one accent,
 * pill buttons. The values are X's own, with three deliberate deviations for contrast (WCAG AA, 4.5:1 for text):
 *  - white on #1D9BF0 is only 3.0:1, so everything that carries white (own bubble, send/mic button) uses [AccentFill] (4.8:1);
 *    the original [Accent] stays for text, links and focus on black (7.0:1);
 *  - X red is nudged a hair lighter for text on [Surface] (see [Danger]);
 *  - #71767B is 4.58:1 on black but only 3.9:1 on [Surface]: [TextDim] is for meta text on [Ground], [TextSoft] on any grey surface.
 */
object KiroColors {
    val Ground = Color(0xFF000000)
    val Surface = Color(0xFF16181C)
    val SurfaceHigh = Color(0xFF1D1F23)
    /** Hairlines and borders of cards. */
    val Outline = Color(0xFF2F3336)
    /** Borders of buttons and input fields: 3.4:1 on black (a boundary needs 3:1). */
    val OutlineStrong = Color(0xFF536471)
    val Text = Color(0xFFE7E9EA)
    /** Meta text (time, origin, hints) on black only. */
    val TextDim = Color(0xFF71767B)
    /** Secondary text on [Surface] / [SurfaceHigh] (6.0:1 / 5.6:1). */
    val TextSoft = Color(0xFF8B98A5)
    val Accent = Color(0xFF1D9BF0)
    /** Fill under white content: 4.8:1 with white. */
    val AccentFill = Color(0xFF1976BD)
    val UserBubble = AccentFill
    val OnUser = Color(0xFFFFFFFF)
    /** X's main call to action: light pill, black text. */
    val Cta = Color(0xFFEFF3F4)
    /** X red #F4212E, nudged to #F5303C: red text in dialogs and menus (on [Surface]) needs 4.5:1, the original gives 4.3. */
    val Danger = Color(0xFFF5303C)
    val Ok = Color(0xFF00BA7C)
    val Warn = Color(0xFFFFD400)
    val CodeBg = Surface
}

private val scheme = darkColorScheme(
    primary = KiroColors.Accent,
    onPrimary = Color.White,
    primaryContainer = KiroColors.AccentFill,
    onPrimaryContainer = Color.White,
    secondary = KiroColors.Accent,
    onSecondary = Color.White,
    // Selected filter chips: X's light pill with black text.
    secondaryContainer = KiroColors.Cta,
    onSecondaryContainer = Color.Black,
    background = KiroColors.Ground,
    onBackground = KiroColors.Text,
    surface = KiroColors.Ground,
    onSurface = KiroColors.Text,
    surfaceVariant = KiroColors.SurfaceHigh,
    onSurfaceVariant = KiroColors.TextSoft,
    surfaceContainerLowest = KiroColors.Ground,
    surfaceContainerLow = KiroColors.Ground,
    surfaceContainer = KiroColors.Surface,
    surfaceContainerHigh = KiroColors.Surface,
    surfaceContainerHighest = KiroColors.SurfaceHigh,
    outline = KiroColors.OutlineStrong,
    outlineVariant = KiroColors.Outline,
    error = KiroColors.Danger,
    onError = Color.Black,
)

/** Inter (SIL OFL), bundled in res/font. X's own face, Chirp, is proprietary and must not be shipped. */
val Inter = FontFamily(
    Font(R.font.inter_regular, FontWeight.Normal),
    Font(R.font.inter_medium, FontWeight.Medium),
    Font(R.font.inter_bold, FontWeight.Bold),
)

private fun x(size: Int, line: Int, weight: FontWeight = FontWeight.Normal) =
    TextStyle(fontFamily = Inter, fontSize = size.sp, lineHeight = line.sp, fontWeight = weight, letterSpacing = 0.sp)

/** X's scale, roughly: body 15/20, title 20 bold, meta 13. */
private val typography = Typography(
    displayLarge = x(40, 48, FontWeight.Bold),
    displayMedium = x(36, 44, FontWeight.Bold),
    displaySmall = x(32, 40, FontWeight.Bold),
    headlineLarge = x(28, 36, FontWeight.Bold),
    headlineMedium = x(26, 32, FontWeight.Bold),
    headlineSmall = x(22, 28, FontWeight.Bold),
    titleLarge = x(22, 28, FontWeight.Bold),
    titleMedium = x(20, 24, FontWeight.Bold),
    titleSmall = x(15, 20, FontWeight.Bold),
    bodyLarge = x(15, 20),
    bodyMedium = x(14, 20),
    bodySmall = x(13, 16),
    labelLarge = x(15, 20, FontWeight.Bold),
    labelMedium = x(13, 16),
    labelSmall = x(12, 16),
)

/** Corners: pills for chips and buttons ([Shapes.small]), 16 dp for dialogs, sheets and menus. */
private val shapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(percent = 50),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(16.dp),
)

val CodeStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 18.sp)

/**
 * Besides the Material theme this provides the base text colour (0.14). `MaterialTheme` does not set [LocalContentColor]; only a
 * `Surface` does, and many pages sit in a plain `Box`/`Column` with a background. A `Text` without `color =` there fell back to
 * Material's default (black) and vanished on the black ground. Buttons, chips, dialogs and surfaces set their own content colour
 * for what they hold, so nothing of theirs changes.
 */
@Composable
fun KiroTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = scheme, typography = typography, shapes = shapes) {
        CompositionLocalProvider(LocalContentColor provides KiroColors.Text, content = content)
    }
}

/** The 1 px line between the rows of a list and under a bar. */
@Composable
fun KiroDivider(modifier: Modifier = Modifier, color: Color = KiroColors.Outline) {
    HorizontalDivider(modifier, thickness = Dp.Hairline, color = color)
}

/** A 1 px line along the top edge of a bar (the composer). */
fun Modifier.hairlineTop(color: Color = KiroColors.Outline): Modifier = drawBehind {
    drawLine(color, Offset(0f, 0f), Offset(size.width, 0f), strokeWidth = 1f)
}

/** A 1 px line along the bottom edge of a top bar. */
fun Modifier.hairlineBottom(color: Color = KiroColors.Outline): Modifier = drawBehind {
    drawLine(color, Offset(0f, size.height), Offset(size.width, size.height), strokeWidth = 1f)
}

/** X's main button: light pill, black text. (A blue pill would carry white at 3.0:1 only.) */
@Composable
fun PrimaryButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding,
    content: @Composable RowScope.() -> Unit,
) {
    Button(
        onClick = onClick, modifier = modifier, enabled = enabled, contentPadding = contentPadding,
        colors = ButtonDefaults.buttonColors(
            containerColor = KiroColors.Cta, contentColor = Color.Black,
            disabledContainerColor = KiroColors.SurfaceHigh, disabledContentColor = KiroColors.TextSoft,
        ),
        content = content,
    )
}

/** The second choice: transparent pill with a grey outline and light text. */
@Composable
fun SecondaryButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    colors: ButtonColors = ButtonDefaults.outlinedButtonColors(contentColor = KiroColors.Text, disabledContentColor = KiroColors.TextSoft),
    content: @Composable RowScope.() -> Unit,
) {
    OutlinedButton(
        onClick = onClick, modifier = modifier, enabled = enabled, colors = colors,
        border = BorderStroke(1.dp, if (enabled) KiroColors.OutlineStrong else KiroColors.Outline),
        content = content,
    )
}

/** Round avatar with the first letter: the left edge of every timeline row. */
@Composable
fun Avatar(
    initial: String, color: Color, modifier: Modifier = Modifier, size: Dp = 40.dp,
    style: TextStyle = MaterialTheme.typography.titleSmall, fillAlpha: Float = 0.2f,
) {
    Box(modifier.size(size).background(color.copy(alpha = fillAlpha), CircleShape), contentAlignment = Alignment.Center) {
        Text(initial, color = color, style = style)
    }
}


/**
 * 0.8.1 "glass" bars (contact bar on top, composer at the bottom): the chat runs behind them, they are black at [Tint] opacity
 * over a light background blur (Haze, a real blur of what is behind, not of the bar itself).
 *
 * Legibility comes first: even if the blurred content behind were pure white (the worst case), the bar is #333333 there, so
 * [KiroColors.Text] has 10:1 and icons in [KiroColors.TextSoft] 4.3:1 (they need 3:1). Secondary text in a bar therefore never
 * uses TextDim. `GlassTest` keeps these numbers. Without blur (Haze reports it as unavailable) the bar is [Fallback], almost solid black.
 */
object Glass {
    const val TINT_ALPHA = 0.80f
    const val FALLBACK_ALPHA = 0.96f
    val Tint = Color.Black.copy(alpha = TINT_ALPHA)
    val Fallback = Color.Black.copy(alpha = FALLBACK_ALPHA)
    val BlurRadius = 16.dp
}

/** The glass fill of a bar: blur of [state]'s source behind it plus the black tint. With no [state] the nearly solid fallback. */
@Composable
fun Modifier.glassBar(state: HazeState?): Modifier =
    if (state == null) background(Glass.Fallback)
    else hazeEffect(state) {
        blurRadius = Glass.BlurRadius
        backgroundColor = Color.Black
        tints = listOf(HazeTint(Glass.Tint))
        fallbackTint = HazeTint(Glass.Fallback)
        noiseFactor = 0f
        inputScale = HazeInputScale.Auto
    }
