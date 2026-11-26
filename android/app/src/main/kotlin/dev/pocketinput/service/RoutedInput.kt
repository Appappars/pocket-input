package dev.pocketinput.service

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.pocketinput.agent.AgentTransport
import dev.pocketinput.agent.AgentWire
import dev.pocketinput.agent.AgentWire.bytes
import dev.pocketinput.agent.SnipState
import dev.pocketinput.hid.HidTransport
import dev.pocketinput.hid.LinkSnapshot
import dev.pocketinput.ui.keyboard.Mods
import dev.pocketinput.ui.pointer.RotationAim
import kotlin.math.roundToInt


internal enum class ControlRoute { HID, AGENT }
internal enum class WindowsSnippingResult { REQUESTED, SHORTCUT_SENT, BUSY, FAILED }

internal class RoutedInput(context: Context, private val update: (LinkSnapshot) -> Unit) {
    private val preferences = context.getSharedPreferences("input_route", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private val hid = HidTransport(context) { if (route == ControlRoute.HID && !drainingHid) publish(it) }
    private val agent = AgentTransport(context) { if (route == ControlRoute.AGENT) publish(it) }
    private var running = false
    private var inputEnabled = false
    private var drainingHid = false
    private var hidDrainGeneration = 0L
    private val finishHidDrain = Runnable { finishHidDrain() }

    var route by mutableStateOf(
        if (preferences.getString("route", null) == ControlRoute.AGENT.name) ControlRoute.AGENT else ControlRoute.HID,
    )
        private set

    var link by mutableStateOf(LinkSnapshot())
        private set

    var keyboardContextRevision by mutableLongStateOf(0L)
        private set

    val hasAgentKey get() = agent.hasKey
    val agentPairingInProgress get() = agent.pairingInProgress
    val desktop get() = if (running && route == ControlRoute.AGENT) agent.active(link.sessionId)?.desktop else null
    val audioDesktop get() = if (running && route == ControlRoute.AGENT) agent.desktop else null
    val snipState get() = agent.snipState
    var tileSnipId by mutableLongStateOf(0L)
        private set

    fun cancelSnip(id: Long) = agent.cancelSnip(id)
    fun dismissSnip(id: Long) = agent.dismissSnip(id)
    val unicode get() = route == ControlRoute.AGENT &&
        ((agent.snapshot?.capabilities ?: 0) and AgentWire.CAP_UNICODE != 0)
    val pointerAvailable get() = geometry != null
    val geometry get() = if (route == ControlRoute.AGENT && link.isConnected) agent.snapshot?.geometry else null
    val anchor get() = if (geometry != null) agent.snapshot?.anchor else null

    fun select(next: ControlRoute) {
        if (next == route) return
        val previous = route
        route = next
        preferences.edit().putString("route", route.name).apply()
        publish(LinkSnapshot())
        if (drainingHid) return
        if (previous == ControlRoute.HID) {
            hid.setInputEnabled(false)
            if (hid.link.isConnected) {
                drainingHid = true
                val generation = ++hidDrainGeneration
                main.postDelayed(finishHidDrain, 200)
                hid.selfTest { if (generation == hidDrainGeneration) finishHidDrain() }
                return
            }
            hid.stop()
        } else {
            agent.stop()
            agent.cancelPairing()
        }
        if (running) runRoute()
    }

    private fun finishHidDrain() {
        if (!drainingHid) return
        main.removeCallbacks(finishHidDrain)
        ++hidDrainGeneration
        hid.stop()
        drainingHid = false
        if (running) runRoute()
    }

    fun pairAgent(key: ByteArray): Boolean = route == ControlRoute.AGENT && agent.beginPairing(key)

    fun cancelAgentPairing() = agent.cancelPairing()

    fun start() {
        running = true
        runRoute()
    }

    private fun runRoute() {
        if (drainingHid) return
        if (route == ControlRoute.HID) {
            hid.start()
            hid.setInputEnabled(inputEnabled)
        } else {
            agent.setInputEnabled(inputEnabled)
            agent.start()
        }
    }

    fun stop() {
        running = false
        finishHidDrain()
        if (route == ControlRoute.HID) hid.stop()
        else {
            agent.stop()
            agent.cancelPairing()
        }
    }

    fun close() {
        running = false
        finishHidDrain()
        hid.close()
        agent.stop()
        agent.cancelPairing()
        agent.clearSnips()
    }

    fun setInputEnabled(enabled: Boolean) {
        inputEnabled = enabled
        if (drainingHid) return
        if (route == ControlRoute.HID) {
            hid.setInputEnabled(enabled)
        } else {
            agent.setInputEnabled(enabled)
        }
    }

    fun refreshBluetooth() {
        if (drainingHid) return
        if (route == ControlRoute.HID) hid.refreshBluetooth()
        else if (running) agent.reevaluate()
    }

    fun refreshBondedHost() {
        if (route == ControlRoute.HID) hid.refreshBondedHost() else agent.refreshBond()
    }

    fun retry() {
        if (drainingHid) return
        if (route == ControlRoute.HID) hid.retry()
        else if (running && inputEnabled) {
            agent.stop()
            agent.start()
        }
    }

    fun serviceStartFailed() {
        if (route == ControlRoute.HID) hid.serviceStartFailed()
    }

    private fun activeAgent(expected: Long? = null) =
        if (inputEnabled && route == ControlRoute.AGENT && (expected == null || expected == link.sessionId)) {
            agent.active(link.sessionId)
        } else null

    private fun publish(snapshot: LinkSnapshot) {
        link = snapshot
        update(snapshot)
    }

    fun tap(button: Int = 1) {
        if (route == ControlRoute.HID) hid.tap(button) else activeAgent()?.tap(button)
    }

    fun pressButton(bit: Int) {
        if (route == ControlRoute.HID) hid.pressButton(bit)
        else if (bit in 1..5) activeAgent()?.setButtons(1 shl (bit - 1), true)
    }

    fun releaseButton(bit: Int) {
        if (route == ControlRoute.HID) hid.releaseButton(bit)
        else if (bit in 1..5) activeAgent()?.setButtons(1 shl (bit - 1), false)
    }

    fun releaseAllButtons() {
        if (route == ControlRoute.HID) hid.releaseAllButtons() else activeAgent()?.setButtons(0x1F, false)
    }

    fun cancelPointerHold(keepLeft: Boolean) {
        if (route == ControlRoute.HID) hid.cancelPointerHold(keepLeft) else activeAgent()?.cancelPointer(keepLeft)
    }

    fun resetInput() {
        if (route == ControlRoute.HID) hid.resetInput()
    }

    fun sendMotion(dx: Int, dy: Int) {
        if (route == ControlRoute.HID) {
            hid.sendMotion(dx, dy)
        } else if (dx != 0 || dy != 0) {
            activeAgent()?.enqueue(listOf(AgentWire.motion(dx, dy)))
        }
    }

    fun relativePointerMotion(dx: Int, dy: Int, sessionId: Long, validForMs: Long = 100L): Boolean =
        activeAgent(sessionId)?.enqueueRelativePointerMotion(dx, dy, sessionId, validForMs) == true

    fun cancelRelativePointerMotion(sessionId: Long) {
        activeAgent(sessionId)?.cancelRelativePointerMotion(sessionId)
    }

    fun cancelRelativePointerButtons(sessionId: Long) {
        activeAgent(sessionId)?.cancelRelativePointerButtons(sessionId)
    }

    fun relativePointerTap(button: Int, sessionId: Long): Boolean =
        button in 1..0x1F && activeAgent(sessionId)?.tap(button, expected = sessionId, relative = true) == true

    fun relativePointerHold(pressed: Boolean, sessionId: Long, delivered: (Boolean) -> Unit): Boolean =
        activeAgent(sessionId)?.setButtons(1, pressed, sessionId, relative = true) { accepted ->
            main.post { delivered(accepted && link.sessionId == sessionId) }
        } == true

    fun scroll(horizontal: Int, vertical: Int) {
        if (route == ControlRoute.HID) hid.scroll(horizontal, vertical) else wheel(horizontal, vertical, false)
    }

    fun zoom(units: Int) {
        if (route == ControlRoute.HID) hid.zoom(units) else wheel(0, units, true)
    }

    fun pointerWheel(horizontal: Int, vertical: Int, zoom: Boolean, sessionId: Long, validForMs: Long? = null) =
        wheel(horizontal, vertical, zoom, sessionId, validForMs)

    fun cancelPointerWheel(sessionId: Long) {
        activeAgent(sessionId)?.cancelWheel()
    }

    private fun wheel(horizontal: Int, vertical: Int, zoom: Boolean, sessionId: Long? = null, validForMs: Long? = null) {
        val active = activeAgent(sessionId) ?: return
        var x = horizontal
        var y = vertical
        val commands = mutableListOf<AgentWire.Command>()
        while (x != 0 || y != 0) {
            if (commands.size == 256) return
            val dx = x.coerceIn(-127, 127)
            val dy = y.coerceIn(-127, 127)
            commands += AgentWire.Command(AgentWire.WHEEL, if (zoom) bytes(dx, dy, 1) else bytes(dx, dy))
            x -= dx
            y -= dy
        }
        val until = validForMs?.let { System.nanoTime() / 1_000_000L + it }
        active.enqueue(commands, sessionId ?: active.snapshot.id, opticalUntil = until)
    }

    fun cancelScroll() {
        if (route == ControlRoute.HID) hid.cancelScroll() else activeAgent()?.cancelWheel()
    }

    fun openWindowsSnipping(expectedSessionId: Long): WindowsSnippingResult {
        if (!running || !inputEnabled || drainingHid || !link.canSendInput ||
            link.sessionId != expectedSessionId
        ) return WindowsSnippingResult.FAILED
        if (isSnipInProgress()) return WindowsSnippingResult.BUSY
        val connection = activeAgent(expectedSessionId)
        if (connection?.supportsSnip == true) {
            return if (connection.requestSnip(expectedSessionId)) WindowsSnippingResult.REQUESTED
            else WindowsSnippingResult.FAILED
        }
        val accepted = when (route) {
            ControlRoute.HID -> hid.keyTap(WINDOWS_SNIPPING_USAGE, WINDOWS_SNIPPING_MODIFIERS, expectedSessionId)
            ControlRoute.AGENT -> connection?.enqueue(windowsSnippingAgentCommands(), expectedSessionId) == true
        }
        if (accepted) keyboardContextRevision++
        return if (accepted) WindowsSnippingResult.SHORTCUT_SENT else WindowsSnippingResult.FAILED
    }

    fun requestTileSnip(deliverNotification: Boolean, desktopId: Int? = null): TileSnipRequest {
        if (!running || route != ControlRoute.AGENT) return TileSnipRequest.NEEDS_AGENT
        if (link.isInputBlocked) return TileSnipRequest.INPUT_BLOCKED
        val sessionId = link.sessionId
        val connection = agent.active(sessionId)
        if (!link.canSendInput || connection?.supportsSnip != true) {
            return TileSnipRequest.NEEDS_AGENT
        }
        if (isSnipInProgress()) return TileSnipRequest.BUSY
        if (!connection.requestSnip(sessionId, allowWhileInputDisabled = true, desktopId = desktopId)) {
            return TileSnipRequest.UNAVAILABLE
        }
        if (!deliverNotification) return TileSnipRequest.SHOW_IN_APP
        tileSnipId = snipState.value.id
        return TileSnipRequest.STARTED
    }

    private fun isSnipInProgress(): Boolean {
        val state = snipState.value
        return tileSnipId != 0L || state is SnipState.Pending || state is SnipState.Receiving
    }

    fun finishTileSnip(id: Long, delivered: Boolean) {
        if (tileSnipId != id) return
        if (delivered) dismissSnip(id)
        tileSnipId = 0L
    }

    fun keyTap(usage: Int, mods: Int = 0, expectedSessionId: Long? = null): Boolean =
        if (route == ControlRoute.HID) hid.keyTap(usage, mods, expectedSessionId)
        else activeAgent(expectedSessionId)?.enqueue(listOf(key(usage, mods))) ?: false

    fun keyTaps(keys: List<Pair<Int, Int>>, expectedSessionId: Long, expectedKeyboardRevision: Long): Boolean =
        if (route == ControlRoute.HID) hid.keyTaps(keys, expectedSessionId, expectedKeyboardRevision)
        else agentEdit(keys.map { (usage, mods) -> key(usage, mods) }, expectedSessionId, expectedKeyboardRevision)

    fun agentEdit(commands: List<AgentWire.Command>, expectedSessionId: Long, expectedKeyboardRevision: Long): Boolean =
        route == ControlRoute.AGENT && expectedKeyboardRevision == link.keyboardRevision &&
            (activeAgent(expectedSessionId)?.enqueue(commands, expectedSessionId) ?: false)

    fun keyUp(expectedSessionId: Long? = null) {
        if (route == ControlRoute.HID) hid.keyUp(expectedSessionId) else activeAgent(expectedSessionId)?.resetKeys()
    }

    fun selfTest(onResult: (Boolean) -> Unit) {
        if (route == ControlRoute.HID) hid.selfTest(onResult) else onResult(false)
    }

    fun beginCalibration(mode: Int, display: Int, sessionId: Long? = null) =
        pointerCommand(AgentWire.CALIB_BEGIN, bytes(mode, display), sessionId)

    fun restorePointerCalibration(
        sessionId: Long, displays: Set<Int>, onResult: (Boolean) -> Unit,
    ): Boolean {
        val current = geometry?.takeIf { it.sessionId == sessionId && it.profile != null } ?: return false
        val connection = activeAgent(sessionId) ?: return false
        if (displays.isEmpty() || !current.displays.map { it.id }.containsAll(displays)) return false
        val commands = displays.map { AgentWire.Command(AgentWire.CAL_RESTORE, bytes(it, 0)) }
        return connection.enqueue(commands, sessionId) { accepted ->
            main.post { onResult(accepted && link.sessionId == sessionId) }
        }
    }

    fun beginOpticalControl(display: Int, sessionId: Long, onResult: (Boolean) -> Unit): Boolean {
        if (geometry?.opticalControl != true) return false
        val connection = activeAgent(sessionId) ?: return false
        return connection.enqueue(listOf(AgentWire.Command(AgentWire.CALIB_BEGIN, bytes(4, display))), sessionId) { accepted ->
            main.post { onResult(accepted && link.sessionId == sessionId) }
        }
    }

    fun calibrationCorner(corner: Int, yaw: Int, pitch: Int) =
        pointerCommand(AgentWire.CALIB_CORNER, bytes(corner, yaw, yaw shr 8, pitch, pitch shr 8))

    fun endCalibration(status: Int, residual: Int, sessionId: Long? = null) =
        pointerCommand(AgentWire.CALIB_END, bytes(status, residual, residual shr 8), sessionId)

    fun finishRecentering(dx: Int, dy: Int, sessionId: Long): Boolean =
        pointerAvailable && activeAgent(sessionId)?.enqueue(AgentWire.recenterAndAccept(dx, dy), sessionId) == true

    fun absoluteMotion(x: Int, y: Int, display: Int): Boolean {
        val move = absoluteCommand(x, y, display, droppable = true) ?: return false
        return activeAgent()?.enqueue(listOf(move)) == true
    }

    fun pointerClick(x: Int, y: Int, display: Int): Boolean {
        val move = absoluteCommand(x, y, display, droppable = false) ?: return false
        return activeAgent()?.tap(1, move) == true
    }

    fun opticalMotion(x: Int, y: Int, display: Int, sessionId: Long) = aimedMotion(x, y, display, sessionId)

    fun opticalClick(x: Int, y: Int, display: Int, sessionId: Long) = aimedClick(x, y, display, sessionId)

    fun cancelOpticalInput(sessionId: Long) = cancelAimInput(sessionId)

    fun aimedMotion(x: Int, y: Int, display: Int, sessionId: Long, validForMs: Long = 120): Boolean {
        val move = absoluteCommand(x, y, display, droppable = true) ?: return false
        val until = System.nanoTime() / 1_000_000L + validForMs
        return activeAgent(sessionId)?.enqueue(listOf(move), sessionId, opticalUntil = until) == true
    }

    fun aimHandoff(
        exit: RotationAim, entry: RotationAim, sessionId: Long, validForMs: Long, delivered: (Boolean) -> Unit,
    ): Boolean {
        fun boundary(aim: RotationAim) =
            absoluteCommand(aim.point.x.roundToInt(), aim.point.y.roundToInt(), aim.display.id, droppable = false)
        val first = boundary(exit) ?: return false
        val second = boundary(entry) ?: return false
        val until = System.nanoTime() / 1_000_000L + validForMs
        return activeAgent(sessionId)?.enqueueAbsolutePair(first, second, sessionId, until) { sent ->
            main.post { delivered(sent && link.sessionId == sessionId) }
        } == true
    }

    fun aimedClick(x: Int, y: Int, display: Int, sessionId: Long, validForMs: Long = 120, button: Int = 1): Boolean {
        val move = absoluteCommand(x, y, display, droppable = false) ?: return false
        val until = System.nanoTime() / 1_000_000L + validForMs
        return activeAgent(sessionId)?.tap(button, move, expected = sessionId, opticalUntil = until) == true
    }

    fun aimHold(
        x: Int, y: Int, display: Int, sessionId: Long, validForMs: Long, delivered: (Boolean) -> Unit,
    ): Boolean {
        val move = absoluteCommand(x, y, display, droppable = false) ?: return false
        val until = System.nanoTime() / 1_000_000L + validForMs
        return activeAgent(sessionId)?.setButtons(1, true, sessionId, move, until) { accepted ->
            main.post { delivered(accepted && link.sessionId == sessionId) }
        } == true
    }

    fun releaseAimHold(sessionId: Long): Boolean = activeAgent(sessionId)?.setButtons(1, false, sessionId) == true

    fun cancelAimInput(sessionId: Long) {
        activeAgent(sessionId)?.cancelOpticalInput(sessionId)
    }

    private fun absoluteCommand(x: Int, y: Int, display: Int, droppable: Boolean): AgentWire.Command? {
        val monitor = geometry?.displays?.firstOrNull { it.id == display } ?: return null
        if (x !in 0 until monitor.width || y !in 0 until monitor.height) return null
        return AgentWire.absolute(x, y, display, droppable)
    }

    private fun pointerCommand(type: Int, payload: ByteArray, sessionId: Long? = null): Boolean {
        if (!pointerAvailable) return false
        val connection = activeAgent(sessionId) ?: return false
        return connection.enqueue(listOf(AgentWire.Command(type, payload)), sessionId ?: connection.snapshot.id)
    }

    companion object {
        const val WINDOWS_SNIPPING_USAGE = 0x16
        const val WINDOWS_SNIPPING_MODIFIERS = Mods.LGUI or Mods.LSHIFT

        fun windowsSnippingAgentCommands(): List<AgentWire.Command> {
            val clearModifiers = AgentWire.Command(AgentWire.MODIFIERS, bytes(0, 255))
            // Clear previously suppressed modifiers and release the ones left held by KEY.
            return listOf(clearModifiers, key(WINDOWS_SNIPPING_USAGE, WINDOWS_SNIPPING_MODIFIERS), clearModifiers)
        }

        fun key(usage: Int, modifiers: Int = 0) = AgentWire.Command(AgentWire.KEY, bytes(modifiers, usage, 0))
    }
}
