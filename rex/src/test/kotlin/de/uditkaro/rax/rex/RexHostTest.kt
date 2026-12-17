package de.uditkaro.rax.rex

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RexHostTest {
    private val rex = FakeRex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val host = RexHost(rex.endpoint, rex.http, ClientIdentity("Rax test", "0", "jvm"), scope)
    private val alerts = CopyOnWriteArrayList<Alert>()

    init {
        rex.sessions += "session:1" to "work"
        scope.launch { host.alerts.collect { alerts += it } }
    }

    @After
    fun tearDown() {
        host.stop()
        scope.cancel()
        rex.close()
    }

    private fun waitFor(what: String, check: (HostState) -> Boolean): HostState = runBlocking {
        try {
            withTimeout(10_000) { host.state.first(check) }
        } catch (e: Exception) {
            throw AssertionError("$what; state: ${host.state.value}", e)
        }
    }

    private fun waitUntil(what: String, check: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!check()) {
            if (System.nanoTime() > end) throw AssertionError(what)
            Thread.sleep(20)
        }
    }

    @Test
    fun factsAreReadAgainAfterAReconnectWithTheSameView() {
        rex.views["session:1"] = FakeRex.view(3, null to listOf("block:a"))
        rex.facts["block:a" to "program_status"] = FakeRex.status("" to "working")
        host.start()
        val first = rex.nextControl()
        waitFor("status read") { it.blocks["block:a"]?.statusRead == true }

        // The agent starts to wait while the phone has no connection; the layout stays the same.
        rex.facts["block:a" to "program_status"] = FakeRex.status("" to "blocked")
        rex.resumed = true
        first.drop()
        rex.nextControl()

        waitFor("waiting after the reconnect") { it.blocks["block:a"]?.waiting != null }
        waitUntil("waiting alert") { alerts.any { it is Alert.Waiting && it.blockId == "block:a" } }
    }

    @Test
    fun statusEventDuringTheReadKeepsTheRestOfTheRead() {
        rex.views["session:1"] = FakeRex.view(1, null to listOf("block:a"))
        val held = CountDownLatch(1)
        lateinit var read: FakeRex.Request
        rex.onRequest = { _, r ->
            if (r.method == "$TERMINAL.program_status") {
                read = r
                held.countDown()
                true
            } else {
                false
            }
        }
        host.start()
        val control = rex.nextControl()
        assertTrue(held.await(10, TimeUnit.SECONDS))

        // A subagent reports while the read is on its way; the read already holds that report.
        control.blockEvent("session:1", "block:a", "program_status_changed", buildJsonObject {
            put("id", "child")
            put("record", buildJsonObject { put("id", "child"); put("state", "working") })
        })
        waitFor("child record from the event") { it.blocks["block:a"]?.status?.containsKey("child") == true }
        control.reply(read, FakeRex.status("" to "blocked", "child" to "working"))

        val facts = waitFor("root record from the read") { it.blocks["block:a"]?.statusRead == true }.blocks["block:a"]!!
        assertEquals(setOf("", "child"), facts.status.keys)
        assertNotNull(facts.waiting)
    }

    @Test
    fun failedStatusReadIsTriedAgain() {
        rex.views["session:1"] = FakeRex.view(1, null to listOf("block:a"))
        rex.facts["block:a" to "program_status"] = FakeRex.status("" to "blocked")
        var failed = false
        rex.onRequest = { control, r ->
            if (r.method == "$TERMINAL.program_status" && !failed) {
                failed = true
                control.fail(r, "internal", 500)
                true
            } else {
                false
            }
        }
        host.start()
        waitFor("waiting after the second read") { it.blocks["block:a"]?.waiting != null }
    }

    @Test
    fun failedAttachIsTriedAgain() {
        rex.views["session:1"] = FakeRex.view(1, null to listOf("block:a"))
        var failed = false
        rex.onRequest = { control, r ->
            if (r.method == "session.attach" && !failed) {
                failed = true
                control.fail(r, "timeout", 504)
                true
            } else {
                false
            }
        }
        host.start()
        waitFor("view after the second attach") { it.session("session:1")?.view?.revision == 1L }
        assertEquals(2, rex.requests.count { it == "session.attach" })
    }

    @Test
    fun aRefreshAttachesASessionAgainThatRexRefused() {
        rex.views["session:1"] = FakeRex.view(1, null to listOf("block:a"))
        var refuse = true
        rex.onRequest = { control, r ->
            if (r.method == "session.attach" && refuse) {
                control.fail(r, "forbidden", 403)
                true
            } else {
                false
            }
        }
        host.start()
        waitFor("attach refused") { it.session("session:1")?.attach == Attach.Failed }
        assertEquals(1, rex.requests.count { it == "session.attach" })

        refuse = false
        runBlocking { host.refresh() }
        waitFor("view after the refresh") { it.session("session:1")?.attach == Attach.Done && it.session("session:1")?.view?.revision == 1L }
        assertEquals(2, rex.requests.count { it == "session.attach" })
    }

    @Test
    fun minimizedPanesKeepTheirFacts() {
        rex.views["session:1"] = FakeRex.view(1, null to listOf("block:a"), "minimized" to listOf("block:m"))
        rex.facts["block:m" to "program_status"] = FakeRex.status("" to "blocked")
        host.start()
        val control = rex.nextControl()
        waitFor("minimized pane read") { it.blocks["block:m"]?.waiting != null }

        rex.views["session:1"] = FakeRex.view(2, null to listOf("block:a"), "minimized" to listOf("block:m"))
        control.sessionEvent("session:1", "session_view_changed", buildJsonObject { put("revision", 2) })
        val st = waitFor("second view") { it.session("session:1")?.view?.revision == 2L }
        assertNotNull(st.blocks["block:m"]?.waiting)
        assertEquals(1, alerts.count { it is Alert.Waiting && it.blockId == "block:m" })
    }

    @Test
    fun notificationBeforeTheSessionListIsDelivered() {
        rex.views["session:1"] = FakeRex.view(1, null to listOf("block:a"))
        val held = CountDownLatch(1)
        lateinit var bootstrap: FakeRex.Request
        rex.onRequest = { _, r ->
            if (r.method == "session.bootstrap") {
                bootstrap = r
                held.countDown()
                true
            } else {
                false
            }
        }
        host.start()
        val control = rex.nextControl()
        assertTrue(held.await(10, TimeUnit.SECONDS))
        control.blockEvent("session:1", "block:a", "desktop_notification", buildJsonObject {
            put("title", "")
            put("body", "build done")
        })
        control.answer(bootstrap)
        waitUntil("notification") { alerts.any { it is Alert.Notification && it.body == "build done" } }
    }

    @Test
    fun restartedServerReplacesTheKeptViews() {
        rex.views["session:1"] = FakeRex.view(120, null to listOf("block:old"))
        host.start()
        val first = rex.nextControl()
        waitFor("first view") { it.session("session:1")?.view?.revision == 120L }

        // Rex restarts and restores the session under the same ID, with its revisions from the start.
        rex.instanceId = "instance-2"
        rex.views["session:1"] = FakeRex.view(3, null to listOf("block:new"))
        first.drop()
        rex.nextControl()

        val st = waitFor("restored view") { it.session("session:1")?.view?.revision == 3L }
        assertEquals(setOf("block:new"), st.blocks.keys)
    }

    @Test
    fun bootstrapCutOffByADropStillResumes() {
        var cut = false
        rex.onRequest = { control, r ->
            if (r.method == "session.bootstrap" && !cut) {
                cut = true
                control.drop()
                true
            } else {
                false
            }
        }
        host.start()
        val first = rex.nextControl()
        val second = rex.nextControl()
        val hello = second.hello.poll(10, TimeUnit.SECONDS)!!
        assertEquals(first.token, hello["reconnect_token"]?.jsonPrimitive?.contentOrNull)
        waitFor("ready on the second connection") { it.ready }
    }

    @Test
    fun theFirstLoadEndsWhenThePanesFactsAreInAndStaysOverAReconnect() {
        rex.views["session:1"] = FakeRex.view(1, null to listOf("block:a"))
        val held = CountDownLatch(1)
        lateinit var read: FakeRex.Request
        rex.onRequest = { _, r ->
            if (r.method == "$TERMINAL.program_status" && held.count > 0) {
                read = r
                held.countDown()
                true
            } else {
                false
            }
        }
        host.start()
        val control = rex.nextControl()
        assertTrue(held.await(10, TimeUnit.SECONDS))
        val waiting = waitFor("session attached") { it.session("session:1")?.attach == Attach.Done }
        assertFalse(waiting.loaded)

        // Well before the 2 s the first load waits at most.
        control.reply(read, FakeRex.status("" to "working"))
        runBlocking { withTimeout(500) { host.state.first { it.loaded } } }

        // Every state from the drop until the new connection is ready keeps the sessions loaded.
        val states = CopyOnWriteArrayList<HostState>()
        val recording = scope.launch { host.state.collect { states += it } }
        control.drop()
        rex.nextControl()
        waitFor("ready again") { it.ready && it.session("session:1")?.attach == Attach.Done }
        recording.cancel()
        assertTrue(states.all { it.loaded })
    }

    @Test
    fun aConnectionThatFailsItsSetupCountsAsFailing() {
        rex.onRequest = { c, r ->
            if (r.method == "session.bootstrap") {
                c.fail(r, "internal", 500)
                true
            } else {
                false
            }
        }
        host.start()
        // Without counting, each new connection would start again from the first attempt.
        runBlocking { withTimeout(10_000) { host.client.state.first { it is RexClient.State.Connecting && it.attempt >= 2 } } }
    }

    @Test
    fun theFirstLoadDoesNotWaitLongForAReadThatHangs() {
        rex.views["session:1"] = FakeRex.view(1, null to listOf("block:a"))
        rex.onRequest = { _, r -> r.method == "$TERMINAL.program_status" }
        host.start()
        rex.nextControl()
        val started = System.nanoTime()
        waitFor("loaded") { it.loaded }
        assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(5))
    }

    /** Program status records as `program_status` returns them, each as ID, state and `updated_at`. */
    private fun records(vararg records: Triple<String, String, String>): JsonObject = buildJsonObject {
        put("records", buildJsonArray {
            records.forEach { (id, state, at) ->
                add(buildJsonObject {
                    if (id.isNotEmpty()) put("id", id)
                    put("state", state)
                    put("updated_at", at)
                })
            }
        })
    }

    private fun report(control: FakeRex.Control, blockId: String, id: String, state: String, at: String) =
        control.blockEvent("session:1", blockId, "program_status_changed", buildJsonObject {
            put("id", id)
            put("record", buildJsonObject { put("state", state); put("updated_at", at) })
            put("reason", "report")
        })

    private fun waitingAlerts(blockId: String) = alerts.count { it is Alert.Waiting && it.blockId == blockId }

    @Test
    fun aWaitAlertsOnceAndAgainWhenItStartsAgainDuringAGap() {
        rex.views["session:1"] = FakeRex.view(1, null to listOf("block:a"))
        rex.facts["block:a" to "program_status"] = records(Triple("", "blocked", "T1"))
        host.start()
        val first = rex.nextControl()
        waitUntil("first alert") { waitingAlerts("block:a") == 1 }

        // The program reports the same wait again, then the connection drops and comes back to the same wait.
        report(first, "block:a", "", "blocked", "T2")
        waitFor("second report") { it.blocks["block:a"]?.status?.get("")?.updatedAt == "T2" }
        rex.facts["block:a" to "program_status"] = records(Triple("", "blocked", "T2"), Triple("read", "working", "R2"))
        first.drop()
        val second = rex.nextControl()
        waitFor("read after the first reconnect") { "read" in it.blocks["block:a"]?.status.orEmpty() }
        Thread.sleep(200)
        assertEquals(1, waitingAlerts("block:a"))

        // While the phone has no connection, the program stops waiting and starts again.
        rex.facts["block:a" to "program_status"] = records(Triple("", "blocked", "T5"), Triple("read", "working", "R3"))
        second.drop()
        val third = rex.nextControl()
        waitUntil("alert for the new wait") { waitingAlerts("block:a") == 2 }

        // The same, seen as it happens.
        waitFor("read after the second reconnect") { it.blocks["block:a"]?.status?.get("read")?.updatedAt == "R3" }
        report(third, "block:a", "", "working", "T6")
        report(third, "block:a", "", "blocked", "T7")
        waitUntil("alert for the wait seen live") { waitingAlerts("block:a") == 3 }
        Thread.sleep(200)
        assertEquals(3, waitingAlerts("block:a"))
    }

    private class MemoryWaits(initial: Map<String, Map<String, String>>) : WaitMemory {
        @Volatile var saved = initial
        override suspend fun load() = saved
        override fun save(waits: Map<String, Map<String, String>>) {
            saved = waits
        }
    }

    @Test
    fun aWaitAlertedBeforeTheAppRestartedDoesNotAlertAgain() {
        val memory = MemoryWaits(mapOf("block:a" to mapOf("" to "T1"), "block:gone" to mapOf("" to "T0")))
        rex.views["session:1"] = FakeRex.view(1, null to listOf("block:a", "block:b"))
        rex.facts["block:a" to "program_status"] = records(Triple("", "blocked", "T1"))
        rex.facts["block:b" to "program_status"] = records(Triple("", "blocked", "T9"))
        val restarted = RexHost(rex.endpoint, rex.http, ClientIdentity("Rax test", "0", "jvm"), scope, memory)
        val seen = CopyOnWriteArrayList<Alert>()
        scope.launch { restarted.alerts.collect { seen += it } }
        try {
            restarted.start()
            runBlocking {
                withTimeout(10_000) {
                    restarted.state.first { st -> listOf("block:a", "block:b").all { st.blocks[it]?.statusRead == true } }
                }
            }
            waitUntil("waits saved") { memory.saved == mapOf("block:a" to mapOf("" to "T1"), "block:b" to mapOf("" to "T9")) }
            assertEquals(listOf("block:b"), seen.filterIsInstance<Alert.Waiting>().map { it.blockId })
        } finally {
            restarted.stop()
        }
    }

    @Test
    fun aPaneThatStopsWaitingIsForgotten() {
        val memory = MemoryWaits(emptyMap())
        rex.views["session:1"] = FakeRex.view(1, null to listOf("block:a"))
        rex.facts["block:a" to "program_status"] = records(Triple("", "blocked", "T1"))
        val watched = RexHost(rex.endpoint, rex.http, ClientIdentity("Rax test", "0", "jvm"), scope, memory)
        try {
            watched.start()
            val control = rex.nextControl()
            waitUntil("wait saved") { memory.saved["block:a"] == mapOf("" to "T1") }
            runBlocking { withTimeout(10_000) { watched.state.first { it.blocks["block:a"]?.statusRead == true } } }
            report(control, "block:a", "", "working", "T2")
            waitUntil("wait forgotten") { memory.saved.isEmpty() }
            assertNull(watched.state.value.blocks["block:a"]?.waiting)
        } finally {
            watched.stop()
        }
    }

    @Test
    fun anEventOfAnUnexpectedShapeIsDroppedAndTheStoreGoesOn() {
        rex.views["session:1"] = FakeRex.view(1, null to listOf("block:a"))
        rex.facts["block:a" to "program_status"] = FakeRex.status("one" to "working", "two" to "working")
        host.start()
        val control = rex.nextControl()
        waitFor("status read") { it.blocks["block:a"]?.status?.size == 2 }

        control.blockEvent("session:1", "block:a", "program_status_removed", buildJsonObject {
            put("ids", buildJsonArray { add(buildJsonObject {}); add(JsonPrimitive("one")) })
        })
        control.blockEvent("session:1", "block:a", "program_status_removed", buildJsonObject { put("ids", JsonPrimitive("two")) })
        control.blockEvent("session:1", "block:a", "title_changed", buildJsonObject { put("title", "after") })
        val facts = waitFor("the event after them") { it.blocks["block:a"]?.title == "after" }.blocks["block:a"]!!
        assertEquals(setOf("two"), facts.status.keys)
    }

    @Test
    fun aSessionListedTwiceIsKeptOnce() {
        rex.sessions += "session:1" to "again"
        rex.sessions += "session:2" to "other"
        rex.views["session:1"] = FakeRex.view(1, null to listOf("block:a"))
        rex.views["session:2"] = buildJsonObject {
            put("revision", 1)
            put("windows", buildJsonArray {
                repeat(2) { add(buildJsonObject { put("window_id", "window:same") }) }
                add(buildJsonObject { put("window_id", "window:other") })
            })
        }
        host.start()
        val st = waitFor("both sessions attached") { s -> s.sessions.size == 2 && s.sessions.all { it.view != null } }
        assertEquals(listOf("session:1", "session:2"), st.sessions.map { it.info.id })
        assertEquals(listOf("window:same", "window:other"), st.session("session:2")!!.view!!.tabs.map { it.id })
        assertEquals(2, rex.requests.count { it == "session.attach" })
    }

    @Test
    fun aFailedViewReadIsTriedAgain() {
        rex.views["session:1"] = FakeRex.view(1, null to listOf("block:a"))
        var failed = false
        rex.onRequest = { control, r ->
            if (r.method == "session.view" && !failed) {
                failed = true
                control.fail(r, "internal", 500)
                true
            } else {
                false
            }
        }
        host.start()
        val control = rex.nextControl()
        waitFor("first view") { it.session("session:1")?.view?.revision == 1L }

        rex.views["session:1"] = FakeRex.view(2, null to listOf("block:a", "block:b"))
        control.sessionEvent("session:1", "session_view_changed", buildJsonObject { put("revision", 2) })
        val st = waitFor("view after the second read") { it.session("session:1")?.view?.revision == 2L }
        assertEquals(setOf("block:a", "block:b"), st.blocks.keys)
        assertEquals(2, rex.requests.count { it == "session.view" })
    }

    @Test
    fun anAlertComesAfterAStateThatHoldsIt() {
        rex.views["session:1"] = FakeRex.view(1, null to listOf("block:a"))
        rex.facts["block:a" to "program_status"] = FakeRex.status("" to "working")
        val seen = CopyOnWriteArrayList<Boolean>()
        scope.launch {
            host.alerts.collect { a -> seen += host.state.value.blocks[a.blockId]?.waiting != null }
        }
        host.start()
        val control = rex.nextControl()
        waitFor("status read") { it.blocks["block:a"]?.statusRead == true }
        // Many events at once, as an agent that reports while it works sends them.
        repeat(50) { report(control, "block:a", "", "working", "W$it") }
        report(control, "block:a", "", "blocked", "B")
        waitUntil("alert") { seen.isNotEmpty() }
        assertEquals(listOf(true), seen.toList())
        assertEquals("B", host.state.value.blocks["block:a"]?.status?.get("")?.updatedAt)
    }

    @Test
    fun aDirectoryFromOsc7IsReadAsAPath() {
        assertEquals("/Users/alice/a+b c", pathOf("file://laptop.local/Users/alice/a+b%20c"))
        assertEquals("/Users/alice/café", pathOf("file://laptop.local/Users/alice/caf%C3%A9"))
        // An escape that is not one stays as it came, and does not end the app.
        assertEquals("/tmp/100%", pathOf("file://h/tmp/100%"))
        assertEquals("/tmp/a%2", pathOf("file://h/tmp/a%2"))
        assertEquals("/tmp/%zz/A", pathOf("file://h/tmp/%zz/%41"))
        assertEquals("/tmp/%E9t%C3%A9", pathOf("file://h/tmp/%E9t%C3%A9"))
        assertEquals("/", pathOf("file://h"))
        assertEquals("/plain/100%", pathOf("/plain/100%"))
    }

    @Test
    fun aSplitAndANewTabStartInTheSourcePanesDirectory() {
        rex.views["session:1"] = FakeRex.view(1, null to listOf("block:a"))
        rex.facts["block:a" to "process"] = buildJsonObject {
            put("foreground", buildJsonObject { put("name", "zsh"); put("cwd", "/Users/alice/code") })
        }
        val created = CopyOnWriteArrayList<FakeRex.Request>()
        rex.onRequest = { _, r ->
            if (r.method == "session.new_split" || r.method == "session.new_window") created += r
            false
        }
        host.start()
        val control = rex.nextControl()
        waitFor("directory read") { it.blocks["block:a"]?.cwd == "/Users/alice/code" }

        // The shell changes directory, which Rex reports with a process event.
        control.blockEvent("session:1", "block:a", "process_changed", buildJsonObject {
            put("foreground", buildJsonObject { put("name", "zsh"); put("cwd", "/Users/alice/code/api") })
        })
        waitFor("directory from the event") { it.blocks["block:a"]?.cwd == "/Users/alice/code/api" }

        runBlocking {
            host.split("session:1", "block:a", vertical = false)
            host.newTab("session:1", from = "block:a")
            host.newTab("session:1")
        }
        fun cwd(r: FakeRex.Request): String? {
            val block = (r.payload["layout"] as JsonObject)["block"] as JsonObject
            return (block["options"] as? JsonObject)?.get("cwd")?.jsonPrimitive?.contentOrNull
        }
        assertEquals(listOf("/Users/alice/code/api", "/Users/alice/code/api", null), created.map(::cwd))
    }
}
