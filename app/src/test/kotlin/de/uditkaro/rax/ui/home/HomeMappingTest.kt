package de.uditkaro.rax.ui.home

import android.content.res.AssetManager
import android.content.res.Configuration
import android.content.res.Resources
import android.util.DisplayMetrics
import de.uditkaro.rax.R
import de.uditkaro.rax.data.Host
import de.uditkaro.rax.data.SshSignIn
import de.uditkaro.rax.rex.Attach
import de.uditkaro.rax.rex.BlockFacts
import de.uditkaro.rax.rex.BlockView
import de.uditkaro.rax.rex.HostState
import de.uditkaro.rax.rex.LayerView
import de.uditkaro.rax.rex.ProcessInfo
import de.uditkaro.rax.rex.ProcessReport
import de.uditkaro.rax.rex.Problem
import de.uditkaro.rax.rex.ProgramRecord
import de.uditkaro.rax.rex.RexClient
import de.uditkaro.rax.rex.SessionInfo
import de.uditkaro.rax.rex.SessionState
import de.uditkaro.rax.rex.SessionView
import de.uditkaro.rax.rex.SshFailure
import de.uditkaro.rax.rex.Welcome
import de.uditkaro.rax.rex.WindowView
import de.uditkaro.rax.tailnet.TailnetStatus
import de.uditkaro.rax.ui.components.PaneTile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class HomeMappingTest {
    /** Returns each string's resource ID as its text, so tests can tell which one was picked. */
    @Suppress("DEPRECATION") // Android has no other way to make a Resources outside an app.
    private val r = object : Resources(null as AssetManager?, null as DisplayMetrics?, null as Configuration?) {
        override fun getString(id: Int): String = "#$id"
        override fun getString(id: Int, vararg formatArgs: Any?): String = "#$id"
    }

    private val online = HostState(
        link = RexClient.State.Connected(Welcome("c", 1, 1, 1 shl 20, resumed = false)),
        ready = true,
        loaded = true,
    )
    private val access = Access(TailnetStatus.Stopped, localNetwork = true)

    private fun session(id: String, vararg blocks: Pair<String, BlockFacts>) = SessionState(
        SessionInfo(id, label = id),
        SessionView(
            windows = blocks.map { (block, _) ->
                WindowView(id = "w-$block", layers = listOf(LayerView(blocks = listOf(BlockView(id = block)))))
            },
        ),
    )

    private fun waitingFacts(session: String, since: String?) =
        BlockFacts(session, status = mapOf("" to ProgramRecord(state = "blocked", updatedAt = since)), statusRead = true)

    @Test
    fun shortPathReplacesOnlyAWholeHomeDirectory() {
        assertEquals("~/project", shortPath("/Users/alice/project", "/Users/alice"))
        assertEquals("~", shortPath("/Users/alice", "/Users/alice"))
        assertEquals("/Users/alice2/project", shortPath("/Users/alice2/project", "/Users/alice"))
        assertEquals("/", shortPath("/", "/"))
    }

    @Test
    fun needsYouCountsOnlySessionsOnScreen() {
        val waiting = waitingFacts("a1", since = null)
        val a = Host(id = "a", name = "A", address = "192.168.1.20")
        val b = Host(id = "b", name = "B", address = "192.168.1.21")
        val states = mapOf(
            "a" to online.copy(sessions = listOf(session("a1", "p1" to waiting)), blocks = mapOf("p1" to waiting)),
            // Offline, but it still remembers its sessions.
            "b" to HostState(
                link = RexClient.State.Down(de.uditkaro.rax.rex.Problem.Unreachable("x"), retryInMs = 1000, attempt = 3, failingMs = 10_000),
                sessions = listOf(session("b1"), session("b2")),
            ),
        )
        assertEquals(emptyList<TabRow>(), home(listOf(a, b), states, access).waiting)
    }

    @Test
    fun needsYouListsTheNewestWaitFirst() {
        val old = waitingFacts("s1", since = "2026-11-07T01:00:00+09:00")
        val new = waitingFacts("s2", since = "2026-11-07T02:00:00+09:00")
        val undated = waitingFacts("s3", since = null)
        val host = Host(id = "a", name = "A", address = "192.168.1.20")
        val state = online.copy(
            sessions = listOf(session("s1", "p1" to old), session("s2", "p2" to new), session("s3", "p3" to undated)),
            blocks = mapOf("p1" to old, "p2" to new, "p3" to undated),
        )
        val waiting = home(listOf(host), mapOf("a" to state), access).waiting
        assertEquals(listOf("p2", "p1", "p3"), waiting.map { it.paneId })
    }

    @Test
    fun localNetworkBlocksOnlyHostsOnTheLocalNetwork() {
        val denied = Access(TailnetStatus.Stopped, localNetwork = false, localNames = mapOf("lan.example" to true, "rex.example.com" to false))
        fun link(address: String) = hostLink(r, Host(name = "h", address = address), null, denied)
        val blocked = Link.Blocked(Need.LocalNetwork)
        assertEquals(blocked, link("192.168.1.20"))
        assertEquals(blocked, link("[fd00::5]:7297"))
        assertEquals(blocked, link("studio.local"))
        assertEquals(blocked, link("studio"))
        assertEquals(blocked, link("lan.example"))
        assertEquals(Link.Connecting, link("https://rex.example.com"))
        assertEquals(Link.Connecting, link("203.0.113.5:7297"))
        // Not looked up yet.
        assertEquals(Link.Connecting, link("nas.example.org"))
    }

    @Test
    fun aTailnetHostThroughTheTailscaleAppIgnoresTheAppsOwnNode() {
        val host = Host(name = "h", address = "studio.tail1234.ts.net", tailnet = true)
        val signedOut = TailnetStatus.NeedsLogin("https://login.tailscale.com/a/x")
        assertEquals(Link.Blocked(Need.TailscaleSignIn), hostLink(r, host, null, Access(signedOut, localNetwork = true)))
        val viaApp = Access(signedOut, localNetwork = false, tailscaleApp = true)
        assertEquals(Link.Connecting, hostLink(r, host, null, viaApp))
        val down = HostState(link = RexClient.State.Down(Problem.Unreachable("timeout"), 2000, attempt = 3, failingMs = 3_500))
        assertEquals(Link.Offline("#${R.string.problem_unreachable_tailscale_app}"), hostLink(r, host, down, viaApp))
    }

    @Test
    fun anAddressThatDoesNotParseSaysSo() {
        val link = hostLink(r, Host(name = "h", address = "kuro-rex", tailnet = true), null, access)
        assertEquals(Link.Offline("#${R.string.host_invalid_short_tailnet}", retryable = false), link)
    }

    @Test
    fun waitingSinceIsReadFromTheRecord() {
        val facts = waitingFacts("s", since = "2026-11-07T02:42:04.685979+09:00")
        val row = tabRow(r, "h", "s", "s", WindowView(id = "w", layers = listOf(LayerView(blocks = listOf(BlockView(id = "p"))))), 0, mapOf("p" to facts))
        assertEquals(1_793_986_924_685L, row?.waitingSince)
        val noDate = tabRow(r, "h", "s", "s", WindowView(id = "w", layers = listOf(LayerView(blocks = listOf(BlockView(id = "p"))))), 0, mapOf("p" to waitingFacts("s", "soon")))
        assertNull(noDate?.waitingSince)
    }

    @Test
    fun aTabIsMarkedAsWorkingWhileItsProgramWorksAndDoesNotWait() {
        val window = WindowView(id = "w", layers = listOf(LayerView(blocks = listOf(BlockView(id = "p")))))
        fun row(vararg records: Pair<String, ProgramRecord>) =
            tabRow(r, "h", "s", "s", window, 0, mapOf("p" to BlockFacts("s", pwd = "/srv/app", status = mapOf(*records), statusRead = true)))!!
        val working = row("" to ProgramRecord(state = "working"))
        assertEquals(true, working.working)
        // The row keeps where the program runs, and shows what the program says about its work when it says it.
        assertEquals("/srv/app", working.detail)
        assertEquals("Compiling", row("" to ProgramRecord(state = "working", msg = "Compiling")).detail)
        assertEquals(false, row("" to ProgramRecord(state = "idle")).working)
        val waits = row("" to ProgramRecord(state = "working"), "child" to ProgramRecord(state = "blocked"))
        assertEquals(false, waits.working)
        assertEquals(true, waits.waiting)
    }

    @Test
    fun aTabOpensThePaneThatWaits() {
        val window = WindowView(
            id = "w",
            focusedBlockId = "a",
            layers = listOf(LayerView(blocks = listOf(BlockView(id = "a"), BlockView(id = "b")))),
        )
        val blocks = mapOf("a" to BlockFacts("s", statusRead = true), "b" to waitingFacts("s", since = null))
        assertEquals("b", tabPane(window, blocks))
        assertEquals("b", tabRow(r, "h", "s", "s", window, 0, blocks)?.paneId)
        assertEquals(true, tabRow(r, "h", "s", "s", window, 0, blocks)?.waiting)
        // Without a pane that waits, the tab opens its focused pane.
        assertEquals("a", tabPane(window, mapOf("a" to BlockFacts("s", statusRead = true))))
    }

    @Test
    fun aTabStacksItsOtherPanesBehindThePaneItShows() {
        val window = WindowView(
            id = "w",
            focusedBlockId = "b",
            layers = listOf(LayerView(blocks = listOf(BlockView(id = "a"), BlockView(id = "b"), BlockView(id = "c")))),
        )
        fun running(name: String) = BlockFacts("s", process = ProcessReport(foreground = process(name)), statusRead = true)
        val blocks = mapOf("a" to running("nvim"), "b" to running("git"), "c" to running("zsh"))
        val nvim = paneTile("a", blocks["a"])
        val git = paneTile("b", blocks["b"])
        val zsh = paneTile("c", blocks["c"])
        assertEquals(3, setOf(nvim, git, zsh).size)

        val row = tabRow(r, "h", "s", "s", window, 0, blocks)!!
        assertEquals(git, row.tile)
        assertEquals(listOf(nvim, zsh), row.behind)
        // A row for one pane has that pane in front.
        val shown = tabRow(r, "h", "s", "s", window, 0, blocks, pane = "c")!!
        assertEquals(zsh, shown.tile)
        assertEquals(listOf(nvim, git), shown.behind)
        // A tab with one pane has no stack.
        val single = WindowView(id = "w", layers = listOf(LayerView(blocks = listOf(BlockView(id = "a")))))
        assertEquals(emptyList<PaneTile>(), tabRow(r, "h", "s", "s", single, 0, blocks)!!.behind)
    }

    private val lan = Host(id = "a", name = "A", address = "192.168.1.20")

    private fun linkWith(state: RexClient.State) = hostLink(r, lan, HostState(link = state), access)

    @Test
    fun aDropOrAQuickFailureShowsOnlyOnceItLasts() {
        val unreachable = Problem.Unreachable("refused")
        assertEquals(Link.Connecting, linkWith(RexClient.State.Down(Problem.Closed(1006, "gone"), 500, attempt = 0, failingMs = 0)))
        assertEquals(Link.Connecting, linkWith(RexClient.State.Down(unreachable, 1000, attempt = 2, failingMs = 1_500)))
        assertEquals(Link.Connecting, linkWith(RexClient.State.Connecting(attempt = 3, lastProblem = unreachable, failingMs = 1_500)))
        assertEquals(Link.Offline("#${R.string.problem_unreachable}"), linkWith(RexClient.State.Down(unreachable, 2000, attempt = 3, failingMs = 3_500)))
        // The attempts after that keep the problem on screen.
        assertEquals(Link.Offline("#${R.string.problem_unreachable}"), linkWith(RexClient.State.Connecting(attempt = 4, lastProblem = unreachable, failingMs = 3_500)))
    }

    @Test
    fun aProblemThatIsNotTheNetworkShowsAtOnceAndBetweenAttempts() {
        val tls = Problem.Tls("bad certificate")
        assertEquals(Link.Offline("#${R.string.problem_tls}"), linkWith(RexClient.State.Down(tls, 500, attempt = 0, failingMs = 100)))
        assertEquals(Link.Offline("#${R.string.problem_tls}"), linkWith(RexClient.State.Connecting(attempt = 1, lastProblem = tls, failingMs = 100)))
    }

    @Test
    fun sshProblemsNameTheWayRaxSignedIn() {
        fun link(signIn: SshSignIn, problem: Problem) = hostLink(
            r,
            Host(name = "h", address = "ssh://me@203.0.113.5", sshSignIn = signIn),
            HostState(link = RexClient.State.Down(problem, null, attempt = 0, failingMs = 0)),
            access,
        )
        val refused = Problem.Ssh(SshFailure.Reason.SignIn, "unable to authenticate")
        assertEquals(Link.Offline("#${R.string.problem_ssh_key}"), link(SshSignIn.PhoneKey, refused))
        assertEquals(Link.Offline("#${R.string.problem_ssh_key}"), link(SshSignIn.OwnKey, refused))
        assertEquals(Link.Offline("#${R.string.problem_ssh_password}"), link(SshSignIn.Password, refused))
        val noSecret = Problem.Ssh(SshFailure.Reason.NoSecret, "no saved password that Rax can read")
        // Trying again changes nothing until the user enters a key or password, so there is no Retry.
        assertEquals(Link.Offline("#${R.string.problem_ssh_no_password}", retryable = false), link(SshSignIn.Password, noSecret))
        assertEquals(Link.Offline("#${R.string.problem_ssh_no_key}", retryable = false), link(SshSignIn.OwnKey, noSecret))
        assertEquals(Link.Offline("#${R.string.problem_ssh_no_key}", retryable = false), link(SshSignIn.PhoneKey, noSecret))
        assertEquals(Link.Offline("#${R.string.problem_ssh_no_rex}"), link(SshSignIn.PhoneKey, Problem.Ssh(SshFailure.Reason.NoRex, "")))
        val changed = Problem.Ssh(SshFailure.Reason.HostKeyChanged, "", hostKey = "ssh-ed25519 AAAA")
        assertEquals(Link.Blocked(Need.HostKey), link(SshSignIn.PhoneKey, changed))
        assertEquals(Link.Blocked(Need.JumpHostKey), link(SshSignIn.PhoneKey, changed.copy(jump = true)))
        assertEquals(Link.Offline("#${R.string.problem_ssh_method_password}"), link(SshSignIn.Password, Problem.Ssh(SshFailure.Reason.Method, "publickey")))
        assertEquals(Link.Offline("#${R.string.problem_ssh_blocked}"), link(SshSignIn.Password, Problem.Ssh(SshFailure.Reason.Blocked, "")))
        assertEquals(Link.Offline("#${R.string.problem_ssh_rex_failed_why}"), link(SshSignIn.Password, Problem.Ssh(SshFailure.Reason.RexFailed, "boom")))
    }

    @Test
    fun aJumpHostIsSignedInToTheWayItWasChosen() {
        fun link(jumpSignIn: SshSignIn?, problem: Problem) = hostLink(
            r,
            Host(name = "h", address = "ssh://me@devbox", sshSignIn = SshSignIn.PhoneKey, sshJump = "j@203.0.113.5", sshJumpSignIn = jumpSignIn),
            HostState(link = RexClient.State.Down(problem, null, attempt = 0, failingMs = 0)),
            access,
        )
        val refused = Problem.Ssh(SshFailure.Reason.SignIn, "unable to authenticate", jump = true)
        assertEquals(Link.Offline("#${R.string.problem_ssh_password}"), link(SshSignIn.Password, refused))
        assertEquals(Link.Offline("#${R.string.problem_ssh_key}"), link(null, refused))
        // A computer on a password does not pass it on, so the jump host needs a password of its own.
        val onPassword = hostLink(
            r,
            Host(name = "h", address = "ssh://me@devbox", sshSignIn = SshSignIn.Password, sshJump = "j@203.0.113.5"),
            HostState(link = RexClient.State.Down(Problem.Ssh(SshFailure.Reason.NoSecret, "", jump = true), null, attempt = 0, failingMs = 0)),
            access,
        )
        assertEquals(Link.Offline("#${R.string.problem_ssh_no_password}", retryable = false), onPassword)
    }

    @Test
    fun aNetworkProblemOverSshWaitsLikeAnyOther() {
        val lost = Problem.Ssh(SshFailure.Reason.TimedOut, "")
        assertEquals(Link.Connecting, linkWith(RexClient.State.Connecting(attempt = 1, lastProblem = lost, failingMs = 100)))
    }

    @Test
    fun anSshHostOnTheLocalNetworkNeedsLocalNetworkAccess() {
        val denied = Access(TailnetStatus.Stopped, localNetwork = false)
        assertEquals(Link.Blocked(Need.LocalNetwork), hostLink(r, Host(name = "h", address = "ssh://me@192.168.1.20"), null, denied))
        assertEquals(Link.Connecting, hostLink(r, Host(name = "h", address = "ssh://me@203.0.113.5:2222"), null, denied))
    }

    @Test
    fun anAttemptTheUserAskedForShowsAsConnecting() {
        val unreachable = Problem.Unreachable("refused")
        assertEquals(Link.Connecting, linkWith(RexClient.State.Connecting(attempt = 0, lastProblem = unreachable, failingMs = 60_000)))
        assertEquals(Link.Connecting, linkWith(RexClient.State.Connecting(attempt = 0, lastProblem = Problem.Tls("x"), failingMs = 60_000)))
    }

    private fun home(hosts: List<Host>, states: Map<String, HostState>, access: Access = this.access) =
        HomeBuilder(r).build(hosts, states, access)

    private fun cardOf(state: HostState, access: Access = this.access) = home(listOf(lan), mapOf("a" to state), access).hosts.single()

    @Test
    fun anOnlineHostListsItsSessions() {
        val card = cardOf(online.copy(sessions = listOf(session("s1"), session("s2"))))
        assertEquals(Link.Online(viaTailnet = false), card.link)
        assertEquals(true, card.listed)
        assertEquals(listOf("s1", "s2"), card.sessions.map { it.id })
    }

    @Test
    fun aHostThatWasOnlineKeepsItsSessionsWhileItConnectsAgain() {
        val gone = Problem.Closed(1006, "gone")
        val links = listOf(
            // A drop, and the attempts in the first seconds after it.
            RexClient.State.Down(gone, 500, attempt = 0),
            RexClient.State.Connecting(attempt = 1, lastProblem = gone, failingMs = 1_500),
            RexClient.State.Down(Problem.Unreachable("timeout"), 1000, attempt = 2, failingMs = 2_500),
            // The suspend after 30 s in the background.
            RexClient.State.Stopped,
        )
        for (link in links) {
            val card = cardOf(HostState(link = link, loaded = true, sessions = listOf(session("s1"), session("s2"))))
            assertEquals("$link", Link.Connecting, card.link)
            assertEquals("$link", true, card.listed)
            assertEquals("$link", listOf("s1", "s2"), card.sessions.map { it.id })
        }
        // Connected again, before the session list of the new connection has arrived.
        val reconnected = cardOf(online.copy(ready = false, sessions = listOf(session("s1"))))
        assertEquals(Link.Connecting, reconnected.link)
        assertEquals(listOf("s1"), reconnected.sessions.map { it.id })
    }

    @Test
    fun placeholdersStandInForTheSessionsOnlyBeforeTheFirstLoad() {
        for (state in listOf(HostState(), online.copy(loaded = false, sessions = listOf(session("s1"))))) {
            val card = cardOf(state)
            assertEquals(Link.Connecting, card.link)
            assertEquals(false, card.listed)
            assertEquals(emptyList<SessionGroup>(), card.sessions)
        }
        assertEquals(false, home(listOf(lan), emptyMap()).hosts.single().listed)
    }

    @Test
    fun aHostThatShowsAProblemListsNoSessions() {
        val sessions = listOf(session("s1"))
        fun listedWith(link: RexClient.State, access: Access = this.access): HostCard =
            cardOf(HostState(link = link, loaded = true, sessions = sessions), access)
        val unreachable = listedWith(RexClient.State.Down(Problem.Unreachable("x"), 1000, attempt = 3, failingMs = 5_000))
        val tls = listedWith(RexClient.State.Down(Problem.Tls("bad certificate"), 500, attempt = 0))
        val phoneOffline = listedWith(
            RexClient.State.Down(Problem.Unreachable("x"), 1000, attempt = 3, failingMs = 5_000),
            access.copy(online = false),
        )
        val blocked = listedWith(RexClient.State.Stopped, Access(TailnetStatus.Stopped, localNetwork = false))
        assertEquals(Link.Blocked(Need.LocalNetwork), blocked.link)
        for (card in listOf(unreachable, tls, phoneOffline, blocked)) {
            assertEquals("${card.link}", false, card.listed)
            assertEquals("${card.link}", emptyList<SessionGroup>(), card.sessions)
        }
    }

    @Test
    fun aSessionSaysWhetherOneOfItsTabsWaits() {
        val idle = BlockFacts("s1", statusRead = true)
        val waits = waitingFacts("s1", since = null)
        val home = home(listOf(lan), mapOf("a" to online.copy(sessions = listOf(session("s1", "p1" to idle, "p2" to waits)), blocks = mapOf("p1" to idle, "p2" to waits))))
        assertEquals(true, home.hosts.single().sessions.single().waiting)
        // A single session gets no "Needs you": its header marks the wait while it is folded.
        assertEquals(emptyList<TabRow>(), home.waiting)
        val calm = cardOf(online.copy(sessions = listOf(session("s1", "p1" to idle)), blocks = mapOf("p1" to idle)))
        assertEquals(false, calm.sessions.single().waiting)
    }

    @Test
    fun aSessionWithoutItsTabsYetIsLoadingAndOneRexRefusedHasFailed() {
        fun group(session: SessionState) = cardOf(online.copy(sessions = listOf(session))).sessions.single()
        val info = SessionInfo("s1", label = "s1")
        val loading = group(SessionState(info))
        assertEquals(TabsStatus.Loading, loading.tabsStatus)
        assertEquals(emptyList<TabRow>(), loading.tabs)
        assertEquals(TabsStatus.Failed, group(SessionState(info, attach = Attach.Failed)).tabsStatus)
        assertEquals(TabsStatus.Loaded, group(session("s1", "p1" to BlockFacts("s1"))).tabsStatus)
        // Tabs that Rax already has stay, also when the attach of a new connection failed.
        val kept = group(session("s1", "p1" to BlockFacts("s1")).copy(attach = Attach.Failed))
        assertEquals(TabsStatus.Loaded, kept.tabsStatus)
        assertEquals(listOf("w-p1"), kept.tabs.map { it.tabId })
    }

    @Test
    fun aChangeOfOneHostBuildsOnlyThatHostsCardAgain() {
        val b = Host(id = "b", name = "B", address = "192.168.1.21")
        val waits = waitingFacts("a1", since = null)
        val stateA = online.copy(sessions = listOf(session("a1", "p1" to waits)), blocks = mapOf("p1" to waits))
        val stateB = online
        val builder = HomeBuilder(r)
        val first = builder.build(listOf(lan, b), mapOf("a" to stateA, "b" to stateB), access)
        assertEquals(emptyList<TabRow>(), first.waiting)

        val second = builder.build(listOf(lan, b), mapOf("a" to stateA, "b" to stateB.copy(sessions = listOf(session("b1")))), access)
        assertSame(first.hosts[0], second.hosts[0])
        assertNotSame(first.hosts[1], second.hosts[1])
        assertEquals(listOf("b1"), second.hosts[1].sessions.map { it.id })
        // "Needs you" counts the sessions of every card, built again or not.
        assertEquals(listOf("p1"), second.waiting.map { it.paneId })

        // A host that the user changed, or a change of what the phone allows, builds the card again.
        val renamed = builder.build(listOf(lan.copy(name = "A2"), b), mapOf("a" to stateA, "b" to stateB), access)
        assertEquals("A2", renamed.hosts[0].host.name)
        val offline = builder.build(listOf(lan.copy(name = "A2"), b), mapOf("a" to stateA, "b" to stateB), access.copy(online = false))
        assertNotSame(renamed.hosts[0], offline.hosts[0])
        assertNotSame(renamed.hosts[1], offline.hosts[1])
    }

    private fun process(name: String, argv0: String = name, script: String? = null, path: String? = null) =
        ProcessInfo(name = name, argv0 = argv0, script = script, path = path)

    private val shell = process("zsh", argv0 = "-zsh")
    private val login = process("login")

    @Test
    fun aPagerShowsTheLogoOfTheProgramThatStartedIt() {
        val gitLog = ProcessReport(child = login, foreground = process("less"), ancestors = listOf(process("git"), shell, login))
        assertEquals(R.drawable.ic_program_git, programIcon(null, gitLog))
    }

    @Test
    fun theLogoSearchStopsAtTheShellTheCommandWasTypedIn() {
        val inNixShell = ProcessReport(
            child = login,
            foreground = process("less"),
            ancestors = listOf(process("bash"), process("nix-shell"), shell, login),
        )
        assertNull(programIcon(null, inNixShell))
    }

    @Test
    fun aProgramInAnInterpreterIsKnownByItsNameOrItsScript() {
        val byTitle = ProcessReport(foreground = process("node", argv0 = "pi"))
        assertEquals(R.drawable.ic_program_pi, programIcon(null, byTitle))
        val byScript = ProcessReport(
            foreground = process("node", script = "/opt/homebrew/lib/node_modules/@mariozechner/pi-coding-agent/dist/cli.js"),
        )
        assertEquals(R.drawable.ic_program_pi, programIcon(null, byScript))
        assertEquals(R.drawable.ic_program_nodedotjs, programIcon(null, ProcessReport(foreground = process("node", script = "/srv/app.js"))))
    }

    @Test
    fun anAgentsOwnIdComesBeforeItsProcess() {
        assertEquals(R.drawable.ic_program_claude, programIcon("claude", ProcessReport(foreground = process("node"))))
    }

    @Test
    fun aVersionAtTheEndOfANameStillMatches() {
        assertEquals(R.drawable.ic_program_python, programIcon(null, ProcessReport(foreground = process("python3.12"))))
    }

    @Test
    fun aPaneWithoutAForegroundProcessUsesItsProgram() {
        assertEquals(R.drawable.ic_program_neovim, programIcon(null, ProcessReport(child = process("nvim"))))
    }
}
