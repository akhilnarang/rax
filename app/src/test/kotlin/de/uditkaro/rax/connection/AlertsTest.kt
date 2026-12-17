package de.uditkaro.rax.connection

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AlertsTest {
    private val pane = "host:1" to "block:a"

    @Test
    fun outOfSightEveryAlertIsPosted() {
        for (waits in listOf(true, false)) {
            assertTrue(Alerts.postsNow(inUse = false, onScreen = null, pane = pane, waits = waits))
            assertTrue(Alerts.postsNow(inUse = false, onScreen = "host:1" to setOf("block:a"), pane = pane, waits = waits))
        }
    }

    @Test
    fun inUseOnlyAPaneThatIsNotOnScreenIsPosted() {
        for (waits in listOf(true, false)) {
            assertFalse(Alerts.postsNow(inUse = true, onScreen = "host:1" to setOf("block:a"), pane = pane, waits = waits))
            assertFalse(Alerts.postsNow(inUse = true, onScreen = "host:1" to setOf("block:b", "block:a"), pane = pane, waits = waits))
            assertTrue(Alerts.postsNow(inUse = true, onScreen = "host:1" to setOf("block:b", "block:c"), pane = pane, waits = waits))
            assertTrue(Alerts.postsNow(inUse = true, onScreen = "host:2" to setOf("block:a"), pane = pane, waits = waits))
        }
    }

    @Test
    fun onAScreenWithoutPanesOnlyAProgramsOwnNotificationIsPosted() {
        // Home lists the panes that wait, and nothing in Rax shows what a program sent.
        assertFalse(Alerts.postsNow(inUse = true, onScreen = null, pane = pane, waits = true))
        assertTrue(Alerts.postsNow(inUse = true, onScreen = null, pane = pane, waits = false))
    }

    private val active = listOf(
        "host:1/block:a" to Alerts.ID_WAITING,
        "host:1/block:a" to Alerts.ID_NOTIFICATION,
        "host:2/block:b" to Alerts.ID_NOTIFICATION,
        // The background service's notification, which has no tag.
        null to Alerts.ID_WAITING,
        "host:1/block:c" to 99,
        "no-pane" to Alerts.ID_NOTIFICATION,
    )

    @Test
    fun withdrawingAllTakesBothKindsAndLeavesOtherNotifications() {
        assertEquals(
            listOf("host:1/block:a" to Alerts.ID_WAITING, "host:1/block:a" to Alerts.ID_NOTIFICATION, "host:2/block:b" to Alerts.ID_NOTIFICATION),
            Alerts.alertsToCancel(active) { false },
        )
    }

    @Test
    fun aRemovedHostLosesItsAlertsOnly() {
        assertEquals(listOf("host:2/block:b" to Alerts.ID_NOTIFICATION), Alerts.alertsToCancel(active) { it == "host:1" })
        assertEquals(emptyList<Pair<String, Int>>(), Alerts.alertsToCancel(active) { true })
    }
}
