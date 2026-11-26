from __future__ import annotations

import ctypes
import queue
from ctypes import wintypes
from threading import Event, Thread

from .main_window import LIVE_AUDIO, STOPPABLE_AUDIO
from .tray_status import (
    APP_NAME,
    APP_TITLE,
    connection_status_line,
)
from .tray_strings import RUSSIAN
from .window_assets import icon_image
from .window_session import _WindowSession
from .window_strings import RUSSIAN as WINDOW_RUSSIAN

WM_QUERYENDSESSION = 0x0011
WM_ENDSESSION = 0x0016
WM_TIMER = 0x0113
WM_POWERBROADCAST = 0x0218
WM_WTSSESSION_CHANGE = 0x02B1
WM_HOTKEY = 0x0312
STATUS_TIMER = 0x5049
EMERGENCY_HOTKEY = 0x504A
BALLOON_CLICK = 0x0405
BALLOON_CLOSED = (0x0403, 0x0404)


def _function(library, name, result, *arguments):
    call = getattr(library, name)
    call.argtypes = arguments
    call.restype = result
    return call


class _WinEvents:
    def __init__(self, controller):
        self.controller = controller
        self.blocks = set()
        self.session_registered = False
        self.hotkey_registered = False
        self.timer = 0

    def attach(self, hwnd):
        self.user32 = ctypes.WinDLL("user32", use_last_error=True)
        self.wtsapi32 = ctypes.WinDLL("wtsapi32", use_last_error=True)
        register_session = _function(self.wtsapi32, "WTSRegisterSessionNotification", wintypes.BOOL,
                                     wintypes.HWND, wintypes.DWORD)
        register_hotkey = _function(self.user32, "RegisterHotKey", wintypes.BOOL, wintypes.HWND,
                                    ctypes.c_int, wintypes.UINT, wintypes.UINT)
        set_timer = _function(self.user32, "SetTimer", ctypes.c_size_t, wintypes.HWND, ctypes.c_size_t,
                              wintypes.UINT, ctypes.c_void_p)
        self.session_registered = bool(register_session(hwnd, 0))
        self.hotkey_registered = bool(register_hotkey(hwnd, EMERGENCY_HOTKEY, 0x4003, 0x13))
        self.timer = set_timer(hwnd, STATUS_TIMER, 500, None)
        if not self.session_registered:
            self._set_block("notifications", True)

    def detach(self, hwnd):
        if self.timer:
            kill_timer = _function(self.user32, "KillTimer", wintypes.BOOL, wintypes.HWND, ctypes.c_size_t)
            kill_timer(hwnd, self.timer)
            self.timer = 0
        if self.hotkey_registered:
            unregister_hotkey = _function(self.user32, "UnregisterHotKey", wintypes.BOOL, wintypes.HWND, ctypes.c_int)
            unregister_hotkey(hwnd, EMERGENCY_HOTKEY)
            self.hotkey_registered = False
        if self.session_registered:
            unregister_session = _function(self.wtsapi32, "WTSUnRegisterSessionNotification", wintypes.BOOL, wintypes.HWND)
            unregister_session(hwnd)
            self.session_registered = False

    def warnings(self):
        if not self.session_registered:
            yield "Session notifications unavailable"
        if not self.hotkey_registered:
            yield "Emergency shortcut unavailable"

    def _set_block(self, reason, enabled):
        previous = bool(self.blocks)
        if enabled:
            self.blocks.add(reason)
        else:
            self.blocks.discard(reason)
        if previous != bool(self.blocks):
            self.controller.set_windows_locked(bool(self.blocks))

    def session(self, event, _session_id):
        if event in (7, 8):
            self._set_block("lock", event == 7)
        elif event in (1, 2):
            self._set_block("console", event == 2)
        elif event in (3, 4):
            self._set_block("remote", event == 4)
        elif event in (5, 6):
            self._set_block("logoff", event == 6)

    def power(self, event, _details):
        if event == 4:
            self._set_block("suspend", True)
        elif event in (7, 18):
            self._set_block("suspend", False)
        return 1

    def query_end(self, *_):
        self._set_block("shutdown", True)
        return 1

    def end_session(self, ending, _details):
        if not ending:
            self._set_block("shutdown", False)

    def hotkey(self, event, _keys):
        if event == EMERGENCY_HOTKEY:
            self.controller.pause()


def _icon_image(state):
    from PIL import Image, ImageDraw

    color = {"playing": "#F2BD89", "request": "#F2BD89", "active": "#23945B", "connected": "#23945B",
             "paused": "#B97016", "locked": "#B97016", "error": "#B73C37", "degraded": "#B73C37"}.get(state, "#677481")
    image = Image.new("RGBA", (64, 64), (0, 0, 0, 0))
    ImageDraw.Draw(image).rounded_rectangle((5, 5, 58, 58), radius=11, fill=color, outline="#FFFFFF", width=2)
    symbol = "play" if state == "playing" else "brand"
    ink = "#222923" if state in ("playing", "request") else "#FFFFFF"
    image.alpha_composite(icon_image(symbol, 42, ink), (11, 11))
    return image


