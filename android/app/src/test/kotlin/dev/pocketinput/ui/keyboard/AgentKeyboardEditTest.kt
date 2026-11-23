package dev.pocketinput.ui.keyboard

import dev.pocketinput.agent.AgentWire
import dev.pocketinput.agent.AgentWire.bytes
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class AgentKeyboardEditTest {
    @Test
    fun sharedHighSurrogateIsNotMistakenForAnUnchangedPrefix() {
        val edit = checkNotNull(planAgentKeyboardEdit("x🙂", "x😊"))
        assertEquals("x😊", edit.localText)
        assertEquals(listOf(AgentWire.KEY, AgentWire.TEXT), edit.commands.map { it.type })
        assertArrayEquals(bytes(0, Usages.BACKSPACE, 0), edit.commands.first().payload)
        assertArrayEquals(bytes(0, 0x3d, 0xd8, 0x0a, 0xde, 1), edit.commands.last().payload)
    }

    @Test
    fun deletingZwjAndCombiningClustersUsesOneBackspaceEach() {
        val edit = checkNotNull(planAgentKeyboardEdit("x👩‍💻e\u0301", "x"))
        assertEquals(listOf(Usages.BACKSPACE, Usages.BACKSPACE), edit.commands.map { it.payload[1].toInt() })
    }

    @Test
    fun replacingAClusterNavigatesAcrossRetainedSuffixByGrapheme() {
        val edit = checkNotNull(planAgentKeyboardEdit("xA👩‍💻", "xBe\u0301👩‍💻"))
        assertEquals(
            listOf(Usages.ARROW_LEFT, Usages.BACKSPACE, Usages.ARROW_RIGHT),
            edit.commands.filter { it.type == AgentWire.KEY }.map { it.payload[1].toInt() },
        )
    }

    @Test
    fun cjkAndCyrillicStayUnicodeWhileEnterIsASeparateKey() {
        val edit = checkNotNull(planAgentKeyboardEdit("", "中\nЯ"))
        assertEquals("Я", edit.localText)
        assertEquals(2, edit.droppedPrefix)
        assertEquals(listOf(AgentWire.TEXT, AgentWire.KEY, AgentWire.TEXT), edit.commands.map { it.type })
        assertArrayEquals(bytes(0, 0x2d, 0x4e, 0, 0, 1), edit.commands[0].payload)
        assertArrayEquals(bytes(0, Usages.ENTER, 0), edit.commands[1].payload)
        assertArrayEquals(bytes(0, 0x2f, 0x04, 0, 0, 1), edit.commands[2].payload)
    }
}
