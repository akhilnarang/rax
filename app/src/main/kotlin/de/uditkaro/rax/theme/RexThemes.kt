package de.uditkaro.rax.theme

import android.content.res.AssetManager
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * One of the themes Rex ships on the Mac, as `tools/rex-themes.py` writes it into
 * `assets/themes/rex-themes.json`: the terminal's colours and the colours Rex draws its own
 * interface in. Colours are `#rrggbb` or `#rrggbbaa`.
 */
@Serializable
data class RexThemeSource(
    val id: String,
    val name: String,
    val dark: Boolean,
    val terminal: TerminalSource,
    val ui: Map<String, String>,
) {
    @Serializable
    data class TerminalSource(
        val background: String,
        val foreground: String,
        val cursor: String,
        val cursorText: String,
        val selectionBackground: String,
        val selectionForeground: String,
        val palette: List<String>,
    )
}

@Immutable
data class RexTheme(
    val id: String,
    val name: String,
    val dark: Boolean,
    val colors: RaxColors,
    val terminal: TerminalColors,
)

/** The terminal's colours as ARGB ints, the form the terminal view takes. */
@Immutable
data class TerminalColors(
    val background: Int,
    val foreground: Int,
    val cursor: Int,
    val cursorText: Int,
    val selectionBackground: Int,
    val selectionForeground: Int,
    val palette: List<Int>,
)

class ThemeCatalog(val themes: List<RexTheme>) {
    private val byId = themes.associateBy { it.id }

    val dark: List<RexTheme> = themes.filter { it.dark }
    val light: List<RexTheme> = themes.filterNot { it.dark }

    fun dark(id: String?): RexTheme = byId[id]?.takeIf { it.dark } ?: byId.getValue(DEFAULT_DARK)
    fun light(id: String?): RexTheme = byId[id]?.takeUnless { it.dark } ?: byId.getValue(DEFAULT_LIGHT)

    companion object {
        /** Rex's own defaults, so the phone matches a Mac that was never changed. */
        const val DEFAULT_DARK = "abyssal-trench"
        const val DEFAULT_LIGHT = "porcelain-morning"

        private val json = Json { ignoreUnknownKeys = true }

        fun load(assets: AssetManager): ThemeCatalog {
            val text = assets.open("themes/rex-themes.json").bufferedReader().use { it.readText() }
            val sources = json.decodeFromString<List<RexThemeSource>>(text)
            return ThemeCatalog(sources.map(::toTheme))
        }

        fun toTheme(source: RexThemeSource): RexTheme {
            val ui = source.ui
            fun c(name: String) = parseColor(ui[name] ?: error("${source.id}: missing ui.$name"))
            val t = source.terminal
            // A dark theme's page is its canvas; a light one uses the sidebar's tint so the raised
            // cards stand out from it the way grouped lists need.
            val page = if (source.dark) c("canvas") else c("surfaceSubtle")
            val card = c("surfaceRaised")
            val menu = if (source.dark) c("surfaceSubtle") else c("surface")
            val control = c("controlPressed")
            val content = c("content")
            val terminalBackground = parseColor(t.background)
            // Coloured text can be on a card, on the page or a sheet, or in a menu.
            val underText = listOf(card, page, menu)
            return RexTheme(
                id = source.id,
                name = source.name,
                dark = source.dark,
                colors = RaxColors(
                    dark = source.dark,
                    page = page,
                    backdrop = c("surfaceSubtle"),
                    card = card,
                    // Sheets and dialogs hold cards and fields, which must stand out from them as
                    // much as from the page.
                    sheet = page,
                    menu = menu,
                    stroke = c("stroke"),
                    strokeStrong = c("strokeStrong"),
                    control = control,
                    text = content,
                    textSecondary = c("contentSecondary"),
                    textTertiary = c("contentTertiary"),
                    accent = c("accent"),
                    link = readableOn(c("accent"), underText, content),
                    onAccent = c("accentOnSolid"),
                    accentContainer = c("accentContainer"),
                    onAccentContainer = c("accentOnContainer"),
                    danger = readableOn(c("danger"), underText, content),
                    // A waiting pane's name is also on the plate that marks the selected pane, and
                    // the terminal screen's tab switcher is on the terminal's background.
                    warning = readableOn(c("warning"), underText + control.compositeOver(card) + terminalBackground, content),
                    success = c("success"),
                    terminalBackground = terminalBackground,
                    terminalForeground = parseColor(t.foreground),
                ),
                terminal = TerminalColors(
                    background = parseArgb(t.background),
                    foreground = parseArgb(t.foreground),
                    cursor = parseArgb(t.cursor),
                    cursorText = parseArgb(t.cursorText),
                    selectionBackground = parseArgb(t.selectionBackground),
                    selectionForeground = parseArgb(t.selectionForeground),
                    palette = t.palette.map(::parseArgb),
                ),
            )
        }
    }
}

fun parseColor(hex: String): Color = Color(parseArgb(hex))

fun parseArgb(hex: String): Int {
    require(hex.startsWith("#") && (hex.length == 7 || hex.length == 9)) { "bad colour $hex" }
    val rgb = hex.substring(1, 7).toLong(16)
    val alpha = if (hex.length == 9) hex.substring(7, 9).toLong(16) else 0xFF
    return ((alpha shl 24) or rgb).toInt()
}

/**
 * [color] when it reads well as text on each of [backgrounds], else [color] moved toward [toward]
 * until it does. Some themes have a muted accent meant for filled controls, or a warning or danger
 * colour too light for a light page, which are too faint for words and icons.
 */
internal fun readableOn(color: Color, backgrounds: List<Color>, toward: Color): Color {
    for (step in 0..READABLE_STEPS) {
        val candidate = lerp(color, toward, step.toFloat() / READABLE_STEPS)
        if (backgrounds.all { contrast(candidate, it) >= READABLE_CONTRAST }) return candidate
    }
    return toward
}

/** WCAG's minimum contrast for normal text. */
internal const val READABLE_CONTRAST = 4.5f

private const val READABLE_STEPS = 20

internal fun contrast(a: Color, b: Color): Float {
    val x = a.luminance() + 0.05f
    val y = b.luminance() + 0.05f
    return maxOf(x, y) / minOf(x, y)
}
