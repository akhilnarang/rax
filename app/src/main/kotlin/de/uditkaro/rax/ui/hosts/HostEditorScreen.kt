package de.uditkaro.rax.ui.hosts

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import de.uditkaro.rax.R
import de.uditkaro.rax.data.Host
import de.uditkaro.rax.data.SshSignIn
import de.uditkaro.rax.rex.RexEndpoint
import de.uditkaro.rax.tailnet.SshKeys
import de.uditkaro.rax.theme.Rax
import de.uditkaro.rax.theme.RaxType
import de.uditkaro.rax.ui.components.ActionRow
import de.uditkaro.rax.ui.components.CheckRow
import de.uditkaro.rax.ui.components.ConfirmDialog
import de.uditkaro.rax.ui.components.Footnote
import de.uditkaro.rax.ui.components.Group
import de.uditkaro.rax.ui.components.GroupScope
import de.uditkaro.rax.ui.components.IconAction
import de.uditkaro.rax.ui.components.LargeTitleScreen
import de.uditkaro.rax.ui.components.RowBase
import de.uditkaro.rax.ui.components.SectionHeader
import de.uditkaro.rax.ui.components.SegmentedControl
import de.uditkaro.rax.ui.components.ToggleRow
import de.uditkaro.rax.ui.home.CommandBlock
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Adds or edits a computer. Rax reaches it either at a Rex address, or by signing in with SSH,
 * optionally through a jump host. [describe] turns a Rex address into the sentence under it that
 * says where Rax will connect, or why it cannot.
 */
