package de.uditkaro.rax.ui.terminal

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateIntAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.coerceAtLeast
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.uditkaro.rax.AppGraph
import de.uditkaro.rax.R
import de.uditkaro.rax.activeTheme
import de.uditkaro.rax.data.Settings
import de.uditkaro.rax.theme.Rax
import de.uditkaro.rax.theme.RexTheme
import de.uditkaro.rax.ui.Screen
import de.uditkaro.rax.ui.SystemActions
import de.uditkaro.rax.ui.tailnet.rememberTailnetSignIn
import io.github.xchacha20_poly1305.libghostty.compose.GhosttyJumpToBottomButton
import io.github.xchacha20_poly1305.libghostty.compose.GhosttyTerminal
import io.github.xchacha20_poly1305.libghostty.compose.GhosttyTerminalState
import io.github.xchacha20_poly1305.libghostty.compose.rememberGhosttyTerminalState

/**
 * An open tab on a wide screen: every pane of it at once, each in its own block, in Rex's layout. The pane that
 * was touched last gets the keys. The key bar comes only with the keyboard, so the panes reach down to the
 * navigation bar.
 *
 * While the list shows next to the tab ([listDocked]), the tab's row there has its name and its actions. Otherwise
 * a bar over the first pane has them, and its button shows the list. [actions] says whether the actions are open.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WideTerminalScreen(
    graph: AppGraph,
    system: SystemActions,
    vm: TerminalViewModel,
    listDocked: Boolean,
    onShowList: () -> Unit,
    actions: Boolean,
    onActions: (Boolean) -> Unit,
    onBack: () -> Unit,
    open: (Screen) -> Unit,
) {
    val settings by graph.settings.collectAsStateWithLifecycle()
    val themes by graph.themes.collectAsStateWithLifecycle()
    val header by vm.header.collectAsStateWithLifecycle()
    val target by vm.target.collectAsStateWithLifecycle()
    val panes by vm.panes.collectAsStateWithLifecycle()
    val tabPanes by vm.tabPanes.collectAsStateWithLifecycle()
    val working by vm.working.collectAsStateWithLifecycle()
    val signIn = rememberTailnetSignIn(graph)
    val s = settings ?: return
    val theme = activeTheme(s, themes ?: return)
    LaunchedEffect(vm, theme) { vm.setTheme(theme.terminal.toPane(theme.dark)) }
    val font = rememberTerminalFont(graph, s.fontId)
    val window = LocalActivity.current?.window

    // Each pane's terminal, by block ID, while the pane is on screen.
    val terminals = remember { mutableStateMapOf<String, GhosttyTerminalState>() }
    // The terminal that gets the keys.
    val terminal = terminals[target?.blockId]
    val hideKeyboard: () -> Unit = { terminal?.hideKeyboard(window) }

    val textBox = vm.textBox
    // The pane whose terminal has the input focus.
    var focused by remember { mutableStateOf<String?>(null) }

    OnScreen(vm)
    DisposableEffect(vm) {
        onDispose { onActions(false) }
    }

    val pane = panes[target?.blockId]
    val view = paneView(vm, pane)
    val hasScreen = paneSession(pane) != null && font != null
    // Keys reach the pane while it shows, and while it reconnects, when they wait for the connection.
    val typing = hasScreen && view.takesInput
    val message = view.isMessage
    LaunchedEffect(message) {
        if (message) hideKeyboard()
    }

    val imeVisible = WindowInsets.isImeVisible
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    // A keyboard that a dialog's text field opened types into the dialog, whose window has the focus.
    val terminalKeyboard = imeVisible && hasScreen && focused != null && windowFocused
    val bar = textBox.open || terminalKeyboard
    val closeTextBox: () -> Unit = {
        textBox.open = false
        // An open keyboard types into the terminal again, with the terminal's own input.
        if (imeVisible) terminal?.showKeyboard() else terminal?.focusTerminal()
    }
    // Back with the keyboard down closes the text box, which keeps its text, and does not leave the tab.
    BackHandler(enabled = textBox.open) { closeTextBox() }
    val onAction: (PaneAction) -> Unit = { action ->
        when (action) {
            PaneAction.Retry -> vm.retry()
            PaneAction.SignIn -> signIn()
            PaneAction.AllowLocalNetwork -> system.askLocalNetwork()
        }
    }
    val density = LocalDensity.current
    var barHeight by remember { mutableIntStateOf(0) }
    // The height of the bar with the tab's name, which grows with the font size.
    var tabBarHeight by remember { mutableIntStateOf(with(density) { TAB_BAR_HEIGHT.roundToPx() }) }
    val ime = WindowInsets.ime
    val navigationBars = WindowInsets.navigationBars
    val belowBar = remember(ime, navigationBars) { ime.union(navigationBars).only(WindowInsetsSides.Bottom) }
    // How much of the bottom of the screen the bar and the keyboard cover. The panes keep their sizes, so their
    // programs get no resize, and each pane's rows move up as far as its last line and its cursor need.
    val covered = { if (bar) barHeight + belowBar.getBottom(density) else 0 }
    // The panes end where the navigation bar starts.
    val below = maxOf(WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding(), EDGE)
    val sides = WindowInsets.safeDrawing.only(if (listDocked) WindowInsetsSides.End else WindowInsetsSides.Horizontal)

    Box(Modifier.fillMaxSize().windowInsetsPadding(sides)) {
        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.statusBars)
                .padding(start = if (listDocked) 0.dp else EDGE, top = 4.dp, end = EDGE, bottom = below)
                // Keeps panes that move up from drawing over the status bar.
                .clipToBounds(),
        ) {
            val width = constraints.maxWidth
            val height = constraints.maxHeight
            val gap = with(density) { PANE_GAP.roundToPx() }
            val belowPanes = with(density) { below.roundToPx() }
            val boxes = remember(tabPanes, width, height, gap) { tabPanes?.let { tabBoxes(it, width, height, gap) }.orEmpty() }
            // The bar with the tab's name is over the first pane, which leaves it room.
            val barInset = if (listDocked) PANE_PADDING else EDGE * 2 + with(density) { tabBarHeight.toDp() }
            // While the keyboard covers the pane that gets the keys, the panes move up until that pane is clear of
            // it or reaches the top. A change of pane moves them over a moment.
            val keysBox = boxes.firstOrNull { it.id == target?.blockId }
            val keysTop by animateIntAsState(keysBox?.top ?: 0, label = "keysTop")
            val keysBelow by animateIntAsState(keysBox?.let { height - it.bottom } ?: 0, label = "keysBelow")
            val lift = { (covered() - keysBelow - belowPanes).coerceIn(0, keysTop.coerceAtLeast(0)) }
            // Read where the panes are laid out, so a placement made once follows the keyboard and the bar.
            val currentLift by rememberUpdatedState(lift)
            val currentCovered by rememberUpdatedState(covered)

            if (boxes.isEmpty()) {
                // The tab's layout has not arrived, or the computer is gone.
                PaneFrame(Color(theme.terminal.background), floating = false, Modifier.fillMaxSize()) {
                    PaneOverlay(
                        view = paneView(vm, null),
                        hostName = vm.live?.host?.name.orEmpty(),
                        hasScreen = false,
                        onAction = onAction,
                        onUseHere = {},
                        onBack = onBack,
                    )
                }
            }
            boxes.forEachIndexed { i, box ->
                key(box.id) {
                    val state = rememberGhosttyTerminalState()
                    DisposableEffect(state) {
                        terminals[box.id] = state
                        onDispose {
                            terminals.remove(box.id)
                            if (focused == box.id) focused = null
                        }
                    }
                    PaneBlock(
                        graph = graph,
                        vm = vm,
                        pane = panes[box.id],
                        state = state,
                        keys = box.id == target?.blockId,
                        floating = box.floating,
                        theme = theme,
                        font = font,
                        fontSize = s.fontSize,
                        topInset = if (i == 0) barInset else PANE_PADDING,
                        covered = remember(box, height, belowPanes) { { currentCovered() - (height - box.bottom) - belowPanes - currentLift() } },
                        showImeOnTap = !textBox.open,
                        onFocus = { has ->
                            if (has) {
                                focused = box.id
                                vm.focus(box.id)
                            } else if (focused == box.id) {
                                focused = null
                            }
                        },
                        onAction = onAction,
                        onBack = onBack,
                        open = open,
                        modifier = remember(box) { Modifier.placed(box) { currentLift() } },
                    )
                }
            }

            if (!listDocked) {
                val first = boxes.firstOrNull()
                TabBar(
                    vm = vm,
                    header = header,
                    currentWindowId = target?.windowId,
                    working = working,
                    leadIcon = R.drawable.ic_left_panel_open,
                    leadLabel = stringResource(R.string.list_show),
                    onLead = onShowList,
                    onActions = { onActions(true) },
                    modifier = Modifier
                        .offset { IntOffset(0, -lift()) }
                        .padding(EDGE)
                        .widthIn(max = (with(density) { (first?.let { it.right - it.left } ?: width).toDp() } - EDGE * 2).coerceAtLeast(0.dp))
                        .onSizeChanged { tabBarHeight = it.height }
                        .heightIn(min = TAB_BAR_HEIGHT),
                    fill = false,
                )
            }
        }

        // The text box stays while the keys move to a pane whose terminal is not here yet.
        if (textBox.open || (bar && terminal != null)) {
            Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().windowInsetsPadding(belowBar)) {
                val measured = Modifier.onSizeChanged { barHeight = it.height }
                if (textBox.open) {
                    TextBox(
                        state = textBox,
                        terminal = terminal,
                        // Text that waits for the connection could be dropped, and it would be gone from the box.
                        enabled = hasScreen && view == PaneView.Live,
                        takesInput = vm::keysTakeInput,
                        onFiles = vm::send,
                        onClose = closeTextBox,
                        modifier = measured,
                    )
                } else if (terminal != null) {
                    KeyBar(terminal = terminal, enabled = typing, onHideKeyboard = hideKeyboard, modifier = measured)
                }
            }
        }
    }

    PaneSheets(graph, vm, header, target, actions, onActions, onTextBox = { textBox.open = true }, onLeave = onBack)
}

/** One pane in its block. [covered] gives how many pixels of the block's bottom the keyboard covers. */
@Composable
private fun PaneBlock(
    graph: AppGraph,
    vm: TerminalViewModel,
    pane: OpenPane?,
    state: GhosttyTerminalState,
    keys: Boolean,
    floating: Boolean,
    theme: RexTheme,
    font: FontFamily?,
    fontSize: Float,
    topInset: Dp,
    covered: () -> Int,
    showImeOnTap: Boolean,
    onFocus: (Boolean) -> Unit,
    onAction: (PaneAction) -> Unit,
    onBack: () -> Unit,
    open: (Screen) -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = Rax.colors
    val density = LocalDensity.current
    val session = paneSession(pane)
    val view = paneView(vm, pane)
    val hasScreen = session != null && font != null
    // Pinch zoom stays in the sizes the settings keep.
    state.fontSizeRangeSp = Settings.FONT_SIZES
    // Images from the keyboard, and files pasted from the clipboard, go to the computer.
    state.onReceiveContent = { vm.send(listOf(it.uri), it.release) }
    // Under a message the last screen still scrolls, but a tap there opens no keyboard.
    state.showImeOnTap = showImeOnTap && !view.isMessage
    // As in Rex's windows, the panes that do not get the keys are fainter.
    val alpha by animateFloatAsState(if (keys) 1f else UNFOCUSED_ALPHA, label = "pane")
    val padding = with(density) { PANE_PADDING.roundToPx() }

    PaneFrame(Color(theme.terminal.background), floating, modifier) {
        if (session != null && font != null) {
            GhosttyTerminal(
                session = session,
                state = state,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(start = PANE_PADDING, top = topInset, end = PANE_PADDING, bottom = PANE_PADDING)
                    .graphicsLayer { this.alpha = alpha }
                    .onFocusChanged { onFocus(it.isFocused) },
                theme = remember(theme) { theme.terminal.toGhostty() },
                darkColorScheme = theme.dark,
                fontFamily = font,
                fontSize = fontSize.sp,
                focusOnAttach = keys,
                keyboardOnAttach = false,
                contentPadding = remember(density, covered, padding) { BottomPadding(density) { covered() - padding } },
                onFontSizeChanged = { size -> graph.updateSettings { setFontSize(size.value) } },
            )
        }
        Box(
            Modifier
                .fillMaxSize()
                .padding(top = topInset - PANE_PADDING)
                .padding(remember(density, covered) { BottomPadding(density) { covered() } }),
        ) {
            if (hasScreen) {
                GhosttyJumpToBottomButton(
                    state,
                    contentDescription = stringResource(R.string.terminal_jump_to_bottom),
                    modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp),
                    containerColor = c.card,
                    contentColor = c.text,
                )
            }
            // The side padding keeps the pill clear of the jump to bottom button.
            if (keys) TransferPill(graph.transfers, Modifier.align(Alignment.BottomCenter).padding(horizontal = 72.dp, vertical = 12.dp))
            PaneOverlay(
                // The pane can be ready before its font has loaded.
                view = if (font == null && view.takesInput) PaneView.Loading(false, null) else view,
                hostName = vm.live?.host?.name.orEmpty(),
                hasScreen = hasScreen,
                onAction = onAction,
                onUseHere = { pane?.useHere() },
                onBack = onBack,
            )
        }
    }
    TerminalDialogs(vm, state, open)
}

