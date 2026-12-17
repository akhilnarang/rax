package de.uditkaro.rax.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import de.uditkaro.rax.R
import de.uditkaro.rax.theme.Rax
import kotlin.math.PI
import kotlin.math.cos

/** Three dots that light up one after another, as Rex shows a tab whose program is working. */
@Composable
fun WorkingDots(modifier: Modifier = Modifier) {
    val color = Rax.colors.textSecondary
    val label = stringResource(R.string.status_working)
    val phase by rememberInfiniteTransition(label = "working").animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(WAVE_MS, easing = LinearEasing), RepeatMode.Restart),
        label = "wave",
    )
    // The phase is read while drawing, so a frame of the wave draws the dots again and composes nothing.
    // Their own layer keeps that redraw to the dots, and the row and card around them are not drawn again.
    Canvas(modifier.size(width = DOT * 3 + GAP * 2, height = DOT).semantics { contentDescription = label }.graphicsLayer()) {
        val radius = DOT.toPx() / 2
        val step = (DOT + GAP).toPx()
        for (i in 0 until 3) {
            // Each dot follows the one before it by a fifth of the wave.
            val at = (phase - i * 0.2f).mod(1f)
            val lit = (1 + cos(2 * PI * at).toFloat()) / 2
            drawCircle(color, radius, Offset(radius + i * step, radius), alpha = DIM + (1 - DIM) * lit)
        }
    }
}

private val DOT = 4.5.dp
private val GAP = 3.dp
private const val WAVE_MS = 1200
private const val DIM = 0.3f