@Composable
fun HostEditorScreen(
    host: Host?,
    /** True when [host] is only a suggestion to fill in, not a saved host. */
    isNew: Boolean,
    /** What the connected Rex reports about itself, for a saved host that is online. */
    server: ServerSummary?,
    mono: FontFamily,
    describe: (address: String, tailnet: Boolean) -> HostCheck,
    ssh: SshEditing,
    askCamera: () -> Unit,
    onSave: (Host, computer: SshSecrets, jump: SshSecrets) -> Unit,
    onDelete: (Host) -> Unit,
    onClose: () -> Unit,
) {
    val savedTarget = host?.address?.takeIf(RexEndpoint::isSsh)?.let(RexEndpoint::parseSshTarget)
    val savedJump = host?.sshJump?.let(RexEndpoint::parseSshTarget)
    // What the editor opens with.
    val startName = host?.name.orEmpty()
    val startAddress = host?.address?.takeIf { savedTarget == null }.orEmpty()
    val startTailnet = host?.tailnet ?: false
    val startSignIn = host?.sshSignIn ?: SshSignIn.PhoneKey
    var name by rememberSaveable { mutableStateOf(startName) }
    var useSsh by rememberSaveable { mutableStateOf(savedTarget != null) }
    var address by rememberSaveable { mutableStateOf(startAddress) }
    val computer = rememberSaveable(saver = SshFields.Saver) { SshFields(savedTarget) }
    var useJump by rememberSaveable { mutableStateOf(savedJump != null) }
    val jumpHost = rememberSaveable(saver = SshFields.Saver) { SshFields(savedJump) }
    var tailnet by rememberSaveable { mutableStateOf(startTailnet) }
    var tailnetTouched by rememberSaveable { mutableStateOf(host != null) }
    var signIn by rememberSaveable { mutableStateOf(startSignIn) }
    // Null signs in to the jump host the same way as to the computer.
    var jumpSignIn by rememberSaveable { mutableStateOf(host?.sshJumpSignIn) }
    // Secrets stay out of the saved state, which Android can write to disk.
    val secrets = remember { SecretEntry() }
    val jumpSecrets = remember { SecretEntry() }
    var checkSecrets by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var confirmDiscard by remember { mutableStateOf(false) }
    // The address as it was when the user last left its field or asked to save. The line under the
    // field is about this address, so it shows once the user leaves the field, and it does not
    // change or move the rows below while they type.
    var leftAddress by rememberSaveable { mutableStateOf(address) }
    val newId = rememberSaveable { UUID.randomUUID().toString() }
    val scope = rememberCoroutineScope()
    // The screen still takes taps while it slides away, and a second save or close must not run.
    var done by remember { mutableStateOf(false) }
    fun finish(action: () -> Unit) {
        if (done) return
        done = true
        action()
    }

    /** Moves an `ssh://` address typed as a Rex address into the SSH fields. */
    fun takeSshAddress(text: String): Boolean {
        if (!RexEndpoint.isSsh(text)) return false
        val target = RexEndpoint.parseSshTarget(text) ?: return false
        computer.fill(target)
        address = ""
        leftAddress = ""
        useSsh = true
        return true
    }

    // The computer Rax dials first: a MagicDNS name or a tailnet IP means the user wants Tailscale,
    // until they say otherwise.
    val firstHop = when {
        !useSsh -> address
        useJump -> jumpHost.host
        else -> computer.host
    }
    LaunchedEffect(firstHop) {
        if (!tailnetTouched) tailnet = looksLikeTailnet(firstHop)
    }
    val check = describe(address.trim(), tailnet)
    val computerProblem = if (useSsh) computer.problem(tailnet) else null
    val jumpProblem = if (useSsh && useJump) jumpHost.problem(tailnet) else null
    secrets.CheckKey()
    jumpSecrets.CheckKey()
    val secretProblem = if (useSsh) secrets.problem(signIn, ssh.hasPrivateKey, ssh.hasPassword) else null
    val jumpSecretProblem = jumpSignIn?.takeIf { useSsh && useJump }?.let { jumpSecrets.problem(it, ssh.hasJumpPrivateKey, ssh.hasJumpPassword) }
    val canSave = if (useSsh) {
        computerProblem == null && jumpProblem == null && secretProblem == null && jumpSecretProblem == null
    } else {
        address.isNotBlank() && check is HostCheck.Ok
    }
    val save: () -> Unit = save@{
        checkSecrets = true
        // An ssh:// address typed as a Rex address gets its fields and sign-in choices first.
        if (!useSsh && takeSshAddress(address.trim())) {
            computer.leaveAll()
            return@save
        }
        // So does user@host or host:port still in a computer field, as when Save is tapped while typing.
        val split = useSsh && (computer.split(computer.host) or (useJump && jumpHost.split(jumpHost.host)))
        if (useSsh) {
            computer.leaveAll()
            if (useJump) jumpHost.leaveAll()
        } else {
            leftAddress = address
        }
        if (split || !canSave) return@save
        scope.launch {
            // The check of a key with a passphrase can still be running for what was typed last.
            if (useSsh && signIn == SshSignIn.OwnKey && !secrets.recheck()) return@launch
            if (useSsh && useJump && jumpSignIn == SshSignIn.OwnKey && !jumpSecrets.recheck()) return@launch
            val saved = if (useSsh) {
                val target = computer.target()
                Host(
                    id = if (isNew || host == null) newId else host.id,
                    name = name.trim().ifEmpty { defaultName(target.host) },
                    address = target.uri,
                    tailnet = tailnet,
                    sshSignIn = signIn,
                    sshJump = if (useJump) jumpHost.target().display else null,
                    sshJumpSignIn = if (useJump) jumpSignIn else null,
                )
            } else {
                val trimmed = address.trim()
                Host(
                    id = if (isNew || host == null) newId else host.id,
                    name = name.trim().ifEmpty { defaultName(trimmed) },
                    address = trimmed,
                    tailnet = tailnet,
                    sshSignIn = signIn,
                )
            }
            finish { onSave(saved, secrets.typed(), jumpSecrets.typed()) }
        }
    }
    // Whether anything differs from what the editor opened with, so closing would lose it.
    val changed = name != startName ||
        useSsh != (savedTarget != null) ||
        address != startAddress ||
        !computer.holds(savedTarget) ||
        useJump != (savedJump != null) ||
        !jumpHost.holds(savedJump) ||
        tailnet != startTailnet ||
        signIn != startSignIn ||
        jumpSignIn != host?.sshJumpSignIn ||
        !secrets.empty || !jumpSecrets.empty
    val close: () -> Unit = {
        if (changed) {
            confirmDiscard = true
        } else {
            finish(onClose)
        }
    }
    BackHandler(enabled = changed && !done) { confirmDiscard = true }

    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { if (host == null) focus.requestFocus() }

    LargeTitleScreen(
        title = stringResource(if (isNew) R.string.add_host else R.string.host_edit),
        onBack = close,
        backIcon = R.drawable.ic_close,
        backLabel = stringResource(R.string.close),
        actions = {
            // Save with a wrong address shows what is wrong with it.
            val started = if (useSsh) computer.host.isNotBlank() else address.isNotBlank()
            IconAction(R.drawable.ic_check, stringResource(R.string.save), save, tint = Rax.colors.link, enabled = started)
        },
    ) {
        item(key = "kind") {
            SegmentedControl(
                listOf(stringResource(R.string.host_kind_rex), stringResource(R.string.host_kind_ssh)),
                if (useSsh) 1 else 0,
                onSelect = { useSsh = it == 1 },
                Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp),
            )
        }
        if (isNew && !useSsh) {
            item(key = "scan") {
                Group(Modifier.padding(top = 16.dp)) {
                    row { ActionRow(stringResource(R.string.host_scan), { scanning = true }, icon = R.drawable.ic_qr_code_scanner) }
                }
            }
        }
        item(key = "fields") {
            Column(Modifier.padding(top = 16.dp)) {
                Group {
                    row {
                        Field(
                            label = stringResource(R.string.host_name),
                            value = name,
                            onValue = { name = it },
                            placeholder = defaultName(if (useSsh) computer.host.trim() else address.trim())
                                .ifEmpty { stringResource(R.string.host_name_placeholder) },
                            style = RaxType.body,
                            keyboard = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Next),
                        )
                    }
                    if (useSsh) {
                        sshFieldRows(computer, mono, Modifier.focusRequester(focus))
                    } else {
                        row {
                            Field(
                                label = stringResource(R.string.host_address),
                                value = address,
                                onValue = { typed ->
                                    // A pasted ssh:// address fills the SSH fields.
                                    if (typed.length - address.length <= 1 || !takeSshAddress(typed.trim())) address = typed
                                },
                                placeholder = stringResource(R.string.host_address_placeholder),
                                style = RaxType.body.copy(fontFamily = mono),
                                keyboard = KeyboardOptions(
                                    keyboardType = KeyboardType.Uri,
                                    autoCorrectEnabled = false,
                                    imeAction = ImeAction.Done,
                                ),
                                onDone = save,
                                onLeave = { if (!takeSshAddress(address.trim())) leftAddress = address },
                                modifier = Modifier.focusRequester(focus),
                            )
                        }
                    }
                }
                if (useSsh) {
                    computer.shownProblem(tailnet)?.let { Footnote(stringResource(it)) }
                } else {
                    // Until the user sets Through Tailscale, it follows the address as they type it.
                    val leftTailnet = if (tailnetTouched) tailnet else looksLikeTailnet(leftAddress)
                    when (val shown = describe(leftAddress.trim(), leftTailnet)) {
                        is HostCheck.Ok -> if (shown.summary.isNotEmpty()) Footnote(shown.summary)
                        is HostCheck.Invalid -> Footnote(shown.reason)
                    }
                }
            }
        }
        if (useSsh) {
            ssh.changedHostKey?.let { changed ->
                item(key = "host-key") {
                    SectionHeader(stringResource(R.string.host_ssh_host_key))
                    Group { row { ActionRow(stringResource(R.string.host_ssh_trust), ssh.onTrust) } }
                    Footnote(stringResource(R.string.host_ssh_host_key_changed, SshKeys.fingerprint(changed) ?: changed))
                }
            }
            signInItems(
                key = "ssh",
                header = R.string.host_ssh,
                choices = SIGN_IN_CHOICES,
                selected = signIn,
                onSelect = { signIn = it ?: SshSignIn.PhoneKey },
                entry = secrets,
                hasPrivateKey = ssh.hasPrivateKey,
                hasPassword = ssh.hasPassword,
                phoneKey = ssh.phoneKey,
                phoneKeyHint = R.string.host_ssh_phone_key_hint,
                mono = mono,
                problem = secretProblem?.takeIf { checkSecrets || secrets.keyCheck != SshKeys.Check.Ok },
                onDone = save,
            )
        }
        item(key = "route") {
            SectionHeader(stringResource(R.string.host_route))
            Group {
                row {
                    ToggleRow(stringResource(R.string.host_tailnet), tailnet, {
                        tailnet = it
                        tailnetTouched = true
                    })
                }
                if (useSsh) row { ToggleRow(stringResource(R.string.host_jump), useJump, { useJump = it }) }
            }
        }
        if (useSsh && useJump) {
            item(key = "jump") {
                Column(Modifier.padding(top = 16.dp)) {
                    Group { sshFieldRows(jumpHost, mono) }
                    jumpHost.shownProblem(tailnet)?.let { Footnote(stringResource(it)) }
                }
            }
            ssh.changedJumpHostKey?.let { changed ->
                item(key = "jump-host-key") {
                    SectionHeader(stringResource(R.string.host_ssh_jump_host_key))
                    Group { row { ActionRow(stringResource(R.string.host_ssh_trust), ssh.onTrustJump) } }
                    Footnote(stringResource(R.string.host_ssh_jump_host_key_changed, SshKeys.fingerprint(changed) ?: changed))
                }
            }
            signInItems(
                key = "jump-ssh",
                header = R.string.host_jump_sign_in,
                choices = listOf<Pair<SshSignIn?, Int>>(null to R.string.host_ssh_same) + SIGN_IN_CHOICES,
                selected = jumpSignIn,
                onSelect = { jumpSignIn = it },
                entry = jumpSecrets,
                hasPrivateKey = ssh.hasJumpPrivateKey,
                hasPassword = ssh.hasJumpPassword,
                phoneKey = ssh.phoneKey,
                phoneKeyHint = R.string.host_ssh_phone_key_hint_jump,
                mono = mono,
                problem = jumpSecretProblem?.takeIf { checkSecrets || jumpSecrets.keyCheck != SshKeys.Check.Ok },
                onDone = save,
            )
        }
        if (server != null) {
            item(key = "server") {
                SectionHeader(stringResource(R.string.host_server))
                Group {
                    row {
                        RowBase(onClick = null) {
                            Text(stringResource(R.string.host_server_version), Modifier.weight(1f), style = RaxType.body, color = Rax.colors.text)
                            Text(server.version, style = RaxType.body.copy(fontFamily = mono), color = Rax.colors.textSecondary)
                        }
                    }
                }
                if (server.newerThanRax) Footnote(stringResource(R.string.host_server_newer))
            }
        }
        if (!isNew && host != null) {
            item(key = "delete") {
                Group(Modifier.padding(top = 32.dp)) {
                    row { ActionRow(stringResource(R.string.host_delete), { confirmDelete = true }, destructive = true) }
                }
            }
        }
    }

    if (scanning) {
        QrScanner(
            accept = { text ->
                val scanned = pairingAddress(text) ?: return@QrScanner false
                if (takeSshAddress(scanned)) {
                    computer.leaveAll()
                } else {
                    address = scanned
                    leftAddress = scanned
                    tailnet = looksLikeTailnet(scanned)
                    tailnetTouched = false
                    if (name.isBlank()) name = rexDeviceName(defaultName(scanned))
                }
                scanning = false
                true
            },
            askCamera = askCamera,
            onClose = { scanning = false },
        )
    }

    if (confirmDelete && host != null) {
        ConfirmDialog(
            title = stringResource(R.string.host_delete_title, host.name),
            body = stringResource(R.string.host_delete_body),
            action = stringResource(R.string.host_delete),
            onConfirm = { finish { onDelete(host) } },
            onDismiss = { confirmDelete = false },
        )
    }

    if (confirmDiscard) {
        ConfirmDialog(
            title = stringResource(R.string.host_discard_title),
            body = null,
            action = stringResource(R.string.host_discard),
            onConfirm = { finish(onClose) },
            onDismiss = { confirmDiscard = false },
            dismiss = stringResource(R.string.host_keep_editing),
        )
    }
}

