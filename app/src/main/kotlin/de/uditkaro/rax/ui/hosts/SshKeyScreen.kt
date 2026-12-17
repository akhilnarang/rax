package de.uditkaro.rax.ui.hosts

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import de.uditkaro.rax.AppGraph
import de.uditkaro.rax.R
import de.uditkaro.rax.data.Host
import de.uditkaro.rax.data.SshSignIn
import de.uditkaro.rax.rex.RexEndpoint
import de.uditkaro.rax.tailnet.SshKeys
import de.uditkaro.rax.theme.Rax
import de.uditkaro.rax.theme.RaxType
import de.uditkaro.rax.ui.Screen
import de.uditkaro.rax.ui.components.ActionRow
import de.uditkaro.rax.ui.components.ConfirmDialog
import de.uditkaro.rax.ui.components.Footnote
import de.uditkaro.rax.ui.components.Group
import de.uditkaro.rax.ui.components.IconAction
import de.uditkaro.rax.ui.components.LargeTitleScreen
import de.uditkaro.rax.ui.components.RowBase
import de.uditkaro.rax.ui.components.SectionHeader
import de.uditkaro.rax.ui.home.CommandBlock
import de.uditkaro.rax.ui.terminal.rememberTerminalFontFamily
import kotlinx.coroutines.launch

/** A computer whose host key Rax saved under [id]: the host [host], or its jump host. */
internal data class Trusted(val id: String, val host: Host, val name: String, val fingerprint: String)

/** The saved host keys of [hosts], in the order of the hosts, each computer before its jump host. */
internal fun trusted(hosts: List<Host>, keys: Map<String, String>): List<Trusted> = hosts.flatMap { host ->
    val jump = host.sshJump?.let(RexEndpoint::parseSshTarget)?.host
    listOf(host.id to host.name, host.jumpId to (jump ?: host.name)).mapNotNull { (id, name) ->
        val key = keys[id] ?: return@mapNotNull null
        Trusted(id, host, name, SshKeys.fingerprint(key) ?: key)
    }
}

/**
 * The phone's key, which every host signs in with unless it has its own key or a password: its public half to
 * put on a computer, the choice between the key Rax made and one the user brings, and the computers whose host
 * keys Rax trusts.
 */
@Composable
fun SshKeyScreen(graph: AppGraph, onBack: () -> Unit, open: (Screen) -> Unit) {
    val context = LocalContext.current
    val settings by graph.settings.collectAsStateWithLifecycle()
    val key by graph.sshKey.collectAsStateWithLifecycle()
    val hosts by graph.connections.hosts.collectAsStateWithLifecycle()
    val hostKeys by graph.sshStore.hostKeys.collectAsStateWithLifecycle(emptyMap())
    val mono = rememberTerminalFontFamily(graph, settings?.fontId ?: return)
    val computers = trusted(hosts.orEmpty(), hostKeys)
    var removing by remember { mutableStateOf(false) }
    var forgetting by remember { mutableStateOf<Trusted?>(null) }

    LargeTitleScreen(stringResource(R.string.ssh_key_title), onBack) {
        key?.let { k ->
            item(key = "key") {
                Column(Modifier.padding(top = 16.dp)) {
                    CommandBlock(k.line, mono, Modifier.padding(horizontal = 16.dp))
                    Footnote(stringResource(R.string.ssh_key_hint))
                }
            }
            item(key = "facts") {
                Group(Modifier.padding(top = 24.dp)) {
                    SshKeys.type(k.line)?.let { row { ValueRow(stringResource(R.string.ssh_key_type), it) } }
                    row {
                        ValueRow(
                            stringResource(R.string.ssh_key_stored),
                            stringResource(if (k.imported) R.string.ssh_key_stored_encrypted else R.string.ssh_key_stored_keystore),
                        )
                    }
                    SshKeys.fingerprint(k.line)?.let { row { StackedRow(stringResource(R.string.ssh_key_fingerprint), it, mono, onClick = null) } }
                }
            }
            item(key = "actions") {
                Group(Modifier.padding(top = 24.dp)) {
                    row {
                        ActionRow(stringResource(R.string.ssh_key_share), {
                            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, k.line)
                            context.startActivity(Intent.createChooser(send, null))
                        })
                    }
                    row {
                        if (k.imported) {
                            ActionRow(stringResource(R.string.ssh_key_remove), { removing = true }, destructive = true)
                        } else {
                            ActionRow(stringResource(R.string.ssh_key_import), { open(Screen.SshKeyImport) })
                        }
                    }
                }
            }
        }
        if (computers.isNotEmpty()) {
            item(key = "trusted") {
                SectionHeader(stringResource(R.string.ssh_trusted))
                Group { computers.forEach { t -> row { StackedRow(t.name, t.fingerprint, mono, onClick = { forgetting = t }) } } }
            }
        }
    }

    if (removing) {
        ConfirmDialog(
            title = stringResource(R.string.ssh_key_remove_title),
            body = stringResource(R.string.ssh_key_remove_body),
            action = stringResource(R.string.ssh_key_remove_action),
            onConfirm = graph::removeImportedSshKey,
            onDismiss = { removing = false },
        )
    }
    forgetting?.let { t ->
        ConfirmDialog(
            title = stringResource(R.string.ssh_forget_title, t.name),
            body = stringResource(R.string.ssh_forget_body),
            action = stringResource(R.string.ssh_forget),
            onConfirm = {
                graph.scope.launch {
                    graph.sshStore.forgetHostKey(t.id)
                    // A host that waited because its computer showed another key signs in again.
                    graph.retry(t.host)
                }
            },
            onDismiss = { forgetting = null },
        )
    }
}

