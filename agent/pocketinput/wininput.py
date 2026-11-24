"""Win32 mouse, keyboard, clipboard, monitor enumeration and calibration marker."""

import ctypes as ct
import threading
import time
from ctypes import wintypes as wt
from pathlib import Path

from .injector import InjectionFailure, Monitor
from .optical_marker import optical_image

DWORD_PTR = ct.c_size_t
LRESULT = ct.c_ssize_t
user32 = ct.WinDLL("user32", use_last_error=True)
kernel32 = ct.WinDLL("kernel32", use_last_error=True)


def api(library, name, result, *arguments):
    function = getattr(library, name)
    function.restype = result
    function.argtypes = arguments
    return function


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


SEND = api(user32, "SendInput", wt.UINT, wt.UINT, ct.POINTER(Input), ct.c_int)
FOREGROUND = api(user32, "GetForegroundWindow", wt.HWND)
OPEN_DESKTOP = api(user32, "OpenInputDesktop", wt.HANDLE, wt.DWORD, wt.BOOL, wt.DWORD)
CLOSE_DESKTOP = api(user32, "CloseDesktop", wt.BOOL, wt.HANDLE)
DESKTOP_INFO = api(user32, "GetUserObjectInformationW", wt.BOOL,
                   wt.HANDLE, ct.c_int, ct.c_void_p, wt.DWORD, ct.POINTER(wt.DWORD))
CREATE_WINDOW = api(user32, "CreateWindowExW", wt.HWND, wt.DWORD, wt.LPCWSTR, wt.LPCWSTR,
                    wt.DWORD, ct.c_int, ct.c_int, ct.c_int, ct.c_int, wt.HWND, wt.HMENU, wt.HINSTANCE, ct.c_void_p)
DESTROY = api(user32, "DestroyWindow", wt.BOOL, wt.HWND)
MONITOR_ENUM = ct.WINFUNCTYPE(wt.BOOL, wt.HANDLE, wt.HDC, ct.POINTER(wt.RECT), wt.LPARAM)
ENUM_MONITORS = api(user32, "EnumDisplayMonitors", wt.BOOL, wt.HDC, ct.POINTER(wt.RECT), MONITOR_ENUM, wt.LPARAM)


class MonitorInfo(ct.Structure):
    _fields_ = [("size", wt.DWORD), ("area", wt.RECT), ("work", wt.RECT), ("flags", wt.DWORD)]


MONITOR_INFO = api(user32, "GetMonitorInfoW", wt.BOOL, wt.HANDLE, ct.POINTER(MonitorInfo))


def enable_dpi() -> bool:
    set_dpi = api(user32, "SetProcessDpiAwarenessContext", wt.BOOL, wt.HANDLE)
    return bool(set_dpi(ct.c_void_p(-4)))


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


class WindowsInput:
    def __init__(self, dpi: bool):
        self.dpi = dpi
        self.clipboard = None

    def interactive(self) -> bool:
        desktop = OPEN_DESKTOP(0, False, 0x0001)
        if not desktop:
            return False
        try:
            name = ct.create_unicode_buffer(128)
            required = wt.DWORD()
            return bool(DESKTOP_INFO(desktop, 2, name, ct.sizeof(name), ct.byref(required))
                        and name.value.casefold() == "default")
        finally:
            CLOSE_DESKTOP(desktop)

    def send(self, events) -> int:
        payload = (Input * len(events))(*(native(event) for event in events))
        return SEND(len(payload), payload, ct.sizeof(Input))

    def monitors(self) -> list[Monitor]:
        if not self.dpi:
            return []
        monitors = []

        @MONITOR_ENUM
        def read(handle, _dc, _rect, _extra):
            info = MonitorInfo(size=ct.sizeof(MonitorInfo))
            if MONITOR_INFO(handle, ct.byref(info)):
                area = info.area
                monitors.append(Monitor(area.left, area.top, area.right - area.left,
                                        area.bottom - area.top, bool(info.flags & 1)))
            return True

        if not ENUM_MONITORS(None, None, read, 0):
            return []
        if len(monitors) > 256 or any(not (0 < m.width <= 65535 and 0 < m.height <= 65535) for m in monitors):
            return []
        return sorted(monitors, key=lambda m: (not m.primary, m.left, m.top, m.width, m.height))

    def paste(self, text, send_paste, permitted):
        if self.clipboard is not None:
            self.clipboard.done.wait(0.2)
        self.maintenance()
        if self.clipboard is not None:
            raise InjectionFailure
        focus = FOREGROUND()
        self.clipboard = ClipboardJob(text, focus, permitted)
        job = self.clipboard
        try:
            if not job.ready.wait(0.3) or job.failed or not permitted() or FOREGROUND() != focus:
                raise InjectionFailure
            send_paste()
            job.sent = True
        finally:
            job.continue_restore.set()

    def maintenance(self):
        if self.clipboard is not None and self.clipboard.done.is_set():
            self.clipboard = None


