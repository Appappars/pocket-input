package dev.pocketinput

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import dev.pocketinput.agent.AgentTransport
import dev.pocketinput.data.SettingsState
import dev.pocketinput.data.SettingsStore
import dev.pocketinput.hid.HidTransport
import dev.pocketinput.hid.LinkCause
import dev.pocketinput.hid.LinkSnapshot
import dev.pocketinput.hid.LinkState
import dev.pocketinput.service.ControlRoute
import dev.pocketinput.service.PocketInputService
import dev.pocketinput.ui.connect.ConnectScreen
import dev.pocketinput.ui.link.DiagnosticsScreen
import dev.pocketinput.ui.pointer.optical.OpticalPointerRoute
import dev.pocketinput.ui.pointer.rememberPointerCalibration
import dev.pocketinput.ui.pointer.spatial.SpatialPointerRoute
import dev.pocketinput.ui.settings.SettingsScreen
import dev.pocketinput.ui.snip.WindowsSnipOverlay
import dev.pocketinput.ui.snip.WindowsSnipProgress
import dev.pocketinput.ui.theme.PocketInputTheme
import dev.pocketinput.ui.workspace.ControlWorkspace
import dev.pocketinput.ui.workspace.WorkspaceContent
import dev.pocketinput.ui.workspace.WorkspaceMode

class MainActivity : ComponentActivity() {
    private enum class Screen(val mode: WorkspaceMode? = null) {
        CONNECT, TRACKPAD(WorkspaceMode.BOARD), KEYBOARD(WorkspaceMode.INPUT), POINTER(WorkspaceMode.POINTER),
        SPATIAL_POINTER, OPTICAL_POINTER, SETTINGS, DIAGNOSTICS,
    }

