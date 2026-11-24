"""Translate authenticated packets into Windows input and track owned presses."""

import logging
import math
import struct
import time
from dataclasses import dataclass

from .display_layout import Monitor
from .protocol import Error, Kind, PointerState, ProtocolError, TextChunks

LOG = logging.getLogger(__name__)
FIRST_MOTION_WAIT_S = 5
SPATIAL_MARKER_STEP = 7
OPTICAL_MARKER_STEP = 8
OPTICAL_CONTROL_STEP = 9
OPTICAL_STEPS = {OPTICAL_MARKER_STEP, OPTICAL_CONTROL_STEP}
CALIBRATION_TIMEOUT_S = 95
OPTICAL_CLICK_FRESHNESS_S = 0.5

# USB keyboard page 0x07 to Win32 set-1 scan codes, including E0-prefixed keys.
SCANS = {
    **dict(zip(range(0x04, 0x1E), (
        0x1E, 0x30, 0x2E, 0x20, 0x12, 0x21, 0x22, 0x23, 0x17, 0x24, 0x25, 0x26,
        0x32, 0x31, 0x18, 0x19, 0x10, 0x13, 0x1F, 0x14, 0x16, 0x2F, 0x11, 0x2D, 0x15, 0x2C,
    ), strict=True)),
    **dict(zip(range(0x1E, 0x28), range(2, 12), strict=True)),
    **dict(zip(range(0x28, 0x39), (
        0x1C, 0x01, 0x0E, 0x0F, 0x39, 0x0C, 0x0D, 0x1A, 0x1B, 0x2B, 0x2B, 0x27,
        0x28, 0x29, 0x33, 0x34, 0x35,
    ), strict=True)),
    0x39: 0x3A,
    **dict(zip(range(0x3A, 0x44), range(0x3B, 0x45), strict=True)),
    0x44: 0x57, 0x45: 0x58, 0x46: 0xE037, 0x47: 0x46,
    0x49: 0xE052, 0x4A: 0xE047, 0x4B: 0xE049, 0x4C: 0xE053,
    0x4D: 0xE04F, 0x4E: 0xE051, 0x4F: 0xE04D, 0x50: 0xE04B,
    0x51: 0xE050, 0x52: 0xE048, 0x53: 0x45, 0x54: 0xE035,
    0x55: 0x37, 0x56: 0x4A, 0x57: 0x4E, 0x58: 0xE01C,
    0x59: 0x4F, 0x5A: 0x50, 0x5B: 0x51, 0x5C: 0x4B, 0x5D: 0x4C,
    0x5E: 0x4D, 0x5F: 0x47, 0x60: 0x48, 0x61: 0x49, 0x62: 0x52,
    0x63: 0x53, 0x64: 0x56, 0x65: 0xE05D,
    0x68: 0x64, 0x69: 0x65, 0x6A: 0x66, 0x6B: 0x67, 0x6C: 0x68, 0x6D: 0x69,
    0x6E: 0x6A, 0x6F: 0x6B, 0x70: 0x6C, 0x71: 0x6D, 0x72: 0x6E, 0x73: 0x76,
}
MOD_SCANS = (0x1D, 0x2A, 0x38, 0xE05B, 0xE01D, 0x36, 0xE038, 0xE05C)


@dataclass(frozen=True)
class Event:
    kind: str
    x: int
    y: int = 0


def absolute_position(monitors: list[Monitor], display: int, x: int, y: int) -> tuple[int, int]:
    if display >= len(monitors):
        raise ProtocolError(Error.LENGTH, Kind.ABS)
    monitor = monitors[display]
    if x >= monitor.width or y >= monitor.height:
        raise ProtocolError(Error.LENGTH, Kind.ABS)
    left = min(item.left for item in monitors)
    top = min(item.top for item in monitors)
    right = max(item.left + item.width for item in monitors)
    bottom = max(item.top + item.height for item in monitors)
    return (
        round((x + monitor.left - left) * 65535 / max(1, right - left - 1)),
        round((y + monitor.top - top) * 65535 / max(1, bottom - top - 1)),
    )


class InjectionFailure(Exception):
    pass


