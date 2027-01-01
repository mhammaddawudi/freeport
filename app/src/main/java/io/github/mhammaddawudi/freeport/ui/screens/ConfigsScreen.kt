package io.github.mhammaddawudi.freeport.ui.screens

import io.github.mhammaddawudi.freeport.ui.components.QrDialog
import com.journeyapps.barcodescanner.ScanOptions
import com.journeyapps.barcodescanner.ScanContract
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.activity.compose.rememberLauncherForActivityResult
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import kotlinx.coroutines.delay
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mhammaddawudi.freeport.R
import io.github.mhammaddawudi.freeport.core.ConnectionState
import io.github.mhammaddawudi.freeport.core.isEngaged
import io.github.mhammaddawudi.freeport.core.configs.PublicNames
import io.github.mhammaddawudi.freeport.core.subs.SubsState
import io.github.mhammaddawudi.freeport.core.subs.Subscription
import io.github.mhammaddawudi.freeport.core.subs.UserConfig
import io.github.mhammaddawudi.freeport.data.Protocol
import io.github.mhammaddawudi.freeport.ui.components.FieldRow
import io.github.mhammaddawudi.freeport.ui.components.Formats
import io.github.mhammaddawudi.freeport.ui.components.GlassCard
import io.github.mhammaddawudi.freeport.ui.components.Glyph
import io.github.mhammaddawudi.freeport.ui.components.GlyphKind
import io.github.mhammaddawudi.freeport.ui.components.RadioDot
import io.github.mhammaddawudi.freeport.ui.components.SegmentedPicker
import io.github.mhammaddawudi.freeport.ui.theme.MonoStyle
import io.github.mhammaddawudi.freeport.ui.theme.WarpColors

/** What the V2Ray tab can ask for; one object so the screen's signature stays short. */
class ConfigsActions(
    val add: (String) -> Unit,
    val updateSubscription: (String) -> Unit,
    val updateAll: () -> Unit,
    val removeSubscription: (String) -> Unit,
    val setAutoUpdate: (String, Boolean) -> Unit,
    val removeConfig: (String) -> Unit,
    val removeFailed: () -> Unit,
    val testAll: (speed: Boolean) -> Unit,
    val testOne: (String) -> Unit,
    /** Tests one subscription's configs: the round trip, and with speed the download too. */
    val testSubscription: (id: String, speed: Boolean) -> Unit,
    /** The app's own pool on this network, named, without the links. */
    val publicConfigs: suspend () -> List<PublicNames.Listed>,
    val use: (String?) -> Unit,
    /** Connects with [Protocol.Mine] or [Protocol.Configs], or disconnects it when it already runs. */
    val toggle: (Protocol) -> Unit,
    /** The public config picked from the list, null for automatic. */
    val pinnedPublic: () -> String? = { null },
    val pinPublic: (String?) -> Unit = {},
)

/** Opens the QR dialog for a (title, link) pair; set by [ConfigsScreen]. */
private val LocalShowQr = staticCompositionLocalOf<(Pair<String, String>) -> Unit> { {} }

private enum class V2RayPage { Public, Mine }

private enum class AddKind { Subscription, Config }

/**
 * The V2Ray tab, after v2rayNG: the user's own configs and the public pool
 * on two pages switched in a floating bar with the menu beside it, the
 * subscriptions as groups that fold open, and a connect button of its own
 * at the bottom. It holds the connection only while one of its two
 * protocols runs; Home's button and this one hand the connection back and
 * forth instead of mixing.
 */