OPEN_CLIPBOARD = api(user32, "OpenClipboard", wt.BOOL, wt.HWND)
CLOSE_CLIPBOARD = api(user32, "CloseClipboard", wt.BOOL)
EMPTY_CLIPBOARD = api(user32, "EmptyClipboard", wt.BOOL)
ENUM_CLIPBOARD = api(user32, "EnumClipboardFormats", wt.UINT, wt.UINT)
GET_CLIPBOARD = api(user32, "GetClipboardData", wt.HANDLE, wt.UINT)
SET_CLIPBOARD = api(user32, "SetClipboardData", wt.HANDLE, wt.UINT, wt.HANDLE)
CLIP_SEQUENCE = api(user32, "GetClipboardSequenceNumber", wt.DWORD)
REGISTER_FORMAT = api(user32, "RegisterClipboardFormatW", wt.UINT, wt.LPCWSTR)
GLOBAL_ALLOC = api(kernel32, "GlobalAlloc", wt.HGLOBAL, wt.UINT, ct.c_size_t)
GLOBAL_FREE = api(kernel32, "GlobalFree", wt.HGLOBAL, wt.HGLOBAL)
GLOBAL_LOCK = api(kernel32, "GlobalLock", ct.c_void_p, wt.HGLOBAL)
GLOBAL_UNLOCK = api(kernel32, "GlobalUnlock", wt.BOOL, wt.HGLOBAL)
GLOBAL_SIZE = api(kernel32, "GlobalSize", ct.c_size_t, wt.HGLOBAL)
MEMORY_FORMATS = {1, 4, 5, 6, 7, 8, 10, 12, 13, 15, 16, 17}
MAX_CLIPBOARD_BYTES = 32 * 1024 * 1024


def allocate(value):
    handle = GLOBAL_ALLOC(0x0002, len(value))
    if not handle:
        raise InjectionFailure
    pointer = GLOBAL_LOCK(handle)
    if not pointer:
        GLOBAL_FREE(handle)
        raise InjectionFailure
    ct.memmove(pointer, value, len(value))
    GLOBAL_UNLOCK(handle)
    return handle


def open_clipboard(owner):
    for _ in range(5):
        if OPEN_CLIPBOARD(owner):
            return True
        time.sleep(0.020)
    return False


def save_clipboard(saved):
    kind = 0
    total = 0
    while True:
        ct.set_last_error(0)
        kind = ENUM_CLIPBOARD(kind)
        if not kind:
            if ct.get_last_error():
                raise InjectionFailure
            return
        if kind not in MEMORY_FORMATS and kind < 0xC000:
            raise InjectionFailure
        source = GET_CLIPBOARD(kind)
        size = GLOBAL_SIZE(source) if source else 0
        total += size
        if not size or total > MAX_CLIPBOARD_BYTES:
            raise InjectionFailure
        pointer = GLOBAL_LOCK(source)
        if not pointer:
            raise InjectionFailure
        try:
            saved[kind] = allocate(ct.string_at(pointer, size))
        finally:
            GLOBAL_UNLOCK(source)


