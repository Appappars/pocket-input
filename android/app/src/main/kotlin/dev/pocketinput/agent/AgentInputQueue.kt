package dev.pocketinput.agent

internal data class AgentInputItem(
    val command: AgentWire.Command,
    val complete: ((Boolean) -> Unit)? = null,
    val deadline: Long? = null,
    val second: AgentWire.Command? = null,
    val relativeButtonPress: Boolean = false,
) {
    val relativePointerMotion: Boolean
        get() = deadline != null && command.type in AgentWire.MOTION..AgentWire.MOTION16

    val aimedInput: Boolean
        get() = deadline != null && !relativePointerMotion && !relativeButtonPress && command.type != AgentWire.WHEEL
}

internal fun ArrayDeque<AgentInputItem>.discard(predicate: (AgentInputItem) -> Boolean) {
    removeAll {
        if (!predicate(it)) false else {
            it.complete?.invoke(false)
            true
        }
    }
}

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
