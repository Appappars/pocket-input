package dev.pocketinput.agent

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import dev.pocketinput.hid.LinkCause
import dev.pocketinput.hid.LinkSnapshot
import dev.pocketinput.hid.LinkState

@SuppressLint("MissingPermission")
internal class AgentTransport(
    private val context: Context,
    private val update: (LinkSnapshot) -> Unit,
) {
    private data class Attempts(var failures: Int, var lastFailure: Long)

    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val credentials = AgentCredentials(context)
    private val failedPeers = mutableMapOf<String, Attempts>()
    private var rfcomm: AgentRfcomm? = null
    private var rfcommRetries = 0
    private var rfcommRetry: Runnable? = null
    private var ble: AgentBle? = null
    private var bleStarting = false
    private var session: AgentSession? = null
    private var address: String? = null
    private var listening = false
    private var generation = 0L
    private var history = LinkSnapshot()
    private var keyboardRevision = 0L

    var snapshot by mutableStateOf<AgentSession.Snapshot?>(null)
        private set

    var hasKey by mutableStateOf(credentials.read()?.let { it.fill(0); true } ?: false)
        private set

    fun createKey(): String? {
        val key = credentials.create() ?: return null
        hasKey = true
        failedPeers.clear()
        stop()
        return key
    }

    fun start() {
        if (listening) {
            startBle()
            return
        }
        val adapter = manager?.adapter
        val ready = when {
            adapter == null -> LinkState.NO_ADAPTER
            !hasKey -> LinkState.STOPPED
            !runCatching { adapter.isEnabled }.getOrDefault(false) -> LinkState.BLUETOOTH_OFF
            else -> LinkState.REGISTERED
        }
        publish(ready)
        if (ready != LinkState.REGISTERED || adapter == null) return
        listening = true
        val epoch = ++generation
        rfcommRetries = 0
        startRfcomm(adapter, epoch)
        startBle()
    }

    private fun startRfcomm(adapter: BluetoothAdapter, epoch: Long) {
        if (!listening || epoch != generation) return
        lateinit var listener: AgentRfcomm
        listener = AgentRfcomm(adapter, { channel ->
            main.post {
                if (rfcomm === listener && epoch == generation) rfcommRetries = 0
                accept(epoch, channel)
            }
        }, {
            main.post {
                if (epoch != generation || rfcomm !== listener) return@post
                listener.close()
                rfcomm = null
                val delay = RFCOMM_RETRY_MS.getOrNull(rfcommRetries++)
                if (delay != null) {
                    val retry = Runnable {
                        rfcommRetry = null
                        startRfcomm(adapter, epoch)
                    }
                    rfcommRetry = retry
                    main.postDelayed(retry, delay)
                    if (session == null && ble == null) publish(LinkState.RECOVERING, LinkCause.AGENT_TRANSPORT)
                } else if (session == null && ble == null) {
                    publish(LinkState.FAILED, LinkCause.AGENT_TRANSPORT)
                }
            }
        })
        rfcomm = listener
        listener.start()
        if (session == null && rfcommRetries > 0) publish(LinkState.REGISTERED)
    }

    fun reevaluate() {
        if (listening && !runCatching { manager?.adapter?.isEnabled == true }.getOrDefault(false)) stop()
        start()
    }

    fun refreshBond() {
        val remote = address ?: return
        if (runCatching { manager?.adapter?.bondedDevices?.any { it.address == remote } == true }.getOrDefault(false)) return
        resetSession()
        publish(LinkState.REGISTERED)
    }

    fun stop() {
        ++generation
        listening = false
        resetSession()
        rfcommRetry?.let(main::removeCallbacks)
        rfcommRetry = null
        rfcomm?.close()
        rfcomm = null
        ble?.close()
        ble = null
        bleStarting = false
        publish(LinkState.STOPPED)
    }

    private fun resetSession() {
        val retired = session
        session = null
        address = null
        snapshot = null
        retired?.close()
    }

    private fun startBle() {
        if (ble != null || bleStarting || !hasAdvertisePermission(context)) return
        val bluetooth = manager ?: return
        val epoch = generation
        bleStarting = true
        val listener = AgentBle(context, bluetooth, { channel -> main.post { accept(epoch, channel) } }, {
            main.post {
                if (epoch == generation) {
                    ble?.close()
                    ble = null
                    bleStarting = false
                    if (session == null && rfcomm == null) publish(LinkState.FAILED, LinkCause.AGENT_TRANSPORT)
                }
            }
        })
        if (listener.start()) ble = listener else {
            listener.close()
            bleStarting = false
        }
    }

    private fun accept(epoch: Long, channel: AgentChannel) {
        if (epoch != generation || !listening || session != null) {
            runCatching { channel.close() }
            return
        }
        val now = SystemClock.elapsedRealtime()
        failedPeers.entries.removeAll { now - it.value.lastFailure >= 60_000 }
        val addr = channel.address
        if ((failedPeers[addr]?.failures ?: 0) >= 3) {
            runCatching { channel.close() }
            return
        }
        val key = credentials.read()
        if (key == null) {
            hasKey = false
            runCatching { channel.close() }
            stop()
            return
        }
        lateinit var connection: AgentSession
        connection = AgentSession(channel, key, { status ->
            main.post {
                if (this.session === connection && epoch == generation) {
                    if (status.id != 0L) failedPeers.remove(addr)
                    snapshot = status
                    val state = when {
                        status.id != 0L -> LinkState.CONNECTED
                        status.capabilities != 0 -> LinkState.REGISTERED
                        else -> LinkState.CONNECTING
                    }
                    publish(state)
                }
            }
        }, { reason ->
            main.post {
                if (this.session === connection && epoch == generation) {
                    if (reason == AgentSession.Failure.AUTHENTICATION) {
                        val old = failedPeers[addr]
                        failedPeers[addr] = Attempts((old?.failures ?: 0) + 1, SystemClock.elapsedRealtime())
                    }
                    resetSession()
                    publish(LinkState.REGISTERED, when (reason) {
                        AgentSession.Failure.AUTHENTICATION -> LinkCause.AGENT_AUTH
                        AgentSession.Failure.PROTOCOL -> LinkCause.AGENT_PROTOCOL
                        AgentSession.Failure.INJECTION -> LinkCause.AGENT_INJECT
                        AgentSession.Failure.TRANSPORT -> LinkCause.AGENT_TRANSPORT
                        AgentSession.Failure.STOPPED -> null
                    })
                }
            }
        })
        address = addr
        this.session = connection
        snapshot = connection.snapshot
        ++keyboardRevision
        publish(LinkState.CONNECTING)
        connection.start()
    }

    fun active(expected: Long): AgentSession? = session?.takeIf {
        val id = it.snapshot.id
        id != 0L && expected == id
    }

    private fun publish(state: LinkState, cause: LinkCause? = null) {
        val info = snapshot
        val events = if (history.state == state && history.cause == cause) history.history else {
            (history.history + dev.pocketinput.hid.LinkEvent(System.currentTimeMillis(), state, cause)).takeLast(12)
        }
        history = LinkSnapshot(
            state = state,
            cause = cause,
            sessionId = info?.id ?: 0L,
            keyboardRevision = keyboardRevision,
            peer = info?.peer,
            sentOk = info?.sent ?: 0L,
            history = events,
            agentMedium = info?.medium,
            agentBlocked = info?.blocked,
            agentRttMs = info?.rttMs,
        )
        update(history)
    }

    companion object {
        private val RFCOMM_RETRY_MS = longArrayOf(500, 1_000, 2_000, 4_000, 8_000)

        fun hasAdvertisePermission(context: Context): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_ADVERTISE) ==
                    PackageManager.PERMISSION_GRANTED
    }
}
