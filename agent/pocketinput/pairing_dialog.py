"""Windows enrollment dialog for a phone that is already bonded over Bluetooth."""

import math

import qrcode
from qrcode.image.pil import PilImage

from .bluetooth import paired_devices
from .config import ConfigError


def qr_image(payload):
    return qrcode.make(payload, box_size=8, border=4, image_factory=PilImage).get_image()


def show_pairing(dialog, controller, translate):
    from tkinter import StringVar, ttk

    from PIL import ImageTk

    panel = ttk.Frame(dialog, padding=16)
    panel.grid(sticky="nsew")
    dialog.columnconfigure(0, weight=1)
    panel.columnconfigure(0, weight=1)
    dialog.minsize(370, 0)
    choices = []
    attempt = None
    image = None

    ttk.Label(panel, text=translate("Bluetooth phone")).grid(sticky="w")
    phone = ttk.Combobox(panel, state="readonly", width=42)
    phone.grid(sticky="ew", pady=(4, 8))

    status = StringVar(master=dialog)
    ttk.Label(panel, textvariable=status, wraplength=360, justify="left").grid(sticky="ew", pady=(8, 4))
    qr = ttk.Label(panel, anchor="center")
    qr.grid(sticky="ew", pady=4)
    qr.grid_remove()
    code = StringVar(master=dialog)
    manual = ttk.Entry(panel, state="readonly", textvariable=code, justify="center")
    manual.grid(sticky="ew", pady=(4, 8))
    manual.grid_remove()
    ble_address = StringVar(master=dialog)

    actions = ttk.Frame(panel)
    actions.grid(sticky="ew", pady=(6, 0))

    def erase_code():
        nonlocal image
        qr.configure(image="")
        qr.grid_remove()
        manual.grid_remove()
        code.set("")
        image = None
        reveal.state(["disabled"])

    def refresh():
        nonlocal choices
        previous = phone.get()
        try:
            choices = paired_devices()
        except OSError:
            status.set(translate("Could not read paired Bluetooth devices."))
            return
        labels = [f"{peer.name} ({peer.address})" for peer in choices]
        phone.configure(values=labels)
        if previous in labels:
            phone.current(labels.index(previous))
        elif len(labels) == 1:
            phone.current(0)
        else:
            phone.set("")
        draw.state(["!disabled"] if phone.current() >= 0 else ["disabled"])
        status.set(translate(
            "Choose the phone you paired in Windows Bluetooth settings." if labels
            else "Pair the phone in Windows Bluetooth settings, then refresh the list."
        ))

    def poll():
        state, remaining = controller.pairing_status(attempt)
        if state == "pending":
            minutes, seconds = divmod(math.ceil(remaining), 60)
            status.set(translate("In Pocket Input on your phone, scan this code. Time left {time}.").format(
                time=f"{minutes}:{seconds:02d}",
            ))
            dialog.after(250, poll)
            return
        erase_code()
        phone.state(["!disabled"])
        refresh_button.state(["!disabled"])
        draw.state(["!disabled"])
        ble_toggle.state(["!disabled"])
        status.set(translate({
            "paired": "Phone saved. You can close this window.",
            "expired": "The code expired. Show a new QR code to try again.",
            "cancelled": "Pairing was cancelled.",
            "failed": "Could not save the phone. Try pairing again.",
        }[state]))

    def show_code():
        nonlocal attempt, image
        selected = phone.current()
        if selected < 0:
            return
        try:
            attempt = controller.begin_pairing(choices[selected], ble_address.get().strip() or None)
            image = ImageTk.PhotoImage(qr_image(attempt.payload), master=dialog)
        except (ConfigError, OSError) as error:
            if attempt is not None:
                controller.cancel_pairing(attempt)
            status.set(translate(str(error)))
            return
        qr.configure(image=image)
        qr.grid()
        phone.state(["disabled"])
        draw.state(["disabled"])
        refresh_button.state(["disabled"])
        ble_toggle.state(["disabled"])
        advanced.grid_remove()
        reveal.state(["!disabled"])
        poll()

    def reveal_code():
        if attempt is not None and controller.pairing_status(attempt)[0] == "pending":
            code.set(attempt.manual_code)
            manual.grid()
            manual.focus_set()

    def cancel():
        if attempt is not None:
            controller.cancel_pairing(attempt)
        dialog.destroy()

    draw = ttk.Button(actions, text=translate("Show QR code"), command=show_code)
    draw.pack(side="left", padx=(0, 6))
    draw.state(["disabled"])
    refresh_button = ttk.Button(actions, text=translate("Refresh phones"), command=refresh)
    refresh_button.pack(side="left")
    ttk.Button(actions, text=translate("Close"), command=cancel).pack(side="right")
    reveal = ttk.Button(panel, text=translate("Show manual code"), command=reveal_code)
    reveal.grid(sticky="w", pady=(6, 0))
    reveal.state(["disabled"])
    advanced = ttk.Frame(panel)
    advanced.grid(sticky="ew", pady=4)
    advanced.grid_remove()
    ttk.Label(advanced, text=translate("BLE address (optional)")).pack(anchor="w")
    ttk.Entry(advanced, textvariable=ble_address).pack(anchor="w", fill="x")
    ble_toggle = ttk.Button(panel, text=translate("BLE settings"), command=advanced.grid)
    ble_toggle.grid(sticky="w", pady=(4, 0))

    phone.bind("<<ComboboxSelected>>", lambda _: draw.state(["!disabled"]))
    dialog.bind("<Escape>", lambda _: cancel())
    dialog.protocol("WM_DELETE_WINDOW", cancel)
    try:
        refresh()
        phone.focus_set()
        dialog.wait_window()
    finally:
        if attempt is not None:
            controller.cancel_pairing(attempt)
