from __future__ import annotations

import tkinter as tk
from tkinter import ttk

from . import __version__
from .tray_status import APP_NAME, display_text


def _audio_panel(view, audio, peer, *, overview=False):
    state = audio.get("state")
    endpoint = audio.get("source") == "endpoint"
    coverage = ("The phone will hear the apps playing through the default Windows output." if endpoint
                else "The phone will hear the sound of games, music, and browsers playing in Windows.")
    start = ("Send sound", "start_audio", {"accent": True, "enabled": bool(audio.get("can_start"))})
    output = ("Check output", "sound_settings", {})
    tab = ("Choose a tab", "tab_audio", {"accent": True})
    stop = ("Stop sending sound", "stop_audio", {"accent": True})
    if state == "request" and type(request_id := audio.get("request_id")) is int:
        view._card(view._format("{name} is asking for computer sound", name=peer),
                   coverage,
                   ("Allow for this session", "answer_audio", {"accent": True, "args": (True, request_id)}),
                   ("Decline", "decline_audio", {"args": (False, request_id)}), alert=True)
    elif state == "offered":
        view._card(view._format("Confirm on {name}", name=peer),
                   "Allow sound playback in Pocket Input on the phone.", ("Cancel request", "stop_audio", {}))
    elif state == "no_output" or (state == "waiting_signal" and audio.get("default_missing")):
        title = "Windows has no default audio output" if audio.get("default_missing") else "Windows sound is unavailable"
        buttons = [tab] if audio.get("can_open_tab_audio") else []
        buttons.append(("Sound for all apps", "output_setup", {}))
        if audio.get("can_stop"):
            buttons.append(("Cancel", "stop_audio", {}))
        detail = ("The browser did not open. Try again or use Sound for all apps." if audio.get("tab_open_failed")
                  else "For YouTube, share the video tab with audio. For games or several apps, set up a Windows output.")
        view._card(title, detail, *buttons)
    elif state == "waiting_signal":
        detail = ("Start playback in an app and check that it uses the default Windows output." if endpoint
                  else "Start playback in a Windows app and check its volume.")
        view._card("Connected · waiting for sound", detail, stop, output)
    elif state == "playing":
        view._card(view._format("Sound is playing on {name}", name=peer),
                   "Connect your headphones to the phone. Adjust media volume on the phone.", stop)
    elif state == "phone_not_playing":
        view._card("The phone hasn’t started playback", "Check the volume and the audio notification on the phone.", stop)
    elif state == "declined":
        view._card("Request declined", "You can request a new session when the phone is ready.", start)
    elif state == "failed":
        view._card("Could not send sound", "Try again or check Diagnostics if the problem continues.", start, alert=True)
    elif state == "update":
        view._card("Update Pocket Input on the phone", "Install a newer Android version to start audio from Windows.")
    elif overview:
        view._row("play", "Computer sound", "Games, music, and browser tabs", start)
    else:
        view._card("Computer sound", coverage, start)
    if not overview and state in ("waiting_signal", "phone_not_playing") and not audio.get("default_missing") and audio.get("can_open_tab_audio"):
        view._row("play", "Sound from one browser tab",
                  "The browser did not open. Try again or use Sound for all apps." if audio.get("tab_open_failed") else "", tab)

def _availability(view, label):
    selected = view.settings.selected if view.settings else None
    if label == "Windows session locked":
        view._card(label, "Unlock Windows, then allow remote input to use the keyboard and pointer again.", alert=True)
    elif selected is None and not view.extra.get("configuration_error"):
        view._card("Connect your first phone", "Open Pocket Input on Android to control this computer and listen to its sound.",
                   ("Connect a phone…", "pair", {"accent": True}))
    elif label == "Connecting to phone":
        view._card(label, display_text(selected.name))
    elif selected is not None:
        view._card(view._format("Connection to {name} lost", name=display_text(selected.name)),
                   "Check Bluetooth and open Pocket Input on the phone.",
                   ("Reconnect", "reconnect", {"accent": True, "enabled": not view.snapshot.get("pairing_pending")}),
                   alert=True)

