"""Read the active Windows monitor layout and monitor interface identities."""

import ctypes as ct
from ctypes import wintypes as wt

from .display_layout import Monitor

user32 = ct.WinDLL("user32", use_last_error=True)
DISPLAY_DEVICE_ACTIVE = 1
EDD_GET_DEVICE_INTERFACE_NAME = 1
ENUM_CURRENT_SETTINGS = 0xFFFFFFFF
DM_DISPLAYORIENTATION = 0x80


class MonitorInfo(ct.Structure):
    _fields_ = [("size", wt.DWORD), ("area", wt.RECT), ("work", wt.RECT),
                ("flags", wt.DWORD), ("device", wt.WCHAR * 32)]


class DisplayDevice(ct.Structure):
    _fields_ = [("size", wt.DWORD), ("name", wt.WCHAR * 32), ("description", wt.WCHAR * 128),
                ("flags", wt.DWORD), ("identity", wt.WCHAR * 128), ("key", wt.WCHAR * 128)]


class DisplayMode(ct.Structure):
    _fields_ = [
        ("device", wt.WCHAR * 32), ("spec_version", wt.WORD), ("driver_version", wt.WORD),
        ("size", wt.WORD), ("driver_extra", wt.WORD), ("fields", wt.DWORD),
        ("position", wt.POINT), ("rotation", wt.DWORD), ("fixed_output", wt.DWORD),
        ("color", wt.SHORT), ("duplex", wt.SHORT), ("y_resolution", wt.SHORT),
        ("tt_option", wt.SHORT), ("collate", wt.SHORT), ("form", wt.WCHAR * 32),
        ("log_pixels", wt.WORD), ("bits_per_pixel", wt.DWORD), ("width", wt.DWORD), ("height", wt.DWORD),
        ("flags", wt.DWORD), ("frequency", wt.DWORD), ("icm_method", wt.DWORD), ("icm_intent", wt.DWORD),
        ("media_type", wt.DWORD), ("dither_type", wt.DWORD), ("reserved1", wt.DWORD), ("reserved2", wt.DWORD),
        ("panning_width", wt.DWORD), ("panning_height", wt.DWORD),
    ]


MONITOR_ENUM = ct.WINFUNCTYPE(wt.BOOL, wt.HANDLE, wt.HDC, ct.POINTER(wt.RECT), wt.LPARAM)
ENUM_MONITORS = user32.EnumDisplayMonitors
ENUM_MONITORS.argtypes = wt.HDC, ct.POINTER(wt.RECT), MONITOR_ENUM, wt.LPARAM
ENUM_MONITORS.restype = wt.BOOL
MONITOR_INFO = user32.GetMonitorInfoW
MONITOR_INFO.argtypes = wt.HANDLE, ct.POINTER(MonitorInfo)
MONITOR_INFO.restype = wt.BOOL
DISPLAY_DEVICES = user32.EnumDisplayDevicesW
DISPLAY_DEVICES.argtypes = wt.LPCWSTR, wt.DWORD, ct.POINTER(DisplayDevice), wt.DWORD
DISPLAY_DEVICES.restype = wt.BOOL
DISPLAY_MODE = user32.EnumDisplaySettingsW
DISPLAY_MODE.argtypes = wt.LPCWSTR, wt.DWORD, ct.POINTER(DisplayMode)
DISPLAY_MODE.restype = wt.BOOL


def monitor_identity(source: str) -> tuple[str, ...]:
    found = set()
    for index in range(256):
        device = DisplayDevice(size=ct.sizeof(DisplayDevice))
        if not DISPLAY_DEVICES(source, index, ct.byref(device), EDD_GET_DEVICE_INTERFACE_NAME):
            break
        if device.flags & DISPLAY_DEVICE_ACTIVE and device.identity:
            found.add(device.identity.casefold())
    return tuple(sorted(found))


def monitor_rotation(source: str) -> int | None:
    mode = DisplayMode(size=ct.sizeof(DisplayMode))
    if DISPLAY_MODE(source, ENUM_CURRENT_SETTINGS, ct.byref(mode)) and mode.fields & DM_DISPLAYORIENTATION:
        return mode.rotation
    return None


def active_monitors() -> list[Monitor]:
    monitors = []

    @MONITOR_ENUM
    def read(handle, _dc, _rect, _extra):
        info = MonitorInfo(size=ct.sizeof(MonitorInfo))
        if MONITOR_INFO(handle, ct.byref(info)):
            area = info.area
            monitors.append(Monitor(area.left, area.top, area.right - area.left,
                                    area.bottom - area.top, bool(info.flags & 1),
                                    monitor_identity(info.device), monitor_rotation(info.device)))
        return True

    if not ENUM_MONITORS(None, None, read, 0):
        return []
    if len(monitors) > 256 or any(not (0 < m.width <= 65535 and 0 < m.height <= 65535) for m in monitors):
        return []
    return sorted(monitors, key=lambda m: (not m.primary, m.left, m.top, m.width, m.height, m.identities))
