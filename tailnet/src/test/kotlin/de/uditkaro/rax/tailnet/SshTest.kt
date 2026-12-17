package de.uditkaro.rax.tailnet

import de.uditkaro.rax.rex.SshFailure
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SshTest {
    private fun failure(message: String) = sshFailure(Exception(message)) as SshFailure
    private fun reason(message: String) = failure(message).reason

    @Test
    fun goErrorsSayWhyAConnectionFailed() {
        val changed = failure("hostkey: ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIIf9izxMyKYvsylBru9PY4xZ5qHTqhKR6ici//iaAo9I")
        assertEquals(SshFailure.Reason.HostKeyChanged, changed.reason)
        assertEquals("ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIIf9izxMyKYvsylBru9PY4xZ5qHTqhKR6ici//iaAo9I", changed.hostKey)
        assertFalse(changed.jump)
        assertEquals(SshFailure.Reason.SignIn, reason("auth: ssh: unable to authenticate"))
        assertEquals("ssh: unable to authenticate", failure("auth: ssh: unable to authenticate").message)
        assertEquals(SshFailure.Reason.NoRex, reason("norex: rex was not found on the server"))
        assertEquals(SshFailure.Reason.RexFailed, reason("rex: the server's status cannot be read"))
        assertEquals(SshFailure.Reason.Other, reason("ssh: rejected"))
        assertEquals(SshFailure.Reason.TimedOut, reason("timeout: connecting to 10.0.0.2:22: i/o timeout"))
        assertEquals(SshFailure.Reason.Unreachable, reason("unreachable: connecting to 10.0.0.2:22: no route to host"))
        assertEquals(SshFailure.Reason.Refused, reason("refused: connecting to 10.0.0.2:22: connection refused"))
        assertEquals(SshFailure.Reason.Unreachable, reason("something else"))
        assertEquals("publickey,keyboard-interactive", failure("method: publickey,keyboard-interactive").message)
        assertEquals(SshFailure.Reason.Interactive, reason("interactive: ssh: handshake failed"))
        assertEquals("connect failed: Connection refused", failure("forward: connect failed: Connection refused").message)
        assertEquals(SshFailure.Reason.Blocked, reason("blocked: no"))
        assertEquals(SshFailure.Reason.NoSecret, reason("nosecret: the key needs its passphrase"))
        val io = IOException("closed")
        assertSame(io, sshFailure(io))
    }

    @Test
    fun jumpHostErrorsSaySo() {
        val jump = failure("jump: auth: ssh: unable to authenticate")
        assertEquals(SshFailure.Reason.SignIn, jump.reason)
        assertTrue(jump.jump)
        val key = failure("jump: hostkey: ssh-ed25519 AAAA")
        assertEquals(SshFailure.Reason.HostKeyChanged, key.reason)
        assertEquals("ssh-ed25519 AAAA", key.hostKey)
        assertTrue(key.jump)
        assertEquals(SshFailure.Reason.Refused, reason("jump: refused: connecting to 10.0.0.2:22: connection refused"))
        val noSecret = failure("jump: nosecret: the key cannot be read")
        assertEquals(SshFailure.Reason.NoSecret, noSecret.reason)
        assertTrue(noSecret.jump)
    }

    @Test
    fun dialsThroughTheNodeKeepTheirExceptions() {
        assertTrue(goFailure(Exception("timeout: connecting to 10.0.0.2:22: i/o timeout")) is SocketTimeoutException)
        assertTrue(goFailure(Exception("unreachable: connecting to 10.0.0.2:22: connection refused")) is ConnectException)
    }

    @Test
    fun fingerprintsMatchSshKeygen() {
        // ssh-keygen -lf prints SHA256:vzduHZVczTHEesRJRikD5/4zcBeK2pQFhyriRs5oHfY for this key.
        val key = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIIf9izxMyKYvsylBru9PY4xZ5qHTqhKR6ici//iaAo9I someone@host"
        assertEquals("SHA256:vzduHZVczTHEesRJRikD5/4zcBeK2pQFhyriRs5oHfY", SshKeys.fingerprint(key))
        assertNull(SshKeys.fingerprint("not a key"))
        assertNull(SshKeys.fingerprint("ssh-ed25519 !!!"))
    }

    @Test
    fun keyTypesAreNamedAsPeopleNameThem() {
        val blob = "AAAAC3NzaC1lZDI1NTE5AAAAIIf9izxMyKYvsylBru9PY4xZ5qHTqhKR6ici//iaAo9I"
        assertEquals("Ed25519", SshKeys.type("ssh-ed25519 $blob someone@host"))
        assertEquals("ECDSA P-256", SshKeys.type("ecdsa-sha2-nistp256 $blob"))
        assertEquals("RSA", SshKeys.type("  ssh-rsa $blob  "))
        // A kind without a common name keeps the name SSH gives it.
        assertEquals("sk-ssh-ed25519@openssh.com", SshKeys.type("sk-ssh-ed25519@openssh.com $blob"))
        assertNull(SshKeys.type("not a key"))
    }
}