private val SIGN_IN_CHOICES: List<Pair<SshSignIn?, Int>> = listOf(
    SshSignIn.PhoneKey to R.string.host_ssh_phone_key,
    SshSignIn.OwnKey to R.string.host_ssh_own_key,
    SshSignIn.Password to R.string.host_ssh_password,
)

/**
 * The computer, port and user of an SSH computer or jump host, as typed. [socket] is kept from a
 * saved `ssh://` address that named Rex's socket.
 */
@Stable
class SshFields(target: RexEndpoint.SshTarget?) {
    enum class Part { Host, Port, User }

    var host by mutableStateOf(target?.host.orEmpty())
    var port by mutableStateOf(portText(target))
    var user by mutableStateOf(target?.user.orEmpty())
    var socket by mutableStateOf(target?.socket)

    // The fields that the user has left, and what the fields held when the user last left one or
    // asked to save. The problem under the fields comes from these, so it shows once the user leaves
    // the field it is about, and it does not change or move the rows below while they type.
    private var left by mutableStateOf(if (target != null) Part.entries.toSet() else emptySet())
    private var seen by mutableStateOf(listOf(host, port, user))

    fun fill(target: RexEndpoint.SshTarget) {
        host = target.host
        port = portText(target)
        user = target.user
        socket = target.socket
    }

