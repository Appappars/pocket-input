from __future__ import annotations

import ctypes
import os
import platform
import queue
import subprocess
import sys
import time
from collections.abc import Mapping
from ctypes import wintypes
from pathlib import Path
from threading import Thread

from . import __version__
from .config import ConfigError
from .diagnostics_dialog import show_diagnostics
from .pairing_dialog import show_pairing
from .revoke_dialog import confirm_revoke
from .tray_strings import RUSSIAN

APP_NAME = "Pocket Input"
STARTUP_PATH = r"Software\Microsoft\Windows\CurrentVersion\Run"
STARTUP_NAME = "PocketInput"
WM_QUERYENDSESSION = 0x0011
WM_ENDSESSION = 0x0016
WM_TIMER = 0x0113
WM_POWERBROADCAST = 0x0218
WM_WTSSESSION_CHANGE = 0x02B1
WM_HOTKEY = 0x0312
STATUS_TIMER = 0x5049
EMERGENCY_HOTKEY = 0x504A

STATE_LABELS = {
    "active": "Active", "ready": "Active", "connected": "Active",
    "paused": "Paused", "locked": "Locked", "blocked": "Locked",
    "cleanup_pending": "Locked", "connecting": "Connecting", "handshake": "Connecting",
    "reconnecting": "Connecting", "authenticated": "Connecting", "degraded": "Link error", "error": "Link error",
    "waiting": "No phone selected", "unpaired": "No phone selected", "no_device": "No phone selected",
}
ERROR_LABELS = {
    "AUTH": "Could not verify the pairing key",
    "VERSION": "Agent and phone protocol versions differ",
    "INJECT": "Windows rejected input",
    "idle": "Idle timeout",
    "paused": "Paused manually",
    "windows_locked": "Windows is locked",
    "desktop_unavailable": "Windows desktop is unavailable",
}


def _text(value) -> str:
    return "".join(letter for letter in str(value) if letter.isprintable())[:248]


def _label(instance: Mapping, translate) -> str:
    state = str(instance.get("state", "")).lower()
    label = STATE_LABELS.get(state, "Link error" if instance.get("error") else "Disconnected")
    if instance.get("locked") and state == "active":
        label = "Locked"
    return translate(label)


def summary(snapshot: Mapping, translate=lambda value: value, warnings=()) -> str:
    mode = str(snapshot.get("mode", "")).lower()
    mode = mode.upper() if mode == "ble" else "RFCOMM" if mode == "rfcomm" else "…"
    lines = [f"{APP_NAME} {__version__}", f"Windows {platform.release()}",
             f"{translate('State')}: {_label(snapshot, translate)}", f"{translate('Transport')}: {mode}"]
    if snapshot.get("error"):
        reason = _text(snapshot["error"])
        lines.append(f"{translate('Error')}: {translate(ERROR_LABELS.get(reason, reason))}")
    counters = snapshot.get("counters")
    if isinstance(counters, Mapping):
        useful = [f"{_text(key)}={value}" for key, value in counters.items() if type(value) in (int, float)]
        if useful:
            lines.append(f"{translate('Counters')}: {', '.join(useful)}")
    lines.extend(translate(warning) for warning in warnings)
    return "\n".join(lines)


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


def _startup_enabled() -> bool:
    import winreg

    try:
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, STARTUP_PATH) as key:
            command, value_type = winreg.QueryValueEx(key, STARTUP_NAME)
    except OSError:
        return False
    return (value_type == winreg.REG_SZ and isinstance(command, str)
            and os.path.normcase(command) == os.path.normcase(subprocess.list2cmdline([sys.executable])))


def _toggle_startup():
    import winreg

    command = subprocess.list2cmdline([sys.executable])
    if not getattr(sys, "frozen", False) or len(command) > 260:
        raise OSError("Could not change startup settings")
    try:
        enabled = _startup_enabled()
        with winreg.CreateKeyEx(winreg.HKEY_CURRENT_USER, STARTUP_PATH, 0, winreg.KEY_SET_VALUE) as key:
            if enabled:
                winreg.DeleteValue(key, STARTUP_NAME)
            else:
                winreg.SetValueEx(key, STARTUP_NAME, 0, winreg.REG_SZ, command)
    except OSError:
        raise OSError("Could not change startup settings") from None


def _dialog(owner_title):
    import tkinter as tk

    dialog = tk.Tk()
    dialog.title(owner_title)
    dialog.attributes("-topmost", True)
    return dialog


def _icon_image(state):
    from PIL import Image, ImageDraw

    color = {"active": "#23945B", "connected": "#23945B", "ready": "#23945B",
             "paused": "#CE8319", "blocked": "#CE8319", "locked": "#CE8319",
             "cleanup_pending": "#CE8319", "error": "#B73C37", "degraded": "#B73C37"}.get(state, "#677481")
    image = Image.new("RGBA", (64, 64), (0, 0, 0, 0))
    draw = ImageDraw.Draw(image)
    draw.rounded_rectangle((8, 8, 55, 55), radius=10, fill=color, outline="#FFFFFF", width=3)
    draw.ellipse((25, 25, 38, 38), fill="#FFFFFF")
    return image