class ClipboardTransaction:
    def __init__(self):
        self.owner = CREATE_WINDOW(0, "STATIC", "Pocket Input", 0, 0, 0, 0, 0, None, None, None, None)
        if not self.owner:
            raise InjectionFailure
        self.saved = {}
        self.sequence = None
        self.emptied = False

    def install(self, text, focus, permitted):
        temporary = allocate(text.encode("utf-16-le") + b"\0\0")
        exclusion = None
        try:
            history_format = REGISTER_FORMAT("ExcludeClipboardContentFromMonitorProcessing")
            if not history_format:
                raise InjectionFailure
            exclusion = allocate(b"\0\0\0\0")
            if not open_clipboard(self.owner):
                raise InjectionFailure
            try:
                save_clipboard(self.saved)
                if not focus or FOREGROUND() != focus or not permitted() or not EMPTY_CLIPBOARD():
                    raise InjectionFailure
                try:
                    if not SET_CLIPBOARD(history_format, exclusion):
                        raise InjectionFailure
                    exclusion = None
                    if not SET_CLIPBOARD(13, temporary):
                        raise InjectionFailure
                    temporary = None
                finally:
                    self.sequence = CLIP_SEQUENCE()
            finally:
                CLOSE_CLIPBOARD()
        finally:
            if exclusion:
                GLOBAL_FREE(exclusion)
            if temporary:
                GLOBAL_FREE(temporary)

    def restore(self) -> bool:
        if self.sequence is None or CLIP_SEQUENCE() != self.sequence:
            return self.finish()
        if not OPEN_CLIPBOARD(self.owner):
            return False
        try:
            if CLIP_SEQUENCE() != self.sequence:
                complete = True
            else:
                if not self.emptied:
                    if not EMPTY_CLIPBOARD():
                        return False
                    self.emptied = True
                for kind, handle in list(self.saved.items()):
                    if SET_CLIPBOARD(kind, handle):
                        del self.saved[kind]
                self.sequence = CLIP_SEQUENCE()
                complete = not self.saved
        finally:
            CLOSE_CLIPBOARD()
        return self.finish() if complete else False

    def finish(self) -> bool:
        for handle in self.saved.values():
            GLOBAL_FREE(handle)
        self.saved.clear()
        DESTROY(self.owner)
        return True


class ClipboardJob:
    def __init__(self, text, focus, permitted):
        self.ready = threading.Event()
        self.continue_restore = threading.Event()
        self.done = threading.Event()
        self.failed = False
        self.sent = False
        threading.Thread(target=self.run, args=(text, focus, permitted), name="clipboard", daemon=True).start()

    def run(self, text, focus, permitted):
        transaction = None
        try:
            transaction = ClipboardTransaction()
            transaction.install(text, focus, lambda: not self.continue_restore.is_set() and permitted())
            self.ready.set()
            self.continue_restore.wait(0.5)
            if self.sent:
                time.sleep(0.120)
        except (InjectionFailure, OSError):
            self.failed = True
        finally:
            self.ready.set()
            if transaction:
                while not transaction.restore():
                    time.sleep(0.05)
            self.done.set()


SHOW = api(user32, "ShowWindow", wt.BOOL, wt.HWND, ct.c_int)
POSITION = api(user32, "SetWindowPos", wt.BOOL, wt.HWND, wt.HWND,
               ct.c_int, ct.c_int, ct.c_int, ct.c_int, wt.UINT)
