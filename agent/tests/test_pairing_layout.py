import os
from itertools import combinations
from types import SimpleNamespace
from unittest.mock import Mock

import pytest
from pocketinput import __version__
from pocketinput.pairing_dialog import show_pairing
from pocketinput.tray_strings import RUSSIAN


def assert_grid_does_not_overlap(container):
    visible_cells = set()
    for widget in container.grid_slaves():
        cell = (widget.grid_info()["column"], widget.grid_info()["row"])
        assert cell not in visible_cells, f"More than one widget in column and row {cell}"
        visible_cells.add(cell)
    mapped = [widget for widget in container.grid_slaves() if widget.winfo_ismapped()]
    for first, second in combinations(mapped, 2):
        assert (first.winfo_y() + first.winfo_height() <= second.winfo_y()
                or second.winfo_y() + second.winfo_height() <= first.winfo_y())


@pytest.mark.skipif(os.name != "nt", reason="Requires native Windows Tk")
@pytest.mark.parametrize("scale", [1.3333, 2.6667])
@pytest.mark.parametrize("translations", [{}, RUSSIAN], ids=["en", "ru"])
def test_pairing_actions_never_cover_qr_or_fields(monkeypatch, scale, translations):
    import tkinter as tk
    from tkinter import ttk

    root = tk.Tk()
    root.attributes("-alpha", 0.0)
    root.tk.call("tk", "scaling", scale)
    root.update()
    monkeypatch.setattr("pocketinput.pairing_dialog.paired_devices", lambda: (
        SimpleNamespace(name="Test phone", address="12:34:56:78:90:AB"),
    ))
    controller = Mock()
    key = "0123456789abcdef" * 2
    controller.begin_pairing.return_value = SimpleNamespace(payload="pocketinput:pair:v1:" + key,
                                                             manual_code="0123 4567 89ab cdef " * 2)
    controller.pairing_status.return_value = "pending", 180
    failures = []
    root.report_callback_exception = lambda _kind, error, _traceback: failures.append(error)

    def button(panel, english):
        candidates = list(panel.winfo_children())
        while candidates:
            widget = candidates.pop(0)
            if isinstance(widget, ttk.Button) and widget.cget("text") == translations.get(english, english):
                return widget
            candidates.extend(widget.winfo_children())
        raise AssertionError(f"Button not found: {english}")

    def inspect():
        try:
            panel, = root.grid_slaves()
            button(panel, "BLE settings").invoke()
            root.update()
            assert_grid_does_not_overlap(panel)
            button(panel, "Show QR code").invoke()
            root.update()
            assert_grid_does_not_overlap(panel)
            qr, = (widget for widget in panel.grid_slaves()
                   if isinstance(widget, ttk.Label) and widget.cget("image"))
            assert qr.winfo_ismapped()
            assert qr.winfo_height() >= 250
            header = panel.grid_slaves(row=0, column=0)[0]
            version = header.grid_slaves(row=0, column=1)[0]
            assert version.winfo_ismapped()
            assert version.cget("text") == f"v{__version__}"
            button(panel, "Show manual code").invoke()
            root.update_idletasks()
            assert_grid_does_not_overlap(panel)
        except (AssertionError, ValueError, tk.TclError) as error:
            failures.append(error)
        finally:
            root.destroy()

    root.after_idle(inspect)
    show_pairing(root, controller, lambda value: translations.get(value, value))
    if failures:
        raise failures[0]
