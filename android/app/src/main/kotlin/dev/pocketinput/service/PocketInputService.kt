package dev.pocketinput.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import dev.pocketinput.MainActivity
import dev.pocketinput.R
import dev.pocketinput.hid.HidTransport
import dev.pocketinput.hid.LinkSnapshot
import dev.pocketinput.hid.LinkState
import dev.pocketinput.ui.link.label
import java.lang.ref.WeakReference

class PocketInputService : Service() {
    internal lateinit var transport: RoutedInput
        private set

    inner class LocalBinder : Binder() {
        val service: PocketInputService get() = this@PocketInputService
    }

    private val binder = LocalBinder()
    private val main = Handler(Looper.getMainLooper())
    private val stopTimeout = Runnable { finishStop() }
    private var foreground = false
    private var controlActive = false
    private var notificationState: LinkState? = null
    private var stopPending = false
    private var stopGeneration = 0L
    internal lateinit var pcAudio: PcAudio
        private set
    private var mediaForeground = false
    private lateinit var screenshotNotifications: SnipNotifications

    private val bluetoothEvents = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            transport.refreshBluetooth()
            if (intent.action == BluetoothDevice.ACTION_BOND_STATE_CHANGED) {
                transport.refreshBondedHost()
            }
        }
    }

    private val audioRouteEvents = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && pcAudio.status.value.listening) {
                pcAudio.stop(R.string.pc_listen_output_lost)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        transport = RoutedInput(this, ::linkChanged)
        screenshotNotifications = SnipNotifications(this, transport)
        pcAudio = PcAudio(this, ::setPlaybackForeground, ::audioChanged) { desktopId ->
            when (screenshotNotifications.request(desktopId)) {
                TileSnipRequest.STARTED, TileSnipRequest.SHOW_IN_APP -> true
                else -> false
            }
        }
        getSystemService(NotificationManager::class.java).createNotificationChannels(listOf(
            NotificationChannel(CHANNEL_ID, getString(R.string.notif_title), NotificationManager.IMPORTANCE_LOW),
            NotificationChannel(AUDIO_REQUEST_CHANNEL, getString(R.string.pc_listen_request_channel), NotificationManager.IMPORTANCE_DEFAULT),
        ))
        ContextCompat.registerReceiver(
            this,
            bluetoothEvents,
            IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED).apply {
                addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            },
            ContextCompat.RECEIVER_EXPORTED,
        )
        ContextCompat.registerReceiver(
            this,
            audioRouteEvents,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    override fun onBind(intent: Intent?) = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_AUDIO) {
            if (foreground) pcAudio.stop()
            else stopSelfResult(startId)
        } else if (intent?.action == ACTION_STOP) {
            stopSession()
        } else if (stopPending) {
            stopPending = false
            main.removeCallbacks(stopTimeout)
            setPaused(false)
            updateInputEnabled()
        } else if (!foreground) {
            startSession(startId)
        }
        return START_NOT_STICKY
    }

    fun stopSession() {
        if (stopPending) return
        setPaused(true)
        stopPending = true
        pcAudio.stop()
        val generation = ++stopGeneration
        updateInputEnabled()
        if (transport.route == ControlRoute.HID && transport.link.isConnected) {
            transport.resetInput()
            main.postDelayed(stopTimeout, STOP_TIMEOUT_MS)
            transport.selfTest {
                if (stopPending && stopGeneration == generation) finishStop()
            }
        } else {
            finishStop()
        }
    }

    private fun finishStop() {
        stopPending = false
        main.removeCallbacks(stopTimeout)
        foreground = false
        mediaForeground = false
        activeService = null
        transport.stop()
        pcAudio.attach(null)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    fun setControlActive(active: Boolean) {
        controlActive = active
        updateInputEnabled()
    }

    private fun updateInputEnabled() {
        transport.setInputEnabled(controlActive && foreground && !stopPending)
    }

    private fun startSession(startId: Int) {
        if (!HidTransport.hasBluetoothPermission(this)) {
            transport.serviceStartFailed()
            stopSelfResult(startId)
            return
        }

        try {
            enterForeground(LinkState.INIT, playback = false)
        } catch (_: SecurityException) {
            transport.serviceStartFailed()
            stopSelfResult(startId)
            return
        }

        notificationState = LinkState.INIT
        foreground = true
        activeService = WeakReference(this)
        setPaused(false)
        updateInputEnabled()
        transport.start()
    }

    private fun linkChanged(link: LinkSnapshot) {
        if (foreground && !stopPending) pcAudio.attach(transport.audioDesktop)
        if (!foreground || notificationState == link.state) return
        notificationState = link.state
        refreshNotification()
    }

    fun refreshNotification() {
        if (!foreground || !hasNotificationPermission()) return
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(transport.link.state))
    }

    private fun hasNotificationPermission(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return false
        return true
    }

    private fun audioChanged(state: PcAudioState) {
        val manager = getSystemService(NotificationManager::class.java)
        if (state.offer == 0L) {
            manager.cancel(AUDIO_REQUEST_NOTIFICATION)
        } else if (hasNotificationPermission()) {
            val request = Notification.Builder(this, AUDIO_REQUEST_CHANNEL)
                .setSmallIcon(R.drawable.pi_monitor)
                .setContentTitle(getString(R.string.pc_listen_request_title, state.peer))
                .setContentText(getString(R.string.pc_listen_request_notification))
                .setContentIntent(openActivity(audio = true))
                .setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setAutoCancel(true)
                .build()
            manager.notify(AUDIO_REQUEST_NOTIFICATION, request)
        }
        refreshNotification()
    }

    private fun setPlaybackForeground(playback: Boolean): Boolean {
        if (!foreground || (playback && stopPending)) return false
        if (mediaForeground == playback) return true
        return try {
            enterForeground(transport.link.state, playback)
            mediaForeground = playback
            true
        } catch (_: SecurityException) {
            false
        } catch (_: IllegalStateException) {
            false
        }
    }

    private fun enterForeground(state: LinkState, playback: Boolean) {
        val notice = notification(state)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                (if (playback) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0)
            startForeground(NOTIFICATION_ID, notice, type)
        } else {
            startForeground(NOTIFICATION_ID, notice)
        }
    }

    private fun openActivity(audio: Boolean): PendingIntent {
        val open = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (audio) open.action = ACTION_OPEN_AUDIO
        return PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE)
    }

    private fun notification(state: LinkState): Notification {
        val audio = pcAudio.status.value
        val stop = Intent(this, PocketInputService::class.java)
            .setAction(if (audio.listening) ACTION_STOP_AUDIO else ACTION_STOP)
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(if (audio.listening) getString(R.string.pc_listen_source, audio.peer) else getString(R.string.notif_title))
            .setContentText(getString(if (audio.listening && audio.message != 0) audio.message else state.label()))
            .setContentIntent(openActivity(audio.listening))
            .addAction(
                Notification.Action.Builder(
                    null,
                    getString(if (audio.listening) R.string.pc_listen_stop else R.string.link_stop_session),
                    PendingIntent.getService(this, 0, stop, PendingIntent.FLAG_IMMUTABLE),
                ).build(),
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .build()
    }

    override fun onDestroy() {
        foreground = false
        if (activeService?.get() === this) activeService = null
        stopPending = false
        main.removeCallbacks(stopTimeout)
        unregisterReceiver(bluetoothEvents)
        unregisterReceiver(audioRouteEvents)
        screenshotNotifications.close()
        pcAudio.close()
        transport.close()
        super.onDestroy()
    }

    private fun setPaused(paused: Boolean) {
        getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
            .putBoolean(PAUSED, paused).apply()
    }

    companion object {
        private const val CHANNEL_ID = "pocket"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_STOP = "dev.pocketinput.action.STOP_HID"
        private const val ACTION_STOP_AUDIO = "dev.pocketinput.action.STOP_PC_AUDIO"
        internal const val ACTION_OPEN_AUDIO = "dev.pocketinput.action.OPEN_PC_AUDIO"
        private const val AUDIO_REQUEST_CHANNEL = "pc_audio_requests"
        private const val AUDIO_REQUEST_NOTIFICATION = 3
        private const val PREFERENCES = "pocket_input_service"
        private const val PAUSED = "paused"
        private const val STOP_TIMEOUT_MS = 500L
        private var activeService: WeakReference<PocketInputService>? = null

        internal fun requestTileSnip(): TileSnipRequest {
            val service = activeService?.get()
            return if (service != null && service.foreground && !service.stopPending) {
                service.screenshotNotifications.request()
            } else {
                TileSnipRequest.NEEDS_AGENT
            }
        }

        fun isPaused(context: Context): Boolean =
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getBoolean(PAUSED, false)
    }
}
