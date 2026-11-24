"""The display geometry and its wire fingerprint."""

import hashlib
import json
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
