package app.kiro.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp

/** Dark and warm like a messenger at night: brown-black ground, Kiro orange as the single accent. */
object KiroColors {
    val Ground = Color(0xFF1B1612)
    val Surface = Color(0xFF241D17)
    val SurfaceHigh = Color(0xFF2F261E)
    val Orange = Color(0xFFF97316)
    val OrangeSoft = Color(0xFFFDBA74)
    val UserBubble = Color(0xFF7C3A14)
    val OnUser = Color(0xFFFFEDD5)
    val Text = Color(0xFFF3E9DF)
    val TextDim = Color(0xFFB8A99A)
    val Outline = Color(0xFF4A3D32)
    val Danger = Color(0xFFF87171)
    val Ok = Color(0xFF86EFAC)
    val CodeBg = Color(0xFF15110E)
}

private val scheme = darkColorScheme(
    primary = KiroColors.Orange,
    onPrimary = KiroColors.Ground,
    primaryContainer = KiroColors.UserBubble,
    onPrimaryContainer = KiroColors.OnUser,
    secondary = KiroColors.OrangeSoft,
    onSecondary = KiroColors.Ground,
    background = KiroColors.Ground,
    onBackground = KiroColors.Text,
    surface = KiroColors.Surface,
    onSurface = KiroColors.Text,
    surfaceVariant = KiroColors.SurfaceHigh,
    onSurfaceVariant = KiroColors.TextDim,
    surfaceContainer = KiroColors.Surface,
    surfaceContainerHigh = KiroColors.SurfaceHigh,
    surfaceContainerHighest = KiroColors.SurfaceHigh,
    outline = KiroColors.Outline,
    outlineVariant = KiroColors.Outline,
    error = KiroColors.Danger,
)

private val typography = Typography().let {
    it.copy(
        bodyLarge = it.bodyLarge.copy(fontSize = 16.sp, lineHeight = 23.sp),
        bodyMedium = it.bodyMedium.copy(fontSize = 15.sp, lineHeight = 21.sp),
    )
}

val CodeStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 18.sp)

@Composable
fun KiroTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = scheme, typography = typography, content = content)
}