    /** Whether the fields hold [target] as they did when made from it. */
    fun holds(target: RexEndpoint.SshTarget?): Boolean =
        host == target?.host.orEmpty() && port == portText(target) && user == target?.user.orEmpty()

    /** Called when the user leaves [part]. A field they leave empty counts only once they filled it before. */
    fun leave(part: Part) {
        val text = when (part) {
            Part.Host -> host
            Part.Port -> port
            Part.User -> user
        }
        if (text.isNotBlank()) left = left + part
        seen = listOf(host, port, user)
    }

    fun leaveAll() {
        left = Part.entries.toSet()
        seen = listOf(host, port, user)
    }

    /**
     * `user@host[:port]` or an `ssh://` address typed into the computer field fills every field, and
     * `host:port` fills the computer and the port. Returns whether it did.
     */
    fun split(text: String): Boolean {
        val t = text.trim()
        if ('@' !in t && !RexEndpoint.isSsh(t)) {
            if (t.count { it == ':' } != 1 || t.substringAfter(':').toIntOrNull() == null) return false
            host = t.substringBefore(':')
            port = t.substringAfter(':')
            return true
        }
        val target = RexEndpoint.parseSshTarget(t) ?: return false
        fill(target)
        return true
    }

    /** Why these fields do not make an SSH address, or null when they do. */
    fun problem(tailnet: Boolean): Int? = problemOf(host, port, user, tailnet)?.second

