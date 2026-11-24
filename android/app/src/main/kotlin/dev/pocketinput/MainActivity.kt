package dev.pocketinput

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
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
import androidx.core.app.ActivityCompat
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
import dev.pocketinput.ui.keyboard.KeyboardScreen
import dev.pocketinput.ui.link.DiagnosticsScreen
import dev.pocketinput.ui.pointer.PointerScreen
import dev.pocketinput.ui.pointer.rememberPointerCalibration
import dev.pocketinput.ui.pointer.unavailablePointerStatus
import dev.pocketinput.ui.settings.SettingsScreen
import dev.pocketinput.ui.theme.PocketInputTheme
import dev.pocketinput.ui.trackpad.TrackpadScreen
import dev.pocketinput.ui.workspace.ControlWorkspace

class MainActivity : ComponentActivity() {
    private enum class Screen { CONNECT, TRACKPAD, KEYBOARD, POINTER, SETTINGS, DIAGNOSTICS }

    private lateinit var store: SettingsStore
    private var service: PocketInputService? by mutableStateOf(null)
    private var serviceBound = false
    private var visible = false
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
            connected.setControlVisible(visible)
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
        refreshNotificationPermission()
        service?.refreshNotification()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = SettingsStore(this)

        setContent {
            var settings by remember { mutableStateOf(store.load()) }
            var screenName by rememberSaveable { mutableStateOf(Screen.CONNECT.name) }
            var controlScreenName by rememberSaveable { mutableStateOf(Screen.KEYBOARD.name) }
            var connectionFromDiagnostics by rememberSaveable { mutableStateOf(false) }
            var connectionFromWorkspace by rememberSaveable { mutableStateOf(false) }
            val screen = Screen.valueOf(screenName)
            val controlScreen = Screen.valueOf(controlScreenName)
            val ime = LocalSoftwareKeyboardController.current
            val transport = service?.transport
            val pointerGeometry = transport?.geometry
            val pointerCalibration = rememberPointerCalibration(pointerGeometry)
            val link = when {
                !permissionGranted -> LinkSnapshot(state = LinkState.NEEDS_PERMISSION)
                serviceStartFailed -> LinkSnapshot(state = LinkState.FAILED, cause = LinkCause.SERVICE_FAILED)
                transport != null -> transport.link
                servicePaused -> LinkSnapshot(state = LinkState.STOPPED)
                else -> LinkSnapshot(state = LinkState.INIT)
            }
            val connected = link.isConnected && link.sessionId != 0L
            val agentPairing = transport?.agentPairingInProgress == true
            val controls = screen == Screen.TRACKPAD || screen == Screen.KEYBOARD
            val showConnection = screen == Screen.CONNECT || transport == null || (controls && !connected)

            fun apply(next: SettingsState) {
                settings = next
                store.save(next)
            }

            fun goTo(target: Screen) {
                if (target == screen) return
                if (screen == Screen.KEYBOARD) ime?.hide()
                if (target == Screen.TRACKPAD || target == Screen.KEYBOARD) {
                    controlScreenName = target.name
                }
                connectionFromDiagnostics = target == Screen.CONNECT && screen == Screen.DIAGNOSTICS
                connectionFromWorkspace = target == Screen.CONNECT && screen != Screen.DIAGNOSTICS
                screenName = target.name
            }

            LaunchedEffect(showConnection) {
                if (showConnection) ime?.hide()
            }

            BackHandler(
                enabled = (showConnection && (agentPairing || connectionFromDiagnostics || (connectionFromWorkspace && connected))) ||
                    (!showConnection && screen != Screen.TRACKPAD),
            ) {
                if (showConnection && agentPairing) {
                    transport?.cancelAgentPairing()
                    return@BackHandler
                }
                goTo(
                    when {
                        showConnection && connectionFromDiagnostics -> Screen.DIAGNOSTICS
                        screen == Screen.KEYBOARD -> Screen.TRACKPAD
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
                            link = link,
                            permissionSettingsRequired = permissionSettingsRequired,
                            onRequestPermission = ::requestBluetoothPermission,
                            onOpenBluetoothSettings = { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) },
                            onRetry = ::retryConnection,
                            onConnected = { if (connected) goTo(controlScreen) },
                            onBack = when {
                                connectionFromDiagnostics -> ({ goTo(Screen.DIAGNOSTICS) })
                                connectionFromWorkspace && connected -> ({ goTo(controlScreen) })
                                else -> null
                            },
                            onStopSession = if (transport != null &&
                                link.state != LinkState.STOPPED && link.state != LinkState.NEEDS_PERMISSION &&
                                link.cause != LinkCause.SERVICE_FAILED
                            ) ({ service?.stopSession() }) else null,
                            route = transport?.route,
                            onSelectRoute = { next ->
                                if (transport != null && transport.route != next) {
                                    connectionFromDiagnostics = false
                                    connectionFromWorkspace = false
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
                            onEnableBle = if (advertisePermission) null else ::enableBleFallback,
                            autoOpenControls = !connectionFromDiagnostics && !connectionFromWorkspace,
                        )
                    } else {
                        when (screen) {
                            Screen.KEYBOARD, Screen.TRACKPAD -> ControlWorkspace(
                                link = link,
                                inputSelected = screen == Screen.KEYBOARD,
                                onSelectInput = { input -> goTo(if (input) Screen.KEYBOARD else Screen.TRACKPAD) },
                                onOpenSettings = { goTo(Screen.SETTINGS) },
                                onOpenDiagnostics = { goTo(Screen.DIAGNOSTICS) },
                                onOpenConnection = { goTo(Screen.CONNECT) },
                                onOpenPointer = ({ goTo(Screen.POINTER) }).takeIf { transport.route == ControlRoute.AGENT },
                            ) {
                                if (screen == Screen.KEYBOARD) {
                                    KeyboardScreen(
                                        transport = transport,
                                        settings = settings,
                                        onLayoutChange = { layout -> apply(settings.copy(layout = layout)) },
                                    )
                                } else {
                                    TrackpadScreen(transport = transport, settings = settings)
                                }
                            }

                            Screen.POINTER -> {
                                val pointerSession = pointerGeometry?.sessionId
                                fun current() = pointerSession != null && transport.route == ControlRoute.AGENT &&
                                    transport.link.sessionId == pointerSession
                                PointerScreen(
                                    geometry = pointerGeometry,
                                    anchor = transport.anchor,
                                    calibrationState = pointerCalibration,
                                    unavailableStatus = unavailablePointerStatus(link),
                                    onBegin = { mode, display -> current() && transport.beginCalibration(mode, display) },
                                    onCorner = { corner, yaw, pitch ->
                                        current() && transport.calibrationCorner(corner, yaw, pitch)
                                    },
                                    onEnd = { status, residual -> current() && transport.endCalibration(status, residual) },
                                    onRecenter = { dx, dy, src -> current() && transport.recenter(dx, dy, src) },
                                    onMove = { x, y, display -> current() && transport.absoluteMotion(x, y, display) },
                                    onClick = { x, y, display -> current() && transport.pointerClick(x, y, display) },
                                    onConnect = { goTo(Screen.CONNECT) },
                                    onClose = { goTo(controlScreen) },
                                )
                            }

                            Screen.DIAGNOSTICS -> DiagnosticsScreen(
                                transport = transport,
                                onBack = { goTo(controlScreen) },
                                onOpenConnection = { goTo(Screen.CONNECT) },
                                onStopSession = { service?.stopSession() },
                                onEnableNotifications = if (showNotificationPermission) ::enableNotifications else null,
                            )

                            Screen.SETTINGS -> SettingsScreen(
                                state = settings,
                                onChange = { next -> apply(next) },
                                onBack = { goTo(controlScreen) },
                            )

                            Screen.CONNECT -> Unit
                        }
                    }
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
        service?.setControlVisible(visible)
    }

    override fun onResume() {
        super.onResume()
        val wasGranted = permissionGranted
        refreshPermission()
        refreshNotificationPermission()
        advertisePermission = AgentTransport.hasAdvertisePermission(this)
        if (permissionGranted && !wasGranted && !servicePaused) startServiceAndBind()
        service?.transport?.refreshBluetooth()
        service?.refreshNotification()
    }

    override fun onStop() {
        visible = false
        service?.setControlVisible(false)
        super.onStop()
    }

    override fun onDestroy() {
        unbind()
        super.onDestroy()
    }

    private fun refreshPermission() {
        val allowedBefore = permissionGranted
        permissionGranted = HidTransport.hasBluetoothPermission(this)
        permissionSettingsRequired = !permissionGranted &&
            getPreferences(Context.MODE_PRIVATE).getBoolean(PERMISSION_REQUESTED_KEY, false) &&
            !ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.BLUETOOTH_CONNECT)
        if (permissionGranted && !allowedBefore && service == null) {
            serviceStartFailed = false
        }
    }

    private fun requestBluetoothPermission() {
        if (permissionSettingsRequired) {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
            startActivity(intent)
        } else {
            getPreferences(Context.MODE_PRIVATE).edit().putBoolean(PERMISSION_REQUESTED_KEY, true).apply()
            requestBluetooth.launch(Manifest.permission.BLUETOOTH_CONNECT)
        }
    }

    private fun enableBleFallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val permission = Manifest.permission.BLUETOOTH_ADVERTISE
        val preferences = getPreferences(Context.MODE_PRIVATE)
        if (preferences.getBoolean(ADVERTISE_REQUESTED_KEY, false) &&
            !ActivityCompat.shouldShowRequestPermissionRationale(this, permission)
        ) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        } else {
            preferences.edit().putBoolean(ADVERTISE_REQUESTED_KEY, true).apply()
            requestAdvertise.launch(permission)
        }
    }

    private fun refreshNotificationPermission() {
        showNotificationPermission = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
    }

    private fun enableNotifications() {
        val permission = Manifest.permission.POST_NOTIFICATIONS
        val preferences = getPreferences(Context.MODE_PRIVATE)
        if (preferences.getBoolean(NOTIFICATION_REQUESTED_KEY, false) &&
            !ActivityCompat.shouldShowRequestPermissionRationale(this, permission)
        ) {
            startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
        } else {
            preferences.edit().putBoolean(NOTIFICATION_REQUESTED_KEY, true).apply()
            requestNotifications.launch(permission)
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
        service?.setControlVisible(true)
    }

    private fun unbind() {
        if (serviceBound) {
            unbindService(connection)
            serviceBound = false
        }
        service = null
    }

    private fun serviceIntent() = Intent(this, PocketInputService::class.java)

    private companion object {
        const val PERMISSION_REQUESTED_KEY = "bluetooth_permission_requested"
        const val NOTIFICATION_REQUESTED_KEY = "notification_permission_requested"
        const val ADVERTISE_REQUESTED_KEY = "advertise_permission_requested"
    }
}
