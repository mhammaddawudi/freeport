package io.github.mhammaddawudi.freeport.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import io.github.mhammaddawudi.freeport.WarpApp
import io.github.mhammaddawudi.freeport.R
import io.github.mhammaddawudi.freeport.core.ConnectionState
import io.github.mhammaddawudi.freeport.core.CoreLog
import io.github.mhammaddawudi.freeport.core.CoreProvider
import io.github.mhammaddawudi.freeport.core.CoreResult
import io.github.mhammaddawudi.freeport.core.Identity
import io.github.mhammaddawudi.freeport.core.LatencyProbe
import io.github.mhammaddawudi.freeport.core.AppUpdate
import io.github.mhammaddawudi.freeport.core.UpdateChecker
import io.github.mhammaddawudi.freeport.core.UpdateDownloader
import android.app.DownloadManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File
import io.github.mhammaddawudi.freeport.core.isEngaged
import io.github.mhammaddawudi.freeport.data.WarpSettings
import io.github.mhammaddawudi.freeport.data.AppLanguage
import io.github.mhammaddawudi.freeport.data.NoizeProfile
import io.github.mhammaddawudi.freeport.data.Protocol
import io.github.mhammaddawudi.freeport.core.dns.DnsScan
import io.github.mhammaddawudi.freeport.core.dns.DnsState
import io.github.mhammaddawudi.freeport.core.subs.SubsState
import io.github.mhammaddawudi.freeport.core.subs.Subscriptions
import io.github.mhammaddawudi.freeport.vpn.WarpVpnService

/** Where the iPhone export is. */
/** The floating update card. */
sealed interface UpdateUi {
    data object Hidden : UpdateUi
    data class Available(val update: AppUpdate) : UpdateUi
    data class Downloading(val update: AppUpdate, val progress: Float) : UpdateUi
    /** The apk is in Downloads at [apk]; Android's Downloads screen installs it. */
    data class Ready(val update: AppUpdate, val apk: Uri) : UpdateUi
    data class Failed(val update: AppUpdate, val message: String) : UpdateUi
}

/** Per-second throughput and session totals. */
data class TrafficUi(
    val downRate: Long = 0,
    val upRate: Long = 0,
    val downTotal: Long = 0,
    val upTotal: Long = 0,
)

class WarpViewModel(application: Application) : AndroidViewModel(application) {

    private val warp = application as WarpApp

    val state: StateFlow<ConnectionState> = warp.engine.state

    /** Each protocol's round trip on this network, or NO_ANSWER (-1). */
    val reach: StateFlow<Map<Protocol, Long>> = warp.engine.reach
    val probing: StateFlow<Boolean> = warp.engine.probing

    /** Pings the protocols when the list is opened and nothing is connected. */
    fun probeProtocols() = warp.engine.probe()
    val settings: StateFlow<WarpSettings> = warp.settings.settings
    val identity: StateFlow<Identity?> = warp.engine.identity
    val logs: StateFlow<List<CoreLog.Line>> = CoreLog.lines

    val isNativeCore: Boolean = CoreProvider.isNative
    val bridgeName: String = warp.tunBridge.name

    /**
     * Consent is only worth asking for when the session will actually raise a
     * TUN interface: a real tun2socks *and* a real core. Asking while the
     * core is the simulator produces the worst outcome — Android shows the
     * VPN key, and nothing is carried.
     */
    val needsVpnPermission: Boolean = warp.tunBridge.isAvailable && CoreProvider.isNative

    /** Proxy-only sessions never take the VPN slot, so they never ask for it. */
    val needsVpnConsent: Boolean get() = needsVpnPermission && !warp.settings.current().proxyOnly

    private val _coreVersion = MutableStateFlow<String?>(null)
    val coreVersion: StateFlow<String?> = _coreVersion.asStateFlow()

    private val _traffic = MutableStateFlow(TrafficUi())
    val traffic: StateFlow<TrafficUi> = _traffic.asStateFlow()


