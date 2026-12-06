package app.kiro.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

/**
 * 0.8.1 glass bars: text and icons in the top and bottom bar keep their contrast over ANY content. The worst case is content
 * that is pure white behind the (blurred) bar; the bar is then #333333 and must still carry the colours the bars use.
 */
class GlassTest {
    private fun lin(c: Float): Double = if (c <= 0.03928f) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    private fun lum(c: Color): Double = 0.2126 * lin(c.red) + 0.7152 * lin(c.green) + 0.0722 * lin(c.blue)
    private fun ratio(a: Color, b: Color): Double {
        val (hi, lo) = lum(a).let { x -> lum(b).let { y -> if (x >= y) x to y else y to x } }
        return (hi + 0.05) / (lo + 0.05)
    }

    private val worstBar = Glass.Tint.compositeOver(Color.White)
    private val worstFallbackBar = Glass.Fallback.compositeOver(Color.White)

    @Test fun textInTheBarsKeepsAaOverWhite() {
        val r = ratio(KiroColors.Text, worstBar)
        assertTrue("text over white: ${"%.2f".format(r)}:1", r >= 4.5)
    }

    @Test fun iconsInTheBarsKeepThreeToOneOverWhite() {
        val r = ratio(KiroColors.TextSoft, worstBar)
        assertTrue("icons (TextSoft) over white: ${"%.2f".format(r)}:1", r >= 3.0)
    }

    @Test fun theFallbackIsNearlySolid() {
        assertTrue("fallback is almost opaque", Glass.FALLBACK_ALPHA >= 0.95f)
        assertTrue("fallback beats the glass", ratio(KiroColors.TextSoft, worstFallbackBar) > ratio(KiroColors.TextSoft, worstBar))
        assertTrue("fallback: text AA", ratio(KiroColors.TextSoft, worstFallbackBar) >= 4.5)
    }

    @Test fun theGlassIsTranslucentButNotTooThin() {
        assertTrue("70-85 % black", Glass.TINT_ALPHA in 0.70f..0.85f)
    }
}
