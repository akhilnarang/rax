package de.uditkaro.rax.ui.terminal

import de.uditkaro.rax.rex.HostState
import de.uditkaro.rax.rex.RexClient
import de.uditkaro.rax.rex.RexException
import de.uditkaro.rax.rex.RexHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The panes of one session that this device sizes. Rax owns a pane while it is on screen, so its size applies, and
 * releases it when it leaves, so the desktop sets the size again. Main thread only.
 *
 * The work runs in [scope], the app's scope, so a release still goes out after the screen is gone. [onTaken] runs
 * when another device took a pane. [onLost] runs for each pane after the connection came back as a new client,
 * which owns nothing.
 */
internal class PaneOwnership(
    private val scope: CoroutineScope,
    private val rex: RexHost,
    private val sessionId: String,
    private val onTaken: (blockId: String) -> Unit,
    private val onLost: (blockId: String) -> Unit,
) {
    /** A pane Rex confirmed as this device's: the view revision at that moment, and the client that owns it. */
    private class Owned(val since: Long, val by: String?)

    private val wanted = LinkedHashSet<String>()
    private val owned = LinkedHashMap<String, Owned>()
    private var syncing = false

    /** Releases that wait for [SWITCH_RELEASE_MS], by pane. */
    private val releasing = HashMap<String, Job>()

    /** This device should size [blockId] from now on. */
    fun want(blockId: String) {
        releasing.remove(blockId)?.cancel()
        wanted += blockId
        sync()
    }

    /** This device should no longer size [blockId]. */
    fun release(blockId: String) {
        releasing.remove(blockId)?.cancel()
        wanted -= blockId
        sync()
    }

    /**
     * Releases [blockId] in [SWITCH_RELEASE_MS], unless [want] asks for it before. The user switched to another pane
     * and may come straight back: a release and a take change the pane's columns twice, and the emulator that stays
     * open rewraps its whole scrollback each time.
     */
    fun releaseSoon(blockId: String) {
        if (blockId !in wanted || blockId in releasing) return
        releasing[blockId] = scope.launch(Dispatchers.Main) {
            delay(SWITCH_RELEASE_MS)
            releasing.remove(blockId)
            wanted -= blockId
            sync()
        }
    }

    /** Looks in [st] for panes this device owned and lost. Call with each state of the host. */
    fun onHost(st: HostState?) {
        if (owned.isEmpty()) return
        val clientId = rex.connectedClientId() ?: return
        // A new client owns nothing: Rex passed this device's panes on when the old one left.
        val lost = owned.filterValues { it.by != clientId }.keys.toList()
        lost.forEach(owned::remove)
        lost.forEach(onLost)
        // Another device took a pane this device sized: stop sizing it and say so.
        val view = st?.session(sessionId)?.view ?: return
        val owners = view.tabs.flatMap { it.blocks }.associate { it.id to it.owner }
        val taken = owned.filter { (pane, own) -> view.revision > own.since && owners[pane].let { it != null && it != clientId } }.keys.toList()
        for (pane in taken) {
            owned.remove(pane)
            wanted.remove(pane)
            releasing.remove(pane)?.cancel()
            onTaken(pane)
        }
    }

    private fun sync() {
        if (syncing) return
        syncing = true
        scope.launch(Dispatchers.Main) {
            try {
                bringInLine()
            } finally {
                syncing = false
            }
        }
    }

    /** Releases and takes panes, one call at a time, until Rex has what [wanted] says. */
    private suspend fun bringInLine() {
        // Panes whose take may have reached Rex, though its answer was lost.
        val unsure = HashSet<String>()
        fun toRelease() = (owned.keys + unsure).firstOrNull { it !in wanted }
        fun toTake() = wanted.firstOrNull { it !in owned }
        while (toRelease() != null || toTake() != null) {
            // While the connection is down, or a new one has not attached the session yet, wait for it:
            // when it resumes, Rex gives this device back the panes it owned, so a release that could
            // not go out must still be sent.
            withTimeoutOrNull(RESUME_WINDOW_MS) { rex.state.first { it.canCall(sessionId) } } ?: return
            val release = toRelease()
            if (release != null) {
                val failure = runCatching { rex.release(sessionId, release) }.exceptionOrNull()
                if (failure?.lostReply() == true) {
                    delay(RETRY_MS)
                    continue
                }
                // Done, or refused by Rex, which a second try does not change.
                owned.remove(release)
                unsure.remove(release)
                continue
            }
            val take = toTake() ?: continue
            val revision = rex.state.value.session(sessionId)?.view?.revision ?: -1
            val clientId = rex.connectedClientId()
            val failure = runCatching { rex.take(sessionId, take) }.exceptionOrNull()
            if (failure?.lostReply() == true) {
                // Taking a pane this client already owns changes nothing, so the take goes out again.
                unsure += take
                delay(RETRY_MS)
                continue
            }
            unsure.remove(take)
            if (failure != null) {
                // Refused by Rex. The next time the pane's screen asks for it, the take goes out again.
                wanted.remove(take)
                continue
            }
            owned[take] = Owned(revision, clientId)
        }
    }

    private fun Throwable.lostReply() = this is RexException && replyLost

    private companion object {
        /** A little longer than Rex keeps a dropped client. */
        const val RESUME_WINDOW_MS = 90_000L

        /** How long to wait before an ownership change whose answer was lost goes out again. */
        const val RETRY_MS = 1_000L

        /** How long a pane the user switched away from stays this device's, so a quick switch back changes no size. */
        const val SWITCH_RELEASE_MS = 5_000L
    }
}

internal fun RexHost.connectedClientId(): String? = (client.state.value as? RexClient.State.Connected)?.welcome?.clientId