    /** The tunnel's round trip in ms, refreshed while connected; null otherwise. */
    private val _pingMs = MutableStateFlow<Long?>(null)
    val pingMs: StateFlow<Long?> = _pingMs.asStateFlow()

    private val updates = UpdateChecker(application)
    private val downloader = UpdateDownloader(application)
    /** Whether the V2Ray tab was ever opened; its mark on the tab bar goes once it was. */
    var configsSeen: Boolean
        get() = updatePrefs.getBoolean(CONFIGS_SEEN, false)
        set(value) = updatePrefs.edit().putBoolean(CONFIGS_SEEN, value).apply()

    private val updatePrefs = application.getSharedPreferences("warp.updates", android.content.Context.MODE_PRIVATE)
    private val _update = MutableStateFlow<UpdateUi>(UpdateUi.Hidden)
    val update: StateFlow<UpdateUi> = _update.asStateFlow()
    private var updateJob: Job? = null

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    init {
        viewModelScope.launch { _coreVersion.value = CoreProvider.core.version() }
        viewModelScope.launch { meterTraffic() }
        viewModelScope.launch { measurePing() }
        viewModelScope.launch { watchForUpdates() }
    }

    /**
     * Checks GitHub shortly after launch and again whenever a session comes
     * up — on a blocked line the first check often only gets through once
     * the tunnel is there to carry it.
     */
    private suspend fun watchForUpdates() {
        delay(UPDATE_FIRST_CHECK_MS)
        checkForUpdate()
        state.map { it is ConnectionState.Connected }
            .distinctUntilChanged()
            .collect { connected -> if (connected) checkForUpdate() }
    }

    private suspend fun checkForUpdate() {
        if (_update.value !is UpdateUi.Hidden) return
        val found = runCatching { updates.check(tunnelProxyPort()) }
            .onFailure { CoreLog.info("[*] update check did not answer: ${it.message}") }
            .getOrNull() ?: return
        val snoozedVersion = updatePrefs.getString(KEY_SNOOZED_VERSION, null)
        val snoozedUntil = updatePrefs.getLong(KEY_SNOOZED_UNTIL, 0)
        if (snoozedVersion == found.version && System.currentTimeMillis() < snoozedUntil) return
        CoreLog.info("[*] version ${found.version} is available")
        _update.value = UpdateUi.Available(found)
    }

    /**
     * Downloads the update inside the app, then hands it to Android's
     * Downloads screen, which installs it on a tap. The app itself never
     * installs anything: an app that holds REQUEST_INSTALL_PACKAGES and
     * fetches apks is what Play Protect flags. Android still refuses an apk
     * not signed with this app's key, and the download is checked for that
     * before it is kept. Phones older than Android 10 get the browser.
     */
    fun installUpdate() {
        when (val current = _update.value) {
            is UpdateUi.Available -> startDownload(current.update)
            is UpdateUi.Failed -> startDownload(current.update)
            is UpdateUi.Ready -> openDownloads(current)
            is UpdateUi.Downloading, UpdateUi.Hidden -> Unit
        }
    }

    private fun startDownload(update: AppUpdate) {
        if (!downloader.supported) {
            openInBrowser(update)
            return
        }
        updateJob?.cancel()
        _update.value = UpdateUi.Downloading(update, 0f)
        updateJob = viewModelScope.launch {
            runCatching {
                downloader.fetch(update, tunnelProxyPort()) { progress ->
                    _update.value = UpdateUi.Downloading(update, progress)
                }
            }
                .onSuccess { uri ->
                    CoreLog.info("[+] update ${update.version} saved to Downloads")
                    val ready = UpdateUi.Ready(update, uri)
                    _update.value = ready
                    openDownloads(ready)
                }
                .onFailure { error ->
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    CoreLog.info("[!] update download failed: ${error.message}")
                    _update.value = UpdateUi.Failed(update, error.message ?: "network error")
                }
        }
    }

