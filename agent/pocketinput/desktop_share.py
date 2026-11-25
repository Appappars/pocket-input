"""Receive a clipboard item on one authenticated RFCOMM session."""

import logging
import struct
import threading
import time
from collections import deque
from dataclasses import dataclass, field
from enum import IntEnum
from io import BytesIO

from PIL import Image

BEGIN, CHUNK, CHECKPOINT, COMMIT, CANCEL, STATUS = range(0x30, 0x36)
TEXT, PNG = 1, 2
MAX_TEXT_BYTES = 64 * 1024
MAX_PNG_BYTES = 2 * 1024 * 1024
MAX_SIDE = 1600
MAX_FRAME_DATA = 240
TOTAL_SECONDS = 120
IDLE_SECONDS = 15
LOG = logging.getLogger(__name__)


class Result(IntEnum):
    READY = 1
    RECEIVED = 2
    COMPLETE = 3
    REJECTED = 4
    BUSY = 5
    CLIPBOARD_FAILED = 6


def _copy_text(value, cancelled):
    from .windows_snip_clipboard import copy_text

    return copy_text(value, cancelled)


def _copy_image(value, cancelled):
    from .windows_snip_clipboard import copy_shared_image

    return copy_shared_image(value, cancelled)


@dataclass
class _Transfer:
    identity: int
    format: int
    size: int
    started: float
    last_received: float
    data: bytearray = field(default_factory=bytearray)
    cancelled: threading.Event = field(default_factory=threading.Event)
    result: Result | None = None

    def expired(self, now):
        return now >= self.started + TOTAL_SECONDS or now >= self.last_received + IDLE_SECONDS


class DesktopShare:
    def __init__(self, permitted=lambda: True, *, clock=time.monotonic, copy_text=_copy_text, copy_image=_copy_image):
        self.permitted = permitted
        self.clock = clock
        self.copy_text = copy_text
        self.copy_image = copy_image
        self.active = None
        self.worker = None
        self.responses = deque(maxlen=8)

    def _respond(self, identity, position, result):
        self.responses.append((STATUS, struct.pack("<HIB", identity, position, result)))

    def _discard(self, result=None):
        if (job := self.active) is not None:
            job.cancelled.set()
            self.active = None
            if result is not None:
                self._respond(job.identity, len(job.data), result)

    def _authorised(self, job):
        return not job.cancelled.is_set() and not job.expired(self.clock()) and self.permitted()

    def _copy(self, job):
        cancelled = lambda: not self._authorised(job)
        try:
            if cancelled():
                job.result = Result.REJECTED
                return
            if job.format == TEXT:
                text = job.data.decode("utf-8")
                if not text or "\x00" in text:
                    raise ValueError("invalid clipboard text")
                copied = self.copy_text(text, cancelled)
            else:
                with Image.open(BytesIO(job.data), formats=("PNG",)) as source:
                    if max(source.size) > MAX_SIDE or getattr(source, "is_animated", False):
                        raise ValueError("invalid clipboard image dimensions")
                    image = source.convert("RGBA")
                try:
                    copied = self.copy_image(image, cancelled)
                finally:
                    image.close()
            job.result = Result.COMPLETE if copied else Result.CLIPBOARD_FAILED
        except (OSError, ValueError, Image.DecompressionBombError):
            job.result = Result.REJECTED
        except Exception as error:
            LOG.warning("desktop_share_clipboard_failed reason=%s", type(error).__name__)
            job.result = Result.CLIPBOARD_FAILED

    def _begin(self, identity, data):
        if len(data) != 7:
            self._respond(identity, 0, Result.REJECTED)
            return
        _, format_id, size = struct.unpack("<HBI", data)
        limit = {TEXT: MAX_TEXT_BYTES, PNG: MAX_PNG_BYTES}.get(format_id, 0)
        if not 0 < size <= limit or not self.permitted():
            self._respond(identity, 0, Result.REJECTED)
        elif self.active is not None or (self.worker is not None and self.worker.is_alive()):
            self._respond(identity, 0, Result.BUSY)
        else:
            now = self.clock()
            self.active = _Transfer(identity, format_id, size, now, now)
            self._respond(identity, 0, Result.READY)

    def receive(self, kind, data):
        if len(data) < 2 or not (identity := int.from_bytes(data[:2], "little")):
            return
        if kind == BEGIN:
            self._begin(identity, data)
            return
        job = self.active
        if job is None or job.identity != identity:
            return
        if kind == CANCEL and len(data) == 2:
            self._discard()
            return
        if self.worker is not None and self.worker.is_alive():
            return
        if job.result is not None:
            return
        if not self._authorised(job):
            self._discard(Result.REJECTED)
            return
        position = len(job.data)
        if kind in (CHUNK, CHECKPOINT):
            offset = int.from_bytes(data[2:6], "little")
            if offset != position:
                self._discard(Result.REJECTED)
            elif kind == CHUNK and 6 < len(data) <= min(MAX_FRAME_DATA, 6 + job.size - position):
                job.data.extend(data[6:])
                job.last_received = self.clock()
            elif kind == CHECKPOINT and len(data) == 6:
                self._respond(identity, position, Result.RECEIVED)
            else:
                self._discard(Result.REJECTED)
        elif kind == COMMIT:
            if len(data) != 2 or position != job.size:
                self._discard(Result.REJECTED)
            else:
                self.worker = threading.Thread(target=self._copy, args=(job,), name="desktop-share", daemon=True)
                self.worker.start()

    def poll(self):
        if (job := self.active) is not None:
            if job.result is not None:
                self._discard(job.result)
            elif not self._authorised(job):
                self._discard(Result.REJECTED)
        return self.responses.popleft() if self.responses else None

    def close(self):
        self._discard()
        self.responses.clear()
