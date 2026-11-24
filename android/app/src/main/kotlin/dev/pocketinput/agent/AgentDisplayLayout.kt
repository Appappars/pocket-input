package dev.pocketinput.agent

import dev.pocketinput.agent.AgentWire.i32
import dev.pocketinput.agent.AgentWire.u16
import dev.pocketinput.agent.AgentWire.u8
import dev.pocketinput.ui.pointer.PointerDisplay
import dev.pocketinput.ui.pointer.PointerGeometry

internal class AgentDisplayLayout {
    private data class Origin(val id: Int, val left: Int? = null, val top: Int? = null)

    private val displays = mutableListOf<PointerDisplay>()
    private var origin: Origin? = null

    fun clear() {
        displays.clear()
        origin = null
    }

    fun receiveOrigin(snapshot: AgentSession.Snapshot, body: ByteArray) {
        if (body.size != 6 || snapshot.wireMinor < 4) throw ProtocolException()
        checkTransfer(snapshot)
        val id = u8(body, 0)
        val partial = origin ?: Origin(id)
        if (id != partial.id || displays.any { it.id == id }) throw ProtocolException()
        val coordinate = i32(body, 1)
        origin = when (u8(body, 5)) {
            0 -> if (partial.left == null) partial.copy(left = coordinate) else throw ProtocolException()
            1 -> if (partial.top == null) partial.copy(top = coordinate) else throw ProtocolException()
            else -> throw ProtocolException()
        }
    }

    fun receiveDisplay(snapshot: AgentSession.Snapshot, body: ByteArray, accepted: Long): PointerGeometry? {
        if (body.size != 6) throw ProtocolException()
        checkTransfer(snapshot)
        val width = u16(body, 0)
        val height = u16(body, 2)
        val id = u8(body, 4)
        val flags = u8(body, 5)
        if (width == 0 || height == 0 || flags and 0xFC != 0 || displays.any { it.id == id }) {
            throw ProtocolException()
        }
        val monitorOrigin = origin
        if (snapshot.wireMinor >= 4 &&
            (monitorOrigin?.id != id || monitorOrigin.left == null || monitorOrigin.top == null)
        ) throw ProtocolException()
        origin = null
        displays.add(PointerDisplay(width, height, id, flags and 1 != 0, monitorOrigin?.left, monitorOrigin?.top))
        if (flags and 2 == 0) return null
        if (displays.count { it.primary } != 1) throw ProtocolException()

        val liveCaps = AgentWire.CAP_POINTER_FEEDBACK or AgentWire.CAP_POINTER_LIVE
        val spatialCaps = AgentWire.CAP_POINTER_FEEDBACK or AgentWire.CAP_POINTER_SPATIAL
        val opticalCaps = AgentWire.CAP_POINTER_FEEDBACK or AgentWire.CAP_POINTER_OPTICAL
        return PointerGeometry(
            snapshot.id, displays.toList(), accepted,
            liveFeedback = snapshot.capabilities and liveCaps == liveCaps,
            spatialPointer = snapshot.capabilities and spatialCaps == spatialCaps,
            opticalReference = snapshot.capabilities and opticalCaps == opticalCaps,
            opticalControl = snapshot.wireMinor >= 2 && snapshot.capabilities and opticalCaps == opticalCaps,
            multiDisplay = snapshot.wireMinor >= 3,
        )
    }

    private fun checkTransfer(snapshot: AgentSession.Snapshot) {
        if (snapshot.id == 0L || snapshot.medium != AgentWire.RFCOMM || snapshot.geometry != null ||
            snapshot.capabilities and AgentWire.CAP_POINTER == 0
        ) throw ProtocolException()
    }
}
