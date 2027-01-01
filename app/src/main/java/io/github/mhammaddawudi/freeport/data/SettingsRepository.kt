package io.github.mhammaddawudi.freeport.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Everything the user can change, in one immutable snapshot. */
data class WarpSettings(
    val protocol: Protocol = Protocol.Auto,
    /**
     * What the Home tab's button connects with. [protocol] is what the engine
     * runs; the V2Ray tab sets it to its own while it holds the connection,
     * and Home's choice waits here untouched.
     */
    val homeProtocol: Protocol = Protocol.Auto,
    val language: AppLanguage = AppLanguage.English,
    val theme: ThemeMode = ThemeMode.System,
    /** Whole device, or only the apps in [tunneledApps]. */
    val tunnelMode: TunnelMode = TunnelMode.WholeDevice,
    /** Package names picked, used only in [TunnelMode.SelectedApps]. */
    val tunneledApps: Set<String> = emptySet(),
    /** In [TunnelMode.SelectedApps]: true keeps the picked apps out of the tunnel instead of putting only them in. */
    val excludeApps: Boolean = false,
    val scanMode: ScanMode = ScanMode.Smart,
    val noize: NoizeProfile = NoizeProfile.Firewall,
    /** Let each network's measured speeds choose the obfuscation profile. */
    val autoTune: Boolean = true,
    /**
     * Run the tunnel as local SOCKS5/HTTP proxies only, without taking the
     * phone's VPN slot, so another VPN app (Rethink, a firewall) stays on
     * and can send its traffic through Freeport's proxy.
     */
    val proxyOnly: Boolean = false,
    /** Offer the tunnel as SOCKS5 and HTTP proxies to devices on the same Wi-Fi. */
    val lanShare: Boolean = false,
    /** MASQUE packet size the tuner is trying; 0 keeps the core's own. Not saved. */
    val masqueMtu: Int = 0,
    val ipVersion: IpVersion = IpVersion.V4,
    val socksPort: Int = DEFAULT_SOCKS_PORT,
    val httpProxyEnabled: Boolean = false,
    val httpProxyPort: Int = DEFAULT_HTTP_PORT,
    val fetchEch: Boolean = true,
    val keepaliveSeconds: Int = 5,
    /** TLS ClientHello fragmenting. HTTP/2 only — the core ignores it on h3. */
    val fragmentEnabled: Boolean = false,
    val fragmentSize: Int = 40,
    val fragmentDelayMs: Int = 20,
    val pinnedPeer: String = "",
    val bypassLan: Boolean = true,
    /**
     * Leave through a Psiphon server abroad instead of Cloudflare's own
     * exit, which geolocates to the country the phone is in.
     */
    val regionUnlock: Boolean = false,
    /** Two-letter country for that exit, or empty for whichever is quickest. */
    val exitCountry: String = "",
    /**
     * Whether the core may reach [exitCountry] by itself (see NativeExit).
     * Never saved: the engine turns it off for the rest of a session once
     * that failed, and falls back to the Psiphon relay.
     */
    val nativeExit: Boolean = true,
) {
    /** The obfuscation profile, corrected if the protocol changed under it. */
    val effectiveNoize: NoizeProfile
        get() = if (noize in protocol.noizeProfiles) noize else {
            NoizeProfile.fromWire(protocol.defaultNoize, NoizeProfile.Firewall)
        }

    /**
     * The scan is Freeport's to choose and is not offered; older saves cannot
     * pin another. The rest starts automatic (the tuner learns obfuscation,
     * packet size and ClientHello split per network) and stays editable.
     */
    fun automatic(): WarpSettings = copy(scanMode = WarpSettings().scanMode)

    companion object {
        const val DEFAULT_SOCKS_PORT = 1819
        const val DEFAULT_HTTP_PORT = 1820
    }
}

/**
 * Settings live in [SharedPreferences] rather than a datastore: the whole set
 * is a handful of scalars, it is read on the main thread exactly once at
 * startup, and the VpnService needs it synchronously when it is restarted by
 * the system with no Activity around.
 */
