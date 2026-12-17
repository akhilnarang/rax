package de.uditkaro.rax.ui.hosts

import de.uditkaro.rax.R
import de.uditkaro.rax.data.SshSignIn
import de.uditkaro.rax.rex.RexEndpoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SignInRulesTest {

    @Test
    fun sameAsTheComputerIsOfferedOnlyForAComputerOnAKey() {
        assertEquals(listOf(null) + SshSignIn.entries, jumpSignInChoices(SshSignIn.PhoneKey))
        assertEquals(listOf(null) + SshSignIn.entries, jumpSignInChoices(SshSignIn.OwnKey))
        assertEquals(SshSignIn.entries, jumpSignInChoices(SshSignIn.Password))
    }

    @Test
    fun aJumpHostOnSameAsAPasswordComputerSignsInWithAPasswordOfItsOwn() {
        assertEquals(SshSignIn.Password, jumpSignInOf(SshSignIn.Password, null))
        assertNull(jumpSignInOf(SshSignIn.PhoneKey, null))
        assertNull(jumpSignInOf(SshSignIn.OwnKey, null))
        // A way the user chose stays, whatever the computer signs in with.
        for (computer in SshSignIn.entries) {
            for (jump in SshSignIn.entries) assertEquals(jump, jumpSignInOf(computer, jump))
        }
    }

    @Test
    fun aJumpHostIsOfferedTheWayItSignsIn() {
        for (computer in SshSignIn.entries) {
            for (jump in listOf(null) + SshSignIn.entries) {
                assertTrue("$computer, $jump", jumpSignInOf(computer, jump) in jumpSignInChoices(computer))
            }
        }
    }

    private fun target(text: String) = RexEndpoint.parseSshTarget(text)

    @Test
    fun aSavedPasswordBelongsToItsComputerAndPort() {
        assertTrue(sameComputer(target("me@devbox"), target("me@devbox")))
        assertTrue(sameComputer(target("me@devbox"), target("me@DevBox")))
        assertTrue(sameComputer(target("me@devbox"), target("me@devbox:22")))
        assertTrue(sameComputer(target("me@devbox"), target("you@devbox")))
        assertTrue(sameComputer(target("me@[fd7a::1]:2222"), target("me@[FD7A::1]:2222")))
        assertTrue(sameComputer("ssh://me@devbox:2222", "me@devbox:2222"))

        assertFalse(sameComputer(target("me@devbox"), target("me@devbox.exmaple.com")))
        assertFalse(sameComputer(target("me@devbox"), target("me@devbox:2222")))
        assertFalse(sameComputer(target("me@devbox"), target("me@other")))
        assertFalse(sameComputer(null, target("me@devbox")))
        assertFalse(sameComputer(target("me@devbox"), null))
        assertFalse(sameComputer(null as String?, null))
        // A host that was a Rex address before has no SSH computer to keep a password for.
        assertFalse(sameComputer("http://devbox:7297", "ssh://me@devbox"))
    }

    private val none = SshSecrets(privateKey = null, passphrase = "", password = null)

    @Test
    fun theSecretsOfAKeyOrSameAreForgotten() {
        for (moved in listOf(false, true)) {
            assertEquals(SecretChange.Forget, secretChange(SshSignIn.PhoneKey, none, moved))
            assertEquals(SecretChange.Forget, secretChange(null, none, moved))
            assertEquals(SecretChange.Forget, secretChange(SshSignIn.PhoneKey, SshSecrets("key", "", "typed"), moved))
        }
    }

    @Test
    fun anEmptyFieldKeepsTheSavedSecretOnTheSameComputer() {
        assertEquals(SecretChange.Keep, secretChange(SshSignIn.OwnKey, none, moved = false))
        assertEquals(SecretChange.Keep, secretChange(SshSignIn.Password, none, moved = false))
        assertEquals(SecretChange.Keep, secretChange(SshSignIn.OwnKey, none, moved = true))
    }

    @Test
    fun aSavedPasswordDoesNotFollowTheHostToAnotherComputer() {
        assertEquals(SecretChange.Forget, secretChange(SshSignIn.Password, none, moved = true))
    }

    @Test
    fun whatWasTypedIsSaved() {
        for (moved in listOf(false, true)) {
            assertEquals(SecretChange.SavePassword("hunter2"), secretChange(SshSignIn.Password, SshSecrets(null, "", "hunter2"), moved))
            assertEquals(SecretChange.SaveKey("key", "phrase"), secretChange(SshSignIn.OwnKey, SshSecrets("key", "phrase", null), moved))
        }
    }

    @Test
    fun aSocketFromAnAddressIsKeptForTheComputerOnly() {
        val saved = target("ssh://me@mac/tmp/rex.sock")
        val computer = SshFields(saved)
        assertEquals("/tmp/rex.sock", computer.socket)
        assertTrue(computer.holds(saved))
        assertEquals("ssh://me@mac/tmp/rex.sock", computer.target().uri)

        computer.socketField.edit { replace(0, length, "") }
        assertNull(computer.socket)
        assertFalse(computer.holds(saved))
        assertEquals("ssh://me@mac", computer.target().uri)

        val jump = SshFields(saved, jump = true)
        assertNull(jump.socket)
        assertTrue(jump.holds(saved))
        jump.split("ssh://me@bastion/tmp/other.sock")
        assertNull(jump.socket)
    }

    @Test
    fun aPastedAddressReplacesTheSocket() {
        val computer = SshFields(target("ssh://me@mac/tmp/rex.sock"))
        computer.split("you@studio")
        assertNull(computer.socket)
        computer.split("ssh://you@studio/tmp/x.sock")
        assertEquals("/tmp/x.sock", computer.socket)
    }

    @Test
    fun theJumpHostsProblemsNameIt() {
        assertEquals(R.string.host_invalid_ssh_computer, SshFields(null).problem(tailnet = false))
        assertEquals(R.string.host_invalid_jump_computer, SshFields(null, jump = true).problem(tailnet = false))
        assertEquals(R.string.host_invalid_ssh_user_missing, SshFields(null).apply { split("devbox:2222") }.problem(tailnet = false))
        assertEquals(R.string.host_invalid_jump_user_missing, SshFields(null, jump = true).apply { split("devbox:2222") }.problem(tailnet = false))
    }
}
