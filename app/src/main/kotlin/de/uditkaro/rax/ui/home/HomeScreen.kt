package de.uditkaro.rax.ui.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.Layout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import de.uditkaro.rax.R
import de.uditkaro.rax.data.Host
import de.uditkaro.rax.theme.Rax
import de.uditkaro.rax.theme.RaxType
import de.uditkaro.rax.ui.components.ActionRow
import de.uditkaro.rax.ui.components.ConfirmDialog
import de.uditkaro.rax.ui.components.Group
import de.uditkaro.rax.ui.components.GroupRows
import de.uditkaro.rax.ui.components.Hairline
import de.uditkaro.rax.ui.components.IconAction
import de.uditkaro.rax.ui.components.LargeTitleScreen
import de.uditkaro.rax.ui.components.Metrics
import de.uditkaro.rax.ui.components.PrimaryButton
import de.uditkaro.rax.ui.components.ProgramGlyph
import de.uditkaro.rax.ui.components.RaxIcon
import de.uditkaro.rax.ui.components.RenameDialog
import de.uditkaro.rax.ui.components.RowBase
import de.uditkaro.rax.ui.components.SectionHeader
import de.uditkaro.rax.ui.components.StatusDot
import de.uditkaro.rax.ui.components.WorkingDots
import de.uditkaro.rax.ui.components.glyphSize

class HomeActions(
    val openTab: (TabRow) -> Unit,
    val addHost: () -> Unit,
    val editHost: (Host) -> Unit,
    val connect: (Host) -> Unit,
    val newSession: (Host) -> Unit,
    val newTab: (SessionGroup) -> Unit,
    val renameSession: (SessionGroup, name: String) -> Unit,
    val copySessionLink: (SessionGroup) -> Unit,
    /** Moves the session one place up or down among its host's sessions. */
    val moveSession: (SessionGroup, up: Boolean) -> Unit,
    val endSession: (SessionGroup) -> Unit,
    val allow: (Host, Need) -> Unit,
    val settings: () -> Unit,
    val tailscale: () -> Unit,
    val refresh: () -> Unit,
)

/**
 * What the list shows of the tab that is open next to it, on a wide screen: which tab it is, and whether one of its
 * actions waits for Rex.
 */
class SideList(
    val hostId: String?,
    val sessionId: String?,
    val tabId: String?,
    val working: Boolean,
    val onActions: () -> Unit,
    val onHide: () -> Unit,
) {
    fun shows(tab: TabRow) = tab.hostId == hostId && tab.sessionId == sessionId && tab.tabId == tabId
}

/**
 * [creating] holds the ID of each host that gets a new session, and the key of each session that gets a new tab.
 * [signingIn] is true while a Tailscale sign-in that Home started is under way.
 */
@Composable
internal fun HomeScreen(
    state: HomeState,
    mono: FontFamily,
    actions: HomeActions,
    creating: Set<String>,
    folds: Folds,
    updateAvailable: Boolean = false,
    refreshing: Boolean = false,
    signingIn: Boolean = false,
) {
    val empty = state.hosts.isEmpty()
    LargeTitleScreen(
        title = stringResource(if (empty) R.string.welcome_title else R.string.home_title),
        onBack = null,
        actions = { SettingsAction(updateAvailable, actions.settings) },
        bottomBar = if (empty) ({ PrimaryButton(stringResource(R.string.add_host), actions.addHost) }) else null,
        onRefresh = actions.refresh.takeUnless { empty },
        refreshing = refreshing,
    ) {
        if (empty) {
            welcome(mono, actions.tailscale)
            return@LargeTitleScreen
        }
        if (state.waiting.isNotEmpty()) {
            item(key = "waiting") {
                Column(animated(folds)) {
                    SectionHeader(stringResource(R.string.home_waiting))
                    Group(dividerInset = TAB_INSET) {
                        state.waiting.forEach { tab ->
                            row { TabRowView(tab, actions.openTab, showSession = true) }
                        }
                    }
                }
            }
        }
        state.hosts.forEach { card -> host(card, actions, creating, folds, side = null, signingIn) }
    }
}