    /** The problem to show under the fields, or null. */
    fun shownProblem(tailnet: Boolean): Int? {
        val (seenHost, seenPort, seenUser) = seen
        val (part, problem) = problemOf(seenHost, seenPort, seenUser, tailnet) ?: return null
        return problem.takeIf { part in left }
    }

    /** Why [host], [port] and [user] do not make an SSH address, with the field it is about, or null when they do. */
    private fun problemOf(host: String, port: String, user: String, tailnet: Boolean): Pair<Part, Int>? = when {
        // One colon is a port typed into the computer field; an IPv6 address has more.
        host.isBlank() || host.count { it == ':' } == 1 -> Part.Host to R.string.host_invalid_ssh_computer
        portNumber(port) == null -> Part.Port to R.string.host_invalid_ssh_port
        user.isBlank() -> Part.User to R.string.host_invalid_ssh_user_missing
        RexEndpoint.parse(target(host, port, user).uri, tailnet) !is RexEndpoint.Companion.Parsed.Ok ->
            Part.Host to R.string.host_invalid_address
        else -> null
    }

    fun target() = target(host, port, user)

    private fun target(host: String, port: String, user: String) =
        RexEndpoint.SshTarget(user.trim(), host.trim().removePrefix("[").removeSuffix("]"), portNumber(port) ?: RexEndpoint.SSH_PORT, socket)

    companion object {
        val Saver = listSaver<SshFields, String?>(
            save = { listOf(it.host, it.port, it.user, it.socket) + it.seen + it.left.joinToString(",") },
            restore = { v ->
                SshFields(null).apply {
                    host = v[0].orEmpty()
                    port = v[1].orEmpty()
                    user = v[2].orEmpty()
                    socket = v[3]
                    seen = v.subList(4, 7).map { it.orEmpty() }
                    left = v[7].orEmpty().split(',').filter { it.isNotEmpty() }.map { Part.valueOf(it) }.toSet()
                }
            },
        )
    }
}

