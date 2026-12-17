package de.uditkaro.rax.ui.terminal

import de.uditkaro.rax.rex.LayoutNode
import de.uditkaro.rax.rex.WindowView
import kotlin.math.roundToInt

/**
 * The panes of one tab that a wide screen shows at once, in Rex's layout: the tiled layer first, then the floating
 * ones, back to front. A zoomed pane is the only one of its layer, and a zoomed floating pane is the only one of
 * the tab.
 */
data class TabPanes(val layers: List<Layer>, val unplaced: String? = null) {
    /** [bounds] is null for the tiled layer, else the layer's left, top, width and height as shares of the tab's area. */
    data class Layer(val layout: LayoutNode, val bounds: List<Double>?)

    /** Every pane, in reading order, then [unplaced], a pane that is open and has no place in the layout yet. */
    val ids: List<String> get() = layers.flatMap { it.layout.blockIds() } + listOfNotNull(unplaced)
}

/**
 * The panes a wide screen shows of [window], the tab of [blockId]. A pane the tab does not list yet, such as one a
 * split made a moment ago, opens without a place, and the tab's other panes stay as they are until the tab lists
 * it. Without a layout for the tab, as for a tab made a moment ago, the pane shows alone.
 */
fun tabPanesWith(window: WindowView?, blockId: String): TabPanes {
    val listed = window?.allBlocks.orEmpty().any { it.id == blockId }
    val panes = window?.let(::tabPanes)
    return when {
        panes == null -> TabPanes(listOf(TabPanes.Layer(LayoutNode(blockId = blockId), null)))
        listed -> panes
        else -> panes.copy(unplaced = blockId)
    }
}

/** A pane's place in an area, in pixels. [floating] panes are over the tiled ones. */
data class PaneBox(val id: String, val left: Int, val top: Int, val right: Int, val bottom: Int, val floating: Boolean = false)

/** The terminal panes of [window] that show at once. Null while the tab has none. */
fun tabPanes(window: WindowView): TabPanes? {
    val terminals = window.blocks.filter { it.isTerminal }.mapNotNull { it.id }.toSet()
    val shown = window.layers.orEmpty().filter { it.state != "minimized" }
    val zoomed = window.zoomedBlockId?.takeIf { it in terminals }
    // As in Rex's windows, a zoomed pane of the tiled layer fills it under the floating panes, and a zoomed
    // floating pane covers every layer.
    val tiledZoom = zoomed?.takeIf { id -> shown.firstOrNull { it.kind == "tiled" }?.blocks.orEmpty().any { it.id == id } }
    if (zoomed != null && tiledZoom == null) return TabPanes(listOf(TabPanes.Layer(LayoutNode(blockId = zoomed), null)))
    val layers = shown.mapIndexedNotNull { i, layer ->
        val own = layer.blocks.orEmpty().mapNotNull { it.id }.filter { it in terminals }
        val layout = tiledZoom?.takeIf { it in own }?.let { LayoutNode(blockId = it) }
            ?: layer.layout?.only(own.toSet()) ?: sideBySide(own) ?: return@mapIndexedNotNull null
        TabPanes.Layer(layout, layer.bounds?.takeIf { i > 0 && it.size == 4 })
    }
    return TabPanes(layers).takeIf { layers.isNotEmpty() }
}

/** This layout with only the panes in [ids]. A split that loses one side becomes its other side. */
private fun LayoutNode.only(ids: Set<String>): LayoutNode? {
    val split = split ?: return takeIf { blockId in ids }
    val before = split.before.only(ids)
    val after = split.after.only(ids)
    return when {
        before == null -> after
        after == null -> before
        else -> LayoutNode(split = split.copy(before = before, after = after))
    }
}

/** A layout for panes that came without one: next to each other, each as wide as the others. */
private fun sideBySide(ids: List<String>): LayoutNode? = when (ids.size) {
    0 -> null
    1 -> LayoutNode(blockId = ids.first())
    else -> LayoutNode(
        split = LayoutNode.Split(ratio = 1.0 / ids.size, before = LayoutNode(blockId = ids.first()), after = sideBySide(ids.drop(1))!!),
    )
}

/** Where each pane of [layout] goes in the area from ([left], [top]) to ([right], [bottom]), with [gap] between panes. */
fun paneBoxes(layout: LayoutNode, left: Int, top: Int, right: Int, bottom: Int, gap: Int): List<PaneBox> {
    val split = layout.split ?: return listOfNotNull(layout.blockId?.let { PaneBox(it, left, top, right, bottom) })
    val ratio = split.ratio.coerceIn(0.0, 1.0)
    return if (split.direction == "vertical") {
        val cut = top + ((bottom - top - gap) * ratio).roundToInt().coerceAtLeast(0)
        paneBoxes(split.before, left, top, right, cut, gap) + paneBoxes(split.after, left, minOf(cut + gap, bottom), right, bottom, gap)
    } else {
        val cut = left + ((right - left - gap) * ratio).roundToInt().coerceAtLeast(0)
        paneBoxes(split.before, left, top, cut, bottom, gap) + paneBoxes(split.after, minOf(cut + gap, right), top, right, bottom, gap)
    }
}

/**
 * Where each pane of [panes] goes in an area [width] by [height], with [gap] between the panes of a layer. The
 * panes of a floating layer come after those of the layers under it. The unplaced pane gets no box.
 */
fun tabBoxes(panes: TabPanes, width: Int, height: Int, gap: Int): List<PaneBox> = panes.layers.flatMap { layer ->
    val bounds = layer.bounds ?: return@flatMap paneBoxes(layer.layout, 0, 0, width, height, gap)
    val left = (bounds[0] * width).roundToInt().coerceIn(0, width)
    val top = (bounds[1] * height).roundToInt().coerceIn(0, height)
    val right = ((bounds[0] + bounds[2]) * width).roundToInt().coerceIn(left, width)
    val bottom = ((bounds[1] + bounds[3]) * height).roundToInt().coerceIn(top, height)
    paneBoxes(layer.layout, left, top, right, bottom, gap).map { it.copy(floating = true) }
}