/**
 * Home next to an open tab on a wide screen: the same hosts, sessions and tabs, as rows without cards. The open
 * tab's row is marked and has the tab's actions.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HomeSideList(
    state: HomeState,
    actions: HomeActions,
    creating: Set<String>,
    folds: Folds,
    side: SideList,
    updateAvailable: Boolean = false,
    refreshing: Boolean = false,
    signingIn: Boolean = false,
) {
    val c = Rax.colors
    Column(
        Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.statusBars.union(WindowInsets.safeDrawing.only(WindowInsetsSides.Start)))
            .imePadding()
            .padding(top = 4.dp),
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            IconAction(R.drawable.ic_left_panel_close, stringResource(R.string.list_hide), side.onHide)
            SettingsAction(updateAvailable, actions.settings, behind = c.backdrop)
        }
        val pull = rememberPullToRefreshState()
        PullToRefreshBox(
            isRefreshing = refreshing,
            onRefresh = actions.refresh,
            state = pull,
            indicator = {
                PullToRefreshDefaults.Indicator(
                    state = pull,
                    isRefreshing = refreshing,
                    modifier = Modifier.align(Alignment.TopCenter),
                    containerColor = c.card,
                    color = c.accent,
                )
            },
        ) {
            val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 16.dp
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = bottom)) {
                if (state.waiting.isNotEmpty()) {
                    item(key = "waiting") {
                        Column(animated(folds)) {
                            SideHeader(stringResource(R.string.home_waiting))
                            state.waiting.forEach { tab -> SideTab(tab, side, actions.openTab, showSession = true) }
                        }
                    }
                }
                state.hosts.forEach { card -> host(card, actions, creating, folds, side, signingIn) }
            }
        }
    }
}

/** Settings, with a dot when an update is out. The dot has a ring in the colour [behind] it. */
@Composable
private fun SettingsAction(updateAvailable: Boolean, onClick: () -> Unit, behind: Color = Rax.colors.page) {
    val c = Rax.colors
    Box {
        IconAction(
            R.drawable.ic_settings,
            stringResource(if (updateAvailable) R.string.settings_update_available else R.string.settings_title),
            onClick,
        )
        if (updateAvailable) {
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 9.dp, end = 9.dp)
                    .size(11.dp)
                    .background(behind, CircleShape)
                    .padding(2.dp)
                    .background(c.accent, CircleShape),
            )
        }
    }
}

/** The sessions whose tabs are folded away, by [SessionGroup.key], and how many sessions fold or unfold right now. */
@Stable
internal class Folds(folded: Set<String> = emptySet()) {
    var folded by mutableStateOf(folded)
        private set
    var running by mutableIntStateOf(0)

    fun toggle(session: SessionGroup) {
        folded = if (session.key in folded) folded - session.key else folded + session.key
    }

    companion object {
        val Saver = listSaver<Folds, String>(save = { it.folded.toList() }, restore = { Folds(it.toSet()) })
    }
}

/** How long a session takes to fold, a row to arrive, and an item to move to a new place. */
private const val FOLD_MS = 200

/** The one motion of the list, so a fold and the rows that move with it start and end together. */
private fun <T> foldSpec() = tween<T>(FOLD_MS, easing = FastOutSlowInEasing)

/**
 * Animates an item's own arrival, leaving and moves. While an item changes its own height, the items below it
 * follow its edge frame by frame, and an animation of their own would trail behind that edge.
 */
private fun LazyItemScope.animated(folds: Folds): Modifier = Modifier.animateItem(placementSpec = if (folds.running > 0) null else foldSpec())

/** Counts this transition in [Folds.running] while it runs, for an item whose height it changes. */
@Composable
private fun Transition<*>.MovesRowsBelow(folds: Folds) {
    if (currentState != targetState) {
        DisposableEffect(folds) {
            folds.running++
            onDispose { folds.running-- }
        }
    }
}

/** A row of a session. One that comes after its session showed, as a new tab's does, unfolds. */
@Composable
private fun SessionRow(arrives: Boolean, folds: Folds, content: @Composable () -> Unit) {
    val arrival = rememberTransition(remember { MutableTransitionState(!arrives).apply { targetState = true } }, label = "arrival")
    arrival.MovesRowsBelow(folds)
    arrival.AnimatedVisibility(visible = { it }, enter = expandVertically(foldSpec(), expandFrom = Alignment.Top), exit = ExitTransition.None) {
        content()
    }
}

