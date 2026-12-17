package de.uditkaro.rax.connection

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import de.uditkaro.rax.R
import de.uditkaro.rax.data.Host
import de.uditkaro.rax.rex.Alert
import de.uditkaro.rax.rex.Attach
import de.uditkaro.rax.rex.HostState
import de.uditkaro.rax.ui.home.appName
import de.uditkaro.rax.ui.home.tabRow
import de.uditkaro.rax.ui.home.waitingText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Turns what Rex reports into notifications: a program that starts to wait for the user, while Rax is
 * out of sight or the user looks at another pane, and a desktop notification a program sent, unless
 * its pane is on screen. A waiting notification goes away by itself once the program stops waiting,
 * and a program's own notification once its pane comes on screen.
 */
class Alerts(
    private val app: Application,
    private val connections: Connections,
    /** Whether background alerts are on; null until the settings are read. */
    private val enabled: StateFlow<Boolean?>,
    scope: CoroutineScope,
) {
    private val manager = app.getSystemService(NotificationManager::class.java)

    /** Notifications shown for waiting programs, by host ID, so they can be withdrawn. */
    private val shown = HashMap<String, MutableSet<String>>()

    /** The panes on screen, as their host's ID and their block IDs. */
    private var onScreen: Pair<String, Set<String>>? = null

    /** The screen that shows [onScreen]. */
    private var onScreenOwner: Any? = null

    /** Panes, as host ID and block ID, whose wait was not posted because Rax was in use. */
    private val held = LinkedHashSet<Pair<String, String>>()

    init {
        manager.createNotificationChannels(
            listOf(
                NotificationChannel(CHANNEL_ALERTS, app.getString(R.string.channel_alerts), NotificationManager.IMPORTANCE_HIGH),
                NotificationChannel(CHANNEL_SERVICE, app.getString(R.string.channel_service), NotificationManager.IMPORTANCE_MIN)
                    .apply { setShowBadge(false) },
            ),
        )
        // Waiting notifications posted before Android restarted the app are still in the shade.
        for (n in manager.activeNotifications) {
            if (n.id != ID_WAITING) continue
            val (hostId, blockId) = paneOf(n.tag) ?: continue
            shown.getOrPut(hostId) { mutableSetOf() } += blockId
        }
        scope.launch {
            connections.alerts.collect { (host, alert) -> withContext(Dispatchers.Main) { post(host, alert) } }
        }
        scope.launch {
            connections.states.collect { states -> withContext(Dispatchers.Main) { withdraw(states) } }
        }
        scope.launch {
            connections.hosts.filterNotNull().collect { hosts -> withContext(Dispatchers.Main) { forgetRemoved(hosts) } }
        }
        // A program that began to wait while Rax was in use and got no notification is posted when the user leaves Rax.
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStop(owner: LifecycleOwner) = postWaiting()
        })
        // Without background alerts the connections stop, and nothing would take a waiting notification away.
        scope.launch {
            enabled.filterNotNull().collect { on -> if (!on) withContext(Dispatchers.Main) { withdrawAll() } }
        }
    }

    /**
     * [screen] shows these panes of one host, the ones the user is looking at. Their programs' own
     * notifications go, since nothing else would take them away. Call on the main thread.
     */
    fun panesOnScreen(screen: Any, hostId: String, blockIds: Set<String>) {
        onScreenOwner = screen
        onScreen = hostId to blockIds
        blockIds.forEach { manager.cancel(tag(hostId, it), ID_NOTIFICATION) }
    }

    /**
     * [screen] shows no pane any more. A screen can leave after the next one has shown its panes, and then those
     * stay the ones on screen. Call on the main thread.
     */
    fun panesOffScreen(screen: Any) {
        if (onScreenOwner !== screen) return
        onScreenOwner = null
        onScreen = null
    }

    private fun postWaiting() {
        val pending = held.toList()
        held.clear()
        for ((hostId, blockId) in pending) {
            if (blockId in shown[hostId].orEmpty()) continue
            val live = connections.get(hostId) ?: continue
            val facts = live.rex.state.value.blocks[blockId] ?: continue
            val record = facts.waiting ?: continue
            post(live.host, Alert.Waiting(facts.sessionId, blockId, record), silent = true)
        }
    }

    private fun post(host: Host, alert: Alert, silent: Boolean = false) {
        if (enabled.value != true) return
        val inUse = ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        if (!postsNow(inUse, onScreen, host.id to alert.blockId, waits = alert is Alert.Waiting)) {
            if (alert is Alert.Waiting) held += host.id to alert.blockId
            return
        }
        if (!manager.areNotificationsEnabled()) return
        val state = connections.get(host.id)?.rex?.state?.value
        val facts = state?.blocks?.get(alert.blockId)
        // The program can stop waiting before its alert gets here, and then nothing would withdraw it.
        if (alert is Alert.Waiting && facts?.waiting == null) return
        val program = facts?.status?.values?.firstNotNullOfOrNull { it.effectiveApp ?: it.app }?.let(::appName) ?: facts?.programName
        val session = state?.session(alert.sessionId)
        val sessionName = session?.info?.label.orEmpty()
        // The tab's name as Home shows it, which tells apart several programs that wait.
        val tabTitle = session?.view?.tabs?.withIndex()
            ?.firstOrNull { (_, w) -> w.allBlocks.any { it.id == alert.blockId } }
            ?.let { (i, w) -> tabRow(app.resources, host.id, alert.sessionId, sessionName, w, i, state.blocks, alert.blockId)?.title }
        val name = tabTitle ?: program ?: host.name
        val (title, text) = when (alert) {
            is Alert.Waiting -> name to waitingText(app.resources, alert.record)
            is Alert.Notification -> alert.title.ifBlank { name } to alert.body
        }
        // What a lock screen that hides sensitive content shows: the host, and no text from the pane or its program.
        val publicVersion = NotificationCompat.Builder(app, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(host.name)
            .setContentText(app.getString(if (alert is Alert.Waiting) R.string.alert_public_waiting else R.string.alert_public_notification))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .build()
        val notification = NotificationCompat.Builder(app, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSubText(listOf(host.name, sessionName).filter { it.isNotBlank() }.joinToString(" · "))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .setSilent(silent)
            .setContentIntent(openPane(host, alert, state))
            .setPublicVersion(publicVersion)
            .build()
        val tag = tag(host.id, alert.blockId)
        manager.notify(tag, if (alert is Alert.Waiting) ID_WAITING else ID_NOTIFICATION, notification)
        if (alert is Alert.Waiting) shown.getOrPut(host.id) { mutableSetOf() } += alert.blockId
    }

    private fun withdraw(states: Map<String, HostState>) {
        for ((hostId, blocks) in shown) {
            val state = states[hostId] ?: continue
            if (!state.ready) continue
            val done = blocks.filter { blockId ->
                val facts = state.blocks[blockId]
                // Until a pane's status is read, nothing says whether it still waits. A pane missing
                // from every view is gone, and so is one in a session Rex does not let Rax attach.
                if (facts != null) {
                    facts.statusRead && facts.waiting == null
                } else {
                    state.sessions.all { it.view != null || it.attach == Attach.Failed }
                }
            }
            done.forEach { manager.cancel(tag(hostId, it), ID_WAITING) }
            blocks -= done.toSet()
        }
    }

    /** Takes away every alert, programs' own notifications too. */
    private fun withdrawAll() {
        cancelAlerts { false }
        shown.clear()
        held.clear()
    }

    /** Takes away the notifications of hosts the user removed. */
    private fun forgetRemoved(hosts: List<Host>) {
        val ids = hosts.map { it.id }.toSet()
        cancelAlerts { it in ids }
        shown.keys.retainAll(ids)
        held.removeAll { it.first !in ids }
    }

    /** Cancels the alerts in the shade whose host [keep] does not keep. */
    private fun cancelAlerts(keep: (hostId: String) -> Boolean) {
        for ((tag, id) in alertsToCancel(manager.activeNotifications.map { it.tag to it.id }, keep)) manager.cancel(tag, id)
    }

    private fun openPane(host: Host, alert: Alert, state: HostState?): PendingIntent {
        val windowId = state?.session(alert.sessionId)?.view?.tabs
            ?.firstOrNull { w -> w.allBlocks.any { it.id == alert.blockId } }?.id
        // The alias is not exported, so only Rax's own notifications open a pane.
        val intent = Intent().setClassName(app, OPEN_PANE_ACTIVITY)
            .setAction(ACTION_OPEN_PANE)
            .putExtra(EXTRA_HOST, host.id)
            .putExtra(EXTRA_SESSION, alert.sessionId)
            .putExtra(EXTRA_WINDOW, windowId)
            .putExtra(EXTRA_BLOCK, alert.blockId)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(
            app,
            tag(host.id, alert.blockId).hashCode(),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun tag(hostId: String, blockId: String) = "$hostId/$blockId"

    companion object {
        /**
         * Whether an alert for [pane], a host ID and a block ID, is posted now, or held back because the
         * user sees it in Rax: a pane on screen shows its own state, and Home lists the panes that wait,
         * which [waits] says this alert is about. A program's own notification shows nowhere else in Rax.
         * [onScreen] is a host ID and the IDs of its blocks on screen.
         */
        internal fun postsNow(inUse: Boolean, onScreen: Pair<String, Set<String>>?, pane: Pair<String, String>, waits: Boolean): Boolean = when {
            !inUse -> true
            onScreen == null -> !waits
            else -> !(onScreen.first == pane.first && pane.second in onScreen.second)
        }

        /** The alerts among [active] notifications, as tag and ID, whose host [keep] does not keep. Other notifications stay. */
        internal fun alertsToCancel(active: List<Pair<String?, Int>>, keep: (hostId: String) -> Boolean): List<Pair<String, Int>> =
            active.mapNotNull { (tag, id) ->
                if (tag == null || id != ID_WAITING && id != ID_NOTIFICATION) return@mapNotNull null
                val (hostId, _) = paneOf(tag) ?: return@mapNotNull null
                if (keep(hostId)) null else tag to id
            }

        /** The host and pane IDs in a notification [tag]. */
        private fun paneOf(tag: String?): Pair<String, String>? {
            if (tag == null || '/' !in tag) return null
            return tag.substringBeforeLast('/') to tag.substringAfterLast('/')
        }

        const val CHANNEL_ALERTS = "alerts"
        const val CHANNEL_SERVICE = "connection"
        const val ACTION_OPEN_PANE = "de.uditkaro.rax.OPEN_PANE"

        /** The activity-alias in the manifest that notifications open panes through. */
        const val OPEN_PANE_ACTIVITY = "de.uditkaro.rax.OpenPane"
        const val EXTRA_HOST = "host"
        const val EXTRA_SESSION = "session"
        const val EXTRA_WINDOW = "window"
        const val EXTRA_BLOCK = "block"

        // One of each per pane, so a program's own notification does not replace its waiting one.
        internal const val ID_WAITING = 1
        internal const val ID_NOTIFICATION = 2
    }
}
