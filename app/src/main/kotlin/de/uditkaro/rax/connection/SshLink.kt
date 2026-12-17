package de.uditkaro.rax.connection

import de.uditkaro.rax.rex.RexEndpoint
import de.uditkaro.rax.rex.SshFailure
import de.uditkaro.rax.tailnet.SshAttempt
import de.uditkaro.rax.tailnet.SshConnection
import de.uditkaro.rax.tailnet.SshJump
import de.uditkaro.rax.tailnet.SshLogin
import de.uditkaro.rax.tailnet.sshClientBuilder
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import okhttp3.OkHttpClient

/**
 * The SSH connection of one host, which carries every connection to its Rex: the control
 * connection and each pane's stream. The first stream signs in, and later ones reuse the
 * connection while it lasts. The Go side closes it when no stream has been open for a few seconds,
 * or when the computer stops answering, and the next stream signs in again.
 *
 * [login] reads what to sign in with when it is needed, so a changed password applies at the next
 * sign-in. A computer Rax has not seen gets its host key saved through [onHostKey] once Rax has signed
 * in to it.
 *
 * With a [jump] host, Rax signs in to it first and reaches the computer through it, as `ssh -J`
 * does. The jump host then looks up the computer's name, and [viaTailnet] applies to the jump host.
 */
class SshLink(
    private val target: RexEndpoint.SshTarget,
    /** Dial through the app's Tailscale node. */
    val viaTailnet: Boolean,
    private val resolve: (String) -> List<InetAddress>,
    private val login: () -> SshLogin,
    private val onHostKey: (String) -> Unit,
    private val jump: Jump? = null,
) {
    /** A jump host, what to sign in to it with, and where its host key goes once Rax has signed in to it the first time. */
    class Jump(val target: RexEndpoint.SshTarget, val login: () -> SshLogin, val onHostKey: (String) -> Unit)

    private val lock = Any()

    @Volatile private var connection: SshConnection? = null

    @Volatile private var closed = false

    /** [base], with each of its connections going through this link. */
    fun client(base: OkHttpClient): OkHttpClient = sshClientBuilder(base, ::open).build()

    private fun open(attempt: SshAttempt): Int = attempt.open(connection(attempt), OPEN_TIMEOUT_MS)

    private fun connection(attempt: SshAttempt): SshConnection = synchronized(lock) {
        if (closed) throw IOException("closed")
        connection?.takeIf { !it.closed }?.let { return it }
        val l = login()
        val jl = jump?.login()
        // A new computer's key is saved as soon as Rax has signed in to it, so a later attempt
        // checks it also when finding or starting Rex fails this time.
        val signedIn = { isJump: Boolean, hostKey: String ->
            if (isJump) {
                if (jl?.hostKey == null) jump?.onHostKey(hostKey)
            } else if (l.hostKey == null) {
                onHostKey(hostKey)
            }
        }
        val c = if (jump == null || jl == null) {
            attempt.connect(addresses(target.host, isJump = false), target.port, viaTailnet, l, CONNECT_TIMEOUT_MS, onSignedIn = signedIn)
        } else {
            val via = SshJump(addresses(jump.target.host, isJump = true), jump.target.port, jl)
            attempt.connect(target.host, target.port, viaTailnet, l, CONNECT_TIMEOUT_MS, via, signedIn)
        }
        if (closed) {
            c.close()
            throw IOException("closed")
        }
        connection = c
        c
    }

    /** The addresses to dial for [host]: its name for the node to look up, or its IP addresses. */
    private fun addresses(host: String, isJump: Boolean): String {
        if (viaTailnet) return host
        val found = try {
            resolve(host)
        } catch (e: UnknownHostException) {
            throw SshFailure(SshFailure.Reason.NoName, host, jump = isJump).apply { initCause(e) }
        }
        return found.joinToString(" ") { it.hostAddress.orEmpty() }
    }

    /** Ends the SSH connection and every stream on it, for a host that was removed or changed. */
    fun close() {
        closed = true
        connection?.close()
    }

    private companion object {
        /** Signing in and starting Rex on the computer, which can take a few seconds when it was not running. */
        const val CONNECT_TIMEOUT_MS = 25_000
        const val OPEN_TIMEOUT_MS = 10_000
    }
}
