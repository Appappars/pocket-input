"""Local window actions for one authenticated desktop connection."""

import itertools
import queue
import struct
import threading
import time
import webbrowser

from . import desktop_audio as sound
from .protocol import Error, ProtocolError

OFFER = 0x43
ACCEPT, REJECT, AUDIBLE, SILENT, SNIP_FAILED, OUTPUT_FAILED = range(3, 9)
PROMPTS = itertools.count(1)
RESTARTABLE = {"idle", "failed", "declined"}
SNIP_READY = {"idle", "complete", "cancelled", "failed"}


def unavailable(state="unavailable"):
    return {"audio": {"state": state, "can_start": False, "request_id": 0,
                      "can_open_tab_audio": False}, "snip": {"state": state, "can_start": False}}


class DesktopControls:
    def __init__(self, minor, permitted):
        self.minor = minor
        self.permitted = permitted
        self.lock = threading.RLock()
        self.closed = False
        self.input_allowed = True
        self.audio_state = "idle" if minor >= 9 else "update"
        self.snip_state = self.audio_state
        self.next_id = 32768
        self.source = self.endpoint = ""
        self.default_missing = False
        self.audio_id = self.snip_id = self.prompt_id = 0
        self.offer_until = self.snip_until = 0
        self.pending = queue.Queue(8)
        self.answer = None
        self.local_offer = False
        self.tab_requested = False
        self.tab_open_failed = False
        self.observed_snip = None
        self.tab = None
        self.first_signal = None

    def snapshot(self):
        with self.lock:
            return {"audio": {"state": self.audio_state, "request_id": self.prompt_id,
                              "default_missing": self.default_missing, "source": self.source, "endpoint": self.endpoint, "can_stop": bool(self.audio_id),
                              "can_start": self.minor >= 9 and self.audio_state in RESTARTABLE,
                              "tab_open_failed": self.tab_open_failed,
                              "can_open_tab_audio": self.tab is not None and self.audio_state in
                              ("waiting_signal", "no_output", "phone_not_playing")},
                    "snip": {"state": self.snip_state, "can_start": self.input_allowed and self.minor >= 9
                             and self.snip_state in SNIP_READY}}

    def command(self, action, *args):
        with self.lock:
            if self.closed or not self.permitted() or self.pending.full():
                return False
            view = self.snapshot()
            if action == "answer":
                allowed, token = args
                if self.audio_state != "request" or self.prompt_id != token or self.answer is not None:
                    return False
                self.answer = allowed
                return True
            if action == "start":
                if not view["audio"]["can_start"]:
                    return False
                self.audio_id = self.next_id
                self.next_id = 32768 + ((self.next_id + 1) % 32768)
                self.audio_state = "offered"
                self.offer_until = time.monotonic() + 55
            elif action == "snip":
                if not view["snip"]["can_start"]:
                    return False
                self.snip_id = self.next_id
                self.next_id = 32768 + ((self.next_id + 1) % 32768)
                self.snip_state = "requested"
                self.snip_until = time.monotonic() + 8
            elif action == "stop":
                if not self.audio_id:
                    return False
            elif action == "tab":
                if not view["audio"]["can_open_tab_audio"]:
                    return False
            else:
                return False
            self.pending.put_nowait((action, self.snip_id if action == "snip" else self.audio_id))
            return True

    def consent(self, cancelled, accept):
        with self.lock:
            self.prompt_id = next(PROMPTS)
            self.answer = True if self.local_offer else None
            if not self.local_offer:
                self.audio_state = "request"
            self.local_offer = False
        while not cancelled():
            with self.lock:
                decision = self.answer
            if decision is not None:
                break
            time.sleep(0.035)
        else:
            return
        if not decision or cancelled():
            return
        open_tab = accept()
        if open_tab is None:
            return
        with self.lock:
            self.tab = open_tab
            if self.audio_state == "request":
                self.audio_state = "waiting_signal"
        try:
            while not cancelled():
                with self.lock:
                    show = self.tab_requested
                    self.tab_requested = False
                if show:
                    try:
                        opened = webbrowser.open(open_tab())
                    except (RuntimeError, OSError, webbrowser.Error):
                        opened = False
                    with self.lock:
                        if self.tab is open_tab:
                            self.tab_open_failed = not opened
                time.sleep(0.05)
        finally:
            with self.lock:
                self.tab = None

    def reset_audio(self, state):
        self.audio_state = "update" if self.minor < 9 and state == "idle" else state
        self.audio_id = self.prompt_id = 0
        self.source = self.endpoint = ""
        self.default_missing = False
        self.first_signal = self.answer = self.tab = None
        self.local_offer = self.tab_requested = self.tab_open_failed = False

    def source_changed(self, source, endpoint, default_missing=False):
        with self.lock:
            if self.audio_id and not self.closed:
                self.source, self.endpoint = source, endpoint
                self.default_missing = default_missing

    def receive(self, service, data):
        if len(data) != 3:
            raise ProtocolError(Error.LENGTH, sound.CONTROL)
        action, ident = struct.unpack("<BH", data)
        if not ident or action > (OUTPUT_FAILED if self.minor >= 9 else sound.KEEP):
            raise ProtocolError(Error.TYPE, sound.CONTROL)
        with self.lock:
            if action == SNIP_FAILED:
                if ident == self.snip_id and self.snip_state == "requested":
                    self.snip_state = "failed"
                return
            if action == sound.START:
                if self.minor >= 9 and ident >= 32768:
                    raise ProtocolError(Error.TYPE, sound.CONTROL)
                if self.audio_id == ident:
                    return
                if self.audio_id or (service.worker and service.worker.is_alive()):
                    service._status(ident, sound.FAILED)
                    return
                self.audio_id = ident
                self.tab_requested = False
            elif ident != self.audio_id:
                return
            if action == ACCEPT:
                if self.audio_state != "offered" or time.monotonic() >= self.offer_until:
                    return
                self.local_offer = True
                self.tab_requested = False
                self.audio_state = "waiting_signal"
                service.receive(sound.CONTROL, struct.pack("<BH", sound.START, ident))
            elif action in (REJECT, OUTPUT_FAILED):
                service.close()
                self.reset_audio("declined" if action == REJECT else "failed")
            elif action in (AUDIBLE, SILENT):
                if self.audio_state in ("waiting_signal", "playing", "phone_not_playing"):
                    self.audio_state = "playing" if action == AUDIBLE else "waiting_signal"
                    self.first_signal = None
            else:
                if action == sound.STOP and self.audio_state == "offered":
                    self.reset_audio("idle")
                service.receive(sound.CONTROL, data)

    def observe(self, kind, data):
        ident = int.from_bytes(data[:2], "little")
        with self.lock:
            if ident != self.audio_id:
                return
            if kind == sound.STATUS:
                phase = data[2]
                if phase == sound.PLAYING:
                    self.audio_state = "waiting_signal"
                elif phase == sound.CHOOSE_TAB:
                    self.audio_state = "no_output"
                elif phase in (sound.STOPPED, sound.DECLINED, sound.FAILED, sound.NO_OUTPUT):
                    self.reset_audio({sound.STOPPED: "idle", sound.DECLINED: "declined"}.get(phase, "failed"))
            elif kind == sound.AUDIO and self.audio_state == "waiting_signal":
                if sound.has_audio_signal(data[4:]):
                    now = time.monotonic()
                    if self.first_signal is None:
                        self.first_signal = now
                    if self.minor >= 9 and now - self.first_signal > 3:
                        self.audio_state = "phone_not_playing"

    def pump(self, writer, audio):
        with self.lock:
            now = time.monotonic()
            if self.audio_state == "offered" and now >= self.offer_until:
                writer.send(OFFER, struct.pack("<BH", 2, self.audio_id))
                self.reset_audio("failed")
            if self.snip_state == "requested" and now >= self.snip_until:
                self.snip_state = "failed"
            while not self.pending.empty():
                action, ident = self.pending.get_nowait()
                if action == "snip":
                    if self.input_allowed and self.snip_state == "requested":
                        writer.send(OFFER, struct.pack("<BH", 3, ident))
                    continue
                if ident != self.audio_id:
                    continue
                if action == "start" and self.audio_state == "offered":
                    writer.send(OFFER, struct.pack("<BH", 1, ident))
                elif action == "stop":
                    if self.minor >= 9:
                        writer.send(OFFER, struct.pack("<BH", 2, ident))
                    if audio is not None:
                        audio.close()
                    self.reset_audio("idle")
                elif action == "tab":
                    self.tab_requested = True

    def set_input_allowed(self, allowed):
        with self.lock:
            self.input_allowed = allowed
            if not allowed and self.snip_state == "requested":
                self.snip_state = "cancelled"

    def snip_authorized(self, ident):
        with self.lock:
            if self.minor < 9:
                return True
            if self.snip_state == "requested":
                return ident == self.snip_id
            return ident < 32768

    def snip_progress(self, snip):
        with self.lock:
            if snip.active is not None:
                self.observed_snip = snip.active.identity
                self.snip_state = "sending" if snip.active.offset is not None else "selecting"
            elif self.observed_snip is not None and snip.last_result:
                identity, status = snip.last_result
                if identity == self.observed_snip:
                    self.snip_state = status.name.lower()
                    self.observed_snip = None

    def close(self):
        with self.lock:
            self.closed = True
            self.reset_audio("unavailable")
            self.snip_state = "unavailable"