@Composable
fun ConfigsScreen(
    subs: SubsState,
    protocol: Protocol,
    state: ConnectionState,
    pingMs: Long?,
    /** The config carrying the session now, by name. */
    activeName: String?,
    actions: ConfigsActions,
    /** Opened for the public pool, as from the home screen. */
    startOnPublic: Boolean,
    contentPadding: PaddingValues,
    /** The tab bar's width, which the connect bar matches; 0 before it is measured. */
    barWidth: Dp = 0.dp,
) {
    // The public pool comes first, unless the person's own configs carry the session now.
    val ownRunning = protocol == Protocol.Mine && state.isEngaged
    var page by rememberSaveable { mutableStateOf(if (ownRunning) V2RayPage.Mine else V2RayPage.Public) }
    LaunchedEffect(startOnPublic) {
        if (startOnPublic) page = V2RayPage.Public
    }
    var adding by rememberSaveable { mutableStateOf<AddKind?>(null) }
    var qr by remember { mutableStateOf<Pair<String, String>?>(null) }
    var expanded by rememberSaveable { mutableStateOf(initiallyOpen(subs)) }
    var pool by remember { mutableStateOf<List<PublicNames.Listed>>(emptyList()) }
    var pinned by remember { mutableStateOf(actions.pinnedPublic()) }
    LaunchedEffect(page) {
        while (page == V2RayPage.Public) {
            pool = runCatching { actions.publicConfigs() }.getOrDefault(pool)
            delay(POOL_REFRESH_MS)
        }
    }
    val pageProtocol = if (page == V2RayPage.Mine) Protocol.Mine else Protocol.Configs
    val pageState = if (protocol == pageProtocol) state else ConnectionState.Idle
    val direction = LocalLayoutDirection.current
    val top = contentPadding.calculateTopPadding()
    val bottom = contentPadding.calculateBottomPadding()
    val selectedName = subs.configs.firstOrNull { it.key == subs.selected }?.name

    CompositionLocalProvider(LocalShowQr provides { qr = it }) {
    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                top = top + TOOLBAR_HEIGHT + 14.dp,
                bottom = bottom + BAR_ROOM,
                start = contentPadding.calculateStartPadding(direction),
                end = contentPadding.calculateEndPadding(direction),
            ),
        ) {
            if (page == V2RayPage.Mine) {
                minePage(
                    subs = subs,
                    running = protocol == Protocol.Mine,
                    actions = actions,
                    onAdd = { adding = it },
                    expanded = expanded,
                    onFold = { group -> expanded = if (group in expanded) expanded - group else expanded + group },
                )
            } else {
                item {
                    PublicPoolCard(inUse = protocol == Protocol.Configs, modifier = Modifier.padding(horizontal = 20.dp))
                }
                publicItems(
                    pool = pool,
                    live = if (protocol == Protocol.Configs && state is ConnectionState.Connected) activeName else null,
                    pinned = pinned,
                    onPick = { id ->
                        pinned = id
                        actions.pinPublic(id)
                    },
                )
            }
        }

        // Floating, over the list: the two pages and the menu in one row.
        Toolbar(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = top + 4.dp)
                .padding(horizontal = 16.dp),
        ) {
            SegmentedPicker(
                options = V2RayPage.entries,
                selected = page,
                label = {
                    stringResource(if (it == V2RayPage.Mine) R.string.configs_section_mine else R.string.configs_section_public)
                },
                onSelect = { page = it },
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(4.dp))
            ScreenMenu(subs, onAdd = { adding = it }, actions = actions)
        }

        ConnectBar(
            state = pageState,
            pingMs = pingMs.takeIf { protocol == pageProtocol },
            config = when {
                protocol == pageProtocol && activeName != null -> activeName
                page == V2RayPage.Public -> stringResource(R.string.configs_public_title)
                else -> selectedName ?: stringResource(R.string.configs_auto)
            },
            enabled = page == V2RayPage.Public || subs.configs.isNotEmpty(),
            onToggle = { actions.toggle(pageProtocol) },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = bottom - 18.dp)
                .then(if (barWidth > 0.dp) Modifier.width(barWidth) else Modifier.padding(horizontal = 20.dp).fillMaxWidth()),
        )
    }
    }

    qr?.let { (title, text) -> QrDialog(title, text, onDismiss = { qr = null }) }
    adding?.let { kind ->
        AddDialog(kind, onAdd = { actions.add(it); adding = null }, onDismiss = { adding = null })
    }
}