def _tray_icon(controller, events, translate, commands, notifications):
    import pystray
    from pystray._util import win32

    item, menu = pystray.MenuItem, pystray.Menu

    def entries():
        snapshot = controller.snapshot()
        locked = snapshot.get("locked") or snapshot.get("state") in ("locked", "paused")
        yield item(translate("Open Pocket Input"), lambda *_: commands.put("open"), default=True)
        audio = snapshot.get("audio", {})
        if (audio.get("state") in STOPPABLE_AUDIO or
                audio.get("state") == "no_output" and (audio.get("can_stop") or audio.get("can_open_tab_audio"))):
            yield item(translate("Stop sending sound"), lambda *_: commands.put("stop_audio"))
        yield item(translate("Allow input" if locked else "Pause input"),
                   lambda *_: commands.put("unlock" if locked else "pause"), enabled=not events.blocks)
        yield menu.SEPARATOR
        yield item(translate("Exit"), lambda *_: commands.put("exit"))

    class TrayIcon(pystray.Icon):
        def __init__(self):
            self.last_state = None
            self.balloon_page = None
            self.ready = Event()
            self.finished = Event()
            self.failure = None
            super().__init__("PocketInput", _icon_image(None), APP_TITLE, menu(entries))
            self._message_handlers.update({
                WM_WTSSESSION_CHANGE: events.session,
                WM_POWERBROADCAST: events.power,
                WM_HOTKEY: events.hotkey,
                WM_TIMER: self.on_timer,
                WM_QUERYENDSESSION: events.query_end,
                WM_ENDSESSION: self.on_end_session,
            })

        def refresh(self):
            snapshot = controller.snapshot()
            state = snapshot.get("state")
            if state == "active" and snapshot.get("locked"):
                state = "locked"
            sound = snapshot.get("audio", {}).get("state")
            if sound == "request":
                state, detail = "request", translate("Sound request")
            elif sound in LIVE_AUDIO:
                state, detail = "playing", translate("Sending sound")
            elif sound == "offered":
                detail = translate("Waiting for the phone")
            else:
                detail = connection_status_line(snapshot, translate)
            title = f"{APP_NAME} · {detail}"[:60]
            if self.title != title:
                self.title = title
            if self.last_state != state:
                self.icon = _icon_image(state)
                self.last_state = state

        def on_timer(self, timer, _details):
            if timer != events.timer:
                return
            while True:
                try:
                    message, page = notifications.get_nowait()
                except queue.Empty:
                    break
                if self.balloon_page is None or page is not None:
                    self.balloon_page = page
                    self.notify(message[:240], APP_NAME)
            self.refresh()

        def on_end_session(self, ending, details):
            events.end_session(ending, details)
            if ending:
                commands.put("exit")

        def start(self):
            Thread(target=self.run_tray, name="PocketInput tray", daemon=True).start()

        def run_tray(self):
            try:
                self._run()
            except Exception as error:
                self.failure = error
            finally:
                self.finished.set()
                self.ready.set()
                commands.put("exit")

        def close(self):
            if self.ready.wait(2) and not self.finished.is_set():
                self._stop()
            self.finished.wait(2)

        def _mark_ready(self):
            # Windows can create, show and service the tray HWND on the same thread.
            self.update_menu()
            self.visible = True

        def _mainloop(self):
            try:
                events.attach(self._hwnd)
                self.ready.set()
                self.refresh()
                super()._mainloop()
            finally:
                events.detach(self._hwnd)

        def _on_stop(self, wparam, lparam):
            events.detach(self._hwnd)
            super()._on_stop(wparam, lparam)

        def _on_notify(self, wparam, lparam):
            if lparam == win32.WM_RBUTTONUP:
                self.update_menu()
            elif lparam == BALLOON_CLICK:
                pending = controller.snapshot().get("audio", {}).get("state") == "request"
                commands.put("open_audio" if self.balloon_page == "audio" or pending else "open")
                self.balloon_page = None
                return
            elif lparam in BALLOON_CLOSED:
                self.balloon_page = None
            super()._on_notify(wparam, lparam)

    return TrayIcon()


def run(controller, store, *, instance=None):
    import tkinter as tk

    root = icon = None
    try:
        kernel32 = ctypes.WinDLL("kernel32")
        language = _function(kernel32, "GetUserDefaultUILanguage", wintypes.WORD)()
        strings = {**RUSSIAN, **WINDOW_RUSSIAN} if language & 0x3FF == 0x19 else {}

        def translate(value):
            return strings.get(value, value)

        commands = queue.SimpleQueue()
        notifications = queue.SimpleQueue()
        events = _WinEvents(controller)
        root = tk.Tk()
        root.withdraw()
        session = _WindowSession(root, controller, store, events, translate, commands, notifications, instance)
        icon = _tray_icon(controller, events, translate, commands, notifications)
        icon.start()
        if instance is None:
            session.open("overview")
        else:
            settings, _error = session.configuration()
            if not settings or settings.selected is None:
                session.open("overview")
        session.pulse()
        if not session.stopping:
            root.mainloop()
    finally:
        if root is not None:
            try:
                root.destroy()
            except tk.TclError:
                pass
        if icon is not None:
            icon.close()
        controller.close()
    if icon.failure is not None:
        raise OSError("Could not start the notification area icon") from icon.failure