GET_MESSAGE = api(user32, "GetMessageW", ct.c_int, ct.POINTER(wt.MSG), wt.HWND, wt.UINT, wt.UINT)
DISPATCH = api(user32, "DispatchMessageW", LRESULT, ct.POINTER(wt.MSG))
POST = api(user32, "PostThreadMessageW", wt.BOOL, wt.DWORD, wt.UINT, wt.WPARAM, wt.LPARAM)
POST_WINDOW = api(user32, "PostMessageW", wt.BOOL, wt.HWND, wt.UINT, wt.WPARAM, wt.LPARAM)
LAYER = api(user32, "SetLayeredWindowAttributes", wt.BOOL, wt.HWND, wt.DWORD, wt.BYTE, wt.DWORD)
THREAD_ID = api(kernel32, "GetCurrentThreadId", wt.DWORD)
WINDOW_PROC = ct.WINFUNCTYPE(LRESULT, wt.HWND, wt.UINT, wt.WPARAM, wt.LPARAM)
SUBCLASS = api(user32, "SetWindowLongPtrW" if ct.sizeof(ct.c_void_p) == 8 else "SetWindowLongW",
               ct.c_void_p, wt.HWND, ct.c_int, ct.c_void_p)
CALL_PROC = api(user32, "CallWindowProcW", LRESULT, ct.c_void_p, wt.HWND, wt.UINT, wt.WPARAM, wt.LPARAM)
CALL_WINDOW = api(user32, "SendMessageTimeoutW", LRESULT, wt.HWND, wt.UINT, wt.WPARAM, wt.LPARAM,
                  wt.UINT, wt.UINT, ct.POINTER(DWORD_PTR))
MARK_SHOW, MARK_HIDE, MARK_BITMAP = 0x8001, 0x8002, 0x8003
WM_PAINT = 0x000F
INVALIDATE = api(user32, "InvalidateRect", wt.BOOL, wt.HWND, ct.POINTER(wt.RECT), wt.BOOL)
UPDATE_WINDOW = api(user32, "UpdateWindow", wt.BOOL, wt.HWND)


class PaintInfo(ct.Structure):
    _fields_ = [("dc", wt.HDC), ("erase", wt.BOOL), ("area", wt.RECT), ("restore", wt.BOOL),
                ("incremental", wt.BOOL), ("reserved", ct.c_byte * 32)]


class BitmapHeader(ct.Structure):
    _fields_ = [("size", wt.DWORD), ("width", wt.LONG), ("height", wt.LONG), ("planes", wt.WORD),
                ("bits", wt.WORD), ("compression", wt.DWORD), ("image_size", wt.DWORD),
                ("x_resolution", wt.LONG), ("y_resolution", wt.LONG),
                ("colors", wt.DWORD), ("important_colors", wt.DWORD)]


BEGIN_PAINT = api(user32, "BeginPaint", wt.HDC, wt.HWND, ct.POINTER(PaintInfo))
END_PAINT = api(user32, "EndPaint", wt.BOOL, wt.HWND, ct.POINTER(PaintInfo))
SET_DIB = api(ct.WinDLL("gdi32", use_last_error=True), "SetDIBitsToDevice", ct.c_int,
              wt.HDC, ct.c_int, ct.c_int, wt.DWORD, wt.DWORD, ct.c_int, ct.c_int, wt.UINT, wt.UINT,
              ct.c_void_p, ct.POINTER(BitmapHeader), wt.UINT)


def load_spatial_bitmap(side):
    from PIL import Image

    try:
        with Image.open(Path(__file__).with_name("spatial_marker.png")) as source:
            if source.format != "PNG" or source.width != source.height:
                raise InjectionFailure
            return _top_down_bitmap(source.resize((side, side), Image.Resampling.NEAREST))
    except OSError:
        raise InjectionFailure from None


def _top_down_bitmap(image):
    side = image.width
    pixels = image.convert("RGBA").tobytes("raw", "BGRA")
    header = BitmapHeader(size=ct.sizeof(BitmapHeader), width=side, height=-side, planes=1, bits=32)
    return header, ct.create_string_buffer(pixels)


