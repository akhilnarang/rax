package de.uditkaro.rax.ui.home

import android.content.res.Resources
import androidx.annotation.DrawableRes
import de.uditkaro.rax.R
import de.uditkaro.rax.connection.LocalNetwork
import de.uditkaro.rax.data.Host
import de.uditkaro.rax.data.SshSignIn
import de.uditkaro.rax.rex.BlockFacts
import de.uditkaro.rax.rex.HostState
import de.uditkaro.rax.rex.ProcessInfo
import de.uditkaro.rax.rex.Problem
import de.uditkaro.rax.rex.ProgramRecord
import de.uditkaro.rax.rex.RexClient
import de.uditkaro.rax.rex.RexEndpoint
import de.uditkaro.rax.rex.SshFailure
import de.uditkaro.rax.rex.WindowView
import de.uditkaro.rax.tailnet.TailnetStatus
import de.uditkaro.rax.ui.components.ProgramKind
import java.time.OffsetDateTime

private val shells = setOf("zsh", "bash", "fish", "sh", "dash", "ksh", "tcsh", "csh", "nu", "pwsh", "xonsh", "elvish", "login")
private val editors = setOf("nvim", "vim", "vi", "nano", "emacs", "hx", "helix", "micro", "kak", "kakoune", "joe", "mg")
private val agents = setOf(
    "claude", "claude-code", "codex", "gemini", "aider", "opencode", "amp", "goose", "crush", "pi",
    "cursor-agent", "copilot", "qwen", "kiro", "kiro-cli", "droid", "auggie",
)
private val defaultWindowLabel = Regex("^Window [0-9a-f]{8}$")

fun programKind(name: String?, facts: BlockFacts?): ProgramKind {
    val app = facts?.status?.values?.firstNotNullOfOrNull { it.effectiveApp ?: it.app }
    val n = (name ?: "").lowercase()
    return when {
        app != null || n in agents -> ProgramKind.Agent
        n in editors -> ProgramKind.Editor
        n in shells || n.isEmpty() -> ProgramKind.Shell
        else -> ProgramKind.Other
    }
}

private val appNames = mapOf(
    "claude" to "Claude Code", "claude-code" to "Claude Code", "codex" to "Codex", "gemini" to "Gemini CLI",
    "aider" to "Aider", "opencode" to "OpenCode", "amp" to "Amp", "goose" to "Goose", "crush" to "Crush",
    "cursor-agent" to "Cursor Agent", "copilot" to "Copilot CLI", "qwen" to "Qwen Code", "kiro" to "Kiro", "kiro-cli" to "Kiro",
    "droid" to "Droid", "auggie" to "Auggie",
)

/** The name people know a program by, for the IDs programs report about themselves. */
fun appName(id: String): String = appNames[id.lowercase()] ?: id

