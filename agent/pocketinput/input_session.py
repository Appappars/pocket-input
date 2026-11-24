"""Per-connection Windows input and pointer calibration state."""

import logging
import struct
import time
from dataclasses import dataclass

from .display_layout import Monitor
from .injector import Event, InjectionFailure, Injector, absolute_position
from .protocol import PRACTICE_MODE, Error, Kind, PointerState, ProtocolError, TextChunks

LOG = logging.getLogger(__name__)
FIRST_MOTION_WAIT_S = 5
CENTER_TARGET_STEP = 4
RECENTER_TARGET_STEP = 5
RECENTER_COMPLETE_STEP = 6
SPATIAL_MARKER_STEP = 7
OPTICAL_MARKER_STEP = 8
OPTICAL_CONTROL_STEP = 9
OPTICAL_STEPS = {OPTICAL_MARKER_STEP, OPTICAL_CONTROL_STEP}
PRACTICE_TARGETS = ((27, 27), (17, 35), (73, 27), (83, 35), (73, 73), (83, 65), (27, 73), (17, 65))
PRACTICE_FIRST_STEP = 10
PRACTICE_COMPLETE = PRACTICE_FIRST_STEP + len(PRACTICE_TARGETS)
PRACTICE_TARGET_STEPS = range(PRACTICE_FIRST_STEP, PRACTICE_COMPLETE)
PRACTICE_STEPS = range(PRACTICE_FIRST_STEP, PRACTICE_COMPLETE + 1)
CALIBRATION_TIMEOUT_S = 95
PRACTICE_TIMEOUT_S = 150
OPTICAL_CLICK_FRESHNESS_S = 0.5
CALIBRATION_MODES = ("full", "recenter", "spatial", "optical", "optical_control", "practice")


@dataclass(frozen=True)
class GyroProgress:
    display: int
    state: PointerState
    last_motion: float | None
    first_motion_deadline: float | None
    reported_other_display: bool


