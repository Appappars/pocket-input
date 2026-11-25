"""Windows enrollment dialog for a phone that is already bonded over Bluetooth."""

import math

import qrcode
from qrcode.image.pil import PilImage

from . import __version__
from .bluetooth import paired_devices
from .config import ConfigError


def qr_image(payload):
    return qrcode.make(payload, box_size=8, border=4, image_factory=PilImage).get_image()


def show_pairing(dialog, controller, translate):
    from tkinter import StringVar, ttk
    from tkinter.font import nametofont

    from PIL import ImageTk

    padding = 16
    code_font = nametofont("TkFixedFont", root=dialog)
    min_width = max(370, code_font.measure("0" * 39) + 2 * padding + 20)
    panel = ttk.Frame(dialog, padding=padding)
    panel.grid(row=0, column=0, sticky="nsew")
    dialog.columnconfigure(0, weight=1)
    panel.columnconfigure(0, weight=1)
    dialog.minsize(min_width, 0)
    dialog.resizable(True, False)
    choices = []
    attempt = None
    image = None
    poll_id = None

    header = ttk.Frame(panel)
    header.grid(row=0, column=0, sticky="ew")
    header.columnconfigure(0, weight=1)
    ttk.Label(header, text=translate("Bluetooth phone")).grid(row=0, column=0, sticky="w")
    ttk.Label(header, text=f"v{__version__}", font="TkSmallCaptionFont").grid(
        row=0, column=1, sticky="e", padx=(12, 0),
    )
    phone = ttk.Combobox(panel, state="readonly", width=28)
    phone.grid(row=1, column=0, sticky="ew", pady=(4, 8))

    status = StringVar(master=dialog)
    status_label = ttk.Label(panel, textvariable=status, wraplength=min_width - 2 * padding, justify="left")
    status_label.grid(row=3, column=0, sticky="ew", pady=(8, 4))

    def wrap_status(event):
        width = max(1, event.width - 2 * padding)
        if int(status_label.cget("wraplength")) != width:
            status_label.configure(wraplength=width)

    panel.bind("<Configure>", wrap_status)
    qr = ttk.Label(panel, anchor="center")
    qr.grid(row=4, column=0, sticky="ew", pady=(4, 10))
    qr.grid_remove()
    code = StringVar(master=dialog)
    manual = ttk.Entry(panel, state="readonly", textvariable=code, justify="center", font=code_font)
    manual.grid(row=6, column=0, sticky="ew", pady=(4, 8))
    manual.grid_remove()
    ble_address = StringVar(master=dialog)

    actions = ttk.Frame(panel)
    actions.grid(row=2, column=0, sticky="ew", pady=(4, 0))

    def erase_code():
        nonlocal image
        qr.configure(image="")
        qr.grid_remove()
        manual.grid_remove()
        code.set("")
        image = None
        reveal.grid_remove()

    def update_actions():
        available = ["!disabled"] if phone.current() >= 0 else ["disabled"]
        draw.state(available)
        ble_toggle.state(available)

    def reset_advanced():
        ble_address.set("")
        advanced.grid_remove()
        ble_toggle.configure(text=translate("BLE settings"))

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
        if phone.get() != previous:
            reset_advanced()
        update_actions()
        status.set(translate(
            "Choose the phone you paired in Windows Bluetooth settings." if labels
            else "Pair the phone in Windows Bluetooth settings, then refresh the list."
        ))

    def poll():
        nonlocal poll_id
        poll_id = None
        state, remaining = controller.pairing_status(attempt)
        if state == "pending":
            minutes, seconds = divmod(math.ceil(remaining), 60)
            message = translate("In Pocket Input on your phone, scan this code. Time left {time}.").format(
                time=f"{minutes}:{seconds:02d}",
            )
            if status.get() != message:
                status.set(message)
            poll_id = dialog.after(250, poll)
            return
        erase_code()
        phone.state(["!disabled"])
        actions.grid()
        ble_toggle.grid()
        update_actions()
        close.configure(text=translate("Close"))
        focus = close if state == "paired" else draw if phone.current() >= 0 else phone
        focus.focus_set()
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
        actions.grid_remove()
        ble_toggle.grid_remove()
        advanced.grid_remove()
        reveal.grid()
        close.configure(text=translate("Cancel pairing"))
        reveal.focus_set()
        poll()

    def reveal_code():
        if attempt is not None and controller.pairing_status(attempt)[0] == "pending":
            code.set(attempt.manual_code)
            manual.grid()
            manual.focus_set()

    def cancel():
        dialog.destroy()

    def cancel_poll(event):
        if event.widget is dialog and poll_id is not None:
            dialog.after_cancel(poll_id)

    draw = ttk.Button(actions, text=translate("Show QR code"), command=show_code)
    draw.pack(side="left", padx=(0, 6))
    draw.state(["disabled"])
    ttk.Button(actions, text=translate("Refresh phones"), command=refresh).pack(side="left")
    reveal = ttk.Button(panel, text=translate("Show manual code"), command=reveal_code)
    reveal.grid(row=5, column=0, sticky="w")
    reveal.grid_remove()
    advanced = ttk.Frame(panel)
    advanced.grid(row=8, column=0, sticky="ew", pady=4)
    advanced.grid_remove()
    ttk.Label(advanced, text=translate("BLE address (optional)")).pack(anchor="w")
    ble_entry = ttk.Entry(advanced, textvariable=ble_address)
    ble_entry.pack(anchor="w", fill="x")

    def toggle_advanced():
        if advanced.winfo_manager():
            advanced.grid_remove()
            ble_toggle.configure(text=translate("BLE settings"))
        else:
            advanced.grid()
            ble_toggle.configure(text=translate("Hide BLE settings"))
            ble_entry.focus_set()

    ble_toggle = ttk.Button(panel, text=translate("BLE settings"), command=toggle_advanced)
    ble_toggle.grid(row=7, column=0, sticky="w", pady=(4, 0))
    ble_toggle.state(["disabled"])
    close = ttk.Button(panel, text=translate("Close"), command=cancel)
    close.grid(row=9, column=0, sticky="e", pady=(10, 0))

    def select_phone(_event):
        reset_advanced()
        update_actions()

    phone.bind("<<ComboboxSelected>>", select_phone)
    dialog.bind("<Destroy>", cancel_poll, add="+")
    dialog.bind("<Escape>", lambda _: cancel())
    dialog.protocol("WM_DELETE_WINDOW", cancel)
    try:
        refresh()
        (draw if phone.current() >= 0 else phone).focus_set()
        dialog.wait_window()
    finally:
        poll = None  # Release the recursive callback and its Tk objects on the owning thread.
        if attempt is not None:
            controller.cancel_pairing(attempt)
