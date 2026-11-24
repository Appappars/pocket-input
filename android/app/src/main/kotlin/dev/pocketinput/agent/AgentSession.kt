package dev.pocketinput.agent

import dev.pocketinput.agent.AgentWire.bytes
import dev.pocketinput.agent.AgentWire.u16
import dev.pocketinput.agent.AgentWire.u8
import dev.pocketinput.ui.pointer.PointerAnchor
import dev.pocketinput.ui.pointer.PointerFeedback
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

    private data class Item(
        val command: AgentWire.Command,
        val complete: ((Boolean) -> Unit)? = null,
        val opticalUntil: Long? = null,
        val second: AgentWire.Command? = null,
    )

    private data class Pending(val item: Item, val frame: AgentWire.Frame, var sentAt: Long, var tries: Int = 1)

    private val closed = AtomicBoolean()
    private val state = Any()
    private val writer = Any()
    private val worker = Executors.newScheduledThreadPool(2) { task ->
        Thread(task, "PocketInput agent writer").apply { isDaemon = true }
    }
    private val received = AgentWire.ReceiveWindow()
    private val queue = ArrayDeque<Item>()
    private val displayLayout = AgentDisplayLayout()
    private var pending: Pending? = null
    private var seq = 0
    private var handshake = true
    private var pairingPending = pairing != null
    private var lastPacket = 0L
    private var activeDisables = false
    private var buttons = 0
    private var aimPress: ((Boolean) -> Unit)? = null
    private var anchorRevision = 0L
    private var calibrationAccepted = 0L

    @Volatile
    var snapshot = Snapshot(peer = channel.peer, medium = channel.medium)
        private set

    fun isOpen(): Boolean = !closed.get()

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
        complete: ((Boolean) -> Unit)? = null,
    ): Boolean = synchronized(state) {
        if (!canEnqueue(expected)) return false
        if (commands.isEmpty()) return true
        if (commands.size > QUEUE_CAPACITY) return false
        if (commands.size == 1 && complete == null && replaceMovement(commands.single(), opticalUntil)) return true
        while (queue.size + commands.size > QUEUE_CAPACITY && queue.removeFirstMovement()) {
            // Replace stale displacement before applying pressure to ordered input.
        }
        if (queue.size + commands.size > QUEUE_CAPACITY) return false
        commands.forEachIndexed { index, command ->
            // A release must still be sent if its press already left the queue.
            val release = command.type == AgentWire.BUTTON && u8(command.payload, 0) and u8(command.payload, 1) == 0
            val expires = opticalUntil.takeUnless { release }
            queue.addLast(Item(command, complete.takeIf { index == commands.lastIndex }, expires))
        }
        true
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
        if (queue.size == QUEUE_CAPACITY && !queue.removeFirstMovement()) return false
        queue.addLast(Item(first, delivered, deadline, second))
        true
    }

    private fun canEnqueue(expected: Long) =
        expected != 0L && expected == snapshot.id && !activeDisables && !closed.get()

    private fun AgentWire.Command.pinnedAbsolute() =
        type == AgentWire.ABSOLUTE && !droppable && !reliable && payload.size == 6 && u8(payload, 5) == 1

    fun cancelWheel() = synchronized(state) {
        queue.removeAll { it.command.type == AgentWire.WHEEL && it.complete == null }
        Unit
    }

    fun cancelOpticalInput(expected: Long) = synchronized(state) {
        if (expected == snapshot.id) queue.removeAll {
            if (it.opticalUntil == null) false else {
                it.complete?.invoke(false)
                true
            }
        }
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
        val queued = enqueue(listOfNotNull(move, button(target, changed)), expected, opticalUntil, report)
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
    ): Boolean = synchronized(state) {
        if (aimPress != null || buttons and mask != 0) return false
        enqueue(listOfNotNull(move, button(buttons or mask, mask), button(buttons, mask)), expected, opticalUntil)
    }

    private fun failOnRefusedRelease(down: Boolean) {
        if (!down && snapshot.id != 0L && !closed.get()) {
            runCatching { worker.execute { finish(Failure.TRANSPORT) } }
        }
    }

    private fun button(mask: Int, changed: Int) =
        AgentWire.Command(AgentWire.BUTTON, bytes(mask, changed, 0, 0))

    fun resetKeys() {
        if (!enqueue(listOf(AgentWire.Command(AgentWire.MODIFIERS, bytes(0, 255))))) failOnRefusedRelease(false)
    }

    private fun replaceMovement(command: AgentWire.Command, opticalUntil: Long?): Boolean {
        val recent = queue.lastOrNull()?.command ?: return false
        if (!command.droppable || !recent.droppable) return false
        val absolute = command.type == AgentWire.ABSOLUTE
        if (absolute != (recent.type == AgentWire.ABSOLUTE)) return false
        val replacement = if (absolute) command else AgentWire.motion(
            AgentWire.motionAxis(recent, 0) + AgentWire.motionAxis(command, 0),
            AgentWire.motionAxis(recent, 1) + AgentWire.motionAxis(command, 1),
        )
        queue.removeLast()
        queue.addLast(Item(replacement, opticalUntil = opticalUntil))
        return true
    }

    private fun ArrayDeque<Item>.removeFirstMovement(): Boolean {
        val index = indexOfFirst { it.command.droppable }
        if (index < 0) return false
        removeAt(index)
        return true
    }

    private fun read() {
        try {
            AgentWire.authenticate(channel.input, channel::write, key, channel.medium)
            val offer = AgentWire.hello(channel.medium)
            val localCaps = u8(offer.payload, 2)
            send(offer)
            val hello = AgentWire.readFrame(channel.input)
            if (hello.type == AgentWire.ERROR && hello.payload.size == 2 && u8(hello.payload, 0) == 4) {
                throw AuthenticationException()
            }
            if (hello.type != AgentWire.HELLO || hello.payload.size != 3 ||
                u8(hello.payload, 0) != 1 || u8(hello.payload, 1) !in 1..AgentWire.MAX_MINOR || !received.accept(hello)
            ) throw ProtocolException()
            val minor = u8(hello.payload, 1)
            val caps = localCaps and u8(hello.payload, 2)
            if (caps and AgentWire.CAP_CONTROL == 0) throw ProtocolException()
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
                val frame = AgentWire.readFrame(channel.input)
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
            AgentWire.GEOMETRY -> geometry(body)
            AgentWire.DISPLAY_ORIGIN -> synchronized(state) { displayLayout.receiveOrigin(snapshot, body) }
            AgentWire.ANCHOR -> anchor(body)
            AgentWire.POINTER_STATUS -> pointerStatus(body)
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
            clearInputs()
            activeDisables = true
            displayLayout.clear()
            publish(snapshot.copy(id = 0L, blocked = reason, geometry = null, anchor = null))
        } else if (snapshot.id == 0L) {
            displayLayout.clear()
            enable()
        }
    }

    private fun geometry(body: ByteArray) = synchronized(state) {
        val geometry = displayLayout.receiveDisplay(snapshot, body, calibrationAccepted) ?: return@synchronized
        publish(snapshot.copy(geometry = geometry))
    }

    private fun anchor(body: ByteArray) = synchronized(state) {
        if (body.size != 6 || snapshot.capabilities and AgentWire.CAP_POINTER == 0) throw ProtocolException()
        val x = u16(body, 0)
        val y = u16(body, 2)
        val display = u8(body, 4)
        val flags = u8(body, 5)
        val monitor = snapshot.geometry?.displays?.firstOrNull { it.id == display } ?: throw ProtocolException()
        if (x >= monitor.width || y >= monitor.height || flags !in 0..5) throw ProtocolException()
        publish(snapshot.copy(anchor = PointerAnchor(x, y, display, flags, ++anchorRevision)))
    }

    private fun pointerStatus(body: ByteArray) = synchronized(state) {
        val geometry = snapshot.geometry ?: throw ProtocolException()
        if (snapshot.capabilities and AgentWire.CAP_POINTER_FEEDBACK == 0 ||
            body.size != 2 || u8(body, 1) != 0
        ) throw ProtocolException()
        val feedback = PointerFeedback.entries.getOrNull(u8(body, 0)) ?: throw ProtocolException()
        if (feedback == PointerFeedback.OPTICAL_EXPIRED) {
            if (!geometry.opticalControl) throw ProtocolException()
            cancelOpticalInput(snapshot.id)
        }
        val appliedAt = if (feedback == PointerFeedback.MOVEMENT_APPLIED) System.nanoTime() else null
        publish(snapshot.copy(geometry = geometry.copy(feedback = feedback, appliedAtNanos = appliedAt)))
    }

    private fun enable() {
        handshake = false
        lastPacket = clock()
        activeDisables = false
        val id = -generations.incrementAndGet()
        queue.addLast(Item(AgentWire.Command(AgentWire.MODIFIERS, bytes(0, 255))))
        queue.addLast(Item(button(0, 0x1F)))
        publish(snapshot.copy(id = id, blocked = null, geometry = null, anchor = null))
    }

    private fun publish(next: Snapshot) {
        snapshot = next
        update(next)
    }

    private fun watchdog() {
        val timedOut = synchronized(state) {
            clock() - lastPacket >= if (handshake) 5_000L else 4_000L
        }
        if (timedOut) finish(Failure.TRANSPORT)
    }

    private fun tick() {
        try {
            synchronized(writer) { sendQueued(clock()) }
        } catch (_: Exception) {
            finish(Failure.TRANSPORT)
        }
    }

    private fun sendQueued(now: Long) {
        var failed = false
        var unacknowledged = false
        var pair: Item? = null
        val generation: Long
        val frame = synchronized(state) {
            if (closed.get() || activeDisables || handshake) return
            generation = snapshot.id
            val current = pending
            if (current != null) {
                if (now - current.sentAt < ACK_TIMEOUT) return
                if (current.tries == 3) {
                    failed = true
                    null
                } else {
                    current.tries++
                    current.sentAt = now
                    current.frame
                }
            } else {
                while (queue.firstOrNull()?.opticalUntil?.let { it <= now } == true) {
                    queue.removeFirst().complete?.invoke(false)
                }
                val item = queue.removeFirstOrNull() ?: return
                if (item.second != null) pair = item
                nextFrame(item.command).also {
                    if (item.command.reliable) pending = Pending(item, it, now)
                    else unacknowledged = true
                }
            }
        }
        if (failed) {
            finish(Failure.TRANSPORT)
            return
        }
        if (frame == null || closed.get()) {
            pair?.complete?.invoke(false)
            return
        }
        val first = frame.encode()
        val second = pair?.second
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
        queue.forEach { it.complete?.invoke(false) }
        queue.clear()
        buttons = 0
        aimPress = null
    }

    private fun finish(reason: Failure) {
        if (!closed.compareAndSet(false, true)) return
        runCatching { channel.close() }
        worker.shutdownNow()
        synchronized(state) { clearInputs() }
        disconnected(reason)
    }

    override fun close() = finish(Failure.STOPPED)

    private class InjectionException : java.io.IOException()
    private class PairingStorageException : java.io.IOException()

    private companion object {
        val generations = AtomicLong()
        const val QUEUE_CAPACITY = 256
        const val ACK_TIMEOUT = 250L

        fun clock() = System.nanoTime() / 1_000_000L
    }
}
