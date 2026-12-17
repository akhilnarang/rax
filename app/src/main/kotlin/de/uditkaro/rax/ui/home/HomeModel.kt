package de.uditkaro.rax.ui.home

import androidx.compose.runtime.Immutable
import de.uditkaro.rax.data.Host
import de.uditkaro.rax.tailnet.TailnetStatus
import de.uditkaro.rax.ui.components.PaneTile

/** What Home draws, built from the hosts the user added and what each connected Rex reports. */
@Immutable
data class HomeState(
    val hosts: List<HostCard>,
    /** Programs that wait for the user, across every host, newest first. */
    val waiting: List<TabRow>,
)

@Immutable
data class HostCard(
    val host: Host,
    val link: Link,
    val sessions: List<SessionGroup>,
    /**
     * Whether Home lists the host's [sessions]: while it is online, and while it connects again after it was.
     * Before the first load, and while the host cannot be reached, it lists none.
     */
    val listed: Boolean,
)

sealed interface Link {
    data object Connecting : Link
    data class Online(val viaTailnet: Boolean) : Link
    /** [message] says why in plain words; [retryable] is false when the user must change something first. */
    data class Offline(val message: String, val retryable: Boolean = true) : Link
    /** Rax cannot reach the host until the user allows it. */
    data class Blocked(val need: Need) : Link
}

enum class Need {
    /** The app's tailnet node is signed out. */
    TailscaleSignIn,

    /** Android 17 asks the user before an app reaches the local network. */
    LocalNetwork,

    /** The computer showed another SSH host key than the one Rax saved. The host's page can trust it. */
    HostKey,

    /** The same for the jump host. */
    JumpHostKey,
}

/**
 * What the phone itself allows, which decides whether a host can be reached at all. [localNames]
 * says for each host name that was looked up whether it points into the local network. [online]
 * says whether the phone has a network. [tailscaleApp] says whether tailnet hosts go through the
 * Tailscale app on the phone instead of the app's own node.
 */
data class Access(
    val tailnet: TailnetStatus,
    val localNetwork: Boolean,
    val localNames: Map<String, Boolean> = emptyMap(),
    val online: Boolean = true,
    val tailscaleApp: Boolean = false,
)

@Immutable
data class SessionGroup(
    val hostId: String,
    val id: String,
    val name: String,
    val tabs: List<TabRow>,
    val tabsStatus: TabsStatus = TabsStatus.Loaded,
) {
    /** Names the session among the sessions of every host. */
    val key: String get() = "$hostId/$id"

    /** A program in one of the session's tabs waits for the user. */
    val waiting: Boolean get() = tabs.any { it.waiting }
}

/** Whether Rax has the tabs of a session. */
enum class TabsStatus {
    /** Rex has not sent them yet. */
    Loading,

    /** Rex refused to send them on this connection. */
    Failed,
    Loaded,
}

@Immutable
data class TabRow(
    val hostId: String,
    val sessionId: String,
    val sessionName: String,
    val tabId: String,
    val paneId: String?,
    val title: String,
    /** The second line: what waits, or the program and where it runs. */
    val detail: String?,
    /** The program and where it runs, also while it waits. */
    val runs: String?,
    /** The tile of the row's pane. */
    val tile: PaneTile,
    /** The tiles of the tab's other panes, in the tab's order. */
    val behind: List<PaneTile>,
    val waiting: Boolean,
    /** When the program started to wait, in milliseconds since the epoch, if it says. */
    val waitingSince: Long? = null,
    /** The program says that it is at work, and does not wait. */
    val working: Boolean = false,
)
