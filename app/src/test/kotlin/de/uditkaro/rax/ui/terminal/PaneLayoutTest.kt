package de.uditkaro.rax.ui.terminal

import de.uditkaro.rax.rex.BlockView
import de.uditkaro.rax.rex.LayerView
import de.uditkaro.rax.rex.LayoutNode
import de.uditkaro.rax.rex.WindowView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PaneLayoutTest {
    private fun leaf(id: String) = LayoutNode(blockId = id)

    private fun split(before: LayoutNode, after: LayoutNode, ratio: Double = 0.5, vertical: Boolean = false) =
        LayoutNode(split = LayoutNode.Split(direction = if (vertical) "vertical" else "horizontal", ratio = ratio, before = before, after = after))

    private fun terminal(id: String) = BlockView(id = id)

    private fun tiled(layout: LayoutNode?, vararg ids: String) = LayerView(layout = layout, blocks = ids.map(::terminal))

    @Test
    fun aSplitSharesTheAreaByItsRatioWithAGapBetweenThePanes() {
        // One pane on the left, two on the right, the upper one 40% of the height.
        val layout = split(leaf("a"), split(leaf("b"), leaf("c"), ratio = 0.4, vertical = true), ratio = 0.5)
        val boxes = paneBoxes(layout, left = 0, top = 0, right = 1008, bottom = 808, gap = 8)
        assertEquals(
            listOf(
                PaneBox("a", 0, 0, 500, 808),
                PaneBox("b", 508, 0, 1008, 320),
                PaneBox("c", 508, 328, 1008, 808),
            ),
            boxes,
        )
    }

    @Test
    fun aTabsPanesKeepItsLayoutWithoutThePanesThatAreNotTerminals() {
        val web = BlockView(id = "web", creator = "com.example.browser")
        val layout = split(leaf("a"), split(leaf("web"), leaf("b"), vertical = true))
        val window = WindowView(id = "w", layers = listOf(LayerView(layout = layout, blocks = listOf(terminal("a"), web, terminal("b")))))
        assertEquals(TabPanes(listOf(TabPanes.Layer(split(leaf("a"), leaf("b")), null))), tabPanes(window))
    }

    @Test
    fun aZoomedPaneShowsAlone() {
        val window = WindowView(id = "w", zoomedBlockId = "b", layers = listOf(tiled(split(leaf("a"), leaf("b")), "a", "b")))
        assertEquals(listOf("b"), tabPanes(window)?.ids)
    }

    @Test
    fun aZoomedTiledPaneFillsItsLayerUnderTheFloatingPanes() {
        val floating = LayerView(kind = "floating", bounds = listOf(0.25, 0.25, 0.5, 0.5), blocks = listOf(terminal("f")))
        val window = WindowView(id = "w", zoomedBlockId = "b", layers = listOf(tiled(split(leaf("a"), leaf("b")), "a", "b"), floating))
        assertEquals(listOf("b", "f"), tabPanes(window)?.ids)
    }

    @Test
    fun aZoomedFloatingPaneShowsAlone() {
        val floating = LayerView(kind = "floating", bounds = listOf(0.25, 0.25, 0.5, 0.5), blocks = listOf(terminal("f")))
        val window = WindowView(id = "w", zoomedBlockId = "f", layers = listOf(tiled(split(leaf("a"), leaf("b")), "a", "b"), floating))
        assertEquals(listOf("f"), tabPanes(window)?.ids)
    }

    @Test
    fun floatingPanesComeAfterTheTiledOnesAndMinimizedOnesAreLeftOut() {
        val floating = LayerView(kind = "floating", bounds = listOf(0.25, 0.25, 0.5, 0.5), blocks = listOf(terminal("f")))
        val minimized = LayerView(kind = "floating", state = "minimized", bounds = listOf(0.0, 0.0, 0.5, 0.5), layout = leaf("m"), blocks = listOf(terminal("m")))
        val window = WindowView(id = "w", layers = listOf(tiled(leaf("a"), "a"), floating, minimized))
        val panes = tabPanes(window)!!
        assertEquals(listOf("a", "f"), panes.ids)
        assertNull(panes.layers[0].bounds)
        assertEquals(listOf(0.25, 0.25, 0.5, 0.5), panes.layers[1].bounds)
    }

    @Test
    fun aFloatingLayerTakesItsShareOfTheAreaOverTheTiledPanes() {
        val panes = TabPanes(
            listOf(
                TabPanes.Layer(split(leaf("a"), leaf("b")), null),
                TabPanes.Layer(leaf("f"), listOf(0.25, 0.5, 0.5, 0.75)),
            ),
        )
        assertEquals(
            listOf(
                PaneBox("a", 0, 0, 496, 400),
                PaneBox("b", 504, 0, 1000, 400),
                // A layer that reaches past the area ends at its edge.
                PaneBox("f", 250, 200, 750, 400, floating = true),
            ),
            tabBoxes(panes, width = 1000, height = 400, gap = 8),
        )
    }

    @Test
    fun aTabWithoutTerminalPanesHasNone() {
        val window = WindowView(id = "w", layers = listOf(LayerView(layout = leaf("web"), blocks = listOf(BlockView(id = "web", creator = "com.example.browser")))))
        assertNull(tabPanes(window))
    }
}