/** A host and its sessions. With [side], they are rows of the list next to an open tab. */
private fun LazyListScope.host(card: HostCard, actions: HomeActions, creating: Set<String>, folds: Folds, side: SideList?, signingIn: Boolean) {
    val creatingSession = card.host.id in creating
    item(key = "host-${card.host.id}") {
        HostHeader(card, actions, creatingSession, compact = side != null, signingIn, animated(folds))
    }
    if (!card.listed && card.link == Link.Connecting) {
        item(key = "host-${card.host.id}-loading") { SessionsPlaceholder(side = side != null, animated(folds)) }
    }
    if (card.listed && card.sessions.isEmpty()) {
        item(key = "host-${card.host.id}-empty") {
            Group(animated(folds).padding(top = 8.dp)) {
                row {
                    ActionRow(
                        stringResource(R.string.session_new),
                        { actions.newSession(card.host) },
                        icon = R.drawable.ic_add,
                        enabled = card.link is Link.Online && !creatingSession,
                    )
                }
            }
        }
    }
    card.sessions.forEachIndexed { i, session ->
        item(key = "session-${card.host.id}-${session.id}") {
            SessionGroupView(
                session,
                actions,
                canMoveUp = i > 0,
                canMoveDown = i < card.sessions.lastIndex,
                creatingTab = session.key in creating,
                folds,
                side,
                animated(folds),
            )
        }
    }
}

/**
 * Stands in for a host's sessions until they first arrive. It is built from the rows of a session's name and two
 * of its tabs in the list it is in, so nothing moves when the sessions arrive.
 */
@Composable
private fun SessionsPlaceholder(side: Boolean, modifier: Modifier = Modifier) {
    val pulse = rememberPulse()
    Column(modifier.clearAndSetSemantics {}) {
        SessionHeaderRow {
            Box(Modifier.weight(1f)) { LinePlaceholder(RaxType.subhead, 64.dp, 10.dp, 0.09f, pulse) }
            Spacer(Modifier.size(SESSION_ICON))
        }
        TabPlaceholders(side, if (side) Modifier else SessionCard, pulse)
    }
}

/** Stands in for the tabs of a session until Rex sends them, as two rows of the list it is in. */
@Composable
private fun TabPlaceholders(side: Boolean, modifier: Modifier = Modifier, pulse: State<Float> = rememberPulse()) {
    val tile = Rax.colors.text.copy(alpha = 0.06f)
    val rows = listOf(92.dp to 148.dp, 124.dp to 104.dp)
    if (side) {
        Column(modifier.clearAndSetSemantics {}) {
            rows.forEach { (title, _) ->
                SideTabRow {
                    Box(Modifier.glyphSize(SIDE_TILE).placeholder(tile, pulse, TileShape))
                    Column(Modifier.weight(1f).then(SideTabText)) { LinePlaceholder(RaxType.bodyStrong, title, 10.dp, 0.10f, pulse) }
                }
            }
        }
    } else {
        GroupRows(modifier.clearAndSetSemantics {}, dividerInset = TAB_INSET) {
            rows.forEach { (title, detail) ->
                row {
                    RowBase(onClick = null) {
                        Box(Modifier.glyphSize(TAB_TILE).placeholder(tile, pulse, TileShape))
                        Column {
                            LinePlaceholder(RaxType.bodyStrong, title, 10.dp, 0.10f, pulse)
                            LinePlaceholder(RaxType.footnote, detail, 8.dp, 0.06f, pulse)
                        }
                    }
                }
            }
        }
    }
}

/** How placeholders pulse while they wait. */
@Composable
private fun rememberPulse(): State<Float> = rememberInfiniteTransition(label = "placeholder").animateFloat(
    initialValue = 1f,
    targetValue = 0.5f,
    animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
    label = "pulse",
)

/** A placeholder shape in [color], which pulses with [pulse]. */
private fun Modifier.placeholder(color: Color, pulse: State<Float>, shape: Shape): Modifier =
    graphicsLayer { alpha = pulse.value }.background(color, shape)