class CalibrationMarker:
    def __init__(self):
        self.ready = threading.Event()
        self.thread = None
        self.handle = None
        self.thread_id = 0
        self.previous = None
        self.pending_bitmap = None
        self.bitmap = None
        self.bitmap_painted = False
        self.marker_generation = 0
        self.dispatch = WINDOW_PROC(self._dispatch)

    def _dispatch(self, window, message, first, second):
        if message == MARK_SHOW:
            self.bitmap = None
            LAYER(window, 0, 240, 2)
            return POSITION(window, ct.c_void_p(-1), ct.c_int(first).value - 13,
                            ct.c_int(second).value - 13, 27, 27, 0x0050)
        if message == MARK_BITMAP:
            return self._show_bitmap(window, ct.c_int(first).value, ct.c_int(second).value)
        if message == MARK_HIDE:
            if first == self.marker_generation:
                SHOW(window, 0)
                self.bitmap = None
            return 1
        if message == WM_PAINT and self.bitmap is not None:
            self._paint_bitmap(window)
            return 0
        return CALL_PROC(self.previous, window, message, first, second)

    def _show_bitmap(self, window, x, y):
        bitmap = self.pending_bitmap
        if bitmap is None:
            return 0
        self.bitmap = bitmap
        self.bitmap_painted = False
        side = bitmap[0].width
        if (LAYER(window, 0, 255, 2) and POSITION(window, ct.c_void_p(-1), x, y, side, side, 0x0050)
                and INVALIDATE(window, None, False) and UPDATE_WINDOW(window) and self.bitmap_painted):
            return 1
        SHOW(window, 0)
        self.bitmap = None
        return 0

    def _paint_bitmap(self, window):
        header, pixels = self.bitmap
        side = header.width
        paint = PaintInfo()
        dc = BEGIN_PAINT(window, ct.byref(paint))
        if dc:
            try:
                self.bitmap_painted = SET_DIB(dc, 0, 0, side, side, 0, 0, 0, side, pixels, ct.byref(header), 0) == side
            finally:
                END_PAINT(window, ct.byref(paint))

    def _render(self):
        self.thread_id = THREAD_ID()
        # Layered + click-through + no-activate + tool window, on top of the selected monitor.
        self.handle = CREATE_WINDOW(0x080800A8, "STATIC", "●", 0x80000201,
                                    0, 0, 27, 27, None, None, None, None)
        if self.handle:
            LAYER(self.handle, 0, 240, 2)
            self.previous = SUBCLASS(self.handle, -4, self.dispatch)
        self.ready.set()
        if not self.handle or not self.previous:
            if self.handle:
                DESTROY(self.handle)
                self.handle = None
            return
        try:
            message = wt.MSG()
            while GET_MESSAGE(ct.byref(message), None, 0, 0) > 0:
                DISPATCH(ct.byref(message))
        finally:
            DESTROY(self.handle)

    def _ensure_window(self):
        if self.thread is None:
            self.thread = threading.Thread(target=self._render, name="calibration", daemon=True)
            self.thread.start()
        if not self.ready.wait(1) or not self.handle or not self.previous:
            raise InjectionFailure

    def show(self, x, y):
        self._ensure_window()
        self.marker_generation += 1
        if not self._call(MARK_SHOW, x, y):
            raise InjectionFailure

    def show_spatial(self, x, y, side):
        self._show_reference(x, y, load_spatial_bitmap(side))

    def show_optical(self, x, y, side):
        self._show_reference(x, y, _top_down_bitmap(optical_image(side)))

    def _show_reference(self, x, y, bitmap):
        self._ensure_window()
        self.marker_generation += 1
        self.pending_bitmap = bitmap
        try:
            if not self._call(MARK_BITMAP, x, y):
                raise InjectionFailure
        finally:
            self.pending_bitmap = None

    def hide(self):
        generation = self.marker_generation
        if not self.handle or self._call(MARK_HIDE, generation):
            return True
        # A timed-out synchronous hide can be canceled before dispatch.
        POST_WINDOW(self.handle, MARK_HIDE, generation, 0)
        return False

    def _call(self, message, first=0, second=0):
        result = DWORD_PTR()
        return bool(CALL_WINDOW(self.handle, message, first, second, 3, 250, ct.byref(result)) and result.value)

    def close(self):
        if self.thread and self.thread.is_alive():
            POST(self.thread_id, 0x12, 0, 0)
            self.thread.join(1)