class InputSession:
    def __init__(self, injector: Injector, monitors: list[Monitor], marker, *, multi_display=False):
        self.injector = injector
        self.monitors = monitors
        self.marker = marker
        self.text = TextChunks()
        self.display = 0
        self.multi_display = multi_display
        self.calibrated_displays: set[int] = set()
        self.spatial_calibration = False
        self.step = None
        self.calibration_deadline = 0.0
        self.pointer_state = PointerState.NEEDS_CALIBRATION
        self.last_pointer_motion = None
        self.first_motion_deadline = None
        self.reported_other_display = False
        self.gyro_progress: GyroProgress | None = None
        self.optical_pin: tuple[tuple[int, int], float] | None = None
        self.optical_buttons = 0
        self.awaiting_gyro_receipt = False
        self.optical_requires_cancel = False

    @property
    def reported_pointer_state(self):
        if self.optical_requires_cancel:
            return PointerState.OPTICAL_EXPIRED
        if self.pointer_state == PointerState.MOVEMENT_APPLIED and self.awaiting_gyro_receipt:
            return PointerState.READY
        return self.pointer_state

    def monitor_center(self):
        monitor = self.monitors[self.display]
        return monitor.width // 2, monitor.height // 2

    def target(self, step: int) -> tuple[Kind, bytes]:
        monitor = self.monitors[self.display]
        if step in PRACTICE_TARGET_STEPS:
            horizontal, vertical = PRACTICE_TARGETS[step - PRACTICE_FIRST_STEP]
            x = (monitor.width - 1) * horizontal // 100
            y = (monitor.height - 1) * vertical // 100
        else:
            mx = min(24, (monitor.width - 1) // 4)
            my = min(24, (monitor.height - 1) // 4)
            right = monitor.width - 1 - mx
            bottom = monitor.height - 1 - my
            center = self.monitor_center()
            x, y = [(mx, my), (right, my), (right, bottom), (mx, bottom), center, center][step]
        self.marker.show(monitor.left + x, monitor.top + y)
        self.step = step
        return Kind.ANCHOR, struct.pack("<HHBB", x, y, self.display, step)

    def reference_marker(self, step):
        monitor = self.monitors[self.display]
        side = min(480, min(monitor.width, monitor.height) * 2 // 5)
        if side < 80:
            raise ProtocolError(Error.LENGTH, Kind.CAL_BEGIN)
        x = monitor.left + (monitor.width - side) // 2
        y = monitor.top + (monitor.height - side) // 2
        show = self.marker.show_spatial if step == SPATIAL_MARKER_STEP else self.marker.show_optical
        show(x, y, side)
        self.step = step

    def finish_calibration(self, *, accepted: bool, reason: str = "rejected") -> None:
        if self.step in OPTICAL_STEPS:
            retained = self.injector.button_mask() & ~self.optical_buttons
            self.injector.send(self.injector.button_events(retained), release=True)
        if self.marker.hide() is False:
            raise InjectionFailure
        if self.gyro_progress is not None:
            previous = self.gyro_progress
            self.display = previous.display
            self.pointer_state = previous.state
            self.last_pointer_motion = previous.last_motion
            self.first_motion_deadline = previous.first_motion_deadline
            self.reported_other_display = previous.reported_other_display
            self.awaiting_gyro_receipt = previous.state == PointerState.MOVEMENT_APPLIED
            self.optical_requires_cancel = reason == "timeout" and self.step == OPTICAL_CONTROL_STEP
            self.gyro_progress = None
            self.optical_pin = None
            self.optical_buttons = 0
            LOG.info("pointer_optical_stopped reason=%s", reason)
        elif accepted:
            if self.step in {CENTER_TARGET_STEP, RECENTER_COMPLETE_STEP}:
                position = absolute_position(self.monitors, self.display, *self.monitor_center())
                self.injector.send([Event("absolute", *position)])
            self.mark_calibrated(self.display, spatial=self.step == SPATIAL_MARKER_STEP)
            LOG.info("pointer_calibration_accepted")
        else:
            self.pointer_state = PointerState.READY if self.calibrated_displays else PointerState.NEEDS_CALIBRATION
            LOG.info("pointer_calibration_stopped reason=%s", reason)
        self.step = None

    def mark_calibrated(self, display, *, spatial=False):
        if not self.multi_display or spatial or self.spatial_calibration:
            self.calibrated_displays.clear()
        self.calibrated_displays.add(display)
        self.spatial_calibration = spatial
        self.pointer_state = PointerState.READY
        self.last_pointer_motion = None
        self.first_motion_deadline = time.monotonic() + FIRST_MOTION_WAIT_S
        self.reported_other_display = False
        self.awaiting_gyro_receipt = False

    def report_pointer_stall(self, now: float) -> None:
        if (self.step in (None, OPTICAL_CONTROL_STEP) and self.first_motion_deadline is not None
                and now >= self.first_motion_deadline):
            self.first_motion_deadline = None
            LOG.info("pointer_no_applied_movement_after_calibration")

    def clear(self) -> None:
        if self.step is not None:
            LOG.info("pointer_calibration_stopped reason=session_ended")
        self.marker.hide()
        self.step = None
        self.text = TextChunks()

    def absolute(self, data):
        x, y, monitor, flags = struct.unpack("<HHBB", data)
        optical = self.step == OPTICAL_CONTROL_STEP
        if optical:
            self.optical_pin = None
            if monitor != self.display:
                return
        elif self.step is not None:
            return
        position = absolute_position(self.monitors, monitor, x, y)
        self.injector.send([Event("absolute", *position)])
        if optical or monitor in self.calibrated_displays:
            first = self.last_pointer_motion is None
            now = time.monotonic()
            self.last_pointer_motion = now
            self.first_motion_deadline = None
            self.pointer_state = PointerState.MOVEMENT_APPLIED
            self.awaiting_gyro_receipt = False
            if optical:
                self.calibration_deadline = now + CALIBRATION_TIMEOUT_S
                if flags & 1:
                    self.optical_pin = (position, now + OPTICAL_CLICK_FRESHNESS_S)
            if first:
                LOG.info("pointer_first_movement_applied")
        elif not self.reported_other_display:
            self.reported_other_display = True
            LOG.info("pointer_movement_applied_without_matching_calibration")

    def optical_click(self, data):
        target, changed, _, _ = data
        if (target | changed) & ~0x1F:
            raise ProtocolError(Error.LENGTH, Kind.BUTTON)
        pin, self.optical_pin = self.optical_pin, None
        held = self.injector.button_mask()
        pressed = (target & changed & ~held) if pin is not None and time.monotonic() <= pin[1] else 0
        released = changed & ~target
        desired = (held & ~released) | pressed
        events = self.injector.button_events(desired)
        if pressed:
            events.insert(0, Event("absolute", *pin[0]))
        try:
            self.injector.send(events)
        finally:
            self.optical_buttons = (self.optical_buttons | pressed) & self.injector.button_mask()

    def arm_optical(self, display):
        if self.step != OPTICAL_MARKER_STEP or display != self.display:
            raise ProtocolError(Error.BUSY, Kind.CAL_BEGIN)
        self.step = OPTICAL_CONTROL_STEP
        self.pointer_state = PointerState.READY
        self.last_pointer_motion = None
        self.first_motion_deadline = time.monotonic() + FIRST_MOTION_WAIT_S
        self.calibration_deadline = time.monotonic() + CALIBRATION_TIMEOUT_S
        self.awaiting_gyro_receipt = False
        LOG.info("pointer_optical_control_ready")

    def handle(self, frame, settings):
        kind, data = frame.kind, frame.data
        if self.text.pending and kind != Kind.TEXT:
            raise ProtocolError(Error.BUSY, Kind.TEXT)
        if self.optical_requires_cancel:
            if kind == Kind.CAL_END and data == b"\x01\x00\x00":
                self.optical_requires_cancel = False
                return None
            if kind == Kind.BUTTON:
                self.optical_click(data)
                return None
            if kind in {Kind.MOVE, Kind.MOVE16, Kind.ABS, Kind.WHEEL}:
                return None
        if (self.step in OPTICAL_STEPS or self.step in PRACTICE_STEPS) and kind in {Kind.MOVE, Kind.MOVE16, Kind.WHEEL}:
            return None
        if kind in {Kind.MOVE, Kind.MOVE16}:
            self.injector.move(*struct.unpack("<bb" if kind == Kind.MOVE else "<hh", data), settings)
        elif kind == Kind.ABS:
            self.absolute(data)
        elif kind == Kind.BUTTON:
            if self.step == OPTICAL_CONTROL_STEP:
                self.optical_click(data)
            else:
                self.injector.click(data, releases_only=self.step == OPTICAL_MARKER_STEP or self.step in PRACTICE_STEPS)
        elif kind == Kind.WHEEL:
            self.injector.wheel(data)
        elif kind == Kind.KEY:
            self.injector.key(data)
        elif kind == Kind.MODS:
            self.injector.set_mods(data[0])
        elif kind == Kind.TEXT:
            text = self.text.feed(data, time.monotonic())
            if text is not None:
                self.injector.text(text, settings.inject_method)
        elif kind == Kind.CAL_RESTORE:
            display, reserved = data
            if reserved or display >= len(self.monitors):
                raise ProtocolError(Error.LENGTH, kind)
            if self.step is not None or self.optical_requires_cancel:
                raise ProtocolError(Error.BUSY, kind)
            self.mark_calibrated(display)
        elif kind == Kind.CAL_BEGIN:
            mode, display = data
            if mode >= len(CALIBRATION_MODES) or display >= len(self.monitors):
                raise ProtocolError(Error.LENGTH, kind)
            if mode == 4:
                return self.arm_optical(display)
            if mode in (1, PRACTICE_MODE) and display not in self.calibrated_displays:
                raise ProtocolError(Error.BUSY, kind)
            if mode == PRACTICE_MODE and self.spatial_calibration:
                raise ProtocolError(Error.BUSY, kind)
            if self.step is not None and (
                mode in (3, PRACTICE_MODE) or self.step in OPTICAL_STEPS or self.step in PRACTICE_STEPS
            ):
                raise ProtocolError(Error.BUSY, kind)
            self.optical_requires_cancel = False
            if mode == 3:
                self.gyro_progress = GyroProgress(
                    self.display, self.pointer_state, self.last_pointer_motion,
                    self.first_motion_deadline, self.reported_other_display,
                )
            self.display = display
            if self.step is None:
                LOG.info("pointer_calibration_started mode=%s", CALIBRATION_MODES[mode])
            self.pointer_state = PointerState.CALIBRATING
            timeout = PRACTICE_TIMEOUT_S if mode == PRACTICE_MODE else CALIBRATION_TIMEOUT_S
            self.calibration_deadline = time.monotonic() + timeout
            if mode == 2:
                return self.reference_marker(SPATIAL_MARKER_STEP)
            if mode == 3:
                return self.reference_marker(OPTICAL_MARKER_STEP)
            if mode == PRACTICE_MODE:
                return self.target(PRACTICE_FIRST_STEP)
            return self.target(0 if mode == 0 else RECENTER_TARGET_STEP)
        elif kind == Kind.CAL_CORNER:
            if data[0] != self.step:
                raise ProtocolError(Error.BUSY, kind)
            if self.step == PRACTICE_COMPLETE - 1:
                if self.marker.hide() is False:
                    raise InjectionFailure
                self.step = PRACTICE_COMPLETE
                return None
            if self.step not in range(4) and self.step not in PRACTICE_TARGET_STEPS:
                raise ProtocolError(Error.BUSY, kind)
            return self.target(self.step + 1)
        elif kind == Kind.RECENTER:
            if self.step != RECENTER_TARGET_STEP:
                raise ProtocolError(Error.BUSY, kind)
            self.step = RECENTER_COMPLETE_STEP
        elif kind == Kind.CAL_END:
            if self.step in OPTICAL_STEPS and data[0] != 0 and data != b"\x01\x00\x00":
                raise ProtocolError(Error.LENGTH, kind)
            if data[0] == 0:
                if self.step not in {CENTER_TARGET_STEP, RECENTER_COMPLETE_STEP, SPATIAL_MARKER_STEP, PRACTICE_COMPLETE}:
                    raise ProtocolError(Error.BUSY, kind)
                if self.step == SPATIAL_MARKER_STEP and data[1:] != b"\x00\x00":
                    raise ProtocolError(Error.LENGTH, kind)
            if self.step is not None:
                self.finish_calibration(accepted=data[0] == 0, reason="cancelled" if data[0] == 1 else "rejected")
        return None
