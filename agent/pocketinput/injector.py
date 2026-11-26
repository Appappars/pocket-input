"""Translate authenticated packets into Windows input and track owned presses."""

import math
import struct
import time
from dataclasses import dataclass

from .display_layout import Monitor
from .protocol import Error, Kind, ProtocolError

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

    def changes_modifiers(self, mask: int) -> bool:
        return self.modifier_mask() != (mask & ~self.suppressed_mods)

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
