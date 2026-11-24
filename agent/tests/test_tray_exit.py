import os
import subprocess
import sys
from pathlib import Path
from unittest.mock import Mock, patch

import pytest


def run_tray_exit(state):
    import tkinter as tk

    import pystray
    from pocketinput import tray
    from pocketinput.config import Settings
    from pocketinput.tray_strings import RUSSIAN
    from pystray._util import win32

    controller = Mock()
    controller.snapshot.return_value = {"state": "waiting"}
    store = Mock()
    store.load.return_value = Settings()
    test_message = 0x8490
    icon_run = pystray.Icon.run

    def activate(icon, label):
        next(entry for entry in icon.menu if entry.text in (label, RUSSIAN[label]))(icon)

    def run(icon):
        def setup(_icon):
            win32.PostMessage(icon._hwnd, test_message, 0, 0)

        def start(_wparam, _lparam):
            activate(icon, {"idle": "Exit", "diagnostics": "Diagnostics…", "pairing": "Connect a phone…"}[state])

        def make_dialog(_title):
            dialog = tk.Tk()
            dialog.withdraw()
            if state == "diagnostics":
                dialog.after_idle(activate, icon, "Pause input")
            dialog.after_idle(activate, icon, "Exit")
            return dialog

        icon._message_handlers[test_message] = start
        with patch.object(tray, "_dialog", make_dialog), patch("pocketinput.pairing_dialog.paired_devices", return_value=()):
            icon_run(icon, setup)

    with patch.object(pystray.Icon, "run", run):
        tray.run(controller, store)
    controller.close.assert_called_once_with()
    if state == "diagnostics":
        controller.pause.assert_called_once_with()


@pytest.mark.skipif(os.name != "nt", reason="Requires the Windows tray message loop")
@pytest.mark.parametrize("state", ["idle", "diagnostics", "pairing"])
def test_exit_ends_native_loop(state):
    path = Path(__file__).resolve()
    subprocess.run(
        [sys.executable, "-c", "import runpy, sys; runpy.run_path(sys.argv[1])['run_tray_exit'](sys.argv[2])",
         str(path), state],
        cwd=path.parent.parent,
        capture_output=True,
        check=True,
        timeout=6,
    )