/** The group holding the chosen config starts open; with a single group, that one. */
private fun initiallyOpen(subs: SubsState): List<String> {
    val chosen = subs.configs.firstOrNull { it.key == subs.selected }?.source
    val groups = subs.configs.map { it.source }.distinct()
    return listOfNotNull(chosen ?: groups.singleOrNull())
}

@Composable
private fun Toolbar(modifier: Modifier = Modifier, content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) {
    val shape = RoundedCornerShape(22.dp)
    Row(
        modifier
            .fillMaxWidth()
            .height(TOOLBAR_HEIGHT)
            .shadow(18.dp, shape, ambientColor = WarpColors.Shadow, spotColor = WarpColors.Shadow)
            .clip(shape)
            .background(WarpColors.SurfaceRaised.copy(alpha = 0.96f))
            .border(1.dp, WarpColors.Hairline, shape)
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

private fun androidx.compose.foundation.lazy.LazyListScope.minePage(
    subs: SubsState,
    running: Boolean,
    actions: ConfigsActions,
    onAdd: (AddKind) -> Unit,
    expanded: List<String>,
    onFold: (String) -> Unit,
) {
    if (subs.configs.isEmpty() && subs.subscriptions.isEmpty()) {
        item {
            GlassCard(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp)) {
                Text(stringResource(R.string.configs_empty), style = MaterialTheme.typography.titleSmall, color = WarpColors.InkMuted)
                Spacer(Modifier.height(4.dp))
                Text(stringResource(R.string.configs_empty_hint), style = MaterialTheme.typography.bodySmall, color = WarpColors.InkFaint)
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SmallAction(GlyphKind.Plug, stringResource(R.string.configs_menu_add_sub)) { onAdd(AddKind.Subscription) }
                    SmallAction(GlyphKind.Copy, stringResource(R.string.configs_paste)) { onAdd(AddKind.Config) }
                }
            }
        }
        return
    }
    if (subs.configs.isNotEmpty()) {
        item {
            ConfigRow(
                title = stringResource(R.string.configs_auto),
                subtitle = stringResource(R.string.configs_auto_desc),
                selected = subs.selected == null,
                live = running && subs.selected == null,
                result = null,
                onClick = { actions.use(null) },
            )
            Spacer(Modifier.height(6.dp))
        }
    }
    val bySource = subs.configs.groupBy { it.source }
    subs.subscriptions.forEach { sub ->
        val configs = bySource[sub.id].orEmpty()
        val open = sub.id in expanded
        item(key = "sub-" + sub.id) {
            SubscriptionStrip(
                sub = sub,
                count = configs.size,
                updating = sub.id in subs.updating,
                testing = subs.testing.isNotEmpty(),
                open = open,
                onFold = { onFold(sub.id) },
                actions = actions,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
            )
        }
        if (open) configItems(configs, subs, running, actions, group = sub.id)
    }
    bySource[UserConfig.MANUAL]?.let { manual ->
        val open = UserConfig.MANUAL in expanded
        item(key = "manual") {
            GroupHeader(
                title = stringResource(R.string.configs_manual_group),
                detail = stringResource(R.string.configs_sub_count, manual.size),
                open = open,
                onFold = { onFold(UserConfig.MANUAL) },
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
            )
        }
        if (open) configItems(manual, subs, running, actions, group = UserConfig.MANUAL)
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.configItems(
    configs: List<UserConfig>,
    subs: SubsState,
    running: Boolean,
    actions: ConfigsActions,
    group: String,
) {
    val ordered = configs.sortedWith(
        compareBy<UserConfig> { if (it.works) 0 else if (it.delayMs == null) 1 else 2 }
            .thenBy { it.delayMs ?: Long.MAX_VALUE },
    )
    items(ordered, key = { "cfg-$group-" + it.key }) { config ->
        ConfigRow(
            title = config.name,
            subtitle = config.link?.let { "${it.kind.name.lowercase()} · ${it.network}/${it.security}" } ?: "",
            selected = subs.selected == config.key,
            live = running && subs.selected == config.key,
            result = resultOf(config, config.key in subs.testing),
            onClick = { actions.use(config.key) },
            menu = { ConfigMenu(config, actions) },
            modifier = Modifier.padding(start = 12.dp),
        )
    }
}

/** A group's folding header, for configs added by hand. */
@Composable
private fun GroupHeader(title: String, detail: String, open: Boolean, onFold: () -> Unit, modifier: Modifier = Modifier) {
    GlassCard(
        modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        onClick = onFold,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall, color = WarpColors.Ink)
                Text(detail, style = MaterialTheme.typography.bodySmall, color = WarpColors.InkMuted)
            }
            FoldMark(open)
        }
    }
}

