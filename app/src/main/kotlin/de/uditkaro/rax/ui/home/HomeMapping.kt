package de.uditkaro.rax.ui.home

import android.content.res.Resources
import androidx.annotation.DrawableRes
import de.uditkaro.rax.R
import de.uditkaro.rax.connection.LocalNetwork
import de.uditkaro.rax.data.Host
import de.uditkaro.rax.data.SshSignIn
import de.uditkaro.rax.rex.Attach
import de.uditkaro.rax.rex.BlockFacts
import de.uditkaro.rax.rex.HostState
import de.uditkaro.rax.rex.ProcessInfo
import de.uditkaro.rax.rex.ProcessReport
import de.uditkaro.rax.rex.Problem
import de.uditkaro.rax.rex.ProgramRecord
import de.uditkaro.rax.rex.RexClient
import de.uditkaro.rax.rex.RexEndpoint
import de.uditkaro.rax.rex.SessionState
import de.uditkaro.rax.rex.SshFailure
import de.uditkaro.rax.rex.WindowView
import de.uditkaro.rax.tailnet.TailnetStatus
import de.uditkaro.rax.ui.components.PaneTile
import de.uditkaro.rax.ui.components.ProgramKind
import java.time.OffsetDateTime

private val shells = setOf("zsh", "bash", "fish", "sh", "dash", "ksh", "tcsh", "csh", "nu", "pwsh", "xonsh", "elvish", "login")
private val editors = setOf("nvim", "vim", "vi", "nano", "emacs", "hx", "helix", "micro", "kak", "kakoune", "joe", "mg")
private val agents = setOf(
    "claude", "claude-code", "codex", "gemini", "aider", "opencode", "amp", "goose", "crush", "pi",
    "cursor-agent", "copilot", "qwen", "kiro", "kiro-cli", "droid", "auggie",
)
private val defaultWindowLabel = Regex("^Window [0-9a-f]{8}$")

/** The ID of the agent that reports from the pane, if one does. */
private val BlockFacts.app: String?
    get() = status.values.firstNotNullOfOrNull { it.effectiveApp ?: it.app }