private val programIcons = mapOf(
    "claude" to R.drawable.ic_program_claude, "claude-code" to R.drawable.ic_program_claude,
    "codex" to R.drawable.ic_program_codex, "amp" to R.drawable.ic_program_amp, "goose" to R.drawable.ic_program_goose,
    "kiro" to R.drawable.ic_program_kiro, "kiro-cli" to R.drawable.ic_program_kiro,
    "gemini" to R.drawable.ic_program_googlegemini, "copilot" to R.drawable.ic_program_githubcopilot,
    "cursor" to R.drawable.ic_program_cursor, "cursor-agent" to R.drawable.ic_program_cursor,
    "opencode" to R.drawable.ic_program_opencode, "qwen" to R.drawable.ic_program_qwen,
    "cline" to R.drawable.ic_program_cline, "windsurf" to R.drawable.ic_program_windsurf,
    "droid" to R.drawable.ic_program_droid, "crush" to R.drawable.ic_program_crush,
    "grok" to R.drawable.ic_program_grok, "grok-build" to R.drawable.ic_program_grok,
    "junie" to R.drawable.ic_program_junie, "hermes" to R.drawable.ic_program_hermesagent,
    "kimi" to R.drawable.ic_program_kimi, "vibe" to R.drawable.ic_program_mistralai, "vibe-rs" to R.drawable.ic_program_mistralai,
    "mastra" to R.drawable.ic_program_mastra, "mastracode" to R.drawable.ic_program_mastra,
    "openclaw" to R.drawable.ic_program_openclaw, "devin" to R.drawable.ic_program_devin,
    "antigravity" to R.drawable.ic_program_antigravity,
    "llama" to R.drawable.ic_program_llamacpp, "llama-cli" to R.drawable.ic_program_llamacpp,
    "llama-server" to R.drawable.ic_program_llamacpp,
    "hf" to R.drawable.ic_program_huggingface, "huggingface-cli" to R.drawable.ic_program_huggingface,
    "nvim" to R.drawable.ic_program_neovim, "vim" to R.drawable.ic_program_vim, "vi" to R.drawable.ic_program_vim,
    "emacs" to R.drawable.ic_program_gnuemacs, "emacsclient" to R.drawable.ic_program_gnuemacs,
    "hx" to R.drawable.ic_program_helix, "helix" to R.drawable.ic_program_helix,
    "micro" to R.drawable.ic_program_microeditor, "kak" to R.drawable.ic_program_kakoune,
    "subl" to R.drawable.ic_program_sublimetext,
    "zsh" to R.drawable.ic_program_zsh, "bash" to R.drawable.ic_program_gnubash,
    "fish" to R.drawable.ic_program_fishshell, "nu" to R.drawable.ic_program_nushell,
    "git" to R.drawable.ic_program_git, "gh" to R.drawable.ic_program_github,
    "glab" to R.drawable.ic_program_gitlab, "glab-tui" to R.drawable.ic_program_gitlab,
    "jj" to R.drawable.ic_program_jj, "jjui" to R.drawable.ic_program_jj,
    "lazygit" to R.drawable.ic_program_git_changes, "gitui" to R.drawable.ic_program_git_changes,
    "tuicr" to R.drawable.ic_program_git_changes,
    "docker" to R.drawable.ic_program_docker, "docker-compose" to R.drawable.ic_program_docker,
    "lazydocker" to R.drawable.ic_program_docker, "podman" to R.drawable.ic_program_podman,
    "orb" to R.drawable.ic_program_orbstack, "orbctl" to R.drawable.ic_program_orbstack,
    "kubectl" to R.drawable.ic_program_kubernetes, "kubectx" to R.drawable.ic_program_kubernetes,
    "kubens" to R.drawable.ic_program_kubernetes, "tilt" to R.drawable.ic_program_tilt,
    "helm" to R.drawable.ic_program_helm, "terraform" to R.drawable.ic_program_terraform,
    "packer" to R.drawable.ic_program_packer, "vault" to R.drawable.ic_program_vault,
    "consul" to R.drawable.ic_program_consul, "nomad" to R.drawable.ic_program_nomad,
    "vagrant" to R.drawable.ic_program_vagrant,
    "ansible" to R.drawable.ic_program_ansible, "ansible-playbook" to R.drawable.ic_program_ansible,
    "az" to R.drawable.ic_program_azure, "wrangler" to R.drawable.ic_program_cloudflare,
    "cloudflared" to R.drawable.ic_program_cloudflare, "vercel" to R.drawable.ic_program_vercel,
    "railway" to R.drawable.ic_program_railway, "render" to R.drawable.ic_program_render,
    "modal" to R.drawable.ic_program_modal, "coder" to R.drawable.ic_program_coder,
    "shopify" to R.drawable.ic_program_shopify, "stripe" to R.drawable.ic_program_stripe,
    "sanity" to R.drawable.ic_program_sanity, "snow" to R.drawable.ic_program_snowflake,
    "snowsql" to R.drawable.ic_program_snowflake, "datadog-ci" to R.drawable.ic_program_datadog,
    "datadog-agent" to R.drawable.ic_program_datadog, "tailscale" to R.drawable.ic_program_tailscale,
    "buildkite-agent" to R.drawable.ic_program_buildkite, "bk" to R.drawable.ic_program_buildkite,
    "nix" to R.drawable.ic_program_nixos, "nix-shell" to R.drawable.ic_program_nixos,
    "nix-build" to R.drawable.ic_program_nixos, "nix-env" to R.drawable.ic_program_nixos,
    "nix-store" to R.drawable.ic_program_nixos, "nh" to R.drawable.ic_program_nixos, "nom" to R.drawable.ic_program_nixos,
    "nixos-rebuild" to R.drawable.ic_program_nixos, "brew" to R.drawable.ic_program_homebrew,
    "mise" to R.drawable.ic_program_mise, "pixi" to R.drawable.ic_program_pixi,
    "python" to R.drawable.ic_program_python, "ipython" to R.drawable.ic_program_python, "pip" to R.drawable.ic_program_python,
    "uv" to R.drawable.ic_program_uv, "uvx" to R.drawable.ic_program_uv, "pytest" to R.drawable.ic_program_pytest,
    "jupyter" to R.drawable.ic_program_jupyter, "jupyter-lab" to R.drawable.ic_program_jupyter,
    "jupyter-console" to R.drawable.ic_program_jupyter,
    "node" to R.drawable.ic_program_nodedotjs, "npm" to R.drawable.ic_program_npm, "npx" to R.drawable.ic_program_npm,
    "pnpm" to R.drawable.ic_program_pnpm, "yarn" to R.drawable.ic_program_yarn,
    "bun" to R.drawable.ic_program_bun, "bunx" to R.drawable.ic_program_bun, "deno" to R.drawable.ic_program_deno,
    "tsc" to R.drawable.ic_program_typescript, "vite" to R.drawable.ic_program_vite,
    "vitest" to R.drawable.ic_program_vitest, "jest" to R.drawable.ic_program_jest,
    "turbo" to R.drawable.ic_program_turborepo, "moon" to R.drawable.ic_program_moonrepo,
    "expo" to R.drawable.ic_program_expo,
    "cargo" to R.drawable.ic_program_rust, "rustc" to R.drawable.ic_program_rust, "rustup" to R.drawable.ic_program_rust,
    "go" to R.drawable.ic_program_go, "swift" to R.drawable.ic_program_swift, "xcodebuild" to R.drawable.ic_program_xcode,
    "zig" to R.drawable.ic_program_zig, "ruby" to R.drawable.ic_program_ruby, "irb" to R.drawable.ic_program_ruby,
    "bundle" to R.drawable.ic_program_ruby, "php" to R.drawable.ic_program_php,
    "elixir" to R.drawable.ic_program_elixir, "iex" to R.drawable.ic_program_elixir, "mix" to R.drawable.ic_program_elixir,
    "dart" to R.drawable.ic_program_dart, "pub" to R.drawable.ic_program_dart,
    "flutter" to R.drawable.ic_program_flutter, "fvm" to R.drawable.ic_program_flutter, "julia" to R.drawable.ic_program_julia,
    "lua" to R.drawable.ic_program_lua, "luajit" to R.drawable.ic_program_lua,
    "kotlin" to R.drawable.ic_program_kotlin, "kotlinc" to R.drawable.ic_program_kotlin,
    "gradle" to R.drawable.ic_program_gradle, "gradlew" to R.drawable.ic_program_gradle,
    "adb" to R.drawable.ic_program_android, "emulator" to R.drawable.ic_program_android,
    "sdkmanager" to R.drawable.ic_program_android, "avdmanager" to R.drawable.ic_program_android,
    "dotnet" to R.drawable.ic_program_dotnet,
    "bazel" to R.drawable.ic_program_bazel, "bazelisk" to R.drawable.ic_program_bazel, "cmake" to R.drawable.ic_program_cmake,
    "clang" to R.drawable.ic_program_llvm, "clang++" to R.drawable.ic_program_llvm, "clang-cpp" to R.drawable.ic_program_llvm,
    "clang-cl" to R.drawable.ic_program_llvm, "clangd" to R.drawable.ic_program_llvm, "lldb" to R.drawable.ic_program_llvm,
    "gcc" to R.drawable.ic_program_gnu, "g++" to R.drawable.ic_program_gnu, "make" to R.drawable.ic_program_gnu,
    "gmake" to R.drawable.ic_program_gnu, "configure" to R.drawable.ic_program_gnu, "libtool" to R.drawable.ic_program_gnu,
    "gdb" to R.drawable.ic_program_gnu,
    "task" to R.drawable.ic_program_task, "caddy" to R.drawable.ic_program_caddy, "d2" to R.drawable.ic_program_d2,
    "nextflow" to R.drawable.ic_program_nextflow,
    "unrealeditor" to R.drawable.ic_program_unrealengine, "ue4editor" to R.drawable.ic_program_unrealengine,
    "unrealbuildtool" to R.drawable.ic_program_unrealengine,
    "psql" to R.drawable.ic_program_postgresql, "postgres" to R.drawable.ic_program_postgresql,
    "pgcli" to R.drawable.ic_program_postgresql,
    "mysql" to R.drawable.ic_program_mysql, "mycli" to R.drawable.ic_program_mysql,
    "mongosh" to R.drawable.ic_program_mongodb, "mongod" to R.drawable.ic_program_mongodb,
    "redis-cli" to R.drawable.ic_program_redis, "redis-server" to R.drawable.ic_program_redis,
    "iredis" to R.drawable.ic_program_redis,
    "sqlite" to R.drawable.ic_program_sqlite, "litecli" to R.drawable.ic_program_sqlite, "duckdb" to R.drawable.ic_program_duckdb,
    "ollama" to R.drawable.ic_program_ollama, "nginx" to R.drawable.ic_program_nginx, "curl" to R.drawable.ic_program_curl,
    "htop" to R.drawable.ic_program_htop, "top" to R.drawable.ic_program_top, "btop" to R.drawable.ic_program_top,
    "btm" to R.drawable.ic_program_top, "gtop" to R.drawable.ic_program_top, "gotop" to R.drawable.ic_program_top,
    "tmux" to R.drawable.ic_program_tmux, "tail" to R.drawable.ic_program_log, "lnav" to R.drawable.ic_program_log,
    "bat" to R.drawable.ic_program_bat, "yazi" to R.drawable.ic_program_yazi, "rclone" to R.drawable.ic_program_rclone,
    "proton-drive" to R.drawable.ic_program_protondrive,
    "caffeinate" to R.drawable.ic_program_caffeinate, "sleep" to R.drawable.ic_program_sleep,
)

