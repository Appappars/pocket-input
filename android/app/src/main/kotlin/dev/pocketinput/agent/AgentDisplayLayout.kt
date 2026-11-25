package dev.pocketinput.agent

import dev.pocketinput.agent.AgentWire.i32
import dev.pocketinput.agent.AgentWire.hex
import dev.pocketinput.agent.AgentWire.u16
import dev.pocketinput.agent.AgentWire.u8
import dev.pocketinput.ui.pointer.PointerFeedback
import dev.pocketinput.ui.pointer.PointerDisplay
import dev.pocketinput.ui.pointer.PointerAnchor
import dev.pocketinput.ui.pointer.PointerCalibrationProfile
import dev.pocketinput.ui.pointer.PointerGeometry

internal class AgentDisplayLayout(profileScope: () -> String? = { null }) {
    private data class Origin(val id: Int, val left: Int? = null, val top: Int? = null)

    private val displays = mutableListOf<PointerDisplay>()
    private val scope by lazy(profileScope)
    private val layout = ByteArray(20)
    private var layoutParts = 0
    private var origin: Origin? = null

    fun clear() {
        displays.clear()
        origin = null
        layoutParts = 0
    }

    fun receive(snapshot: AgentSession.Snapshot, type: Int, body: ByteArray, accepted: Long): PointerGeometry? {
        return when (type) {
            AgentWire.GEOMETRY -> receiveDisplay(snapshot, body, accepted)
            AgentWire.DISPLAY_ORIGIN -> { receiveOrigin(snapshot, body); null }
            AgentWire.DISPLAY_LAYOUT -> { receiveLayout(snapshot, body); null }
            else -> throw ProtocolException()
        }
    }

    fun receiveAnchor(snapshot: AgentSession.Snapshot, body: ByteArray, revision: Long): PointerAnchor {
        if (body.size != 6 || snapshot.capabilities and AgentWire.CAP_POINTER == 0) throw ProtocolException()
        val x = u16(body, 0)
        val y = u16(body, 2)
        val display = u8(body, 4)
        val flags = u8(body, 5)
        val monitor = snapshot.geometry?.displays?.firstOrNull { it.id == display } ?: throw ProtocolException()
        val practiceMarker = snapshot.wireMinor >= AgentWire.PRACTICE_MINOR && AgentWire.isPracticeMarker(flags)
        if (x >= monitor.width || y >= monitor.height || (flags !in 0..5 && !practiceMarker)) throw ProtocolException()
        return PointerAnchor(x, y, display, flags, revision)
    }

    fun receiveLayout(snapshot: AgentSession.Snapshot, body: ByteArray) {
        checkTransfer(snapshot)
        if (snapshot.wireMinor < 5 || body.size != 6 || origin != null || displays.isNotEmpty() ||
            layoutParts >= 4 || u8(body, 0) != layoutParts
        ) throw ProtocolException()
        body.copyInto(layout, destinationOffset = layoutParts * 5, startIndex = 1)
        layoutParts++
    }

    fun receiveOrigin(snapshot: AgentSession.Snapshot, body: ByteArray) {
        if (body.size != 6 || snapshot.wireMinor < 4) throw ProtocolException()
        checkTransfer(snapshot)
        requireLayout(snapshot)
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
        requireLayout(snapshot)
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
            aimPractice = snapshot.wireMinor >= AgentWire.PRACTICE_MINOR,
            profile = if (snapshot.wireMinor >= 5 && layout.any { it != 0.toByte() }) {
                scope?.let { PointerCalibrationProfile(it, hex(layout)) }
            } else null,
        )
    }

    private fun checkTransfer(snapshot: AgentSession.Snapshot) {
        if (snapshot.id == 0L || snapshot.medium != AgentWire.RFCOMM || snapshot.geometry != null ||
            snapshot.capabilities and AgentWire.CAP_POINTER == 0
        ) throw ProtocolException()
    }

    private fun requireLayout(snapshot: AgentSession.Snapshot) {
        if (snapshot.wireMinor >= 5 && layoutParts != 4) throw ProtocolException()
    }
}

internal fun AgentSession.Snapshot.withPointerStatus(body: ByteArray, expired: () -> Unit): AgentSession.Snapshot {
    val geometry = geometry ?: throw ProtocolException()
    if (capabilities and AgentWire.CAP_POINTER_FEEDBACK == 0 ||
        body.size != 2 || u8(body, 1) != 0
    ) throw ProtocolException()
    val feedback = PointerFeedback.entries.getOrNull(u8(body, 0)) ?: throw ProtocolException()
    if (feedback == PointerFeedback.OPTICAL_EXPIRED) {
        if (!geometry.opticalControl) throw ProtocolException()
        expired()
    }
    val appliedAt = if (feedback == PointerFeedback.MOVEMENT_APPLIED) System.nanoTime() else null
    return copy(geometry = geometry.copy(feedback = feedback, appliedAtNanos = appliedAt))
}
