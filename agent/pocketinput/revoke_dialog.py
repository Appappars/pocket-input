def confirm_revoke(dialog, device_name, translate):
    from tkinter import ttk

    accepted = False

    def revoke():
        nonlocal accepted
        accepted = True
        dialog.destroy()

    panel = ttk.Frame(dialog, padding=16)
    panel.pack(fill="both", expand=True)
    ttk.Label(panel, text=translate("Remove trust for {name}?").format(name=device_name),
              wraplength=360, justify="left").pack(anchor="w")
    ttk.Label(panel, text=translate("To use this phone again, pair it with a new QR code."),
              wraplength=360, justify="left").pack(anchor="w", pady=(8, 16))
    buttons = ttk.Frame(panel)
    buttons.pack(anchor="e")
    cancel = ttk.Button(buttons, text=translate("Cancel"), command=dialog.destroy)
    cancel.pack(side="left", padx=(0, 8))
    ttk.Button(buttons, text=translate("Remove trust"), command=revoke).pack(side="left")
    dialog.bind("<Escape>", lambda _event: dialog.destroy())
    cancel.focus_set()
    dialog.wait_window()
    return accepted
