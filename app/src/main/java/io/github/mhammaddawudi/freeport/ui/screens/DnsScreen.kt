package io.github.mhammaddawudi.freeport.ui.screens

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import io.github.mhammaddawudi.freeport.R
import io.github.mhammaddawudi.freeport.core.ConnectionState
import io.github.mhammaddawudi.freeport.core.dns.DnsScan
import io.github.mhammaddawudi.freeport.core.dns.DnsServer
import io.github.mhammaddawudi.freeport.core.dns.DnsState
import io.github.mhammaddawudi.freeport.data.Protocol
import io.github.mhammaddawudi.freeport.ui.components.GlassCard
import io.github.mhammaddawudi.freeport.ui.components.GlyphKind
import io.github.mhammaddawudi.freeport.ui.components.SectionLabel
import io.github.mhammaddawudi.freeport.ui.theme.WarpColors

/**
 * The DNS tab: a tunnel for when the internet is cut and only DNS still gets
 * out. Automatic takes the first server that answers; the person can pick
 * one, or add a server they were given by link or QR code.
 */
@Composable
fun DnsScreen(
    servers: DnsState,
    /** The running or last scan of the resolvers; null before the first. */
    scan: DnsScan?,
    onScan: () -> Unit,
    protocol: Protocol,
    state: ConnectionState,
    pingMs: Long?,
    onAdd: (String) -> Unit,
    onRemove: (String) -> Unit,
    onSelect: (String?) -> Unit,
    onToggle: () -> Unit,
    contentPadding: PaddingValues,
    /** The tab bar's width, which the connect bar matches; 0 before it is measured. */
    barWidth: Dp = 0.dp,
) {
    val running = protocol == Protocol.Dns
    val connected = running && state is ConnectionState.Connected
    val direction = LocalLayoutDirection.current
    val bottom = contentPadding.calculateBottomPadding()
    val chosen = (servers.own + servers.public).firstOrNull { it.id == servers.selected }

    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                top = contentPadding.calculateTopPadding() + 8.dp,
                bottom = bottom + BAR_ROOM,
                start = contentPadding.calculateStartPadding(direction),
                end = contentPadding.calculateEndPadding(direction),
            ),
        ) {
            item { AboutCard(onAdd) }
            item { ScanCard(scan, onScan) }
            item {
                ConfigRow(
                    title = stringResource(R.string.dns_auto),
                    subtitle = stringResource(R.string.dns_auto_desc),
                    selected = chosen == null,
                    live = connected && chosen == null,
                    result = null,
                    onClick = { onSelect(null) },
                )
            }
            if (servers.own.isNotEmpty()) {
                serverItems(R.string.dns_own, servers.own, chosen, connected, onSelect, onRemove)
            }
            serverItems(R.string.dns_public, servers.public, chosen, connected, onSelect, onRemove = null)
            item {
                Text(
                    stringResource(R.string.dns_public_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = WarpColors.InkMuted,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 10.dp),
                )
            }
        }
        ConnectBar(
            state = if (running) state else ConnectionState.Idle,
            pingMs = pingMs.takeIf { running },
            config = chosen?.name ?: stringResource(R.string.dns_auto),
            enabled = servers.toTry().isNotEmpty(),
            onToggle = onToggle,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = bottom - 18.dp)
                .then(if (barWidth > 0.dp) Modifier.width(barWidth) else Modifier.padding(horizontal = 20.dp).fillMaxWidth()),
        )
    }
}

private fun LazyListScope.serverItems(
    title: Int,
    servers: List<DnsServer>,
    chosen: DnsServer?,
    connected: Boolean,
    onSelect: (String) -> Unit,
    onRemove: ((String) -> Unit)?,
) {
    if (servers.isEmpty()) return
    item(key = "title-$title") {
        SectionLabel(stringResource(title), Modifier.padding(start = 24.dp, end = 24.dp, top = 14.dp, bottom = 4.dp))
    }
    items(servers, key = { "$title-${it.id}" }) { server ->
        ConfigRow(
            title = server.name,
            subtitle = "",
            selected = server.id == chosen?.id,
            live = connected && server.id == chosen?.id,
            result = null,
            onClick = { onSelect(server.id) },
            menu = onRemove?.let { remove -> { ServerMenu { remove(server.id) } } },
        )
    }
}

@Composable
private fun ServerMenu(onRemove: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconAction(onClick = { open = true }) { MenuMark(lines = false) }
        GlassMenu(open, onDismiss = { open = false }) {
            MenuItem(stringResource(R.string.dns_remove), tint = WarpColors.Rose) {
                open = false
                onRemove()
            }
        }
    }
}

/** What this is for, and the two ways to add a server. */
@Composable
private fun AboutCard(onAdd: (String) -> Unit) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val empty = stringResource(R.string.dns_nothing_added)
    val prompt = stringResource(R.string.configs_scan_prompt)
    val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        result.contents?.takeIf { it.isNotBlank() }?.let(onAdd)
    }
    GlassCard(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 10.dp)) {
        Text(stringResource(R.string.dns_title), style = MaterialTheme.typography.titleMedium, color = WarpColors.Ink)
        Spacer(Modifier.height(4.dp))
        Text(stringResource(R.string.dns_about), style = MaterialTheme.typography.bodySmall, color = WarpColors.InkMuted)
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SmallAction(GlyphKind.Copy, stringResource(R.string.dns_paste)) {
                val text = clipboard.getText()?.text.orEmpty()
                if (text.isBlank()) Toast.makeText(context, empty, Toast.LENGTH_SHORT).show() else onAdd(text)
            }
            SmallAction(GlyphKind.Radar, stringResource(R.string.dns_scan)) {
                scanner.launch(
                    ScanOptions()
                        .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                        .setPrompt(prompt)
                        .setBeepEnabled(false)
                        .setOrientationLocked(false),
                )
            }
        }
    }
}

/** Looks for the DNS servers that work on this network before they are needed. */
@Composable
private fun ScanCard(scan: DnsScan?, onScan: () -> Unit) {
    val running = scan?.running == true
    GlassCard(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 10.dp)) {
        Text(stringResource(R.string.dns_scan_title), style = MaterialTheme.typography.titleSmall, color = WarpColors.Ink)
        Spacer(Modifier.height(4.dp))
        Text(
            when {
                scan == null -> stringResource(R.string.dns_scan_about)
                running -> stringResource(R.string.dns_scan_running, scan.found)
                scan.found > 0 -> stringResource(R.string.dns_scan_done, scan.found)
                else -> stringResource(R.string.dns_scan_none)
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (scan != null && !running && scan.found > 0) WarpColors.Mint else WarpColors.InkMuted,
        )
        if (running) {
            Spacer(Modifier.height(10.dp))
            LinearProgressIndicator(
                progress = { scan?.fraction ?: 0f },
                modifier = Modifier.fillMaxWidth(),
                color = WarpColors.Control,
                trackColor = WarpColors.Hairline,
            )
        }
        Spacer(Modifier.height(12.dp))
        SmallAction(
            if (running) GlyphKind.Close else GlyphKind.Radar,
            stringResource(if (running) R.string.dns_scan_stop else R.string.dns_scan_start),
            onClick = onScan,
        )
    }
}