class SettingsRepository(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(read())
    val settings: StateFlow<WarpSettings> = _settings.asStateFlow()

    fun update(transform: (WarpSettings) -> WarpSettings) {
        val next = transform(_settings.value).automatic()
        write(next)
        _settings.value = next
    }

    /** The settings as they are on disk, for a service starting without the UI. */
    fun current(): WarpSettings = _settings.value

    private fun read(): WarpSettings {
        migrate()
        val defaults = WarpSettings()
        val protocol = Protocol.fromId(prefs.getString(KEY_PROTOCOL, null))
        return WarpSettings(
            protocol = protocol,
            homeProtocol = Protocol.fromId(prefs.getString(KEY_HOME_PROTOCOL, null) ?: protocol.takeIf { !it.hasOwnTab }?.id),
            language = AppLanguage.fromTag(prefs.getString(KEY_LANGUAGE, null)),
            theme = ThemeMode.fromWire(prefs.getString(KEY_THEME, null)),
            tunnelMode = TunnelMode.fromWire(prefs.getString(KEY_TUNNEL_MODE, null)),
            // getStringSet hands back a live instance the docs forbid mutating.
            tunneledApps = prefs.getStringSet(KEY_TUNNELED_APPS, null)?.toSet() ?: emptySet(),
            excludeApps = prefs.getBoolean(KEY_EXCLUDE_APPS, defaults.excludeApps),
            scanMode = ScanMode.fromWire(prefs.getString(KEY_SCAN, null)),
            noize = NoizeProfile.fromWire(
                prefs.getString(KEY_NOIZE, null),
                NoizeProfile.fromWire(protocol.defaultNoize),
            ),
            ipVersion = IpVersion.fromWire(prefs.getString(KEY_IP, null)),
            socksPort = prefs.getInt(KEY_SOCKS_PORT, defaults.socksPort),
            httpProxyEnabled = prefs.getBoolean(KEY_HTTP_ENABLED, defaults.httpProxyEnabled),
            httpProxyPort = prefs.getInt(KEY_HTTP_PORT, defaults.httpProxyPort),
            fetchEch = prefs.getBoolean(KEY_ECH, defaults.fetchEch),
            keepaliveSeconds = prefs.getInt(KEY_KEEPALIVE, defaults.keepaliveSeconds),
            autoTune = prefs.getBoolean(KEY_AUTO_TUNE, defaults.autoTune),
            lanShare = prefs.getBoolean(KEY_LAN_SHARE, defaults.lanShare),
            proxyOnly = prefs.getBoolean(KEY_PROXY_ONLY, defaults.proxyOnly),
            fragmentEnabled = prefs.getBoolean(KEY_FRAGMENT, defaults.fragmentEnabled),
            fragmentSize = prefs.getInt(KEY_FRAGMENT_SIZE, defaults.fragmentSize),
            fragmentDelayMs = prefs.getInt(KEY_FRAGMENT_DELAY, defaults.fragmentDelayMs),
            pinnedPeer = prefs.getString(KEY_PEER, null) ?: defaults.pinnedPeer,
            bypassLan = prefs.getBoolean(KEY_BYPASS_LAN, defaults.bypassLan),
            regionUnlock = prefs.getBoolean(KEY_REGION_UNLOCK, defaults.regionUnlock),
            exitCountry = ExitCountries.normalise(prefs.getString(KEY_EXIT_COUNTRY, null)),
        ).automatic()
    }

    /**
     * Every write stores the scan mode, so everyone who never touched it has
     * whatever the default was on disk. Schema 2 moved balanced to swift;
     * schema 3 moves swift back to balanced, which picks steadier edges.
     * Anyone who picks a mode afterwards keeps it.
     */
    private fun migrate() {
        val version = prefs.getInt(KEY_VERSION, 1)
        if (version >= SCHEMA_VERSION) return
        val editor = prefs.edit()
        if (prefs.getString(KEY_SCAN, null) == ScanMode.Swift.wire) {
            editor.putString(KEY_SCAN, ScanMode.Balanced.wire)
        }
        // Dark was the default and was saved with every other setting, so it says
        // nothing about what the person chose. Light was always a choice.
        if (version < 4 && prefs.getString(KEY_THEME, null) == ThemeMode.Dark.wire) {
            editor.remove(KEY_THEME)
        }
        editor.putInt(KEY_VERSION, SCHEMA_VERSION).apply()
    }

    private fun write(value: WarpSettings) {
        prefs.edit()
            .putString(KEY_PROTOCOL, value.protocol.id)
            .putString(KEY_HOME_PROTOCOL, value.homeProtocol.id)
            .putString(KEY_LANGUAGE, value.language.tag)
            .putString(KEY_THEME, value.theme.wire)
            .putString(KEY_TUNNEL_MODE, value.tunnelMode.wire)
            .putStringSet(KEY_TUNNELED_APPS, value.tunneledApps)
            .putBoolean(KEY_EXCLUDE_APPS, value.excludeApps)
            .putString(KEY_SCAN, value.scanMode.wire)
            .putString(KEY_NOIZE, value.effectiveNoize.wire)
            .putString(KEY_IP, value.ipVersion.wire)
            .putInt(KEY_SOCKS_PORT, value.socksPort)
            .putBoolean(KEY_HTTP_ENABLED, value.httpProxyEnabled)
            .putInt(KEY_HTTP_PORT, value.httpProxyPort)
            .putBoolean(KEY_ECH, value.fetchEch)
            .putInt(KEY_KEEPALIVE, value.keepaliveSeconds)
            .putBoolean(KEY_AUTO_TUNE, value.autoTune)
            .putBoolean(KEY_LAN_SHARE, value.lanShare)
            .putBoolean(KEY_PROXY_ONLY, value.proxyOnly)
            .putBoolean(KEY_FRAGMENT, value.fragmentEnabled)
            .putInt(KEY_FRAGMENT_SIZE, value.fragmentSize)
            .putInt(KEY_FRAGMENT_DELAY, value.fragmentDelayMs)
            .putString(KEY_PEER, value.pinnedPeer)
            .putBoolean(KEY_BYPASS_LAN, value.bypassLan)
            .putBoolean(KEY_REGION_UNLOCK, value.regionUnlock)
            .putString(KEY_EXIT_COUNTRY, value.exitCountry)
            .apply()
    }

    companion object {
        /**
         * Reads the language before anything else exists — the activity needs
         * it in attachBaseContext, long before the repository is built.
         */
        fun savedLanguage(context: Context): AppLanguage = AppLanguage.fromTag(
            context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY_LANGUAGE, null),
        )

        const val FILE = "warp.settings"
        const val KEY_VERSION = "schema_version"
        const val SCHEMA_VERSION = 4
        const val KEY_LANGUAGE = "language"
        const val KEY_THEME = "theme"
        const val KEY_PROTOCOL = "protocol"
        const val KEY_HOME_PROTOCOL = "home_protocol"
        const val KEY_TUNNEL_MODE = "tunnel_mode"
        const val KEY_TUNNELED_APPS = "tunneled_apps"
        const val KEY_EXCLUDE_APPS = "exclude_apps"
        const val KEY_SCAN = "scan_mode"
        const val KEY_NOIZE = "noize"
        const val KEY_IP = "ip_version"
        const val KEY_SOCKS_PORT = "socks_port"
        const val KEY_HTTP_ENABLED = "http_enabled"
        const val KEY_HTTP_PORT = "http_port"
        const val KEY_ECH = "ech"
        const val KEY_KEEPALIVE = "keepalive"
        const val KEY_AUTO_TUNE = "auto_tune"
        const val KEY_LAN_SHARE = "lan_share"
        const val KEY_PROXY_ONLY = "proxy_only"
        const val KEY_FRAGMENT = "fragment"
        const val KEY_FRAGMENT_SIZE = "fragment_size"
        const val KEY_FRAGMENT_DELAY = "fragment_delay"
        const val KEY_PEER = "pinned_peer"
        const val KEY_BYPASS_LAN = "bypass_lan"
        const val KEY_REGION_UNLOCK = "region_unlock"
        const val KEY_EXIT_COUNTRY = "exit_country"
    }
}
