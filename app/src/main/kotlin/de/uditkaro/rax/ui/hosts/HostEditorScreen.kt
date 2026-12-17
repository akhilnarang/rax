package de.uditkaro.rax.ui.hosts

import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    /** Android may no longer show its prompt for the camera, so asking for it can open system settings. */
    cameraRefused: Boolean,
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
    val nameField = rememberTextFieldState(startName)
    fun name() = nameField.text.toString()
    var useSsh by rememberSaveable { mutableStateOf(savedTarget != null) }
    val addressField = rememberTextFieldState(startAddress)
    fun address() = addressField.text.toString()
    val computer = rememberSaveable(saver = SshFields.Saver) { SshFields(savedTarget) }
    var useJump by rememberSaveable { mutableStateOf(savedJump != null) }
    val jumpHost = rememberSaveable(saver = SshFields.Saver) { SshFields(savedJump, jump = true) }
    var tailnet by rememberSaveable { mutableStateOf(startTailnet) }
    var tailnetTouched by rememberSaveable { mutableStateOf(host != null) }
    var signIn by rememberSaveable { mutableStateOf(startSignIn) }
    // The way to sign in to the jump host that the user chose, where null is Same as the computer.
    var jumpChoice by rememberSaveable { mutableStateOf(host?.sshJumpSignIn) }
    val jumpSignIn = jumpSignInOf(signIn, jumpChoice)
    // Secrets stay out of the saved state, which Android can write to disk.
    val held = viewModel { HeldSecrets() }
    val secrets = held.computer
    val jumpSecrets = held.jump
    var scanning by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var confirmDiscard by remember { mutableStateOf(false) }
    // The address as it was when the user last left its field or asked to save. The line under the
    // field is about this address, so it shows once the user leaves the field, and it does not
    // change or move the rows below while they type.
    var leftAddress by rememberSaveable { mutableStateOf(startAddress) }
    val newId = rememberSaveable { UUID.randomUUID().toString() }
    val scope = rememberCoroutineScope()
    // The screen still takes taps while it slides away, and a second save or close must not run.
    var done by remember { mutableStateOf(false) }
    fun finish(action: () -> Unit) {
        if (done) return
        done = true
        action()
    }

    /**
     * Fills the SSH fields from an `ssh://` address typed as a Rex address, and returns whether [text] was
     * one. The caller empties the address field.
     */
    fun takeSshAddress(text: String): Boolean {
        if (!RexEndpoint.isSsh(text)) return false
        val target = RexEndpoint.parseSshTarget(text) ?: return false
        computer.fill(target)
        leftAddress = ""
        useSsh = true
        return true
    }
    val addressInput = remember {
        InputTransformation {
            // A pasted ssh:// address fills the SSH fields.
            if (length - originalText.length > 1 && takeSshAddress(asCharSequence().toString().trim())) replace(0, length, "")
        }
    }

    // The computer Rax dials first: a MagicDNS name or a tailnet IP means the user wants Tailscale,
    // until they say otherwise.
    val firstHop = when {
        !useSsh -> address()
        useJump -> jumpHost.host
        else -> computer.host
    }
    LaunchedEffect(firstHop) {
        if (!tailnetTouched) tailnet = looksLikeTailnet(firstHop)
    }
    val check = describe(address().trim(), tailnet)
    val computerProblem = if (useSsh) computer.problem(tailnet) else null
    val jumpProblem = if (useSsh && useJump) jumpHost.problem(tailnet) else null
    secrets.CheckKey()
    jumpSecrets.CheckKey()
    // A saved password belongs to the computer and port it was typed for, so after either changes it is typed again.
    val passwordSaved = ssh.hasPassword && sameComputer(savedTarget, computer.target())
    val jumpPasswordSaved = ssh.hasJumpPassword && sameComputer(savedJump, jumpHost.target())
    val secretProblem = if (useSsh) secrets.problem(signIn, ssh.hasPrivateKey, passwordSaved) else null
    val jumpSecretProblem = jumpSignIn?.takeIf { useSsh && useJump }?.let { jumpSecrets.problem(it, ssh.hasJumpPrivateKey, jumpPasswordSaved) }
    val canSave = if (useSsh) {
        computerProblem == null && jumpProblem == null && secretProblem == null && jumpSecretProblem == null
    } else {
        address().isNotBlank() && check is HostCheck.Ok
    }
    SecureWindow(secrets.showsKey || jumpSecrets.showsKey)
    val save: () -> Unit = save@{
        secrets.leaveAll()
        jumpSecrets.leaveAll()
        // An ssh:// address typed as a Rex address gets its fields and sign-in choices first.
        if (!useSsh && takeSshAddress(address().trim())) {
            addressField.clearText()
            computer.leaveAll()
            return@save
        }
        // So does user@host or host:port still in a computer field, as when Save is tapped while typing.
        val split = useSsh && (computer.split(computer.host) or (useJump && jumpHost.split(jumpHost.host)))
        if (useSsh) {
            computer.leaveAll()
            if (useJump) jumpHost.leaveAll()
        } else {
            leftAddress = address()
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
                    name = name().trim().ifEmpty { defaultName(target.host) },
                    address = target.uri,
                    tailnet = tailnet,
                    sshSignIn = signIn,
                    sshJump = if (useJump) jumpHost.target().display else null,
                    sshJumpSignIn = if (useJump) jumpSignIn else null,
                )
            } else {
                val trimmed = address().trim()
                Host(
                    id = if (isNew || host == null) newId else host.id,
                    name = name().trim().ifEmpty { defaultName(trimmed) },
                    address = trimmed,
                    tailnet = tailnet,
                    sshSignIn = signIn,
                )
            }
            finish { onSave(saved, secrets.typed(), jumpSecrets.typed()) }
        }
    }
    // Whether anything differs from what the editor opened with, so closing would lose it.
    val changed = name() != startName ||
        useSsh != (savedTarget != null) ||
        address() != startAddress ||
        !computer.holds(savedTarget) ||
        useJump != (savedJump != null) ||
        !jumpHost.holds(savedJump) ||
        tailnet != startTailnet ||
        signIn != startSignIn ||
        jumpSignIn != jumpSignInOf(startSignIn, host?.sshJumpSignIn) ||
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
            val started = if (useSsh) computer.host.isNotBlank() else address().isNotBlank()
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
                            state = nameField,
                            placeholder = defaultName(if (useSsh) computer.host.trim() else address().trim())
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
                                state = addressField,
                                placeholder = stringResource(R.string.host_address_placeholder),
                                style = RaxType.body.copy(fontFamily = mono),
                                keyboard = KeyboardOptions(
                                    keyboardType = KeyboardType.Uri,
                                    autoCorrectEnabled = false,
                                    imeAction = ImeAction.Done,
                                ),
                                input = addressInput,
                                onDone = save,
                                onLeave = { if (takeSshAddress(address().trim())) addressField.clearText() else leftAddress = address() },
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
                choices = SshSignIn.entries,
                selected = signIn,
                onSelect = { signIn = it ?: SshSignIn.PhoneKey },
                entry = secrets,
                hasPrivateKey = ssh.hasPrivateKey,
                hasPassword = passwordSaved,
                phoneKey = ssh.phoneKey,
                phoneKeyHint = R.string.host_ssh_phone_key_hint,
                mono = mono,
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
                SectionHeader(stringResource(R.string.host_jump_host))
                Group { sshFieldRows(jumpHost, mono) }
                jumpHost.shownProblem(tailnet)?.let { Footnote(stringResource(it)) }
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
                choices = jumpSignInChoices(signIn),
                selected = jumpSignIn,
                onSelect = { jumpChoice = it },
                entry = jumpSecrets,
                hasPrivateKey = ssh.hasJumpPrivateKey,
                hasPassword = jumpPasswordSaved,
                phoneKey = ssh.phoneKey,
                phoneKeyHint = R.string.host_ssh_phone_key_hint_jump,
                mono = mono,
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
                    addressField.clearText()
                    computer.leaveAll()
                } else {
                    addressField.setTextAndPlaceCursorAtEnd(scanned)
                    leftAddress = scanned
                    tailnet = looksLikeTailnet(scanned)
                    tailnetTouched = false
                    if (name().isBlank()) nameField.setTextAndPlaceCursorAtEnd(rexDeviceName(defaultName(scanned)))
                }
                scanning = false
                true
            },
            askCamera = askCamera,
            cameraRefused = cameraRefused,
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

