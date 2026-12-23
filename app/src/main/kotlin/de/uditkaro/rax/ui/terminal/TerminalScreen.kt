package de.uditkaro.rax.ui.terminal

import android.view.Window
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.uditkaro.rax.AppGraph
import de.uditkaro.rax.R
import de.uditkaro.rax.activeTheme
import de.uditkaro.rax.data.Settings
import de.uditkaro.rax.theme.Rax
import de.uditkaro.rax.theme.RaxType
import de.uditkaro.rax.ui.components.IconAction
import de.uditkaro.rax.ui.components.PrimaryButton
import de.uditkaro.rax.ui.components.ProgramGlyph
import de.uditkaro.rax.ui.components.RaxIcon
import de.uditkaro.rax.ui.Screen
import de.uditkaro.rax.ui.SystemActions
import de.uditkaro.rax.ui.browser.canBrowseOnHost
import de.uditkaro.rax.ui.home.tabRow
import de.uditkaro.rax.ui.tailnet.rememberTailnetSignIn
import io.github.xchacha20_poly1305.libghostty.GhosttyTerminalSession
import io.github.xchacha20_poly1305.libghostty.compose.GhosttyDialogs
import io.github.xchacha20_poly1305.libghostty.compose.GhosttyLinkAction
import io.github.xchacha20_poly1305.libghostty.compose.GhosttyJumpToBottomButton
import io.github.xchacha20_poly1305.libghostty.compose.GhosttyTerminal
import io.github.xchacha20_poly1305.libghostty.compose.GhosttyTerminalState
import io.github.xchacha20_poly1305.libghostty.compose.rememberGhosttyTerminalState
import kotlinx.coroutines.delay
import kotlin.math.min

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TerminalScreen(graph: AppGraph, system: SystemActions, vm: TerminalViewModel, onBack: () -> Unit, open: (Screen) -> Unit) {
    val c = Rax.colors
    val settings by graph.settings.collectAsStateWithLifecycle()
    val themes by graph.themes.collectAsStateWithLifecycle()
    val header by vm.header.collectAsStateWithLifecycle()
    val target by vm.target.collectAsStateWithLifecycle()
    val panes by vm.panes.collectAsStateWithLifecycle()
    val pane = panes[target?.blockId]
    val session = paneSession(pane)
    val view = paneView(vm, pane)
    val working by vm.working.collectAsStateWithLifecycle()
    val signIn = rememberTailnetSignIn(graph)
    val s = settings ?: return
    val theme = activeTheme(s, themes ?: return)
    LaunchedEffect(vm, theme) { vm.setTheme(theme.terminal.toPane(theme.dark)) }
    val font = rememberTerminalFont(graph, s.fontId)
    // A new pane starts at the grid of the one before only while the window and the font are the same. Set before
    // the layout, where the terminal works out its grid.
    val windowSize = LocalWindowInfo.current.containerSize
    val gridDensity = LocalDensity.current
    SideEffect {
        vm.setGridKey(GridKey(windowSize.width, windowSize.height, gridDensity.density, gridDensity.fontScale, s.fontId, s.fontSize))
    }
    val terminalState = rememberGhosttyTerminalState()
    // Pinch zoom stays in the sizes the settings keep.
    terminalState.fontSizeRangeSp = Settings.FONT_SIZES
    // Images from the keyboard, and files pasted from the clipboard, go to the computer.
    terminalState.onReceiveContent = { vm.send(listOf(it.uri), it.release) }
    val window = LocalActivity.current?.window
    val hideKeyboard: () -> Unit = { terminalState.hideKeyboard(window) }

    var actions by remember { mutableStateOf(false) }
    var moreKeys by remember { mutableStateOf(false) }
    val textBox = vm.textBox
    var terminalFocused by remember { mutableStateOf(false) }

    OnScreen(vm)

    val chips = header.panes
    val imeVisible = WindowInsets.isImeVisible
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    val terminalBackground = Color(theme.terminal.background)
    val hasScreen = session != null && font != null
    // Keys reach the pane while it shows, and while it reconnects, when they wait for the connection.
    val typing = hasScreen && view.takesInput
    val message = view.isMessage
    LaunchedEffect(message) {
        if (message) hideKeyboard()
    }
    // While the text box is open, a tap on the terminal leaves the keyboard with the text box. Under a message the
    // last screen still scrolls, but a tap there opens no keyboard.
    terminalState.showImeOnTap = !textBox.open && !message

    // A short window, such as a phone in landscape, leaves room for the terminal with the keyboard open only without
    // the top bar. The configuration has the window's new height as soon as the phone rotates, on Android 10 too.
    val short = LocalConfiguration.current.screenHeightDp.dp < SHORT_WINDOW
    // A keyboard that a dialog's text field opened, such as rename's, types into the dialog, whose window has the
    // focus. Only a keyboard that types into the terminal brings the key bar.
    val terminalKeyboard = imeVisible && hasScreen && terminalFocused && windowFocused
    val typingBar = textBox.open || terminalKeyboard
    LaunchedEffect(typingBar) {
        if (typingBar) moreKeys = false
    }
    BackHandler(enabled = moreKeys) { moreKeys = false }
    val closeTextBox: () -> Unit = {
        textBox.open = false
        // An open keyboard types into the terminal again, with the terminal's own input.
        if (imeVisible) terminalState.showKeyboard() else terminalState.focusTerminal()
    }
    // Back with the keyboard down closes the text box, which keeps its text, and does not leave the tab.
    BackHandler(enabled = textBox.open) { closeTextBox() }
    // The key bar or the text box with the keyboard below it, or More keys, cover the dock and the bottom of the
    // terminal. The terminal keeps its size, so the program in the pane gets no resize and does not redraw. Its rows
    // move up instead, as far as the last line and the cursor need.
    val bar = typingBar || moreKeys
    val density = LocalDensity.current
    var dockHeight by remember { mutableIntStateOf(0) }
    var barHeight by remember { mutableIntStateOf(0) }
    var topBarHeight by remember { mutableIntStateOf(0) }
    val belowBar = WindowInsets.ime.union(WindowInsets.navigationBars).only(WindowInsetsSides.Bottom)
    // Called from the layout, which gets the keyboard's height in the frame it changes in, so the rows move with the
    // keyboard.
    val covered = { if (bar) (barHeight + belowBar.getBottom(density) - dockHeight).coerceAtLeast(0) else 0 }
    // In a short window the top bar moves out of sight first while the keyboard is open.
    val lift = { if (short && typingBar) min(covered(), topBarHeight) else 0 }
    // The same object while the bar stays, so the terminal does not lay out again on every redraw of the screen.
    val hidden = remember(density, bar, short && typingBar) { BottomPadding(density) { covered() - lift() } }

    Box(
        Modifier
            .fillMaxSize()
            .background(terminalBackground)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
    ) {
        Column(Modifier.fillMaxSize().offset { IntOffset(0, -lift()) }) {
            TabBar(
                vm = vm,
                header = header,
                currentWindowId = target?.windowId,
                working = working,
                leadIcon = R.drawable.ic_arrow_back,
                leadLabel = stringResource(R.string.back),
                onLead = onBack,
                onActions = { actions = true },
                modifier = Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(WindowInsets.statusBars)
                    // Its height below the status bar, which grows with the font size.
                    .onSizeChanged { topBarHeight = it.height }
                    .heightIn(min = TOP_BAR_HEIGHT)
                    .padding(horizontal = 4.dp),
            )

            // Keeps the terminal from drawing over the top bar.
            Box(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
                if (session != null && font != null) {
                    GhosttyTerminal(
                        session = session,
                        state = terminalState,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 4.dp)
                            .onFocusChanged { terminalFocused = it.isFocused },
                        theme = remember(theme) { theme.terminal.toGhostty() },
                        darkColorScheme = theme.dark,
                        fontFamily = font,
                        fontSize = s.fontSize.sp,
                        keyboardOnAttach = false,
                        contentPadding = hidden,
                        onFontSizeChanged = { size -> graph.updateSettings { setFontSize(size.value) } },
                    )
                }
                Box(Modifier.fillMaxSize().padding(hidden)) {
                    if (hasScreen) {
                        GhosttyJumpToBottomButton(
                            terminalState,
                            contentDescription = stringResource(R.string.terminal_jump_to_bottom),
                            modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp),
                            containerColor = c.card,
                            contentColor = c.text,
                        )
                    }
                    // The side padding keeps the pill clear of the jump to bottom button.
                    TransferPill(graph.transfers, Modifier.align(Alignment.BottomCenter).padding(horizontal = 72.dp, vertical = 12.dp))
                    PaneOverlay(
                        // The pane can be ready before its font has loaded.
                        view = if (font == null && view.takesInput) PaneView.Loading(false, null) else view,
                        hostName = vm.live?.host?.name.orEmpty(),
                        hasScreen = hasScreen,
                        onAction = { action ->
                            when (action) {
                                PaneAction.Retry -> vm.retry()
                                PaneAction.SignIn -> signIn()
                                PaneAction.AllowLocalNetwork -> system.askLocalNetwork()
                            }
                        },
                        onUseHere = { pane?.useHere() },
                        onBack = onBack,
                    )
                }
            }

            val switcher: @Composable (Modifier) -> Unit = { modifier ->
                if (chips.size > 1) {
                    PaneSwitcher(chips, target?.blockId, modifier, onPick = { id ->
                        target?.let { vm.show(PaneTarget(it.windowId, id)) }
                    })
                }
            }
            val dock: @Composable () -> Unit = {
                Dock(
                    terminal = terminalState,
                    enabled = typing,
                    onKeyboard = terminalState::showKeyboard,
                    onMore = { moreKeys = true },
                )
            }
            // The dock keeps its space under the bar, so the terminal keeps its size.
            val bottom = Modifier
                .onSizeChanged { dockHeight = it.height }
                .placedIf(!bar)
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(bottom = 10.dp, top = 6.dp)
            // In a short window the pane switcher sits next to the dock, so the terminal keeps more rows.
            if (short) {
                Row(bottom, horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    switcher(Modifier.weight(1f, fill = false))
                    dock()
                }
            } else {
                // The switcher's touch area reaches 2 dp past its card, so the card stays 10 dp from the dock.
                Column(bottom, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    switcher(Modifier)
                    dock()
                }
            }
        }

        if (short && typingBar) {
            // Hides the top bar as it moves under the status bar, and takes the touches meant for it.
            Box(
                Modifier
                    .fillMaxWidth()
                    .windowInsetsTopHeight(WindowInsets.statusBars)
                    .background(terminalBackground)
                    .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } },
            )
        }

        if (bar) {
            Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().windowInsetsPadding(belowBar)) {
                val measured = Modifier.onSizeChanged { barHeight = it.height }
                when {
                    textBox.open -> TextBox(
                        state = textBox,
                        terminal = terminalState,
                        // Text that waits for the connection could be dropped, and it would be gone from the box.
                        enabled = hasScreen && view.isLive,
                        takesInput = vm::keysTakeInput,
                        onFiles = vm::send,
                        onClose = closeTextBox,
                        modifier = measured,
                    )
                    terminalKeyboard -> KeyBar(
                        terminal = terminalState,
                        enabled = typing,
                        onHideKeyboard = hideKeyboard,
                        modifier = measured,
                    )
                    else -> MoreKeys(
                        terminal = terminalState,
                        enabled = typing,
                        onClose = { moreKeys = false },
                        modifier = measured,
                    )
                }
            }
        }
    }

    PaneSheets(graph, vm, header, target, actions, onActions = { actions = it }, onTextBox = { textBox.open = true }, onLeave = onBack)
    TerminalDialogs(vm, terminalState, open)
}

