"""Convert Pocket Input events to native Windows SendInput records."""

import ctypes as ct
from ctypes import wintypes as wt


DWORD_PTR = ct.c_size_t


class Mouse(ct.Structure):
    _fields_ = [("dx", wt.LONG), ("dy", wt.LONG), ("data", wt.DWORD),
                ("flags", wt.DWORD), ("time", wt.DWORD), ("extra", DWORD_PTR)]


class Key(ct.Structure):
    _fields_ = [("virtual", wt.WORD), ("scan", wt.WORD), ("flags", wt.DWORD),
                ("time", wt.DWORD), ("extra", DWORD_PTR)]


class InputValue(ct.Union):
    _fields_ = [("mouse", Mouse), ("key", Key)]


class Input(ct.Structure):
    _anonymous_ = ("value",)
    _fields_ = [("type", wt.DWORD), ("value", InputValue)]


def native(event) -> Input:
    item = Input()
    if event.kind in {"scan", "vk", "unicode"}:
        item.type = 1
        flags = 0 if event.y else 2
        virtual = event.x if event.kind == "vk" else 0
        scan = event.x if event.kind == "unicode" else (event.x & 0xFF if event.kind == "scan" else 0)
        if event.kind == "scan":
            flags |= 8 | int(event.x > 0xFF)
        elif event.kind == "unicode":
            flags |= 4
        item.key = Key(virtual, scan, flags, 0, 0)
    else:
        dx = dy = data = 0
        if event.kind in {"move", "absolute"}:
            dx, dy = event.x, event.y
            flags = 0xC001 if event.kind == "absolute" else 1
        elif event.kind == "button":
            flags = (2, 8, 32, 128, 128)[event.x] << (0 if event.y else 1)
            data = event.x - 2 if event.x >= 3 else 0
        else:
            flags = 0x0800 if event.kind == "wheel" else 0x1000
            data = event.x & 0xFFFFFFFF
        item.mouse = Mouse(dx, dy, data, flags, 0, 0)
    return item
