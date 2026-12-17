package de.uditkaro.rax.tailnet

import de.uditkaro.rax.rex.SshFailure
import de.uditkaro.rax.tailnet.libtailnet.DialHandle
import de.uditkaro.rax.tailnet.libtailnet.Libtailnet
import de.uditkaro.rax.tailnet.libtailnet.SSHConn
import de.uditkaro.rax.tailnet.libtailnet.SSHHostKeys
import de.uditkaro.rax.tailnet.libtailnet.SSHLogin
import de.uditkaro.rax.tailnet.libtailnet.SSHSigner
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.security.MessageDigest
import java.util.Base64
import okhttp3.Dns
import okhttp3.OkHttpClient

/** How Rax signs in to an SSH server. */
sealed interface SshAuth {
    /**
     * The phone's own key: [publicKey] in PKIX DER form, and [sign], which returns an ASN.1 DER
     * ECDSA signature of its input hashed with SHA-256.
     */
    class PhoneKey(val publicKey: ByteArray, val sign: (ByteArray) -> ByteArray) : SshAuth

    /** A private key in PEM or OpenSSH form, and its passphrase, empty if it has none. */
    class PrivateKey(val text: String, val passphrase: String) : SshAuth

    class Password(val password: String) : SshAuth
}

/**
 * Who to sign in as and what Rax knows about the server: [hostKey] in authorized_keys form from
 * an earlier connection, null for a server Rax has not seen, and [socket], the path of Rex's
 * socket there, null to ask Rex on the server.
 */
class SshLogin(val user: String, val auth: SshAuth, val hostKey: String?, val socket: String?)

/**
 * A jump host that Rax signs in to first, as `ssh -J` does: [addresses] and [port] as for
 * [SshAttempt.connect], and [login], whose socket is not used.
 */
class SshJump(val addresses: String, val port: Int, val login: SshLogin)

/** A signed-in SSH connection to a computer that runs Rex. */
class SshConnection internal constructor(internal val go: SSHConn) {
    /** Whether the connection ended: the server went away, it was idle, or it was closed. */
    val closed: Boolean get() = go.closed()

    fun close() = go.close()
}

/** One attempt to sign in or to open a stream to Rex. Every call blocks; [cancel] aborts it from another thread. A failure is an [SshFailure]. */
class SshAttempt {
    private val handle: DialHandle = Libtailnet.newDialHandle()

    /**
     * Signs in on [port] of [addresses], which are IP addresses separated by spaces. They are
     * dialed 250 ms apart and the first that connects is used. With [viaTailnet], [addresses] is
     * one name that the app's Tailscale node dials, and the node must be running. With [jump], Rax
     * signs in to the jump host first, [viaTailnet] applies to it, and [addresses] is the
     * computer's name, which the jump host looks up.
     *
     * [onSignedIn] gets the host key of each server, in authorized_keys form, as soon as Rax has
     * signed in to it, before Rex is looked for on the computer: the jump host's with `jump` set,
     * then the computer's. It runs on a thread of the Go library.
     */
    fun connect(
        addresses: String,
        port: Int,
        viaTailnet: Boolean,
        login: SshLogin,
        timeoutMillis: Int,
        jump: SshJump? = null,
        onSignedIn: (jump: Boolean, hostKey: String) -> Unit = { _, _ -> },
    ): SshConnection {
        val signer = login.signer() ?: jump?.login?.signer()
        // An exception from here is passed back to Go as an error, which Go only logs.
        val keys = SSHHostKeys { isJump, hostKey -> onSignedIn(isJump, hostKey) }
        return translate {
            val go = if (jump == null) {
                handle.connectSSH(addresses, port, viaTailnet, timeoutMillis, login.toGo(), signer, keys)
            } else {
                handle.connectSSHJump(jump.addresses, jump.port, jump.login.toGo(), addresses, port, viaTailnet, timeoutMillis, login.toGo(), signer, keys)
            }
            SshConnection(go)
        }
    }

    /** Opens a stream to Rex on [connection] and returns a file descriptor that the caller owns. */
    fun open(connection: SshConnection, timeoutMillis: Int): Int = translate { connection.go.dial(handle, timeoutMillis) }

    fun cancel() = handle.cancel()

    private inline fun <T> translate(block: () -> T): T =
        try {
            block()
        } catch (e: Exception) {
            throw sshFailure(e)
        }
}

private fun SshLogin.toGo() = SSHLogin().also { go ->
    go.user = user
    go.hostKey = hostKey.orEmpty()
    go.socket = socket.orEmpty()
    when (val a = auth) {
        is SshAuth.Password -> go.password = a.password
        is SshAuth.PrivateKey -> {
            go.privateKey = a.text
            go.passphrase = a.passphrase
        }
        is SshAuth.PhoneKey -> go.phoneKey = a.publicKey
    }
}

private fun SshLogin.signer(): SSHSigner? = (auth as? SshAuth.PhoneKey)?.let { a -> SSHSigner { data -> a.sign(data) } }