def overview(view, peer, connection, connected):
    if not connected:
        _availability(view, connection)
        return
    audio = view.snapshot.get("audio", {})
    view._route(peer, audio.get("state"))
    view._heading("Manage session")
    _audio_panel(view, audio, peer, overview=True)
    locked = view.snapshot.get("locked") or view.snapshot.get("state") in ("locked", "paused")
    view._row("pointer", "Paused" if locked else "Remote input", "Keyboard, pointer, and touchpad",
              ("Allow input", "unlock", {}) if locked else ("Pause input", "pause", {}))
    snip = view.snapshot.get("snip", {})
    state = snip.get("state")
    name = display_text(snip.get("peer") or peer)
    title, detail = {
        "requested": ("Area screenshot", "Select an area of the screen. Press Esc to cancel."),
        "selecting": ("Area screenshot", "Select an area of the screen. Press Esc to cancel."),
        "sending": (view._format("Sending screenshot to {name}…", name=name), ""),
        "complete": (view._format("Screenshot sent to {name}", name=name),
                     "On your phone, you can save, share, or recognize text in the screenshot."),
        "cancelled": ("Screenshot cancelled", "Select an area to send to the phone."),
        "failed": ("Could not send the screenshot", "Try again or check Diagnostics if the problem continues."),
        "update": ("Area screenshot", "Update Pocket Input on the phone to start a screenshot from this computer."),
    }.get(state, ("Area screenshot", "Select an area to send to the phone."))
    view._row("target", title, detail, ("Select area", "start_snip", {"enabled": bool(snip.get("can_start"))}))

def audio_page(view, peer, connection, connected):
    if not connected:
        _availability(view, connection)
        return
    audio = view.snapshot.get("audio", {})
    endpoint = display_text(audio.get("endpoint") or "")
    source = audio.get("source")
    names = {
        "endpoint": ("Default Windows output", endpoint or "Apps playing through the default output"),
        "tab": ("Sound from one browser tab", "The tab selected in the browser"),
    }
    title, detail = names.get(source, ("All Windows sound", "Games, music, and browser tabs"))
    view._heading("Source and receiver")
    view._row("monitor", title, detail)
    view._row("link", peer, "Phone speaker or headphones connected to the phone")
    view.section_gap()
    _audio_panel(view, audio, peer)
    if audio.get("state") != "no_output" and not audio.get("default_missing"):
        view._row("settings", "Output on this computer", "Choose an existing output or set up a virtual one.",
                  ("Set up output", "output_setup", {}))


def output_setup(view, *_):
    view._card("Choose the Windows output", "If a playback device is already available, select it as the default in Windows.",
               ("Windows sound settings", "sound_settings", {}))
    view._card("Use this PC without speakers", "VB-CABLE adds a virtual playback device for games and browsers. "
               "Windows will ask for administrator permission. Restart the PC after installation.",
               ("Open VB-CABLE setup", "install_output", {"accent": True, "enabled": not view.extra["setup_running"]}),
               ("VB-Audio website", "vb_site", {}))
    if view.extra.get("setup_message"):
        view._card(view.extra["setup_message"], "")
    view._card("Listen on the phone", "With VB-CABLE, choose CABLE Input under Output in Windows. "
               "Start a new sound session in Pocket Input and play the video or game. Connect your headphones to the phone.",
               ("Back to sound", "show_audio", {}))
    view._row("", "VB-CABLE · VB-Audio", "VB-CABLE is donationware. You can support its developer at vb-cable.com.")

