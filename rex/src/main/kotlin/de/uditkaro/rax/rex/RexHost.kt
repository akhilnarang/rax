package de.uditkaro.rax.rex

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.OkHttpClient

/** What one pane reports about itself beyond the layout. */
data class BlockFacts(
    val sessionId: String,
    val title: String? = null,
    val pwd: String? = null,
    val process: ProcessReport? = null,
    /** Program status records by ID; the root record has the empty ID. */
    val status: Map<String, ProgramRecord> = emptyMap(),
    /** True once Rax has read [status] from Rex, so a missing [waiting] means the pane does not wait. */
    val statusRead: Boolean = false,
) {
    /** The record that waits for the user, if any; the root first, then children in ID order. */
    val waiting: ProgramRecord? get() = status.toSortedMap().values.firstOrNull { it.blocked }
    val working: ProgramRecord? get() = status.toSortedMap().values.firstOrNull { it.working }
    val programName: String? get() = process?.foreground?.label ?: process?.child?.label
    val cwd: String? get() = process?.foreground?.cwd ?: pwd?.let(::pathOf)
}

/** How far the current connection got with attaching a session. Rex refuses calls that name a session before it is attached. */
enum class Attach { Pending, Done, Failed }

data class SessionState(val info: SessionInfo, val view: SessionView? = null, val attach: Attach = Attach.Pending)

data class HostState(
    val link: RexClient.State = RexClient.State.Stopped,
    val welcome: Welcome? = null,
    /** False until the session list of the current connection has arrived. */
    val ready: Boolean = false,
    /**
     * True once the sessions' views and their panes' facts arrived for the first time, or Rax stopped
     * waiting for them. It stays true across reconnects, and turns false when the server restarts.
     */
    val loaded: Boolean = false,
    val sessions: List<SessionState> = emptyList(),
    /** The facts of every terminal pane in the sessions' views, minimized ones included. */
    val blocks: Map<String, BlockFacts> = emptyMap(),
    val server: ServerStatus? = null,
    val version: ServerVersion? = null,
) {
    val clientId: String? get() = welcome?.clientId
    fun session(id: String) = sessions.firstOrNull { it.info.id == id }

    /** Whether this Rex sends files to a client ([download]). */
    val canDownload: Boolean get() = (welcome?.apiRevision ?: 0) >= RexClient.DOWNLOAD_REVISION

    /** Whether this Rex connects onward for a client ([HostProxy]). */
    val canTunnel: Boolean get() = (welcome?.apiRevision ?: 0) >= RexClient.TUNNEL_REVISION

    /** Whether Rex takes calls that name the session now. */
    fun canCall(sessionId: String): Boolean =
        ready && link is RexClient.State.Connected && session(sessionId)?.attach == Attach.Done
}

/** Something a program asked the user for, for a notification. */
sealed interface Alert {
    val sessionId: String
    val blockId: String

    data class Waiting(override val sessionId: String, override val blockId: String, val record: ProgramRecord) : Alert
    data class Notification(override val sessionId: String, override val blockId: String, val title: String, val body: String) : Alert
}

/**
 * Keeps the waits that a [RexHost] knows of, so that after a restart of the app it does not alert
 * again for a program that already waited. A wait is a program status record that is `blocked`,
 * stored as block ID to record ID to the record's `updated_at`.
 */
interface WaitMemory {
    suspend fun load(): Map<String, Map<String, String>>

    /** Replaces what was saved. Calls come one at a time, and the last one holds the current waits. */
    fun save(waits: Map<String, Map<String, String>>)
}

/**
 * Everything Rax knows about one Rex server, kept current from its events. All changes happen on
 * one coroutine, in the order the server sent them, so the state is always one the server had.
 */