    /** Android's Downloads screen, where a tap on the apk installs it. */
    private fun openDownloads(ready: UpdateUi.Ready) {
        val app = getApplication<Application>()
        runCatching {
            app.startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { openInBrowser(ready.update) }
    }

    private fun openInBrowser(update: AppUpdate) {
        runCatching {
            getApplication<Application>().startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(update.apkUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
            // The browser has the download; the dialog comes back on the next
            // check only if it is still not installed.
            .onSuccess { _update.value = UpdateUi.Hidden }
            .onFailure { _messages.tryEmit(it.message ?: "no browser to open the update") }
    }

    /** Hides the card for a day; a newer version than this one shows at once. */
    fun postponeUpdate() {
        val update = when (val current = _update.value) {
            is UpdateUi.Available -> current.update
            is UpdateUi.Downloading -> current.update
            is UpdateUi.Ready -> current.update
            is UpdateUi.Failed -> current.update
            UpdateUi.Hidden -> return
        }
        updateJob?.cancel()
        updatePrefs.edit()
            .putString(KEY_SNOOZED_VERSION, update.version)
            .putLong(KEY_SNOOZED_UNTIL, System.currentTimeMillis() + SNOOZE_MS)
            .apply()
        _update.value = UpdateUi.Hidden
    }

    /** The release page, for the full notes. */
    fun openUpdatePage() {
        val page = (_update.value as? UpdateUi.Available)?.update?.pageUrl ?: return
        runCatching {
            getApplication<Application>().startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(page)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    /** The live session's proxy, or null for the bare line. */
    private fun tunnelProxyPort(): Int? {
        val current = state.value as? ConnectionState.Connected ?: return null
        if (!isNativeCore) return null
        return current.socksPort.takeIf { it > 0 } ?: settings.value.socksPort
    }

    /**
     * Pings through the tunnel shortly after it comes up and then every
     * [PING_EVERY_MS] while it stays up, so the number is always current
     * without anyone having to ask for it.
     */
    private suspend fun measurePing() {
        state.map { (it as? ConnectionState.Connected)?.sinceMillis }
            .distinctUntilChanged()
            .collectLatest { since ->
                _pingMs.value = null
                if (since == null) return@collectLatest
                delay(PING_SETTLE_MS)
                while (true) {
                    LatencyProbe.ping(tunnelProxyPort())?.let { _pingMs.value = it }
                    delay(PING_EVERY_MS)
                }
            }
    }

    fun connect() = WarpVpnService.connect(getApplication<Application>())

    fun disconnect() = WarpVpnService.disconnect(getApplication<Application>())

    /**
     * Home's protocol list. While another tab holds the connection only
     * Home's choice is stored, so its session is not disturbed.
     */
    fun selectProtocol(protocol: Protocol) {
        val before = settings.value
        val homeOwns = !before.protocol.hasOwnTab
        if (before.homeProtocol == protocol && (!homeOwns || before.protocol == protocol)) return
        warp.settings.update { current ->
            val chosen = current.copy(homeProtocol = protocol)
            if (homeOwns) chosen.running(protocol) else chosen
        }
        if (homeOwns && before.protocol != protocol) reconnectIfEngaged()
    }

    /** Makes [protocol] the one the engine runs; the caller connects or reconnects. */
    fun setActiveProtocol(protocol: Protocol) {
        if (settings.value.protocol != protocol) warp.settings.update { it.running(protocol) }
    }

    private fun WarpSettings.running(protocol: Protocol): WarpSettings = copy(
        protocol = protocol,
        noize = if (noize in protocol.noizeProfiles) noize else NoizeProfile.fromWire(protocol.defaultNoize),
    )

    fun updateSettings(transform: (WarpSettings) -> WarpSettings) = warp.settings.update(transform)

    // ---- The Configs tab: the user's subscriptions and configs, and the public pool ----

    val subs: StateFlow<SubsState> = warp.subscriptions.state

    /** Adds a subscription address or share links, from the field or the clipboard. */
    fun addConfigs(text: String) {
        viewModelScope.launch {
            val app = getApplication<Application>()
            val message = when (val added = warp.subscriptions.add(text)) {
                is Subscriptions.Added.Subscription -> app.getString(R.string.subs_added_sub, added.name, added.count)
                is Subscriptions.Added.Configs -> app.getString(R.string.subs_added_configs, added.count)
                is Subscriptions.Added.Failed -> app.getString(R.string.subs_failed, added.reason)
                Subscriptions.Added.Nothing -> app.getString(R.string.subs_nothing)
            }
            _messages.tryEmit(message)
        }
    }

    fun updateSubscription(id: String) {
        viewModelScope.launch {
            warp.subscriptions.update(id)?.let { reason ->
                _messages.tryEmit(getApplication<Application>().getString(R.string.subs_failed, reason))
            }
        }
    }

    fun updateAllSubscriptions() {
        viewModelScope.launch { warp.subscriptions.updateAll() }
    }

    fun removeSubscription(id: String) = warp.subscriptions.removeSubscription(id)

    fun setSubscriptionAutoUpdate(id: String, enabled: Boolean) = warp.subscriptions.setAutoUpdate(id, enabled)

    fun removeConfig(key: String) = warp.subscriptions.removeConfig(key)

    fun removeFailedConfigs() = warp.subscriptions.removeFailed()

    /** Pings every config, or measures their speed too. */
    fun testConfigs(speed: Boolean) {
        viewModelScope.launch { warp.subscriptions.test(speed = speed) }
    }

    /** The public pool on this network as the V2Ray tab shows it: names only, never the links. */
    suspend fun publicConfigs(): List<io.github.mhammaddawudi.freeport.core.configs.PublicNames.Listed> =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            warp.publicPool?.listing().orEmpty().also { if (it.isEmpty()) warp.preparePool() }
        }

    /** The public config picked from the list, or null for automatic. */
    fun pinnedPublic(): String? = warp.publicPool?.pinned

    /** Picks a public config, or automatic with null; a running public session moves to it. */
    fun pinPublic(id: String?) {
        val pool = warp.publicPool ?: return
        if (pool.pinned == id) return
        pool.pinned = id
        if (settings.value.protocol == Protocol.Configs) reconnectIfEngaged()
    }

    fun testSubscription(id: String, speed: Boolean) {
        val keys = subs.value.configs.filter { it.source == id }.map { it.key }
        if (keys.isEmpty()) return
        viewModelScope.launch { warp.subscriptions.test(keys, speed = speed) }
    }

    fun testConfig(key: String) {
        viewModelScope.launch { warp.subscriptions.test(listOf(key), speed = true) }
    }

    /** Chooses [key] (null: the fastest) to carry the V2Ray tab's session; a running one moves to it. */
    fun useConfig(key: String?) {
        if (subs.value.selected == key) return
        warp.subscriptions.select(key)
        if (settings.value.protocol == Protocol.Mine) reconnectIfEngaged()
    }

    val dnsServers: StateFlow<DnsState> = warp.dnsServers.state

    /** Adds the servers found in [text], and says what came of it. */
    fun addDnsServers(text: String) {
        val added = warp.dnsServers.add(text)
        val app = getApplication<Application>()
        _messages.tryEmit(if (added > 0) app.getString(R.string.dns_added, added) else app.getString(R.string.dns_nothing_added))
        if (added > 0 && settings.value.protocol == Protocol.Dns) reconnectIfEngaged()
    }

    private val _dnsScan = MutableStateFlow<DnsScan?>(null)
    /** The running scan of the resolvers, or the last one's result; null before the first. */
    val dnsScan: StateFlow<DnsScan?> = _dnsScan.asStateFlow()
    private var dnsScanJob: Job? = null

    /** Starts looking for resolvers that carry the tunnel here, or stops when it already runs. */
    fun toggleDnsScan() {
        if (dnsScanJob?.isActive == true) {
            dnsScanJob?.cancel()
            _dnsScan.value = null
            return
        }
        val tunnel = warp.dnsTunnel ?: return
        _dnsScan.value = DnsScan(0, 0, 0)
        dnsScanJob = viewModelScope.launch {
            val found = tunnel.scan { step -> if (isActive) _dnsScan.value = step }
            _dnsScan.value = found?.let { DnsScan(1, 1, it, running = false) }
            if (found == null) _messages.tryEmit(getApplication<Application>().getString(R.string.dns_scan_failed))
        }
    }

    fun removeDnsServer(id: String) = warp.dnsServers.remove(id)

    /** Chooses the server the DNS tab connects to, null for the first that answers; a running session moves to it. */
    fun selectDnsServer(id: String?) {
        if (dnsServers.value.selected == id) return
        warp.dnsServers.select(id)
        if (settings.value.protocol == Protocol.Dns) reconnectIfEngaged()
    }

    /** Turns the foreign exit on or off; a live session picks it up at once. */
    fun setRegionUnlock(enabled: Boolean) {
        if (settings.value.regionUnlock == enabled) return
        warp.settings.update { it.copy(regionUnlock = enabled) }
        reconnectIfEngaged()
    }

    fun selectExitCountry(code: String) {
        if (settings.value.exitCountry == code) return
        warp.settings.update { it.copy(exitCountry = code) }
        if (settings.value.regionUnlock) reconnectIfEngaged()
    }

    private fun reconnectIfEngaged() {
        if (state.value.isEngaged && state.value !is ConnectionState.Disconnecting) warp.engine.reconnect()
    }

    /** Stores the language; the screen is rebuilt by the caller. */
    fun selectLanguage(language: AppLanguage) {
        if (settings.value.language == language) return
        warp.settings.update { it.copy(language = language) }
    }

    /** Adds or removes one package from the per-app tunnel list. */
    fun toggleApp(packageName: String) = warp.settings.update {
        val next = if (packageName in it.tunneledApps) {
            it.tunneledApps - packageName
        } else {
            it.tunneledApps + packageName
        }
        it.copy(tunneledApps = next)
    }

    fun reconnect() = warp.engine.reconnect()


    fun clearLogs() = CoreLog.clear()

    fun onVpnPermissionDenied() {
        _messages.tryEmit(getApplication<Application>().getString(R.string.vpn_permission_denied))
    }

    private companion object {
        /** Lets tun2socks finish coming up before the first ping goes through it. */
        const val PING_SETTLE_MS = 1_200L
        const val PING_EVERY_MS = 15_000L
        const val CONFIGS_SEEN = "configs.seen"
        const val UPDATE_FIRST_CHECK_MS = 3_000L
        const val SNOOZE_MS = 24 * 60 * 60 * 1000L
        const val KEY_SNOOZED_VERSION = "snoozed_version"
        const val KEY_SNOOZED_UNTIL = "snoozed_until"
    }

    private suspend fun meterTraffic() {
        state.map { it is ConnectionState.Connected }
            .distinctUntilChanged()
            .collectLatest { connected ->
                _traffic.value = TrafficUi()
                if (!connected) return@collectLatest

                val meter = warp.trafficMeter
                val base = meter.totals() ?: return@collectLatest
                var previous = base
                while (true) {
                    delay(1_000)
                    val current = meter.totals() ?: continue
                    val down = (current.rxBytes - previous.rxBytes).coerceAtLeast(0)
                    val up = (current.txBytes - previous.txBytes).coerceAtLeast(0)
                    _traffic.value = TrafficUi(
                        downRate = down,
                        upRate = up,
                        downTotal = (current.rxBytes - base.rxBytes).coerceAtLeast(0),
                        upTotal = (current.txBytes - base.txBytes).coerceAtLeast(0),
                    )
                    previous = current
                }
            }
    }
}