/**
 * Stands in for one line of text in [style], as tall as that line at the user's font size, with a bar in the text
 * colour at [alpha] in it.
 */
@Composable
private fun LinePlaceholder(style: TextStyle, width: Dp, thickness: Dp, alpha: Float, pulse: State<Float>) {
    val height = with(LocalDensity.current) { style.lineHeight.toDp() }
    Box(Modifier.height(height), contentAlignment = Alignment.CenterStart) {
        Box(Modifier.size(width, thickness).placeholder(Rax.colors.text.copy(alpha = alpha), pulse, RoundedCornerShape(thickness / 2)))
    }
}

/** A host's name, its connection and its menu. [compact] is for the list next to an open tab. */
@Composable
private fun HostHeader(
    card: HostCard,
    actions: HomeActions,
    creating: Boolean,
    compact: Boolean,
    signingIn: Boolean,
    modifier: Modifier = Modifier,
) {
    val c = Rax.colors
    var menu by remember { mutableStateOf(false) }
    Column(modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = if (compact) 16.dp else 28.dp, bottom = if (compact) 0.dp else 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LinkMark(card.link)
            Text(
                card.host.name,
                Modifier.weight(1f).semantics { heading() },
                style = if (compact) RaxType.headline else RaxType.title,
                color = c.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                if (creating) {
                    CircularProgressIndicator(Modifier.size(20.dp), color = c.textSecondary, strokeWidth = 2.dp)
                } else {
                    IconAction(R.drawable.ic_more_horiz, stringResource(R.string.host_menu, card.host.name), { menu = true }, tint = c.textSecondary)
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    // The menu holds the same items in every state, and a host that is not online has this one turned off.
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.session_new)) },
                        onClick = { menu = false; actions.newSession(card.host) },
                        enabled = card.link is Link.Online,
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.host_edit)) },
                        onClick = { menu = false; actions.editHost(card.host) },
                    )
                }
            }
        }
        // Only a host that needs the user's attention says so in words.
        when (val link = card.link) {
            is Link.Offline -> ProblemLine(link.message, stringResource(R.string.link_retry).takeIf { link.retryable }) { actions.connect(card.host) }
            is Link.Blocked -> ProblemLine(
                stringResource(
                    when (link.need) {
                        Need.TailscaleSignIn -> R.string.link_needs_tailnet
                        Need.LocalNetwork -> R.string.link_needs_local_network
                        Need.HostKey -> R.string.link_needs_host_key
                        Need.JumpHostKey -> R.string.link_needs_jump_host_key
                    },
                ),
                stringResource(
                    when (link.need) {
                        Need.TailscaleSignIn -> R.string.link_sign_in
                        Need.LocalNetwork -> R.string.link_allow
                        Need.HostKey, Need.JumpHostKey -> R.string.link_review
                    },
                ),
                busy = signingIn && link.need == Need.TailscaleSignIn,
            ) { actions.allow(card.host, link.need) }
            Link.Connecting, is Link.Online -> Unit
        }
    }
}

/**
 * Why a host cannot be reached, under its name, in full, with what the user can do about it. While that action is
 * [busy], a spinner takes its place.
 */
@Composable
private fun ProblemLine(message: String, action: String?, busy: Boolean = false, onAction: () -> Unit) {
    val c = Rax.colors
    // Each part has the same space above it, so the action stays level with the first line of the message.
    Row(Modifier.padding(start = 18.dp, end = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(message, Modifier.weight(1f, fill = false).padding(vertical = 4.dp), style = RaxType.footnote, color = c.textSecondary)
        when {
            busy -> {
                val line = with(LocalDensity.current) { RaxType.footnote.lineHeight.toDp() }
                Box(Modifier.padding(vertical = 4.dp).height(line), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(14.dp), color = c.textSecondary, strokeWidth = 1.5.dp)
                }
            }
            action != null -> Text(
                action,
                Modifier.clickable(role = Role.Button, onClick = onAction).padding(vertical = 4.dp),
                style = RaxType.footnote,
                color = c.link,
            )
        }
    }
}