/** The label of a way to sign in. Null signs in to a jump host the same way as to the computer. */
private fun signInLabel(signIn: SshSignIn?): Int = when (signIn) {
    null -> R.string.host_ssh_same
    SshSignIn.PhoneKey -> R.string.host_ssh_phone_key
    SshSignIn.OwnKey -> R.string.host_ssh_own_key
    SshSignIn.Password -> R.string.host_ssh_password
}

/**
 * The computer, port and user of an SSH computer or of its [jump] host, as typed, and the socket that a
 * pasted, scanned or saved `ssh://` address named in place of Rex's own. A jump host has no socket.
 */
@Stable
class SshFields private constructor(host: String, port: String, user: String, socket: String?, left: Set<Part>, val jump: Boolean) {
    enum class Part { Host, Port, User }

    constructor(target: RexEndpoint.SshTarget?, jump: Boolean = false) : this(
        target?.host.orEmpty(),
        portText(target),
        target?.user.orEmpty(),
        target?.socket.takeUnless { jump },
        if (target != null) Part.entries.toSet() else emptySet(),
        jump,
    )

    val hostField = TextFieldState(host)
    val portField = TextFieldState(port)
    val userField = TextFieldState(user)

    /** Shown while it holds a path, so the user sees where Rax connects. The user can only clear it. */
    val socketField = TextFieldState(socket.orEmpty())
    val host: String get() = hostField.text.toString()
    val port: String get() = portField.text.toString()
    val user: String get() = userField.text.toString()
    val socket: String? get() = socketField.text.toString().ifEmpty { null }

