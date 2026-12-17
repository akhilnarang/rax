package de.uditkaro.rax

import android.app.Application
import de.uditkaro.rax.connection.AlertService
import de.uditkaro.rax.connection.Alerts
import de.uditkaro.rax.connection.Connections
import de.uditkaro.rax.connection.LocalNetwork
import de.uditkaro.rax.connection.NotificationAccess
import de.uditkaro.rax.connection.TailnetKeeper
import de.uditkaro.rax.data.Host
import de.uditkaro.rax.data.HostStore
import de.uditkaro.rax.data.PermissionStore
import de.uditkaro.rax.data.PhoneKey
import de.uditkaro.rax.data.Settings
import de.uditkaro.rax.data.SettingsStore
import de.uditkaro.rax.data.SshKey
import de.uditkaro.rax.data.SshSignIn
import de.uditkaro.rax.data.SshStore
import de.uditkaro.rax.data.WaitStore
import de.uditkaro.rax.rex.RexEndpoint
import de.uditkaro.rax.terminal.TerminalFonts
import de.uditkaro.rax.tailnet.SshKeys
import de.uditkaro.rax.tailnet.Tailnet
import de.uditkaro.rax.tailnet.TailnetStatus
import de.uditkaro.rax.theme.ThemeCatalog
import de.uditkaro.rax.ui.browser.BrowserData
import de.uditkaro.rax.ui.home.Access
import de.uditkaro.rax.ui.terminal.Transfers
import de.uditkaro.rax.update.Updater
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

