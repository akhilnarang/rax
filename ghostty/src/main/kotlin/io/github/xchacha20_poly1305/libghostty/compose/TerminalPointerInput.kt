package io.github.xchacha20_poly1305.libghostty.compose

import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.DecayAnimationSpec
import androidx.compose.animation.core.animateDecay
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.isTertiaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import io.github.xchacha20_poly1305.libghostty.GhosttyMods
import io.github.xchacha20_poly1305.libghostty.GhosttyMouseAction
import io.github.xchacha20_poly1305.libghostty.GhosttyMouseButton
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

internal fun Modifier.terminalPointerInput(
    controller: TerminalController,
    focusRequester: FocusRequester,
    decay: DecayAnimationSpec<Float>,
): Modifier = pointerInput(controller, decay) {
    coroutineScope {
        var fling: Job? = null
        var lastClick: Pair<Long, Offset>? = null
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent()
                if (event.type != PointerEventType.Press) continue
                val down = event.changes.firstOrNull { it.pressed && !it.previousPressed } ?: continue
                fling?.cancel()
                // A press anywhere closes the toolbar of a long press on an empty cell, which has no selection to
                // clear, and a tap that closes it does nothing more.
                val closedToolbar = !controller.selectionActive && controller.textToolbarShown
                if (closedToolbar) controller.hideTextToolbar()
                if (down.type == PointerType.Mouse) {
                    val previous = lastClick
                    val doubleClick = previous != null &&
                            down.uptimeMillis - previous.first < viewConfiguration.doubleTapTimeoutMillis &&
                            (down.position - previous.second).getDistance() < viewConfiguration.touchSlop
                    lastClick = down.uptimeMillis to down.position
                    mouseGesture(controller, focusRequester, event, down, doubleClick)
                } else {
                    val velocity = touchGesture(controller, focusRequester, down, closedToolbar)
                    if (velocity != 0f) {
                        fling = this@coroutineScope.launch {
                            fling(controller, velocity, down.position, decay)
                        }
                    }
                }
            }
        }
    }
}.pointerInput(controller) {
    awaitPointerEventScope {
        // High resolution wheels and touchpads report a notch in fractions; whole rows scroll as they add up.
        var pendingRows = 0f
        while (true) {
            val event = awaitPointerEvent()
            if (event.type != PointerEventType.Scroll) continue
            val change = event.changes.firstOrNull() ?: continue
            val delta = change.scrollDelta.y
            if (delta == 0f) continue
            if (pendingRows != 0f && (pendingRows > 0) != (delta > 0)) pendingRows = 0f
            pendingRows += delta * WHEEL_SCROLL_ROWS
            val rows = pendingRows.toInt()
            pendingRows -= rows
            controller.scrollContent(rows, controller.cellAt(change.position))
            change.consume()
        }
    }
}

private fun PointerEvent.mods(): Int {
    var mods = 0
    if (keyboardModifiers.isShiftPressed) {
        mods = mods or GhosttyMods.SHIFT
    }
    if (keyboardModifiers.isCtrlPressed) {
        mods = mods or GhosttyMods.CTRL
    }
    return mods
}

/** A mouse press until its buttons are all released. */
private suspend fun AwaitPointerEventScope.mouseGesture(
    controller: TerminalController,
    focusRequester: FocusRequester,
    downEvent: PointerEvent,
    down: PointerInputChange,
    doubleClick: Boolean,
) {
    down.consume()
    focusRequester.requestFocus()
    val button = when {
        downEvent.buttons.isPrimaryPressed -> GhosttyMouseButton.LEFT
        downEvent.buttons.isSecondaryPressed -> GhosttyMouseButton.RIGHT
        downEvent.buttons.isTertiaryPressed -> GhosttyMouseButton.MIDDLE
        else -> return
    }
    val start = controller.cellAt(down.position)
    if (controller.isMouseTracking && !downEvent.keyboardModifiers.isShiftPressed) {
        controller.sendMouse(GhosttyMouseAction.PRESS, button, start, downEvent.mods())
        var last = start
        while (true) {
            val event = awaitPointerEvent()
            val change = event.changes.firstOrNull { it.id == down.id } ?: event.changes.first()
            change.consume()
            val cell = controller.cellAt(change.position)
            if (!change.pressed) {
                controller.sendMouse(GhosttyMouseAction.RELEASE, button, cell, event.mods())
                return
            }
            if (cell != last) {
                controller.sendMouse(GhosttyMouseAction.MOTION, button, cell, event.mods())
                last = cell
            }
        }
    }

    when (button) {
        GhosttyMouseButton.RIGHT -> {
            controller.contextMenuAt = down.position
            awaitRelease(down)
        }

        GhosttyMouseButton.MIDDLE -> {
            controller.paste()
            awaitRelease(down)
        }

        else -> {
            val cell = controller.selectionCellAt(down.position)
            val modifiers = downEvent.keyboardModifiers
            if (modifiers.isCtrlPressed || modifiers.isMetaPressed) {
                controller.linkAt(cell)?.let(controller::openLink)
                awaitRelease(down)
                return
            }
            if (doubleClick) {
                controller.selectWord(cell.column, cell.row)
                awaitRelease(down)
                return
            }
            var dragged = false
            controller.startSelectionDrag(cell)
            try {
                while (true) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull { it.id == down.id } ?: return
                    change.consume()
                    if (!change.pressed) break
                    if (!dragged && (change.position - down.position).getDistance() < viewConfiguration.touchSlop) {
                        continue
                    }
                    dragged = true
                    controller.dragSelectionTo(change.position)
                }
            } finally {
                controller.endSelectionDrag()
            }
            if (!dragged && controller.selectionActive) {
                controller.clearSelection()
            }
        }
    }
}