/**
 * The actions of [target]'s pane, tab and session while [actions] is set, and what they open: the picker for the
 * files to send, and the computer's files.
 */
@Composable
internal fun PaneSheets(
    graph: AppGraph,
    vm: TerminalViewModel,
    header: PaneHeader,
    target: PaneTarget?,
    actions: Boolean,
    onActions: (Boolean) -> Unit,
    onTextBox: () -> Unit,
    onLeave: () -> Unit,
) {
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> vm.send(uris) }
    var files by remember { mutableStateOf(false) }
    val tab = header.tab
    // The actions are for the pane and the tab they opened on. When that tab closes, or the keys move to another
    // pane, they close, so they do not act on another pane or come back by themselves.
    val acting = target?.takeIf { tab != null }
    var actingBefore by remember { mutableStateOf(acting) }
    LaunchedEffect(acting) {
        if (acting != actingBefore) {
            actingBefore = acting
            onActions(false)
        }
    }
    if (actions && target != null && tab != null) {
        ActionsSheet(
            graph = graph,
            vm = vm,
            windowId = target.windowId,
            blockId = target.blockId,
            tabTitle = tab.title,
            paneTitle = header.panes.firstOrNull { it.id == target.blockId }?.title ?: tab.title,
            sessionName = header.sessionName,
            onSendFiles = { pickFiles.launch(arrayOf("*/*")) },
            onGetFiles = { files = true },
            onTextBox = onTextBox,
            onDismiss = { onActions(false) },
            onLeave = onLeave,
        )
    }
    if (files && target != null) FilesSheet(vm, target.blockId, onDismiss = { files = false })
}

