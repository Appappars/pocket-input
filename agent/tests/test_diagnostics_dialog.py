import os
from collections import deque

import pytest
from pocketinput import __version__
from pocketinput.diagnostics_dialog import show_diagnostics


@pytest.mark.skipif(os.name != "nt", reason="Requires native Windows Tk")
def test_diagnostics_log_can_be_focused_and_reloaded(tmp_path):
    import tkinter as tk
    from tkinter import ttk

    root = tk.Tk()
    root.attributes("-alpha", 0.0)
    root.update()
    errors = []
    path = tmp_path / "agent.log"

    def verify():
        try:
            widgets = deque(root.winfo_children())
            descendants = []
            while widgets:
                widget = widgets.popleft()
                descendants.append(widget)
                widgets.extend(widget.winfo_children())
            view, = (widget for widget in descendants if isinstance(widget, tk.Text))
            texts = [widget.cget("text") for widget in descendants if isinstance(widget, ttk.Label)]
            assert f"v{__version__}" in texts
            assert "Pointer: Windows accepted movement" in texts
            assert f"Pocket Input {__version__}" not in texts
            reload, = (widget for widget in descendants
                        if isinstance(widget, ttk.Button) and widget.cget("text") == "Reload")
            assert view.cget("state") == "disabled"
            assert int(view.cget("takefocus")) == 1
            assert view.get("1.0", "end-1c") == "The event log is unavailable."
            path.write_text("event after opening\n", encoding="utf-8")
            reload.invoke()
            assert view.get("1.0", "end-1c") == "event after opening"
        except (AssertionError, ValueError, OSError, tk.TclError) as error:
            errors.append(error)
        finally:
            root.destroy()

    root.after_idle(verify)
    def overview():
        return "Active", f"Pocket Input {__version__}\nState: Active\nPointer: Windows accepted movement"

    show_diagnostics(root, translate=str, overview=overview,
                     open_pairing=lambda: None, log_path=path, configuration_text=lambda: None)
    if errors:
        raise errors[0]
