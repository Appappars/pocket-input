"""User-initiated live playback of Windows playback audio on a paired phone."""

import array
import logging
import queue
import struct
import threading
import time

CONTROL, STATUS, AUDIO = 0x40, 0x41, 0x42
START, KEEP, STOP = 1, 2, 0
WAITING, PLAYING, STOPPED, NO_OUTPUT, DECLINED, FAILED, CHOOSE_TAB = range(1, 8)
SAMPLES = 160
RATE = 16000
LEASE_SECONDS = 7


class NoRenderEndpoint(Exception):
    pass


class MonoEncoder:
    def __init__(self, channels, rate):
        import audioop
        self.codec = audioop
        self.channels = channels
        self.rate = rate
        self.state = None
        self.buffer = bytearray()

    def packets(self, raw):
        if self.channels == 2:
            mono = self.codec.tomono(raw, 2, 0.5, 0.5)
        elif self.channels > 2:
            samples = array.array("h", raw)
            mono = array.array("h", (sum(samples[i:i + self.channels]) // self.channels
                                    for i in range(0, len(samples), self.channels))).tobytes()
        else:
            mono = raw
        pcm, self.state = self.codec.ratecv(mono, 2, 1, self.rate, RATE, self.state)
        self.buffer.extend(self.codec.lin2ulaw(pcm, 2))
        while len(self.buffer) >= SAMPLES:
            yield bytes(self.buffer[:SAMPLES])
            del self.buffer[:SAMPLES]


