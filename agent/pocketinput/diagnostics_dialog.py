from __future__ import annotations

from pathlib import Path

from . import __version__
from .tray_status import APP_TITLE


def _recent_events(path: Path) -> str:
    with path.open("rb") as source:
        source.seek(0, 2)
        start = max(0, source.tell() - 65_536)
        source.seek(max(0, start - 1))
        truncated_line = start != 0 and source.read(1) != b"\n"
        data = source.read(65_536)
    if truncated_line and b"\n" in data:
        data = data.partition(b"\n")[2]
    return "\n".join(data.decode("utf-8", errors="replace").splitlines()[-200:])


def show_diagnostics(dialog, *, translate, overview, open_pairing,
                     log_path: Path | None, configuration_text):
    from tkinter import Text, ttk

    dialog.columnconfigure(0, weight=1)
    dialog.rowconfigure(0, weight=1)
    dialog.minsize(360, 300)

    panel = ttk.Frame(dialog, padding=12)
    panel.grid(row=0, column=0, sticky="nsew")
    panel.columnconfigure(0, weight=1)
    panel.rowconfigure(5, weight=1)

    header = ttk.Frame(panel)
    header.grid(row=0, column=0, sticky="ew", pady=(0, 6))
    header.columnconfigure(0, weight=1)
    status = ttk.Label(header, font="TkHeadingFont", wraplength=400, justify="left")
    status.grid(row=0, column=0, sticky="w")
    version = ttk.Label(header, text=f"v{__version__}", font="TkSmallCaptionFont")
    version.grid(row=0, column=1, sticky="ne", padx=(12, 0))
    details = ttk.Label(panel, wraplength=456, justify="left")
    details.grid(row=1, column=0, sticky="ew")
    config = ttk.Label(panel, wraplength=456, justify="left")
    config.grid(row=2, column=0, sticky="ew", pady=(8, 0))
    config.grid_remove()

    ttk.Button(panel, text=translate("Connect a phone…"), command=open_pairing).grid(
        row=3, column=0, sticky="w", pady=(12, 0),
    )

    heading = ttk.Frame(panel)
    heading.grid(row=4, column=0, sticky="ew", pady=(12, 4))
    heading.columnconfigure(0, weight=1)
    ttk.Label(heading, text=translate("Recent events"), font="TkHeadingFont").grid(row=0, column=0, sticky="w")

    history = ttk.Frame(panel)
    history.grid(row=5, column=0, sticky="nsew")
    history.columnconfigure(0, weight=1)
    history.rowconfigure(0, weight=1)
    view = Text(history, width=60, height=12, wrap="word", font="TkFixedFont", takefocus=True)
    scrollbar = ttk.Scrollbar(history, orient="vertical", command=view.yview)
    view.configure(yscrollcommand=scrollbar.set)
    view.grid(row=0, column=0, sticky="nsew")
    scrollbar.grid(row=0, column=1, sticky="ns")

    def reload_log():
        if log_path is None:
            content = translate("The event log is unavailable.")
        else:
            try:
                events = _recent_events(log_path)
            except OSError:
                content = translate("The event log is unavailable.")
            else:
                content = events or translate("No recent events.")
        view.configure(state="normal")
        view.delete("1.0", "end")
        view.insert("1.0", content)
        view.configure(state="disabled")
        view.see("end")

    ttk.Button(heading, text=translate("Reload"), command=reload_log).grid(row=0, column=1, sticky="e", padx=(8, 0))

    feedback = ttk.Label(panel, wraplength=456, justify="left")
    feedback.grid(row=6, column=0, sticky="ew", pady=(8, 0))
    buttons = ttk.Frame(panel)
    buttons.grid(row=7, column=0, sticky="ew", pady=(6, 0))
    buttons.columnconfigure(1, weight=1)

    def copy_summary(_event=None):
        dialog.clipboard_clear()
        dialog.clipboard_append(overview()[1])
        feedback.configure(text=translate("Summary copied"))
        return "break"

    copy = ttk.Button(buttons, text=translate("Copy summary"), command=copy_summary)
    copy.grid(row=0, column=0, sticky="w")
    ttk.Button(buttons, text=translate("Close"), command=dialog.destroy).grid(row=0, column=1, sticky="e", padx=(8, 0))

    refresh_id = None
    state_prefix = f"{translate('State')}: "
    wrap_width = None

    def refresh_status():
        nonlocal refresh_id
        connection, summary = overview()
        status.configure(text=connection)
        details.configure(text="\n".join(line for line in summary.splitlines()
                                          if line != APP_TITLE and not line.startswith(state_prefix)))
        error = configuration_text()
        if error:
            config.configure(text=translate("Configuration error: {error}").format(error=error))
            config.grid()
        else:
            config.grid_remove()
        refresh_id = dialog.after(1000, refresh_status)

    def cancel_refresh(event):
        if event.widget is dialog and refresh_id is not None:
            dialog.after_cancel(refresh_id)

    def wrap_labels(event):
        nonlocal wrap_width
        width = max(1, event.width - 24)
        if width != wrap_width:
            wrap_width = width
            status.configure(wraplength=max(1, width - version.winfo_reqwidth() - 12))
            for label in (details, config, feedback):
                label.configure(wraplength=width)

    panel.bind("<Configure>", wrap_labels)
    dialog.bind("<Destroy>", cancel_refresh, add="+")
    dialog.bind("<Escape>", lambda _event: dialog.destroy())
    dialog.bind("<Control-Shift-C>", copy_summary)
    reload_log()
    try:
        refresh_status()
        copy.focus_set()
        dialog.wait_window()
    finally:
        refresh_status = None  # Release the recursive callback and its Tk objects on the owning thread.
