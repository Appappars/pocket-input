"""Select a rectangle on the Windows desktop and capture its pixels after closing the selector."""

import ctypes as ct
import logging
import multiprocessing
import struct
import threading
import tkinter as tk
from ctypes import wintypes as wt

from PIL import Image

from .injector import InjectionFailure
from .screen_snip import fit_size
from .windisplay import active_monitors
from .wininput import FOREGROUND, BitmapHeader, api, enable_dpi, kernel32, user32
from .windows_snip_clipboard import copy_selection

GDI = ct.WinDLL("gdi32", use_last_error=True)
DWM = ct.WinDLL("dwmapi", use_last_error=True)
CURSOR = api(user32, "GetCursorPos", wt.BOOL, ct.POINTER(wt.POINT))
GET_ANCESTOR = api(user32, "GetAncestor", wt.HWND, wt.HWND, wt.UINT)
SET_WINDOW_POSITION = api(user32, "SetWindowPos", wt.BOOL, wt.HWND, wt.HWND,
                          ct.c_int, ct.c_int, ct.c_int, ct.c_int, wt.UINT)
GET_DC = api(user32, "GetDC", wt.HDC, wt.HWND)
RELEASE_DC = api(user32, "ReleaseDC", ct.c_int, wt.HWND, wt.HDC)
CREATE_DC = api(GDI, "CreateCompatibleDC", wt.HDC, wt.HDC)
DELETE_DC = api(GDI, "DeleteDC", wt.BOOL, wt.HDC)
SELECT_OBJECT = api(GDI, "SelectObject", wt.HANDLE, wt.HDC, wt.HANDLE)
DELETE_OBJECT = api(GDI, "DeleteObject", wt.BOOL, wt.HANDLE)
CREATE_BITMAP = api(GDI, "CreateDIBSection", wt.HBITMAP, wt.HDC, ct.c_void_p, wt.UINT,
                    ct.POINTER(ct.c_void_p), wt.HANDLE, wt.DWORD)
BIT_BLT = api(GDI, "BitBlt", wt.BOOL, wt.HDC, ct.c_int, ct.c_int, ct.c_int, ct.c_int,
              wt.HDC, ct.c_int, ct.c_int, wt.DWORD)
STRETCH_BLT = api(GDI, "StretchBlt", wt.BOOL, wt.HDC, ct.c_int, ct.c_int, ct.c_int, ct.c_int,
                  wt.HDC, ct.c_int, ct.c_int, ct.c_int, ct.c_int, wt.DWORD)
STRETCH_MODE = api(GDI, "SetStretchBltMode", ct.c_int, wt.HDC, ct.c_int)
SET_BRUSH_ORIGIN = api(GDI, "SetBrushOrgEx", wt.BOOL, wt.HDC, ct.c_int, ct.c_int, ct.POINTER(wt.POINT))
FLUSH_GDI = api(GDI, "GdiFlush", wt.BOOL)
FLUSH_COMPOSITOR = api(DWM, "DwmFlush", ct.c_long)
UI_LANGUAGE = api(kernel32, "GetUserDefaultUILanguage", wt.WORD)

GA_ROOT, HWND_TOPMOST, SWP_NOACTIVATE = 2, wt.HWND(-1), 0x0010
SCREEN_COPY = 0x00CC0020 | 0x40000000  # SRCCOPY | CAPTUREBLT
HALFTONE = 4
MIN_SELECTION = 4
MAX_CAPTURE_SIDE = 8192
MAX_CAPTURE_PIXELS = 16_000_000
LOG = logging.getLogger(__name__)


def capture_box(box):
    left, top, right, bottom = box
    source_width, source_height = right - left, bottom - top
    width, height = fit_size(source_width, source_height, max_side=MAX_CAPTURE_SIDE, max_pixels=MAX_CAPTURE_PIXELS)
    info = BitmapHeader(size=ct.sizeof(BitmapHeader), width=width, height=-height, planes=1, bits=32)
    screen = GET_DC(None)
    if not screen:
        raise ct.WinError(ct.get_last_error())
    target = bitmap = previous = None
    try:
        target = CREATE_DC(screen)
        pixels = ct.c_void_p()
        bitmap = CREATE_BITMAP(screen, ct.byref(info), 0, ct.byref(pixels), None, 0)
        if not target or not bitmap or not pixels.value:
            raise ct.WinError(ct.get_last_error())
        previous = SELECT_OBJECT(target, bitmap)
        if not previous or previous == ct.c_void_p(-1).value:
            previous = None
            raise ct.WinError(ct.get_last_error())
        if (width, height) == (source_width, source_height):
            copied = BIT_BLT(target, 0, 0, width, height, screen, left, top, SCREEN_COPY)
        else:
            copied = (STRETCH_MODE(target, HALFTONE) and SET_BRUSH_ORIGIN(target, 0, 0, None)
                      and STRETCH_BLT(target, 0, 0, width, height, screen, left, top,
                                      source_width, source_height, SCREEN_COPY))
        if not copied or not FLUSH_GDI():
            raise ct.WinError(ct.get_last_error())
        return Image.frombytes("RGB", (width, height), ct.string_at(pixels, width * height * 4), "raw", "BGRX")
    finally:
        if previous:
            SELECT_OBJECT(target, previous)
        if bitmap:
            DELETE_OBJECT(bitmap)
        if target:
            DELETE_DC(target)
        RELEASE_DC(None, screen)