def run(controller, store):
    from tkinter import TclError

    import pystray

    kernel32 = ctypes.WinDLL("kernel32")
    language = _function(kernel32, "GetUserDefaultUILanguage", wintypes.WORD)()
    strings = RUSSIAN if language & 0x3FF == 0x19 else {}

    def translate(value):
        return strings.get(value, value)

    events = _WinEvents(controller)
    item, menu = pystray.MenuItem, pystray.Menu
    dialog_open = False
    active_dialog = None
    stopping = False
    log_directory = Path(os.environ["LOCALAPPDATA"]) / "PocketInput" / "logs" if "LOCALAPPDATA" in os.environ else None
    update_results = queue.SimpleQueue()
    update_busy = None

    def action(function, *, modal=False):
        def invoke(icon, _item):
            nonlocal active_dialog, dialog_open
            if stopping:
                return
            if modal:
                if dialog_open:
                    if active_dialog is not None:
                        active_dialog.lift()
                    return
                dialog_open = True
            try:
                function()
            except (ConfigError, OSError) as error:
                if not stopping:
                    icon.notify(translate(_text(error))[:240], APP_NAME)
            except TclError:
                if not stopping:
                    raise
            finally:
                if modal:
                    active_dialog = None
                    dialog_open = False
                    if stopping:
                        icon.finish_stop()
            if not stopping:
                icon.refresh()
        return invoke

    def open_dialog(title):
        nonlocal active_dialog
        active_dialog = _dialog(title)
        return active_dialog

    def pair_phone(parent=None):
        if parent is None:
            dialog = open_dialog(translate("Connect a phone…"))
        else:
            from tkinter import Toplevel

            dialog = Toplevel(parent)
            dialog.title(translate("Connect a phone…"))
            dialog.transient(parent)
            dialog.grab_set()
        show_pairing(dialog, controller, translate)

    def revoke(device):
        dialog = open_dialog(translate("Remove trust"))
        confirmed = confirm_revoke(dialog, _text(device.name), translate)
        if not confirmed or stopping:
            return
        selected = store.load().selected
        if selected and selected.address == device.address:
            controller.pause()
            store.revoke(device.address)
            controller.reconnect()
        else:
            store.revoke(device.address)

    def diagnostic_text():
        return summary(controller.snapshot(), translate, events.warnings())

    def diagnostics():
        dialog = open_dialog(translate("Diagnostics…"))
        show_diagnostics(
            dialog, translate=translate, state_text=lambda: status(controller.snapshot()),
            summary_text=diagnostic_text, open_pairing=lambda: pair_phone(dialog),
            log_path=log_directory / "agent.log" if log_directory is not None else None,
            configuration_text=configuration_error,
        )

    def copy():
        dialog = open_dialog(APP_NAME)
        dialog.withdraw()
        try:
            dialog.clipboard_clear()
            dialog.clipboard_append(diagnostic_text())
            dialog.update()
        finally:
            dialog.destroy()
        icon.notify(translate("Summary copied"), APP_NAME)

    def update(operation, callback):
        nonlocal update_busy
        if update_busy:
            return
        update_busy = operation

        def work():
            try:
                update_results.put((operation, callback(), None))
            except (ValueError, OSError) as error:
                update_results.put((operation, None, _text(error)))

        Thread(target=work, name="PocketInput update", daemon=True).start()

    def show_update_result(icon):
        nonlocal update_busy
        try:
            operation, result, error = update_results.get_nowait()
        except queue.Empty:
            return
        update_busy = None
        if operation == "auto":
            if result:
                icon.notify(translate("Update available"), APP_NAME)
        elif error:
            icon.notify(translate(error), APP_NAME)
        elif operation == "apply" and result:
            icon.stop()
        else:
            message = "Update available" if operation == "check" and result else "Agent is up to date"
            icon.notify(translate(message), APP_NAME)

    def settings():
        try:
            return store.load()
        except ConfigError:
            return None

    def configuration_error():
        try:
            store.load()
        except ConfigError as error:
            return translate(_text(error))
        return None

    def updates_configured():
        return isinstance(store.path, Path) and store.path.with_name("update-key.hex").is_file()

    def choose(device):
        if controller.snapshot().get("pairing_pending"):
            raise ConfigError("Finish the current pairing first.")
        store.select(device.address)
        controller.reconnect()

    def status(snapshot):
        state = _label(snapshot, translate)
        peer = snapshot.get("peer")
        return f"{state} · {_text(peer)}" if peer else state

    def entries():
        snapshot = controller.snapshot()
        saved = settings()
        yield item(status(snapshot), None, enabled=False)
        yield menu.SEPARATOR
        has_phone = bool(saved and saved.selected)
        pairing_pending = bool(snapshot.get("pairing_pending"))
        yield item(translate("Connect a phone…"), action(pair_phone, modal=True), default=not has_phone)
        if saved and saved.devices:
            def device_label(device):
                return f"{device.name} ({device.address})".replace("&", "&&")

            yield item(translate("Select phone"), menu(*(
                item(device_label(device), action(lambda device=device: choose(device)),
                     checked=lambda _, device=device: saved.selected == device, radio=True)
                for device in saved.devices)), enabled=not pairing_pending)
            yield item(translate("Remove trust…"), menu(*(
                item(device_label(device), action(lambda device=device: revoke(device), modal=True))
                for device in saved.devices)))
        state = str(snapshot.get("state", "")).lower()
        locked = bool(snapshot.get("locked")) or state in ("paused", "locked")
        yield item(translate("Pause input"), action(controller.pause), enabled=not locked)
        yield item(translate("Unlock input"), action(controller.unlock), enabled=locked and not events.blocks)
        yield item(translate("Reconnect"), action(controller.reconnect), enabled=has_phone and not pairing_pending)
        yield menu.SEPARATOR
        yield item(translate("Diagnostics…"), action(diagnostics, modal=True), default=has_phone)
        yield item(translate("Copy summary"), action(copy, modal=True))
        if log_directory is not None and log_directory.is_dir():
            yield item(translate("Open log folder"), action(lambda: os.startfile(log_directory)))
        preferences = []
        if saved:
            preferences.append(item(translate("Text input"), menu(*(
                item(translate(label), action(lambda method=method: store.set_inject_method(method)),
                     checked=lambda _, method=method: saved.inject_method == method, radio=True)
                for label, method in (("Auto", "auto"), ("Unicode", "unicode"), ("Clipboard", "clipboard"))))))
        if getattr(sys, "frozen", False):
            preferences.append(item(translate("Start at sign-in"), action(_toggle_startup),
                                    checked=lambda _: _startup_enabled()))
        if isinstance(store.path, Path) and store.path.is_file():
            preferences.append(item(translate("Open configuration"), action(lambda: os.startfile(store.path))))
        if preferences:
            yield item(translate("Settings"), menu(*preferences))
        if callable(check_updates := getattr(controller, "check_updates", None)):
            if updates_configured():
                label = "Checking for updates…" if update_busy == "check" else "Check for updates"
                yield item(translate(label), action(lambda: update("check", check_updates)), enabled=not update_busy)
                if snapshot.get("update_available") and callable(apply_update := getattr(controller, "apply_update", None)):
                    label = "Preparing update…" if update_busy == "apply" else "Install update"
                    yield item(translate(label), action(lambda: update("apply", apply_update)), enabled=not update_busy)
            else:
                yield item(translate("Updates require a release key"), None, enabled=False)
        yield menu.SEPARATOR
        yield item(translate("Exit"), lambda icon, _: icon.stop())

    class TrayIcon(pystray.Icon):
        def __init__(self):
            self.last_state = ""
            self.update_check_after = time.monotonic()
            super().__init__("PocketInput", _icon_image(""), APP_NAME, menu(entries))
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
            state = str(snapshot.get("state", "")).lower()
            if state == "active" and snapshot.get("locked"):
                state = "locked"
            title = f"{APP_NAME} · {status(snapshot)}"[:60]
            if self.title != title:
                self.title = title
            if self.last_state != state:
                self.icon = _icon_image(state)
                self.last_state = state

        def on_timer(self, timer, _details):
            if timer == events.timer:
                show_update_result(self)
                now = time.monotonic()
                if (not update_busy and now >= self.update_check_after
                        and updates_configured()
                        and callable(check := getattr(controller, "check_updates", None))):
                    self.update_check_after = now + 24 * 60 * 60
                    update("auto", check)
                self.refresh()

        def on_end_session(self, ending, details):
            events.end_session(ending, details)
            if ending:
                self.stop()

        def _mainloop(self):
            events.attach(self._hwnd)
            try:
                self.refresh()
                super()._mainloop()
            finally:
                events.detach(self._hwnd)

        def _on_notify(self, wparam, lparam):
            if lparam == 0x0205:
                self.update_menu()
            super()._on_notify(wparam, lparam)

        def _on_stop(self, _wparam, _lparam):
            nonlocal stopping
            stopping = True
            if active_dialog is not None:
                # Tk's nested wait can hold WM_QUIT until the dialog is destroyed.
                active_dialog.destroy()
                return
            self.finish_stop()

        def finish_stop(self):
            events.detach(self._hwnd)
            super()._on_stop(0, 0)

    try:
        icon = TrayIcon()
        icon.run()
    finally:
        controller.close()