/** The port field's text for [target]: empty for SSH's usual port. */
private fun portText(target: RexEndpoint.SshTarget?): String =
    target?.port?.takeIf { it != RexEndpoint.SSH_PORT }?.toString().orEmpty()

/** The port as typed, or 22 when the field is empty, or null when it is not a port. */
private fun portNumber(port: String): Int? =
    if (port.isBlank()) RexEndpoint.SSH_PORT else port.trim().toIntOrNull()?.takeIf { it in 1..65535 }

/** The rows for the computer, port and user of [fields]. */
private fun GroupScope.sshFieldRows(fields: SshFields, mono: FontFamily, hostModifier: Modifier = Modifier) {
    row {
        Field(
            label = stringResource(R.string.host_ssh_computer),
            value = fields.host,
            onValue = { typed ->
                // A pasted user@host or ssh:// address fills every field.
                if (typed.length - fields.host.length <= 1 || !fields.split(typed)) fields.host = typed
            },
            placeholder = stringResource(R.string.host_ssh_computer_placeholder),
            style = RaxType.body.copy(fontFamily = mono),
            keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Next),
            onLeave = {
                fields.split(fields.host)
                fields.leave(SshFields.Part.Host)
            },
            modifier = hostModifier,
        )
    }
    row {
        Field(
            label = stringResource(R.string.host_ssh_port),
            value = fields.port,
            onValue = { typed -> fields.port = typed.filter { it.isDigit() }.take(5) },
            placeholder = RexEndpoint.SSH_PORT.toString(),
            style = RaxType.body.copy(fontFamily = mono),
            keyboard = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next),
            onLeave = { fields.leave(SshFields.Part.Port) },
        )
    }
    row {
        Field(
            label = stringResource(R.string.host_ssh_user),
            value = fields.user,
            onValue = { fields.user = it.trim() },
            placeholder = stringResource(R.string.host_ssh_user_placeholder),
            style = RaxType.body.copy(fontFamily = mono),
            keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Next),
            onLeave = { fields.leave(SshFields.Part.User) },
        )
    }
}

/** A private key, its passphrase and a password as the user types them, and whether the key opens. */
@Stable
private class SecretEntry {
    var privateKey by mutableStateOf("")
    var passphrase by mutableStateOf("")
    var password by mutableStateOf("")
    var keyCheck by mutableStateOf(SshKeys.Check.Ok)

    // The key and passphrase that keyCheck is for.
    private var checked by mutableStateOf("" to "")

    val empty: Boolean get() = privateKey.isEmpty() && passphrase.isEmpty() && password.isEmpty()

    @Composable
    fun CheckKey() {
        LaunchedEffect(privateKey, passphrase) {
            // Opening a key with a passphrase takes a moment of hashing, so it waits until the typing stops.
            if (passphrase.isNotEmpty()) delay(400)
            keyCheck = checkKey(privateKey, passphrase)
            checked = privateKey to passphrase
        }
    }

    /** Whether the key opens, checked again if the last check was for older text. */
    suspend fun recheck(): Boolean = checked == (privateKey to passphrase) && keyCheck == SshKeys.Check.Ok ||
        checkKey(privateKey, passphrase) == SshKeys.Check.Ok

    /** Why Rax could not sign in with [signIn] and what was typed or saved, or null. */
    fun problem(signIn: SshSignIn, hasPrivateKey: Boolean, hasPassword: Boolean): Int? = when (signIn) {
        SshSignIn.PhoneKey -> null
        SshSignIn.OwnKey -> if (privateKey.isBlank()) {
            R.string.host_ssh_key_missing.takeUnless { hasPrivateKey }
        } else {
            when (keyCheck) {
                SshKeys.Check.Ok -> null
                SshKeys.Check.NeedsPassphrase -> R.string.host_ssh_key_needs_passphrase
                SshKeys.Check.WrongPassphrase -> R.string.host_ssh_key_wrong_passphrase
                SshKeys.Check.Invalid -> R.string.host_ssh_key_invalid
            }
        }
        SshSignIn.Password -> R.string.host_ssh_password_missing.takeIf { password.isEmpty() && !hasPassword }
    }

    fun typed() = SshSecrets(privateKey.trim().ifEmpty { null }, passphrase, password.ifEmpty { null })
}

