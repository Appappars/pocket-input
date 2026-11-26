package dev.pocketinput.agent

import dev.pocketinput.agent.AgentWire.bytes
import dev.pocketinput.agent.AgentWire.u16
import dev.pocketinput.agent.AgentWire.u8
import dev.pocketinput.ui.pointer.PointerAnchor
import dev.pocketinput.ui.pointer.PointerGeometry
import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal class AgentSession(
    private val channel: AgentChannel,
    private val key: ByteArray,
    private val update: (Snapshot) -> Unit,
    private val disconnected: (Failure) -> Unit,
    private val pairing: PairingGate? = null,
    private val snip: AgentSnipReceiver? = null,
) : Closeable {
    data class PairingGate(
        val stage: () -> Boolean,
        val promote: () -> Boolean,
        val sendReady: Boolean = true,
    )
    data class Snapshot(
        val id: Long = 0L,
        val capabilities: Int = 0,
        val blocked: Int? = null,
        val geometry: PointerGeometry? = null,
        val anchor: PointerAnchor? = null,
        val sent: Long = 0,
        val rttMs: Long? = null,
        val peer: String,
        val medium: Int,
        val wireMinor: Int = 1,
    )

    enum class Failure { TRANSPORT, AUTHENTICATION, AUTHENTICATION_INTERRUPTED, PROTOCOL, INJECTION, PAIRING_STORAGE, STOPPED }

    private val closed = AtomicBoolean()
    private val state = Any()
    private val writer = Any()
    private val worker = Executors.newScheduledThreadPool(2) { task ->
        Thread(task, "PocketInput agent writer").apply { isDaemon = true }
    }
    private val received = AgentWire.ReceiveWindow()
    private val queue = ArrayDeque<AgentInputItem>()
    private val displayLayout = AgentDisplayLayout { AgentWire.calibrationScope(key) }
    private var pending: AgentPendingInput? = null
    private var seq = 0
    private var handshake = true
    private var pairingPending = pairing != null
    private var lastPacket = 0L
    private var activeDisables = false
    private var inputEnabled = true
    private var buttons = 0
    private var sentButtons = 0
    private var aimPress: ((Boolean) -> Unit)? = null
    private var anchorRevision = 0L
    private var calibrationAccepted = 0L

    @Volatile
    var snapshot = Snapshot(peer = channel.peer, medium = channel.medium)
        private set

    fun isOpen(): Boolean = !closed.get()

    val supportsSnip get() = snip != null && channel.medium == AgentWire.RFCOMM &&
        snapshot.wireMinor >= AgentWire.SNIP_MINOR
    private val desktopCommands get() = snapshot.wireMinor >= AgentWire.DESKTOP_COMMANDS_MINOR

    @Volatile var desktop: DesktopLink? = null
        private set

    fun requestSnip(expected: Long, allowWhileInputDisabled: Boolean = false, desktopId: Int? = null): Boolean =
        synchronized(state) {
            supportsSnip && (inputEnabled || allowWhileInputDisabled) && expected != 0L && expected == snapshot.id &&
                !activeDisables && !closed.get() && snip?.request(desktopId, desktopCommands) == true
        }

    fun cancelSnip(id: Long) { snip?.cancel(id) }

    fun start() {
        synchronized(state) { lastPacket = clock() }
        worker.scheduleWithFixedDelay(::tick, 4L, 4L, TimeUnit.MILLISECONDS)
        worker.scheduleWithFixedDelay(::watchdog, 100L, 100L, TimeUnit.MILLISECONDS)
        Thread(::read, "PocketInput agent reader").apply { isDaemon = true }.start()
    }

    fun enqueue(
        commands: List<AgentWire.Command>,
        expected: Long = snapshot.id,
        opticalUntil: Long? = null,
        relativeButtons: Boolean = false,
        complete: ((Boolean) -> Unit)? = null,
    ): Boolean = synchronized(state) {
        if (!canEnqueue(expected)) return false
        queue.enqueueInput(commands, opticalUntil, relativeButtons, complete, clock())
    }

    fun enqueueAbsolutePair(
        first: AgentWire.Command,
        second: AgentWire.Command,
        expected: Long,
        deadline: Long,
        delivered: (Boolean) -> Unit,
    ): Boolean = synchronized(state) {
        if (!canEnqueue(expected) || channel.medium != AgentWire.RFCOMM ||
            !first.pinnedAbsolute() || !second.pinnedAbsolute()) return false
        while (queue.size >= QUEUE_CAPACITY && queue.removeFirstMovement()) Unit
        if (queue.size >= QUEUE_CAPACITY) return false
        queue.addLast(AgentInputItem(first, delivered, deadline, second))
        true
    }

    fun setInputEnabled(enabled: Boolean) = synchronized(state) {
        if (inputEnabled == enabled) return
        inputEnabled = enabled
        if (enabled || snapshot.id == 0L || closed.get()) return
        // A synthetic left-button release would commit a drag in the Windows selector.
        if ((buttons or sentButtons) and 1 != 0) snip?.cancelSelection()
        pending?.pause()
        if (pending?.continuesText == true || !queue.pauseInput(snapshot.capabilities)) {
            finish(Failure.TRANSPORT, async = true)
        }
        buttons = 0
        aimPress = null
    }

    private fun canEnqueue(expected: Long) =
        inputEnabled && expected != 0L && expected == snapshot.id && !activeDisables && !closed.get()

    fun cancelWheel() = synchronized(state) {
        queue.removeAll { it.command.type == AgentWire.WHEEL && it.complete == null }
        Unit
    }

    fun cancelOpticalInput(expected: Long) = synchronized(state) {
        if (expected == snapshot.id) queue.discard(AgentInputItem::aimedInput)
    }

    fun enqueueRelativePointerMotion(dx: Int, dy: Int, expected: Long, validForMs: Long = 100L): Boolean =
        validForMs in 1L..100L && (dx != 0 || dy != 0) &&
            enqueue(listOf(AgentWire.motion(dx, dy)), expected, clock() + validForMs)

    fun cancelRelativePointerMotion(expected: Long) = synchronized(state) {
        if (expected == snapshot.id) queue.removeAll { it.relativePointerMotion }
        Unit
    }

    fun cancelRelativePointerButtons(expected: Long) = synchronized(state) {
        if (expected == snapshot.id) queue.discard(AgentInputItem::relativeButtonPress)
    }

    fun cancelPointer(keepLeft: Boolean) = synchronized(state) {
        queue.removeAll { it.command.droppable }
        val released = buttons and if (keepLeft) 0x1E else 0x1F
        if (released != 0) setButtons(released, false)
    }

    fun setButtons(
        mask: Int,
        down: Boolean,
        expected: Long = snapshot.id,
        move: AgentWire.Command? = null,
        opticalUntil: Long? = null,
        relative: Boolean = false,
        delivered: ((Boolean) -> Unit)? = null,
    ): Boolean = synchronized(state) {
        if (!canEnqueue(expected)) return false
        if (down && aimPress != null) return false
        val target = if (down) buttons or mask else buttons and mask.inv()
        val changed = buttons xor target
        if (changed == 0) return delivered == null
        val pressed = down && delivered != null
        val report: ((Boolean) -> Unit)? = delivered?.let { callback ->
            { accepted ->
                synchronized(state) {
                    if (aimPress === callback) {
                        aimPress = null
                        if (!accepted) buttons = buttons and changed.inv()
                    }
                }
                callback(accepted)
            }
        }
        val queued = enqueue(listOfNotNull(move, agentButton(target, changed)), expected, opticalUntil, relative, report)
        if (queued) {
            buttons = target
            if (pressed || changed and 1 != 0) aimPress = delivered
        } else failOnRefusedRelease(down)
        queued
    }

    fun tap(
        mask: Int,
        move: AgentWire.Command? = null,
        expected: Long = snapshot.id,
        opticalUntil: Long? = null,
        relative: Boolean = false,
    ): Boolean = synchronized(state) {
        if (aimPress != null || buttons and mask != 0) return false
        enqueue(listOfNotNull(move, agentButton(buttons or mask, mask), agentButton(buttons, mask)), expected, opticalUntil, relative)
    }

    private fun failOnRefusedRelease(down: Boolean) {
        if (!down && snapshot.id != 0L) finish(Failure.TRANSPORT, async = true)
    }

    fun resetKeys() = synchronized(state) {
        if (!inputEnabled) return
        if (!enqueue(listOf(AgentWire.Command(AgentWire.MODIFIERS, bytes(0, 255))))) failOnRefusedRelease(false)
    }

    private fun read() {
        try {
            AgentWire.authenticate(channel.input, channel::write, key, channel.medium)
            val offer = AgentWire.hello(channel.medium, snip != null)
            send(offer)
            val (minor, caps) = AgentWire.readHello(channel.input, offer, received)
            if (pairing != null) {
                if (caps and AgentWire.CAP_LOCK == 0) throw ProtocolException()
                if (!pairing.stage()) throw PairingStorageException()
                if (pairing.sendReady) send(AgentWire.Command(AgentWire.NOOP, bytes(0x50, 0x49), false))
            }
            synchronized(state) {
                val awaitsStatus = caps and AgentWire.CAP_LOCK != 0
                activeDisables = awaitsStatus
                publish(snapshot.copy(capabilities = caps, wireMinor = minor, blocked = if (awaitsStatus) 0 else null))
                if (!awaitsStatus) enable()
            }
            while (!closed.get()) {
                val frame = AgentWire.readFrame(
                    channel.input,
                    allowSnip = supportsSnip,
                    desktop = snapshot.wireMinor >= AgentWire.DESKTOP_MINOR,
                    desktopCommands = desktopCommands,
                )
                if (received.accept(frame)) receive(frame)
                synchronized(state) { lastPacket = clock() }
            }
        } catch (error: AuthenticationException) {
            error.response?.let { runCatching { channel.write(it) } }
            finish(Failure.AUTHENTICATION)
        } catch (_: AuthenticationInterrupted) {
            finish(Failure.AUTHENTICATION_INTERRUPTED)
        } catch (_: InjectionException) {
            finish(Failure.INJECTION)
        } catch (_: PairingStorageException) {
            finish(Failure.PAIRING_STORAGE)
        } catch (_: ProtocolException) {
            finish(Failure.PROTOCOL)
        } catch (_: Exception) {
            finish(Failure.TRANSPORT)
        } finally {
            key.fill(0)
        }
    }

    private fun receive(frame: AgentWire.Frame) {
        val body = frame.payload
        when (frame.type) {
            AgentWire.HEARTBEAT -> {
                if (body.size != 3 || u16(body, 0) == 0 || (u8(body, 2) !in 0..100 && u8(body, 2) != 255)) {
                    throw ProtocolException()
                }
                send(AgentWire.Command(AgentWire.HEARTBEAT, body, false))
            }
            in DesktopLink.TYPES -> desktop?.receive(frame)
            AgentWire.ACK -> {
                if (body.size != 3 || u8(body, 1) !in 0..2) throw ProtocolException()
                acknowledge(u8(body, 0), u8(body, 1))
            }
            AgentWire.ERROR -> {
                if (body.size != 2) throw ProtocolException()
                when (u8(body, 0)) {
                    4 -> throw AuthenticationException()
                    5 -> throw InjectionException()
                    else -> throw ProtocolException()
                }
            }
            AgentWire.STATUS -> {
                if (body.size != 2 || u8(body, 0) !in 0..1 || u8(body, 1) !in 0..4 ||
                    (u8(body, 0) == 0) != (u8(body, 1) == 0) ||
                    snapshot.capabilities and AgentWire.CAP_LOCK == 0
                ) throw ProtocolException()
                if (pairingPending) {
                    if (pairing?.promote?.invoke() != true) throw PairingStorageException()
                    pairingPending = false
                }
                status(u8(body, 0), u8(body, 1))
            }
            AgentWire.GEOMETRY, AgentWire.DISPLAY_ORIGIN, AgentWire.DISPLAY_LAYOUT -> geometry(frame.type, body)
            AgentWire.ANCHOR -> anchor(body)
            AgentWire.POINTER_STATUS -> pointerStatus(body)
            in AgentWire.SNIP_STATUS..AgentWire.SNIP_CHUNK ->
                if (supportsSnip && snip != null) snip.receive(frame, ::isOpen) else throw ProtocolException()
            else -> throw ProtocolException()
        }
    }

    private fun acknowledge(ack: Int, status: Int) {
        val item = synchronized(state) {
            val current = pending ?: return
            if (current.frame.seq != ack) return
            pending = null
            val sample = clock() - current.sentAt
            var currentSnapshot = snapshot.copy(sent = snapshot.sent + 1, rttMs = sample)
            if (status == 0 && current.frame.type == AgentWire.CALIB_END && u8(current.frame.payload, 0) == 0) {
                calibrationAccepted++
                currentSnapshot = currentSnapshot.copy(
                    geometry = currentSnapshot.geometry?.copy(calibrationAccepted = calibrationAccepted),
                )
            }
            publish(currentSnapshot)
            current.item
        }
        item.complete?.invoke(status == 0)
        if (status != 0) throw ProtocolException()
    }

    private fun status(value: Int, reason: Int) = synchronized(state) {
        if (handshake) {
            handshake = false
            lastPacket = clock()
        }
        if (value == 1) {
            if (desktopCommands && (reason == 1 || reason == 3)) {
                if (desktop == null) openDesktop(-generations.incrementAndGet())
                desktop?.setAudioOnly(true)
            } else {
                desktop?.close()
                desktop = null
            }
            snip?.interrupt()
            clearInputs()
            activeDisables = true
            displayLayout.clear()
            publish(snapshot.copy(id = 0L, blocked = reason, geometry = null, anchor = null))
        } else if (snapshot.id == 0L) {
            displayLayout.clear()
            enable()
        }
    }

    private fun geometry(type: Int, body: ByteArray) = synchronized(state) {
        val geometry = displayLayout.receive(snapshot, type, body, calibrationAccepted) ?: return@synchronized
        publish(snapshot.copy(geometry = geometry))
    }

    private fun anchor(body: ByteArray) = synchronized(state) {
        publish(snapshot.copy(anchor = displayLayout.receiveAnchor(snapshot, body, ++anchorRevision)))
    }

    private fun pointerStatus(body: ByteArray) = synchronized(state) {
        publish(snapshot.withPointerStatus(body) { cancelOpticalInput(snapshot.id) })
    }

    private fun enable() {
        handshake = false
        lastPacket = clock()
        activeDisables = false
        val id = -generations.incrementAndGet()
        if (desktop == null) openDesktop(id)
        desktop?.setAudioOnly(false)
        queue.releaseInput()
        publish(snapshot.copy(id = id, blocked = null, geometry = null, anchor = null))
    }

    private fun openDesktop(id: Long) {
        if (snapshot.medium != AgentWire.RFCOMM || snapshot.wireMinor < AgentWire.DESKTOP_MINOR) return
        val grantScope = if (desktopCommands) AgentWire.audioGrantScope(key, channel.address) else null
        desktop = DesktopLink(id, snapshot.peer, grantScope)
    }

    private fun publish(next: Snapshot) {
        snapshot = next
        update(next)
    }

    private fun watchdog() {
        snip?.expire()
        val timedOut = synchronized(state) {
            clock() - lastPacket >= if (handshake) 5_000L else 4_000L
        }
        if (timedOut) finish(Failure.TRANSPORT)
    }

    private fun tick() {
        try {
            synchronized(writer) {
                sendQueued(clock())
                val bytes = synchronized(state) {
                    if (pending == null && !closed.get()) desktop?.outbound(::nextFrame) else null
                }
                if (bytes != null) channel.write(bytes)
            }
        } catch (_: Exception) {
            finish(Failure.TRANSPORT)
        }
    }

    private fun sendQueued(now: Long) {
        var failed = false
        var unacknowledged = false
        var pair: AgentInputItem? = null
        var retry: AgentPendingInput? = null
        val generation: Long
        val frame = synchronized(state) {
            if (closed.get() || activeDisables || handshake) return
            generation = snapshot.id
            snip?.poll()?.let { return@synchronized nextFrame(it) }
            val current = pending
            if (current != null) {
                if (now - current.sentAt < ACK_TIMEOUT) return
                if (!current.canRetry || current.tries == 3) {
                    failed = true
                    null
                } else {
                    retry = current
                    current.frame
                }
            } else {
                while (queue.firstOrNull()?.deadline?.let { it <= now } == true) {
                    queue.removeFirst().complete?.invoke(false)
                }
                val item = queue.removeFirstOrNull() ?: return
                if (item.second != null) pair = item
                val command = item.command.withButtonChanges(sentButtons)
                if (command.type == AgentWire.BUTTON) sentButtons = u8(command.payload, 0)
                nextFrame(command).also {
                    if (item.command.reliable) pending = AgentPendingInput(item, it, now)
                    else unacknowledged = true
                }
            }
        }
        if (failed) {
            finish(Failure.TRANSPORT)
            return
        }
        if (frame == null) return
        val first = frame.encode()
        val second = pair?.second
        val canWrite = retry?.let { synchronized(state) { pending === it && it.beginRetry(now) } } ?: true
        if (!canWrite || closed.get()) {
            pair?.complete?.invoke(false)
            return
        }
        try {
            channel.write(if (second == null) first else first + nextFrame(second).encode())
        } catch (error: Exception) {
            pair?.complete?.invoke(false)
            throw error
        }
        if (unacknowledged) synchronized(state) {
            val active = generation == snapshot.id && !closed.get()
            if (active) publish(snapshot.copy(sent = snapshot.sent + if (second == null) 1 else 2))
            pair?.complete?.invoke(active)
        }
    }

    private fun nextFrame(command: AgentWire.Command): AgentWire.Frame {
        val frame = command.frame(seq)
        seq = (seq + 1) and 255
        return frame
    }

    private fun send(command: AgentWire.Command) = synchronized(writer) {
        channel.write(nextFrame(command).encode())
    }

    private fun clearInputs() {
        pending?.item?.complete?.invoke(false)
        pending = null
        queue.discard { true }
        buttons = 0
        sentButtons = 0
        aimPress = null
    }

    private fun finish(reason: Failure, async: Boolean = false) {
        if (!closed.compareAndSet(false, true)) return
        desktop?.close()
        snip?.interrupt()
        val cleanup = Runnable {
            runCatching { channel.close() }
            worker.shutdownNow()
            synchronized(state) { clearInputs() }
            disconnected(reason)
        }
        if (async) worker.execute(cleanup) else cleanup.run()
    }

    override fun close() = finish(Failure.STOPPED)

    private class InjectionException : java.io.IOException()
    private class PairingStorageException : java.io.IOException()

    private companion object {
        val generations = AtomicLong()
        const val ACK_TIMEOUT = 250L

        fun clock() = System.nanoTime() / 1_000_000L
    }
}
