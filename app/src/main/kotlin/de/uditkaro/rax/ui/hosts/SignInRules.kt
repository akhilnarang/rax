package de.uditkaro.rax.ui.hosts

import de.uditkaro.rax.data.SshSignIn
import de.uditkaro.rax.rex.RexEndpoint

/**
 * The ways to sign in to a jump host that the editor offers when the computer signs in with [computer]. Null is
 * Same as the computer, which only a key allows: a password goes only to the computer it was typed for.
 */
internal fun jumpSignInChoices(computer: SshSignIn): List<SshSignIn?> =
    if (computer == SshSignIn.Password) SshSignIn.entries else listOf(null) + SshSignIn.entries

/**
 * How the jump host signs in when the user chose [jump] and the computer signs in with [computer]. Null signs in
 * the same way as to the computer, which with the computer on a password is a password of the jump host's own.
 */
internal fun jumpSignInOf(computer: SshSignIn, jump: SshSignIn?): SshSignIn? =
    jump ?: SshSignIn.Password.takeIf { computer == SshSignIn.Password }

/** Whether [a] and [b] are the same computer and port, so that a host key or a password saved for one belongs to the other. */
internal fun sameComputer(a: RexEndpoint.SshTarget?, b: RexEndpoint.SshTarget?): Boolean =
    a != null && b != null && a.host.equals(b.host, ignoreCase = true) && a.port == b.port

/** [sameComputer] for two SSH addresses, `ssh://user@host[:port]` or `user@host[:port]`. */
internal fun sameComputer(a: String?, b: String?): Boolean =
    sameComputer(a?.let(RexEndpoint::parseSshTarget), b?.let(RexEndpoint::parseSshTarget))

/** What saving a host does with the secrets kept for one computer. */
internal sealed interface SecretChange {
    data object Keep : SecretChange
    data object Forget : SecretChange
    data class SaveKey(val privateKey: String, val passphrase: String) : SecretChange
    data class SavePassword(val password: String) : SecretChange
}

/**
 * What saving does with the secrets of a computer that signs in with [signIn], given what the user [typed]. Null
 * and the phone's key need no secret of the computer's own. An empty field keeps the saved key or password,
 * except a password when the computer or its port [moved], because it was typed for another computer.
 */
internal fun secretChange(signIn: SshSignIn?, typed: SshSecrets, moved: Boolean): SecretChange = when (signIn) {
    null, SshSignIn.PhoneKey -> SecretChange.Forget
    SshSignIn.OwnKey -> typed.privateKey?.let { SecretChange.SaveKey(it, typed.passphrase) } ?: SecretChange.Keep
    SshSignIn.Password -> typed.password?.let { SecretChange.SavePassword(it) } ?: if (moved) SecretChange.Forget else SecretChange.Keep
}
