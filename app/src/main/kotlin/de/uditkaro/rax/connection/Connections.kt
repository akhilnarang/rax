package de.uditkaro.rax.connection

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import de.uditkaro.rax.BuildConfig
import de.uditkaro.rax.deviceName
import de.uditkaro.rax.data.Host
import de.uditkaro.rax.data.HostStore
import de.uditkaro.rax.data.PhoneKey
import de.uditkaro.rax.data.SshSignIn
import de.uditkaro.rax.data.SshStore
import de.uditkaro.rax.data.WaitStore
import de.uditkaro.rax.rex.Alert
import de.uditkaro.rax.rex.Cadence
import de.uditkaro.rax.rex.ClientIdentity
import de.uditkaro.rax.rex.HostState
import de.uditkaro.rax.rex.RexClient
import de.uditkaro.rax.rex.RexEndpoint
import de.uditkaro.rax.rex.RexHost
import de.uditkaro.rax.rex.SshFailure
import de.uditkaro.rax.tailnet.SshAuth
import de.uditkaro.rax.tailnet.SshKeepalive
import de.uditkaro.rax.tailnet.SshLogin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.OkHttpClient

/** One saved host and the live connection behind it. */
class LiveHost(
    val host: Host,
    val endpoint: RexEndpoint,
    val rex: RexHost,
    internal val client: OkHttpClient,
    internal val scope: CoroutineScope,
    /** The SSH connection behind [client], for a host with an `ssh://` address. */
    internal val ssh: SshLink? = null,
)

/**
 * Keeps one [RexHost] per saved host: connected while the app is in use, or while background
 * alerts are on, and dropped otherwise so the phone does not hold sockets for nothing.
 */