/** The prompts that [terminal] raises: it asks before an unsafe paste, and offers a tapped link. */
@Composable
internal fun TerminalDialogs(vm: TerminalViewModel, terminal: GhosttyTerminalState, open: (Screen) -> Unit) {
    val c = Rax.colors
    // A web link also opens in a browser whose requests leave from the computer, which reaches its localhost.
    val onHostNetwork = GhosttyLinkAction(
        label = stringResource(R.string.action_open_on_host_network),
        appliesTo = { link -> WEB_LINK.any { link.startsWith(it, ignoreCase = true) } && vm.host.value?.canTunnel == true && canBrowseOnHost() },
        onClick = { open(Screen.Browser(vm.hostId, vm.sessionId, it)) },
    )
    GhosttyDialogs(terminal, confirmColor = c.link, dismissColor = c.textSecondary, linkActions = listOf(onHostNetwork))
}

/**
 * The shown tab's controls: a button that leaves it, its program, title and session, which open the tab switcher,
 * and its actions. With [fill] the title takes the room between the buttons.
 */
@Composable
internal fun TabBar(
    vm: TerminalViewModel,
    header: PaneHeader,
    currentWindowId: String?,
    working: Boolean,
    leadIcon: Int,
    leadLabel: String,
    onLead: () -> Unit,
    onActions: () -> Unit,
    modifier: Modifier = Modifier,
    fill: Boolean = true,
) {
    val c = Rax.colors
    var tabs by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val waitingElsewhere = stringResource(R.string.terminal_other_tab_waiting)
    val tab = header.tab
    val title = header.title.ifEmpty { vm.live?.host?.name.orEmpty() }
    val subtitle = header.subtitle
    // The tab menu and the actions need the tab's layout.
    val enabled = tab != null
    val otherTabWaiting = header.otherTabWaiting
    // In the warning colour while a program in another tab waits for the user.
    val arrow: @Composable (Dp) -> Unit = { size ->
        if (enabled) RaxIcon(R.drawable.ic_expand_more, null, tint = if (otherTabWaiting) c.warning else c.textSecondary, size = size)
    }
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        IconAction(leadIcon, leadLabel, onLead)
        Box(Modifier.weight(1f, fill = fill)) {
            Row(
                Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(enabled = enabled, role = Role.Button, onClickLabel = stringResource(R.string.terminal_switch_tab)) { tabs = true }
                    .semantics { if (otherTabWaiting) stateDescription = waitingElsewhere }
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                tab?.let { ProgramGlyph(it.tile, behind = it.behind, height = 26.dp) }
                Column(Modifier.weight(1f, fill = false)) {
                    Text(title, style = RaxType.headline, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            subtitle,
                            Modifier.weight(1f, fill = false),
                            style = RaxType.footnote,
                            color = c.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (fill) arrow(16.dp)
                    }
                }
                // A bar as wide as its text has the arrow after both lines.
                if (!fill) arrow(20.dp)
            }
            DropdownMenu(expanded = tabs, onDismissRequest = { tabs = false }) {
                // Every tab's row follows the whole host, so it is read only while the menu is open.
                val host by vm.host.collectAsStateWithLifecycle()
                host?.session(vm.sessionId)?.view?.tabs.orEmpty().forEachIndexed { i, w ->
                    val row = tabRow(context.resources, vm.hostId, vm.sessionId, "", w, i, host?.blocks.orEmpty()) ?: return@forEachIndexed
                    DropdownMenuItem(
                        text = {
                            Text(
                                row.title,
                                color = when {
                                    w.id == currentWindowId -> c.link
                                    row.waiting -> c.warning
                                    else -> c.text
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        leadingIcon = { ProgramGlyph(row.tile, behind = row.behind, height = 20.dp) },
                        trailingIcon = {
                            if (w.id == currentWindowId) RaxIcon(R.drawable.ic_check, null, tint = c.link, size = 20.dp)
                        },
                        onClick = {
                            tabs = false
                            // The row describes the pane that waits, if one does, and that is the pane it opens.
                            val block = row.paneId ?: return@DropdownMenuItem
                            vm.show(PaneTarget(row.tabId, block))
                        },
                    )
                }
            }
        }
        // While a split or a new tab waits for Rex, a spinner takes the place of the actions.
        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            if (working) CircularProgressIndicator(Modifier.size(20.dp), color = c.textSecondary, strokeWidth = 2.dp)
            else IconAction(R.drawable.ic_more_horiz, stringResource(R.string.terminal_actions), onActions, enabled = enabled)
        }
    }
}

/**
 * How far the file transfer under way is, with a button that stops it and those that wait. It reads the progress
 * itself, so the screen around it does not redraw with each part of a file.
 */
@Composable
internal fun TransferPill(transfers: Transfers, modifier: Modifier) {
    val c = Rax.colors
    val transfer by transfers.shown.collectAsStateWithLifecycle()
    // Keeps the last value while the pill fades out.
    var last by remember { mutableStateOf(transfer) }
    transfer?.let { last = it }
    AnimatedVisibility(transfer != null, modifier, enter = fadeIn(), exit = fadeOut()) {
        val shown = last ?: return@AnimatedVisibility
        Row(
            Modifier.clip(RoundedCornerShape(22.dp)).background(c.card).padding(start = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val fraction = shown.fraction
            if (fraction != null) {
                CircularProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.size(18.dp),
                    color = c.link,
                    trackColor = c.control,
                    strokeWidth = 2.5.dp,
                )
            } else {
                CircularProgressIndicator(Modifier.size(18.dp), color = c.link, trackColor = c.control, strokeWidth = 2.5.dp)
            }
            Text(
                when {
                    shown.incoming -> stringResource(R.string.receiving_file, shown.name)
                    shown.count > 1 -> stringResource(R.string.sending_files, shown.count)
                    else -> stringResource(R.string.sending_file, shown.name)
                },
                Modifier.weight(1f, fill = false),
                style = RaxType.footnote,
                color = c.text,
                maxLines = 1,
                overflow = TextOverflow.MiddleEllipsis,
            )
            IconAction(R.drawable.ic_close, stringResource(R.string.transfer_stop), transfers::stop, tint = c.textSecondary)
        }
    }
}

/**
 * The tab's panes. Each pane's touch area is 48 dp tall and reaches past the pill and the card drawn inside it, so
 * the card draws itself and clips the pills to its shape without clipping their touches.
 */
@Composable
private fun PaneSwitcher(panes: List<PaneChip>, selected: String?, modifier: Modifier, onPick: (String) -> Unit) {
    val c = Rax.colors
    val waiting = stringResource(R.string.waiting_generic)
    Row(
        modifier
            .padding(horizontal = 16.dp)
            .drawWithCache {
                val inset = SWITCHER_CARD_INSET.toPx()
                val radius = 22.dp.toPx()
                val card = Path().apply { addRoundRect(RoundRect(0f, inset, size.width, size.height - inset, CornerRadius(radius))) }
                onDrawWithContent {
                    drawPath(card, c.card)
                    clipPath(card) { this@onDrawWithContent.drawContent() }
                }
            }
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        panes.forEach { pane ->
            val on = pane.id == selected
            val interaction = remember { MutableInteractionSource() }
            Box(
                Modifier
                    .heightIn(min = 48.dp)
                    .selectable(selected = on, interactionSource = interaction, indication = null, role = Role.Tab) { onPick(pane.id) }
                    .semantics { if (pane.waiting) stateDescription = waiting }
                    .padding(vertical = SWITCHER_CARD_INSET + 4.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(if (on) c.control else Color.Transparent)
                    .indication(interaction, ripple())
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    pane.shown,
                    style = RaxType.subhead,
                    color = when {
                        pane.waiting -> c.warning
                        on -> c.text
                        else -> c.textSecondary
                    },
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
internal fun PaneOverlay(
    view: PaneView,
    hostName: String,
    hasScreen: Boolean,
    onAction: (PaneAction) -> Unit,
    onUseHere: () -> Unit,
    onBack: () -> Unit,
) {
    val c = Rax.colors
    // Kept while the card fades out, when the view no longer has the text.
    var cardText by remember { mutableStateOf("") }
    val text = when (view) {
        PaneView.Reconnecting -> stringResource(R.string.terminal_reconnecting)
        is PaneView.LoadingHistory -> view.size?.let { stringResource(R.string.terminal_loading_history_size, it) }
            ?: stringResource(R.string.terminal_loading_history)
        else -> null
    }
    if (text != null) cardText = text
    AnimatedVisibility(text != null, enter = fadeIn(), exit = fadeOut()) {
        Box(Modifier.fillMaxWidth().padding(top = 8.dp), contentAlignment = Alignment.TopCenter) {
            Text(
                cardText,
                Modifier.clip(RoundedCornerShape(16.dp)).background(c.card).padding(horizontal = 14.dp, vertical = 8.dp),
                style = RaxType.footnote,
                color = c.textSecondary,
            )
        }
    }
    when (view) {
        is PaneView.Loading -> {
            val size = view.size
            val label = when {
                view.connecting -> stringResource(R.string.terminal_connecting, hostName)
                size != null -> stringResource(R.string.terminal_loading_size, size)
                else -> stringResource(R.string.terminal_loading)
            }
            // A pane that opens quickly, as most do, shows no spinner that flashes by.
            var slow by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) {
                delay(LOADING_DELAY_MS)
                slow = true
            }
            AnimatedVisibility(slow, enter = fadeIn(), exit = fadeOut()) {
                Column(
                    Modifier.fillMaxSize().padding(32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
                ) {
                    CircularProgressIndicator(Modifier.size(28.dp), color = c.textSecondary, strokeWidth = 2.5.dp)
                    Text(label, style = RaxType.footnote, color = c.textSecondary, textAlign = TextAlign.Center)
                }
            }
        }
        is PaneView.Failed -> {
            val action = view.action
            val label = when (action) {
                PaneAction.Retry -> R.string.link_retry
                PaneAction.SignIn -> R.string.link_sign_in
                PaneAction.AllowLocalNetwork -> R.string.link_allow
                null -> null
            }
            Message(view.message, hasScreen, label?.let { stringResource(it) }) { action?.let(onAction) }
        }
        PaneView.ElsewhereOwned -> Message(stringResource(R.string.terminal_elsewhere), hasScreen, stringResource(R.string.terminal_use_here), onUseHere)
        PaneView.Closed -> Message(stringResource(R.string.terminal_closed), hasScreen, stringResource(R.string.back), onBack)
        PaneView.Unavailable -> Message(stringResource(R.string.terminal_unavailable), hasScreen, stringResource(R.string.back), onBack)
        PaneView.Live, PaneView.Reconnecting, is PaneView.LoadingHistory -> Unit
    }
}

/**
 * A message with its one [action]. Over the last screen it is a card at the top of the terminal, so the screen
 * stays readable and can be scrolled and selected. Without a screen it sits in the middle.
 */
@Composable
private fun Message(text: String, hasScreen: Boolean, action: String?, onAction: () -> Unit) {
    val c = Rax.colors
    if (hasScreen) {
        Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), contentAlignment = Alignment.TopCenter) {
            Row(
                Modifier
                    .clip(RoundedCornerShape(16.dp))
                    .background(c.card)
                    // Takes the touches meant for the terminal under it.
                    .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }
                    .padding(start = 16.dp, end = if (action != null) 4.dp else 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(text, Modifier.weight(1f, fill = false).padding(vertical = 12.dp), style = RaxType.footnote, color = c.text)
                if (action != null) {
                    TextButton(onClick = onAction) { Text(action, color = c.link, maxLines = 1) }
                }
            }
        }
    } else {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(
                Modifier.widthIn(max = MESSAGE_WIDTH).padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(text, style = RaxType.body, color = c.text, textAlign = TextAlign.Center)
                if (action != null) PrimaryButton(action, onAction, Modifier.padding(horizontal = 24.dp))
            }
        }
    }
}

/** Keeps the space of what it holds, and places it only when [placed]. Unplaced, it does not draw or take touches. */
private fun Modifier.placedIf(placed: Boolean) = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    layout(placeable.width, placeable.height) { if (placed) placeable.place(0, 0) }
}

/** Hides the keyboard, and ends the terminal's input session, which keeps it from coming back by itself when Rax returns. */
internal fun GhosttyTerminalState.hideKeyboard(window: Window?) {
    hideKeyboard()
    if (window != null) WindowCompat.getInsetsController(window, window.decorView).hide(WindowInsetsCompat.Type.ime())
}

/** Padding below only, of [pixels], which the layout reads, so it follows the keyboard frame by frame. */
internal class BottomPadding(private val density: Density, private val pixels: () -> Int) : PaddingValues {
    override fun calculateLeftPadding(layoutDirection: LayoutDirection) = 0.dp
    override fun calculateTopPadding() = 0.dp
    override fun calculateRightPadding(layoutDirection: LayoutDirection) = 0.dp
    override fun calculateBottomPadding() = with(density) { pixels().coerceAtLeast(0).toDp() }
}

/** Tells [vm] when the screen comes into sight and when it leaves, so the panes are this device's only meanwhile. */
@Composable
internal fun OnScreen(vm: TerminalViewModel) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, vm) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> vm.onVisible()
                Lifecycle.Event.ON_STOP -> vm.onHidden()
                else -> {}
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            // A screen that another screen covers leaves without a stop.
            vm.onHidden()
        }
    }
}