/**
 * The logo for a pane: the agent's own ID first, then the names of its process. A version at the
 * end of a name is ignored, so `python3.12` gets the Python logo.
 */
@DrawableRes
fun programIcon(app: String?, process: ProcessInfo?): Int? {
    val names = listOfNotNull(app, process?.label, process?.argv0?.removePrefix("-")?.substringAfterLast('/'), process?.name)
    for (name in names.map { it.lowercase() }) {
        programIcons[name]?.let { return it }
        programIcons[name.trimEnd { it.isDigit() || it == '.' }]?.let { return it }
    }
    return null
}

fun shortPath(path: String?, home: String?): String? {
    if (path.isNullOrBlank()) return null
    val inHome = home != null && home.length > 1 && (path == home || path.startsWith("$home/"))
    val withHome = if (inHome) "~" + path.removePrefix(home.orEmpty()) else path
    val parts = withHome.split('/').filter { it.isNotEmpty() }
    return if (parts.size <= 3) withHome else (if (withHome.startsWith("~")) "~/…/" else "/…/") + parts.takeLast(2).joinToString("/")
}

fun waitingText(r: Resources, record: ProgramRecord): String =
    record.msg?.takeIf { it.isNotBlank() } ?: when (record.kind) {
        "permission" -> r.getString(R.string.waiting_permission)
        "question" -> r.getString(R.string.waiting_question)
        "auth" -> r.getString(R.string.waiting_auth)
        else -> r.getString(R.string.waiting_generic)
    }

