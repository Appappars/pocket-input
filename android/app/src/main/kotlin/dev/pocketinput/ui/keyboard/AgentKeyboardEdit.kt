package dev.pocketinput.ui.keyboard

import dev.pocketinput.agent.AgentWire
import dev.pocketinput.service.RoutedInput

internal data class AgentKeyboardEdit(
    val localText: String,
    val commands: List<AgentWire.Command>,
    val droppedPrefix: Int,
)

private val grapheme = Regex("\\X")

internal fun planAgentKeyboardEdit(previousText: String, nextText: String): AgentKeyboardEdit? {
    val previous = grapheme.findAll(previousText).toList()
    val next = grapheme.findAll(nextText).toList()
    val common = minOf(previous.size, next.size)

    var retainedPrefix = 0
    while (retainedPrefix < common && previous[retainedPrefix].value == next[retainedPrefix].value) {
        retainedPrefix++
    }
    var retainedSuffix = 0
    if ('\n' !in nextText) {
        while (retainedPrefix + retainedSuffix < common &&
            previous[previous.lastIndex - retainedSuffix].value == next[next.lastIndex - retainedSuffix].value
        ) {
            retainedSuffix++
        }
    }

    val start = next.getOrNull(retainedPrefix)?.range?.first ?: nextText.length
    val end = next.getOrNull(next.size - retainedSuffix)?.range?.first ?: nextText.length
    val commands = buildList {
        repeat(retainedSuffix) { add(RoutedInput.key(Usages.ARROW_LEFT)) }
        repeat(previous.size - retainedPrefix - retainedSuffix) { add(RoutedInput.key(Usages.BACKSPACE)) }
        nextText.substring(start, end).split('\n').forEachIndexed { index, part ->
            if (index > 0) add(RoutedInput.key(Usages.ENTER))
            addAll(AgentWire.textCommands(part) ?: return null)
        }
        repeat(retainedSuffix) { add(RoutedInput.key(Usages.ARROW_RIGHT)) }
    }
    val minimumTailStart = maxOf(nextText.lastIndexOf('\n') + 1, nextText.length - MAX_EDITABLE_TAIL)
    val tailStart = next.firstOrNull { it.range.first >= minimumTailStart }?.range?.first ?: nextText.length
    return AgentKeyboardEdit(nextText.substring(tailStart), commands, tailStart)
}
