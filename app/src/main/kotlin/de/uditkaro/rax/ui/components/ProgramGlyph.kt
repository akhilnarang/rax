package de.uditkaro.rax.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.DrawResult
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.lerp
import de.uditkaro.rax.R
import de.uditkaro.rax.theme.TextFamily
import kotlin.math.ceil
import kotlin.math.pow
import kotlin.math.roundToInt

/** What kind of program a pane runs, which decides the mark next to its name. */
enum class ProgramKind { Shell, Agent, Editor, Other }

/** The tile of pane [pane]: the logo [icon], else the mark of its [kind], else the first letter of [name]. */
data class PaneTile(val pane: String?, val kind: ProgramKind, val name: String, @DrawableRes val icon: Int?)

/**
 * A tab's panes as Rex shows them: the tile of [front], and the tiles of up to two of [behind] stacked behind
 * it, each smaller than the one in front of it, with its top showing above that one.
 *
 * The glyph takes the room of one tile, [height] tall and 1.3 times as wide, as in Rex. A stack is taller, and
 * its middle is the middle of that room, so tabs with and without splits line up in a list.
 *
 * When the tiles change, as when another pane comes to the front, each tile moves to its new place while the
 * stack from before fades into the new one.
 */
@Composable
fun ProgramGlyph(
    front: PaneTile,
    modifier: Modifier = Modifier,
    behind: List<PaneTile> = emptyList(),
    height: Dp = 32.dp,
) {
    val tiles = listOf(front) + behind.take(STACK_MAX - 1)
    val stack = remember { GlyphStack(tiles) }
    LaunchedEffect(tiles) { stack.show(tiles) }
    val shown = stack.shown
    val before = stack.before
    // During a change, the stack from before and the new one are a picture each, and the glyph is the two added
    // up, so no tile shows through another one, and the page does not show through a tile that both have.
    Box(
        modifier.glyphSize(height).stackRoom().graphicsLayer {
            if (stack.before != null) compositingStrategy = CompositingStrategy.Offscreen
        },
    ) {
        if (before != null) {
            Box(Modifier.matchParentSize().graphicsLayer { alpha = 1 - stack.progress }) {
                Tiles(before, before, shown, height) { stack.progress }
            }
        }
        Box(
            Modifier.matchParentSize().graphicsLayer {
                alpha = stack.progress
                if (stack.before != null) blendMode = BlendMode.Plus
            },
        ) {
            Tiles(shown, before ?: shown, shown, height) { stack.progress }
        }
    }
}

/** The tiles a glyph shows, and during a change the tiles it showed before. */
@Stable
private class GlyphStack(tiles: List<PaneTile>) {
    var shown by mutableStateOf(tiles)
        private set

    /** The tiles from before the change that is under way, or null. */
    var before: List<PaneTile>? by mutableStateOf(null)
        private set

    /** How far the change is, from 0 to 1. */
    var progress by mutableFloatStateOf(1f)
        private set

    /** Changes the glyph to [tiles]. A change that is under way ends at once. */
    suspend fun show(tiles: List<PaneTile>) {
        if (tiles == shown) return
        before = shown
        shown = tiles
        progress = 0f
        animate(0f, 1f, animationSpec = tween(CHANGE_MS)) { value, _ -> progress = value }
        before = null
    }
}

/**
 * [tiles] back to front, each [progress] of the way from its place in the stack [from] to its place in the
 * stack [to]. A tile that only one of the stacks has keeps its place there.
 */
@Composable
private fun BoxScope.Tiles(tiles: List<PaneTile>, from: List<PaneTile>, to: List<PaneTile>, height: Dp, progress: () -> Float) {
    for (tile in tiles.asReversed()) {
        val was = from.indexOf(tile)
        val now = to.indexOf(tile)
        val start = if (was < 0) stackPlace(now, to.size) else stackPlace(was, from.size)
        val end = if (now < 0) start else stackPlace(now, to.size)
        Tile(
            tile,
            height,
            Modifier.align(Alignment.TopCenter).graphicsLayer {
                val done = progress()
                val scale = lerp(start.scale, end.scale, done)
                transformOrigin = TransformOrigin(0.5f, 0f)
                scaleX = scale
                scaleY = scale
                // Whole pixels, so the tile's top edge is sharp.
                translationY = (overhang(size.height) + (lerp(start.top, end.top, done) * size.height).roundToInt()).toFloat()
            },
        )
    }
}

/**
 * Where a tile is in a glyph: its size as a share of the front tile's, and how far its top is below the top of
 * the glyph's room, as a share of the front tile's height.
 */
internal class StackPlace(val scale: Float, val top: Float)

