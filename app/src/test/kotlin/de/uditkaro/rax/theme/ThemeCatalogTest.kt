package de.uditkaro.rax.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import java.io.File
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeCatalogTest {
    private val catalog = ThemeCatalog(
        Json.decodeFromString<List<RexThemeSource>>(File("src/main/assets/themes/rex-themes.json").readText())
            .map(ThemeCatalog::toTheme),
    )

    @Test
    fun everyThemeHasAFullPalette() {
        assertTrue(catalog.themes.size >= 40)
        catalog.themes.forEach { assertEquals(it.id, 256, it.terminal.palette.size) }
    }

    @Test
    fun defaultsAreRexDefaults() {
        assertEquals(ThemeCatalog.DEFAULT_DARK, catalog.dark(null).id)
        assertEquals(ThemeCatalog.DEFAULT_LIGHT, catalog.light(null).id)
    }

    @Test
    fun aThemeOfTheWrongAppearanceFallsBackToTheDefault() {
        val light = catalog.light.first().id
        assertEquals(ThemeCatalog.DEFAULT_DARK, catalog.dark(light).id)
        assertFalse(catalog.light(catalog.dark.first().id).dark)
    }

    @Test
    fun parsesColoursWithAndWithoutAlpha() {
        assertEquals(0xFF171210.toInt(), parseArgb("#171210"))
        assertEquals(0x05E0CFC4, parseArgb("#e0cfc405"))
    }

    @Test
    fun cardsStandOutFromASheetAsMuchAsFromThePage() {
        catalog.themes.forEach {
            val c = it.colors
            assertTrue(it.id, contrast(c.card, c.sheet) >= contrast(c.card, c.page))
        }
    }

    @Test
    fun colouredTextIsReadableOnEveryBackground() {
        catalog.themes.forEach { theme ->
            val c = theme.colors
            for (background in listOf(c.card, c.page, c.sheet, c.menu)) {
                assertReadable(theme.id, "link", c.link, background)
                assertReadable(theme.id, "danger", c.danger, background)
                assertReadable(theme.id, "warning", c.warning, background)
            }
            assertReadable(theme.id, "warning on the selected pane", c.warning, c.control.compositeOver(c.card))
            assertReadable(theme.id, "warning on the terminal", c.warning, c.terminalBackground)
        }
    }

    @Test
    fun aReadableColourStaysAsItIs() {
        assertEquals(Color.Black, readableOn(Color.Black, listOf(Color.White), Color.Gray))
        val yellow = readableOn(Color.Yellow, listOf(Color.White, Color.LightGray), Color.Black)
        assertTrue(yellow != Color.Yellow && contrast(yellow, Color.LightGray) >= READABLE_CONTRAST)
    }

    private fun assertReadable(theme: String, name: String, color: Color, background: Color) {
        val ratio = contrast(color, background)
        assertTrue("$theme: $name has $ratio:1", ratio >= READABLE_CONTRAST)
    }
}