/** A choice of how to sign in, and the key or password it needs. A null choice signs in the same way as to the computer. */
private fun LazyListScope.signInItems(
    key: String,
    header: Int,
    choices: List<Pair<SshSignIn?, Int>>,
    selected: SshSignIn?,
    onSelect: (SshSignIn?) -> Unit,
    entry: SecretEntry,
    hasPrivateKey: Boolean,
    hasPassword: Boolean,
    phoneKey: suspend () -> String,
    phoneKeyHint: Int,
    mono: FontFamily,
    problem: Int?,
    onDone: () -> Unit,
) {
    item(key = key) {
        SectionHeader(stringResource(header))
        Group {
            choices.forEach { (choice, label) ->
                row { CheckRow(stringResource(label), selected == choice, { onSelect(choice) }) }
            }
        }
    }
    if (selected == null) return
    item(key = "$key-secret") {
        Column(Modifier.padding(top = 16.dp)) {
            when (selected) {
                SshSignIn.PhoneKey -> {
                    val line by produceState<String?>(null) { value = phoneKey() }
                    line?.let { CommandBlock(it, mono, Modifier.padding(horizontal = 16.dp)) }
                    Footnote(stringResource(phoneKeyHint))
                }
                SshSignIn.OwnKey -> Group {
                    row {
                        // A pasted key is hidden like a password, so it does not show on screen or in a
                        // screenshot until the user asks to see it.
                        var shown by remember { mutableStateOf(false) }
                        Field(
                            label = stringResource(R.string.host_ssh_private_key),
                            value = entry.privateKey,
                            onValue = { entry.privateKey = it },
                            placeholder = stringResource(
                                if (hasPrivateKey) R.string.host_ssh_saved else R.string.host_ssh_private_key_placeholder,
                            ),
                            style = RaxType.footnote.copy(fontFamily = mono),
                            keyboard = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                            // Still a multi-line field while hidden, so a pasted key keeps its line breaks.
                            singleLine = false,
                            maxLines = if (shown) 8 else 1,
                            hidden = !shown,
                            trailing = if (entry.privateKey.isEmpty()) null else {
                                {
                                    IconAction(
                                        if (shown) R.drawable.ic_visibility_off else R.drawable.ic_visibility,
                                        stringResource(if (shown) R.string.host_ssh_hide_key else R.string.host_ssh_show_key),
                                        { shown = !shown },
                                        tint = Rax.colors.link,
                                    )
                                }
                            },
                        )
                    }
                    if (entry.keyCheck == SshKeys.Check.NeedsPassphrase || entry.keyCheck == SshKeys.Check.WrongPassphrase ||
                        entry.passphrase.isNotEmpty()
                    ) {
                        row {
                            Field(
                                label = stringResource(R.string.host_ssh_passphrase),
                                value = entry.passphrase,
                                onValue = { entry.passphrase = it },
                                placeholder = "",
                                style = RaxType.body,
                                keyboard = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                                hidden = true,
                            )
                        }
                    }
                }
                SshSignIn.Password -> Group {
                    row {
                        Field(
                            label = stringResource(R.string.host_ssh_password),
                            value = entry.password,
                            onValue = { entry.password = it },
                            placeholder = if (hasPassword) stringResource(R.string.host_ssh_saved) else "",
                            style = RaxType.body,
                            keyboard = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false, imeAction = ImeAction.Done),
                            onDone = onDone,
                            hidden = true,
                        )
                    }
                }
            }
            if (problem != null) Footnote(stringResource(problem))
        }
    }
}

data class ServerSummary(val version: String, val newerThanRax: Boolean)

sealed interface HostCheck {
    data class Ok(val summary: String) : HostCheck
    data class Invalid(val reason: String) : HostCheck
}

/** What the editor needs for a host that Rax reaches through SSH. */
class SshEditing(
    /** The line for authorized_keys of the key Rax made on this phone, made the first time it is asked for. */
    val phoneKey: suspend () -> String,
    /** Whether a private key or a password is saved for the host. */
    val hasPrivateKey: Boolean,
    val hasPassword: Boolean,
    /** The host key the computer showed instead of the saved one, or null. */
    val changedHostKey: String?,
    val onTrust: () -> Unit,
    /** The same for the jump host. */
    val hasJumpPrivateKey: Boolean = false,
    val hasJumpPassword: Boolean = false,
    val changedJumpHostKey: String? = null,
    val onTrustJump: () -> Unit = {},
)