def capture_endpoint(emit, cancelled, ready):
    import pyaudiowpatch as pa
    with pa.PyAudio() as sound:
        try:
            device = sound.get_default_wasapi_loopback()
        except (OSError, LookupError, RuntimeError) as error:
            raise NoRenderEndpoint from error
        if not device or not device.get("isLoopbackDevice"):
            raise NoRenderEndpoint
        channels = int(device["maxInputChannels"])
        rate = int(device["defaultSampleRate"])
        if not 1 <= channels <= 32 or not 8000 <= rate <= 384000:
            raise NoRenderEndpoint
        encoder = MonoEncoder(channels, rate)

        def callback(data, count, timing, flags):
            if cancelled():
                return None, pa.paComplete
            for packet in encoder.packets(data):
                emit(packet)
            return None, pa.paContinue

        with sound.open(format=pa.paInt16, channels=channels, rate=rate, input=True,
                        input_device_index=device["index"], frames_per_buffer=max(1, rate // 50),
                        stream_callback=callback) as stream:
            ready()
            while stream.is_active() and not cancelled():
                time.sleep(0.03)


def capture_windows_mix(emit_pcm, cancelled, ready):
    from .windows_audio_mix import capture_mix
    capture_mix(emit_pcm, cancelled, ready)


def capture_output(emit, cancelled, ready, mix=capture_windows_mix, endpoint=capture_endpoint):
    encoder = MonoEncoder(2, 44100)
    opened = False

    def on_pcm(block):
        for packet in encoder.packets(block):
            emit(packet)

    def on_open():
        nonlocal opened
        opened = True
        ready()

    try:
        mix(on_pcm, cancelled, on_open)
    except (OSError, AttributeError, ImportError):
        if opened:
            raise
        if not cancelled():
            endpoint(emit, cancelled, ready)


def audio_consent(cancelled, accepted):
    """Keep the local Stop button visible for the lifetime of the stream."""
    import tkinter as tk
    from .windows_snip import UI_LANGUAGE
    ru = UI_LANGUAGE() & 0x3ff == 0x19
    root = tk.Tk()
    try:
        root.title("Pocket Input")
        root.resizable(False, False)
        root.attributes("-topmost", True)
        label = tk.Label(root, padx=20, pady=12, wraplength=350, justify="left",
                         text=("Передавать звук компьютера на подключённый телефон?" if ru else
                               "Play this computer’s audio on the connected phone?"))
        label.pack()
        controls = tk.Frame(root)
        controls.pack(pady=(0, 12))
        cancel = tk.Button(controls, text="Отмена" if ru else "Cancel", command=root.quit)
        cancel.pack(side="right", padx=5)
        def start():
            if cancelled():
                root.quit()
                return
            allow.destroy()
            cancel.configure(text="Остановить" if ru else "Stop")
            choose_tab = accepted()
            if choose_tab is None:
                root.quit()
                return
            root.attributes("-topmost", False)
            label.configure(text=("Если видео играет без звука на телефоне, выберите его вкладку в Chrome или Edge."
                                  if ru else "If the video is silent on your phone, choose its tab in Chrome or Edge."))
            def open_browser(browser=None):
                import subprocess
                import webbrowser
                try:
                    url = choose_tab()
                    if browser is not None:
                        subprocess.Popen([str(browser), url])
                    elif not webbrowser.open(url):
                        raise OSError()
                except (OSError, RuntimeError):
                    label.configure(text=("Не удалось открыть браузер. Попробуйте ещё раз." if ru else
                                          "Could not open the browser. Try again."))
            from pathlib import Path
            import os
            picker = tk.Menubutton(controls, text="Выбрать вкладку браузера" if ru else "Choose browser tab",
                                   relief="raised", indicatoron=True, takefocus=True)
            menu = tk.Menu(picker, tearoff=False)
            menu.add_command(label="Браузер по умолчанию" if ru else "Default browser", command=open_browser)
            for name, relative in (("Google Chrome", "Google/Chrome/Application/chrome.exe"),
                                   ("Microsoft Edge", "Microsoft/Edge/Application/msedge.exe")):
                for folder in ("LOCALAPPDATA", "ProgramFiles", "ProgramFiles(x86)"):
                    base = os.environ.get(folder)
                    if base and (path := Path(base) / relative).is_file():
                        menu.add_command(label=name, command=lambda path=path: open_browser(path))
                        break
            picker.configure(menu=menu)
            picker.pack(side="left", padx=5)
        allow = tk.Button(controls, text="Разрешить" if ru else "Allow", command=start)
        allow.pack(side="left", padx=5)
        root.protocol("WM_DELETE_WINDOW", root.quit)
        root.bind("<Escape>", lambda _event: root.quit())
        def poll():
            if cancelled():
                root.quit()
            else:
                root.after(100, poll)
        poll()
        if not cancelled():
            root.mainloop()
    finally:
        root.destroy()
        # Drop recursive callback cells while Tcl still belongs to this thread.
        poll = start = None


class DesktopAudio:
    def __init__(self, permitted, consent=audio_consent, capture=capture_output, clock=time.monotonic, quiet=lambda: True):
        self.permitted = permitted
        self.consent = consent
        self.capture = capture
        self.clock = clock
        self.quiet = quiet
        self.consent_lock = threading.Lock()
        self.awaiting_local = threading.Event()
        self.stop = threading.Event()
        self.worker = None
        self.identity = 0
        self.deadline = 0
        self.status = queue.Queue(maxsize=8)
        self.audio = queue.Queue(maxsize=12)

    def receive(self, kind, data):
        from .protocol import Error, ProtocolError
        if kind != CONTROL or len(data) != 3:
            raise ProtocolError(Error.LENGTH, kind)
        action, identity = struct.unpack("<BH", data)
        if action not in (START, KEEP, STOP) or not identity:
            raise ProtocolError(Error.TYPE, kind)
        if action == START:
            if self.worker is not None and self.worker.is_alive():
                self._status(identity, FAILED)
                return
            self.awaiting_local.set()
            self.audio = queue.Queue(maxsize=12)
            self.identity = identity
            self.stop = threading.Event()
            self.deadline = self.clock() + LEASE_SECONDS
            self.worker = threading.Thread(target=self._run, args=(identity,), daemon=True, name="PC audio permission")
            self.worker.start()
        elif identity == self.identity:
            if action == STOP:
                self.stop.set()
            elif not self.stop.is_set() and self.clock() < self.deadline:
                self.deadline = self.clock() + LEASE_SECONDS

    def cancel_pending_consent(self):
        with self.consent_lock:
            if self.awaiting_local.is_set():
                self.stop.set()
                return True
            return False

    def _status(self, identity, value):
        try:
            self.status.put_nowait((STATUS, struct.pack("<HB", identity, value)))
        except queue.Full:
            self.stop.set()

    def _run(self, identity):
        stop = self.stop
        packets = self.audio
        sequence = 0
        source_lock = threading.Lock()
        tab_selected = threading.Event()
        tab = None
        source = None
        outcome = DECLINED
        consent_until = self.clock() + 60
        def cancelled():
            return (stop.is_set() or self.clock() >= self.deadline or
                    (source is None and self.clock() >= consent_until) or not self.permitted())
        def emit(block):
            nonlocal sequence
            packet = AUDIO, struct.pack("<HH", identity, sequence) + block
            sequence = (sequence + 1) & 65535
            if stop.is_set():
                return
            if packets.full():
                try:
                    packets.get_nowait()
                except queue.Empty:
                    pass
            packets.put_nowait(packet)
        def emit_system(block):
            with source_lock:
                if not tab_selected.is_set():
                    emit(block)

        def stream():
            try:
                self.capture(emit_system, lambda: cancelled() or tab_selected.is_set(),
                             lambda: self._status(identity, PLAYING))
            except (NoRenderEndpoint, OSError) as error:
                logging.getLogger(__name__).info("Windows audio source unavailable (%s)", type(error).__name__)
            except Exception as error:
                logging.getLogger(__name__).warning("Windows audio source failed (%s)", type(error).__name__)
            with source_lock:
                if not cancelled() and not tab_selected.is_set():
                    self._status(identity, CHOOSE_TAB)

        def open_tab():
            nonlocal tab
            from .tab_audio import TabAudio
            if cancelled():
                raise RuntimeError("Audio session ended")
            if tab is not None:
                tab.close()
            encoder = MonoEncoder(1, RATE)
            def emit_tab(pcm):
                with source_lock:
                    if cancelled():
                        return
                    if not tab_selected.is_set():
                        tab_selected.set()
                        while not packets.empty():
                            try:
                                packets.get_nowait()
                            except queue.Empty:
                                break
                        self._status(identity, PLAYING)
                    for block in encoder.packets(pcm):
                        emit(block)
            tab = TabAudio(emit_tab, cancelled)
            return tab.open()

        def accept():
            nonlocal source, outcome
            with self.consent_lock:
                if source is None and not cancelled():
                    outcome = STOPPED
                    self.awaiting_local.clear()
                    source = threading.Thread(target=stream, daemon=True, name="WASAPI loopback")
                    source.start()
                    return open_tab
        self._status(identity, WAITING)
        try:
            if not cancelled() and self.quiet():
                self.consent(cancelled, accept)
        except Exception:
            outcome = FAILED
        finally:
            stop.set()
            self.awaiting_local.clear()
            if tab is not None:
                tab.close()
            if source is not None:
                source.join(timeout=0.7)
            self._status(identity, outcome)

    def poll(self):
        try:
            return self.status.get_nowait()
        except queue.Empty:
            pass
        if self.stop.is_set() or self.clock() >= self.deadline:
            return None
        try:
            return self.audio.get_nowait()
        except queue.Empty:
            return None

    def close(self):
        self.stop.set()
