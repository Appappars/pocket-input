package dev.pocketinput.ui.trackpad

import android.os.SystemClock
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import dev.pocketinput.data.SettingsState
import dev.pocketinput.service.RoutedInput

private const val KEY_D = 0x07
private const val KEY_TAB = 0x2B
private const val MOD_LSHIFT = 0x02
private const val MOD_LALT = 0x04
private const val MOD_LGUI = 0x08

internal fun RoutedInput.trackpadSwipe(direction: TrackpadMath.ThreeFinger, sessionId: Long? = null) {
    when (direction) {
        TrackpadMath.ThreeFinger.UP -> keyTap(KEY_D, MOD_LGUI, sessionId)
        TrackpadMath.ThreeFinger.RIGHT -> keyTap(KEY_TAB, MOD_LALT, sessionId)
        TrackpadMath.ThreeFinger.LEFT -> keyTap(KEY_TAB, MOD_LALT or MOD_LSHIFT, sessionId)
        TrackpadMath.ThreeFinger.NONE -> Unit
    }
}

@OptIn(ExperimentalComposeUiApi::class)
internal fun Modifier.trackpadPointerInput(
    settings: SettingsState,
    density: Float,
    sessionId: Long,
    owner: Any? = null,
    padSize: (() -> TrackpadSize)? = null,
    isLeftLatched: () -> Boolean = { false },
    singleFinger: TrackpadSingleFinger = TrackpadSingleFinger.RELATIVE_MOTION,
    emit: (TrackpadAction) -> Unit,
): Modifier = pointerInput(owner, sessionId, density, settings, singleFinger) {
    if (sessionId == 0L) return@pointerInput
    val recognizer = TrackpadGestures(settings, density, padSize, isLeftLatched, singleFinger, emit)
    try {
        awaitPointerEventScope {
            var needsDown = true
            var waitForUp = false
            while (true) {
                val deadline = recognizer.nextDeadlineMs
                val event = if (deadline == null) {
                    awaitPointerEvent()
                } else {
                    val waitMs = (deadline - SystemClock.uptimeMillis()).coerceAtLeast(1L)
                    withTimeoutOrNull(waitMs) { awaitPointerEvent() }
                }
                if (event == null) {
                    recognizer.advance(SystemClock.uptimeMillis())
                    continue
                }
                if (event.changes.isEmpty()) continue

                val pressed = event.changes.any { it.pressed }
                if (event.changes.any { it.isConsumed }) {
                    recognizer.cancel()
                    waitForUp = pressed
                    needsDown = true
                    continue
                }
                if (waitForUp) {
                    waitForUp = pressed
                    continue
                }
                if (needsDown && event.changes.none { it.pressed && !it.previousPressed }) {
                    waitForUp = pressed
                    continue
                }

                if (event.changes.count { it.pressed } <= 1) {
                    // Coalesced touch samples preserve the timing of motion and of cancelled taps.
                    val samples = ArrayList<PointerSample>(event.changes.size * 4)
                    for (change in event.changes) {
                        val wasPressed = change.pressed || change.previousPressed
                        for (historical in change.historical) {
                            samples += PointerSample(
                                change.id.value,
                                historical.position.x / density,
                                historical.position.y / density,
                                wasPressed,
                                historical.uptimeMillis,
                            )
                        }
                        samples += PointerSample(
                            change.id.value,
                            change.position.x / density,
                            change.position.y / density,
                            change.pressed,
                            change.uptimeMillis,
                        )
                    }
                    for (frame in buildPointerFrames(samples)) {
                        recognizer.onFrame(frame.timeMs, frame.contacts)
                    }
                } else {
                    recognizer.onFrame(
                        event.changes.first().uptimeMillis,
                        event.changes.map {
                            TrackpadContact(
                                it.id.value,
                                TrackpadPoint(it.position.x / density, it.position.y / density),
                                it.pressed,
                            )
                        },
                    )
                }
                event.changes.forEach { it.consume() }
                needsDown = !pressed
            }
        }
    } finally {
        recognizer.cancel()
    }
}
