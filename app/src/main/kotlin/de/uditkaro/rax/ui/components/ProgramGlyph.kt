package de.uditkaro.rax.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.DrawResult
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import de.uditkaro.rax.R
import de.uditkaro.rax.theme.TextFamily
import kotlin.math.pow

/** What kind of program a pane runs, which decides the mark next to its name. */
enum class ProgramKind { Shell, Agent, Editor, Other }

/** What a pane's tile shows: the logo [icon], else the mark of its [kind], else the first letter of [name]. */
data class PaneTile(val kind: ProgramKind, val name: String, @DrawableRes val icon: Int?)

/**
 * A tab's panes as Rex shows them: the tile of [front], and the tiles of up to two of [behind] stacked behind
 * it, each smaller than the one in front of it, with its top showing above that one.
 *
 * The glyph takes the room of one tile, [height] tall and 1.3 times as wide, as in Rex. A stack is taller, and
 * its middle is the middle of that room, so tabs with and without splits line up in a list.
 */
@Composable
fun ProgramGlyph(
    front: PaneTile,
    modifier: Modifier = Modifier,
    behind: List<PaneTile> = emptyList(),
    height: Dp = 32.dp,
) {
    val tiles = listOf(front) + behind.take(STACK_MAX - 1)
    val heights = List(tiles.size) { height * STACK_SCALE.pow(it) }
    // How far each tile's top is above the front tile's.
    val rises = heights.runningFold(0.dp) { rise, tileHeight -> rise + tileHeight * STACK_PEEK }
    val stackRise = rises[tiles.lastIndex]
    Box(modifier.glyphSize(height).requiredHeight(height + stackRise)) {
        for (i in tiles.indices.reversed()) {
            Tile(tiles[i], heights[i], Modifier.align(Alignment.TopCenter).offset(y = stackRise - rises[i]))
        }
    }
}

/** The most tiles a stack shows, as in Rex's vertical tabs. */
private const val STACK_MAX = 3

/** The size of a tile behind another, as a share of the one in front of it. */
private const val STACK_SCALE = 5f / 6f

/** How much of a tile shows above the tile in front of it, as a share of that tile's height. */
private const val STACK_PEEK = 1f / 6f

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