private suspend fun AwaitPointerEventScope.awaitRelease(down: PointerInputChange) {
    while (true) {
        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: return
        change.consume()
        if (!change.pressed) return
    }
}

/** A touch gesture until every finger is up; returns the fling velocity of a scroll, in pixels per second. */
private suspend fun AwaitPointerEventScope.touchGesture(
    controller: TerminalController,
    focusRequester: FocusRequester,
    down: PointerInputChange,
    closedToolbar: Boolean,
): Float {
    if (controller.selectionVisible && dragSelectionHandle(controller, down)) return 0f

    // The tracker sees every move from the down on, so a quick flick that barely passes the slop still has samples.
    val tracker = VelocityTracker()
    tracker.addPointerInputChange(down)
    val start = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
        awaitTouchStart(down, tracker, viewConfiguration.touchSlop)
    } ?: TouchStart.LongPress
    return when (start) {
        TouchStart.Tap -> {
            if (closedToolbar) down.consume() else tap(controller, focusRequester, down)
            0f
        }

        is TouchStart.Scroll -> scroll(controller, down, start.slopCrossing, tracker)

        TouchStart.LongPress -> {
            longPress(controller, down)
            0f
        }

        // Out here, the long press timeout no longer runs, so a slow pinch stays a pinch.
        is TouchStart.Pinch -> {
            pinch(controller, start.event)
            0f
        }

        TouchStart.Lost -> 0f
    }
}

/** How a touch gesture turned out once the finger moved, lifted, or held still for the long press timeout. */
private sealed interface TouchStart {
    data object Tap : TouchStart

    /** The finger moved past the touch slop; [slopCrossing] is the move that took it there. */
    class Scroll(val slopCrossing: PointerInputChange) : TouchStart

    data object LongPress : TouchStart

    /** A second finger came down; [event] is the one it came down in. */
    class Pinch(val event: PointerEvent) : TouchStart

    /** The finger left the gesture without lifting, or the system took the touch. */
    data object Lost : TouchStart
}

/**
 * Whether the system took the touch, as it does for a back swipe that starts over the terminal. Compose reports that
 * as a lift that is already consumed.
 */
private fun PointerInputChange.takenBySystem() = !pressed && previousPressed && isConsumed

private suspend fun AwaitPointerEventScope.awaitTouchStart(
    down: PointerInputChange,
    tracker: VelocityTracker,
    slop: Float,
): TouchStart {
    while (true) {
        val event = awaitPointerEvent()
        if (event.changes.count { it.pressed } > 1) return TouchStart.Pinch(event)
        val change = event.changes.firstOrNull { it.id == down.id } ?: return TouchStart.Lost
        if (change.changedToUp()) return TouchStart.Tap
        if (change.takenBySystem()) return TouchStart.Lost
        tracker.addPointerInputChange(change)
        if ((change.position - down.position).getDistance() > slop) return TouchStart.Scroll(change)
    }
}

private fun tap(controller: TerminalController, focusRequester: FocusRequester, down: PointerInputChange) {
    down.consume()
    if (controller.selectionActive) {
        controller.clearSelection()
        return
    }
    focusRequester.requestFocus()
    controller.requestKeyboard()
    if (controller.isMouseTracking) {
        val cell = controller.cellAt(down.position)
        controller.sendMouse(GhosttyMouseAction.PRESS, GhosttyMouseButton.LEFT, cell)
        controller.sendMouse(GhosttyMouseAction.RELEASE, GhosttyMouseButton.LEFT, cell)
    }
}

/**
 * Scrolls with the finger from [slopCrossing] on; returns the release velocity. The distance covered within the slop
 * scrolls too, so the content keeps up with the finger from the start of the gesture.
 */
private suspend fun AwaitPointerEventScope.scroll(
    controller: TerminalController,
    down: PointerInputChange,
    slopCrossing: PointerInputChange,
    tracker: VelocityTracker,
): Float {
    val anchor = controller.cellAt(down.position)
    var pending = 0f
    var lastY = down.position.y
    var change = slopCrossing
    while (true) {
        change.consume()
        pending = controller.scrollBy(pending + lastY - change.position.y, anchor)
        lastY = change.position.y

        val event = awaitPointerEvent()
        if (event.changes.count { it.pressed } > 1) {
            pinch(controller, event)
            return 0f
        }
        change = event.changes.firstOrNull { it.id == down.id } ?: return 0f
        if (change.takenBySystem()) return 0f
        tracker.addPointerInputChange(change)
        if (!change.pressed) {
            change.consume()
            return -tracker.calculateVelocity().y
        }
    }
}

