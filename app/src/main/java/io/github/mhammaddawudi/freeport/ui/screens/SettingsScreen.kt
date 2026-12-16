package io.github.mhammaddawudi.freeport.ui.screens

import io.github.mhammaddawudi.freeport.core.LanShare
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.mhammaddawudi.freeport.R
import io.github.mhammaddawudi.freeport.core.ConnectionState
import io.github.mhammaddawudi.freeport.core.CorePayloads
import io.github.mhammaddawudi.freeport.core.Identity
import io.github.mhammaddawudi.freeport.core.isEngaged
import io.github.mhammaddawudi.freeport.data.WarpSettings
import io.github.mhammaddawudi.freeport.data.AppLanguage
import io.github.mhammaddawudi.freeport.data.ThemeMode
import io.github.mhammaddawudi.freeport.data.Protocol
import io.github.mhammaddawudi.freeport.data.TunnelMode
import io.github.mhammaddawudi.freeport.ui.components.DropdownPicker
import io.github.mhammaddawudi.freeport.ui.components.FieldRow
import io.github.mhammaddawudi.freeport.ui.components.GlassCard
import io.github.mhammaddawudi.freeport.ui.components.Glyph
import io.github.mhammaddawudi.freeport.ui.components.GlyphKind
import io.github.mhammaddawudi.freeport.ui.components.InfoRow
import io.github.mhammaddawudi.freeport.ui.components.PortRow
import io.github.mhammaddawudi.freeport.ui.components.RowDivider
import io.github.mhammaddawudi.freeport.ui.components.SectionLabel
import io.github.mhammaddawudi.freeport.ui.components.SegmentedPicker
import io.github.mhammaddawudi.freeport.ui.components.SliderRow
import io.github.mhammaddawudi.freeport.ui.components.SwitchRow
import io.github.mhammaddawudi.freeport.ui.components.TuningSheet
import io.github.mhammaddawudi.freeport.ui.components.TuningSheetHost
import io.github.mhammaddawudi.freeport.ui.theme.WarpColors

/**
 * Four sections, in the order someone actually needs them: what gets routed,
 * how the tunnel behaves, then everything else folded away, then what the app
 * currently is.
 *
 * The three tunnel choices open the same sheets the connect screen uses, so
 * no option is presented twice in two different shapes.
 */