@Composable
private fun FoldMark(open: Boolean) {
    val turn by animateFloatAsState(if (open) 180f else 0f, tween(220), label = "fold")
    Glyph(GlyphKind.Chevron, WarpColors.InkMuted, Modifier.size(18.dp).rotate(90f + turn), strokeWidth = 2.dp)
}

// ---- Top menu ----

@Composable
private fun ScreenMenu(subs: SubsState, onAdd: (AddKind) -> Unit, actions: ConfigsActions) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    var open by remember { mutableStateOf(false) }
    val scanPrompt = stringResource(R.string.configs_scan_prompt)
    val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        result.contents?.takeIf { it.isNotBlank() }?.let(actions.add)
    }
    val noLink = stringResource(R.string.configs_clipboard_empty)
    val testing = subs.testing.isNotEmpty()
    Box {
        IconAction(onClick = { open = true }) { MenuMark(lines = true) }
        GlassMenu(open, onDismiss = { open = false }) {
            MenuItem(stringResource(R.string.configs_menu_add_sub)) { open = false; onAdd(AddKind.Subscription) }
            MenuItem(stringResource(R.string.configs_menu_add_config)) { open = false; onAdd(AddKind.Config) }
            MenuItem(stringResource(R.string.configs_menu_paste)) {
                open = false
                val text = clipboard.getText()?.text?.trim().orEmpty()
                if ("://" in text) actions.add(text) else Toast.makeText(context, noLink, Toast.LENGTH_SHORT).show()
            }
            MenuItem(stringResource(R.string.configs_menu_scan)) {
                open = false
                scanner.launch(
                    ScanOptions()
                        .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                        .setPrompt(scanPrompt)
                        .setBeepEnabled(false)
                        .setOrientationLocked(false),
                )
            }
            if (subs.subscriptions.isNotEmpty()) {
                MenuItem(stringResource(R.string.configs_update_all), enabled = subs.updating.isEmpty()) { open = false; actions.updateAll() }
            }
            if (subs.configs.isNotEmpty()) {
                MenuItem(stringResource(R.string.configs_ping_all), enabled = !testing) { open = false; actions.testAll(false) }
                MenuItem(stringResource(R.string.configs_speed_all), enabled = !testing) { open = false; actions.testAll(true) }
                MenuItem(stringResource(R.string.configs_remove_failed), enabled = subs.configs.any { it.failed }) { open = false; actions.removeFailed() }
            }
        }
    }
}

@Composable
internal fun GlassMenu(open: Boolean, onDismiss: () -> Unit, content: @Composable () -> Unit) {
    DropdownMenu(
        expanded = open,
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(18.dp),
        containerColor = WarpColors.SurfaceRaised,
    ) {
        content()
    }
}

@Composable
internal fun MenuItem(text: String, enabled: Boolean = true, checked: Boolean? = null, tint: Color = WarpColors.Ink, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(text, style = MaterialTheme.typography.bodyLarge, color = tint) },
        onClick = onClick,
        enabled = enabled,
        trailingIcon = checked?.let { on -> { if (on) Glyph(GlyphKind.Check, WarpColors.Control, Modifier.size(16.dp)) } },
    )
}