/**
 * Turns an error from the Go library's SSH calls into an [SshFailure]. Go starts the message with
 * `jump: ` when the jump host failed, then a word that says why, such as `timeout` or `auth`.
 */
internal fun sshFailure(e: Exception): IOException {
    if (e is IOException) return e
    val message = e.message.orEmpty()
    val jump = message.startsWith("jump: ")
    val text = message.removePrefix("jump: ")
    val word = text.substringBefore(": ", "")
    val rest = text.substringAfter(": ")
    val reason = when (word) {
        "timeout" -> SshFailure.Reason.TimedOut
        "unreachable" -> SshFailure.Reason.Unreachable
        "refused" -> SshFailure.Reason.Refused
        "auth" -> SshFailure.Reason.SignIn
        "method" -> SshFailure.Reason.Method
        "interactive" -> SshFailure.Reason.Interactive
        "hostkey" -> SshFailure.Reason.HostKeyChanged
        "forward" -> SshFailure.Reason.Forward
        "blocked" -> SshFailure.Reason.Blocked
        "nosecret" -> SshFailure.Reason.NoSecret
        "norex" -> SshFailure.Reason.NoRex
        "rex" -> SshFailure.Reason.RexFailed
        "ssh" -> SshFailure.Reason.Other
        else -> SshFailure.Reason.Unreachable
    }
    val detail = if (word.isEmpty()) text else rest
    return SshFailure(
        reason,
        if (reason == SshFailure.Reason.HostKeyChanged) "the host key changed" else detail,
        hostKey = rest.takeIf { reason == SshFailure.Reason.HostKeyChanged },
        jump = jump,
    ).apply { initCause(e) }
}

/**
 * [base] for a computer that Rax reaches through SSH, where each connection is a stream to Rex.
 * [open] gets a fresh [SshAttempt] for each and returns the stream's file descriptor; it signs in
 * first when there is no connection. The address OkHttp connects to and its connect timeout are
 * not used, because [open] sets its own.
 */
fun sshClientBuilder(base: OkHttpClient, open: (SshAttempt) -> Int): OkHttpClient.Builder {
    // Each connection is a stream to Rex's socket, so the name in the URL is never looked up.
    val loopback = Dns { listOf(InetAddress.getLoopbackAddress()) }
    val sockets = FdSocketFactory({
        val attempt = SshAttempt()
        object : PendingDial {
            override fun dial(host: String, port: Int, timeoutMillis: Int): Int = open(attempt)
            override fun cancel() = attempt.cancel()
        }
    }, loopback)
    return base.newBuilder()
        .socketFactory(sockets)
        .dns(loopback)
        .proxy(Proxy.NO_PROXY)
        // A failed sign-in must not be tried again at once, which can lock the account.
        .retryOnConnectionFailure(false)
}

/** How often every SSH connection, open ones included, sends a keepalive. A connection ends after 3 go unanswered. */
object SshKeepalive {
    fun setInterval(intervalMillis: Int) = Libtailnet.setSSHKeepalive(intervalMillis)
}

/** Helpers for the keys Rax signs in with. */
object SshKeys {
    /** The line for ~/.ssh/authorized_keys that lets in [publicKey], given in PKIX DER form. */
    fun authorizedKey(publicKey: ByteArray, comment: String): String = Libtailnet.phoneKeyLine(publicKey, comment)

    /**
     * The line for ~/.ssh/authorized_keys that lets in the private key [text], which [passphrase] opens, or
     * null when it does not open.
     */
    fun publicLine(text: String, passphrase: String, comment: String): String? =
        runCatching { Libtailnet.privateKeyLine(text, passphrase, comment) }.getOrNull()

    /** The kind of a key in authorized_keys form, as people name it, or null if it is not one. */
    fun type(key: String): String? = when (val name = key.trim().substringBefore(' ')) {
        "ssh-ed25519" -> "Ed25519"
        "ssh-rsa" -> "RSA"
        "ecdsa-sha2-nistp256" -> "ECDSA P-256"
        "ecdsa-sha2-nistp384" -> "ECDSA P-384"
        "ecdsa-sha2-nistp521" -> "ECDSA P-521"
        else -> name.takeIf { fingerprint(key) != null }
    }

    enum class Check { Ok, NeedsPassphrase, WrongPassphrase, Invalid }

    /** The SHA-256 fingerprint of a key in authorized_keys form, as `ssh-keygen -l` shows it, or null if it is not one. */
    fun fingerprint(key: String): String? {
        val blob = key.trim().split(Regex("\\s+")).getOrNull(1) ?: return null
        val bytes = runCatching { Base64.getDecoder().decode(blob) }.getOrNull() ?: return null
        return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes))
    }

    /** Whether [text] is a private key that [passphrase] opens. */
    fun check(text: String, passphrase: String): Check = when (Libtailnet.checkPrivateKey(text, passphrase)) {
        "" -> Check.Ok
        "passphrase" -> Check.NeedsPassphrase
        "wrong_passphrase" -> Check.WrongPassphrase
        else -> Check.Invalid
    }
}