class RexHost(
    val endpoint: RexEndpoint,
    val httpClient: OkHttpClient,
    identity: ClientIdentity,
    private val scope: CoroutineScope,
    private val waitMemory: WaitMemory? = null,
) {
    val client = RexClient(endpoint, httpClient, identity, scope)

    /**
     * The last WELCOME token of each pane's data stream, by block ID, kept after the stream's flow ends. A socket
     * that dropped without a close can stay open on Rex, and only a RESUME with its token ends it.
     */
    internal val dataTokens = ConcurrentHashMap<String, ByteArray>()

    private val _state = MutableStateFlow(HostState())
    val state: StateFlow<HostState> = _state.asStateFlow()

    /**
     * The state as the inbox has applied it, apart from [HostState.link]. It goes to [state] once per batch of
     * messages, so [state] skips the states between and shows each batch's end, in order.
     */
    private var applied = HostState()
    private var published = applied

    private val _alerts = MutableSharedFlow<Alert>(extraBufferCapacity = 64)
    val alerts: SharedFlow<Alert> = _alerts.asSharedFlow()

    /** Alerts of the batch under way. They go out after its state, so a collector reads a state that has them. */
    private val batchAlerts = ArrayList<Alert>()

    /** The facts Rax reads about each pane, each kept current by its own events. */
    private enum class Fact(val method: String) { Title("title"), Pwd("pwd"), Process("process"), Status("program_status") }

    private sealed interface Msg {
        data class Signal(val signal: ClientSignal) : Msg
        data class Bootstrapped(val gen: Int, val sessions: List<SessionInfo>, val server: ServerStatus?, val seq: Long) : Msg
        data class BootstrapFailed(val gen: Int, val welcome: Welcome) : Msg
        data class ViewRead(val gen: Int, val sessionId: String, val view: SessionView, val attach: Attach? = null) : Msg
        /** Rex's answer to a read of [fact]; [stamp] is the fact's stamp when the read started. */
        class FactRead(val gen: Int, val sessionId: String, val blockId: String, val fact: Fact, val stamp: Int, val reply: JsonObject) : Msg
        /** Rex refused a read of [fact] in a way that trying again does not change. */
        data class FactFailed(val gen: Int, val blockId: String, val fact: Fact) : Msg
        /** The time to wait for the first load on connection [gen] is over. */
        data class LoadWaited(val gen: Int) : Msg
        data class Version(val gen: Int, val version: ServerVersion) : Msg
        /** The user asked to refresh, so the sessions whose attach Rex refused are attached again. */
        data object AttachFailedAgain : Msg
    }

    private val inbox = Channel<Msg>(Channel.UNLIMITED)

    /** Goes up when a connection starts and when it ends; reads carry it, and an older result is dropped. */
    @Volatile private var gen = 0
    private var bootstrapped = false
    private val held = ArrayList<RexEvent>()
    private var bootstrapSeq = 0L
    private val viewReading = HashSet<String>()
    private val viewDirty = HashSet<String>()
    /** Panes whose facts were read on this connection. */
    private val factsLoaded = HashSet<String>()
    /** Whether the first load is under way, and the reads it still waits for. */
    private var loading = false
    private val firstReads = HashSet<Pair<String, Fact>>()

    /** Counts the events that changed each fact of one pane, so a read that started earlier does not overwrite them. */
    private class Stamps {
        val facts = IntArray(Fact.entries.size)
        /** For each program status record, the [Fact.Status] stamp of the last event that changed it. */
        val records = HashMap<String, Int>()
    }

    private val stamps = HashMap<String, Stamps>()

    /** For each pane, the records that wait as Rax last knew them, by record ID, with their `updated_at`. */
    private val waits = HashMap<String, Map<String, String>>()

    /** Panes whose status was read on this connection, so each status event since shows a change as it happened. */
    private val statusCurrent = HashSet<String>()

    init {
        scope.launch { client.signals.collect { inbox.send(Msg.Signal(it)) } }
        scope.launch { client.state.collect { link -> _state.update { it.copy(link = link) } } }
        scope.launch {
            waitMemory?.let { m -> runCatching { m.load() }.getOrNull()?.let(waits::putAll) }
            for (first in inbox) {
                var m: Msg? = first
                var count = 0
                while (m != null) {
                    // A message that Rax cannot apply, such as an event of a shape it does not expect, is dropped,
                    // so data from the server cannot end the store.
                    quietly { handle(m) }
                    m = if (++count < MAX_BATCH) inbox.tryReceive().getOrNull() else null
                }
                publish()
            }
        }
    }

    private inline fun edit(f: (HostState) -> HostState) {
        applied = f(applied)
    }

    private fun alert(a: Alert) {
        batchAlerts += a
    }

    /** Gives [state] what the inbox applied, and then sends the batch's alerts. */
    private fun publish() {
        val st = applied
        if (st !== published) {
            published = st
            _state.update { st.copy(link = it.link) }
        }
        batchAlerts.forEach(_alerts::tryEmit)
        batchAlerts.clear()
    }

    fun start(byUser: Boolean = false) = client.start(byUser)
    fun stop() = client.stop()
    fun retryNow(byUser: Boolean = false) = client.retryNow(byUser)

    /**
     * For a user who asks to refresh: a connection that is down tries again at once, and one that is
     * up gets a [RexClient.check], and attaches again the sessions whose attach Rex refused. Returns
     * once the check is done.
     */
    suspend fun refresh() {
        if (client.state.value is RexClient.State.Connected) {
            inbox.send(Msg.AttachFailedAgain)
            client.check()
        } else {
            client.start(byUser = true)
        }
    }

    private fun handle(m: Msg) {
        when (m) {
            is Msg.Signal -> when (val s = m.signal) {
                is ClientSignal.Connected -> onConnected(s.welcome)
                is ClientSignal.Disconnected -> {
                    gen++
                    bootstrapped = false
                    loading = false
                    firstReads.clear()
                    statusCurrent.clear()
                    edit { it.copy(ready = false) }
                }
                is ClientSignal.Event -> {
                    // A desktop notification changes no state, so it does not wait for the session list.
                    // The bootstrap reply that replaces the held events does not carry it.
                    val notification = notificationOf(s.event)
                    when {
                        notification != null -> alert(notification)
                        bootstrapped -> onEvent(s.event)
                        else -> held += s.event
                    }
                }
            }
            is Msg.Bootstrapped -> if (m.gen == gen) {
                applied.welcome?.let(client::markWorking)
                bootstrapped = true
                bootstrapSeq = m.seq
                // A restarted server can reuse session and pane IDs and count their revisions from the
                // start again, so the views and pane facts Rax kept from before do not apply to it.
                val before = applied.server?.instanceId
                val restarted = before != null && m.server?.instanceId != null && m.server.instanceId != before
                val keep = if (restarted) emptyMap() else applied.sessions.associateBy { it.info.id }
                val ids = m.sessions.mapTo(HashSet()) { it.id }
                edit { st ->
                    st.copy(
                        ready = true,
                        loaded = st.loaded && !restarted,
                        server = m.server ?: st.server,
                        sessions = m.sessions.map { info -> keep[info.id]?.copy(info = info, attach = Attach.Pending) ?: SessionState(info) },
                        blocks = if (restarted) emptyMap() else st.blocks.filterValues { it.sessionId in ids },
                    )
                }
                forgetGonePanes()
                if (!applied.loaded) {
                    loading = true
                    val g = gen
                    scope.launch {
                        delay(LOAD_WAIT_MS)
                        inbox.send(Msg.LoadWaited(g))
                    }
                }
                m.sessions.forEach { attach(it.id) }
                val pending = held.toList()
                held.clear()
                pending.filter { it.seq > bootstrapSeq }.forEach(::onEvent)
                checkLoaded()
            }
            is Msg.BootstrapFailed -> if (m.gen == gen) client.dropAndRetry(m.welcome)
            is Msg.ViewRead -> if (m.gen == gen) {
                viewReading -= m.sessionId
                if (m.attach != null) {
                    edit { st -> st.copy(sessions = st.sessions.map { if (it.info.id == m.sessionId) it.copy(attach = m.attach) else it }) }
                }
                applyView(m.sessionId, m.view)
                if (viewDirty.remove(m.sessionId)) readView(m.sessionId)
                checkLoaded()
            }
            is Msg.FactRead -> if (m.gen == gen) {
                if (m.blockId in applied.blocks) applyRead(m)
                firstReads -= m.blockId to m.fact
                checkLoaded()
            }
            is Msg.FactFailed -> if (m.gen == gen) {
                firstReads -= m.blockId to m.fact
                checkLoaded()
            }
            is Msg.LoadWaited -> if (m.gen == gen && loading) finishLoad()
            Msg.AttachFailedAgain -> if (bootstrapped) {
                val failed = applied.sessions.filter { it.attach == Attach.Failed }.map { it.info.id }
                if (failed.isNotEmpty()) {
                    edit { st -> st.copy(sessions = st.sessions.map { if (it.attach == Attach.Failed) it.copy(attach = Attach.Pending) else it }) }
                    failed.forEach(::attach)
                }
            }
            is Msg.Version -> if (m.gen == gen) edit { it.copy(version = m.version) }
        }
    }

    private fun onConnected(welcome: Welcome) {
        gen++
        bootstrapped = false
        held.clear()
        viewReading.clear()
        viewDirty.clear()
        // Events from the time without a connection are gone, so every pane's facts are read again.
        factsLoaded.clear()
        statusCurrent.clear()
        edit { it.copy(welcome = welcome, ready = false) }
        val g = gen
        scope.launch {
            try {
                val reply = client.callWithSeq("session.bootstrap", buildJsonObject {
                    put("event_scope", "all")
                    putJsonArray("attach_session_ids") {}
                })
                val list = (reply.payload["attach_all"] as? JsonObject)?.get("sessions") as? JsonArray
                // A session listed twice is kept once, so a list keyed by session ID cannot hold a key twice.
                val sessions = list?.mapNotNull { runCatching { RexJson.decodeFromJsonElement<SessionInfo>(it) }.getOrNull() }
                    .orEmpty().distinctBy { it.id }
                val server = reply.payload["server_status"]?.let { runCatching { RexJson.decodeFromJsonElement<ServerStatus>(it) }.getOrNull() }
                inbox.send(Msg.Bootstrapped(g, sessions, server, reply.seq))
            } catch (e: Exception) {
                inbox.send(Msg.BootstrapFailed(g, welcome))
            }
            runCatching { RexJson.decodeFromJsonElement<ServerVersion>(client.call("server.version")) }
                .onSuccess { inbox.send(Msg.Version(g, it)) }
        }
    }

    /** Attaches the session, trying again while Rex fails in a way that can pass. The view follows as a [Msg.ViewRead]. */
    private fun attach(sessionId: String) {
        val g = gen
        viewReading += sessionId
        scope.launch {
            val result = withRetries(g) {
                val reply = client.call("session.attach", buildJsonObject { put("session_id", sessionId) })
                RexJson.decodeFromJsonElement<SessionView>(reply["view"] ?: throw RexException("bad_reply", 0, "session.attach returned no view"))
            } ?: return@launch
            val view = result.getOrNull()
            inbox.send(Msg.ViewRead(g, sessionId, view ?: SessionView(revision = -1), attach = if (view != null) Attach.Done else Attach.Failed))
        }
    }

    /** Reads the session's view, trying again while Rex fails in a way that can pass. Reads of one session are coalesced. */
    private fun readView(sessionId: String) {
        if (!viewReading.add(sessionId)) {
            viewDirty += sessionId
            return
        }
        val g = gen
        scope.launch {
            val result = withRetries(g) {
                RexJson.decodeFromJsonElement<SessionView>(client.call("session.view", buildJsonObject { put("session_id", sessionId) }))
            } ?: return@launch
            inbox.send(Msg.ViewRead(g, sessionId, result.getOrNull() ?: SessionView(revision = -1)))
        }
    }

    private fun applyView(sessionId: String, read: SessionView) {
        if (read.revision < 0) return
        val known = applied.session(sessionId) ?: return
        if ((known.view?.revision ?: -1) < read.revision) {
            // A tab listed twice is kept once, so a list keyed by tab ID cannot hold a key twice.
            val view = read.copy(windows = read.windows?.distinctBy { it.id })
            val blockIds = view.terminalIds
            edit { st ->
                st.copy(
                    sessions = st.sessions.map { if (it.info.id == sessionId) it.copy(view = view, info = it.info.copy(label = view.label ?: it.info.label)) else it },
                    blocks = st.blocks.filterValues { it.sessionId != sessionId } +
                        blockIds.associateWith { id -> st.blocks[id] ?: BlockFacts(sessionId) },
                )
            }
            forgetGonePanes()
        }
        // After a reconnect the view is often the one Rax already has. Its panes' facts are read
        // again all the same.
        val st = applied
        val fresh = st.session(sessionId)?.view?.terminalIds.orEmpty().filter { it in st.blocks && it !in factsLoaded }
        fresh.forEach { readFacts(sessionId, it) }
        factsLoaded += fresh
    }

    /** Ends the first load once every session is attached and the first reads of their panes are back. */
    private fun checkLoaded() {
        val st = applied
        if (loading && st.ready && st.sessions.none { it.attach == Attach.Pending } && firstReads.isEmpty()) finishLoad()
    }

    private fun finishLoad() {
        loading = false
        firstReads.clear()
        edit { it.copy(loaded = true) }
    }

    /**
     * Forgets the reads and stamps of panes that are no longer in [HostState.blocks], and their waits
     * once every session's view is in, which lists every pane.
     */
    private fun forgetGonePanes() {
        val st = applied
        val ids = st.blocks.keys
        factsLoaded.retainAll(ids)
        stamps.keys.retainAll(ids)
        statusCurrent.retainAll(ids)
        if (st.ready && st.sessions.all { it.view != null } && waits.keys.retainAll(ids)) waitMemory?.save(HashMap(waits))
    }

    private fun stamp(blockId: String, fact: Fact): Int = stamps[blockId]?.facts?.get(fact.ordinal) ?: 0

    private fun readFacts(sessionId: String, blockId: String) {
        Fact.entries.forEach { readFact(sessionId, blockId, it) }
    }

    /** Reads one fact of a pane, trying again while Rex fails in a way that can pass. */
    private fun readFact(sessionId: String, blockId: String, fact: Fact) {
        val g = gen
        val stamp = stamp(blockId, fact)
        if (loading) firstReads += blockId to fact
        scope.launch {
            val result = withRetries(g) { client.callBlock(sessionId, blockId, fact.method) } ?: return@launch
            val reply = result.getOrNull()
            inbox.send(if (reply != null) Msg.FactRead(g, sessionId, blockId, fact, stamp, reply) else Msg.FactFailed(g, blockId, fact))
        }
    }

    /**
     * Runs [call] for connection [g], and runs it again after a pause each time it fails in a way that can pass.
     * Returns its result or the failure that trying again does not change, or null once a newer connection
     * started, whose inbox would drop the result.
     */
    private suspend fun <T> withRetries(g: Int, call: suspend () -> T): Result<T>? {
        var failures = 0
        while (true) {
            val result = runCatching { call() }
            if (result.isSuccess || !worthRetrying(result.exceptionOrNull(), g)) return result
            delay(retryDelay(failures++))
            if (g != gen) return null
        }
    }

    /** Whether a call made on connection [g] that failed with [e] can succeed when it goes out again. */
    private fun worthRetrying(e: Throwable?, g: Int): Boolean =
        g == gen && e is RexException && (e.code == "timeout" || e.code == "conflict" || e.status >= 500)

    private fun retryDelay(failures: Int): Long = minOf(30_000L, 1_000L shl minOf(failures, 5))

    /**
     * Applies a read of one fact. An event that came after the read started is newer than the read
     * for what it carries. Title and directory events carry the whole fact, so the read is dropped.
     * Process and status events carry a part, so the read fills in the rest.
     */
    private fun applyRead(m: Msg.FactRead) {
        val r = m.reply
        val changed = stamp(m.blockId, m.fact) != m.stamp
        when (m.fact) {
            Fact.Title -> if (!changed) updateFacts(m.blockId, m.sessionId) { it.copy(title = r.str("title")) }
            Fact.Pwd -> if (!changed) updateFacts(m.blockId, m.sessionId) { it.copy(pwd = r.str("pwd")) }
            Fact.Process -> {
                val read = runCatching { RexJson.decodeFromJsonElement<ProcessReport>(r) }.getOrNull()
                updateFacts(m.blockId, m.sessionId) { f ->
                    f.copy(
                        process = if (changed) {
                            read?.copy(foreground = f.process?.foreground, ancestors = f.process?.ancestors.orEmpty()) ?: f.process
                        } else {
                            read
                        },
                    )
                }
            }
            Fact.Status -> {
                val read = (r["records"] as? JsonArray).orEmpty().mapNotNull {
                    runCatching { RexJson.decodeFromJsonElement<ProgramRecord>(it) }.getOrNull()
                }.associateBy { it.id.orEmpty() }
                val records = stamps[m.blockId]?.records
                val touched = records?.filterValues { it > m.stamp }?.keys.orEmpty()
                records?.values?.removeAll { it <= m.stamp }
                updateFacts(m.blockId, m.sessionId) { f ->
                    f.copy(status = f.status.filterKeys { it in touched } + read.filterKeys { it !in touched }, statusRead = true)
                }
                statusCurrent += m.blockId
            }
        }
    }

    /** Applies an event that changed [fact] of a pane, and the program status [records] it names. */
    private fun onFactEvent(blockId: String, sessionId: String, fact: Fact, records: Collection<String> = emptyList(), change: (BlockFacts) -> BlockFacts) {
        val s = stamps.getOrPut(blockId, ::Stamps)
        val stamp = ++s.facts[fact.ordinal]
        records.forEach { s.records[it] = stamp }
        updateFacts(blockId, sessionId, live = blockId in statusCurrent, change)
    }

    /**
     * Applies a change to one pane's facts. [live] says that the change is an event on a connection
     * that has read the pane's status, so the facts before it were current.
     */
    private fun updateFacts(blockId: String, sessionId: String, live: Boolean = false, change: (BlockFacts) -> BlockFacts) {
        val old = applied.blocks[blockId] ?: BlockFacts(sessionId)
        val new = change(old)
        edit { st -> st.copy(blocks = st.blocks + (blockId to new)) }
        if (new.status != old.status || new.statusRead != old.statusRead) noteWaits(blockId, sessionId, old, new, live)
    }

    /**
     * Raises one alert each time a program in the pane starts to wait. A record that waits is the
     * wait Rax already knew of when its `updated_at` is the one Rax kept, or when Rax saw it wait
     * just before this report on a [live] connection. Any other record that waits has started to
     * wait. Rex sets `updated_at` on every report, so a program that reports the same wait again
     * while Rax has no connection counts as a new wait.
     */
    private fun noteWaits(blockId: String, sessionId: String, old: BlockFacts, new: BlockFacts, live: Boolean) {
        val known = waits[blockId].orEmpty()
        val blocked = new.status.filterValues { it.blocked }.toSortedMap()
        val started = blocked.entries.firstOrNull { (id, record) ->
            known[id] != record.updatedAt.orEmpty() && !(live && old.status[id]?.blocked == true)
        }
        // A record Rax has not seen since it last knew of it may still wait.
        val unseen = known.filterKeys { id -> !new.statusRead && id !in new.status && id !in old.status }
        val next = unseen + blocked.mapValues { it.value.updatedAt.orEmpty() }
        if (next != known) {
            if (next.isEmpty()) waits -= blockId else waits[blockId] = next
            waitMemory?.save(HashMap(waits))
        }
        if (started != null) alert(Alert.Waiting(sessionId, blockId, started.value))
    }

    /** The desktop notification a program sent, if [e] is one. */
    private fun notificationOf(e: RexEvent): Alert.Notification? {
        if (e.type != "session_event") return null
        val sessionId = e.payload.str("session_id") ?: return null
        val event = e.payload["event"] as? JsonObject ?: return null
        if (event.str("type") != "block_event") return null
        val p = event["payload"] as? JsonObject ?: return null
        if (p.str("name") != "desktop_notification" || (p.str("creator_name") ?: TERMINAL) != TERMINAL) return null
        val blockId = p.str("block_id") ?: return null
        val body = p["payload"] as? JsonObject ?: JsonObject(emptyMap())
        return Alert.Notification(sessionId, blockId, body.str("title").orEmpty(), body.str("body").orEmpty())
    }

    private fun onEvent(e: RexEvent) {
        val p = e.payload
        when (e.type) {
            "session_created" -> {
                val info = (p["session"] as? JsonObject)?.let { runCatching { RexJson.decodeFromJsonElement<SessionInfo>(it) }.getOrNull() } ?: return
                if (applied.session(info.id) == null) {
                    edit { it.copy(sessions = it.sessions + SessionState(info)) }
                    attach(info.id)
                }
            }
            "session_destroyed" -> {
                val id = p.str("session_id") ?: return
                edit { st ->
                    st.copy(sessions = st.sessions.filterNot { it.info.id == id }, blocks = st.blocks.filterValues { it.sessionId != id })
                }
                forgetGonePanes()
            }
            "session_moved" -> {
                val id = p.str("session_id") ?: return
                val before = p.str("before_session_id")
                edit { st ->
                    val moving = st.session(id) ?: return@edit st
                    val rest = st.sessions.filterNot { it.info.id == id }
                    val at = before?.let { b -> rest.indexOfFirst { it.info.id == b } }?.takeIf { it >= 0 } ?: rest.size
                    st.copy(sessions = rest.toMutableList().apply { add(at, moving) })
                }
            }
            "tailscale_status_changed" -> {
                val status = runCatching { RexJson.decodeFromJsonElement<TailscaleStatus>(p) }.getOrNull()
                edit { it.copy(server = (it.server ?: ServerStatus()).copy(tailscale = status)) }
            }
            "session_event" -> {
                val sessionId = p.str("session_id") ?: return
                val event = p["event"] as? JsonObject ?: return
                onSessionEvent(sessionId, event.str("type") ?: return, event["payload"] as? JsonObject ?: JsonObject(emptyMap()))
            }
        }
    }

    private fun onSessionEvent(sessionId: String, type: String, p: JsonObject) {
        when (type) {
            "session_view_changed" -> {
                val revision = (p["revision"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: return
                val known = applied.session(sessionId)?.view?.revision ?: -1
                if (revision > known) readView(sessionId)
            }
            "session_label_changed" -> {
                val label = p.str("label") ?: return
                edit { st ->
                    st.copy(sessions = st.sessions.map { if (it.info.id == sessionId) it.copy(info = it.info.copy(label = label)) else it })
                }
            }
            "block_closed" -> {
                val id = p.str("block_id") ?: return
                edit { it.copy(blocks = it.blocks - id) }
                forgetGonePanes()
            }
            "block_event" -> onBlockEvent(sessionId, p)
        }
    }

    private fun onBlockEvent(sessionId: String, p: JsonObject) {
        val blockId = p.str("block_id") ?: return
        if ((p.str("creator_name") ?: TERMINAL) != TERMINAL) return
        val body = p["payload"] as? JsonObject ?: JsonObject(emptyMap())
        when (p.str("name")) {
            "title_changed" -> onFactEvent(blockId, sessionId, Fact.Title) { it.copy(title = body.str("title")) }
            "pwd_changed" -> onFactEvent(blockId, sessionId, Fact.Pwd) { it.copy(pwd = body.str("pwd")) }
            "process_changed" -> {
                val fg = body["foreground"]?.let { runCatching { RexJson.decodeFromJsonElement<ProcessInfo>(it) }.getOrNull() }
                val ancestors = (body["ancestors"] as? JsonArray).orEmpty().mapNotNull {
                    runCatching { RexJson.decodeFromJsonElement<ProcessInfo>(it) }.getOrNull()
                }
                onFactEvent(blockId, sessionId, Fact.Process) { f ->
                    f.copy(process = (f.process ?: ProcessReport()).copy(foreground = fg, ancestors = ancestors))
                }
            }
            "program_status_changed" -> {
                val id = body.str("id").orEmpty()
                val record = body["record"]?.let { runCatching { RexJson.decodeFromJsonElement<ProgramRecord>(it) }.getOrNull() } ?: return
                onFactEvent(blockId, sessionId, Fact.Status, listOf(id)) { it.copy(status = it.status + (id to record)) }
            }
            "program_status_removed" -> {
                val ids = (body["ids"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.toSet() ?: return
                onFactEvent(blockId, sessionId, Fact.Status, ids) { it.copy(status = it.status - ids) }
            }
        }
    }

    // Session operations. Each returns once Rex has done it; the state follows from the events.

    /** Creates a session with one shell tab; returns the session, its tab and the tab's pane. */
    suspend fun createSession(label: String? = null): Triple<String, String?, String?> {
        val reply = client.call("session.create", buildJsonObject {
            if (!label.isNullOrBlank()) put("label", label)
            putJsonArray("initial_windows") {
                add(buildJsonObject { put("layout", shellLayout()) })
            }
        })
        val window = (reply["initial_windows"] as? JsonArray)?.firstOrNull() as? JsonObject
        return Triple(
            reply.str("session_id") ?: error("no session_id"),
            window?.str("window_id"),
            firstId(window?.get("block_ids")),
        )
    }

    suspend fun renameSession(sessionId: String, label: String) {
        client.call("session.set_label", buildJsonObject { put("session_id", sessionId); put("label", label) })
    }

    suspend fun endSession(sessionId: String) {
        client.call("session.destroy", buildJsonObject { put("session_id", sessionId) })
    }

    /** Moves the session to just before [before] in the order that every client shows, or to the end. */
    suspend fun moveSession(sessionId: String, before: String?) {
        client.call("session.move", buildJsonObject {
            put("session_id", sessionId)
            if (before != null) put("before_session_id", before)
        })
    }

    /**
     * Opens a tab without moving the desktop to it; returns its window and first block. Like a new tab in Rex's
     * app, it starts in the directory of the pane it comes from, [from].
     */
    suspend fun newTab(sessionId: String, from: String? = null): Pair<String?, String?> {
        val reply = client.call("session.new_window", buildJsonObject {
            put("session_id", sessionId)
            put("layout", shellLayout(from?.let(::directoryOf)))
            put("focus", false)
        })
        return reply.str("window_id") to firstId(reply["block_ids"])
    }

    suspend fun renameTab(sessionId: String, windowId: String, label: String) {
        client.call("session.set_window_label", buildJsonObject {
            put("session_id", sessionId); put("window_id", windowId); put("label", label)
        })
    }

    suspend fun closeTab(sessionId: String, windowId: String) {
        client.call("session.close_window", buildJsonObject { put("session_id", sessionId); put("window_id", windowId) })
    }

    /**
     * Splits [blockId]: [vertical] puts the new pane below, otherwise to the right. Returns the new block, which
     * starts in [blockId]'s directory, as a split in Rex's app does.
     */
    suspend fun split(sessionId: String, blockId: String, vertical: Boolean): String? {
        val reply = client.call("session.new_split", buildJsonObject {
            put("session_id", sessionId)
            put("anchor_id", blockId)
            put("direction", if (vertical) "vertical" else "horizontal")
            put("side", "after")
            put("layout", shellLayout(directoryOf(blockId)))
            put("focus", false)
        })
        return firstId(reply["block_ids"])
    }

    suspend fun renamePane(sessionId: String, blockId: String, label: String) {
        client.call("session.set_block_label", buildJsonObject {
            put("session_id", sessionId); put("block_id", blockId); put("label", label)
        })
    }

    suspend fun closePane(sessionId: String, blockId: String) {
        client.call("block.close", buildJsonObject { put("session_id", sessionId); put("block_id", blockId) })
    }

    suspend fun take(sessionId: String, blockId: String) {
        client.call("session.own_block", buildJsonObject {
            put("session_id", sessionId)
            putJsonArray("block_ids") { add(JsonPrimitive(blockId)) }
            put("mode", "take")
        })
    }

    suspend fun release(sessionId: String, blockId: String) {
        client.call("session.disown_block", buildJsonObject {
            put("session_id", sessionId)
            putJsonArray("block_ids") { add(JsonPrimitive(blockId)) }
        })
    }

    /** The directory the pane's foreground program is in, which Rex's events keep current. */
    private fun directoryOf(blockId: String): String? = _state.value.blocks[blockId]?.cwd

    /** A shell that starts in [cwd]. Without one, Rex starts it in its default directory. */
    private fun shellLayout(cwd: String? = null) = buildJsonObject {
        put("block", buildJsonObject {
            put("flavor", "$TERMINAL.shell")
            if (cwd != null) put("options", buildJsonObject { put("cwd", cwd) })
        })
    }
}

/** The longest a host's first load waits for slow or failing reads before the host shows what it has. */
private const val LOAD_WAIT_MS = 2_000L

/** The most inbox messages applied before the state goes out, so a steady flow of events still shows. */
private const val MAX_BATCH = 64

/** The first ID in a JSON array of IDs, such as the `block_ids` of a reply. */
private fun firstId(ids: JsonElement?): String? = ((ids as? JsonArray)?.firstOrNull() as? JsonPrimitive)?.contentOrNull

/** A `file://host/path` URL from OSC 7 as a path; a plain path stays as it is. */
fun pathOf(pwd: String): String =
    if (pwd.startsWith("file://")) percentDecoded("/" + pwd.removePrefix("file://").substringAfter('/', "")) else pwd

/**
 * [text] with its `%XX` escapes decoded as UTF-8, the way a URL's path is. A `+` stays a `+`, and a `%` that does
 * not start an escape stays as it is. When the escapes do not form UTF-8, [text] stays as it came.
 */
internal fun percentDecoded(text: String): String {
    if ('%' !in text) return text
    val bytes = text.toByteArray()
    val out = java.io.ByteArrayOutputStream(bytes.size)
    var i = 0
    while (i < bytes.size) {
        val high = if (bytes[i] == '%'.code.toByte() && i + 2 < bytes.size) hexValue(bytes[i + 1]) else -1
        val low = if (high >= 0) hexValue(bytes[i + 2]) else -1
        if (low >= 0) {
            out.write(high * 16 + low)
            i += 3
        } else {
            out.write(bytes[i].toInt())
            i++
        }
    }
    return runCatching { out.toByteArray().decodeToString(throwOnInvalidSequence = true) }.getOrDefault(text)
}

/** The value of the hex digit [b], or -1 for another byte. */
internal fun hexValue(b: Byte): Int = when (val c = b.toInt().toChar()) {
    in '0'..'9' -> c - '0'
    in 'a'..'f' -> c - 'a' + 10
    in 'A'..'F' -> c - 'A' + 10
    else -> -1
}
