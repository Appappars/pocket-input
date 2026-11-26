from __future__ import annotations

import logging
import os
import queue
import sys
import time
from ctypes import wintypes
from pathlib import Path
from threading import Thread

from .config import ConfigError
from .diagnostics_dialog import _recent_events, show_diagnostics
from .main_window import MainWindow
from .pairing_dialog import show_pairing
from .revoke_dialog import confirm_revoke
from .tray_status import connection_status_line, display_text, summary

LOG = logging.getLogger(__name__)
PULSE_MS = 100


class _WindowSession:
    def __init__(self, root, controller, store, events, translate, commands, notifications, instance):
        self.root = root
        self.controller = controller
        self.store = store
        self.events = events
        self.t = translate
        self.commands = commands
        self.notifications = notifications
        self.instance = instance
        self.active_dialog = None
        self.stopping = False
        self.hide_hint = False
        self.request_id = None
        self.timer = None
        self.update_results = queue.SimpleQueue()
        self.update_busy = None
        self.setup_results = queue.SimpleQueue()
        self.setup_running = False
        self.setup_message = ""
        self.update_check_after = time.monotonic()
        self.refresh_after = 0
        self.log_directory = Path(os.environ["LOCALAPPDATA"]) / "PocketInput" / "logs" if "LOCALAPPDATA" in os.environ else None
        self.log_path = self.log_directory / "agent.log" if self.log_directory is not None else None
        self.actions = {
            "hide": self.hide, "pair": self.pair, "revoke": self.revoke, "select_phone": self.select_phone,
            "pause": controller.pause, "unlock": self.unlock, "reconnect": controller.reconnect,
            "start_audio": self.start_audio, "stop_audio": self.stop_audio, "answer_audio": self.answer_audio,
            "decline_audio": self.answer_audio, "start_snip": self.start_snip, "tab_audio": self.open_tab_audio,
            "sound_settings": self.sound_settings, "startup": self.set_startup, "input_method": store.set_inject_method,
            "output_setup": lambda: self.window.navigate("output_setup"), "show_audio": lambda: self.window.navigate("audio"),
            "install_output": self.install_virtual_output, "vb_site": lambda: os.startfile("https://vb-audio.com/Cable/"),
            "configuration": lambda: os.startfile(store.path), "diagnostics": lambda: self.open("diagnostics"),
            "copy": self.copy, "open_log": lambda: os.startfile(self.log_path),
            "open_logs": lambda: os.startfile(self.log_directory), "recent_events": self.recent_events,
            "check_update": lambda: self.update("check", controller.check_updates),
            "apply_update": lambda: self.update("apply", controller.apply_update),
        }
        self.window = MainWindow(root, translate, {key: self._action(handler) for key, handler in self.actions.items()})
        root.bind("<Control-Shift-C>", self.copy)
        root.report_callback_exception = self.callback_error

    def callback_error(self, error_type, error, traceback):
        LOG.error("window_action_failed", exc_info=(error_type, error, traceback))

    def _action(self, function):
        def run(*args):
            if self.stopping:
                return
            try:
                function(*args)
            except (ConfigError, OSError) as error:
                self.window.message(display_text(error))
                self.window.rendered = None
            if not self.stopping:
                self.refresh()
        return run

    def notify(self, text, page=None):
        self.notifications.put((self.t(text), page))

    def open(self, page=None):
        if page:
            self.window.navigate(page)
        self.root.deiconify()
        self.root.lift()
        target = self.active_dialog or self.root
        target.lift()
        from .wininput import api, user32

        ancestor = api(user32, "GetAncestor", wintypes.HWND, wintypes.HWND, wintypes.UINT)
        foreground = api(user32, "SetForegroundWindow", wintypes.BOOL, wintypes.HWND)
        foreground(ancestor(target.winfo_id(), 2))
        self.refresh()

    def hide(self):
        self.root.withdraw()
        if not self.hide_hint and self.request_id is None:
            self.hide_hint = True
            self.notify("Pocket Input is still running. Click its tray icon to reopen the window.")

    def exit(self):
        self.stopping = True
        if self.timer is not None:
            self.root.after_cancel(self.timer)
            self.timer = None
        self.root.destroy()

    def _modal(self, title, show, *args, **kwargs):
        from tkinter import Toplevel

        previous = self.active_dialog
        parent = previous or self.root
        dialog = Toplevel(parent)
        self.active_dialog = dialog
        dialog.title(self.t(title))
        dialog.transient(parent)
        dialog.grab_set()
        try:
            return show(dialog, *args, **kwargs)
        finally:
            self.active_dialog = previous
            if previous is not None and not self.stopping:
                previous.grab_set()

    def pair(self):
        self._modal("Connect a phone…", show_pairing, self.controller, self.t)

    def revoke(self, device):
        accepted = self._modal("Remove trust", confirm_revoke, display_text(device.name), self.t)
        if not accepted or self.stopping:
            return
        selected = self.store.load().selected
        if selected and selected.address == device.address:
            self.controller.pause()
            self.store.revoke(device.address)
            self.controller.reconnect()
        else:
            self.store.revoke(device.address)

    def select_phone(self, device):
        if self.controller.snapshot().get("pairing_pending"):
            raise ConfigError("Finish the current pairing first.")
        self.store.select(device.address)
        self.controller.reconnect()

    def unlock(self):
        if not self.events.blocks:
            self.controller.unlock()

    def start_audio(self):
        self.check_available(self.controller.start_audio())

    def stop_audio(self):
        self.check_available(self.controller.stop_audio())

    def answer_audio(self, allowed, request_id):
        self.check_available(self.controller.answer_audio(allowed, request_id))

    def start_snip(self):
        self.check_available(self.controller.start_snip())

    def open_tab_audio(self):
        self.check_available(self.controller.open_tab_audio())

    def check_available(self, available):
        if not available:
            self.window.message("This action is no longer available. Check the current connection and try again.")

    def sound_settings(self):
        os.startfile("ms-settings:sound")

    def install_virtual_output(self):
        if self.setup_running:
            return
        self.setup_running = True
        self.setup_message = "Waiting for VB-CABLE setup to close"

        def run():
            try:
                from .virtual_output import run_setup
                result = run_setup()
                message = "Setup closed. If you installed the driver, restart Windows." if result else "Setup cancelled"
            except OSError as error:
                message = ("Setup cancelled" if getattr(error, "winerror", None) == 1223
                           else "Could not open setup. Get VB-CABLE from the VB-Audio website.")
            except Exception:
                LOG.exception("virtual_output_setup_failed")
                message = "Could not open setup. Get VB-CABLE from the VB-Audio website."
            self.setup_results.put(message)

        # Keep the extracted driver files available if the user closes Pocket Input during setup.
        try:
            Thread(target=run, name="VB-CABLE setup", daemon=False).start()
        except RuntimeError:
            self.setup_running = False
            self.setup_message = "Could not open setup. Get VB-CABLE from the VB-Audio website."

    def set_startup(self, requested):
        from . import startup

        if requested != startup.is_enabled():
            startup.toggle()

    def configuration(self):
        try:
            return self.store.load(), None
        except ConfigError as error:
            return None, self.t(display_text(error))

    def diagnostic_overview(self):
        snapshot = self.controller.snapshot()
        return connection_status_line(snapshot, self.t), summary(snapshot, self.t, self.events.warnings())

    def copy(self, _event=None):
        self.root.clipboard_clear()
        self.root.clipboard_append(self.diagnostic_overview()[1])
        self.window.message("Summary copied")
        return "break"

    def recent_events(self):
        self._modal("Diagnostics…", show_diagnostics, translate=self.t, overview=self.diagnostic_overview,
                    open_pairing=self.pair, log_path=self.log_path, configuration_text=lambda: self.configuration()[1])

    def updates_configured(self):
        return isinstance(self.store.path, Path) and self.store.path.with_name("update-key.hex").is_file()

    def update(self, operation, callback):
        if self.update_busy:
            return
        self.update_busy = operation

        def work():
            try:
                self.update_results.put((operation, callback(), None))
            except (ValueError, OSError) as error:
                self.update_results.put((operation, None, display_text(error)))
            except Exception:
                LOG.exception("update_failed operation=%s", operation)
                self.update_results.put((operation, None, "Could not update Pocket Input"))

        Thread(target=work, name="PocketInput update", daemon=True).start()

    def update_result(self):
        try:
            operation, result, error = self.update_results.get_nowait()
        except queue.Empty:
            return
        self.update_busy = None
        if operation == "auto":
            if result:
                self.notify("Update available")
        elif error:
            self.window.message(error)
        elif operation == "apply" and result:
            self.exit()
        else:
            self.window.message("Update available" if operation == "check" and result else "Agent is up to date")

    def refresh(self):
        from . import startup

        snapshot = self.controller.snapshot()
        audio = snapshot.get("audio", {})
        request_id = audio.get("request_id") if audio.get("state") == "request" else None
        if request_id is not None and request_id != self.request_id:
            peer = display_text(snapshot.get("peer") or self.t("Bluetooth phone"))
            self.notify(self.t("{name} is asking for computer sound").format(name=peer), "audio")
        self.request_id = request_id
        if self.root.state() == "withdrawn":
            return

        settings, error = self.configuration()
        startup_available = bool(getattr(sys, "frozen", False))
        log_exists = self.log_path is not None and self.log_path.is_file()
        line = ""
        if self.window.page == "diagnostics" and log_exists:
            try:
                line = _recent_events(self.log_path).rpartition("\n")[2]
            except OSError:
                log_exists = False
        self.window.refresh(snapshot, settings, {
            "windows_blocked": bool(self.events.blocks), "configuration_error": error,
            "setup_running": self.setup_running, "setup_message": self.setup_message,
            "startup_available": startup_available, "startup_enabled": startup_available and startup.is_enabled(),
            "has_configuration": isinstance(self.store.path, Path) and self.store.path.is_file(),
            "can_open_log": log_exists, "can_open_logs": self.log_directory is not None and self.log_directory.is_dir(),
            "last_event": line or self.t("No recent events." if log_exists else "The event log is unavailable."),
            "updates_configured": self.updates_configured(), "update_busy": self.update_busy,
        })

    def pulse(self):
        self.timer = self.root.after(PULSE_MS, self.pulse)
        if self.instance is not None and self.instance.take_activation():
            self.open()
        while not self.stopping:
            try:
                command = self.commands.get_nowait()
            except queue.Empty:
                break
            if command == "exit":
                self.exit()
            elif command in ("open", "open_audio"):
                self.open("audio" if command == "open_audio" else None)
            else:
                self._action(self.actions[command])()
        if self.stopping:
            return
        self.update_result()
        if self.setup_running:
            try:
                self.setup_message = self.setup_results.get_nowait()
            except queue.Empty:
                pass
            else:
                self.setup_running = False
        if self.stopping:
            return
        now = time.monotonic()
        if (not self.update_busy and now >= self.update_check_after and self.updates_configured()
                and callable(check := getattr(self.controller, "check_updates", None))):
            self.update_check_after = now + 24 * 60 * 60
            self.update("auto", check)
        if now >= self.refresh_after:
            self.refresh_after = now + .4
            self.refresh()
