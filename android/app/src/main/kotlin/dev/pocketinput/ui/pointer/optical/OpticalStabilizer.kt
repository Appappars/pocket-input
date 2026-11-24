package dev.pocketinput.ui.pointer.optical

import dev.pocketinput.ui.pointer.PointerPoint
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.sqrt

internal class OpticalStabilizer {
    private data class ShapeChange(val largest: Double, val deformation: Double, val rms: Double)
    private data class Suspect(val outline: List<OpticalPoint>, val timestamp: Long)

    private var lastSeen: Long? = null
    private var lastAccepted = 0L
    private var rawOutline: List<OpticalPoint>? = null
    private var filtered: OpticalScreenReading? = null
    private var suspect: Suspect? = null

    fun reset() {
        lastSeen = null
        lastAccepted = 0
        rawOutline = null
        filtered = null
        suspect = null
    }

    fun update(reading: OpticalScreenReading, timestampNanos: Long): OpticalScreenReading? {
        val seen = lastSeen
        if (timestampNanos < 0 || (seen != null && timestampNanos <= seen)) return reject()
        if (seen != null && timestampNanos - seen > RESET_GAP_NS) reset()
        lastSeen = timestampNanos

        val outline = reading.outline
        val phone = reading.phone?.takeIf { it.right.isFinite() && it.down.isFinite() && it.distance > 0 &&
            it.distance.isFinite() }
        val aim = reading.aim?.takeIf { it.x.isFinite() && it.y.isFinite() && it.x >= 0 && it.y >= 0 }
        if (outline == null) {
            rawOutline = null
            filtered = null
            suspect = null
            return reading.copy(phone = phone, aim = null)
        }

        val orientation = outline.orientation() ?: return reject()
        val previousRaw = rawOutline
        val previous = filtered
        val previousOutline = previous?.outline
        if (previousRaw == null || previousOutline == null) {
            val first = reading.copy(outline = outline.toList(), phone = phone, aim = aim)
            accept(outline, first, timestampNanos)
            return first
        }
        if (orientation != previousRaw.orientation()) return reject()

        val rawChange = change(previousRaw, outline)
        val perspectiveJump = rawChange.largest > JUMP_LIMIT && rawChange.deformation > DEFORMATION_LIMIT
        if (perspectiveJump) {
            val waiting = suspect
            if (waiting == null || timestampNanos - waiting.timestamp > CONFIRMATION_WINDOW_NS ||
                change(waiting.outline, outline).largest > CONFIRMATION_LIMIT
            ) {
                suspect = Suspect(outline.toList(), timestampNanos)
                return reject(keepSuspect = true)
            }
        }

        val elapsed = ((timestampNanos - lastAccepted) / 1e9).coerceIn(0.001, 0.10)
        val distance = maxOf(rawChange.rms, change(previousOutline, outline).rms * 0.7)
        val moving = ((distance - 0.012) / 0.063).coerceIn(0.0, 1.0)
        val timeConstant = 0.18 - moving * 0.125
        val alpha = 1 - exp(-elapsed / timeConstant)
        val easedOutline = previousOutline.zip(outline) { from, to ->
            OpticalPoint(blend(from.x, to.x, alpha), blend(from.y, to.y, alpha))
        }
        val result = reading.copy(
            outline = easedOutline.takeIf { it.orientation() == orientation } ?: outline.toList(),
            phone = phone?.let { next ->
                previous.phone?.let { from ->
                    OpticalPhonePosition(
                        blend(from.right, next.right, alpha),
                        blend(from.down, next.down, alpha),
                        blend(from.distance, next.distance, alpha),
                    )
                } ?: next
            },
            aim = aim?.let { next ->
                previous.aim?.let { from ->
                    PointerPoint(blend(from.x, next.x, alpha), blend(from.y, next.y, alpha))
                } ?: next
            },
        )
        accept(outline, result, timestampNanos)
        return result
    }

    private fun accept(outline: List<OpticalPoint>, result: OpticalScreenReading, timestamp: Long) {
        rawOutline = outline.toList()
        filtered = result
        lastAccepted = timestamp
        suspect = null
    }

    private fun reject(keepSuspect: Boolean = false): OpticalScreenReading? {
        if (!keepSuspect) suspect = null
        filtered = filtered?.copy(aim = null)
        return null
    }

    private fun List<OpticalPoint>.orientation(): Boolean? {
        if (size != 4 || any { it.x !in -16.0..16.0 || it.y !in -16.0..16.0 }) return null
        val turns = indices.map { index ->
            val a = this[index]
            val b = this[(index + 1) % size]
            val c = this[(index + 2) % size]
            (b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - b.x)
        }
        return when {
            turns.all { it > 1e-10 } -> true
            turns.all { it < -1e-10 } -> false
            else -> null
        }
    }

    private fun change(from: List<OpticalPoint>, to: List<OpticalPoint>): ShapeChange {
        val dx = DoubleArray(4) { to[it].x - from[it].x }
        val dy = DoubleArray(4) { to[it].y - from[it].y }
        val meanX = dx.average()
        val meanY = dy.average()
        return ShapeChange(
            largest = dx.indices.maxOf { hypot(dx[it], dy[it]) },
            deformation = dx.indices.maxOf { hypot(dx[it] - meanX, dy[it] - meanY) },
            rms = sqrt(dx.indices.sumOf { dx[it] * dx[it] + dy[it] * dy[it] } / dx.size),
        )
    }

    private companion object {
        const val RESET_GAP_NS = 250_000_000L
        const val CONFIRMATION_WINDOW_NS = 120_000_000L
        const val JUMP_LIMIT = 0.12
        const val DEFORMATION_LIMIT = 0.06
        const val CONFIRMATION_LIMIT = 0.10

        fun blend(from: Double, to: Double, alpha: Double) = from + (to - from) * alpha
    }
}
