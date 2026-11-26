"""Framing and authentication for the Pocket Input Bluetooth link."""

import hashlib
import hmac
import secrets
import struct
import time
from collections import OrderedDict
from dataclasses import dataclass
from enum import IntEnum

MAJOR, MINOR = 1, 9
DESKTOP_TYPES = range(0x30, 0x44)
SNIP_MINOR = 7
SNIP_CHUNK_BYTES = 238
PRACTICE_MODE = 5
AUTH_MAGIC = 0xA5
CAP_INPUT, CAP_TEXT, CAP_POINTER, CAP_STATUS = 1, 2, 4, 8
CAP_POINTER_FEEDBACK = 0x10
CAP_POINTER_LIVE = 0x20
CAP_POINTER_SPATIAL = 0x40
CAP_POINTER_OPTICAL = 0x80


class Kind(IntEnum):
    NOOP = 0x00
    MOVE = 0x01
    MOVE16 = 0x02
    BUTTON = 0x03
    WHEEL = 0x04
    KEY = 0x05
    TEXT = 0x06
    ABS = 0x07
    MODS = 0x08
    CAL_BEGIN = 0x10
    CAL_CORNER = 0x11
    CAL_END = 0x12
    RECENTER = 0x13
    CAL_RESTORE = 0x14
    HELLO = 0x16
    HEARTBEAT = 0x20
    ANCHOR = 0x21
    ERROR = 0x22
    ACK = 0x23
    GEOMETRY = 0x24
    STATUS = 0x25
    POINTER_STATUS = 0x26
    DISPLAY_ORIGIN = 0x27
    DISPLAY_LAYOUT = 0x28
    SNIP_REQUEST = 0x29
    SNIP_CANCEL = 0x2A
    SNIP_STATUS = 0x2B
    SNIP_BEGIN = 0x2C
    SNIP_CHUNK = 0x2D


class PointerState(IntEnum):
    NEEDS_CALIBRATION = 0
    CALIBRATING = 1
    READY = 2
    MOVEMENT_APPLIED = 3
    OPTICAL_EXPIRED = 4


class Error(IntEnum):
    VERSION = 1
    LENGTH = 2
    TYPE = 3
    AUTH = 4
    INJECT = 5
    BUSY = 6


LENGTHS = dict(zip(Kind, (2, 2, 4, 4, 2, 3, 6, 6, 2, 2, 5, 3, 5, 2, 3, 3, 6, 2, 3, 6, 2, 2, 6, 6,
                          2, 2, 3, 6, 0), strict=True))
MOTION = {Kind.MOVE, Kind.MOVE16, Kind.ABS}
RELIABLE = {Kind.BUTTON, Kind.KEY, Kind.TEXT, Kind.MODS, Kind.CAL_BEGIN,
            Kind.CAL_CORNER, Kind.CAL_END, Kind.RECENTER, Kind.CAL_RESTORE}
POINTER = {Kind.ABS, Kind.CAL_BEGIN, Kind.CAL_CORNER, Kind.CAL_END, Kind.RECENTER, Kind.CAL_RESTORE}


def _frame_size_allowed(kind, size):
    if kind in DESKTOP_TYPES:
        return 2 <= size <= 240
    if kind == Kind.SNIP_CHUNK:
        return 3 <= size <= 2 + SNIP_CHUNK_BYTES
    return 2 <= size <= 6


class ProtocolError(Exception):
    def __init__(self, code: Error, arg: int = 0):
        super().__init__(code.name)
        self.code = code
        self.arg = arg


@dataclass(frozen=True)
class Frame:
    kind: int
    seq: int
    data: bytes

    def encode(self) -> bytes:
        if not _frame_size_allowed(self.kind, len(self.data)):
            raise ProtocolError(Error.LENGTH)
        return bytes((MAJOR, self.kind, len(self.data), self.seq)) + self.data

    def validate(self) -> None:
        if (self.kind in DESKTOP_TYPES or self.kind == Kind.SNIP_CHUNK) and _frame_size_allowed(self.kind, len(self.data)):
            return
        length = LENGTHS.get(self.kind)
        if length is None:
            raise ProtocolError(Error.TYPE, self.kind)
        if (not _frame_size_allowed(self.kind, len(self.data))
                or (len(self.data) != length and not (self.kind == Kind.WHEEL and len(self.data) == 3))):
            raise ProtocolError(Error.LENGTH, self.kind)


class Reader:
    """Keep partial records across transport timeouts, with no stream resync."""

    def __init__(self, stream, cancelled=None):
        self.stream = stream
        self.cancelled = cancelled
        self.buffer = bytearray()
        self.deadline = None

    def _receive(self, size):
        if self.cancelled is not None and self.cancelled():
            raise EOFError
        if self.deadline is not None and time.monotonic() >= self.deadline:
            raise TimeoutError
        data = self.stream.read(size)
        if self.cancelled is not None and self.cancelled():
            raise EOFError
        if self.deadline is not None and time.monotonic() >= self.deadline:
            raise TimeoutError
        if not data:
            raise EOFError
        self.buffer.extend(data)

    def exact(self, size: int) -> bytes:
        while len(self.buffer) < size:
            self._receive(size - len(self.buffer))
        result = bytes(self.buffer[:size])
        del self.buffer[:size]
        return result

    def frame(self) -> Frame:
        while len(self.buffer) < 4:
            self._receive(4 - len(self.buffer))
        version, kind, size, seq = self.buffer[:4]
        if version != MAJOR:
            raise ProtocolError(Error.VERSION, version)
        if not _frame_size_allowed(kind, size):
            raise ProtocolError(Error.LENGTH, kind)
        return Frame(kind, seq, self.exact(4 + size)[4:])

    def until(self, read, deadline):
        self.deadline = deadline
        try:
            while time.monotonic() < deadline:
                try:
                    return read()
                except TimeoutError:
                    pass
            raise TimeoutError
        finally:
            self.deadline = None