/** [pane]'s emulator. A pane's state starts from its own values, and not from those of the pane shown before it. */
@Composable
internal fun paneSession(pane: OpenPane?): GhosttyTerminalSession? = key(pane) { pane?.session?.collectAsStateWithLifecycle()?.value }

/** What [pane]'s area shows, or what the screen shows while no pane is open. */
@Composable
internal fun paneView(vm: TerminalViewModel, pane: OpenPane?): PaneView {
    val idle by vm.idleView.collectAsStateWithLifecycle()
    return key(pane) { pane?.view?.collectAsStateWithLifecycle()?.value } ?: idle
}

/** The top bar's least height below the status bar. It grows with the font size. */
private val TOP_BAR_HEIGHT = 60.dp

/** How the links start that a browser on the computer's network can open. */
private val WEB_LINK = listOf("http://", "https://")

/** How far the pane switcher's card sits inside its touch area, above and below. */
private val SWITCHER_CARD_INSET = 2.dp

/** Windows shorter than this hide the top bar while the keyboard is open. */
private val SHORT_WINDOW = 480.dp

/** The widest a message without a screen gets, so its button stays a button in a wide pane. */
private val MESSAGE_WIDTH = 420.dp

/** How long a pane loads before the screen says so. */
private const val LOADING_DELAY_MS = 400L
