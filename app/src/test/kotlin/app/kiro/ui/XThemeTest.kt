package app.kiro.ui

import android.content.Context
import androidx.compose.ui.graphics.Color
import androidx.test.core.app.ApplicationProvider
import app.kiro.R
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.pow

/** 0.8 "X Lights out": the colour pairs the screens really use keep WCAG AA (4.5:1 for text), and the bundled fonts are in the APK. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class XThemeTest {
    private fun lin(c: Float): Double = if (c <= 0.03928f) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    private fun lum(c: Color): Double = 0.2126 * lin(c.red) + 0.7152 * lin(c.green) + 0.0722 * lin(c.blue)
    private fun ratio(a: Color, b: Color): Double {
        val (hi, lo) = lum(a).let { x -> lum(b).let { y -> if (x >= y) x to y else y to x } }
        return (hi + 0.05) / (lo + 0.05)
    }

    private fun assertAa(text: Color, on: Color, what: String, min: Double = 4.5) {
        val r = ratio(text, on)
        assertTrue("$what: ${"%.2f".format(r)}:1 is below $min:1", r >= min)
    }

    @Test fun textPairsKeepAa() {
        val c = KiroColors
        assertAa(c.Text, c.Ground, "text on black")
        assertAa(c.Text, c.Surface, "text on card")
        assertAa(c.TextDim, c.Ground, "meta on black")
        assertAa(c.TextSoft, c.Surface, "soft text on card")
        assertAa(c.TextSoft, c.SurfaceHigh, "soft text on the lifted row / input")
        assertAa(c.Accent, c.Ground, "link on black")
        assertAa(c.Accent, c.Surface, "link on card")
        assertAa(c.Accent, c.SurfaceHigh, "link on the lifted row")
        assertAa(c.OnUser, c.UserBubble, "own bubble")
        assertAa(Color.Black, c.Cta, "primary button")
        assertAa(Color.Black, c.Accent, "black on blue (contact button of the talk screen)")
        assertAa(c.Danger, c.Ground, "error on black")
        assertAa(c.Danger, c.Surface, "error in dialogs and menus")
        assertAa(c.Ok, c.Surface, "success on card")
        assertAa(c.Warn, c.SurfaceHigh, "warning banner")
    }

    @Test fun boundariesKeepThreeToOne() {
        assertAa(KiroColors.OutlineStrong, KiroColors.Ground, "button and field border", min = 3.0)
        assertAa(KiroColors.OnUser, KiroColors.AccentFill, "icon on the send button", min = 3.0)
    }

    @Test fun theBundledFontsShip() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        for (id in listOf(R.font.inter_regular, R.font.inter_medium, R.font.inter_bold)) {
            val size = ctx.resources.openRawResource(id).use { it.readBytes().size }
            assertTrue("font $id is empty", size > 100_000)
        }
    }
}
