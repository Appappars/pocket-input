"""Media remote for a single authenticated desktop connection."""

import asyncio
import re
import struct
import threading
import time
from collections import deque

from .desktop_media_native import Action, NATIVE_ERRORS, Result, Snapshot, WindowsMedia

SUBSCRIBE, UNSUBSCRIBE, ROSTER, PLAYER, COMMAND, ANSWER = range(0x38, 0x3E)
_SUBSCRIPTION = struct.Struct("<I")
_COMMAND = struct.Struct("<IIBIB")
_ANSWER = struct.Struct("<IIB")
_ROSTER = struct.Struct("<IIBBBI")
_PLAYER = struct.Struct("<IIBBB")
_CONTROL_CHARS = re.compile(r"[\x00-\x1f\x7f-\x9f]+")
_LEASE_SECONDS = 10.0
_REFRESH_SECONDS = 0.7


def _utf8(label, limit):
    normalized = _CONTROL_CHARS.sub(" ", label).strip()
    encoded = normalized.encode("utf-8", errors="replace")
    if len(encoded) > limit:
        return encoded[:limit - 3].decode("utf-8", errors="ignore").encode() + "…".encode()
    return encoded


def _snapshot_frames(token, snapshot):
    yield ROSTER, _ROSTER.pack(token, snapshot.current, len(snapshot.players),
                               snapshot.available, snapshot.volume, snapshot.volume_id) + _utf8(
                                   snapshot.volume_name, 240 - _ROSTER.size
                               )
    for player in snapshot.players:
        name = _utf8(player.name, 64)
        title = _utf8(player.title, 240 - _PLAYER.size - len(name))
        yield PLAYER, _PLAYER.pack(token, player.id, player.controls, player.playback, len(name)) + name + title


class DesktopMedia:
    def __init__(self, backend_factory=WindowsMedia, *, permitted=lambda: True):
        self._factory = backend_factory
        self._permitted = permitted
        self._lock = threading.Lock()
        self._wake = threading.Event()
        self._closed = False
        self._thread = None
        self._token = 0
        self._generation = 0
        self._expires = 0.0
        self._serial = 0
        self._action = None
        self._answers = deque(maxlen=8)
        self._frames = deque()
        self._new_snapshot = None

    def _reset_locked(self, token=0):
        self._generation += 1
        self._token = token
        self._expires = time.monotonic() + _LEASE_SECONDS if token else 0.0
        self._serial = 0
        self._action = None
        self._answers.clear()
        self._frames.clear()
        self._new_snapshot = None

    def _expire_locked(self):
        if self._token and time.monotonic() >= self._expires:
            self._reset_locked()

    def receive(self, kind, data):
        if kind in (SUBSCRIBE, UNSUBSCRIBE) and len(data) == _SUBSCRIPTION.size:
            token, = _SUBSCRIPTION.unpack(data)
            if not token:
                return
            with self._lock:
                if self._closed:
                    return
                self._expire_locked()
                if kind == SUBSCRIBE:
                    if token != self._token:
                        self._reset_locked(token)
                    else:
                        self._expires = time.monotonic() + _LEASE_SECONDS
                    if self._thread is None:
                        self._thread = threading.Thread(target=self._run, name="desktop-media", daemon=True)
                        self._thread.start()
                elif token == self._token:
                    self._reset_locked()
                self._wake.set()
        elif kind == COMMAND and len(data) == _COMMAND.size:
            token, serial, number, target, value = _COMMAND.unpack(data)
            try:
                action = Action(number)
            except ValueError:
                return
            if not target or (value > 100 if action == Action.VOLUME else value != 0):
                return
            with self._lock:
                self._expire_locked()
                if self._closed or not token or token != self._token or serial <= self._serial:
                    return
                self._serial = serial
                if self._action is not None:
                    self._answers.append((ANSWER, _ANSWER.pack(token, serial, Result.BUSY)))
                else:
                    self._action = (serial, action, target, value)
                self._wake.set()

    def poll(self):
        with self._lock:
            self._expire_locked()
            if not self._permitted():
                self._reset_locked()
                return None
            if self._answers:
                return self._answers.popleft()
            if not self._frames and self._new_snapshot is not None:
                self._frames.extend(self._new_snapshot)
                self._new_snapshot = None
            return self._frames.popleft() if self._frames else None

    def close(self):
        with self._lock:
            self._closed = True
            self._reset_locked()
            self._wake.set()

    def _run(self):
        asyncio.run(self._serve())

    async def _serve(self):
        backend = None
        last_generation, snapshot = -1, None
        refresh = 0.0
        try:
            while True:
                self._wake.clear()
                with self._lock:
                    if self._closed:
                        return
                    self._expire_locked()
                    if self._token and not self._permitted():
                        self._reset_locked()
                    token, generation, command = self._token, self._generation, self._action
                    self._action = None
                if not token:
                    if backend is not None:
                        backend.close()
                        backend = None
                    last_generation, snapshot = -1, None
                    self._wake.wait(0.2)
                    continue
                if generation != last_generation:
                    last_generation, snapshot, refresh = generation, None, 0.0
                if backend is None:
                    try:
                        backend = self._factory()
                    except NATIVE_ERRORS:
                        pass
                if command is not None:
                    serial, action, target, value = command
                    with self._lock:
                        self._expire_locked()
                        allowed = self._generation == generation and self._permitted()
                    if allowed:
                        result = Result.GONE if backend is None else await backend.command(action, target, value)
                        with self._lock:
                            if self._generation == generation and self._permitted():
                                self._answers.append((ANSWER, _ANSWER.pack(token, serial, result)))
                        refresh = 0.0
                if time.monotonic() >= refresh:
                    with self._lock:
                        self._expire_locked()
                        allowed = self._generation == generation and self._permitted()
                    if allowed:
                        updated = Snapshot() if backend is None else await backend.snapshot()
                        if updated != snapshot:
                            snapshot = updated
                            frames = tuple(_snapshot_frames(token, updated))
                            with self._lock:
                                if self._generation == generation and self._permitted():
                                    self._new_snapshot = frames
                    refresh = time.monotonic() + _REFRESH_SECONDS
                self._wake.wait(max(0, min(_REFRESH_SECONDS, refresh - time.monotonic())))
        finally:
            if backend is not None:
                backend.close()