/** Whether the host is online, connecting or not reachable, before its name. */
@Composable
private fun LinkMark(link: Link) {
    val c = Rax.colors
    Box(Modifier.size(10.dp), contentAlignment = Alignment.Center) {
        when (link) {
            is Link.Online -> StatusDot(
                online = true,
                contentDescription = stringResource(if (link.viaTailnet) R.string.link_online_tailnet else R.string.link_online),
            )
            Link.Connecting -> {
                val connecting = stringResource(R.string.link_connecting)
                CircularProgressIndicator(
                    Modifier.fillMaxSize().semantics { contentDescription = connecting },
                    color = c.textSecondary,
                    strokeWidth = 1.5.dp,
                )
            }
            is Link.Offline, is Link.Blocked -> StatusDot(online = false)
        }
    }
}

/** What a session's menu asks before it acts. */
private enum class SessionAsk { Rename, End }

/**
 * A session's name over its tabs. A tap on the name folds the tabs away or unfolds them, and a long press opens
 * the session's menu.
 */
@Composable
private fun SessionGroupView(
    session: SessionGroup,
    actions: HomeActions,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    creatingTab: Boolean,
    folds: Folds,
    side: SideList?,
    modifier: Modifier = Modifier,
) {
    val c = Rax.colors
    val open = session.key !in folds.folded
    val fold = updateTransition(open, label = "fold")
    fold.MovesRowsBelow(folds)
    val chevronTurn by fold.animateFloat({ foldSpec() }, label = "chevron") { if (it) 0f else -90f }
    // A folded session marks a tab that waits, as the tab's own row does.
    val marked = !open && session.waiting
    val chevronTint by animateColorAsState(if (marked) c.warning else c.textTertiary, foldSpec(), label = "chevron tint")
    val needsYou = stringResource(R.string.home_waiting)
    // A row that comes while its session is open unfolds. The rows a session shows first, also in the place of
    // placeholders, and those an unfolding session brings, are part of that.
    val first = remember { booleanArrayOf(true) }
    SideEffect { if (session.tabsStatus == TabsStatus.Loaded) first[0] = false }
    val arrives = !first[0] && fold.currentState && fold.targetState
    var menu by remember { mutableStateOf(false) }
    var ask by remember { mutableStateOf<SessionAsk?>(null) }
    Column(modifier) {
        Box {
            SessionHeaderRow(
                Modifier
                    .combinedClickable(
                        role = Role.Button,
                        onClickLabel = stringResource(if (open) R.string.collapse else R.string.expand),
                        onLongClickLabel = stringResource(R.string.session_actions),
                        onLongClick = { menu = true },
                    ) { folds.toggle(session) }
                    .semantics { if (marked) stateDescription = needsYou },
            ) {
                Text(
                    session.name,
                    Modifier.weight(1f),
                    style = RaxType.subhead,
                    color = c.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                fold.AnimatedVisibility(visible = { !it }, enter = fadeIn(foldSpec()), exit = fadeOut(foldSpec())) {
                    if (session.tabsStatus == TabsStatus.Loaded) {
                        Text(
                            pluralStringResource(R.plurals.tab_count, session.tabs.size, session.tabs.size),
                            Modifier.padding(end = 6.dp),
                            // The weight marks it too, since some themes' warning colour is close to their text.
                            style = if (session.waiting) RaxType.footnoteStrong else RaxType.footnote,
                            color = if (session.waiting) c.warning else c.textSecondary,
                        )
                    }
                }
                if (creatingTab) {
                    CircularProgressIndicator(Modifier.size(SESSION_ICON).padding(2.dp), color = c.textSecondary, strokeWidth = 2.dp)
                } else {
                    RaxIcon(
                        R.drawable.ic_expand_more,
                        null,
                        Modifier.rotate(chevronTurn),
                        tint = chevronTint,
                        size = SESSION_ICON,
                    )
                }
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, offset = DpOffset(Metrics.screenPadding, 0.dp)) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_new_tab)) },
                    onClick = { menu = false; actions.newTab(session) },
                    enabled = !creatingTab,
                )
                Hairline(Modifier.padding(vertical = 4.dp))
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_rename_session)) },
                    onClick = { menu = false; ask = SessionAsk.Rename },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_copy_session_link)) },
                    onClick = { menu = false; actions.copySessionLink(session) },
                )
                Hairline(Modifier.padding(vertical = 4.dp))
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_move_session_up)) },
                    onClick = { menu = false; actions.moveSession(session, true) },
                    enabled = canMoveUp,
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_move_session_down)) },
                    onClick = { menu = false; actions.moveSession(session, false) },
                    enabled = canMoveDown,
                )
                Hairline(Modifier.padding(vertical = 4.dp))
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_end_session), color = c.danger) },
                    onClick = { menu = false; ask = SessionAsk.End },
                )
            }
        }
        // The rows only get cut off at the edge that moves, so they are there as long as the items below move.
        val enter = expandVertically(foldSpec(), expandFrom = Alignment.Top)
        val exit = shrinkVertically(foldSpec(), shrinkTowards = Alignment.Top)
        when {
            session.tabsStatus == TabsStatus.Loading ->
                fold.AnimatedVisibility(visible = { it }, modifier = if (side == null) SessionCard else Modifier, enter = enter, exit = exit) {
                    TabPlaceholders(side = side != null)
                }
            session.tabsStatus == TabsStatus.Failed ->
                fold.AnimatedVisibility(visible = { it }, enter = enter, exit = exit) {
                    Text(
                        stringResource(R.string.session_tabs_failed),
                        Modifier.padding(start = 20.dp, end = 20.dp, bottom = 8.dp),
                        style = RaxType.footnote,
                        color = c.textSecondary,
                    )
                }
            side == null ->
                fold.AnimatedVisibility(visible = { it }, modifier = SessionCard, enter = enter, exit = exit) {
                    GroupRows(dividerInset = TAB_INSET) {
                        session.tabs.forEach { tab ->
                            row { SessionRow(arrives, folds) { TabRowView(tab, actions.openTab, showSession = false) } }
                        }
                    }
                }
            else -> Column {
                session.tabs.forEach { tab ->
                    SessionRow(arrives, folds) {
                        if (side.shows(tab)) {
                            // The open tab's row stays while its session is folded, so the tab's actions stay in reach.
                            SideTab(tab, side, actions.openTab, showSession = false)
                        } else {
                            fold.AnimatedVisibility(visible = { it }, enter = enter, exit = exit) {
                                SideTab(tab, side, actions.openTab, showSession = false)
                            }
                        }
                    }
                }
            }
        }
    }
    when (ask) {
        SessionAsk.Rename -> RenameDialog(
            stringResource(R.string.action_rename_session),
            session.name,
            { actions.renameSession(session, it) },
            { ask = null },
        )
        SessionAsk.End -> ConfirmDialog(
            stringResource(R.string.confirm_end_session, session.name),
            stringResource(R.string.confirm_end_session_body),
            stringResource(R.string.action_end_session),
            { actions.endSession(session) },
            { ask = null },
        )
        null -> {}
    }
}