    // The fields that the user has left, and what the fields held when the user last left one or
    // asked to save. The problem under the fields comes from these, so it shows once the user leaves
    // the field it is about, and it does not change or move the rows below while they type.
    private var left by mutableStateOf(left)
    private var seen by mutableStateOf(listOf(host, port, user))

    fun fill(target: RexEndpoint.SshTarget) {
        split(target) { hostField.setTextAndPlaceCursorAtEnd(it) }
    }

    /** Whether the fields hold [target] as they did when made from it. */
    fun holds(target: RexEndpoint.SshTarget?): Boolean =
        host == target?.host.orEmpty() && port == portText(target) && user == target?.user.orEmpty() &&
            socket == target?.socket.takeUnless { jump }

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
     * `host:port` fills the computer and the port. Returns whether it did. [setHost] puts the computer
     * into its field, which an edit of that field does to its own text.
     */
    fun split(text: String, setHost: (String) -> Unit = { hostField.setTextAndPlaceCursorAtEnd(it) }): Boolean {
        val t = text.trim()
        if ('@' !in t && !RexEndpoint.isSsh(t)) {
            if (t.count { it == ':' } != 1 || t.substringAfter(':').toIntOrNull() == null) return false
            setHost(t.substringBefore(':'))
            portField.setTextAndPlaceCursorAtEnd(t.substringAfter(':'))
            return true
        }
        split(RexEndpoint.parseSshTarget(t) ?: return false, setHost)
        return true
    }

    private fun split(target: RexEndpoint.SshTarget, setHost: (String) -> Unit) {
        setHost(target.host)
        portField.setTextAndPlaceCursorAtEnd(portText(target))
        userField.setTextAndPlaceCursorAtEnd(target.user)
        if (!jump) socketField.setTextAndPlaceCursorAtEnd(target.socket.orEmpty())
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
        host.isBlank() || host.count { it == ':' } == 1 ->
            Part.Host to if (jump) R.string.host_invalid_jump_computer else R.string.host_invalid_ssh_computer
        portNumber(port) == null -> Part.Port to R.string.host_invalid_ssh_port
        user.isBlank() -> Part.User to if (jump) R.string.host_invalid_jump_user_missing else R.string.host_invalid_ssh_user_missing
        RexEndpoint.parse(target(host, port, user).uri, tailnet) !is RexEndpoint.Companion.Parsed.Ok ->
            Part.Host to R.string.host_invalid_address
        else -> null
    }

    fun target() = target(host, port, user)

    private fun target(host: String, port: String, user: String) =
        RexEndpoint.SshTarget(user.trim(), host.trim().removePrefix("[").removeSuffix("]"), portNumber(port) ?: RexEndpoint.SSH_PORT, socket)

