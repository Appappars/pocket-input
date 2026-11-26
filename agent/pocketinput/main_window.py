from __future__ import annotations

import tkinter as tk
from tkinter import font, ttk

from PIL import ImageTk

from . import __version__
from .tray_status import APP_NAME, display_text
from .window_assets import icon_image
from .window_pages import PAGE_RENDERERS

PAGES = {
    "overview": ("Overview", "monitor"),
    "audio": ("Sound", "play"),
    "phones": ("Phones", "link"),
    "settings": ("Settings", "settings"),
    "diagnostics": ("Diagnostics", "target"),
}
LIVE_AUDIO = frozenset({"waiting_signal", "playing", "phone_not_playing"})
STOPPABLE_AUDIO = LIVE_AUDIO | {"offered"}

PAPER, INK, MUTED, LINE = "#F5F6F0", "#212923", "#4B584D", "#CDD5CA"
SIDE, SIDE_HOVER, SIDE_TEXT = "#222923", "#3C483D", "#F4F6EF"
PEACH, PEACH_HOVER = "#F2BD89", "#F7CEA4"
CARD, TILE, ALERT = "#FAFBF6", "#E6EBE0", "#F7EDDB"
ROUTE, ROUTE_INK, ROUTE_MUTED = "#27342D", "#F4F6EF", "#CAD8CA"
FOCUS = "#326A49"


def connection_status(snapshot, settings, windows_blocked):
    if windows_blocked:
        return "Windows session locked", False
    state = snapshot.get("state")
    if snapshot.get("peer") and state in ("active", "connected", "ready", "locked", "paused"):
        return "Phone connected", True
    if not settings or settings.selected is None:
        return "No phone selected", False
    if state in ("connecting", "handshake", "authenticated", "reconnecting"):
        return "Connecting to phone", False
    return "Disconnected", False


