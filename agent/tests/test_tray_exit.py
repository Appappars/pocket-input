import os
import subprocess
import sys
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import Mock, patch

import pytest


def run_tray_exit(state):
    from pocketinput import tray
    from pocketinput.config import Device, Settings
    from pystray._util import win32

    controller = Mock()
    controller.snapshot.return_value = {"state": "waiting"}
    controller.start_audio.return_value = True
    controller.answer_audio.return_value = True
    controller.stop_audio.return_value = True
    controller.start_snip.return_value = True
    store = Mock()
    device = Device("Test phone", "12:34:56:78:90:AB", bytes(16))
    store.load.return_value = Settings((device,), device) if state in ("revoke", "navigation", "updates", "headless_audio") else Settings()
    session_type = tray._WindowSession
    icon_factory = tray._tray_icon
    errors = []
    instance = Mock()
    instance.take_activation.return_value = False

    def make_icon(controller, events, translate, commands, notifications):
        nonlocal icon
        icon = icon_factory(controller, events, translate, commands, notifications)
        icon._message_handlers[0x8490] = lambda *_: list(icon.menu)[-1](icon)
        return icon

    icon = None

    class TestSession(session_type):
        def __init__(self, *args):
            super().__init__(*args)
            self.test_notices = []
            self.update_check_after = float("inf")
            self.root.report_callback_exception = lambda _kind, error, _stack: errors.append(error)
            self.root.after(80, self.exercise)
            self.root.after(4000, self.timed_out)

        def timed_out(self):
            errors.append(TimeoutError("Tray or update did not close the window"))
            self.exit()

        def notify(self, text, page=None):
            self.test_notices.append((text, page))
            super().notify(text, page)

        def send_exit(self):
            if icon.ready.is_set():
                win32.PostMessage(icon._hwnd, 0x8490, 0, 0)
            else:
                self.root.after(25, self.send_exit)

        def exercise(self):
            if state == "headless_audio":
                self.check_output_choices()
                return
            if state == "navigation":
                self.prepare_navigation()
                return
            if state == "updates":
                self.check_update_controls()
                return
            self.root.after(40, self.send_exit)
            if state == "diagnostics":
                self.commands.put("pause")
                self.recent_events()
            elif state == "pairing":
                self.pair()
            elif state == "revoke":
                self.revoke(device)

        def prepare_navigation(self):
            assert self.root.state() == "withdrawn"
            self.connected = {"state": "active", "peer": "Test phone", "audio": {"state": "idle", "can_start": True},
                              "snip": {"state": "idle", "can_start": True}}
            controller.snapshot.return_value = self.connected
            instance.take_activation.side_effect = iter((True, *([False] * 40)))
            self.root.after(150, self.navigation)

        def navigation(self):
            assert self.root.state() == "normal"
            window = self.window
            assert window.nav["overview"].tk_focusNext() == window.nav["audio"]
            window.buttons["start_audio"].invoke()
            controller.start_audio.assert_called_once_with()
            window.buttons["start_snip"].invoke()
            controller.start_snip.assert_called_once_with()
            self.root.tk.call(self.root.protocol("WM_DELETE_WINDOW"))
            assert self.root.state() == "withdrawn"
            controller.close.assert_not_called()
            controller.snapshot.return_value = {**self.connected, "audio": {"state": "request", "request_id": 42}}
            self.refresh()
            assert self.root.state() == "withdrawn"
            assert [page for _, page in self.test_notices] == [None, "audio"]
            controller.answer_audio.assert_not_called()
            win32.PostMessage(icon._hwnd, win32.WM_NOTIFY, 0, tray.BALLOON_CLICK)
            self.root.after(150, self.request)

        def request(self):
            self.root.after(40, self.send_exit)
            window = self.window
            assert self.root.state() == "normal"
            assert window.page == "audio"
            window.buttons["answer_audio"].invoke()
            controller.answer_audio.assert_called_once_with(True, 42)
            controller.snapshot.return_value = {**self.connected, "audio": {"state": "playing"}}
            self.refresh()
            window.buttons["stop_audio"].invoke()
            controller.stop_audio.assert_called_once_with()
            for page in ("phones", "settings", "diagnostics"):
                window.nav[page].invoke()
                assert window.page == page

        def check_update_controls(self):
            window = self.window
            window.buttons["reconnect"].invoke()
            controller.reconnect.assert_called_once_with()
            window.nav["diagnostics"].invoke()
            assert "check_update" not in window.buttons
            store.path.with_name("update-key.hex").write_text("00" * 32, encoding="ascii")
            self.refresh()
            window.buttons["check_update"].invoke()
            self.root.after(100, self.install_update)

        def check_output_choices(self):
            controller.snapshot.return_value = {
                "state": "active", "peer": device.name,
                "audio": {"state": "no_output", "default_missing": True, "can_open_tab_audio": True, "can_stop": True},
            }
            self.open("overview")
            self.window.buttons["tab_audio"].invoke()
            controller.open_tab_audio.assert_called_once_with()
            self.window.buttons["output_setup"].invoke()
            assert self.window.page == "output_setup"
            installer.assert_not_called()
            self.window.buttons["install_output"].invoke()
            self.window.buttons["install_output"].invoke()
            self.root.after(100, self.check_setup_result)

        def check_setup_result(self):
            if self.setup_running:
                self.root.after(30, self.check_setup_result)
                return
            assert self.setup_message == "Setup cancelled"
            installer.assert_called_once_with()
            self.window.buttons["sound_settings"].invoke()
            external.assert_called_once_with("ms-settings:sound")
            self.window.buttons["vb_site"].invoke()
            external.assert_called_with("https://vb-audio.com/Cable/")
            self.window.buttons["show_audio"].invoke()
            assert self.window.page == "audio"
            self.window.buttons["stop_audio"].invoke()
            controller.stop_audio.assert_called_once_with()
            self.send_exit()

        def install_update(self):
            if self.update_busy:
                self.root.after(30, self.install_update)
                return
            controller.check_updates.assert_called_once_with()
            controller.snapshot.return_value = {"state": "waiting", "update_available": True}
            self.refresh()
            self.window.buttons["apply_update"].invoke()

    with (TemporaryDirectory() as folder, patch.object(tray, "_WindowSession", TestSession),
          patch.object(tray, "_tray_icon", make_icon),
          patch("pocketinput.pairing_dialog.paired_devices", return_value=()),
          patch("pocketinput.virtual_output.run_setup", return_value=False) as installer,
          patch("os.startfile") as external):
        store.path = Path(folder) / "agent.yaml"
        tray.run(controller, store, instance=instance if state == "navigation" else None)
    assert not errors, errors
    controller.close.assert_called_once_with()
    if state == "diagnostics":
        controller.pause.assert_called_once_with()
    if state == "revoke":
        store.revoke.assert_not_called()
    if state == "updates":
        controller.apply_update.assert_called_once_with()


@pytest.mark.skipif(os.name != "nt", reason="Requires the Windows tray message loop")
@pytest.mark.parametrize("state", ["idle", "diagnostics", "pairing", "revoke", "navigation", "updates", "headless_audio"])
def test_exit_ends_native_loop(state):
    path = Path(__file__).resolve()
    result = subprocess.run(
        [sys.executable, "-c", "import runpy, sys; runpy.run_path(sys.argv[1])['run_tray_exit'](sys.argv[2])",
         str(path), state],
        cwd=path.parent.parent,
        capture_output=True,
        encoding="utf-8",
        timeout=8,
    )
    assert result.returncode == 0, result.stderr