    companion object {
        val Saver = listSaver<SshFields, String?>(
            save = { listOf(it.host, it.port, it.user, it.socket) + it.seen + it.left.joinToString(",") + it.jump.toString() },
            restore = { v ->
                val left = v[7].orEmpty().split(',').filter { it.isNotEmpty() }.map { Part.valueOf(it) }.toSet()
                SshFields(v[0].orEmpty(), v[1].orEmpty(), v[2].orEmpty(), v[3], left, jump = v[8] == "true").apply {
                    seen = v.subList(4, 7).map { it.orEmpty() }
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
            state = fields.hostField,
            placeholder = stringResource(R.string.host_ssh_computer_placeholder),
            style = RaxType.body.copy(fontFamily = mono),
            keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Next),
            input = remember(fields) {
                InputTransformation {
                    // A pasted user@host or ssh:// address fills every field.
                    if (length - originalText.length > 1) fields.split(asCharSequence().toString()) { replace(0, length, it) }
                }
            },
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
            state = fields.portField,
            placeholder = RexEndpoint.SSH_PORT.toString(),
            style = RaxType.body.copy(fontFamily = mono),
            keyboard = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next),
            input = PortInput,
            onLeave = { fields.leave(SshFields.Part.Port) },
        )
    }
    row {
        Field(
            label = stringResource(R.string.host_ssh_user),
            state = fields.userField,
            placeholder = stringResource(R.string.host_ssh_user_placeholder),
            style = RaxType.body.copy(fontFamily = mono),
            keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Next),
            input = TrimInput,
            onLeave = { fields.leave(SshFields.Part.User) },
        )
    }
    if (fields.socket != null) {
        row {
            Field(
                label = stringResource(R.string.host_ssh_socket),
                state = fields.socketField,
                placeholder = "",
                style = RaxType.body.copy(fontFamily = mono),
                keyboard = KeyboardOptions.Default,
                readOnly = true,
                trailing = {
                    IconAction(R.drawable.ic_close, stringResource(R.string.host_ssh_socket_clear), { fields.socketField.clearText() }, tint = Rax.colors.link)
                },
            )
        }
    }
}

/** Keeps the digits of what is typed into a port field, five at most. */
private val PortInput = InputTransformation {
    val digits = asCharSequence().filter { it.isDigit() }.take(5)
    if (digits.length != length) replace(0, length, digits)
}

/** Drops spaces around what is typed into a field. */
private val TrimInput = InputTransformation {
    val trimmed = asCharSequence().trim()
    if (trimmed.length != length) replace(0, length, trimmed)
}

/**
 * The secrets a screen holds for as long as it is in the back stack, so a screen opened on top of it, such as a
 * pane from a notification, leaves them in place. A ViewModel keeps them out of the saved state.
 */
internal class HeldSecrets : ViewModel() {
    val computer = SecretEntry()
    val jump = SecretEntry()
}

/** A private key, its passphrase and a password as the user types them, and whether the key opens. */
@Stable
internal class SecretEntry {
    /** The private key with its passphrase, and the password. */
    enum class Part { Key, Password }

    val privateKeyField = TextFieldState()
    val passphraseField = TextFieldState()
    val passwordField = TextFieldState()
    val privateKey: String get() = privateKeyField.text.toString()
    val passphrase: String get() = passphraseField.text.toString()
    val password: String get() = passwordField.text.toString()

    /** Whether the user asked to see the private key in place of dots. */
    var keyShown by mutableStateOf(false)

    /** Whether the private key is on screen as text. */
    val showsKey: Boolean get() = keyShown && privateKey.isNotEmpty()

    private data class Checked(val privateKey: String, val passphrase: String, val result: SshKeys.Check)

    /** The last check, and the key and passphrase it was for. */
    private var checked by mutableStateOf(Checked("", "", SshKeys.Check.Ok))

    /** What the fields held when the user last left one or asked to save, with the check of that key once it is done. */
    private data class Seen(val privateKey: String, val passphrase: String, val password: String, val check: SshKeys.Check?)

    // The parts that the user has left, and what the fields held when the user last left one or asked
    // to save. The problem under the fields comes from these, so it shows once the user leaves the field
    // it is about, and it does not change or move the rows below while they type.
    private var left by mutableStateOf(emptySet<Part>())
    private var seen by mutableStateOf<Seen?>(null)

    // A check runs to its end even when the screen no longer needs it, so checks run one at a time and
    // one that waits is dropped when newer text replaces it.
    private val checking = Mutex()