/** The place of the tile in [slot] of a stack of [count] tiles, where slot 0 is the front. */
internal fun stackPlace(slot: Int, count: Int): StackPlace = StackPlace(STACK_SCALE.pow(slot), rise(count - 1) / 2 - rise(slot))

/**
 * Lays the tiles out in the glyph's room and as far above and below it as the tallest stack reaches, so a
 * layer that holds a stack holds all of it.
 */
private fun Modifier.stackRoom(): Modifier = layout { measurable, constraints ->
    val over = overhang(constraints.maxHeight.toFloat())
    val placeable = measurable.measure(Constraints.fixed(constraints.maxWidth, constraints.maxHeight + 2 * over))
    layout(constraints.maxWidth, constraints.maxHeight) { placeable.place(0, -over) }
}

/** How far the tallest stack reaches above the room of a tile [tileHeight] pixels tall, and as far below it. */
private fun overhang(tileHeight: Float): Int = ceil(tileHeight * rise(STACK_MAX - 1) / 2).toInt()

/** How far the top of the tile in [slot] is above the front tile's, as a share of the front tile's height. */
private fun rise(slot: Int): Float = STACK_PEEK * (1 - STACK_SCALE.pow(slot)) / (1 - STACK_SCALE)

/** The most tiles a stack shows, as in Rex's vertical tabs. */
internal const val STACK_MAX = 3

/** The size of a tile behind another, as a share of the one in front of it. */
private const val STACK_SCALE = 5f / 6f

/** How much of a tile shows above the tile in front of it, as a share of that tile's height. */
private const val STACK_PEEK = 1f / 6f

/** How long a change of a glyph's tiles takes. */
private const val CHANGE_MS = 180

private const val TILE_ASPECT = 1.3f

/** The room a [ProgramGlyph] of [height] takes in a row. */
fun Modifier.glyphSize(height: Dp): Modifier = size(width = height * TILE_ASPECT, height = height)

/** One program's logo on its coloured tile. */
@Composable
private fun Tile(tile: PaneTile, height: Dp, modifier: Modifier = Modifier) {
    val colors = when {
        tile.icon != null -> logoColors[tile.icon] ?: plainColors
        tile.kind == ProgramKind.Shell -> shellColors
        else -> plainColors
    }
    Box(
        modifier.glyphSize(height).drawWithCache { drawTile(colors.tile) },
        contentAlignment = Alignment.Center,
    ) {
        when {
            tile.icon != null -> RaxIcon(tile.icon, null, tint = colors.logo, size = height * 0.56f)
            tile.kind == ProgramKind.Shell -> RaxIcon(R.drawable.ic_terminal, null, tint = colors.logo, size = height * 0.62f)
            else -> Text(
                tile.name.trim().firstOrNull()?.uppercase() ?: "?",
                Modifier.clearAndSetSemantics {},
                style = TextStyle(
                    fontFamily = TextFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = (height.value * 0.45f).sp,
                ),
                color = colors.logo,
            )
        }
    }
}

/**
 * The tile in [color] the way Rex draws it: a faint dark line around it, a soft light from the top
 * centre, and a thin light rim inside the edge that is brightest at the top. The brushes are made
 * once per size, and a redraw only draws them.
 */
private fun CacheDrawScope.drawTile(color: Color): DrawResult {
    val ring = size.height * 0.016f
    val rim = size.height * 0.03f
    val radius = size.height * 0.27f
    val tileOffset = Offset(ring, ring)
    val tileSize = Size(size.width - 2 * ring, size.height - 2 * ring)
    val tileRadius = CornerRadius(radius - ring)
    val light = Brush.radialGradient(
        listOf(Color.White.copy(alpha = 0.22f), Color.Transparent),
        center = Offset(size.width / 2, 0f),
        radius = size.height * 0.8f,
    )
    val rimBrush = Brush.verticalGradient(
        0f to Color.White.copy(alpha = 0.3f),
        0.5f to Color.White.copy(alpha = 0.1f),
        1f to Color.White.copy(alpha = 0.16f),
        startY = ring,
        endY = size.height - ring,
    )
    val rimOffset = tileOffset + Offset(rim / 2, rim / 2)
    val rimSize = Size(tileSize.width - rim, tileSize.height - rim)
    val rimRadius = CornerRadius(radius - ring - rim / 2)
    val rimStroke = Stroke(rim)

    return onDrawBehind {
        drawRoundRect(Color.Black.copy(alpha = 0.28f), cornerRadius = CornerRadius(radius))
        drawRoundRect(color, tileOffset, tileSize, tileRadius)
        drawRoundRect(light, tileOffset, tileSize, tileRadius)
        drawRoundRect(rimBrush, rimOffset, rimSize, rimRadius, style = rimStroke)
    }
}