    private lateinit var store: SettingsStore
    private var service: PocketInputService? by mutableStateOf(null)
    private var serviceBound = false
    private var visible = false
    private var controlActive = false
    private var permissionGranted by mutableStateOf(false)
    private var permissionSettingsRequired by mutableStateOf(false)
    private var serviceStartFailed by mutableStateOf(false)
    private var servicePaused by mutableStateOf(false)
    private var showNotificationPermission by mutableStateOf(false)
    private var advertisePermission by mutableStateOf(false)

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val connected = (binder as PocketInputService.LocalBinder).service
            service = connected
            serviceStartFailed = false
            connected.setControlActive(controlActive)
            connected.transport.refreshBluetooth()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
        }

        override fun onBindingDied(name: ComponentName?) {
            unbind()
            serviceStartFailed = true
        }
    }

    private val requestBluetooth = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        refreshPermission()
        if (permissionGranted && !servicePaused) startServiceAndBind()
    }

    private val requestAdvertise = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        advertisePermission = AgentTransport.hasAdvertisePermission(this)
        service?.transport?.refreshBluetooth()
    }

    private val requestNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        showNotificationPermission = needsNotificationPermission()
        service?.refreshNotification()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = SettingsStore(this)

        setContent {
            var settings by remember { mutableStateOf(store.load()) }
            var screenName by rememberSaveable { mutableStateOf(Screen.CONNECT.name) }
            var controlScreenName by rememberSaveable { mutableStateOf(Screen.KEYBOARD.name) }
            var lastNonPointerName by rememberSaveable { mutableStateOf(Screen.KEYBOARD.name) }
            var showPointerKeyboard by rememberSaveable { mutableStateOf(false) }
            var connectionFromWorkspace by rememberSaveable { mutableStateOf(false) }
            var settingsFromConnection by rememberSaveable { mutableStateOf(false) }
            var holdConnectionOpen by rememberSaveable { mutableStateOf(false) }
            var lastPeer by rememberSaveable { mutableStateOf<String?>(null) }
            var lastPeerRoute by rememberSaveable { mutableStateOf<String?>(null) }
            var calibrationVisible by remember { mutableStateOf(false) }
            val ime = LocalSoftwareKeyboardController.current
            val transport = service?.transport
            val route = transport?.route
            val lastNonPointer = Screen.valueOf(lastNonPointerName)
            val screen = Screen.valueOf(screenName)
            val controlScreen = Screen.valueOf(controlScreenName)
            val pointerGeometry = transport?.geometry
            val pointerCalibration = rememberPointerCalibration(pointerGeometry, transport, screen == Screen.POINTER)
            val link = when {
                !permissionGranted -> LinkSnapshot(state = LinkState.NEEDS_PERMISSION)
                serviceStartFailed -> LinkSnapshot(state = LinkState.FAILED, cause = LinkCause.SERVICE_FAILED)
                transport != null -> transport.link
                servicePaused -> LinkSnapshot(state = LinkState.STOPPED)
                else -> LinkSnapshot(state = LinkState.INIT)
            }
            val connected = link.canSendInput
            val agentPairing = transport?.agentPairingInProgress == true
            val needsTransport = screen == Screen.DIAGNOSTICS ||
                screen == Screen.SPATIAL_POINTER || screen == Screen.OPTICAL_POINTER
            val showConnection = screen == Screen.CONNECT || (needsTransport && transport == null)
            val rememberedPeer = lastPeer.takeIf { route?.name == lastPeerRoute }
            val workspaceLink = if (link.peer.isNullOrBlank()) link.copy(peer = rememberedPeer) else link

            LaunchedEffect(connected, route, link.peer) {
                if (connected && route != null && !link.peer.isNullOrBlank()) {
                    lastPeer = link.peer
                    lastPeerRoute = route.name
                }
            }

            fun apply(next: SettingsState) {
                settings = next
                store.save(next)
            }

            fun goTo(target: Screen) {
                if (target == screen) return
                ime?.hide()
                if (screen == Screen.POINTER) {
                    showPointerKeyboard = false
                    calibrationVisible = false
                }
                if (target.mode != null) {
                    controlScreenName = target.name
                    if (target != Screen.POINTER) lastNonPointerName = target.name
                }
                if (target == Screen.CONNECT && screen.mode != null) {
                    connectionFromWorkspace = true
                    holdConnectionOpen = true
                }
                if (target == Screen.DIAGNOSTICS) holdConnectionOpen = true
                if (target == Screen.SETTINGS) {
                    settingsFromConnection = showConnection
                    if (settingsFromConnection) holdConnectionOpen = true
                }
                screenName = target.name
            }

            LaunchedEffect(connected) {
                if (!connected) {
                    showPointerKeyboard = false
                    ime?.hide()
                }
            }

            BackHandler(
                enabled = (showConnection && (agentPairing || connectionFromWorkspace)) ||
                    (!showConnection && screen != Screen.TRACKPAD),
            ) {
                if (showConnection && agentPairing) {
                    transport?.cancelAgentPairing()
                    return@BackHandler
                }
                if (screen == Screen.POINTER && showPointerKeyboard) {
                    showPointerKeyboard = false
                    ime?.hide()
                    return@BackHandler
                }
                goTo(
                    when {
                        showConnection -> controlScreen
                        screen == Screen.DIAGNOSTICS -> Screen.CONNECT
                        screen == Screen.SETTINGS && settingsFromConnection -> Screen.CONNECT
                        screen == Screen.KEYBOARD -> Screen.TRACKPAD
                        screen == Screen.POINTER -> lastNonPointer
                        else -> controlScreen
                    },
                )
            }

            PocketInputTheme(theme = settings.theme) {
                val background = MaterialTheme.colorScheme.background
                LaunchedEffect(background) {
                    window.statusBarColor = background.toArgb()
                    window.navigationBarColor = background.toArgb()
                    val light = background.luminance() > 0.5f
                    WindowCompat.getInsetsController(window, window.decorView).apply {
                        isAppearanceLightStatusBars = light
                        isAppearanceLightNavigationBars = light
                    }
                }
                Surface(modifier = Modifier.fillMaxSize(), color = background) {
                    if (showConnection) {
                        ConnectScreen(
                            link = workspaceLink,
                            permissionSettingsRequired = permissionSettingsRequired,
                            onRequestPermission = { requestBluetoothAccess(permissionSettingsRequired, requestBluetooth) },
                            onOpenBluetoothSettings = { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) },
                            onRetry = ::retryConnection,
                            onConnected = { if (connected) goTo(controlScreen) },
                            onBack = if (connectionFromWorkspace) ({ goTo(controlScreen) }) else null,
                            onStopSession = if (transport != null &&
                                link.state != LinkState.STOPPED && link.state != LinkState.NEEDS_PERMISSION &&
                                link.cause != LinkCause.SERVICE_FAILED
                            ) ({ service?.stopSession() }) else null,
                            route = transport?.route,
                            onSelectRoute = { next ->
                                if (transport != null && transport.route != next) {
                                    holdConnectionOpen = false
                                    lastPeer = null
                                    lastPeerRoute = null
                                    transport.select(next)
                                    if (servicePaused || !permissionGranted) retryConnection()
                                }
                            },
                            hasAgentKey = transport?.hasAgentKey == true,
                            pairingInProgress = agentPairing,
                            onPairAgent = { key ->
                                if (transport?.pairAgent(key) == true) {
                                    if (servicePaused) retryConnection()
                                    true
                                } else false
                            },
                            onCancelPairing = { transport?.cancelAgentPairing() },
                            onEnableBle = if (advertisePermission) null else ({ requestBleAdvertising(requestAdvertise) }),
                            autoOpenControls = !holdConnectionOpen,
                            onDiagnostics = if (transport != null) ({ goTo(Screen.DIAGNOSTICS) }) else null,
                            onSettings = { goTo(Screen.SETTINGS) },
                        )
                    } else {
                        when (screen) {
                            Screen.KEYBOARD, Screen.TRACKPAD, Screen.POINTER -> ControlWorkspace(
                                link = workspaceLink,
                                route = route,
                                mode = checkNotNull(screen.mode),
                                onSelectMode = { mode -> goTo(Screen.entries.single { it.mode == mode }) },
                                onOpenSettings = { goTo(Screen.SETTINGS) },
                                onOpenConnection = { goTo(Screen.CONNECT) },
                                onOpenWindowsSnipping = { transport?.openWindowsSnipping(link.sessionId) },
                                snipProgress = { WindowsSnipProgress(transport) },
                                calibrationVisible = calibrationVisible,
                                pointerKeyboard = showPointerKeyboard,
                                pointerKeyboardCorner = settings.pointerKeyboardCorner,
                                onTogglePointerKeyboard = {
                                    showPointerKeyboard = it
                                    if (!it) ime?.hide()
                                },
                            ) {
                                WorkspaceContent(
                                    mode = checkNotNull(screen.mode),
                                    transport = transport,
                                    link = workspaceLink,
                                    settings = settings,
                                    calibration = pointerCalibration,
                                    showPointerKeyboard = showPointerKeyboard,
                                    onLayoutChange = { layout -> apply(settings.copy(layout = layout)) },
                                    onRelativePointerChange = { enabled -> apply(settings.copy(relativePointer = enabled)) },
                                    onOpenCamera = { goTo(Screen.SPATIAL_POINTER) },
                                    onOpenOptical = { goTo(Screen.OPTICAL_POINTER) },
                                    onConnect = { goTo(Screen.CONNECT) },
                                    onRetry = ::retryConnection,
                                    onCalibrationVisibilityChanged = { showing ->
                                        calibrationVisible = showing
                                        if (showing) {
                                            showPointerKeyboard = false
                                            ime?.hide()
                                        }
                                    },
                                )
                            }

                            Screen.SPATIAL_POINTER -> SpatialPointerRoute(
                                checkNotNull(transport), pointerGeometry, onCalibrated = pointerCalibration::clear,
                                onOpenOptical = ({ goTo(Screen.OPTICAL_POINTER) }).takeIf { pointerGeometry?.opticalReference == true },
                                onClose = { goTo(Screen.POINTER) },
                            )

                            Screen.OPTICAL_POINTER -> OpticalPointerRoute(checkNotNull(transport), pointerGeometry) { goTo(Screen.POINTER) }

                            Screen.DIAGNOSTICS -> DiagnosticsScreen(
                                transport = checkNotNull(transport),
                                onBack = { goTo(Screen.CONNECT) },
                                onOpenConnection = { goTo(Screen.CONNECT) },
                                onStopSession = { service?.stopSession() },
                                onEnableNotifications = if (showNotificationPermission) ({ requestNotificationAccess(requestNotifications) }) else null,
                            )

                            Screen.SETTINGS -> SettingsScreen(
                                state = settings,
                                onChange = { next -> apply(next) },
                                onBack = { goTo(if (settingsFromConnection) Screen.CONNECT else controlScreen) },
                            )

                            Screen.CONNECT -> Unit
                        }
                    }
                    WindowsSnipOverlay(this@MainActivity, transport)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        visible = true
        servicePaused = PocketInputService.isPaused(this)
        refreshPermission()
        if (permissionGranted && !servicePaused && service == null && !serviceBound && !serviceStartFailed) {
            startServiceAndBind()
        }
    }

    override fun onResume() {
        super.onResume()
        val wasGranted = permissionGranted
        refreshPermission()
        showNotificationPermission = needsNotificationPermission()
        advertisePermission = AgentTransport.hasAdvertisePermission(this)
        if (permissionGranted && !wasGranted && !servicePaused) startServiceAndBind()
        controlActive = true
        service?.setControlActive(controlActive)
        service?.transport?.refreshBluetooth()
        service?.refreshNotification()
    }

    override fun onPause() {
        controlActive = false
        service?.setControlActive(controlActive)
        super.onPause()
    }

    override fun onStop() {
        visible = false
        super.onStop()
    }

    override fun onDestroy() {
        unbind()
        super.onDestroy()
    }

    private fun refreshPermission() {
        val allowedBefore = permissionGranted
        permissionGranted = HidTransport.hasBluetoothPermission(this)
        permissionSettingsRequired = !permissionGranted && requiresBluetoothSettings()
        if (permissionGranted && !allowedBefore && service == null) {
            serviceStartFailed = false
        }
    }

    private fun retryConnection() {
        val current = service?.transport
        if (current == null || current.link.state == LinkState.STOPPED ||
            current.link.cause == LinkCause.SERVICE_FAILED) {
            startServiceAndBind()
        } else {
            current.retry()
        }
    }

    private fun startServiceAndBind() {
        if (!permissionGranted || !visible) return
        servicePaused = false
        serviceStartFailed = try {
            ContextCompat.startForegroundService(this, serviceIntent())
            if (!serviceBound) serviceBound = bindService(serviceIntent(), connection, Context.BIND_AUTO_CREATE)
            !serviceBound
        } catch (_: SecurityException) {
            true
        } catch (_: IllegalStateException) {
            true
        }
        service?.setControlActive(controlActive)
    }

    private fun unbind() {
        if (serviceBound) {
            unbindService(connection)
            serviceBound = false
        }
        service = null
    }

    private fun serviceIntent() = Intent(this, PocketInputService::class.java)

}