class Connections(
    private val app: Application,
    private val hostStore: HostStore,
    private val scope: CoroutineScope,
    private val http: OkHttpClient,
    /** Reaches the tailnet through the app's own node. */
    private val tailnetHttp: OkHttpClient,
    /** Looks up the names of hosts that Rax reaches through SSH outside the tailnet. */
    private val dns: Dns,
    private val sshStore: SshStore,
    private val phoneKey: PhoneKey,
    private val waitStore: WaitStore,
    /** Whether the app's Tailscale node is running, which hosts on the tailnet need before they can connect. */
    private val tailnetUp: StateFlow<Boolean>,
    /** Whether tailnet hosts go through the Tailscale app on the phone, null until the settings are read. */
    private val tailscaleApp: StateFlow<Boolean?>,
    private val keepInBackground: StateFlow<Boolean>,
) {

    private val identity = ClientIdentity(name = "Rax", version = BuildConfig.VERSION_NAME, label = deviceName(app))

    private val _live = MutableStateFlow<Map<String, LiveHost>>(emptyMap())
    val live: StateFlow<Map<String, LiveHost>> = _live.asStateFlow()

    private val _hosts = MutableStateFlow<List<Host>?>(null)

    /** The saved hosts, null until they are read. Each host here has its [LiveHost] in [live]. */
    val hosts: StateFlow<List<Host>?> = _hosts.asStateFlow()

    /** Every host's state, by host ID. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val states: StateFlow<Map<String, HostState>> = _live.flatMapLatest { map ->
        if (map.isEmpty()) flowOf(emptyMap())
        else combine(map.values.map { live -> live.rex.state.map { live.host.id to it } }) { it.toMap() }
    }.stateIn(scope, SharingStarted.Eagerly, emptyMap())

    private val _alerts = MutableSharedFlow<Pair<Host, Alert>>(extraBufferCapacity = 64)
    val alerts: SharedFlow<Pair<Host, Alert>> = _alerts.asSharedFlow()

    private val connectivity = app.getSystemService(ConnectivityManager::class.java)
    private val _online = MutableStateFlow(connectivity.activeNetwork != null)

    /** Whether the phone has a network at all. */
    val online: StateFlow<Boolean> = _online.asStateFlow()

    private val inForeground = MutableStateFlow(false)
    private var backgroundJob: Job? = null

    /**
     * Whether the app is in use or background alerts are on. Hosts stay connected while it is true,
     * and for a short grace period after.
     */
    val inUse: StateFlow<Boolean> = combine(inForeground, keepInBackground) { foreground, keep -> foreground || keep }
        .stateIn(scope, SharingStarted.Eagerly, false)

    init {
        scope.launch {
            combine(hostStore.hosts, tailscaleApp.filterNotNull()) { hosts, viaApp -> hosts to viaApp }
                .collect { (hosts, viaApp) -> sync(hosts, viaApp) }
        }
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                inForeground.value = true
                applyCadence()
                backgroundJob?.cancel()
                startAll()
            }

            override fun onStop(owner: LifecycleOwner) {
                inForeground.value = false
                applyCadence()
                backgroundJob = scope.launch {
                    // A short grace period, so switching to another app for a moment keeps the session warm.
                    delay(BACKGROUND_GRACE_MS)
                    if (!keepInBackground.value) _live.value.values.forEach { it.rex.client.suspendConnection() }
                }
            }
        })
        scope.launch {
            keepInBackground.collect { keep ->
                if (keep) startAll()
                else if (!inForeground.value) _live.value.values.forEach { it.rex.client.suspendConnection() }
            }
        }
        // While the node is down, every attempt to reach a tailnet host fails at once. Those attempts
        // would count as failures and show the host as unreachable after the node comes up, so a
        // host that is not connected waits for the node and then starts again from its first attempt.
        scope.launch {
            tailnetUp.collect { up ->
                _live.value.values.filter { usesNode(it.host) }.forEach {
                    if (it.rex.client.state.value is RexClient.State.Connected) return@forEach
                    it.rex.client.suspendConnection()
                    if (up && active) it.rex.start()
                }
            }
        }
        connectivity.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                _online.value = true
                _live.value.values.forEach { it.rex.retryNow() }
            }

            // The default network's callback hears of a loss only when no network takes its place.
            override fun onLost(network: Network) {
                _online.value = false
            }
        })
    }

    fun get(hostId: String): LiveHost? = _live.value[hostId]

    /** Whether [host] reaches the tailnet through the app's own node. */
    fun usesNode(host: Host): Boolean = host.tailnet && tailscaleApp.value != true

    /** The user asked to connect [hostId] now, which also tries again after a problem only the user can resolve. */
    fun retry(hostId: String) {
        val live = _live.value[hostId] ?: return
        if (usesNode(live.host) && !tailnetUp.value) {
            // The host starts once the node runs, and then tries again whatever stopped it before.
            live.rex.retryNow(byUser = true)
            return
        }
        live.rex.start(byUser = true)
    }

    /** [RexHost.refresh] on every host that may connect now, and returns when all are done. */
    suspend fun refresh() = coroutineScope {
        _live.value.values.filter { canRun(it.host) }.forEach { launch { it.rex.refresh() } }
    }

    /** Reconnects now every host that does not go through Tailscale. */
    fun retryLocal() {
        _live.value.values.filter { !it.host.tailnet }.forEach { it.rex.retryNow() }
    }

    private val active: Boolean get() = inForeground.value || keepInBackground.value

    private fun canRun(host: Host): Boolean = active && (!usesNode(host) || tailnetUp.value)

    private fun startAll() {
        _live.value.values.forEach { if (canRun(it.host)) it.rex.start() }
    }

    /** Connections check and redial less often while the app runs only in the background. */
    private val cadence: Cadence get() = if (inForeground.value) Cadence.Foreground else Cadence.Background

    private fun applyCadence() {
        val c = cadence
        _live.value.values.forEach { it.rex.client.cadence = c }
        // In the background, an SSH keepalive wakes the radio no more often than the check of a host without SSH.
        SshKeepalive.setInterval(if (inForeground.value) SSH_KEEPALIVE_MS else c.checkMs.toInt())
    }

    private fun sync(hosts: List<Host>, viaApp: Boolean) {
        val next = HashMap<String, LiveHost>()
        val old = _live.value
        for (host in hosts) {
            val endpoint = (RexEndpoint.parse(host.address, host.tailnet) as? RexEndpoint.Companion.Parsed.Ok)?.endpoint ?: continue
            val viaNode = host.tailnet && !viaApp
            val plain = if (viaNode) tailnetHttp else http
            val existing = old[host.id]
            // An SSH host's link reads the sign-in methods and the jump host when it is made.
            if (existing != null && existing.endpoint == endpoint &&
                (existing.ssh?.let { it.viaTailnet == viaNode && sameSsh(existing.host, host) } ?: (existing.client === plain))
            ) {
                next[host.id] = LiveHost(host, endpoint, existing.rex, existing.client, existing.scope, existing.ssh)
                continue
            }
            existing?.let(::end)
            val ssh = endpoint.ssh?.let { sshLink(host, it, viaNode) }
            val client = ssh?.client(http) ?: plain
            val hostScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val rex = RexHost(endpoint, client, identity, hostScope, waitStore.forHost(host.id))
            rex.client.cadence = cadence
            // The host can be renamed later and keep this connection.
            hostScope.launch { rex.alerts.collect { _alerts.emit((_live.value[host.id]?.host ?: host) to it) } }
            hostScope.launch {
                rex.client.state.collect { st ->
                    if (st is RexClient.State.Down) Log.i(TAG, "${endpoint.display}: ${st.problem}")
                }
            }
            next[host.id] = LiveHost(host, endpoint, rex, client, hostScope, ssh)
            if (canRun(host)) rex.start()
        }
        (old.keys - next.keys).forEach { id -> old[id]?.let(::end) }
        waitStore.retain(hosts.map { it.id }.toSet())
        _live.value = next
        _hosts.value = hosts
    }

    private fun end(live: LiveHost) {
        live.rex.stop()
        live.scope.cancel()
        // The close frame that ends the client on Rex goes through the SSH connection.
        live.ssh?.let { scope.launch { delay(SSH_CLOSE_DELAY_MS); it.close() } }
    }

    private fun sameSsh(a: Host, b: Host) = a.sshSignIn == b.sshSignIn && a.sshJump == b.sshJump && a.sshJumpSignIn == b.sshJumpSignIn

    private fun sshLink(host: Host, target: RexEndpoint.SshTarget, viaNode: Boolean): SshLink {
        val jumpTarget = host.sshJump?.let(RexEndpoint::parseSshTarget)
        return SshLink(
            target = target,
            viaTailnet = viaNode,
            resolve = dns::lookup,
            login = {
                runBlocking { SshLogin(target.user, sshAuth(host.sshSignIn, host.id, jump = false), sshStore.hostKey(host.id), target.socket) }
            },
            onHostKey = { key -> scope.launch { if (stillAt(host) { it.address }) sshStore.saveHostKey(host.id, key) } },
            jump = jumpTarget?.let { j ->
                SshLink.Jump(
                    target = j,
                    login = { runBlocking { SshLogin(j.user, jumpAuth(host), sshStore.hostKey(host.jumpId), null) } },
                    onHostKey = { key -> scope.launch { if (stillAt(host) { it.sshJump }) sshStore.saveHostKey(host.jumpId, key) } },
                )
            },
        )
    }

    /**
     * Whether [host] is still saved with the same [address]. A link that was signing in when the user
     * moved the host to another computer must not keep the old computer's host key for the new one.
     */
    private suspend fun stillAt(host: Host, address: (Host) -> String?) =
        hostStore.hosts.first().any { it.id == host.id && address(it) == address(host) }

    /**
     * How to sign in to the jump host of [host]. Without a way of its own it signs in the same way as
     * the computer when that is a key. A password goes only to the computer it was saved for, so
     * with the computer on a password, the jump host signs in with the password saved for it.
     */
    private suspend fun jumpAuth(host: Host): SshAuth {
        val own = host.sshJumpSignIn
        return when {
            own != null -> sshAuth(own, host.jumpId, jump = true)
            host.sshSignIn == SshSignIn.Password -> sshAuth(SshSignIn.Password, host.jumpId, jump = true)
            else -> sshAuth(host.sshSignIn, host.id, jump = true)
        }
    }

    /**
     * How to sign in with [signIn], with the secrets kept under [id]. A secret that is not saved, or
     * that cannot be decrypted, as after a backup was restored on another phone, fails before the
     * computer is dialed.
     */
    private suspend fun sshAuth(signIn: SshSignIn, id: String, jump: Boolean): SshAuth {
        fun missing(what: String): Nothing = throw SshFailure(SshFailure.Reason.NoSecret, "no $what that Rax can read", jump = jump)
        return when (signIn) {
            SshSignIn.PhoneKey -> when (val imported = sshStore.importedSecrets()) {
                null -> SshAuth.PhoneKey(phoneKey.publicKey(), phoneKey::sign)
                else -> SshAuth.PrivateKey(imported.privateKey ?: missing("imported key"), imported.passphrase.orEmpty())
            }
            SshSignIn.OwnKey -> sshStore.secrets(id).let { s -> SshAuth.PrivateKey(s.privateKey ?: missing("saved key"), s.passphrase.orEmpty()) }
            SshSignIn.Password -> SshAuth.Password(sshStore.secrets(id).password ?: missing("saved password"))
        }
    }

    private companion object {
        const val BACKGROUND_GRACE_MS = 30_000L
        const val SSH_CLOSE_DELAY_MS = 2_000L

        /** Like `rex -S ssh://...`, which runs ssh with ServerAliveInterval=15. */
        const val SSH_KEEPALIVE_MS = 15_000
        const val TAG = "RaxConnections"
    }
}
