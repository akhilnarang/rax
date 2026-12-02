package de.uditkaro.rax.ui.hosts

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.uditkaro.rax.AppGraph
import de.uditkaro.rax.R
import de.uditkaro.rax.connection.LocalNetwork
import de.uditkaro.rax.data.Host
import de.uditkaro.rax.data.SshSignIn
import de.uditkaro.rax.data.SshStore
import de.uditkaro.rax.rex.Problem
import de.uditkaro.rax.rex.RexClient
import de.uditkaro.rax.rex.RexEndpoint
import de.uditkaro.rax.rex.SshFailure
import de.uditkaro.rax.ui.Screen
import de.uditkaro.rax.ui.SystemActions
import de.uditkaro.rax.ui.home.addressProblem
import de.uditkaro.rax.ui.terminal.rememberTerminalFontFamily
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun HostEditorRoute(graph: AppGraph, system: SystemActions, key: Screen.HostEditor, onClose: () -> Unit) {
    val context = LocalContext.current
    val hosts by graph.connections.hosts.collectAsStateWithLifecycle()
    val settings by graph.settings.collectAsStateWithLifecycle()
    val states by graph.connections.states.collectAsStateWithLifecycle()
    val asked by graph.permissions.asked.collectAsStateWithLifecycle()
    val list = hosts ?: return
    val host = key.hostId?.let { id -> list.firstOrNull { it.id == id } ?: return }
    val none = SshStore.Saved(privateKey = false, password = false)
    val savedSecrets by produceState<Pair<SshStore.Saved, SshStore.Saved>?>(null, host?.id) {
        value = host?.let { graph.sshStore.saved(it.id) to graph.sshStore.saved(it.jumpId) } ?: (none to none)
    }
    val (secrets, jumpSecrets) = savedSecrets ?: return
    val mono = rememberTerminalFontFamily(graph, settings?.fontId ?: return)
    val r = context.resources
    val state = host?.let { states[it.id] }
    val keyProblem = when (val link = state?.link) {
        is RexClient.State.Down -> link.problem
        is RexClient.State.Connecting -> link.lastProblem
        else -> null
    }.let { it as? Problem.Ssh }?.takeIf { it.reason == SshFailure.Reason.HostKeyChanged }
    val changedHostKey = keyProblem?.takeIf { !it.jump }?.hostKey
    val changedJumpHostKey = keyProblem?.takeIf { it.jump }?.hostKey
    fun trust(id: String?, key: String?) {
        if (host == null || id == null || key == null) return
        graph.scope.launch {
            graph.sshStore.saveHostKey(id, key)
            graph.retry(host)
        }
    }
    val ssh = remember(secrets, jumpSecrets, keyProblem, host) {
        SshEditing(
            phoneKey = { withContext(Dispatchers.IO) { graph.phoneKey.authorizedKey() } },
            hasPrivateKey = secrets.privateKey,
            hasPassword = secrets.password,
            changedHostKey = changedHostKey,
            onTrust = { trust(host?.id, changedHostKey) },
            hasJumpPrivateKey = jumpSecrets.privateKey,
            hasJumpPassword = jumpSecrets.password,
            changedJumpHostKey = changedJumpHostKey,
            onTrustJump = { trust(host?.jumpId, changedJumpHostKey) },
        )
    }

    HostEditorScreen(
        host = host ?: key.name?.let { Host(name = it, address = key.address.orEmpty(), tailnet = key.tailnet) },
        isNew = host == null,
        server = state?.takeIf { it.ready }?.let { st ->
            val version = st.version?.rexVersion ?: return@let null
            ServerSummary(version, newerThanRax = (st.welcome?.serverRevision ?: 0) > RexClient.API_REVISION)
        },
        mono = mono,
        describe = { address, tailnet ->
            when (val parsed = RexEndpoint.parse(address, tailnet)) {
                is RexEndpoint.Companion.Parsed.Ok -> {
                    val e = parsed.endpoint
                    val target = e.ssh
                    HostCheck.Ok(
                        when {
                            target != null -> r.getString(
                                if (tailnet) R.string.host_summary_ssh_tailnet else R.string.host_summary_ssh,
                                target.user,
                                target.address,
                            )
                            tailnet -> r.getString(R.string.host_summary_tailnet, e.display)
                            e.secure -> r.getString(R.string.host_summary_tls, e.display)
                            else -> r.getString(R.string.host_summary_plain, e.display)
                        },
                    )
                }
                is RexEndpoint.Companion.Parsed.Invalid ->
                    if (parsed.reason == RexEndpoint.Companion.Reason.Empty) HostCheck.Ok("")
                    else HostCheck.Invalid(addressProblem(r, parsed.reason))
            }
        },
        ssh = ssh,
        askCamera = system.askCamera,
        onSave = { saved, typed, jumpTyped ->
            val isSsh = RexEndpoint.isSsh(saved.address)
            graph.scope.launch {
                // The secrets go first, because saving the host can start its connection at once.
                val store = graph.sshStore
                if (!isSsh) {
                    store.forget(saved.id)
                } else {
                    // A host key belongs to one computer, so another address starts over with the key it shows.
                    if (host != null && sshAddress(host.address) != sshAddress(saved.address)) store.forgetHostKey(saved.id)
                    saveSecrets(store, saved.id, saved.sshSignIn, typed)
                    val jumpSignIn = saved.sshJumpSignIn
                    when {
                        saved.sshJump == null -> store.forgetJump(saved.id)
                        else -> {
                            if (host?.sshJump != null && sshAddress(host.sshJump) != sshAddress(saved.sshJump)) store.forgetHostKey(saved.jumpId)
                            if (jumpSignIn == null) store.forgetSecrets(saved.jumpId) else saveSecrets(store, saved.jumpId, jumpSignIn, jumpTyped)
                        }
                    }
                }
                graph.hostStore.save(saved)
                // A host that failed to sign in tries again with what was just saved. A host on another
                // computer gets a new connection anyway, and waking the old one would reach the old computer.
                val moved = host != null && (sshAddress(host.address) != sshAddress(saved.address) || host.sshJump != saved.sshJump)
                if (isSsh && host != null && !moved) graph.retry(saved)
            }
            // Asked here, where the user has just chosen a computer on the local network, and only once;
            // after that, Home offers it on the hosts that need it.
            if (!saved.tailnet && !graph.localNetwork.granted.value && LocalNetwork.PERMISSION !in asked && mayBeLocal(graph, saved)) {
                system.askLocalNetwork()
            }
            onClose()
        },
        onDelete = { deleted ->
            graph.scope.launch {
                graph.hostStore.delete(deleted.id)
                graph.sshStore.forget(deleted.id)
            }
            onClose()
        },
        onClose = onClose,
    )
}

/** Saves what [id] signs in with: nothing for the phone's key, else what was typed, if anything. */
private suspend fun saveSecrets(store: SshStore, id: String, signIn: SshSignIn, typed: SshSecrets) {
    when (signIn) {
        SshSignIn.PhoneKey -> store.forgetSecrets(id)
        SshSignIn.OwnKey -> typed.privateKey?.let { store.saveOwnKey(id, it, typed.passphrase) }
        SshSignIn.Password -> typed.password?.let { store.savePassword(id, it) }
    }
}

/** The computer and port of an SSH address, which its host key belongs to. */
private fun sshAddress(address: String): Pair<String, Int>? = RexEndpoint.parseSshTarget(address)?.let { it.host.lowercase() to it.port }

/** Whether [host] can be on the local network. A name that was not looked up yet can be. */
private fun mayBeLocal(graph: AppGraph, host: Host): Boolean {
    val endpoint = (RexEndpoint.parse(host.address, host.tailnet) as? RexEndpoint.Companion.Parsed.Ok)?.endpoint ?: return false
    val name = host.firstHop(endpoint)
    return LocalNetwork.covers(name) ?: graph.localNetwork.names.value[name] ?: true
}