fun programKind(name: String?, facts: BlockFacts?): ProgramKind {
    val app = facts?.app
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

/** Logos by the name a program runs as. A name with a version at the end also matches, so `python3.12` gets Python's. */
private val programIcons: Map<String, Int> = buildMap {
    fun logo(@DrawableRes icon: Int, vararg names: String) = names.forEach { put(it, icon) }

    // Agents and AI tools
    logo(R.drawable.ic_program_claude, "claude", "claude-code", "claude code")
    logo(R.drawable.ic_program_openai, "codex")
    logo(R.drawable.ic_program_googlegemini, "gemini")
    logo(R.drawable.ic_program_githubcopilot, "copilot")
    logo(R.drawable.ic_program_cursor, "cursor", "cursor-agent", "agent")
    logo(R.drawable.ic_program_opencode, "opencode")
    logo(R.drawable.ic_program_amp, "amp")
    logo(R.drawable.ic_program_goose, "goose")
    logo(R.drawable.ic_program_crush, "crush")
    logo(R.drawable.ic_program_droid, "droid")
    logo(R.drawable.ic_program_devin, "devin")
    logo(R.drawable.ic_program_junie, "junie")
    logo(R.drawable.ic_program_kimi, "kimi")
    logo(R.drawable.ic_program_hermesagent, "hermes")
    logo(R.drawable.ic_program_openclaw, "openclaw")
    logo(R.drawable.ic_program_mastra, "mastra", "mastracode")
    logo(R.drawable.ic_program_grok, "grok", "grok-build")
    logo(R.drawable.ic_program_kiro, "kiro", "kiro-cli")
    logo(R.drawable.ic_program_antigravity, "antigravity", "agy")
    logo(R.drawable.ic_program_mistralai, "vibe", "vibe cli", "vibe-rs")
    logo(R.drawable.ic_program_poolside, "pool")
    logo(R.drawable.ic_program_pi, "pi")
    logo(R.drawable.ic_program_omp, "omp")
    logo(R.drawable.ic_program_meta, "muse")
    logo(R.drawable.ic_program_prime_agent, "prime-agent")
    logo(R.drawable.ic_program_ibm_bob, "bob")
    logo(R.drawable.ic_program_omnigent, "omnigent")
    logo(R.drawable.ic_program_aside, "aside")
    logo(R.drawable.ic_program_sofka, "sofka")
    logo(R.drawable.ic_program_maki, "maki")
    logo(R.drawable.ic_program_vakna, "vakna")
    logo(R.drawable.ic_program_opscope, "opscope")
    logo(R.drawable.ic_program_minimal, "min", "mip")
    logo(R.drawable.ic_program_foundation_models, "fm")
    logo(R.drawable.ic_program_tessl, "tessl")
    logo(R.drawable.ic_program_cua, "cua", "lume")
    logo(R.drawable.ic_program_e2b, "e2b")
    logo(R.drawable.ic_program_daytona, "daytona", "daytona-v0")
    logo(R.drawable.ic_program_qwen, "qwen")
    logo(R.drawable.ic_program_cline, "cline")
    logo(R.drawable.ic_program_windsurf, "windsurf")
    logo(R.drawable.ic_program_llamacpp, "llama", "llama-cli", "llama-server", "llama-cpp")
    logo(R.drawable.ic_program_huggingface, "hf", "huggingface-cli")
    logo(R.drawable.ic_program_ollama, "ollama")

    // Editors
    logo(R.drawable.ic_program_neovim, "nvim", "neovim")
    logo(R.drawable.ic_program_vim, "vim", "vi")
    logo(R.drawable.ic_program_gnuemacs, "emacs", "emacsclient")
    logo(R.drawable.ic_program_helix, "hx", "helix")
    logo(R.drawable.ic_program_microeditor, "micro")
    logo(R.drawable.ic_program_kakoune, "kak", "kakoune")
    logo(R.drawable.ic_program_sublimetext, "subl", "sublime")
    logo(R.drawable.ic_program_nano, "nano")

    // Version control
    logo(R.drawable.ic_program_git, "git")
    logo(R.drawable.ic_program_github, "gh")
    logo(R.drawable.ic_program_gitlab, "gitlab", "glab", "glab-tui", "duo")
    logo(R.drawable.ic_program_jj, "jj", "jjui")
    logo(R.drawable.ic_program_git_changes, "lazygit", "gitui", "tuicr")
    logo(R.drawable.ic_program_gitbutler, "but")
    logo(R.drawable.ic_program_hunk, "hunk")

    // Containers, clouds and services
    logo(R.drawable.ic_program_docker, "docker", "docker-compose", "sbx")
    logo(R.drawable.ic_program_container, "lazydocker")
    logo(R.drawable.ic_program_apple, "container")
    logo(R.drawable.ic_program_podman, "podman")
    logo(R.drawable.ic_program_orbstack, "orbstack", "orb", "orbctl")
    logo(R.drawable.ic_program_tart, "tart")
    logo(R.drawable.ic_program_kubernetes, "kubectl", "kubectx", "kubens")
    logo(R.drawable.ic_program_k9s, "k9s")
    logo(R.drawable.ic_program_tilt, "tilt")
    logo(R.drawable.ic_program_helm, "helm")
    logo(R.drawable.ic_program_terraform, "terraform")
    logo(R.drawable.ic_program_packer, "packer")
    logo(R.drawable.ic_program_vault, "vault")
    logo(R.drawable.ic_program_consul, "consul")
    logo(R.drawable.ic_program_nomad, "nomad")
    logo(R.drawable.ic_program_vagrant, "vagrant")
    logo(R.drawable.ic_program_boundary, "boundary")
    logo(R.drawable.ic_program_waypoint, "waypoint")
    logo(R.drawable.ic_program_ansible, "ansible", "ansible-playbook")
    logo(R.drawable.ic_program_pulumi, "pulumi")
    logo(R.drawable.ic_program_azure, "az")
    logo(R.drawable.ic_program_cloudflare, "wrangler", "cloudflared")
    logo(R.drawable.ic_program_vercel, "vercel", "vc")
    logo(R.drawable.ic_program_netlify, "netlify", "netlify-cli")
    logo(R.drawable.ic_program_heroku, "heroku")
    logo(R.drawable.ic_program_railway, "railway")
    logo(R.drawable.ic_program_render, "render")
    logo(R.drawable.ic_program_modal, "modal")
    logo(R.drawable.ic_program_coder, "coder")
    logo(R.drawable.ic_program_depot, "depot")
    logo(R.drawable.ic_program_porter, "porter")
    logo(R.drawable.ic_program_buildpacks, "pack")
    logo(R.drawable.ic_program_oxide, "oxide")
    logo(R.drawable.ic_program_planetscale, "planetscale", "pscale")
    logo(R.drawable.ic_program_shopify, "shopify")
    logo(R.drawable.ic_program_stripe, "stripe")
    logo(R.drawable.ic_program_sanity, "sanity")
    logo(R.drawable.ic_program_snowflake, "snowflake", "snow", "snowsql")
    logo(R.drawable.ic_program_datadog, "datadog", "datadog-ci", "datadog-agent", "pup")
    logo(R.drawable.ic_program_tailscale, "tailscale")
    logo(R.drawable.ic_program_buildkite, "buildkite", "buildkite-agent", "bk")
    logo(R.drawable.ic_program_notion, "notion", "ntn")
    logo(R.drawable.ic_program_homey, "homey")
    logo(R.drawable.ic_program_protonpass, "pass-cli")
    logo(R.drawable.ic_program_protondrive, "proton-drive")

    // Package managers and toolchains
    logo(R.drawable.ic_program_nixos, "nix", "nix-shell", "nix-build", "nix-env", "nix-store", "nh", "nom", "nixos-rebuild")
    logo(R.drawable.ic_program_homebrew, "brew")
    logo(R.drawable.ic_program_mise, "mise")
    logo(R.drawable.ic_program_pixi, "pixi")
    logo(R.drawable.ic_program_proto, "proto")
    logo(R.drawable.ic_program_moonrepo, "moon")
    logo(R.drawable.ic_program_mole, "mole", "mo")

    // Languages and build tools
    logo(R.drawable.ic_program_python, "python", "ipython", "pip")
    logo(R.drawable.ic_program_uv, "uv", "uvx")
    logo(R.drawable.ic_program_pytest, "pytest")
    logo(R.drawable.ic_program_jupyter, "jupyter", "jupyter-lab", "jupyter-console", "jupyter-notebook", "jupyter-qtconsole")
    logo(R.drawable.ic_program_nodedotjs, "node")
    logo(R.drawable.ic_program_npm, "npm", "npx")
    logo(R.drawable.ic_program_pnpm, "pnpm")
    logo(R.drawable.ic_program_yarn, "yarn")
    logo(R.drawable.ic_program_bun, "bun", "bunx")
    logo(R.drawable.ic_program_deno, "deno")
    logo(R.drawable.ic_program_typescript, "tsc")
    logo(R.drawable.ic_program_vite, "vite")
    logo(R.drawable.ic_program_vite_plus, "vp")
    logo(R.drawable.ic_program_vitest, "vitest")
    logo(R.drawable.ic_program_jest, "jest")
    logo(R.drawable.ic_program_turborepo, "turborepo", "turbo")
    logo(R.drawable.ic_program_expo, "expo")
    logo(R.drawable.ic_program_rust, "cargo", "rustc", "rustup")
    logo(R.drawable.ic_program_go, "go")
    logo(R.drawable.ic_program_swift, "swift")
    logo(R.drawable.ic_program_xcode, "xcode", "xcodebuild", "xcbuild")
    logo(R.drawable.ic_program_zig, "zig", "maker")
    logo(R.drawable.ic_program_ruby, "ruby", "irb", "bundle")
    logo(R.drawable.ic_program_php, "php")
    logo(R.drawable.ic_program_elixir, "elixir", "elixirc", "iex", "mix")
    logo(R.drawable.ic_program_crystal, "crystal", "shards")
    logo(R.drawable.ic_program_dart, "dart", "pub")
    logo(R.drawable.ic_program_flutter, "flutter", "fvm")
    logo(R.drawable.ic_program_julia, "julia")
    logo(R.drawable.ic_program_lua, "lua", "luajit")
    logo(R.drawable.ic_program_kotlin, "kotlin", "kotlinc", "kotlinc-jvm", "kotlinc-native", "kotlin-lsp")
    logo(R.drawable.ic_program_gradle, "gradle", "gradlew")
    logo(R.drawable.ic_program_android, "android", "adb", "emulator", "sdkmanager", "avdmanager")
    logo(R.drawable.ic_program_dotnet, "dotnet")
    logo(R.drawable.ic_program_bazel, "bazel", "bazelisk")
    logo(R.drawable.ic_program_buck2, "buck", "buck2")
    logo(R.drawable.ic_program_cmake, "cmake")
    logo(R.drawable.ic_program_llvm, "clang", "clang++", "clang-cpp", "clang-cl", "clangd", "lldb")
    logo(R.drawable.ic_program_gnu, "gcc", "g++", "cpp", "make", "gmake", "configure", "libtool", "gdb")
    logo(R.drawable.ic_program_typst, "typst")
    logo(R.drawable.ic_program_nanoc, "nanoc")
    logo(R.drawable.ic_program_task, "task")
    logo(R.drawable.ic_program_caddy, "caddy")
    logo(R.drawable.ic_program_d2, "d2")
    logo(R.drawable.ic_program_nextflow, "nextflow")
    logo(R.drawable.ic_program_unrealengine, "unrealeditor", "ue4editor", "unrealbuildtool", "ue4")

    // Databases
    logo(R.drawable.ic_program_postgresql, "psql", "postgres")
    logo(R.drawable.ic_program_mysql, "mysql")
    logo(R.drawable.ic_program_mongodb, "mongosh", "mongod")
    logo(R.drawable.ic_program_redis, "redis", "redis-cli", "redis-server")
    logo(R.drawable.ic_program_sqlite, "sqlite")
    logo(R.drawable.ic_program_duckdb, "duckdb")
    logo(R.drawable.ic_program_sail, "sail")
    logo(R.drawable.ic_program_dbcli, "pgcli", "mycli", "litecli", "mssql-cli", "iredis", "athenacli", "vcli")

    // Other tools
    logo(R.drawable.ic_program_nginx, "nginx")
    logo(R.drawable.ic_program_curl, "curl")
    logo(R.drawable.ic_program_htop, "htop")
    logo(R.drawable.ic_program_btop, "btop")
    logo(R.drawable.ic_program_top, "top", "btm", "gtop", "gotop")
    logo(R.drawable.ic_program_tmux, "tmux")
    logo(R.drawable.ic_program_log, "tail", "head", "pv", "lnav")
    logo(R.drawable.ic_program_manual, "man")
    logo(R.drawable.ic_program_bat, "bat")
    logo(R.drawable.ic_program_fx, "fx")
    logo(R.drawable.ic_program_charm, "charm", "glow", "vhs", "gum")
    logo(R.drawable.ic_program_yazi, "yazi")
    logo(R.drawable.ic_program_rclone, "rclone")
    logo(R.drawable.ic_program_ladybird, "ladybird", "ladybird.py")
    logo(R.drawable.ic_program_rex, "rex")
    logo(R.drawable.ic_program_caffeinate, "caffeinate")
    logo(R.drawable.ic_program_sleep, "sleep")
}

/** Logos for programs that run as a script in an interpreter or from inside an app, by the end of that path. */
private val programPaths = listOf(
    "pi-coding-agent/dist/cli.js" to R.drawable.ic_program_pi,
    "pi-coding-agent/dist/bundle/cli.js" to R.drawable.ic_program_pi,
    "copilot/npm-loader.js" to R.drawable.ic_program_githubcopilot,
    "vibe/_bin/vibe-rs" to R.drawable.ic_program_mistralai,
    "delta.app/contents/macos/delta" to R.drawable.ic_program_delta,
    "delta trunk.app/contents/macos/delta" to R.drawable.ic_program_delta,
    "delta.app/bin/delta" to R.drawable.ic_program_delta,
    "delta-trunk.app/bin/delta-trunk" to R.drawable.ic_program_delta,
)

/**
 * The logo for a pane: the agent's own ID first, then the foreground process, then the processes
 * that started it, up to the shell the command was typed in. `git log` runs its pager as the
 * foreground process, so the logo comes from git, the process that started the pager.
 */
@DrawableRes
fun programIcon(app: String?, process: ProcessReport?): Int? {
    app?.let(::iconForName)?.let { return it }
    val foreground = process?.foreground ?: return process?.child?.let(::iconFor)
    iconFor(foreground)?.let { return it }
    for (ancestor in process.ancestors) {
        if (ancestor.isShell) break
        iconFor(ancestor)?.let { return it }
    }
    return null
}

@DrawableRes
private fun iconFor(process: ProcessInfo): Int? {
    val paths = listOfNotNull(process.script, process.path).map { it.lowercase() }
    programPaths.firstOrNull { (end, _) -> paths.any { it.endsWith("/$end") } }?.let { return it.second }
    return listOfNotNull(process.label, process.argv0?.removePrefix("-")?.substringAfterLast('/'), process.name)
        .firstNotNullOfOrNull(::iconForName)
}

@DrawableRes
private fun iconForName(name: String): Int? {
    val n = name.lowercase()
    return programIcons[n] ?: programIcons[n.trimEnd { it.isDigit() || it == '.' }]
}

private val ProcessInfo.isShell: Boolean
    get() = (argv0?.removePrefix("-")?.substringAfterLast('/') ?: name)?.lowercase() in shells || name?.lowercase() in shells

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
    val detail = problem.detail.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
        ?.let { if (it.length > DETAIL_MAX) it.take(DETAIL_MAX - 1).trimEnd() + "…" else it }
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
                SshSignIn.PhoneKey, SshSignIn.OwnKey -> R.string.problem_ssh_key
                SshSignIn.Password -> R.string.problem_ssh_password
            },
            name,
        )
        SshFailure.Reason.NoSecret -> r.getString(
            if (signIn == SshSignIn.Password) R.string.problem_ssh_no_password else R.string.problem_ssh_no_key,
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

/** The longest detail from the computer that a problem line shows, so that a long error stays a few lines tall. */
private const val DETAIL_MAX = 160

/** The tile of [pane], which has [facts]. */
fun paneTile(pane: String?, facts: BlockFacts?): PaneTile {
    val program = facts?.programName
    val app = facts?.app
    return PaneTile(pane, programKind(program, facts), app?.let(::appName) ?: program.orEmpty(), programIcon(app, facts?.process))
}

/** The first pane of [window] whose program waits for the user, or null. */
fun waitingPane(window: WindowView, blocks: Map<String, BlockFacts>): String? =
    window.blocks.filter { it.isTerminal }.mapNotNull { it.id }.firstOrNull { blocks[it]?.waiting != null }

/** The pane that opening [window] shows: the pane that waits, else the tab's main pane. */
fun tabPane(window: WindowView, blocks: Map<String, BlockFacts>): String? =
    waitingPane(window, blocks) ?: window.primaryBlockId

/**
 * The row for one tab: what it is called, what it runs, and whether it waits for the user. It
 * describes [pane] when given, else the pane that [tabPane] picks.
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
    val paneId = pane ?: tabPane(window, blocks)
    val facts = paneId?.let { blocks[it] }
    val program = facts?.programName
    val tile = paneTile(paneId, facts)
    val customLabel = window.label?.takeIf { it.isNotBlank() && !defaultWindowLabel.matches(it) }
    val agentName = facts?.app?.let(::appName)
    val title = customLabel
        ?: (if (tile.kind != ProgramKind.Shell) facts?.title?.takeIf { it.isNotBlank() } else null)
        ?: agentName
        ?: program
        ?: r.getString(R.string.tab_fallback, index + 1)
    val where = shortPath(facts?.cwd, facts?.process?.home)
    val waiting = facts?.waiting
    val working = facts?.working
    val runs = when {
        program != null && program != title && where != null -> r.getString(R.string.program_in, program, where)
        where != null -> where
        else -> program?.takeIf { it != title }
    }
    val detail = when {
        waiting != null -> waitingText(r, waiting)
        // The row's dots say that the program works, so the line keeps what it runs unless the program says more.
        working != null -> working.msg?.takeIf { it.isNotBlank() } ?: runs
        else -> runs
    }
    return TabRow(
        hostId = hostId,
        sessionId = sessionId,
        sessionName = sessionName,
        tabId = windowId,
        paneId = paneId,
        title = title,
        detail = detail,
        runs = runs,
        tile = tile,
        behind = window.blocks.filter { it.isTerminal && it.id != null && it.id != paneId }.map { paneTile(it.id, blocks[it.id]) },
        waiting = waiting != null,
        waitingSince = waiting?.updatedAt?.let { runCatching { OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull() },
        working = waiting == null && working != null,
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
    // Without a key or password to sign in with, trying again changes nothing until the user enters one.
    val noSecret = problem is Problem.Ssh && problem.reason == SshFailure.Reason.NoSecret
    return Link.Offline(problemText(r, problem, host, access.tailscaleApp), retryable = !noSecret)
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
 * The card of [host]. A host that was online keeps its last sessions while it connects again, as after a drop
 * or after Rax was in the background, so its rows stay in place. They go once the host shows a problem,
 * because a list from before it can be far out of date.
 */
private fun hostCard(r: Resources, host: Host, state: HostState?, access: Access): HostCard {
    val loaded = state?.loaded == true
    // Home waits for the first load, so rows do not change one by one as their facts arrive.
    val link = hostLink(r, host, state, access).let { if (it is Link.Online && !loaded) Link.Connecting else it }
    val listed = loaded && (link is Link.Online || link == Link.Connecting)
    val sessions = if (state == null || !listed) emptyList() else state.sessions.map { sessionGroup(r, host.id, it, state.blocks) }
    return HostCard(host, link, sessions, listed)
}

private fun sessionGroup(r: Resources, hostId: String, session: SessionState, blocks: Map<String, BlockFacts>): SessionGroup {
    val name = session.info.label
    val view = session.view
    return SessionGroup(
        hostId = hostId,
        id = session.info.id,
        name = name,
        tabs = view?.tabs.orEmpty().mapIndexedNotNull { i, w -> tabRow(r, hostId, session.info.id, name, w, i, blocks) },
        tabsStatus = when {
            view != null -> TabsStatus.Loaded
            session.attach == Attach.Failed -> TabsStatus.Failed
            else -> TabsStatus.Loading
        },
    )
}

/**
 * Builds Home as the hosts and their states change. A host's card is built again only when the host, its
 * state or [Access] changed, so an event from one host does not map the tabs of every host.
 */
class HomeBuilder(private val r: Resources) {
    private class Built(val host: Host, val state: HostState?, val access: Access, val card: HostCard)

    // Builds run on the main thread for the first frame and on a background thread after it.
    @Volatile private var built = emptyMap<String, Built>()

    fun build(hosts: List<Host>, states: Map<String, HostState>, access: Access): HomeState {
        val before = built
        val now = HashMap<String, Built>(hosts.size)
        val cards = hosts.map { host ->
            val state = states[host.id]
            // RexHost publishes a new state object for each change, so an unchanged state is the same object.
            val card = before[host.id]?.takeIf { it.state === state && it.host == host && it.access == access }?.card
                ?: hostCard(r, host, state, access)
            now[host.id] = Built(host, state, access, card)
            card
        }
        built = now
        // With a single session on screen, its waiting tabs already stand out in its own list, or in its
        // header while it is folded.
        val waiting = if (cards.sumOf { it.sessions.size } < 2) emptyList()
        else cards.flatMap { c -> c.sessions.flatMap { it.tabs } }.filter { it.waiting }.sortedByDescending { it.waitingSince ?: Long.MIN_VALUE }
        return HomeState(cards, waiting)
    }
}
