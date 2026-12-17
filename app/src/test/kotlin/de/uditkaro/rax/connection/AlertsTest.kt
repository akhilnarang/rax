package de.uditkaro.rax.connection

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AlertsTest {
    private val pane = "host:1" to "block:a"

    @Test
    fun outOfSightEveryAlertIsPosted() {
        assertTrue(Alerts.postsNow(inUse = false, onScreen = null, pane = pane))
        assertTrue(Alerts.postsNow(inUse = false, onScreen = "host:1" to setOf("block:a"), pane = pane))
    }

    @Test
    fun inUseOnlyAPaneThatIsNotOnScreenIsPosted() {
        assertFalse(Alerts.postsNow(inUse = true, onScreen = null, pane = pane))
        assertFalse(Alerts.postsNow(inUse = true, onScreen = "host:1" to setOf("block:a"), pane = pane))
        assertFalse(Alerts.postsNow(inUse = true, onScreen = "host:1" to setOf("block:b", "block:a"), pane = pane))
        assertTrue(Alerts.postsNow(inUse = true, onScreen = "host:1" to setOf("block:b", "block:c"), pane = pane))
        assertTrue(Alerts.postsNow(inUse = true, onScreen = "host:2" to setOf("block:a"), pane = pane))
    }
}