class Sequencer:
    """Track new frames and cache identical retries across uint8 wrap."""

    def __init__(self):
        self.next = 0
        self.window: OrderedDict[int, tuple[Frame, bytes | None]] = OrderedDict()

    def accept(self, frame: Frame) -> tuple[bool, bytes | None]:
        if frame.seq == self.next:
            self.next = (self.next + 1) & 0xFF
            self.window[frame.seq] = (frame, None)
            if len(self.window) > 32:
                self.window.popitem(last=False)
            return True, None
        known = self.window.get(frame.seq)
        if known is None or known[0] != frame:
            raise ProtocolError(Error.BUSY, frame.seq)
        return False, known[1]

    def remember_ack(self, frame: Frame, payload: bytes) -> None:
        known = self.window.get(frame.seq)
        if known is not None and known[0] == frame:
            self.window[frame.seq] = (frame, payload)


class Writer:
    def __init__(self, stream):
        self.stream = stream
        self.seq = 0

    def send(self, kind, data: bytes) -> None:
        self.stream.write(Frame(kind, self.seq, data).encode())
        self.seq = (self.seq + 1) & 0xFF

    def send_batch(self, kind, payloads) -> None:
        batch = bytearray()
        seq = self.seq
        for payload in payloads:
            batch.extend(Frame(kind, seq, payload).encode())
            seq = (seq + 1) & 0xFF
        getattr(self.stream, "write_bulk", self.stream.write)(batch)
        self.seq = seq


def auth_tag(key: bytes, role: bytes, mode: str, windows_nonce: bytes, android_nonce: bytes) -> bytes:
    transport = {"rfcomm": b"\x01", "ble": b"\x02"}[mode]
    message = b"pocketinput/v1/" + role + transport + windows_nonce + android_nonce
    return hmac.digest(key, message, hashlib.sha256)[:8]


def auth_record(stage: int, nonce: bytes, tag: bytes = bytes(8)) -> bytes:
    return bytes((AUTH_MAGIC, MAJOR, 24, stage)) + nonce + tag


def authenticate(stream, reader: Reader, writer: Writer, key: bytes, caps: int,
                 incoming: Sequencer, *, max_minor=MINOR) -> tuple[int, int]:
    deadline = time.monotonic() + 5
    nonce = secrets.token_bytes(16)
    stream.write(auth_record(0, nonce))
    received = reader.until(lambda: reader.exact(28), deadline)
    if received[0] == AUTH_MAGIC and received[1] != MAJOR:
        raise ProtocolError(Error.VERSION, received[1])
    android_nonce = received[4:20]
    expected = auth_tag(key, b"android", stream.mode, nonce, android_nonce)
    if received[:4] != bytes((AUTH_MAGIC, MAJOR, 24, 1)) or not hmac.compare_digest(received[20:], expected):
        raise ProtocolError(Error.AUTH)
    stream.write(auth_record(2, nonce, auth_tag(key, b"windows", stream.mode, nonce, android_nonce)))

    hello = reader.until(reader.frame, deadline)
    hello.validate()
    if hello.kind == Kind.ERROR and hello.data[0] == Error.AUTH:
        raise ProtocolError(Error.AUTH)
    if hello.kind != Kind.HELLO or hello.data[0] != MAJOR or hello.seq != 0:
        raise ProtocolError(Error.VERSION)
    minor = min(max_minor, hello.data[1])
    if minor == 0:
        raise ProtocolError(Error.VERSION)
    incoming.accept(hello)
    writer.send(Kind.HELLO, bytes((MAJOR, minor, caps)))
    if time.monotonic() >= deadline:
        raise TimeoutError
    return caps & hello.data[2], minor


class TextChunks:
    def __init__(self):
        self.pending = bytearray()
        self.deadline = 0.0

    def feed(self, data: bytes, now: float) -> str | None:
        offset, first, second, flags = struct.unpack("<BHHB", data)
        if (not first or flags & ~1 or offset != len(self.pending) // 2
                or (self.pending and now > self.deadline)):
            raise ProtocolError(Error.LENGTH, Kind.TEXT)
        if not self.pending:
            self.deadline = now + 4
        self.pending.extend(struct.pack("<H", first))
        if second:
            self.pending.extend(struct.pack("<H", second))
        if len(self.pending) > 128 or (len(self.pending) == 128 and not flags):
            raise ProtocolError(Error.LENGTH, Kind.TEXT)
        if not flags:
            return None
        try:
            return bytes(self.pending).decode("utf-16-le", errors="strict")
        except UnicodeError:
            raise ProtocolError(Error.LENGTH, Kind.TEXT) from None
        finally:
            self.pending.clear()
