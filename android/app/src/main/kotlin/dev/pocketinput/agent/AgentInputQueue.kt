package dev.pocketinput.agent

import dev.pocketinput.agent.AgentWire.bytes
import dev.pocketinput.agent.AgentWire.u8

internal const val QUEUE_CAPACITY = 256
private const val RELATIVE_BUTTON_LIFETIME = 120L

internal data class AgentInputItem(
    val command: AgentWire.Command,
    val complete: ((Boolean) -> Unit)? = null,
    val deadline: Long? = null,
    val second: AgentWire.Command? = null,
    val relativeButtonPress: Boolean = false,
    val backgroundSafe: Boolean = false,
) {
    val relativePointerMotion: Boolean
        get() = deadline != null && command.type in AgentWire.MOTION..AgentWire.MOTION16

    val aimedInput: Boolean
        get() = deadline != null && !relativePointerMotion && !relativeButtonPress && command.type != AgentWire.WHEEL
}

internal class AgentPendingInput(val item: AgentInputItem, val frame: AgentWire.Frame, var sentAt: Long) {
    var tries = 1
        private set
    var canRetry = true
        private set
    val continuesText get() = frame.type == AgentWire.TEXT && u8(frame.payload, 0) != 0

    fun pause() {
        if (!item.backgroundSafe) canRetry = false
    }

    fun beginRetry(now: Long): Boolean {
        if (!canRetry) return false
        tries++
        sentAt = now
        return true
    }
}

internal fun ArrayDeque<AgentInputItem>.discard(predicate: (AgentInputItem) -> Boolean) {
    removeAll {
        if (!predicate(it)) false else {
            it.complete?.invoke(false)
            true
        }
    }
}

internal fun ArrayDeque<AgentInputItem>.enqueueInput(
    commands: List<AgentWire.Command>,
    opticalUntil: Long?,
    relativeButtons: Boolean,
    complete: ((Boolean) -> Unit)?,
    now: Long,
): Boolean {
    if (commands.isEmpty()) return true
    if (commands.size > QUEUE_CAPACITY) return false
    val command = commands.singleOrNull()
    if (command != null && complete == null && replaceMovement(command, opticalUntil, now)) return true
    val capacity = if (command?.isCalibrationCancel() == true) QUEUE_CAPACITY + 1 else QUEUE_CAPACITY
    while (size + commands.size > capacity && removeFirstMovement()) Unit
    if (size + commands.size > capacity) return false
    val deadline = opticalUntil ?: if (relativeButtons) now + RELATIVE_BUTTON_LIFETIME else null
    commands.forEachIndexed { index, command ->
        // A release must still be sent if its press already left the queue.
        val release = command.type == AgentWire.BUTTON && u8(command.payload, 0) and u8(command.payload, 1) == 0
        addLast(AgentInputItem(
            command, complete.takeIf { index == commands.lastIndex }, deadline.takeUnless { release },
            relativeButtonPress = relativeButtons && command.type == AgentWire.BUTTON && !release,
        ))
    }
    return true
}

internal fun ArrayDeque<AgentInputItem>.pauseInput(capabilities: Int): Boolean {
    // A nonzero first offset means Windows may already be holding the start of a Unicode block.
    val first = firstOrNull()?.command
    if (first?.type == AgentWire.TEXT && u8(first.payload, 0) != 0) return false
    discard { true }
    releaseInput()
    if (capabilities and AgentWire.CAP_POINTER != 0) {
        addLast(AgentInputItem(AgentWire.Command(AgentWire.CALIB_END, bytes(1, 0, 0)), backgroundSafe = true))
    }
    return true
}

internal fun ArrayDeque<AgentInputItem>.releaseInput() {
    addLast(AgentInputItem(AgentWire.Command(AgentWire.MODIFIERS, bytes(0, 255)), backgroundSafe = true))
    addLast(AgentInputItem(agentButton(0, 0x1F), backgroundSafe = true))
}

internal fun agentButton(mask: Int, changed: Int) = AgentWire.Command(AgentWire.BUTTON, bytes(mask, changed, 0, 0))

internal fun AgentWire.Command.pinnedAbsolute() =
    type == AgentWire.ABSOLUTE && !droppable && !reliable && payload.size == 6 && u8(payload, 5) == 1

internal fun AgentWire.Command.withButtonChanges(previous: Int): AgentWire.Command {
    if (type != AgentWire.BUTTON) return this
    // A queued release can carry a held bit from a press the writer later discards.
    val changes = AgentWire.u8(payload, 1)
    val target = (previous and changes.inv()) or (AgentWire.u8(payload, 0) and changes)
    return copy(payload = payload.copyOf().apply { this[0] = target.toByte() })
}

internal fun ArrayDeque<AgentInputItem>.replaceMovement(command: AgentWire.Command, deadline: Long?, now: Long): Boolean {
    val recent = lastOrNull() ?: return false
    if (!command.droppable || !recent.command.droppable || recent.complete != null) return false
    val absolute = command.type == AgentWire.ABSOLUTE
    if (absolute != (recent.command.type == AgentWire.ABSOLUTE)) return false
    var expires = deadline
    if (!absolute) {
        val previousDeadline = recent.deadline
        if ((deadline == null) != (previousDeadline == null)) return false
        if (deadline != null && previousDeadline != null) {
            if (deadline <= now) return false
            if (previousDeadline <= now) {
                removeLast()
                return false
            }
            expires = minOf(previousDeadline, deadline)
        }
    }
    val replacement = if (absolute) command else AgentWire.motion(
        AgentWire.motionAxis(recent.command, 0) + AgentWire.motionAxis(command, 0),
        AgentWire.motionAxis(recent.command, 1) + AgentWire.motionAxis(command, 1),
    )
    removeLast()
    addLast(AgentInputItem(replacement, deadline = expires))
    return true
}

internal fun ArrayDeque<AgentInputItem>.removeFirstMovement(): Boolean {
    val index = indexOfFirst { it.command.droppable }
    if (index < 0) return false
    removeAt(index)
    return true
}