def phones(view, _peer, connection, connected):
    if not view.settings or not view.settings.devices:
        if not view.extra.get("configuration_error"):
            view._card("Connect your first phone", "Pair a phone in Windows Bluetooth settings to continue.",
                       ("Connect a phone…", "pair", {"accent": True}))
        return
    pending = view.snapshot.get("pairing_pending")
    view._card("Phones", "Trust allows remote input when it is enabled. Sound permission is managed on the phone.",
               ("Connect a phone…", "pair", {"accent": True}))
    for device in view.settings.devices:
        actions = []
        if device != view.settings.selected:
            state = "Trusted phone"
            actions.append(("Select", "select_phone", {"enabled": not pending, "args": (device,),
                                                       "focus_key": ("select_phone", device.address)}))
        else:
            state = "Selected · connected" if connected else "Selected phone"
            if not connected and connection != "Windows session locked":
                actions.append(("Reconnect", "reconnect", {"enabled": not pending}))
        actions.append(("Remove trust…", "revoke", {"args": (device,), "focus_key": ("revoke", device.address)}))
        view._row("link", display_text(device.name), f"{view.t(state)} · {device.address}", *actions)

def settings(view, *_):
    row = view._row("settings", "Windows sign-in", "A configured agent opens in the tray when you sign in."
                    if view.extra["startup_available"] else "This setting is available in the Windows executable.")
    view.startup = tk.BooleanVar(row, value=view.extra["startup_enabled"])
    checkbox = ttk.Checkbutton(row, variable=view.startup, text=view.t("Start at sign-in"),
                               command=lambda: view.actions["startup"](view.startup.get()), style="Pocket.TCheckbutton")
    checkbox.grid(row=0, column=2, sticky="e", padx=(view.px(8), 0))
    if not view.extra["startup_available"]:
        checkbox.state(("disabled",))
    checkbox.bind("<FocusIn>", view._focus_visible)
    view.buttons["startup"] = checkbox
    if view.settings:
        row = view._row("pointer", "Text input", "Change how text typed on the phone appears in Windows.")
        methods = ("auto", "unicode", "clipboard")
        choice = ttk.Combobox(row, state="readonly", width=17,
                              values=(view.t("Auto"), view.t("Unicode"), view.t("Clipboard")))
        choice.current(methods.index(view.settings.inject_method))
        choice.grid(row=0, column=2, sticky="e", padx=(view.px(8), 0))
        choice.bind("<<ComboboxSelected>>", lambda _: view.actions["input_method"](methods[choice.current()]))
        choice.bind("<FocusIn>", view._focus_visible)
        view.buttons["input_method"] = choice
    if view.extra["has_configuration"]:
        view._row(None, "Configuration file", "", ("Open configuration", "configuration", {}))
    view._row("target", "Connection status", "", ("Diagnostics", "diagnostics", {}))

def diagnostics(view, _peer, connection, _connected):
    view._card("Connection status", f"{APP_NAME} {__version__} · {view.t(connection)}",
               ("Copy summary", "copy", {"accent": True}))
    buttons = (("Open log", "open_log", {}),) if view.extra["can_open_log"] else ()
    if view.extra["can_open_logs"]:
        buttons += (("Open log folder", "open_logs", {}),)
    view._card("Last event", view.extra["last_event"], *buttons)
    view._row(None, "Recent events", "", ("Open details", "recent_events", {}))
    if view.extra["updates_configured"]:
        busy = view.extra["update_busy"]
        update_actions = (
            ("Checking for updates…" if busy == "check" else "Check for updates", "check_update", {"enabled": not busy}),
        )
        if view.snapshot.get("update_available"):
            update_actions += (
                ("Preparing update…" if busy == "apply" else "Install update", "apply_update", {"enabled": not busy}),
            )
        view._row("settings", view.t("Update available") if view.snapshot.get("update_available") else APP_NAME,
                  "", *update_actions)
    else:
        view._row("settings", "Updates require a release key", "")

PAGE_RENDERERS = {
    "overview": overview, "audio": audio_page, "output_setup": output_setup,
    "phones": phones, "settings": settings, "diagnostics": diagnostics,
}