/** What the user typed to sign in. A null key or password keeps the saved one. */
data class SshSecrets(val privateKey: String?, val passphrase: String, val password: String?)

@Composable
private fun Field(
    label: String,
    value: String,
    onValue: (String) -> Unit,
    placeholder: String,
    style: TextStyle,
    keyboard: KeyboardOptions,
    modifier: Modifier = Modifier,
    onDone: () -> Unit = {},
    /** Runs when the user leaves the field after being in it. */
    onLeave: () -> Unit = {},
    singleLine: Boolean = true,
    maxLines: Int = if (singleLine) 1 else 8,
    hidden: Boolean = false,
    /** A button at the end of the row, such as one that shows what [hidden] hides. */
    trailing: (@Composable () -> Unit)? = null,
) {
    val c = Rax.colors
    var focused by remember { mutableStateOf(false) }
    // The label and the padding are part of the field, so a tap anywhere on the row focuses it.
    BasicTextField(
        value = value,
        onValueChange = onValue,
        modifier = modifier.fillMaxWidth().onFocusChanged {
            if (focused && !it.isFocused) onLeave()
            focused = it.isFocused
        },
        textStyle = style.copy(color = c.text),
        singleLine = singleLine,
        maxLines = maxLines,
        visualTransformation = if (hidden) PasswordVisualTransformation() else VisualTransformation.None,
        cursorBrush = SolidColor(c.accent),
        keyboardOptions = keyboard,
        keyboardActions = KeyboardActions(onDone = { onDone() }),
        decorationBox = { inner ->
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = if (trailing == null) 16.dp else 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(vertical = 10.dp)) {
                    Text(label, style = RaxType.footnote, color = c.textSecondary)
                    Box(Modifier.fillMaxWidth().padding(top = 4.dp)) {
                        if (value.isEmpty()) Text(placeholder, style = style, color = c.textTertiary, maxLines = 1)
                        inner()
                    }
                }
                trailing?.invoke()
            }
        },
    )
}

fun looksLikeTailnet(address: String): Boolean {
    val host = RexEndpoint.hostOf(address)?.lowercase() ?: return false
    if (host.endsWith(".ts.net")) return true
    // fd7a:115c:a1e0::/48 and 100.64.0.0/10, the ranges Tailscale gives its nodes.
    if (host.startsWith("fd7a:115c:a1e0:")) return true
    val parts = host.split('.').mapNotNull { it.toIntOrNull() }
    return parts.size == 4 && parts[0] == 100 && parts[1] in 64..127
}

/** The first label of a host name, or the address itself for an IP. */
fun defaultName(address: String): String {
    val host = RexEndpoint.hostOf(address) ?: return ""
    return if (RexEndpoint.isIpLiteral(host)) host else host.substringBefore('.')
}

/**
 * The address in a scanned QR code, such as the one `rex server tailscale pair` shows, or null when
 * the code holds no Rex address. Only a full URL counts, since any word would parse as a host name.
 * A secure address on the usual port becomes its bare name, the way a person types it.
 */
fun pairingAddress(text: String): String? {
    val t = text.trim()
    if (!t.contains("://")) return null
    val endpoint = (RexEndpoint.parse(t, looksLikeTailnet(t)) as? RexEndpoint.Companion.Parsed.Ok)?.endpoint ?: return null
    return if (endpoint.secure && endpoint.base.port == 443) endpoint.base.host else t
}

/** Whether [text] is a private key that [passphrase] opens. Empty text is fine, because it keeps the saved key. */
private suspend fun checkKey(text: String, passphrase: String): SshKeys.Check =
    if (text.isBlank()) SshKeys.Check.Ok else withContext(Dispatchers.Default) { SshKeys.check(text.trim(), passphrase) }

/** Rex names its own tailnet device after the computer, as `rex` or `studio-rex`. */
fun rexDeviceName(hostName: String): String = hostName.removeSuffix("-rex").removePrefix("rex-").ifEmpty { hostName }
