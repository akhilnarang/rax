package de.uditkaro.rax.connection

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AlertsTest {
    private val pane = "host:1" to "block:a"

    @Test
    fun outOfSightEveryAlertIsPosted() {
        assertTrue(Alerts.postsNow(inUse = false, onScreen = null, pane = pane))
        assertTrue(Alerts.postsNow(inUse = false, onScreen = pane, pane = pane))
    }

    @Test
    fun inUseOnlyAnotherPaneThanTheOneOnScreenIsPosted() {
        assertFalse(Alerts.postsNow(inUse = true, onScreen = null, pane = pane))
        assertFalse(Alerts.postsNow(inUse = true, onScreen = pane, pane = pane))
        assertTrue(Alerts.postsNow(inUse = true, onScreen = "host:1" to "block:b", pane = pane))
        assertTrue(Alerts.postsNow(inUse = true, onScreen = "host:2" to "block:a", pane = pane))
    }
}
