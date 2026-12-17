package de.uditkaro.rax.ui.hosts

import android.Manifest
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.uditkaro.rax.AppGraph
import de.uditkaro.rax.R
import de.uditkaro.rax.connection.LocalNetwork
import de.uditkaro.rax.data.Host
import de.uditkaro.rax.data.SshStore
import de.uditkaro.rax.rex.Problem
import de.uditkaro.rax.rex.RexClient
import de.uditkaro.rax.rex.RexEndpoint
import de.uditkaro.rax.rex.SshFailure
import de.uditkaro.rax.ui.Screen
import de.uditkaro.rax.ui.SystemActions
import de.uditkaro.rax.ui.home.addressProblem
import de.uditkaro.rax.ui.terminal.rememberTerminalFontFamily
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

@Composable
fun HostEditorRoute(graph: AppGraph, system: SystemActions, key: Screen.HostEditor, onClose: () -> Unit) {
    val context = LocalContext.current
    val hosts by graph.connections.hosts.collectAsStateWithLifecycle()
    val settings by graph.settings.collectAsStateWithLifecycle()
    val states by graph.connections.states.collectAsStateWithLifecycle()
    val asked by graph.permissions.asked.collectAsStateWithLifecycle()
    val refused by graph.permissions.refused.collectAsStateWithLifecycle()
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
    // Only a connection that stopped at the changed key waits for the user. One that tries again, as
    // after Trust, shows the key again only if it stops at it.
    val keyProblem = (state?.link as? RexClient.State.Down)?.problem
        .let { it as? Problem.Ssh }?.takeIf { it.reason == SshFailure.Reason.HostKeyChanged }
    // The keys the user trusted here, so a Trust row goes as soon as it is tapped, while the host is still
    // Down. A trusted key is saved, so the computer cannot show it as a changed key again.
    var trusted by remember { mutableStateOf(emptySet<String>()) }
    val changedHostKey = keyProblem?.takeIf { !it.jump }?.hostKey?.takeIf { it !in trusted }
    val changedJumpHostKey = keyProblem?.takeIf { it.jump }?.hostKey?.takeIf { it !in trusted }
    fun trust(id: String?, key: String?) {
        if (host == null || id == null || key == null) return
        trusted = trusted + key
        graph.scope.launch {
            graph.sshStore.saveHostKey(id, key)
            graph.retry(host)
        }
    }
    val ssh = remember(secrets, jumpSecrets, changedHostKey, changedJumpHostKey, host) {
        SshEditing(
            phoneKey = { graph.sshKey.filterNotNull().first().line },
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
        cameraRefused = Manifest.permission.CAMERA in refused,
        onSave = { saved, typed, jumpTyped ->
            graph.scope.launch {
                // The secrets go first, because saving the host can start its connection at once.
                val store = graph.sshStore
                if (!RexEndpoint.isSsh(saved.address)) {
                    store.forget(saved.id)
                } else {
                    // A host key and a password belong to one computer and port, so another one starts over.
                    val moved = !sameComputer(host?.address, saved.address)
                    if (moved) store.forgetHostKey(saved.id)
                    store.apply(saved.id, secretChange(saved.sshSignIn, typed, moved))
                    if (saved.sshJump == null) {
                        store.forgetJump(saved.id)
                    } else {
                        val jumpMoved = !sameComputer(host?.sshJump, saved.sshJump)
                        if (jumpMoved) store.forgetHostKey(saved.jumpId)
                        store.apply(saved.jumpId, secretChange(jumpSignInOf(saved.sshSignIn, saved.sshJumpSignIn), jumpTyped, jumpMoved))
                    }
                }
                graph.hostStore.save(saved)
                // A host that waits for the user, such as after a refused sign-in or a Rex that is too old,
                // tries again with what was just saved. It waits until the connections have taken up the
                // save, because before that a host moved to another computer still has the old computer's.
                if (host != null) {
                    graph.connections.hosts.first { hosts ->
                        val now = hosts.orEmpty().firstOrNull { it.id == saved.id }
                        now == saved || now != host
                    }
                    graph.retry(saved)
                }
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

private suspend fun SshStore.apply(id: String, change: SecretChange) {
    when (change) {
        SecretChange.Keep -> Unit
        SecretChange.Forget -> forgetSecrets(id)
        is SecretChange.SaveKey -> saveOwnKey(id, change.privateKey, change.passphrase)
        is SecretChange.SavePassword -> savePassword(id, change.password)
    }
}

/** Whether [host] can be on the local network. A name that was not looked up yet can be. */
private fun mayBeLocal(graph: AppGraph, host: Host): Boolean {
    val endpoint = (RexEndpoint.parse(host.address, host.tailnet) as? RexEndpoint.Companion.Parsed.Ok)?.endpoint ?: return false
    val name = host.firstHop(endpoint)
    return LocalNetwork.covers(name) ?: graph.localNetwork.names.value[name] ?: true
}