fun problemText(
    r: Resources,
    problem: Problem,
    host: Host,
    viaTailscaleApp: Boolean = false,
): String = when (problem) {
    is Problem.Unreachable -> r.getString(
        when {
            !host.tailnet -> R.string.problem_unreachable
            viaTailscaleApp -> R.string.problem_unreachable_tailscale_app
            else -> R.string.problem_unreachable_tailnet
        },
    )
    is Problem.Tls -> r.getString(R.string.problem_tls)
    is Problem.Refused -> r.getString(if (host.tailnet) R.string.problem_refused_tailnet else R.string.problem_refused)
    is Problem.NotRex -> r.getString(R.string.problem_not_rex)
    is Problem.Incompatible -> when {
        problem.reason.endsWith("update the server") -> r.getString(R.string.problem_update_rex)
        problem.reason.endsWith("update the client") -> r.getString(R.string.problem_update_rax)
        else -> problem.reason
    }
    is Problem.Closed -> r.getString(R.string.problem_closed)
    is Problem.Ssh -> sshProblemText(r, problem, host, viaTailscaleApp)
}

/** What went wrong on the way to Rex through SSH, naming the computer or the jump host that failed. */
private fun sshProblemText(r: Resources, problem: Problem.Ssh, host: Host, viaTailscaleApp: Boolean): String {
    val computer = (RexEndpoint.parse(host.address, host.tailnet) as? RexEndpoint.Companion.Parsed.Ok)?.endpoint?.ssh
    val jump = host.sshJump?.let(RexEndpoint::parseSshTarget)
    val failed = (if (problem.jump) jump else computer)
    val name = failed?.host ?: r.getString(R.string.problem_ssh_this_computer)
    val signIn = (if (problem.jump) host.sshJumpSignIn else null) ?: host.sshSignIn
    // The first computer Rax dials is reached through the node, which says better why it failed.
    val first = problem.jump || jump == null
    val detail = problem.detail.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }?.take(DETAIL_MAX)
    val lost = problem.reason == SshFailure.Reason.NoName || problem.reason == SshFailure.Reason.TimedOut ||
        problem.reason == SshFailure.Reason.Unreachable
    if (lost && host.tailnet && first) {
        return r.getString(if (viaTailscaleApp) R.string.problem_unreachable_tailscale_app else R.string.problem_unreachable_tailnet)
    }
    return when (problem.reason) {
        SshFailure.Reason.NoName -> r.getString(R.string.problem_ssh_no_name, name)
        SshFailure.Reason.Refused -> r.getString(R.string.problem_ssh_refused, name, failed?.port ?: RexEndpoint.SSH_PORT)
        SshFailure.Reason.TimedOut -> r.getString(R.string.problem_ssh_timed_out, name)
        SshFailure.Reason.Unreachable -> r.getString(R.string.problem_ssh_unreachable, name)
        SshFailure.Reason.SignIn -> r.getString(
            when (signIn) {
                SshSignIn.PhoneKey -> R.string.problem_ssh_phone_key
                SshSignIn.OwnKey -> R.string.problem_ssh_own_key
                SshSignIn.Password -> R.string.problem_ssh_password
            },
            name,
        )
        SshFailure.Reason.Method -> r.getString(
            if (signIn == SshSignIn.Password) R.string.problem_ssh_method_password else R.string.problem_ssh_method_key,
            name,
        )
        SshFailure.Reason.Interactive -> r.getString(R.string.problem_ssh_interactive, name)
        SshFailure.Reason.HostKeyChanged -> r.getString(if (problem.jump) R.string.link_needs_jump_host_key else R.string.link_needs_host_key)
        SshFailure.Reason.Forward -> {
            val via = jump?.host ?: name
            val to = computer?.host ?: r.getString(R.string.problem_ssh_this_computer)
            if (detail == null) r.getString(R.string.problem_ssh_forward, via, to) else r.getString(R.string.problem_ssh_forward_why, via, to, detail)
        }
        SshFailure.Reason.Blocked -> r.getString(R.string.problem_ssh_blocked, jump?.host ?: name)
        SshFailure.Reason.NoRex -> r.getString(R.string.problem_ssh_no_rex)
        SshFailure.Reason.RexFailed ->
            if (detail == null) r.getString(R.string.problem_ssh_rex_failed) else r.getString(R.string.problem_ssh_rex_failed_why, detail)
        SshFailure.Reason.Other ->
            if (detail == null) r.getString(R.string.problem_ssh_failed) else r.getString(R.string.problem_ssh_failed_why, detail)
    }
}