def cursor_position():
    point = wt.POINT()
    if not CURSOR(ct.byref(point)):
        raise ct.WinError(ct.get_last_error())
    return point.x, point.y


def position_window(window, left, top, width, height):
    window.geometry(f"{width}x{height}+0+0")
    window.deiconify()
    window.update_idletasks()
    wrapper = GET_ANCESTOR(window.winfo_id(), GA_ROOT)
    if not SET_WINDOW_POSITION(wrapper, HWND_TOPMOST, left, top, width, height, SWP_NOACTIVATE):
        raise ct.WinError(ct.get_last_error())


def screen_bounds(monitors):
    return (min(m.left for m in monitors), min(m.top for m in monitors),
            max(m.left + m.width for m in monitors), max(m.top + m.height for m in monitors))


class AreaSelector:
    def __init__(self, root, monitors, cancelled):
        self.root = root
        self.monitors = monitors
        self.cancelled = cancelled
        self.left, self.top, self.right, self.bottom = screen_bounds(monitors)
        self.box = None
        self.anchor = None
        self.keyboard = None
        self.callback_error = None
        self.timer = None
        russian = UI_LANGUAGE() & 0x3FF == 0x19
        root.title("Pocket Input")
        root.overrideredirect(True)
        root.attributes("-alpha", 0.36)
        self.canvas = tk.Canvas(root, bg="#181b20", highlightthickness=0, cursor="crosshair")
        self.canvas.pack(fill="both", expand=True)
        self.outline = self.canvas.create_rectangle(0, 0, 0, 0, outline="#080a0d", width=5, state="hidden")
        self.border = self.canvas.create_rectangle(0, 0, 0, 0, outline="white", width=2, state="hidden")
        self.canvas.bind("<ButtonPress-1>", self.start_drag)
        self.canvas.bind("<B1-Motion>", self.draw_drag)
        self.canvas.bind("<ButtonRelease-1>", self.finish_drag)
        root.bind_all("<Escape>", lambda _event: root.quit())
        root.bind_all("<Return>", self.pick_keyboard)
        for key in ("Left", "Right", "Up", "Down"):
            root.bind_all(f"<{key}>", self.move_keyboard)
        root.report_callback_exception = self.report_error

        self.banner = tk.Toplevel(root, bg="#181b20", padx=16, pady=10)
        self.banner.withdraw()
        self.banner.overrideredirect(True)
        monitor = self.cursor_monitor()
        font = ("Segoe UI", 10)
        text = tk.Frame(self.banner, bg="#181b20")
        text.pack(side="left", fill="both", expand=True)
        tk.Label(text, bg="#181b20", fg="white", font=("Segoe UI", 11, "bold"), anchor="w",
                 wraplength=max(100, monitor.width - 175), justify="left",
                 text=("Выделите область. Снимок попадёт в буфер Windows и на подключённый телефон." if russian
                       else "Select an area to copy to the clipboard and send to the connected phone.")).pack(fill="x")
        help_label = tk.Label(text, bg="#181b20", fg="#e0e3e9", font=font, anchor="w",
                              wraplength=max(100, monitor.width - 175), justify="left",
                              text=("Для выбора клавиатурой сначала щёлкните по экрану" if russian
                                    else "Click the screen first to use the keyboard"))
        help_label.pack(fill="x", pady=(3, 0))
        keyboard_help = ("Мышь или стрелки и Enter · Esc — отмена" if russian
                         else "Drag or use arrows and Enter · Esc to cancel")

        def show_keyboard_help(_event=None):
            help_label.configure(text=keyboard_help)

        root.bind("<FocusIn>", show_keyboard_help)
        tk.Button(self.banner, text="Отмена" if russian else "Cancel", font=font, command=root.quit,
                  padx=10).pack(side="right", padx=(16, 0))
        self.banner.update_idletasks()
        width, height = self.banner.winfo_reqwidth(), self.banner.winfo_reqheight()
        position_window(root, self.left, self.top, self.right - self.left, self.bottom - self.top)
        position_window(self.banner, monitor.left + max(0, (monitor.width - width) // 2),
                        monitor.top + 16, width, height)
        root.focus_force()
        if FOREGROUND() == GET_ANCESTOR(root.winfo_id(), GA_ROOT):
            show_keyboard_help()

    def cursor_monitor(self):
        x, y = cursor_position()
        return next((m for m in self.monitors if m.left <= x < m.left + m.width and m.top <= y < m.top + m.height),
                    self.monitors[0])

    def report_error(self, _kind, error, _traceback):
        self.callback_error = error
        self.root.quit()

    def clamp(self, x, y):
        return min(self.right, max(self.left, x)), min(self.bottom, max(self.top, y))

    def box_to(self, point):
        left, right = sorted((self.anchor[0], point[0]))
        top, bottom = sorted((self.anchor[1], point[1]))
        return left, top, right, bottom

    def draw(self, point):
        x, y = point
        box = self.box_to(point) if self.anchor is not None else (x - 5, y - 5, x + 5, y + 5)
        left, top, right, bottom = box
        for item in (self.outline, self.border):
            self.canvas.coords(item, left - self.left, top - self.top, right - self.left, bottom - self.top)
            self.canvas.itemconfigure(item, state="normal")

    def commit(self, point):
        left, top, right, bottom = self.box_to(point)
        if right - left >= MIN_SELECTION and bottom - top >= MIN_SELECTION:
            self.box = (left, top, right, bottom)
            self.root.quit()
        else:
            self.anchor = None
            for item in (self.outline, self.border):
                self.canvas.itemconfigure(item, state="hidden")

    def start_drag(self, event):
        self.canvas.focus_set()
        self.keyboard = None
        self.anchor = self.clamp(event.x_root, event.y_root)

    def draw_drag(self, event):
        if self.anchor is not None:
            self.draw(self.clamp(event.x_root, event.y_root))

    def finish_drag(self, event):
        if self.anchor is not None and self.keyboard is None:
            self.commit(self.clamp(event.x_root, event.y_root))

    def move_keyboard(self, event):
        x, y = self.keyboard or cursor_position()
        dx, dy = {"Left": (-1, 0), "Right": (1, 0), "Up": (0, -1), "Down": (0, 1)}[event.keysym]
        if self.keyboard is None:
            self.anchor = None
        self.keyboard = self.clamp(x + 12 * dx, y + 12 * dy)
        self.draw(self.keyboard)

    def pick_keyboard(self, event):
        if isinstance(event.widget, tk.Button):
            self.root.quit()
        elif self.keyboard is None:
            self.keyboard = self.clamp(*cursor_position())
            self.anchor = self.keyboard
            self.draw(self.keyboard)
        elif self.anchor is None:
            self.anchor = self.keyboard
        else:
            self.commit(self.keyboard)

    def poll(self):
        self.timer = None
        if self.cancelled():
            self.root.quit()
        else:
            self.timer = self.root.after(40, self.poll)

    def select(self):
        self.poll()
        if self.timer is not None:
            self.root.mainloop()
        if self.timer is not None:
            self.root.after_cancel(self.timer)
        error, self.callback_error = self.callback_error, None
        if error is not None:
            raise error
        return self.box


def select_area(monitors, cancelled):
    root = tk.Tk()
    root.withdraw()
    try:
        return AreaSelector(root, monitors, cancelled).select()
    finally:
        root.__dict__.pop("report_callback_exception", None)
        root.destroy()


_SELECTION_BOX = struct.Struct("<4i")


def _select_in_child(monitors, cancelled, output):
    with output:
        enable_dpi()
        if cancelled.is_set():
            return
        box = select_area(monitors, cancelled.is_set)
        output.send_bytes(_SELECTION_BOX.pack(*box) if box is not None else b"")


def select_in_process(monitors, cancelled):
    # An abort inside Tcl must stay in the process that owns the selector.
    context = multiprocessing.get_context("spawn")
    stop = context.Event()
    receiver, sender = context.Pipe(duplex=False)
    with receiver, sender:
        worker = context.Process(target=_select_in_child, args=(monitors, stop, sender),
                                 daemon=True, name="Pocket Input screen selector")
        try:
            worker.start()
            sender.close()
            while not cancelled():
                if receiver.poll(0.04):
                    try:
                        result = receiver.recv_bytes(_SELECTION_BOX.size)
                    except (EOFError, OSError):
                        break
                    return _SELECTION_BOX.unpack(result) if result else None
                if worker.exitcode is not None:
                    break
            if not cancelled():
                worker.join(timeout=0.5)
                LOG.warning("screen_selector_failed exit=%s", worker.exitcode)
                raise OSError("Screen selector ended without a result")
            return None
        finally:
            if worker.pid is not None:
                stop.set()
                worker.join(timeout=0.5)
                if worker.is_alive():
                    worker.terminate()
                    worker.join(timeout=1)
            if not worker.is_alive():
                worker.close()


class WindowsScreenSnip:
    def __init__(self, select=select_in_process):
        self.selector = threading.Lock()
        self.select = select

    def __call__(self, monitors, cancelled):
        while not self.selector.acquire(timeout=0.05):
            if cancelled():
                return None
        try:
            if cancelled():
                return None
            box = self.select(monitors, cancelled)
            if box is None or cancelled():
                return None
            if FLUSH_COMPOSITOR() != 0:
                raise OSError("Could not flush the desktop compositor")
            if cancelled() or active_monitors() != monitors:
                return None
            image = capture_box(box)
            if cancelled() or active_monitors() != monitors:
                return None
            try:
                copy_selection(image, cancelled)
            except (InjectionFailure, OSError) as error:
                LOG.warning("screen_snip_clipboard_failed reason=%s", type(error).__name__)
            return None if cancelled() else image
        finally:
            self.selector.release()