@Composable
fun SettingsScreen(
    state: ConnectionState,
    settings: WarpSettings,
    identity: Identity?,
    coreVersion: String?,
    isNativeCore: Boolean,
    bridgeName: String,
    onUpdateSettings: ((WarpSettings) -> WarpSettings) -> Unit,
    onSelectLanguage: (AppLanguage) -> Unit,
    onReconnect: () -> Unit,
    onOpenAppPicker: () -> Unit,
    contentPadding: PaddingValues,
) {
    val context = LocalContext.current
    val protocol = settings.protocol
    // Automatic may end up on any transport, so every option stays open for it.
    val auto = protocol == Protocol.Auto
    val fragmentApplies = protocol.isTcp || auto
    val cardPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)
    var sheet by remember { mutableStateOf<TuningSheet?>(null) }
    var advanced by rememberSaveable { mutableStateOf(false) }
    val peerHint = stringResource(R.string.advanced_peer_error)
    val batteryUnrestricted = remember {
        context.getSystemService(PowerManager::class.java)
            ?.isIgnoringBatteryOptimizations(context.packageName) == true
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(contentPadding)
            .padding(horizontal = 20.dp),
    ) {
        ScreenHeader(stringResource(R.string.settings_title))

        if (state.isEngaged && state !is ConnectionState.Disconnecting) {
            Spacer(Modifier.height(16.dp))
            GlassCard(Modifier.fillMaxWidth(), accent = WarpColors.Amber, contentPadding = PaddingValues(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Glyph(GlyphKind.Bolt, WarpColors.Amber, Modifier.size(18.dp))
                    Spacer(Modifier.width(10.dp))
                    Text(
                        stringResource(R.string.settings_changes_pending),
                        style = MaterialTheme.typography.bodyMedium,
                        color = WarpColors.Ink,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        stringResource(R.string.action_reconnect),
                        style = MaterialTheme.typography.labelLarge,
                        color = WarpColors.Amber,
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(onClick = onReconnect)
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            }
        }

        // ---- VPN, or only a local proxy ---------------------------------------
        SectionLabel(stringResource(R.string.section_connection_mode))
        GlassCard(Modifier.fillMaxWidth(), contentPadding = cardPadding) {
            Spacer(Modifier.height(6.dp))
            SegmentedPicker(
                options = listOf(false, true),
                selected = settings.proxyOnly,
                label = { proxy -> stringResource(if (proxy) R.string.mode_proxy else R.string.mode_vpn) },
                onSelect = { proxy -> onUpdateSettings { it.copy(proxyOnly = proxy) } },
                accent = WarpColors.Control,
            )
            Spacer(Modifier.height(10.dp))
            Text(
                stringResource(if (settings.proxyOnly) R.string.mode_proxy_desc else R.string.mode_vpn_desc),
                style = MaterialTheme.typography.bodySmall,
                color = WarpColors.InkMuted,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
            )
            AnimatedVisibility(visible = settings.proxyOnly) {
                Column {
                    RowDivider(Modifier.padding(vertical = 8.dp))
                    InfoRow(
                        title = stringResource(R.string.mode_proxy_socks),
                        value = "127.0.0.1:${settings.socksPort}",
                        mono = true,
                    )
                    SwitchRow(
                        title = stringResource(R.string.advanced_http_proxy),
                        checked = settings.httpProxyEnabled,
                        onCheckedChange = { on -> onUpdateSettings { it.copy(httpProxyEnabled = on) } },
                    )
                    AnimatedVisibility(visible = settings.httpProxyEnabled) {
                        InfoRow(
                            title = stringResource(R.string.mode_proxy_http),
                            value = "127.0.0.1:${settings.httpProxyPort}",
                            mono = true,
                        )
                    }
                }
            }
        }

        // ---- what gets routed ------------------------------------------------
        if (!settings.proxyOnly) {
        SectionLabel(stringResource(R.string.section_routing))
        GlassCard(Modifier.fillMaxWidth(), contentPadding = cardPadding) {
            Spacer(Modifier.height(6.dp))
            SegmentedPicker(
                options = TunnelMode.entries,
                selected = settings.tunnelMode,
                label = { stringResource(it.labelRes) },
                onSelect = { mode -> onUpdateSettings { it.copy(tunnelMode = mode) } },
                accent = WarpColors.Control,
            )
            Spacer(Modifier.height(10.dp))
            Text(
                stringResource(settings.tunnelMode.descriptionRes),
                style = MaterialTheme.typography.bodySmall,
                color = WarpColors.InkMuted,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
            )
            AnimatedVisibility(visible = settings.tunnelMode == TunnelMode.SelectedApps) {
                Column {
                    RowDivider(Modifier.padding(vertical = 8.dp))
                    SegmentedPicker(
                        options = listOf(false, true),
                        selected = settings.excludeApps,
                        label = { exclude -> stringResource(if (exclude) R.string.routing_apps_except else R.string.routing_apps_only) },
                        onSelect = { exclude -> onUpdateSettings { it.copy(excludeApps = exclude) } },
                        accent = WarpColors.Control,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        stringResource(if (settings.excludeApps) R.string.routing_apps_except_desc else R.string.routing_apps_only_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = WarpColors.InkMuted,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                    )
                    RowDivider(Modifier.padding(vertical = 8.dp))
                    InfoRow(
                        title = stringResource(if (settings.excludeApps) R.string.routing_apps_excluded_title else R.string.routing_apps_title),
                        value = settings.tunneledApps.size.let { count ->
                            if (count == 0) {
                                stringResource(R.string.routing_apps_none)
                            } else {
                                stringResource(R.string.routing_apps_count, count)
                            }
                        },
                        glyph = GlyphKind.Stack,
                        valueColor = if (settings.tunneledApps.isEmpty() && !settings.excludeApps) WarpColors.Amber else WarpColors.InkMuted,
                        onClick = onOpenAppPicker,
                    )
                }
            }
        }

        }

        // ---- how the tunnel behaves -----------------------------------------
        // Psiphon and Tor pick and disguise their own servers; none of this applies to them.
        if (!protocol.isDirect) {
        SectionLabel(stringResource(R.string.section_tunnel), trailing = if (auto) stringResource(R.string.protocol_auto) else protocol.displayName)
        GlassCard(Modifier.fillMaxWidth(), contentPadding = cardPadding) {
            SwitchRow(
                title = stringResource(R.string.tunnel_auto_tune),
                checked = settings.autoTune,
                onCheckedChange = { on -> onUpdateSettings { it.copy(autoTune = on) } },
                subtitle = stringResource(R.string.tunnel_auto_tune_desc),
            )
            RowDivider()
            InfoRow(
                title = stringResource(R.string.tunnel_noize),
                value = if (settings.autoTune) stringResource(R.string.protocol_auto) else stringResource(settings.effectiveNoize.labelRes),
                glyph = GlyphKind.Mask,
                onClick = { if (!settings.autoTune) sheet = TuningSheet.Noize },
            )
            RowDivider()
            InfoRow(
                title = stringResource(R.string.tunnel_ip),
                value = stringResource(settings.ipVersion.labelRes),
                glyph = GlyphKind.Globe,
                onClick = { sheet = TuningSheet.Ip },
            )
        }
        }

        // ---- language and theme ----------------------------------------------
        SectionLabel(stringResource(R.string.section_appearance))
        GlassCard(Modifier.fillMaxWidth(), contentPadding = cardPadding) {
            PickerCaption(stringResource(R.string.label_theme))
            SegmentedPicker(
                options = ThemeMode.entries,
                selected = settings.theme,
                label = { stringResource(it.labelRes) },
                onSelect = { theme -> onUpdateSettings { it.copy(theme = theme) } },
                accent = WarpColors.Control,
            )
            Spacer(Modifier.height(14.dp))
            PickerCaption(stringResource(R.string.label_language))
            DropdownPicker(
                options = AppLanguage.entries,
                selected = settings.language,
                label = { stringResource(it.labelRes) },
                onSelect = onSelectLanguage,
                accent = WarpColors.Control,
            )
            Spacer(Modifier.height(12.dp))
        }

        // ---- everything else -------------------------------------------------
        SectionLabel(stringResource(R.string.section_advanced))
        GlassCard(Modifier.fillMaxWidth(), contentPadding = cardPadding) {
            val turn by animateFloatAsState(if (advanced) 90f else 0f, tween(220), label = "advancedChevron")
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { advanced = !advanced }
                    .padding(vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.advanced_title), style = MaterialTheme.typography.titleSmall, color = WarpColors.Ink)
                    Spacer(Modifier.height(2.dp))
                    Text(
                        stringResource(R.string.advanced_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = WarpColors.InkMuted,
                    )
                }
                Glyph(GlyphKind.Chevron, WarpColors.InkFaint, Modifier.size(16.dp).rotate(turn))
            }

            AnimatedVisibility(visible = advanced) {
                Column {
                    RowDivider(Modifier.padding(bottom = 4.dp))
                    PortRow(
                        title = stringResource(R.string.advanced_socks_port),
                        port = settings.socksPort,
                        onPortChange = { port -> onUpdateSettings { it.copy(socksPort = port) } },
                        conflictsWith = settings.httpProxyPort.takeIf { settings.httpProxyEnabled },
                    )
                    SwitchRow(
                        title = stringResource(R.string.advanced_http_proxy),
                        checked = settings.httpProxyEnabled,
                        onCheckedChange = { on -> onUpdateSettings { it.copy(httpProxyEnabled = on) } },
                        subtitle = stringResource(R.string.advanced_http_proxy_desc),
                    )
                    AnimatedVisibility(visible = settings.httpProxyEnabled) {
                        PortRow(
                            title = stringResource(R.string.advanced_http_port),
                            port = settings.httpProxyPort,
                            onPortChange = { port -> onUpdateSettings { it.copy(httpProxyPort = port) } },
                            conflictsWith = settings.socksPort,
                        )
                    }
                    RowDivider(Modifier.padding(vertical = 6.dp))
                    SwitchRow(
                        title = stringResource(R.string.advanced_fragment),
                        checked = settings.fragmentEnabled,
                        onCheckedChange = { on -> onUpdateSettings { it.copy(fragmentEnabled = on) } },
                        subtitle = if (fragmentApplies) {
                            stringResource(R.string.advanced_fragment_desc)
                        } else {
                            stringResource(R.string.advanced_fragment_tcp_only)
                        },
                        enabled = fragmentApplies,
                        accent = WarpColors.Control,
                    )
                    AnimatedVisibility(visible = settings.fragmentEnabled && fragmentApplies) {
                        Column {
                            SliderRow(
                                title = stringResource(R.string.advanced_fragment_size),
                                value = settings.fragmentSize,
                                range = 10..200,
                                unit = "bytes",
                                onChange = { size -> onUpdateSettings { it.copy(fragmentSize = size) } },
                                step = 5,
                                accent = WarpColors.Control,
                            )
                            SliderRow(
                                title = stringResource(R.string.advanced_fragment_delay),
                                value = settings.fragmentDelayMs,
                                range = 0..200,
                                unit = "ms",
                                onChange = { delay -> onUpdateSettings { it.copy(fragmentDelayMs = delay) } },
                                step = 5,
                                accent = WarpColors.Control,
                            )
                        }
                    }
                    RowDivider(Modifier.padding(vertical = 6.dp))
                    SwitchRow(
                        title = stringResource(R.string.advanced_ech),
                        checked = settings.fetchEch,
                        onCheckedChange = { on -> onUpdateSettings { it.copy(fetchEch = on) } },
                        subtitle = stringResource(R.string.advanced_ech_desc),
                        enabled = protocol == Protocol.MasqueH3 || auto,
                    )
                    val canExclude = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    SwitchRow(
                        title = stringResource(R.string.advanced_bypass_lan),
                        checked = settings.bypassLan && canExclude,
                        onCheckedChange = { on -> onUpdateSettings { it.copy(bypassLan = on) } },
                        subtitle = if (canExclude) stringResource(R.string.advanced_bypass_lan_desc) else stringResource(R.string.advanced_bypass_lan_needs13),
                        enabled = canExclude,
                    )
                    SliderRow(
                        title = stringResource(R.string.advanced_keepalive),
                        value = settings.keepaliveSeconds,
                        range = 0..60,
                        unit = "s",
                        onChange = { seconds -> onUpdateSettings { it.copy(keepaliveSeconds = seconds) } },
                        enabled = protocol == Protocol.WireGuard || protocol == Protocol.Gool || auto,
                        accent = WarpColors.Control,
                    )
                    val peerError = settings.pinnedPeer
                        .takeIf { it.isNotBlank() && CorePayloads.parsePeer(it) == null }
                        ?.let { peerHint }
                    FieldRow(
                        title = stringResource(R.string.advanced_peer),
                        value = settings.pinnedPeer,
                        onValueChange = { value -> onUpdateSettings { it.copy(pinnedPeer = value.trim()) } },
                        placeholder = "162.159.198.1:443",
                        helper = stringResource(R.string.advanced_peer_helper),
                        error = peerError,
                    )
                    RowDivider(Modifier.padding(vertical = 6.dp))
                    InfoRow(
                        title = stringResource(R.string.advanced_battery),
                        value = stringResource(R.string.advanced_battery_value),
                        glyph = GlyphKind.Bolt,
                        valueColor = if (batteryUnrestricted) WarpColors.Mint else WarpColors.Amber,
                        onClick = {
                            runCatching {
                                context.startActivity(
                                    Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                )
                            }
                        },
                    )
                    if (io.github.mhammaddawudi.freeport.BuildConfig.DIAGNOSIS) {
                        // Test builds only, so the words are not translated.
                        InfoRow(
                            title = "Network test",
                            value = "Run",
                            glyph = GlyphKind.Pulse,
                            onClick = {
                                val app = context.applicationContext as io.github.mhammaddawudi.freeport.WarpApp
                                val started = app.runDiagnosis()
                                android.widget.Toast.makeText(
                                    context,
                                    if (started) "Network test started. Watch the Log tab (about 10 min)." else "Disconnect first, then run the test.",
                                    android.widget.Toast.LENGTH_LONG,
                                ).show()
                            },
                        )
                    }
                    InfoRow(
                        title = stringResource(R.string.advanced_system_vpn),
                        value = stringResource(R.string.advanced_system_vpn_value),
                        glyph = GlyphKind.Shield,
                        onClick = {
                            runCatching {
                                context.startActivity(
                                    Intent(android.provider.Settings.ACTION_VPN_SETTINGS)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                )
                            }
                        },
                    )
                }
            }
        }

        // ---- sharing the tunnel on Wi-Fi --------------------------------------
        SectionLabel(stringResource(R.string.section_share))
        GlassCard(Modifier.fillMaxWidth(), contentPadding = cardPadding) {
            SwitchRow(
                title = stringResource(R.string.lan_share),
                checked = settings.lanShare,
                onCheckedChange = { on -> onUpdateSettings { it.copy(lanShare = on) } },
                subtitle = stringResource(R.string.lan_share_desc),
            )
            if (settings.lanShare) {
                val ip = remember(state) { LanShare.address() }
                val live = state is ConnectionState.Connected
                val clipboard = LocalClipboardManager.current
                listOf("SOCKS5" to LanShare.SOCKS_PORT, "HTTP" to LanShare.HTTP_PORT).forEach { (kind, port) ->
                    RowDivider()
                    val address = ip?.let { "$it:$port" }
                    InfoRow(
                        title = kind,
                        value = address ?: stringResource(R.string.lan_share_no_wifi),
                        glyph = GlyphKind.Signal,
                        mono = address != null,
                        valueColor = if (address != null && live) WarpColors.Mint else WarpColors.Amber,
                        onClick = address?.let { { clipboard.setText(AnnotatedString(it)) } },
                    )
                }
                Text(
                    stringResource(if (live) R.string.lan_share_hint else R.string.lan_share_waiting),
                    style = MaterialTheme.typography.bodySmall,
                    color = WarpColors.InkMuted,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            }
        }

        // ---- what the app currently is ---------------------------------------
        SectionLabel(stringResource(R.string.section_about))
        GlassCard(Modifier.fillMaxWidth(), contentPadding = cardPadding) {
            InfoRow(
                title = stringResource(R.string.about_core),
                value = if (isNativeCore) "libwarp ${coreVersion.orEmpty()}".trim() else stringResource(R.string.about_core_mock),
                glyph = GlyphKind.Bolt,
                valueColor = if (isNativeCore) WarpColors.Mint else WarpColors.Amber,
            )
            RowDivider()
            InfoRow(
                title = stringResource(R.string.about_capture),
                value = if (bridgeName == "proxy-only") stringResource(R.string.about_capture_proxy) else bridgeName,
                glyph = GlyphKind.Plug,
                valueColor = if (bridgeName == "proxy-only") WarpColors.Amber else WarpColors.Mint,
            )
            RowDivider()
            InfoRow(stringResource(R.string.about_device), identity?.deviceId ?: stringResource(R.string.about_device_none), glyph = GlyphKind.Key, mono = identity != null)
            RowDivider()
            InfoRow(
                title = stringResource(R.string.about_developer),
                value = "mhammaddawudi",
                glyph = GlyphKind.Key,
                valueColor = WarpColors.Cyan,
                onClick = {
                    runCatching {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/mhammaddawudi"))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                },
            )
            RowDivider()
            InfoRow(stringResource(R.string.about_license), "AGPL-3.0", glyph = GlyphKind.Stack)
        }

        Spacer(Modifier.height(16.dp))
    }

    TuningSheetHost(
        sheet = sheet,
        settings = settings,
        onUpdateSettings = onUpdateSettings,
        onDismiss = { sheet = null },
    )

}

@Composable
internal fun ScreenHeader(
    title: String,
    subtitle: String? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    Row(Modifier.fillMaxWidth().padding(top = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            // One line only. Not softWrap = false: in a cursive script that
            // let the last letter render outside the measured width, where it
            // was clipped.
            Text(
                title,
                style = MaterialTheme.typography.headlineMedium,
                color = WarpColors.Ink,
                maxLines = 1,
            )
            if (subtitle != null) {
                Spacer(Modifier.height(4.dp))
                Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = WarpColors.InkMuted)
            }
        }
        trailing?.invoke(this)
    }
}

/** A small caption over a picker, for cards that hold more than one. */
@Composable
private fun PickerCaption(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelMedium,
        color = WarpColors.InkMuted,
        modifier = Modifier.padding(start = 4.dp, top = 6.dp, bottom = 8.dp),
    )
}