// ---- Subscriptions ----

/** One subscription as a strip: its name, a bar of what is used, and what is left. */
@Composable
private fun SubscriptionStrip(
    sub: Subscription,
    count: Int,
    updating: Boolean,
    testing: Boolean,
    open: Boolean,
    onFold: () -> Unit,
    actions: ConfigsActions,
    modifier: Modifier = Modifier,
) {
    val usage = sub.usage
    val fraction = usage?.takeIf { it.total > 0 }?.let { (it.used.toFloat() / it.total).coerceIn(0f, 1f) }
    val daysLeft = usage?.takeIf { it.expire > 0 }?.let { ((it.expire * 1000 - System.currentTimeMillis()) / DAY_MS).coerceAtLeast(0) }
    val tint = when {
        sub.error != null -> WarpColors.Rose
        (fraction ?: 0f) > 0.9f || (daysLeft != null && daysLeft <= 3) -> WarpColors.Amber
        else -> WarpColors.Mint
    }
    GlassCard(
        modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        contentPadding = PaddingValues(start = 16.dp, end = 4.dp, top = 10.dp, bottom = 12.dp),
        onClick = onFold,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(sub.name, style = MaterialTheme.typography.titleSmall, color = WarpColors.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    stripLine(sub, count, updating, usage?.let { if (it.total > 0) it.total - it.used else null }, daysLeft),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (sub.error != null && !updating) WarpColors.Rose else WarpColors.InkMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (updating) {
                CircularProgressIndicator(Modifier.size(18.dp), color = WarpColors.Control, strokeWidth = 2.dp)
                Spacer(Modifier.width(11.dp))
            }
            FoldMark(open)
            SubscriptionMenu(sub, updating, testing, actions)
        }
        Spacer(Modifier.height(8.dp))
        Box(
            Modifier.padding(end = 12.dp).fillMaxWidth().height(5.dp).clip(RoundedCornerShape(50)).background(WarpColors.Ink.copy(alpha = 0.08f)),
        ) {
            Box(Modifier.fillMaxWidth(fraction ?: if (usage != null) 0f else 1f).height(5.dp).clip(RoundedCornerShape(50)).background(tint.copy(alpha = if (fraction == null) 0.35f else 1f)))
        }
    }
}

@Composable
private fun stripLine(sub: Subscription, count: Int, updating: Boolean, bytesLeft: Long?, daysLeft: Long?): String {
    if (updating) return stringResource(R.string.configs_sub_updating)
    sub.error?.let { return stringResource(R.string.subs_failed, it) }
    val parts = buildList {
        add(stringResource(R.string.configs_sub_count, count))
        add(bytesLeft?.let { stringResource(R.string.configs_sub_left, Formats.bytes(it.coerceAtLeast(0))) } ?: stringResource(R.string.configs_sub_unlimited))
        daysLeft?.let { add(stringResource(R.string.configs_sub_days_left, it.toInt())) }
    }
    return parts.joinToString(" · ")
}

@Composable
private fun SubscriptionMenu(sub: Subscription, updating: Boolean, testing: Boolean, actions: ConfigsActions) {
    val showQr = LocalShowQr.current
    val clipboard = LocalClipboardManager.current
    var open by remember { mutableStateOf(false) }
    Box {
        IconAction(onClick = { open = true }) { MenuMark(lines = false) }
        GlassMenu(open, onDismiss = { open = false }) {
            MenuItem(stringResource(R.string.configs_menu_update), enabled = !updating) { open = false; actions.updateSubscription(sub.id) }
            MenuItem(stringResource(R.string.configs_menu_ping), enabled = !testing) { open = false; actions.testSubscription(sub.id, false) }
            MenuItem(stringResource(R.string.configs_menu_speed), enabled = !testing) { open = false; actions.testSubscription(sub.id, true) }
            MenuItem(stringResource(R.string.configs_sub_auto), checked = sub.autoUpdate) { open = false; actions.setAutoUpdate(sub.id, !sub.autoUpdate) }
            MenuItem(stringResource(R.string.configs_menu_qr)) { open = false; showQr(sub.name to sub.url) }
            MenuItem(stringResource(R.string.configs_menu_copy_link)) { open = false; clipboard.setText(AnnotatedString(sub.url)) }
            MenuItem(stringResource(R.string.configs_menu_delete), tint = WarpColors.Rose) { open = false; actions.removeSubscription(sub.id) }
        }
    }
}