@Composable
private fun TabRowView(tab: TabRow, onOpen: (TabRow) -> Unit, showSession: Boolean) {
    val c = Rax.colors
    RowBase(onClick = { onOpen(tab) }) {
        // A row that gets another tab shows that tab's tiles at once.
        key(tab.tabId) { ProgramGlyph(tab.tile, behind = tab.behind, height = TAB_TILE) }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    tab.title,
                    Modifier.weight(1f, fill = false),
                    style = RaxType.bodyStrong,
                    color = c.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (showSession) {
                    Text(
                        tab.sessionName,
                        Modifier.widthIn(max = 140.dp),
                        style = RaxType.footnote,
                        color = c.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (tab.detail != null) {
                Text(
                    tab.detail,
                    // The weight marks it too, since some themes' warning colour is close to their text.
                    style = if (tab.waiting) RaxType.footnoteStrong else RaxType.footnote,
                    color = if (tab.waiting) c.warning else c.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        // While the tab's program works, the dots take the chevron's place.
        if (tab.working) WorkingDots() else RaxIcon(R.drawable.ic_chevron_right, null, tint = c.textTertiary, size = 20.dp)
    }
}

/** The line above rows of the list next to an open tab. */
@Composable
private fun SideHeader(text: String) {
    Text(
        text,
        Modifier.padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 8.dp),
        style = RaxType.subhead,
        color = Rax.colors.textSecondary,
    )
}

/**
 * One tab in the list next to an open tab: its title and what it runs on one line, and under it what it waits for.
 * The open tab's row has a plate and the tab's actions.
 */
@Composable
private fun SideTab(tab: TabRow, side: SideList, onOpen: (TabRow) -> Unit, showSession: Boolean) {
    val c = Rax.colors
    val selected = side.shows(tab)
    SideTabRow(
        Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) c.control else Color.Transparent)
            .selectable(selected = selected, role = Role.Tab) { onOpen(tab) },
    ) {
        key(tab.tabId) { ProgramGlyph(tab.tile, behind = tab.behind, height = SIDE_TILE) }
        Column(Modifier.weight(1f).then(SideTabText)) {
            TitleLine(tab.title, if (showSession) tab.sessionName else tab.runs)
            if (tab.waiting && tab.detail != null) {
                Text(tab.detail, style = RaxType.footnoteStrong, color = c.warning, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Box(Modifier.widthIn(min = 12.dp), contentAlignment = Alignment.Center) {
            when {
                !selected && tab.working -> WorkingDots(Modifier.padding(horizontal = 14.dp))
                !selected -> Unit
                // While a split or a new tab waits for Rex, a spinner takes the place of the actions.
                side.working -> Box(Modifier.size(Metrics.touch), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(20.dp), color = c.textSecondary, strokeWidth = 2.dp)
                }
                else -> IconAction(R.drawable.ic_more_horiz, stringResource(R.string.terminal_actions), side.onActions, tint = c.textSecondary)
            }
        }
    }
}

/** A row of the list next to an open tab, which a tab and its placeholder share. [modifier] applies inside its margins. */
@Composable
private fun SideTabRow(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier
            .padding(horizontal = 8.dp)
            .fillMaxWidth()
            .heightIn(min = Metrics.touch)
            .then(modifier)
            .padding(start = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

/** Where the text of a [SideTabRow] goes. */
private val SideTabText = Modifier.padding(start = 12.dp, top = 8.dp, bottom = 8.dp)

/** The row of a session's name, which a session and its placeholder share. */
@Composable
private fun SessionHeaderRow(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
    Row(
        modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

/** The card of a session's tabs on a phone. It keeps its round corners while it folds. */
private val SessionCard = Modifier.padding(horizontal = Metrics.screenPadding).clip(Metrics.groupShape)

/** The size of the arrow and the spinner at the end of a session's name. */
private val SESSION_ICON = 20.dp

/** The height of a tab's tile in a session's card, and in the list next to an open tab. */
private val TAB_TILE = 32.dp
private val SIDE_TILE = 28.dp

/** A tile's corners, as [ProgramGlyph] draws them. */
private val TileShape = RoundedCornerShape(percent = 27)

/** Where the lines between tab rows start, under the text. */
private val TAB_INSET = 64.dp

/** [title], and after it [detail] in what is left of the line. The title takes at most 70% of a line that has both. */
@Composable
private fun TitleLine(title: String, detail: String?) {
    val c = Rax.colors
    Layout(
        content = {
            Text(title, style = RaxType.bodyStrong, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (detail != null) Text(detail, style = RaxType.footnote, color = c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
    ) { measurables, constraints ->
        val gap = 8.dp.roundToPx()
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val detailMeasurable = measurables.getOrNull(1)
        val titleMax = if (detailMeasurable == null) loose.maxWidth else (loose.maxWidth * 0.7f).toInt()
        val titlePlaceable = measurables[0].measure(loose.copy(maxWidth = titleMax))
        val detailPlaceable = detailMeasurable?.measure(loose.copy(maxWidth = (loose.maxWidth - titlePlaceable.width - gap).coerceAtLeast(0)))
        val baseline = titlePlaceable[FirstBaseline]
        layout(constraints.maxWidth, titlePlaceable.height) {
            titlePlaceable.placeRelative(0, 0)
            detailPlaceable?.placeRelative(titlePlaceable.width + gap, baseline - detailPlaceable[FirstBaseline])
        }
    }
}