private suspend fun fling(
    controller: TerminalController,
    velocity: Float,
    position: Offset,
    decay: DecayAnimationSpec<Float>,
) {
    val cellHeight = controller.glyphs?.cellHeight?.toFloat() ?: return
    val anchor = controller.cellAt(position)
    // A program gets a gentler fling, at most half a screen: each row is a key or wheel report it must handle.
    val program = controller.scrollsProgram
    val limit = if (program) controller.rows / 2 * cellHeight else Float.MAX_VALUE
    var last = 0f
    var pending = 0f
    AnimationState(0f, if (program) velocity * PROGRAM_FLING_SCALE else velocity).animateDecay(decay) {
        val clamped = value.coerceIn(-limit, limit)
        pending = controller.scrollBy(pending + clamped - last, anchor)
        last = clamped
        if (clamped != value) cancelAnimation()
    }
}

/**
 * Zooms while two fingers are down: the drawing scales with the distance between them, and the font size changes
 * once they lift, since each new size lays out the grid again and resizes the program.
 */
private suspend fun AwaitPointerEventScope.pinch(controller: TerminalController, first: PointerEvent) {
    fun pressed(event: PointerEvent) = event.changes.filter { it.pressed }.takeIf { it.size >= 2 }

    val start = pressed(first) ?: return
    val initial = (start[0].position - start[1].position).getDistance()
    val pivot = (start[0].position + start[1].position) / 2f
    try {
        while (true) {
            val event = awaitPointerEvent()
            event.changes.forEach { it.consume() }
            val fingers = pressed(event) ?: return
            val scale = (fingers[0].position - fingers[1].position).getDistance() / initial
            if (scale.isFinite()) controller.pinchTo(scale, pivot)
        }
    } finally {
        controller.endPinch()
    }
}

/** Opens the link under a long press, or selects the word and lets the finger extend the selection. */
private suspend fun AwaitPointerEventScope.longPress(controller: TerminalController, down: PointerInputChange) {
    val cell = controller.selectionCellAt(down.position)
    controller.haptics.performHapticFeedback(HapticFeedbackType.LongPress)
    val link = controller.linkAt(cell)
    if (link != null) {
        controller.showLinkMenu(link)
        awaitRelease(down)
        return
    }
    if (!controller.selectWord(cell.column, cell.row)) {
        awaitRelease(down)
        controller.showTextToolbar(cell)
        return
    }
    // The selection keeps the whole word: dragging forward extends it from the word's start, and dragging back
    // from its end.
    val (wordStart, wordEnd) = controller.currentSelectionEnds() ?: (cell to cell)
    controller.startSelectionDrag(wordStart, wordEnd)
    try {
        var pastSlop = false
        while (true) {
            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
            change.consume()
            if (!change.pressed) break
            if (!pastSlop && (change.position - down.position).getDistance() < viewConfiguration.touchSlop) continue
            pastSlop = true
            controller.hideTextToolbar()
            controller.magnifierCenter = change.position
            controller.dragSelectionTo(change.position)
        }
    } finally {
        controller.endSelectionDrag()
        controller.magnifierCenter = Offset.Unspecified
    }
    controller.showTextToolbar(cell)
}

/** Drags a selection handle if [down] lands on one; returns whether it did. */
private suspend fun AwaitPointerEventScope.dragSelectionHandle(
    controller: TerminalController,
    down: PointerInputChange,
): Boolean {
    val (start, end) = SelectionHandles.anchors(controller)
    val (first, last) = controller.selectionEnds ?: return false
    val density = controller.density
    val radius = SelectionHandles.radius.value * density
    val slop = SelectionHandles.hitSlop.value * density
    val toStart = start?.let { (down.position - Offset(it.x - radius, it.y + radius)).getDistance() } ?: Float.POSITIVE_INFINITY
    val toEnd = end?.let { (down.position - Offset(it.x + radius, it.y + radius)).getDistance() } ?: Float.POSITIVE_INFINITY
    // Dragging a handle moves that end of the selection; the other end stays put as the anchor.
    var anchor = when {
        toEnd <= slop && toEnd <= toStart -> first
        toStart <= slop -> last
        else -> return false
    }
    down.consume()
    controller.hideTextToolbar()
    // The handle hangs below the text, so the finger is a row below the cell it moves.
    controller.startSelectionDrag(anchor, biasRows = 1)
    try {
        while (true) {
            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
            change.consume()
            if (!change.pressed) break
            controller.magnifierCenter = change.position - Offset(0f, controller.glyphs?.cellHeight?.toFloat() ?: 0f)
            controller.dragSelectionTo(change.position)
        }
    } finally {
        anchor = controller.endSelectionDrag() ?: anchor
        controller.magnifierCenter = Offset.Unspecified
    }
    controller.showTextToolbar(anchor)
    return true
}

private const val WHEEL_SCROLL_ROWS = 3
private const val PROGRAM_FLING_SCALE = 0.25f
