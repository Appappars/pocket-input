package dev.pocketinput.hid

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkSnapshotTest {
    @Test
    fun windowsPauseKeepsTheChannelButRevokesInput() {
        val active = LinkSnapshot(state = LinkState.CONNECTED, sessionId = 127L, agentBlocked = 0)
        val paused = active.copy(state = LinkState.REGISTERED, sessionId = 0L, agentBlocked = 3)
        assertTrue(active.canSendInput)
        assertFalse(active.isInputBlocked)
        assertTrue(paused.isInputBlocked)
        assertFalse(paused.canSendInput)
        assertFalse(paused.copy(state = LinkState.FAILED).isInputBlocked)
        assertFalse(active.copy(sessionId = 0L).canSendInput)
    }
}
