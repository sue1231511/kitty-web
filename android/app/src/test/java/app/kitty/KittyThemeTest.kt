package app.kitty

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import app.kitty.ui.KittyColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class KittyThemeTest {
    @Test fun lightTerminalAnsiForegroundsAreLegibleOnPaper() {
        val colors = KittyColors(false)
        assertEquals(16, colors.ansi.size)
        colors.ansi.forEachIndexed { index, color ->
            val contrast = (colors.paper.luminance() + .05f) / (color.luminance() + .05f)
            assertTrue("ANSI $index: $contrast", contrast >= 4.5f)
        }
    }

    @Test fun paperTextAndCursorMatchBothKittyPalettes() {
        val light = KittyColors(false)
        assertEquals(Color(0xffeef1ec), light.paper)
        assertEquals(Color(0xff1d2b29), light.ink)
        assertEquals(Color(0xff2c5753), light.riverText)
        val dark = KittyColors(true)
        assertEquals(Color(0xff111917), dark.paper)
        assertEquals(Color(0xffe3ebe7), dark.ink)
        assertEquals(Color(0xff86c2b9), dark.riverText)
        assertEquals(16, dark.ansi.size)
    }
}