    val empty: Boolean get() = privateKey.isEmpty() && passphrase.isEmpty() && password.isEmpty()

    /** Whether the key needs its passphrase field. */
    val needsPassphrase: Boolean
        get() = checked.result == SshKeys.Check.NeedsPassphrase || checked.result == SshKeys.Check.WrongPassphrase || passphrase.isNotEmpty()

    @Composable
    fun CheckKey() {
        val privateKey = privateKey
        val noPassphrase = passphrase.isEmpty()
        // A key is checked as it changes, and again when its passphrase is cleared, which shows whether it
        // needs one. A passphrase is checked once the user leaves its field or asks to save, because each
        // check of one runs the key's slow hashing.
        LaunchedEffect(privateKey) { check(privateKey, passphrase) }
        LaunchedEffect(noPassphrase) { if (noPassphrase) check(privateKey, "") }
        val seen = seen
        LaunchedEffect(seen) { if (seen != null && seen.check == null) check(seen.privateKey, seen.passphrase) }
    }

    private suspend fun check(privateKey: String, passphrase: String): SshKeys.Check = checking.withLock {
        val result = checked.takeIf { it.privateKey == privateKey && it.passphrase == passphrase }?.result
            ?: checkKey(privateKey, passphrase)
        checked = Checked(privateKey, passphrase, result)
        seen?.let { s -> if (s.check == null && s.privateKey == privateKey && s.passphrase == passphrase) seen = s.copy(check = result) }
        result
    }

    /** Whether the key opens with the passphrase, checked first if no check was for this text. */
    suspend fun recheck(): Boolean = check(privateKey, passphrase) == SshKeys.Check.Ok

    /** Called when the user leaves a field of [part]. One they leave empty counts only once they filled it before. */
    fun leave(part: Part) {
        val filled = when (part) {
            Part.Key -> privateKey.isNotBlank() || passphrase.isNotEmpty()
            Part.Password -> password.isNotEmpty()
        }
        if (filled) left = left + part
        see()
    }

    /** Called when the user asks to save. */
    fun leaveAll() {
        left = Part.entries.toSet()
        see()
    }

    private fun see() {
        val k = privateKey
        val p = passphrase
        seen = Seen(k, p, password, checked.takeIf { it.privateKey == k && it.passphrase == p }?.result)
    }

    /**
     * Why Rax could not sign in with [signIn] and what is typed or saved, or null. A key whose check has not
     * finished counts as no problem here; saving checks it first.
     */
    fun problem(signIn: SshSignIn, hasPrivateKey: Boolean, hasPassword: Boolean): Int? {
        val check = checked.takeIf { it.privateKey == privateKey && it.passphrase == passphrase }?.result
        return problemOf(signIn, privateKey, check, password, hasPrivateKey, hasPassword)
    }

    /** The problem to show under the fields, or null. */
    fun shownProblem(signIn: SshSignIn, hasPrivateKey: Boolean, hasPassword: Boolean): Int? {
        val s = seen ?: return null
        val part = if (signIn == SshSignIn.Password) Part.Password else Part.Key
        if (part !in left) return null
        return problemOf(signIn, s.privateKey, s.check, s.password, hasPrivateKey, hasPassword)
    }

    private fun problemOf(
        signIn: SshSignIn,
        privateKey: String,
        check: SshKeys.Check?,
        password: String,
        hasPrivateKey: Boolean,
        hasPassword: Boolean,
    ): Int? = when (signIn) {
        SshSignIn.PhoneKey -> null
        SshSignIn.OwnKey -> if (privateKey.isBlank()) {
            R.string.host_ssh_key_missing.takeUnless { hasPrivateKey }
        } else {
            when (check) {
                null, SshKeys.Check.Ok -> null
                SshKeys.Check.NeedsPassphrase -> R.string.host_ssh_key_needs_passphrase
                SshKeys.Check.WrongPassphrase -> R.string.host_ssh_key_wrong_passphrase
                SshKeys.Check.Invalid -> R.string.host_ssh_key_invalid
            }
        }
        SshSignIn.Password -> R.string.host_ssh_password_missing.takeIf { password.isEmpty() && !hasPassword }
    }

    fun typed() = SshSecrets(privateKey.trim().ifEmpty { null }, passphrase, password.ifEmpty { null })
}