class Injector:
    def __init__(self, backend):
        self.backend = backend
        self.permitted = lambda: True
        self.held: dict[tuple[str, int], float] = {}
        self.suppressed_mods = 0
        self.residual = [0.0, 0.0]

    def send(self, events: list[Event], *, release=False) -> None:
        if not events:
            return
        if not self.backend.interactive() or (not release and not self.permitted()):
            raise InjectionFailure
        count = self.backend.send(events)
        now = time.monotonic()
        for event in events[:count]:
            if event.kind in {"scan", "vk", "button", "unicode"}:
                key = (event.kind, event.x)
                if event.y:
                    self.held.setdefault(key, now)
                else:
                    self.held.pop(key, None)
        if count != len(events):
            raise InjectionFailure

    def release(self) -> None:
        self.send([Event(kind, code) for kind, code in reversed(self.held)], release=True)
        self.suppressed_mods = 0
        self.residual = [0.0, 0.0]

    def mod_events(self, desired: int) -> list[Event]:
        return [
            Event("scan", code, int(bool(desired & (1 << bit))))
            for bit, code in enumerate(MOD_SCANS)
            if (("scan", code) in self.held) != bool(desired & (1 << bit))
        ]

    def modifier_mask(self) -> int:
        return sum(1 << bit for bit, code in enumerate(MOD_SCANS) if ("scan", code) in self.held)

    def set_mods(self, mask: int) -> None:
        self.suppressed_mods &= mask
        self.send(self.mod_events(mask & ~self.suppressed_mods))

    def expire_mods(self, now: float, timeout: float) -> None:
        next_mask = self.modifier_mask()
        for bit, code in enumerate(MOD_SCANS):
            start = self.held.get(("scan", code))
            limit = min(5, timeout) if bit in {3, 7} else timeout
            if start is not None and now - start >= limit:
                self.suppressed_mods |= 1 << bit
                next_mask &= ~(1 << bit)
        self.send(self.mod_events(next_mask))

    def move(self, dx: int, dy: int, settings) -> None:
        gain = settings.pointer_speed * (1 + settings.acceleration * min(math.hypot(dx, dy) / 32, 1))
        result = []
        for index, delta in enumerate((dx, dy)):
            adjusted = delta * gain + self.residual[index]
            result.append(math.trunc(adjusted))
            self.residual[index] = adjusted - result[-1]
        if any(result):
            self.send([Event("move", *result)])

    def click(self, data: bytes, *, releases_only: bool = False) -> None:
        target, changed, _, mods = data
        if (target | changed) & ~0x1F:
            raise ProtocolError(Error.LENGTH, Kind.BUTTON)
        if releases_only:
            target &= self.button_mask()
        else:
            self.set_mods(mods)
        self.send(self.button_events(target))

    def button_mask(self) -> int:
        return sum(1 << bit for bit in range(5) if ("button", bit) in self.held)

    def button_events(self, target: int) -> list[Event]:
        return [
            Event("button", bit, int(bool(target & (1 << bit))))
            for bit in range(5)
            if (("button", bit) in self.held) != bool(target & (1 << bit))
        ]

    def key(self, data: bytes) -> None:
        mods, usage, action = data
        kind = "vk" if usage == 0x48 else "scan"
        code = 0x13 if usage == 0x48 else SCANS.get(usage)
        if action > 2 or code is None:
            raise ProtocolError(Error.TYPE, Kind.KEY)
        self.set_mods(mods)
        if action == 0:
            if (kind, code) in self.held:
                self.send([Event(kind, code)])
            self.send([Event(kind, code, 1), Event(kind, code)])
        elif action == 1 or (kind, code) in self.held:
            self.send([Event(kind, code, int(action == 1))])

    def wheel(self, data: bytes) -> None:
        horizontal, vertical = struct.unpack("<bb", data[:2])
        prior = self.modifier_mask()
        add = data[2] if len(data) == 3 else 0
        try:
            self.send(self.mod_events(prior | (add & ~self.suppressed_mods)))
            self.send([Event(kind, value * 120) for kind, value in (("wheel", vertical), ("hwheel", horizontal)) if value])
        finally:
            self.send(self.mod_events(prior))

    def text(self, text: str, method: str) -> None:
        prior = self.modifier_mask()
        self.send(self.mod_events(0))
        try:
            if method == "clipboard":
                self.backend.paste(text, lambda: self.send([
                    Event("scan", MOD_SCANS[0], 1), Event("scan", SCANS[0x19], 1),
                    Event("scan", SCANS[0x19]), Event("scan", MOD_SCANS[0]),
                ]), self.permitted)
            else:
                value = text.encode("utf-16-le")
                events = [
                    Event("unicode", unit, down)
                    for (unit,) in struct.iter_unpack("<H", value)
                    for down in (1, 0)
                ]
                self.send(events)
        finally:
            self.send(self.mod_events(prior))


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

    def target(self, step: int) -> tuple[Kind, bytes]:
        monitor = self.monitors[self.display]
        mx = min(24, (monitor.width - 1) // 4)
        my = min(24, (monitor.height - 1) // 4)
        right = monitor.width - 1 - mx
        bottom = monitor.height - 1 - my
        center = (monitor.width // 2, monitor.height // 2)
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
        if self.step in OPTICAL_STEPS and kind in {Kind.MOVE, Kind.MOVE16, Kind.WHEEL}:
            return None
        if kind in {Kind.MOVE, Kind.MOVE16}:
            self.injector.move(*struct.unpack("<bb" if kind == Kind.MOVE else "<hh", data), settings)
        elif kind == Kind.ABS:
            self.absolute(data)
        elif kind == Kind.BUTTON:
            if self.step == OPTICAL_CONTROL_STEP:
                self.optical_click(data)
            else:
                self.injector.click(data, releases_only=self.step == OPTICAL_MARKER_STEP)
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
            if mode not in {0, 1, 2, 3, 4} or display >= len(self.monitors):
                raise ProtocolError(Error.LENGTH, kind)
            if mode == 4:
                return self.arm_optical(display)
            if mode == 1 and display not in self.calibrated_displays:
                raise ProtocolError(Error.BUSY, kind)
            if self.step is not None and (mode == 3 or self.step in OPTICAL_STEPS):
                raise ProtocolError(Error.BUSY, kind)
            self.optical_requires_cancel = False
            if mode == 3:
                self.gyro_progress = GyroProgress(
                    self.display, self.pointer_state, self.last_pointer_motion,
                    self.first_motion_deadline, self.reported_other_display,
                )
            self.display = display
            if self.step is None:
                LOG.info("pointer_calibration_started mode=%s", ("full", "recenter", "spatial", "optical")[mode])
            self.pointer_state = PointerState.CALIBRATING
            # Android times out the full calibration at 90 s and then sends cancel.
            self.calibration_deadline = time.monotonic() + CALIBRATION_TIMEOUT_S
            if mode == 2:
                return self.reference_marker(SPATIAL_MARKER_STEP)
            if mode == 3:
                return self.reference_marker(OPTICAL_MARKER_STEP)
            return self.target(0 if mode == 0 else 5)
        elif kind == Kind.CAL_CORNER:
            if self.step not in {0, 1, 2, 3} or data[0] != self.step:
                raise ProtocolError(Error.BUSY, kind)
            return self.target(self.step + 1)
        elif kind == Kind.RECENTER:
            if self.step != 5:
                raise ProtocolError(Error.BUSY, kind)
            self.step = 6
        elif kind == Kind.CAL_END:
            if self.step in OPTICAL_STEPS and data[0] != 0 and data != b"\x01\x00\x00":
                raise ProtocolError(Error.LENGTH, kind)
            if data[0] == 0:
                if self.step not in {4, 6, SPATIAL_MARKER_STEP}:
                    raise ProtocolError(Error.BUSY, kind)
                if self.step == SPATIAL_MARKER_STEP and data[1:] != b"\x00\x00":
                    raise ProtocolError(Error.LENGTH, kind)
            if self.step is not None:
                self.finish_calibration(accepted=data[0] == 0, reason="cancelled" if data[0] == 1 else "rejected")
        return None
