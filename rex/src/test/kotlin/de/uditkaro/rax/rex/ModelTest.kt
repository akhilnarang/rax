package de.uditkaro.rax.rex

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ModelTest {
    private fun block(label: String?) = BlockView(id = "block:a", label = label, flavor = "$TERMINAL.shell")

    @Test
    fun onlyALabelTheUserGaveCountsAsTheirs() {
        assertEquals("server", block("server").userLabel)
        assertNull(block("shell").userLabel)
        assertNull(block("Block 89abcdef").userLabel)
        assertNull(block(" ").userLabel)
        assertNull(block(null).userLabel)
    }

    @Test
    fun aSessionLinkHoldsTheSessionIdAsRexGivesIt() {
        assertEquals(
            "rex://session/session:01234567-89ab-cdef-0123-456789abcde1",
            sessionLink("session:01234567-89ab-cdef-0123-456789abcde1"),
        )
    }
}
