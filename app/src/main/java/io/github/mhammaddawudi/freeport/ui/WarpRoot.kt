package io.github.mhammaddawudi.freeport.ui

import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.delay
import androidx.compose.runtime.rememberCoroutineScope
import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.mhammaddawudi.freeport.core.ConnectionState
import io.github.mhammaddawudi.freeport.core.isEngaged
import io.github.mhammaddawudi.freeport.data.Protocol
import io.github.mhammaddawudi.freeport.ui.components.WarpTab
import io.github.mhammaddawudi.freeport.ui.components.FloatingTabBar
import io.github.mhammaddawudi.freeport.ui.components.UpdateDialog
import io.github.mhammaddawudi.freeport.ui.components.isShown
import io.github.mhammaddawudi.freeport.data.AppLanguage
import io.github.mhammaddawudi.freeport.ui.screens.AppPickerScreen
import io.github.mhammaddawudi.freeport.ui.screens.HomeScreen
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.haze
import dev.chrisbanes.haze.hazeChild
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import io.github.mhammaddawudi.freeport.ui.components.liquidGlass
import io.github.mhammaddawudi.freeport.ui.screens.BrandBar
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import io.github.mhammaddawudi.freeport.ui.screens.ConfigsActions
import io.github.mhammaddawudi.freeport.ui.screens.ConfigsScreen
import io.github.mhammaddawudi.freeport.ui.screens.DnsScreen
import io.github.mhammaddawudi.freeport.ui.screens.LogsScreen
import io.github.mhammaddawudi.freeport.ui.screens.SettingsScreen
import io.github.mhammaddawudi.freeport.ui.theme.WarpColors
import io.github.mhammaddawudi.freeport.ui.theme.Tones

