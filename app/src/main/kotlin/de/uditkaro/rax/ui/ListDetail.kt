package de.uditkaro.rax.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.scene.Scene
import androidx.navigation3.scene.SceneStrategy
import androidx.navigation3.scene.SceneStrategyScope
import androidx.navigation3.ui.NavDisplay
import de.uditkaro.rax.AppGraph
import de.uditkaro.rax.theme.Rax
import de.uditkaro.rax.ui.terminal.TerminalViewModel
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** What the list and the tab that is open next to it tell each other on a wide screen. */
@Stable
internal class Workspace {
    /** The open tab's screen, while it shows. */
    var terminal by mutableStateOf<TerminalViewModel?>(null)

    /** The open tab's actions are open. */
    var actions by mutableStateOf(false)

    /** The list is open over the tab, in a window too narrow for both next to each other. */
    var listOver by mutableStateOf(false)
}

/** A window with room for every pane of a tab at once, where the list shows next to the open tab or over it. */
@Composable
internal fun isWideWindow(): Boolean {
    val size = LocalWindowInfo.current.containerSize
    return with(LocalDensity.current) { size.width >= WIDE_WIDTH.roundToPx() && size.height >= WIDE_HEIGHT.roundToPx() }
}

/** A wide window with room for the list next to the open tab. In a narrower one the list opens over the tab. */
@Composable
internal fun fitsListBeside(): Boolean {
    val size = LocalWindowInfo.current.containerSize
    return with(LocalDensity.current) { size.width >= BESIDE_WIDTH.roundToPx() }
}

/** True for the screen that shows as the list next to an open tab, or over it. */
internal val LocalListBesideTab = compositionLocalOf { false }

/**
 * Shows a screen marked [list] as a list next to an open tab. It applies to a screen marked [detail] on top, with the
 * nearest screen marked [list] under it. Screens between the two, such as a host editor under a tab that a
 * notification opened, show again after the tab.
 */
internal class ListDetailStrategy(private val graph: AppGraph, private val workspace: Workspace) : SceneStrategy<NavKey> {
    override fun SceneStrategyScope<NavKey>.calculateScene(entries: List<NavEntry<NavKey>>): Scene<NavKey>? {
        val detail = entries.lastOrNull()?.takeIf { DETAIL in it.metadata } ?: return null
        val list = entries.dropLast(1).lastOrNull { LIST in it.metadata } ?: return null
        return ListDetailScene(graph, workspace, list, detail, entries.dropLast(1))
    }

    companion object {
        private const val LIST = "rax-list"
        private const val DETAIL = "rax-detail"

        fun list(): Map<String, Any> = mapOf(LIST to true)
        fun detail(): Map<String, Any> = mapOf(DETAIL to true)
    }
}

/**
 * [list] and [detail] on one screen. Its key stays the same when another tab opens, so the list stays as it is
 * and only the tab changes.
 */
private data class ListDetailScene(
    val graph: AppGraph,
    val workspace: Workspace,
    val list: NavEntry<NavKey>,
    val detail: NavEntry<NavKey>,
    override val previousEntries: List<NavEntry<NavKey>>,
) : Scene<NavKey> {
    override val key: Any = list.contentKey
    override val entries: List<NavEntry<NavKey>> = listOf(list, detail)

    // The list moves from the screen it filled to its place next to the tab, so the two screens fade.
    override val metadata: Map<String, Any> =
        NavDisplay.transitionSpec { fade() } + NavDisplay.popTransitionSpec { fade() } + NavDisplay.predictivePopTransitionSpec { fade() }

    override val content: @Composable () -> Unit = {
        ListDetail(graph, workspace, list = { list.Content() }, detail = { detail.Content() })
    }
}

private fun fade() = fadeIn(tween(FADE_MS)) togetherWith fadeOut(tween(FADE_MS))

/**
 * The list at the left of the tab while the window has room for both and the user has not hidden the list. In a
 * narrower window the list opens over the tab, on a dimmed screen. The tab gets its new width at once, so its
 * panes change size once, and slides to its place with the list.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ListDetail(graph: AppGraph, workspace: Workspace, list: @Composable () -> Unit, detail: @Composable () -> Unit) {
    val c = Rax.colors
    val settings by graph.settings.collectAsStateWithLifecycle()
    val beside = fitsListBeside()
    val docked = beside && settings?.listHidden != true
    LaunchedEffect(beside) {
        if (beside) workspace.listOver = false
    }
    val over = !beside && workspace.listOver
    BackHandler(enabled = over) { workspace.listOver = false }

    // How far the list is in, next to the tab and over it. Read only when the screen is laid out and drawn.
    val dock = animateFloatAsState(if (docked) 1f else 0f, tween(SLIDE_MS), label = "dock")
    val cover = animateFloatAsState(if (over) 1f else 0f, tween(SLIDE_MS), label = "cover")
    val leaving by remember { derivedStateOf { dock.value > 0f || cover.value > 0f } }
    val listShown = docked || over || leaving
    val scrim = BottomSheetDefaults.ScrimColor

    Layout(
        content = {
            // Under the list and its dim, the tab is out of reach, also for a screen reader.
            Box(if (over) Modifier.clearAndSetSemantics {} else Modifier) { detail() }
            Box(
                Modifier
                    .drawBehind { drawRect(scrim, alpha = cover.value) }
                    .then(if (over) Modifier.pointerInput(Unit) { detectTapGestures { workspace.listOver = false } } else Modifier),
            )
            // Over the tab, the list is a block of its own, clear of the edges of the screen.
            val block = if (beside) {
                Modifier
            } else {
                Modifier
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Start))
                    .padding(start = 8.dp, top = 4.dp, bottom = 8.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(c.backdrop)
                    // Taps between its rows do not close it.
                    .pointerInput(Unit) { detectTapGestures {} }
            }
            Box(block) {
                if (listShown) CompositionLocalProvider(LocalListBesideTab provides true, content = list)
            }
        },
        modifier = Modifier.fillMaxSize().background(c.backdrop),
    ) { (detailBox, scrimBox, listBox), constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val listWidth = min(LIST_WIDTH.roundToPx() + if (beside) 0 else 8.dp.roundToPx(), width)
        val listPlaceable = listBox.measure(Constraints.fixed(listWidth, height))
        val detailPlaceable = detailBox.measure(Constraints.fixed(width - if (docked) listWidth else 0, height))
        val scrimPlaceable = scrimBox.measure(Constraints.fixed(width, height))
        layout(width, height) {
            detailPlaceable.place((dock.value * listWidth).roundToInt(), 0)
            scrimPlaceable.place(0, 0)
            listPlaceable.place(((max(dock.value, cover.value) - 1f) * listWidth).roundToInt(), 0)
        }
    }
}

private val WIDE_WIDTH = 600.dp
private val WIDE_HEIGHT = 480.dp
private val BESIDE_WIDTH = 840.dp
private val LIST_WIDTH = 360.dp
private const val FADE_MS = 200
private const val SLIDE_MS = 260