// ---- Configs ----

/** A test result as text and colour. */
internal data class Result(val text: String, val tint: Color)

@Composable
private fun resultOf(config: UserConfig, testing: Boolean): Result? = when {
    testing -> Result("…", WarpColors.InkFaint)
    config.failed -> Result(stringResource(R.string.configs_failed), WarpColors.Rose)
    config.delayMs == null -> null
    else -> {
        val delay = config.delayMs
        val speed = config.kbps?.takeIf { it > 0 }?.let { " · " + Formats.rate(it * 1000).let { (v, u) -> "$v $u" } }.orEmpty()
        Result("$delay ms$speed", if (delay < 800) WarpColors.Mint else if (delay < 2000) WarpColors.Amber else WarpColors.Rose)
    }
}

@Composable
internal fun ConfigRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    live: Boolean,
    result: Result?,
    onClick: () -> Unit,
    menu: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(16.dp)
    val edge = when {
        live -> WarpColors.Mint.copy(alpha = 0.6f)
        selected -> WarpColors.Control.copy(alpha = 0.45f)
        else -> WarpColors.Hairline
    }
    Row(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 3.dp)
            .clip(shape)
            .background(if (selected) WarpColors.Control.copy(alpha = 0.10f) else WarpColors.Surface.copy(alpha = 0.55f))
            .border(1.dp, edge, shape)
            .clickable(role = Role.RadioButton, onClick = onClick)
            .padding(start = 12.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioDot(selected, if (live) WarpColors.Mint else WarpColors.Control)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = WarpColors.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (subtitle.isNotEmpty()) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = WarpColors.InkFaint, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        if (result != null) {
            Spacer(Modifier.width(8.dp))
            Text(result.text, style = MonoStyle, color = result.tint, maxLines = 1)
        }
        if (menu != null) menu() else Spacer(Modifier.width(8.dp))
    }
}

@Composable
private fun ConfigMenu(config: UserConfig, actions: ConfigsActions) {
    val showQr = LocalShowQr.current
    val clipboard = LocalClipboardManager.current
    var open by remember { mutableStateOf(false) }
    Box {
        IconAction(onClick = { open = true }) { MenuMark(lines = false) }
        GlassMenu(open, onDismiss = { open = false }) {
            MenuItem(stringResource(R.string.configs_menu_test)) { open = false; actions.testOne(config.key) }
            MenuItem(stringResource(R.string.configs_menu_qr)) { open = false; showQr(config.name to config.raw) }
            MenuItem(stringResource(R.string.configs_menu_copy_link)) { open = false; clipboard.setText(AnnotatedString(config.raw)) }
            MenuItem(stringResource(R.string.configs_menu_delete), tint = WarpColors.Rose) { open = false; actions.removeConfig(config.key) }
        }
    }
}

// ---- Public pool ----

