package de.uditkaro.rax.ui.hosts

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
    var name by rememberSaveable { mutableStateOf(host?.name.orEmpty()) }
    var useSsh by rememberSaveable { mutableStateOf(savedTarget != null) }
    var address by rememberSaveable { mutableStateOf(host?.address?.takeIf { savedTarget == null }.orEmpty()) }
    val computer = rememberSaveable(saver = SshFields.Saver) { SshFields(savedTarget) }
    var useJump by rememberSaveable { mutableStateOf(savedJump != null) }
    val jumpHost = rememberSaveable(saver = SshFields.Saver) { SshFields(savedJump) }
    var tailnet by rememberSaveable { mutableStateOf(host?.tailnet ?: false) }
    var tailnetTouched by rememberSaveable { mutableStateOf(host != null) }
    var signIn by rememberSaveable { mutableStateOf(host?.sshSignIn ?: SshSignIn.PhoneKey) }
    // Null signs in to the jump host the same way as to the computer.
    var jumpSignIn by rememberSaveable { mutableStateOf(host?.sshJumpSignIn) }
    // Secrets stay out of the saved state, which Android can write to disk.
    val secrets = remember { SecretEntry() }
    val jumpSecrets = remember { SecretEntry() }
    var checkSecrets by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    // A problem with the address shows once the user leaves the field or asks to save, not while
    // they type it.
    var checkAddress by rememberSaveable { mutableStateOf(host != null) }
    var checkJump by rememberSaveable { mutableStateOf(savedJump != null) }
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
        checkAddress = true
        checkJump = true
        checkSecrets = true
        // An ssh:// address typed as a Rex address gets its fields and sign-in choices first.
        if (!useSsh && takeSshAddress(address.trim())) return@save
        // So does user@host or host:port still in a computer field, as when Save is tapped while typing.
        if (useSsh && (computer.split(computer.host) or (useJump && jumpHost.split(jumpHost.host)))) return@save
        if (!canSave) return@save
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
    val close = { finish(onClose) }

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
                        sshFieldRows(computer, mono, Modifier.focusRequester(focus)) { if (computer.host.isNotBlank()) checkAddress = true }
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
                                modifier = Modifier
                                    .focusRequester(focus)
                                    .onFocusChanged {
                                        if (!it.isFocused && address.isNotBlank()) {
                                            if (!takeSshAddress(address.trim())) checkAddress = true
                                        }
                                    },
                            )
                        }
                    }
                }
                if (useSsh) {
                    if (computerProblem != null && checkAddress) Footnote(stringResource(computerProblem))
                } else {
                    when (check) {
                        is HostCheck.Ok -> if (address.isNotBlank()) Footnote(check.summary)
                        is HostCheck.Invalid -> if (checkAddress) Footnote(check.reason)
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
                    Group { sshFieldRows(jumpHost, mono) { if (jumpHost.host.isNotBlank()) checkJump = true } }
                    if (jumpProblem != null && checkJump) Footnote(stringResource(jumpProblem))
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
                if (!takeSshAddress(scanned)) {
                    address = scanned
                    tailnet = looksLikeTailnet(scanned)
                    tailnetTouched = false
                    if (name.isBlank()) name = rexDeviceName(defaultName(scanned))
                }
                checkAddress = true
                scanning = false
                true
            },
            askCamera = askCamera,
            onClose = { scanning = false },
        )
    }

    if (confirmDelete && host != null) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.host_delete_title, host.name)) },
            text = { Text(stringResource(R.string.host_delete_body)) },
            confirmButton = {
                TextButton(onClick = { confirmDelete = false; finish { onDelete(host) } }) {
                    Text(stringResource(R.string.host_delete), color = Rax.colors.danger)
                }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.cancel)) } },
            containerColor = Rax.colors.sheet,
            titleContentColor = Rax.colors.text,
            textContentColor = Rax.colors.textSecondary,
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
    var host by mutableStateOf(target?.host.orEmpty())
    var port by mutableStateOf(target?.port?.takeIf { it != RexEndpoint.SSH_PORT }?.toString().orEmpty())
    var user by mutableStateOf(target?.user.orEmpty())
    var socket by mutableStateOf(target?.socket)

    fun fill(target: RexEndpoint.SshTarget) {
        host = target.host
        port = target.port.takeIf { it != RexEndpoint.SSH_PORT }?.toString().orEmpty()
        user = target.user
        socket = target.socket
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

    /** The port as typed, or 22 when the field is empty, or null when it is not a port. */
    private val portNumber: Int? get() = if (port.isBlank()) RexEndpoint.SSH_PORT else port.trim().toIntOrNull()?.takeIf { it in 1..65535 }

    /** Why these fields do not make an SSH address, or null when they do. */
    fun problem(tailnet: Boolean): Int? = when {
        // One colon is a port typed into the computer field; an IPv6 address has more.
        host.isBlank() || host.count { it == ':' } == 1 -> R.string.host_invalid_ssh_computer
        portNumber == null -> R.string.host_invalid_ssh_port
        user.isBlank() -> R.string.host_invalid_ssh_user_missing
        RexEndpoint.parse(target().uri, tailnet) !is RexEndpoint.Companion.Parsed.Ok -> R.string.host_invalid_address
        else -> null
    }

    fun target() = RexEndpoint.SshTarget(user.trim(), host.trim().removePrefix("[").removeSuffix("]"), portNumber ?: RexEndpoint.SSH_PORT, socket)

    companion object {
        val Saver = listSaver<SshFields, String?>(
            save = { listOf(it.host, it.port, it.user, it.socket) },
            restore = { v ->
                SshFields(null).apply {
                    host = v[0].orEmpty()
                    port = v[1].orEmpty()
                    user = v[2].orEmpty()
                    socket = v[3]
                }
            },
        )
    }
}

/** The rows for the computer, port and user of [fields]. [onLeave] runs when the computer field loses focus. */
private fun GroupScope.sshFieldRows(
    fields: SshFields,
    mono: FontFamily,
    hostModifier: Modifier = Modifier,
    onLeave: () -> Unit,
) {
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
            modifier = hostModifier.onFocusChanged {
                if (!it.isFocused) {
                    fields.split(fields.host)
                    onLeave()
                }
            },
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
    singleLine: Boolean = true,
    maxLines: Int = if (singleLine) 1 else 8,
    hidden: Boolean = false,
    /** A button at the end of the row, such as one that shows what [hidden] hides. */
    trailing: (@Composable () -> Unit)? = null,
) {
    val c = Rax.colors
    // The label and the padding are part of the field, so a tap anywhere on the row focuses it.
    BasicTextField(
        value = value,
        onValueChange = onValue,
        modifier = modifier.fillMaxWidth(),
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
