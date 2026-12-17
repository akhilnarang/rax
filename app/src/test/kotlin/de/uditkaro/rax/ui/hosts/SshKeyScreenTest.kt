package de.uditkaro.rax.ui.hosts

import de.uditkaro.rax.data.Host
import org.junit.Assert.assertEquals
import org.junit.Test

class SshKeyScreenTest {
    // ssh-keygen -lf prints SHA256:vzduHZVczTHEesRJRikD5/4zcBeK2pQFhyriRs5oHfY for this key.
    private val key = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIIf9izxMyKYvsylBru9PY4xZ5qHTqhKR6ici//iaAo9I someone@host"
    private val fingerprint = "SHA256:vzduHZVczTHEesRJRikD5/4zcBeK2pQFhyriRs5oHfY"

    @Test
    fun trustedComputersAreTheHostsWithASavedKeyAndTheirJumpHosts() {
        val direct = Host(id = "a", name = "devbox", address = "ssh://me@devbox")
        val through = Host(id = "b", name = "lab", address = "ssh://me@lab", sshJump = "me@bastion.example:2200")
        val unseen = Host(id = "c", name = "new", address = "ssh://me@new")
        val keys = mapOf("a" to key, "b" to key, through.jumpId to key, "gone" to key)

        assertEquals(
            listOf(
                Trusted("a", direct, "devbox", fingerprint),
                Trusted("b", through, "lab", fingerprint),
                Trusted(through.jumpId, through, "bastion.example", fingerprint),
            ),
            trusted(listOf(direct, through, unseen), keys),
        )
    }

    @Test
    fun aKeyThatHasNoFingerprintShowsAsItIs() {
        val host = Host(id = "a", name = "devbox", address = "ssh://me@devbox")
        assertEquals(listOf(Trusted("a", host, "devbox", "garbled")), trusted(listOf(host), mapOf("a" to "garbled")))
    }
}