/** Automatic, or one config picked by hand; either way its link never leaves the app. */
private fun LazyListScope.publicItems(
    pool: List<PublicNames.Listed>,
    live: String?,
    pinned: String?,
    onPick: (String?) -> Unit,
) {
    item(key = "pool-note") {
        Text(
            stringResource(if (pool.isEmpty()) R.string.configs_pool_empty else R.string.configs_pool_note),
            style = MaterialTheme.typography.bodySmall,
            color = WarpColors.InkFaint,
            modifier = Modifier.padding(horizontal = 26.dp, vertical = 10.dp),
        )
    }
    if (pool.isNotEmpty()) {
        item(key = "pool-auto") {
            ConfigRow(
                title = stringResource(R.string.protocol_auto),
                subtitle = stringResource(R.string.configs_public_auto_hint),
                selected = pinned == null,
                live = false,
                result = null,
                onClick = { onPick(null) },
            )
        }
    }
    items(pool, key = { "pool-" + it.id.ifEmpty { it.name } }) { listed ->
        ConfigRow(
            title = listed.name,
            subtitle = if (listed.kbps > 0) "${listed.kbps} KB/s" else "",
            selected = pinned != null && listed.id == pinned,
            live = listed.name == live,
            result = Result("${listed.delayMs} ms", if (listed.delayMs < 800) WarpColors.Mint else WarpColors.Amber),
            onClick = { onPick(listed.id) },
        )
    }
}

private const val POOL_REFRESH_MS = 15_000L

@Composable
private fun PublicPoolCard(inUse: Boolean, modifier: Modifier = Modifier) {
    GlassCard(modifier.fillMaxWidth(), accent = if (inUse) WarpColors.Mint else null) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Glyph(GlyphKind.V2Ray, WarpColors.InkMuted, Modifier.size(22.dp))
            Spacer(Modifier.width(12.dp))
            Text(stringResource(R.string.configs_public_title), style = MaterialTheme.typography.titleSmall, color = WarpColors.Ink, modifier = Modifier.weight(1f))
        }
        Spacer(Modifier.height(8.dp))
        Text(stringResource(R.string.configs_public_desc), style = MaterialTheme.typography.bodySmall, color = WarpColors.InkMuted)
        Spacer(Modifier.height(8.dp))
        Text(stringResource(R.string.configs_public_how), style = MaterialTheme.typography.bodySmall, color = WarpColors.InkFaint)
    }
}

// ---- Connect ----

/**
 * The tab's own connect control, as wide as the tab bar under it: what the
 * connection is doing and over which config, and a round button larger
 * than the strip, half over its end.
 */