/** The app's long-lived objects, made once in [RaxApplication] and shared by every screen. */
class AppGraph(val app: Application) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * Rax's built-in Tailscale node, run by [tailnetKeeper]. It is made before anything that starts
     * a thread, because making it sets environment variables.
     */
    val tailnet: Tailnet = Tailnet.get(app)

    private val settingsStore = SettingsStore(app)

    /** Null until the first read from disk, which the splash screen waits for. */
    val settings: StateFlow<Settings?> = settingsStore.settings.stateIn(scope, SharingStarted.Eagerly, null)

    private val _themes = MutableStateFlow<ThemeCatalog?>(null)
    val themes: StateFlow<ThemeCatalog?> = _themes.asStateFlow()

    val fonts: TerminalFonts by lazy { TerminalFonts(app) }

    val hostStore = HostStore(app)

    val sshStore = SshStore(app)

    /** Names the phone at the end of its key's line in authorized_keys. */
    private val keyComment = "rax@" + deviceName(app).trim().replace(Regex("\\s+"), "-")

    /** The SSH key Rax made on this phone. */
    val phoneKey = PhoneKey(keyComment)

    /**
     * The phone's key: the one the user imported, else the one Rax made. Null until it is read, and Rax makes
     * its key the first time something asks for this.
     */
    val sshKey: StateFlow<SshKey?> = sshStore.importedKey
        .map { imported -> SshKey(imported ?: phoneKey.authorizedKey(), imported != null) }
        .flowOn(Dispatchers.IO)
        .stateIn(scope, SharingStarted.Lazily, null)

    val localNetwork = LocalNetwork(app)

    val notifications = NotificationAccess(app)

    val permissions = PermissionStore(app, scope)

    /**
     * Background alerts are on and Rax may post them, so turning notifications off in system settings
     * also stops them. Null until the settings are read from disk.
     */
    val backgroundAlerts: StateFlow<Boolean?> = combine(settings, notifications.allowed) { s, allowed ->
        s?.let { it.backgroundAlerts && allowed }
    }.stateIn(scope, SharingStarted.Eagerly, null)

    private val http = OkHttpClient.Builder()
        .dns(localNetwork.dns)
        .connectTimeout(10, TimeUnit.SECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    /** In the `github` build, finds newer previews of Rax on GitHub and installs them. */
    val updater = Updater(app, scope)

    /** Reaches computers on the tailnet through [tailnet]. */
    val tailnetHttp: OkHttpClient = tailnet.clientBuilder(http).build()

    val connections = Connections(
        app = app,
        hostStore = hostStore,
        scope = scope,
        http = http,
        tailnetHttp = tailnetHttp,
        dns = localNetwork.dns,
        sshStore = sshStore,
        phoneKey = phoneKey,
        waitStore = WaitStore(app),
        tailnetUp = tailnet.status.map { it is TailnetStatus.Running }.stateIn(scope, SharingStarted.Eagerly, false),
        tailscaleApp = settings.map { it?.tailscaleApp }.stateIn(scope, SharingStarted.Eagerly, null),
        keepInBackground = backgroundAlerts.map { it == true }.stateIn(scope, SharingStarted.Eagerly, false),
    )

    /** What the phone allows and whether it has a network, which decide whether hosts can be reached. */
    val access: StateFlow<Access> = combine(
        tailnet.status, localNetwork.granted, localNetwork.names, connections.online, settings.map { it?.tailscaleApp == true },
    ) { t, local, names, online, viaApp ->
        Access(t, local, names, online, viaApp)
    }.stateIn(
        scope, SharingStarted.Eagerly,
        Access(tailnet.status.value, localNetwork.granted.value, localNetwork.names.value, connections.online.value, settings.value?.tailscaleApp == true),
    )

    /** Runs [tailnet] while a saved host uses it and [connections] is in use, or while something holds it. */
    val tailnetKeeper = TailnetKeeper(
        scope = scope,
        hostsNeed = combine(connections.hosts, connections.inUse, settings) { hosts, inUse, s ->
            if (hosts == null || s == null) null else inUse && !s.tailscaleApp && hosts.any { it.tailnet }
        },
        start = { tailnet.start() },
        stop = { tailnet.stop() },
    )

    /** Background alerts are on and there is a host to watch; null until both are read from disk. */
    private val watching = combine(backgroundAlerts, connections.hosts) { on, hosts ->
        if (on == null || hosts == null) null else on && hosts.isNotEmpty()
    }.stateIn(scope, SharingStarted.Eagerly, null)

    private val alerts = Alerts(app, connections, backgroundAlerts, scope)

    /** Files on their way to a computer or from it, which go on after the screen that started them leaves. */
    val transfers = Transfers(app, scope)

    init {
        scope.launch(Dispatchers.IO) { _themes.value = ThemeCatalog.load(app.assets) }
        scope.launch(Dispatchers.IO) {
            // The saved font can be one that an update no longer bundles.
            val fontId = settings.filterNotNull().first().fontId
            if (!fonts.exists(fontId)) settingsStore.setFont(Settings.DEFAULT_FONT)
        }
        scope.launch { watching.filterNotNull().collect { syncAlertService() } }
        // LAN hosts that waited for the permission connect as soon as it is granted, without waiting
        // out their retry delay.
        scope.launch {
            localNetwork.granted.collect { granted -> if (granted) connections.retryLocal() }
        }
        // A removed host's browser data goes with it. Only a removal loads the WebView here, not the app's start.
        scope.launch(Dispatchers.Main) {
            var known: Set<String>? = null
            connections.hosts.filterNotNull().collect { hosts ->
                val ids = hosts.mapTo(HashSet()) { it.id }
                if (known.orEmpty().any { it !in ids }) BrowserData.forgetOtherHosts(ids)
                known = ids
            }
        }
    }

    /**
     * Starts or stops the service behind background alerts. Android lets it start only while Rax is
     * on screen, so the activity calls this too each time it opens.
     */
    fun syncAlertService() {
        when (watching.value) {
            true -> AlertService.start(app)
            false -> AlertService.stop(app)
            null -> Unit
        }
    }

    /** [syncAlertService] once the settings and hosts are read. */
    suspend fun syncAlertServiceWhenRead() {
        watching.filterNotNull().first()
        syncAlertService()
    }


    private val _signingOut = MutableStateFlow(false)

    /** A sign-out of Tailscale is under way. */
    val signingOut: StateFlow<Boolean> = _signingOut.asStateFlow()

    /**
     * Signs out of Tailscale, once at a time, without tying it to the screen that asked, because it
     * can take a while. [onFailed] runs on the main thread when Tailscale could not be told.
     */
    fun signOut(onFailed: () -> Unit) {
        if (!_signingOut.compareAndSet(expect = false, update = true)) return
        scope.launch(Dispatchers.Main) {
            try {
                tailnet.logout()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                onFailed()
            } finally {
                _signingOut.value = false
            }
        }
    }

    /**
     * [screen] shows the panes the user is looking at. While Rax is in use, alerts for other panes still
     * show. Call on the main thread.
     */
    fun panesOnScreen(screen: Any, hostId: String, blockIds: Set<String>) = alerts.panesOnScreen(screen, hostId, blockIds)

    /** [screen] shows no pane any more. Call on the main thread. */
    fun panesOffScreen(screen: Any) = alerts.panesOffScreen(screen)

    /** Reconnects [host] now, and starts the app's Tailscale node again if the host uses it and it failed. */
    fun retry(host: Host) {
        if (connections.usesNode(host)) scope.launch { tailnet.retry() }
        connections.retry(host.id)
    }

    /**
     * Makes [privateKey], which [passphrase] opens, the phone's key in place of the one Rax made. It is not
     * tied to the screen that asked, so leaving the screen cannot stop it half way.
     */
    fun importSshKey(privateKey: String, passphrase: String) {
        scope.launch {
            val line = withContext(Dispatchers.Default) { SshKeys.publicLine(privateKey, passphrase, keyComment) } ?: return@launch
            sshStore.saveImportedKey(privateKey, passphrase, line)
            retryPhoneKeyHosts()
        }
    }

    /** Goes back to the key Rax made. */
    fun removeImportedSshKey() {
        scope.launch {
            sshStore.forgetImportedKey()
            retryPhoneKeyHosts()
        }
    }

    /** Signs in again on the hosts that use the phone's key, which has changed, so one it was refused on tries the new key. */
    private fun retryPhoneKeyHosts() {
        connections.hosts.value.orEmpty()
            .filter { RexEndpoint.isSsh(it.address) && (it.sshSignIn == SshSignIn.PhoneKey || it.sshJumpSignIn == SshSignIn.PhoneKey) }
            .forEach(::retry)
    }

    /** Pull to refresh on Home: starts the Tailscale node again if it failed, and refreshes every host. */
    suspend fun refresh() {
        if (connections.hosts.value.orEmpty().any { connections.usesNode(it) }) scope.launch { tailnet.retry() }
        connections.refresh()
    }

    /** Writes a setting without tying it to the screen that asked, so leaving the screen cannot cancel it. */
    fun updateSettings(block: suspend SettingsStore.() -> Unit) {
        scope.launch { settingsStore.block() }
    }
}

/** The name the user gave this phone, or its model. */
fun deviceName(app: Application): String =
    android.provider.Settings.Global.getString(app.contentResolver, android.provider.Settings.Global.DEVICE_NAME)
        ?.takeIf { it.isNotBlank() } ?: android.os.Build.MODEL
