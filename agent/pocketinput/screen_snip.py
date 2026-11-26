"""A bounded image transfer owned by one authenticated connection."""

import logging
import struct
import threading
import time
from dataclasses import dataclass, field
from enum import IntEnum
from io import BytesIO
from math import sqrt

from PIL import Image

from .protocol import SNIP_CHUNK_BYTES, Kind

MAX_BYTES = 2 * 1024 * 1024
MAX_SIDE = 4096
MAX_PIXELS = 8_000_000
SELECT_SECONDS = 45
TOTAL_SECONDS = 90
CHUNKS_PER_BATCH = 16
LOG = logging.getLogger(__name__)


class SnipStatus(IntEnum):
    CANCELLED = 0
    FAILED = 1
    BUSY = 2
    COMPLETE = 3


def fit_size(width, height, *, max_side=MAX_SIDE, max_pixels=MAX_PIXELS):
    scale = min(1, max_side / max(width, height), sqrt(max_pixels / (width * height)))
    return max(1, int(width * scale)), max(1, int(height * scale))


def encode_png(image, cancelled):
    image = image.convert("RGB")
    size = fit_size(*image.size)
    if size != image.size:
        image = image.resize(size, Image.Resampling.LANCZOS)
    image.info.clear()
    while not cancelled():
        with BytesIO() as output:
            image.save(output, "PNG", compress_level=3)
            if output.tell() <= MAX_BYTES:
                return output.getvalue()
            scale = min(0.85, 0.95 * sqrt(MAX_BYTES / output.tell()))
        size = tuple(max(1, int(edge * scale)) for edge in image.size)
        image = image.resize(size, Image.Resampling.LANCZOS)
    return None


@dataclass
class _Selection:
    identity: int
    started: float
    stop: threading.Event = field(default_factory=threading.Event)
    finished: threading.Event = field(default_factory=threading.Event)
    image: bytes | None = None
    status: SnipStatus = SnipStatus.CANCELLED
    offset: int | None = None


class SnipTransfer:
    def __init__(self, select, monitors, permitted, *, prepare=lambda: True):
        self.select = select
        self.monitors = monitors
        self.permitted = permitted
        self.prepare = prepare
        self.active = None
        self.last_result = None
        self.worker = None

    @property
    def selecting(self):
        job, worker = self.active, self.worker
        return (job is not None and not job.finished.is_set()) or (worker is not None and worker.is_alive())

    @property
    def sending(self):
        job = self.active
        return job is not None and job.offset is not None and job.offset < len(job.image)

    def _capture(self, selection):
        def cancelled():
            return (selection.stop.is_set() or time.monotonic() - selection.started >= SELECT_SECONDS
                    or not self.permitted())

        try:
            if not cancelled() and (image := self.select(self.monitors, cancelled)) is not None:
                selection.image = encode_png(image, cancelled)
        except Exception as error:
            LOG.warning("screen_snip_failed reason=%s", type(error).__name__)
            selection.status = SnipStatus.FAILED
        finally:
            selection.finished.set()

    def request(self, writer, identity, *, active):
        if not active or not self.permitted():
            writer.send(Kind.SNIP_STATUS, struct.pack("<HB", identity, SnipStatus.FAILED))
        elif self.active is not None or (self.worker is not None and self.worker.is_alive()):
            writer.send(Kind.SNIP_STATUS, struct.pack("<HB", identity, SnipStatus.BUSY))
        else:
            self.active = _Selection(identity, time.monotonic())
            self.worker = None
            self._start_selection()

    def _start_selection(self):
        if self.worker is None and self.prepare():
            self.worker = threading.Thread(target=self._capture, args=(self.active,), name="screen-snip", daemon=True)
            self.worker.start()

    def cancel(self, identity):
        if self.active is not None and identity == self.active.identity:
            self.active.stop.set()

    def close(self):
        if self.active is not None:
            self.active.stop.set()
            self.active = None

    def _finish(self, writer, status):
        identity = self.active.identity
        self.last_result = (identity, status)
        self.close()
        writer.send(Kind.SNIP_STATUS, struct.pack("<HB", identity, status))

    def pump(self, writer, now):
        selection = self.active
        if selection is None:
            return
        elapsed = now - selection.started
        if selection.stop.is_set() or elapsed >= TOTAL_SECONDS or not self.permitted():
            self._finish(writer, SnipStatus.CANCELLED)
            return
        if not selection.finished.is_set():
            if elapsed >= SELECT_SECONDS:
                self._finish(writer, SnipStatus.CANCELLED)
            else:
                self._start_selection()
            return
        image, offset = selection.image, selection.offset
        if image is None:
            self._finish(writer, selection.status)
        elif offset is None:
            writer.send(Kind.SNIP_BEGIN, struct.pack("<HI", selection.identity, len(image)))
            selection.offset = 0
        elif offset == len(image):
            self._finish(writer, SnipStatus.COMPLETE)
        else:
            end = min(len(image), offset + CHUNKS_PER_BATCH * SNIP_CHUNK_BYTES)
            identity = struct.pack("<H", selection.identity)
            writer.send_batch(Kind.SNIP_CHUNK, (identity + image[index:index + SNIP_CHUNK_BYTES]
                                                for index in range(offset, end, SNIP_CHUNK_BYTES)))
            selection.offset = end