@Composable
internal fun ConnectBar(
    state: ConnectionState,
    pingMs: Long?,
    config: String,
    enabled: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val connected = state is ConnectionState.Connected
    val busy = state.isBusy
    val engaged = connected || busy
    val tint = when {
        connected -> WarpColors.Mint
        busy -> WarpColors.Amber
        else -> WarpColors.Control
    }
    val status = when {
        connected -> stringResource(R.string.configs_status_connected) + (pingMs?.let { " · $it ms" } ?: "")
        busy -> stringResource(R.string.configs_status_connecting)
        state is ConnectionState.Failed -> stringResource(R.string.configs_status_failed)
        else -> stringResource(R.string.configs_status_off)
    }
    val pill = RoundedCornerShape(50)
    Box(modifier.height(BUTTON_SIZE)) {
        Row(
            Modifier
                .align(Alignment.CenterStart)
                .fillMaxWidth()
                .padding(end = BUTTON_SIZE / 2)
                .height(BAR_HEIGHT)
                .shadow(18.dp, pill, ambientColor = WarpColors.Shadow, spotColor = WarpColors.Shadow)
                .clip(pill)
                // Solid colours only: stacked translucent layers drew parts of
                // this bar and its button blank on some phones.
                .background(lerp(WarpColors.SurfaceRaised, tint, if (engaged) 0.12f else 0.04f))
                .border(1.dp, lerp(WarpColors.SurfaceRaised, tint, 0.45f), pill)
                .padding(start = 18.dp, end = BUTTON_SIZE / 2 + 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(status, style = MaterialTheme.typography.titleSmall, color = WarpColors.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(config, style = MaterialTheme.typography.bodySmall, color = WarpColors.InkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        val live = enabled || engaged
        val face = if (live) tint else lerp(WarpColors.SurfaceRaised, tint, 0.45f)
        Box(
            Modifier
                .align(Alignment.CenterEnd)
                .size(BUTTON_SIZE)
                .shadow(14.dp, CircleShape, ambientColor = WarpColors.Shadow, spotColor = WarpColors.Shadow)
                .clip(CircleShape)
                .background(if (connected) tint else lerp(WarpColors.SurfaceRaised, tint, 0.20f))
                .border(1.5.dp, lerp(WarpColors.SurfaceRaised, face, 0.7f), CircleShape)
                .clickable(enabled = live, role = Role.Button, onClick = onToggle),
            contentAlignment = Alignment.Center,
        ) {
            if (busy) CircularProgressIndicator(Modifier.size(BUTTON_SIZE - 6.dp), color = tint, strokeWidth = 2.5.dp)
            Glyph(GlyphKind.Power, if (connected) WarpColors.Void else face, Modifier.size(28.dp), strokeWidth = 2.4.dp)
        }
    }
}

private val BAR_HEIGHT = 56.dp
private val BUTTON_SIZE = 72.dp
private val TOOLBAR_HEIGHT = 58.dp
internal val BAR_ROOM = 84.dp

private val ConnectionState.isBusy: Boolean
    get() = this is ConnectionState.Preparing || this is ConnectionState.Scanning ||
        this is ConnectionState.Connecting || this is ConnectionState.Reconnecting || this is ConnectionState.Disconnecting

// ---- Adding ----

@Composable
private fun AddDialog(kind: AddKind, onAdd: (String) -> Unit, onDismiss: () -> Unit) {
    var text by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = WarpColors.SurfaceRaised,
        title = {
            Text(
                stringResource(if (kind == AddKind.Subscription) R.string.configs_menu_add_sub else R.string.configs_menu_add_config),
                style = MaterialTheme.typography.titleLarge,
                color = WarpColors.Ink,
            )
        },
        text = {
            FieldRow(
                title = stringResource(R.string.configs_add_title),
                value = text,
                onValueChange = { text = it },
                placeholder = if (kind == AddKind.Subscription) "https://…" else "vless://…",
                helper = stringResource(R.string.configs_add_helper),
            )
        },
        confirmButton = {
            TextButton(onClick = { if (text.isNotBlank()) onAdd(text) }, enabled = text.isNotBlank()) {
                Text(stringResource(R.string.configs_add), color = WarpColors.Control)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.configs_cancel), color = WarpColors.InkMuted) }
        },
    )
}

// ---- Small pieces ----

@Composable
internal fun SmallAction(glyph: GlyphKind, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    val shape = RoundedCornerShape(50)
    Row(
        Modifier
            .alpha(if (enabled) 1f else 0.4f)
            .clip(shape)
            .background(WarpColors.Ink.copy(alpha = 0.05f))
            .border(1.dp, WarpColors.Hairline, shape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Glyph(glyph, WarpColors.InkMuted, Modifier.size(15.dp))
        Spacer(Modifier.width(7.dp))
        Text(label, style = MaterialTheme.typography.labelLarge, color = WarpColors.Ink, maxLines = 1)
    }
}

@Composable
internal fun IconAction(enabled: Boolean = true, onClick: () -> Unit, content: @Composable () -> Unit) {
    Box(
        Modifier
            .size(40.dp)
            .alpha(if (enabled) 1f else 0.35f)
            .clip(CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

/** Three lines (the screen's menu) or three dots (a row's). */
@Composable
internal fun MenuMark(lines: Boolean) {
    val ink = WarpColors.InkMuted
    Canvas(Modifier.size(18.dp)) {
        val stroke = 2.dp.toPx()
        if (lines) {
            listOf(0.22f, 0.5f, 0.78f).forEach { y ->
                drawLine(ink, Offset(size.width * 0.1f, size.height * y), Offset(size.width * 0.9f, size.height * y), stroke, StrokeCap.Round)
            }
        } else {
            listOf(0.2f, 0.5f, 0.8f).forEach { y ->
                drawCircle(ink, radius = stroke * 0.85f, center = Offset(size.width / 2, size.height * y))
            }
        }
    }
}

private const val DAY_MS = 86_400_000L