@Composable
private fun ValueRow(title: String, value: String) {
    val c = Rax.colors
    RowBase(onClick = null) {
        Text(title, Modifier.weight(1f), style = RaxType.body, color = c.text)
        Text(value, style = RaxType.body, color = c.textSecondary)
    }
}

/** A row with [title] above [detail] in the terminal's font, which holds a fingerprint. */
@Composable
private fun StackedRow(title: String, detail: String, mono: FontFamily, onClick: (() -> Unit)?) {
    val c = Rax.colors
    RowBase(onClick) {
        Column(Modifier.weight(1f)) {
            Text(title, style = RaxType.body, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(detail, style = RaxType.footnote.copy(fontFamily = mono), color = c.textSecondary)
        }
    }
}

/** Takes the private key that the phone signs in with in place of the key Rax made. */
@Composable
fun SshKeyImportScreen(graph: AppGraph, onClose: () -> Unit) {
    val settings by graph.settings.collectAsStateWithLifecycle()
    val mono = rememberTerminalFontFamily(graph, settings?.fontId ?: return)
    val entry = viewModel { HeldSecrets() }.computer
    entry.CheckKey()
    SecureWindow(entry.showsKey)
    val scope = rememberCoroutineScope()
    // The screen still takes taps while it slides away, and a second save or close must not run.
    var done by remember { mutableStateOf(false) }
    var confirmDiscard by remember { mutableStateOf(false) }
    val save: () -> Unit = {
        entry.leaveAll()
        scope.launch {
            // The check of a key with a passphrase can still be running for what was typed last.
            if (done || !entry.recheck()) return@launch
            done = true
            graph.importSshKey(entry.privateKey.trim(), entry.passphrase)
            onClose()
        }
    }
    fun finish() {
        if (done) return
        done = true
        onClose()
    }
    val close: () -> Unit = { if (entry.empty) finish() else confirmDiscard = true }
    BackHandler(enabled = !entry.empty && !done) { confirmDiscard = true }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }

    LargeTitleScreen(
        title = stringResource(R.string.ssh_key_import),
        onBack = close,
        backIcon = R.drawable.ic_close,
        backLabel = stringResource(R.string.close),
        actions = {
            IconAction(R.drawable.ic_check, stringResource(R.string.save), save, tint = Rax.colors.link, enabled = entry.privateKey.isNotBlank())
        },
    ) {
        item(key = "key") {
            Column(Modifier.padding(top = 16.dp)) {
                Group { privateKeyRows(entry, saved = false, mono, Modifier.focusRequester(focus)) }
                entry.shownProblem(SshSignIn.OwnKey, hasPrivateKey = false, hasPassword = false)?.let { Footnote(stringResource(it)) }
            }
        }
    }

    if (confirmDiscard) {
        ConfirmDialog(
            title = stringResource(R.string.host_discard_title),
            body = null,
            action = stringResource(R.string.host_discard),
            onConfirm = ::finish,
            onDismiss = { confirmDiscard = false },
            dismiss = stringResource(R.string.host_keep_editing),
        )
    }
}