/**
 * A pane's block: a rounded area in the terminal's colour with a thin line around it. A [floating] one has a
 * shadow, which sets it apart from the panes under it.
 */
@Composable
private fun PaneFrame(background: Color, floating: Boolean, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val shape = RoundedCornerShape(PANE_RADIUS)
    Box(
        modifier
            .shadow(if (floating) FLOATING_SHADOW else 0.dp, shape, clip = false)
            .clip(shape)
            .background(background)
            .border(Dp.Hairline, Rax.colors.stroke, shape),
    ) { content() }
}

/** Gives what it holds [box]'s size and its place in the area around it, [lift] pixels further up. */
private fun Modifier.placed(box: PaneBox, lift: () -> Int) = layout { measurable, _ ->
    val width = (box.right - box.left).coerceAtLeast(0)
    val height = (box.bottom - box.top).coerceAtLeast(0)
    val placeable = measurable.measure(Constraints.fixed(width, height))
    layout(width, height) { placeable.place(box.left, box.top - lift()) }
}

/** Between the panes and the edges of the screen. */
private val EDGE = 8.dp

/** Between two panes. */
private val PANE_GAP = 8.dp

private val PANE_RADIUS = 16.dp

private val FLOATING_SHADOW = 16.dp

/** Between a pane's block and its rows. */
private val PANE_PADDING = 12.dp

/** The least height of the bar with the tab's name, which is its height with the font at its normal size. */
private val TAB_BAR_HEIGHT = 52.dp

/** How strong the screen of a pane shows while another pane gets the keys. */
private const val UNFOCUSED_ALPHA = 0.7f