/** Keeps the window out of screenshots and the recent apps' thumbnails while [secure] is true. */
@Composable
internal fun SecureWindow(secure: Boolean) {
    val window = LocalActivity.current?.window ?: return
    DisposableEffect(window, secure) {
        if (secure) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { if (secure) window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
}

/** A choice of how to sign in, and the key or password it needs. A null choice signs in the same way as to the computer. */
private fun LazyListScope.signInItems(
    key: String,
    header: Int,
    choices: List<SshSignIn?>,
    selected: SshSignIn?,
    onSelect: (SshSignIn?) -> Unit,
    entry: SecretEntry,
    hasPrivateKey: Boolean,
    hasPassword: Boolean,
    phoneKey: suspend () -> String,
    phoneKeyHint: Int,
    mono: FontFamily,
    onDone: () -> Unit,
) {
    item(key = key) {
        SectionHeader(stringResource(header))
        Group {
            choices.forEach { choice ->
                row { CheckRow(stringResource(signInLabel(choice)), selected == choice, { onSelect(choice) }) }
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
                SshSignIn.OwnKey -> Group { privateKeyRows(entry, hasPrivateKey, mono) }
                SshSignIn.Password -> Group {
                    row {
                        Field(
                            label = stringResource(R.string.host_ssh_password),
                            state = entry.passwordField,
                            placeholder = if (hasPassword) stringResource(R.string.host_ssh_saved) else "",
                            style = RaxType.body,
                            keyboard = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false, imeAction = ImeAction.Done),
                            onDone = onDone,
                            onLeave = { entry.leave(SecretEntry.Part.Password) },
                            hidden = true,
                        )
                    }
                }
            }
            entry.shownProblem(selected, hasPrivateKey, hasPassword)?.let { Footnote(stringResource(it)) }
        }
    }
}

/**
 * The rows for a private key and, when the key needs one, its passphrase. [saved] says that a key is saved
 * already, which an empty field keeps.
 */
internal fun GroupScope.privateKeyRows(entry: SecretEntry, saved: Boolean, mono: FontFamily, keyModifier: Modifier = Modifier) {
    row {
        // A pasted key is hidden like a password, so it does not show on screen or in a
        // screenshot until the user asks to see it.
        val shown = entry.keyShown
        Field(
            label = stringResource(R.string.host_ssh_private_key),
            state = entry.privateKeyField,
            placeholder = stringResource(if (saved) R.string.host_ssh_saved else R.string.host_ssh_private_key_placeholder),
            style = RaxType.footnote.copy(fontFamily = mono),
            keyboard = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
            modifier = keyModifier,
            onLeave = { entry.leave(SecretEntry.Part.Key) },
            // Still a multi-line field while hidden, so a pasted key keeps its line breaks.
            lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = if (shown) 8 else 1),
            hidden = !shown,
            trailing = if (entry.privateKey.isEmpty()) null else {
                {
                    IconAction(
                        if (shown) R.drawable.ic_visibility_off else R.drawable.ic_visibility,
                        stringResource(if (shown) R.string.host_ssh_hide_key else R.string.host_ssh_show_key),
                        { entry.keyShown = !shown },
                        tint = Rax.colors.link,
                    )
                }
            },
        )
    }
    if (entry.needsPassphrase) {
        row {
            Field(
                label = stringResource(R.string.host_ssh_passphrase),
                state = entry.passphraseField,
                placeholder = "",
                style = RaxType.body,
                keyboard = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                onLeave = { entry.leave(SecretEntry.Part.Key) },
                hidden = true,
            )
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
    /** The line for authorized_keys of the phone's key. Rax makes its key the first time this is asked for. */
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
internal fun Field(
    label: String,
    state: TextFieldState,
    placeholder: String,
    style: TextStyle,
    keyboard: KeyboardOptions,
    modifier: Modifier = Modifier,
    /** Changes what the user types or pastes before the field takes it. */
    input: InputTransformation? = null,
    /** Runs for the keyboard's action key, in place of what the key does by default. */
    onDone: (() -> Unit)? = null,
    /** Runs when the user leaves the field after being in it. */
    onLeave: () -> Unit = {},
    lineLimits: TextFieldLineLimits = TextFieldLineLimits.SingleLine,
    hidden: Boolean = false,
    readOnly: Boolean = false,
    /** A button at the end of the row, such as one that shows what [hidden] hides. */
    trailing: (@Composable () -> Unit)? = null,
) {
    val c = Rax.colors
    var focused by remember { mutableStateOf(false) }
    // The label and the padding are part of the field, so a tap anywhere on the row focuses it.
    BasicTextField(
        state = state,
        modifier = modifier
            .fillMaxWidth()
            .onFocusChanged {
                if (focused && !it.isFocused) onLeave()
                focused = it.isFocused
            }
            .then(if (hidden) Modifier.semantics { password() } else Modifier),
        readOnly = readOnly,
        inputTransformation = input,
        textStyle = style.copy(color = c.text),
        keyboardOptions = keyboard,
        onKeyboardAction = onDone?.let { done -> KeyboardActionHandler { done() } },
        lineLimits = lineLimits,
        cursorBrush = SolidColor(c.accent),
        outputTransformation = if (hidden) Dots else null,
        decorator = { inner ->
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = if (trailing == null) 16.dp else 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(vertical = 10.dp)) {
                    Text(label, style = RaxType.footnote, color = c.textSecondary)
                    Box(Modifier.fillMaxWidth().padding(top = 4.dp)) {
                        if (state.text.isEmpty()) Text(placeholder, style = style, color = c.textTertiary, maxLines = 1)
                        inner()
                    }
                }
                trailing?.invoke()
            }
        },
    )
}

/** Shows a dot for each character, as a password field does. */
private val Dots = OutputTransformation {
    // One character at a time, so the cursor keeps its place among the dots.
    for (i in 0 until length) replace(i, i + 1, "\u2022")
}

fun looksLikeTailnet(address: String): Boolean {
    val host = RexEndpoint.hostOf(address)?.lowercase() ?: return false
    if (host.endsWith(".ts.net")) return true
    // fd7a:115c:a1e0::/48 and 100.64.0.0/10, the ranges Tailscale gives its nodes.
    if (host.startsWith("fd7a:115c:a1e0:")) return true
    val parts = host.split('.').mapNotNull { it.toIntOrNull() }
    return parts.size == 4 && parts[0] == 100 && parts[1] in 64..127
}

/**
 * The first label of the name of the computer that [address] connects to, or the address itself for an IP, or
 * empty when [address] is not one Rax can connect to.
 */
fun defaultName(address: String): String {
    val endpoint = (RexEndpoint.parse(address, tailnet = false) as? RexEndpoint.Companion.Parsed.Ok)?.endpoint ?: return ""
    // The parsed name is in lower case, and the name as typed keeps its capitals.
    val host = RexEndpoint.hostOf(address)?.takeIf { it.equals(endpoint.host, ignoreCase = true) } ?: endpoint.host
    return if (RexEndpoint.isIpLiteral(host)) host else host.substringBefore('.')
}

/**
 * The address in a scanned QR code, such as the one `rex server tailscale pair` shows, or null when
 * the code holds no Rex address. Only a full URL counts, since any word would parse as a host name.
 * A secure address on the usual port becomes its bare name, the way a person types it, when the
 * editor makes the same address of that name again.
 */
fun pairingAddress(text: String): String? {
    val t = text.trim()
    if (!t.contains("://")) return null
    val endpoint = (RexEndpoint.parse(t, looksLikeTailnet(t)) as? RexEndpoint.Companion.Parsed.Ok)?.endpoint ?: return null
    if (!endpoint.secure || endpoint.base.port != 443) return t
    val bare = endpoint.base.host
    val again = (RexEndpoint.parse(bare, looksLikeTailnet(bare)) as? RexEndpoint.Companion.Parsed.Ok)?.endpoint
    return if (again == endpoint) bare else t
}

/** Whether [text] is a private key that [passphrase] opens. Empty text is fine, because it keeps the saved key. */
private suspend fun checkKey(text: String, passphrase: String): SshKeys.Check =
    if (text.isBlank()) SshKeys.Check.Ok else withContext(Dispatchers.Default) { SshKeys.check(text.trim(), passphrase) }

/** Rex names its own tailnet device after the computer, as `rex` or `studio-rex`. */
fun rexDeviceName(hostName: String): String = hostName.removeSuffix("-rex").removePrefix("rex-").ifEmpty { hostName }