class MainWindow:
    def __init__(self, root, translate, actions):
        self.root = root
        self.t = translate
        self.actions = actions
        self.page = "overview"
        self.snapshot = {}
        self.settings = None
        self.extra = {}
        self.rendered = None
        self.images = {}
        self.buttons = {}
        self.nav = {}
        self.feedback = tk.StringVar(master=root)
        self.scale = root.winfo_fpixels("1i") / 96
        self._styles()
        self._layout()

    def px(self, value):
        return int(round(value * self.scale))

    def icon(self, key, size, color):
        cache_key = (key, size, color)
        if cache_key not in self.images:
            self.images[cache_key] = ImageTk.PhotoImage(icon_image(key, self.px(size), color), master=self.root)
        return self.images[cache_key]

    def _styles(self):
        scale = self.px
        regular = font.Font(root=self.root, family="Segoe UI", size=10)
        bold = font.Font(root=self.root, family="Segoe UI", size=11, weight="bold")
        section = font.Font(root=self.root, family="Segoe UI", size=14, weight="bold")
        title = font.Font(root=self.root, family="Segoe UI", size=25, weight="bold")
        small = font.Font(root=self.root, family="Segoe UI", size=9)
        self.fonts = (regular, bold, section, title, small)
        self.phone_font = font.Font(root=self.root, family="Segoe MDL2 Assets", size=43)
        style = ttk.Style(self.root)
        style.theme_use("clam")
        style.configure("Pocket.TButton", font=regular, relief="solid", borderwidth=scale(1), padding=(scale(13), scale(8)))
        style.configure("Pocket.TCheckbutton", font=regular, padding=(0, scale(4)), foreground=INK,
                        background=PAPER, focuscolor=FOCUS)
        style.map("Pocket.TCheckbutton", background=[("active", PAPER)], foreground=[("disabled", MUTED)])
        for variant, background, hover, border, foreground, focus_ink in (
            ("Plain", PAPER, TILE, "#ADB9AD", INK, FOCUS),
            ("Accent", PEACH, PEACH_HOVER, "#BA8B5F", INK, FOCUS),
            ("Navigation", SIDE, SIDE_HOVER, SIDE, SIDE_TEXT, PEACH),
            ("Selected", SIDE_HOVER, SIDE_HOVER, PEACH, SIDE_TEXT, PEACH),
        ):
            name = f"{variant}.Pocket.TButton"
            style.configure(name, background=background, foreground=foreground, bordercolor=border,
                            lightcolor=background, darkcolor=background, focuscolor=focus_ink)
            style.map(name, background=[("disabled", TILE), ("pressed", hover), ("active", hover)],
                      foreground=[("disabled", MUTED)], bordercolor=[("focus", focus_ink)])
        for variant in ("Navigation", "Selected"):
            style.configure(f"{variant}.Pocket.TButton", anchor="w", font=bold)

    def _layout(self):
        root, scale = self.root, self.px
        root.title(APP_NAME)
        root.configure(background=PAPER)
        brand_image = icon_image("brand", scale(32), SIDE, PEACH)
        self.window_icon = ImageTk.PhotoImage(brand_image, master=root)
        root.iconphoto(True, self.window_icon)
        width, height = root.winfo_screenwidth(), root.winfo_screenheight()
        root.geometry(f"{min(scale(1080), int(width * .96))}x{min(scale(610), int(height * .88))}")
        root.minsize(min(scale(740), int(width * .9)), min(scale(430), int(height * .8)))
        root.protocol("WM_DELETE_WINDOW", self.actions["hide"])
        root.columnconfigure(1, weight=1)
        root.rowconfigure(0, weight=1)

        left = tk.Frame(root, background=SIDE, padx=scale(13), pady=scale(18))
        left.grid(row=0, column=0, sticky="ns")
        left.columnconfigure(0, weight=1, minsize=scale(161))
        left.rowconfigure(4, weight=1)
        brand = self._label(left, APP_NAME, self.fonts[2], background=SIDE, foreground=SIDE_TEXT,
                            image=self.window_icon, compound="left", padx=scale(7))
        brand.grid(row=0, column=0, sticky="ew", pady=(scale(5), scale(21)))
        for key, row in zip(PAGES, (1, 2, 3, 5, 6)):
            label, symbol = PAGES[key]
            button = self._button(left, label, lambda page=key: self.navigate(page), style="Navigation",
                                  image=self.icon(symbol, 17, SIDE_TEXT), compound="left")
            button.grid(row=row, column=0, sticky="ew", pady=(0, scale(4)))
            self.nav[key] = button
        self._button(left, "Minimize to tray", self.actions["hide"], style="Navigation",
                     image=self.icon("down", 17, SIDE_TEXT), compound="left").grid(row=7, column=0, sticky="ew")
        tk.Frame(left, height=scale(1), background="#4C594D").grid(
            row=8, column=0, sticky="ew", pady=(scale(12), scale(10)))
        self._label(left, self.t("Agent version {version}").format(version=__version__), self.fonts[4],
                    background=SIDE, foreground=ROUTE_MUTED).grid(row=9, column=0, sticky="w", padx=scale(6))

        main = tk.Frame(root, background=PAPER, padx=scale(33), pady=scale(23))
        main.grid(row=0, column=1, sticky="nsew")
        main.columnconfigure(0, weight=1)
        main.rowconfigure(1, weight=1)
        header = tk.Frame(main, background=PAPER)
        header.grid(row=0, column=0, columnspan=2, sticky="ew", pady=(0, scale(16)))
        header.columnconfigure(0, weight=1)
        self.title = self._label(header, "", self.fonts[3])
        self.title.grid(row=0, column=0, sticky="w")
        self.badge = self._label(header, "", self.fonts[4], background=TILE, padx=scale(10), pady=scale(4))
        self.badge.grid(row=0, column=1, sticky="e", padx=(scale(10), 0))

        self.canvas = tk.Canvas(main, background=PAPER, highlightthickness=0, yscrollincrement=scale(20))
        self.scroll = ttk.Scrollbar(main, orient="vertical", command=self.canvas.yview)
        self.canvas.configure(yscrollcommand=self._scroll_changed)
        self.canvas.grid(row=1, column=0, sticky="nsew")
        self.scroll.grid(row=1, column=1, sticky="ns")
        self.scroll.grid_remove()
        self.content = tk.Frame(self.canvas, background=PAPER)
        self.content_window = self.canvas.create_window(0, 0, anchor="nw", window=self.content)
        self.canvas.bind("<Configure>", lambda event: self.canvas.itemconfigure(self.content_window, width=event.width))
        self.content.bind("<Configure>", lambda _event: self.canvas.configure(scrollregion=self.canvas.bbox("all")))
        root.bind("<MouseWheel>", self._wheel, add="+")
        self.footer = self._label(main, "", self.fonts[0], textvariable=self.feedback, foreground=MUTED)
        self.footer.grid(row=2, column=0, sticky="ew", pady=(scale(8), 0))
        self._wrap(self.footer, main, 66)
        self.footer.grid_remove()

    def _scroll_changed(self, start, end):
        self.scroll.set(start, end)
        visible = float(start) > 0 or float(end) < 1
        if visible != bool(self.scroll.winfo_manager()):
            if visible:
                self.scroll.grid()
            else:
                self.scroll.grid_remove()

    def _wheel(self, event):
        if str(event.widget).startswith(str(self.canvas)) and not isinstance(event.widget, tk.Text):
            self.canvas.yview_scroll(-int(event.delta / 120), "units")

    def _focus_visible(self, event):
        if self.canvas.yview() == (0, 1):
            return
        widget = event.widget
        top = widget.winfo_rooty() - self.canvas.winfo_rooty()
        height = self.canvas.winfo_height()
        if top < 0 or top + widget.winfo_height() > height:
            offset = widget.winfo_rooty() - self.content.winfo_rooty()
            self.canvas.yview_moveto(offset / max(1, self.content.winfo_height()))

    def _label(self, parent, text, face, *, background=PAPER, foreground=INK, **options):
        return tk.Label(parent, text=text, font=face, background=background, foreground=foreground,
                        anchor="w", justify="left", **options)

    def _button(self, parent, label, command, *, style="Plain", enabled=True, key=None, **options):
        button = ttk.Button(parent, text=self.t(label), command=command, style=f"{style}.Pocket.TButton", **options)

        def invoke(_event):
            button.invoke()
            return "break"

        button.bind("<Return>", invoke)
        if not enabled:
            button.state(("disabled",))
        if key is not None:
            self.buttons[key] = button
            button.bind("<FocusIn>", self._focus_visible)
        return button

    def _action_button(self, parent, label, key, *, accent=False, enabled=True, args=(), focus_key=None):
        return self._button(parent, label, lambda: self.actions[key](*args), key=focus_key or key,
                            style="Accent" if accent else "Plain", enabled=enabled)

    def _wrap(self, label, parent, margin=0):
        def resize(event):
            length = max(self.px(80), event.width - self.px(margin))
            if label.tk.getint(label.cget("wraplength")) != length:
                label.configure(wraplength=length)

        parent.bind("<Configure>", resize, add="+")

    def _heading(self, title):
        label = self._label(self.content, self.t(title), self.fonts[2])
        label.pack(fill="x", pady=(self.px(11), self.px(6)))

    def _text_block(self, parent, title, detail, background, heading=False):
        if title:
            header = self._label(parent, self.t(title), self.fonts[2 if heading else 1], background=background)
            header.pack(fill="x")
            self._wrap(header, parent)
        if detail:
            text = self._label(parent, self.t(detail), self.fonts[0], background=background, foreground=MUTED)
            text.pack(fill="x", pady=(self.px(2), 0))
            self._wrap(text, parent)

    def _row(self, symbol, title, detail, *buttons):
        padded = self.px
        row = tk.Frame(self.content, background=PAPER, pady=padded(12))
        row.pack(fill="x")
        row.columnconfigure(1, weight=1)
        if symbol:
            badge = tk.Frame(row, background=TILE, padx=padded(8), pady=padded(7))
            self._label(badge, "", self.fonts[0], background=TILE, image=self.icon(symbol, 18, INK)).pack()
            badge.grid(row=0, column=0, sticky="n", padx=(0, padded(12)))
        block = tk.Frame(row, background=PAPER, width=padded(90))
        block.grid(row=0, column=1, sticky="ew")
        self._text_block(block, title, detail, PAPER)
        for index, (label, key, options) in enumerate(buttons, start=2):
            button = self._action_button(row, label, key, **options)
            button.grid(row=0, column=index, padx=(padded(8), 0), sticky="e")
        tk.Frame(self.content, background=LINE, height=padded(1)).pack(fill="x")
        return row

    def _card(self, title, detail, *buttons, alert=False):
        color = ALERT if alert else CARD
        frame = tk.Frame(self.content, background=color, highlightthickness=self.px(1), highlightbackground=LINE,
                         padx=self.px(17), pady=self.px(15))
        frame.pack(fill="x", pady=(0, self.px(9)))
        self._text_block(frame, title, detail, color, heading=True)
        if buttons:
            actions = tk.Frame(frame, background=color)
            actions.pack(fill="x", pady=(self.px(12), 0))
            for label, key, options in buttons:
                self._action_button(actions, label, key, **options).pack(side="left", padx=(0, self.px(8)))
        return frame

    def _format(self, value, **options):
        return self.t(value).format(**options)

    def _route(self, peer, sound):
        section = tk.Frame(self.content, background=ROUTE)
        section.pack(fill="x", pady=(0, self.px(6)))
        layout = tk.Frame(section, background=ROUTE, padx=self.px(14), pady=self.px(15))
        layout.pack(fill="x")
        for column in (0, 2):
            layout.columnconfigure(column, weight=2, uniform="device")
        layout.columnconfigure(1, weight=1)
        for name, system, column in (
            (self.t("This computer"), "Windows", 0),
            (peer, "Android", 2),
        ):
            node = tk.Frame(layout, background=ROUTE)
            node.grid(row=0, column=column, sticky="ew")
            graphic = tk.Frame(node, background=ROUTE, height=self.px(70))
            graphic.pack(fill="x")
            if column == 0:
                symbol = self._label(graphic, "", self.fonts[0], background=ROUTE,
                                     image=self.icon("monitor", 70, ROUTE_MUTED))
            else:
                symbol = self._label(graphic, "\uE8EA", self.phone_font, background=ROUTE, foreground=PEACH)
            symbol.place(relx=.5, rely=.5, anchor="center")
            name_label = self._label(node, name, self.fonts[1], background=ROUTE, foreground=ROUTE_INK)
            name_label.configure(anchor="center", justify="center")
            name_label.pack(fill="x", pady=(self.px(3), 0))
            self._wrap(name_label, node)
            self._label(node, system, self.fonts[4], background=ROUTE, foreground=ROUTE_MUTED).pack()
        direction = tk.Frame(layout, background=ROUTE)
        direction.grid(row=0, column=1, sticky="ew")
        for column in (0, 2):
            direction.columnconfigure(column, weight=1, uniform="link")
            tk.Frame(direction, height=self.px(1), background="#718276").grid(row=0, column=column, sticky="ew")
        arrow = "→" if sound in LIVE_AUDIO else "↔"
        self._label(direction, arrow, self.fonts[2], background=ROUTE, foreground=ROUTE_MUTED,
                    padx=self.px(8)).grid(row=0, column=1)
        tk.Frame(section, background="#59675D", height=self.px(1)).pack(fill="x")
        footer = tk.Frame(section, background=ROUTE, padx=self.px(12), pady=self.px(6))
        footer.pack(fill="x")
        routing = {
            "request": "Sound request", "offered": "Waiting for the phone", "waiting_signal": "Waiting for sound",
            "playing": "Sending sound", "phone_not_playing": "The phone hasn’t started playback",
            "no_output": "Choose a sound source",
        }.get(sound, "Sound is off")
        self._label(footer, self.t("Connected over Bluetooth"), self.fonts[4], background=ROUTE,
                    foreground=ROUTE_INK).pack(side="left")
        self._label(footer, self.t(routing), self.fonts[4], background=ROUTE,
                    foreground=ROUTE_INK).pack(side="right")

    def section_gap(self):
        tk.Frame(self.content, height=self.px(12), background=PAPER).pack(fill="x")

    def navigate(self, page):
        if page == self.page and self.rendered is not None:
            return
        self.page = page
        self.feedback.set("")
        self.footer.grid_remove()
        self.canvas.yview_moveto(0)
        if self.extra:
            self.rendered = None
            self.refresh(self.snapshot, self.settings, self.extra)

    def message(self, text):
        self.feedback.set(self.t(text))
        self.footer.grid()

    def refresh(self, snapshot, settings, extra):
        self.snapshot, self.settings, self.extra = snapshot, settings, extra
        connection, connected = connection_status(snapshot, settings, extra.get("windows_blocked"))
        peer = display_text(snapshot.get("peer") or (settings.selected.name if settings and settings.selected else ""))
        signature = (self.page, connection, peer, snapshot.get("state"), snapshot.get("locked"), snapshot.get("pairing_pending"), settings,
                     extra.get("configuration_error"))
        if self.page in ("overview", "audio"):
            signature += (snapshot.get("audio"), snapshot.get("snip") if self.page == "overview" else None)
        elif self.page == "settings":
            signature += (extra["startup_enabled"], extra["has_configuration"])
        elif self.page == "output_setup":
            signature += (extra["setup_running"], extra["setup_message"])
        elif self.page == "diagnostics":
            signature += (extra["last_event"], extra["can_open_log"], extra["can_open_logs"],
                          extra["updates_configured"], extra["update_busy"], snapshot.get("update_available"))
        if signature == self.rendered:
            return
        self.rendered = signature
        focus = self.root.focus_get()
        focus_key = next((key for key, button in self.buttons.items() if button == focus), None)
        self.buttons.clear()
        for widget in self.content.winfo_children():
            widget.destroy()
        nav_page = "audio" if self.page == "output_setup" else self.page
        for key, button in self.nav.items():
            button.configure(style=f"{'Selected' if key == nav_page else 'Navigation'}.Pocket.TButton")
        self.title.configure(text=self.t("Sound for all apps" if self.page == "output_setup" else PAGES[self.page][0]))
        self.badge.configure(text=self.t(connection), background="#DAE7D9" if connected else TILE)
        if extra.get("configuration_error"):
            self._card(self._format("Configuration error: {error}", error=extra["configuration_error"]), "", alert=True)
        PAGE_RENDERERS[self.page](self, peer, connection, connected)
        if focus_key:
            preferred = self.buttons.get(focus_key)
            if preferred is not None and not preferred.instate(("disabled",)):
                preferred.focus_set()
            else:
                self.nav[nav_page].focus_set()
