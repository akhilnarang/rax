package de.uditkaro.rax.ui.hosts

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import de.uditkaro.rax.R
import de.uditkaro.rax.rex.RexEndpoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostAddressTest {
    @Test
    fun tailnetAddressesAreRecognised() {
        assertTrue(looksLikeTailnet("studio-rex.tail1234.ts.net"))
        assertTrue(looksLikeTailnet("100.101.102.103:7297"))
        assertTrue(looksLikeTailnet("fd7a:115c:a1e0::5"))
        assertTrue(looksLikeTailnet("[fd7a:115c:a1e0:ab12::1]:7297"))
        assertFalse(looksLikeTailnet("192.168.1.20"))
        assertFalse(looksLikeTailnet("[fd00::5]"))
    }

    @Test
    fun defaultNames() {
        assertEquals("studio", defaultName("studio.local:7297"))
        assertEquals("Studio", defaultName("https://Studio.example.com/api/control"))
        assertEquals("192.168.1.20", defaultName("192.168.1.20:7297"))
        assertEquals("fe80::1", defaultName("[fe80::1]:7297"))
        assertEquals("fd00::5", defaultName("fd00::5"))
        assertEquals("", defaultName(""))
        // The name of the computer the address connects to, and none for an address Rax refuses.
        assertEquals("", defaultName("http://studio.tail1234.ts.net@203.0.113.5:7297"))
        assertEquals("", defaultName("studio.example.com@203.0.113.5"))
        assertEquals("studio", defaultName("http://studio.example.com\\@203.0.113.5"))
    }

    @Test
    fun sshAddressesGiveTheirHost() {
        assertTrue(RexEndpoint.isSsh(" SSH://me@devbox"))
        assertFalse(RexEndpoint.isSsh("devbox"))
        assertEquals("devbox", defaultName("ssh://me@devbox.example.com:2222"))
        assertTrue(looksLikeTailnet("ssh://me@devbox.tail1234.ts.net"))
    }

    @Test
    fun aPairingCodeGivesTheAddressToSave() {
        // What rex server tailscale pair puts in its code.
        assertEquals("kuro-rex.tail1234.ts.net", pairingAddress("https://kuro-rex.tail1234.ts.net"))
        assertEquals("kuro-rex.tail1234.ts.net", pairingAddress("https://kuro-rex.tail1234.ts.net/\n"))
        assertEquals("http://192.168.1.20:7297", pairingAddress("http://192.168.1.20:7297"))
        assertEquals("ssh://me@devbox", pairingAddress("ssh://me@devbox"))
        assertNull(pairingAddress("hello"))
        assertNull(pairingAddress("mailto://x"))
        // A secure address whose bare name would mean plain http on another port stays whole.
        assertEquals("https://rex.example.com", pairingAddress("https://rex.example.com"))
        assertEquals("https://[fd7a:115c:a1e0::1]", pairingAddress("https://[fd7a:115c:a1e0::1]"))
        assertNull(pairingAddress("http://studio.tail1234.ts.net@203.0.113.5:7297"))
        assertEquals("kuro", rexDeviceName(defaultName("kuro-rex.tail1234.ts.net")))
        assertEquals("rex", rexDeviceName("rex"))
    }

    @Test
    fun aComputerTypedWithItsPortOrUserFillsTheFields() {
        val fields = SshFields(RexEndpoint.SshTarget("alice", "oldbox", 22, null))
        assertTrue(fields.split("192.168.1.5:2222"))
        assertEquals("192.168.1.5" to "2222", fields.host to fields.port)
        assertEquals("alice", fields.user)
        assertNull(fields.problem(tailnet = false))

        assertTrue(fields.split("bob@newbox"))
        assertEquals("bob" to "newbox", fields.user to fields.host)

        // An IPv6 address stays as typed, and a port that is not a number is not taken.
        assertFalse(fields.split("fd00::5"))
        fields.hostField.setTextAndPlaceCursorAtEnd("devbox:ssh")
        assertFalse(fields.split(fields.host))
        assertEquals(R.string.host_invalid_ssh_computer, fields.problem(tailnet = false))
    }
}
