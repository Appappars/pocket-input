"""The display geometry and its wire fingerprint."""

import hashlib
import json
import struct

from .protocol import Kind
from dataclasses import dataclass, field


@dataclass(frozen=True)
class Monitor:
    left: int
    top: int
    width: int
    height: int
    primary: bool = False
    identities: tuple[str, ...] = field(default=(), compare=False)
    rotation: int | None = field(default=None, compare=False)


def display_layout_digest(monitors: list[Monitor]) -> bytes | None:
    if not monitors or any(not item.identities or item.rotation is None for item in monitors):
        return None
    # The order is part of the geometry: Android uses the record index as a display id.
    layout = [
        (item.left, item.top, item.width, item.height, item.primary, item.identities, item.rotation)
        for item in monitors
    ]
    return hashlib.sha256(json.dumps(layout, separators=(",", ":")).encode("ascii")).digest()[:20]


def send_geometry(writer, monitors, minor):
    if minor >= 5:
        digest = display_layout_digest(monitors) or bytes(20)
        for part in range(4):
            writer.send(Kind.DISPLAY_LAYOUT, bytes((part,)) + digest[part * 5: (part + 1) * 5])
    for index, monitor in enumerate(monitors):
        if minor >= 4:
            writer.send(Kind.DISPLAY_ORIGIN, struct.pack("<BiB", index, monitor.left, 0))
            writer.send(Kind.DISPLAY_ORIGIN, struct.pack("<BiB", index, monitor.top, 1))
        flags = int(monitor.primary) | (2 if index == len(monitors) - 1 else 0)
        writer.send(Kind.GEOMETRY, struct.pack("<HHBB", monitor.width, monitor.height, index, flags))