@Composable
fun WarpRoot(viewModel: WarpViewModel = viewModel()) {
    val engineState by viewModel.state.collectAsStateWithLifecycle()
    // A session closing shows as off at once: its capture is already gone,
    // and the seconds its clients take to stop are not the user's to wait on.
    val state = if (engineState is ConnectionState.Disconnecting) ConnectionState.Idle else engineState
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val reach by viewModel.reach.collectAsStateWithLifecycle()
    val probing by viewModel.probing.collectAsStateWithLifecycle()
    val identity by viewModel.identity.collectAsStateWithLifecycle()
    val logs by viewModel.logs.collectAsStateWithLifecycle()
    val coreVersion by viewModel.coreVersion.collectAsStateWithLifecycle()
    val traffic by viewModel.traffic.collectAsStateWithLifecycle()
    val pingMs by viewModel.pingMs.collectAsStateWithLifecycle()
    val update by viewModel.update.collectAsStateWithLifecycle()
    val subs by viewModel.subs.collectAsStateWithLifecycle()
    val dnsServers by viewModel.dnsServers.collectAsStateWithLifecycle()
    val dnsScan by viewModel.dnsScan.collectAsStateWithLifecycle()
    val activeConfig by io.github.mhammaddawudi.freeport.core.subs.ActiveConfig.name.collectAsStateWithLifecycle()
    val toggleRef = remember { arrayOf<(Protocol) -> Unit>({}) }
    val configsActions = remember(viewModel) {
        ConfigsActions(
            toggle = { toggleRef[0](it) },
            add = viewModel::addConfigs,
            updateSubscription = viewModel::updateSubscription,
            updateAll = viewModel::updateAllSubscriptions,
            removeSubscription = viewModel::removeSubscription,
            setAutoUpdate = viewModel::setSubscriptionAutoUpdate,
            removeConfig = viewModel::removeConfig,
            removeFailed = viewModel::removeFailedConfigs,
            testAll = viewModel::testConfigs,
            testOne = viewModel::testConfig,
            testSubscription = viewModel::testSubscription,
            publicConfigs = viewModel::publicConfigs,
            use = viewModel::useConfig,
            pinnedPublic = viewModel::pinnedPublic,
            pinPublic = viewModel::pinPublic,
        )
    }

    val context = LocalContext.current
    var tab by rememberSaveable { mutableStateOf(WarpTab.Home) }
    // The way in from the home screen leads to the public pool, not the last page used.
    var publicFirst by rememberSaveable { mutableStateOf(false) }
    var configsSeen by rememberSaveable { mutableStateOf(viewModel.configsSeen) }
    LaunchedEffect(tab) {
        if (tab == WarpTab.Configs && !configsSeen) {
            viewModel.configsSeen = true
            configsSeen = true
        }
    }
    var appPickerOpen by rememberSaveable { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }
    val tone = Tones.of(state)

    LaunchedEffect(Unit) {
        viewModel.messages.collect { snackbar.showSnackbar(it) }
    }

    // Consent is asked in sequence — notifications first, then VPN — because
    // two system dialogs launched together cancel one another.
    val vpnLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) viewModel.connect() else viewModel.onVpnPermissionDenied()
    }
    val startVpn: () -> Unit = {
        val consent = if (viewModel.needsVpnConsent) VpnService.prepare(context) else null
        if (consent != null) vpnLauncher.launch(consent) else viewModel.connect()
    }
    var askedNotifications by rememberSaveable { mutableStateOf(false) }
    val notificationLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        startVpn()
    }
    val requestConnect: () -> Unit = {
        val needsNotifications = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        if (needsNotifications && !askedNotifications) {
            askedNotifications = true
            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startVpn()
        }
    }
    // Home, the V2Ray tab and the DNS tab each have their own button. The one whose
    // protocol is running holds the connection; pressing the other's hands
    // the connection over (the running one is closed first) rather than
    // mixing the two.
    val uiScope = rememberCoroutineScope()
    val toggleFor: (Protocol) -> Unit = { target ->
        val current = viewModel.state.value
        val running = viewModel.settings.value.protocol
        when {
            // Closing behind the scenes: a press already counts as the next connect.
            // The service takes itself down once the old session is gone, so
            // the new one is started just after that, not into a closing service.
            current is ConnectionState.Disconnecting -> {
                viewModel.setActiveProtocol(target)
                uiScope.launch {
                    viewModel.state.first { it !is ConnectionState.Disconnecting }
                    delay(SERVICE_SETTLE_MS)
                    requestConnect()
                }
            }
            current.isEngaged && running == target -> viewModel.disconnect()
            current.isEngaged -> {
                viewModel.setActiveProtocol(target)
                viewModel.reconnect()
            }
            else -> {
                viewModel.setActiveProtocol(target)
                requestConnect()
            }
        }
    }
    val onToggle: () -> Unit = { toggleFor(viewModel.settings.value.homeProtocol) }
    toggleRef[0] = toggleFor

    val top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    // Every tab scrolls under the fixed glass bar at the top.
    val contentPadding = PaddingValues(top = top + TOP_BAR_HEIGHT + 4.dp, bottom = bottom + 104.dp)
    // The app picker covers the bar, so it keeps the plain inset.
    val pickerPadding = PaddingValues(top = top + 8.dp, bottom = bottom + 104.dp)
    val haze = remember { HazeState() }
    val density = LocalDensity.current
    var tabBarWidth by remember { mutableStateOf(0.dp) }
    // Blurred behind the update dialog (Android 12+; older phones get the dim alone).
    val asking = isShown(update)

    Box(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().then(if (asking) Modifier.blur(18.dp) else Modifier)) {
            Box(Modifier.fillMaxSize().haze(haze)) {
            // A plain ground: the app is quiet, the state shows on the button.
            Box(Modifier.fillMaxSize().background(WarpColors.Void))

            AnimatedContent(
                targetState = tab,
                transitionSpec = {
                    (fadeIn(tween(280)) + scaleIn(tween(280), initialScale = 0.985f)) togetherWith fadeOut(tween(160))
                },
                label = "tab",
            ) { current ->
                when (current) {
                    WarpTab.Home -> HomeScreen(
                        // Home shows only its own session; one of another tab belongs there.
                        state = if (settings.protocol.hasOwnTab) ConnectionState.Idle else state,
                        settings = settings.copy(protocol = settings.homeProtocol),
                        isNativeCore = viewModel.isNativeCore,
                        traffic = traffic,
                        pingMs = pingMs,
                        onToggle = onToggle,
                        onSelectProtocol = viewModel::selectProtocol,
                        reach = reach,
                        probing = probing,
                        onOpenProtocols = viewModel::probeProtocols,
                        onRegionUnlock = viewModel::setRegionUnlock,
                        onSelectExitCountry = viewModel::selectExitCountry,
                        onOpenPublicConfigs = {
                            publicFirst = true
                            tab = WarpTab.Configs
                        },
                        contentPadding = contentPadding,
                    )
                    WarpTab.Configs -> ConfigsScreen(
                        subs = subs,
                        protocol = settings.protocol,
                        state = state,
                        pingMs = pingMs,
                        activeName = activeConfig,
                        actions = configsActions,
                        startOnPublic = publicFirst,
                        contentPadding = contentPadding,
                        barWidth = tabBarWidth,
                    )
                    WarpTab.Dns -> DnsScreen(
                        servers = dnsServers,
                        scan = dnsScan,
                        onScan = viewModel::toggleDnsScan,
                        protocol = settings.protocol,
                        state = state,
                        pingMs = pingMs,
                        onAdd = viewModel::addDnsServers,
                        onRemove = viewModel::removeDnsServer,
                        onSelect = viewModel::selectDnsServer,
                        onToggle = { toggleFor(Protocol.Dns) },
                        contentPadding = contentPadding,
                        barWidth = tabBarWidth,
                    )
                    WarpTab.Settings -> SettingsScreen(
                        state = state,
                        settings = settings,
                        identity = identity,
                        coreVersion = coreVersion,
                        isNativeCore = viewModel.isNativeCore,
                        bridgeName = viewModel.bridgeName,
                        onUpdateSettings = viewModel::updateSettings,
                        onSelectLanguage = { language ->
                            viewModel.selectLanguage(language)
                            // Resources are bound at creation, so the screen has
                            // to be built again in the new language.
                            (context as? android.app.Activity)?.recreate()
                        },
                        onReconnect = viewModel::reconnect,
                        onOpenAppPicker = { appPickerOpen = true },
                        contentPadding = contentPadding,
                    )
                    WarpTab.Logs -> LogsScreen(
                        lines = logs,
                        onClear = viewModel::clearLogs,
                        contentPadding = contentPadding,
                    )
                }
            }

            }

            if (!appPickerOpen) {
                // A floating capsule of liquid glass: the tabs scroll under it.
                val capsule = RoundedCornerShape(26.dp)
                BrandBar(
                    Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = top + 6.dp, start = 12.dp, end = 12.dp)
                        .shadow(18.dp, capsule, ambientColor = WarpColors.Shadow, spotColor = WarpColors.Shadow.copy(alpha = if (WarpColors.IsDark) 0.8f else 0.18f))
                        .clip(capsule)
                        .hazeChild(haze, glassStyle())
                        .liquidGlass(capsule, WarpColors.IsDark)
                        .height(TOP_BAR_HEIGHT - 8.dp)
                        .padding(horizontal = 10.dp),
                )
            }

            SnackbarHost(
                hostState = snackbar,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(start = 16.dp, end = 16.dp, bottom = 92.dp),
            ) { data ->
                Snackbar(
                    snackbarData = data,
                    containerColor = WarpColors.SurfaceRaised,
                    contentColor = WarpColors.Ink,
                )
            }

            // The picker is a full screen of its own: it covers the tab bar, and
            // the back gesture closes it rather than leaving the app.
            if (appPickerOpen) {
                BackHandler { appPickerOpen = false }
                AppPickerScreen(
                    selected = settings.tunneledApps,
                    onToggle = viewModel::toggleApp,
                    onClose = { appPickerOpen = false },
                    contentPadding = pickerPadding,
                )
            }

            if (!appPickerOpen) {
                FloatingTabBar(
                    selected = tab,
                    onSelect = {
                        publicFirst = false
                        tab = it
                    },
                    marked = if (configsSeen) emptySet() else setOf(WarpTab.Configs),
                    accent = WarpColors.Control,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(bottom = 16.dp)
                        .onSizeChanged { tabBarWidth = with(density) { it.width.toDp() } },
                )
            }
        }

        UpdateDialog(
            update = update,
            onDownload = viewModel::installUpdate,
            onLater = viewModel::postponeUpdate,
        )
    }
}


private val TOP_BAR_HEIGHT = 64.dp

/** Liquid glass: a light blur of what scrolls beneath, barely tinted, so it stays clear; a near-opaque tint where blur is unavailable. */
@Composable
private fun glassStyle(): HazeStyle = HazeStyle(
    backgroundColor = WarpColors.Void,
    tint = HazeTint(WarpColors.Surface.copy(alpha = if (WarpColors.IsDark) 0.32f else 0.38f)),
    blurRadius = 16.dp,
    noiseFactor = 0.04f,
    fallbackTint = HazeTint(WarpColors.Surface.copy(alpha = 0.94f)),
)

/** How long a closing VPN service is given to stop before the next session starts it again. */
private const val SERVICE_SETTLE_MS = 400L