/** The longest detail from the computer that a problem line shows. */
private const val DETAIL_MAX = 160

/**
 * The row for one tab: what it is called, what it runs, and whether it waits for the user. It
 * describes [pane] when given, else the pane that waits, else the tab's main pane.
 */
fun tabRow(
    r: Resources,
    hostId: String,
    sessionId: String,
    sessionName: String,
    window: WindowView,
    index: Int,
    blocks: Map<String, BlockFacts>,
    pane: String? = null,
): TabRow? {
    val windowId = window.id ?: return null
    val panes = window.blocks.filter { it.isTerminal }.mapNotNull { it.id }
    val waitingPane = panes.firstOrNull { blocks[it]?.waiting != null }
    val paneId = pane ?: waitingPane ?: window.primaryBlockId
    val facts = paneId?.let { blocks[it] }
    val program = facts?.programName
    val kind = programKind(program, facts)
    val customLabel = window.label?.takeIf { it.isNotBlank() && !defaultWindowLabel.matches(it) }
    val app = facts?.status?.values?.firstNotNullOfOrNull { it.effectiveApp ?: it.app }
    val agentName = app?.let(::appName)
    val title = customLabel
        ?: (if (kind != ProgramKind.Shell) facts?.title?.takeIf { it.isNotBlank() } else null)
        ?: agentName
        ?: program
        ?: r.getString(R.string.tab_fallback, index + 1)
    val where = shortPath(facts?.cwd, facts?.process?.home)
    val waiting = facts?.waiting
    val working = facts?.working
    val detail = when {
        waiting != null -> waitingText(r, waiting)
        working != null -> working.msg?.takeIf { it.isNotBlank() } ?: r.getString(R.string.status_working)
        program != null && program != title && where != null -> r.getString(R.string.program_in, program, where)
        where != null -> where
        else -> program?.takeIf { it != title }
    }
    return TabRow(
        hostId = hostId,
        sessionId = sessionId,
        sessionName = sessionName,
        tabId = windowId,
        paneId = paneId,
        title = title,
        detail = detail,
        program = kind,
        programName = agentName ?: program ?: title,
        icon = programIcon(app, facts?.process?.foreground ?: facts?.process?.child),
        waiting = waiting != null,
        waitingSince = waiting?.updatedAt?.let { runCatching { OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull() },
    )
}

private fun linkOf(r: Resources, host: Host, state: HostState?, access: Access): Link {
    val problem = when (val l = state?.link) {
        null, RexClient.State.Stopped, is RexClient.State.Connected -> null
        // The first attempt, or one the user or the app just asked for, shows as connecting. Later
        // attempts keep what the attempt before showed.
        is RexClient.State.Connecting -> l.lastProblem?.takeIf { l.attempt > 0 && shows(it, l.failingMs) }
        is RexClient.State.Down -> l.problem.takeIf { l.retryInMs == null || shows(it, l.failingMs) }
    } ?: return Link.Connecting
    // Rax connects again by itself once the phone has a network.
    if (!access.online && problem.isNetwork) {
        return Link.Offline(r.getString(R.string.problem_phone_offline), retryable = false)
    }
    if (problem is Problem.Ssh && problem.reason == SshFailure.Reason.HostKeyChanged) {
        return Link.Blocked(if (problem.jump) Need.JumpHostKey else Need.HostKey)
    }
    return Link.Offline(problemText(r, problem, host, access.tailscaleApp))
}

/**
 * On a phone, a dropped connection or a failed attempt often passes within a few seconds, and the
 * next attempts follow soon, so such a problem shows only once it lasts [SHOW_PROBLEM_MS].
 */
private fun shows(problem: Problem, failingMs: Long): Boolean = failingMs >= SHOW_PROBLEM_MS || !problem.isNetwork

/** Whether the network caused [this], so that it can pass by itself. */
private val Problem.isNetwork: Boolean
    get() = this is Problem.Unreachable || this is Problem.Closed || (this is Problem.Ssh && reason.network)

private const val SHOW_PROBLEM_MS = 3_000L

/** Whether Rax can talk to [host] now, and if not, why. */
fun hostLink(r: Resources, host: Host, state: HostState?, access: Access): Link {
    if (state?.link is RexClient.State.Connected && state.ready) return Link.Online(host.tailnet)
    val endpoint = when (val parsed = RexEndpoint.parse(host.address, host.tailnet)) {
        is RexEndpoint.Companion.Parsed.Ok -> parsed.endpoint
        is RexEndpoint.Companion.Parsed.Invalid -> return Link.Offline(addressProblem(r, parsed.reason), retryable = false)
    }
    return when {
        host.tailnet && access.tailscaleApp -> linkOf(r, host, state, access)
        host.tailnet -> when (val tailnet = access.tailnet) {
            is TailnetStatus.NeedsLogin -> Link.Blocked(Need.TailscaleSignIn)
            TailnetStatus.NeedsApproval -> Link.Offline(r.getString(R.string.problem_tailnet_approval), retryable = false)
            is TailnetStatus.Error ->
                if (tailnet.loggingRequired) Link.Offline(r.getString(R.string.problem_tailnet_logging), retryable = false)
                else Link.Offline(r.getString(R.string.problem_tailnet_failed))
            TailnetStatus.Stopped, TailnetStatus.Starting -> Link.Connecting
            is TailnetStatus.Running -> linkOf(r, host, state, access)
        }
        // A name that was not looked up yet shows as connecting until the lookup tells.
        !access.localNetwork && host.firstHop(endpoint).let { h -> LocalNetwork.covers(h) ?: access.localNames[h] ?: false } ->
            Link.Blocked(Need.LocalNetwork)
        else -> linkOf(r, host, state, access)
    }
}

/** Why Rax cannot use an address, in the user's words. */
fun addressProblem(r: Resources, reason: RexEndpoint.Companion.Reason): String = r.getString(
    when (reason) {
        RexEndpoint.Companion.Reason.Empty, RexEndpoint.Companion.Reason.BadAddress -> R.string.host_invalid_address
        RexEndpoint.Companion.Reason.BadScheme -> R.string.host_invalid_scheme
        RexEndpoint.Companion.Reason.ShortTailnetName -> R.string.host_invalid_short_tailnet
        RexEndpoint.Companion.Reason.SshNoUser -> R.string.host_invalid_ssh_user
    },
)

/**
 * Home for [hosts]. A host lists its sessions only while it is online, because what Rax knows from
 * before a drop can be out of date.
 */
fun buildHome(r: Resources, hosts: List<Host>, states: Map<String, HostState>, access: Access): HomeState {
    val cards = hosts.map { host ->
        val state = states[host.id]
        // Home waits for the first load, so rows do not change one by one as their facts arrive.
        val link = hostLink(r, host, state, access).let { if (it is Link.Online && state?.loaded != true) Link.Connecting else it }
        val sessions = if (link !is Link.Online) emptyList() else state?.sessions.orEmpty().map { s ->
            val name = s.info.label
            SessionGroup(
                id = s.info.id,
                name = name,
                tabs = s.view?.tabs.orEmpty().mapIndexedNotNull { i, w -> tabRow(r, host.id, s.info.id, name, w, i, state!!.blocks) },
            )
        }
        HostCard(host, link, sessions)
    }
    // With a single session on screen, its waiting tabs already stand out in its own list.
    val waiting = if (cards.sumOf { it.sessions.size } < 2) emptyList()
    else cards.flatMap { c -> c.sessions.flatMap { it.tabs } }.filter { it.waiting }.sortedByDescending { it.waitingSince ?: Long.MIN_VALUE }
    return HomeState(cards, waiting)
}
