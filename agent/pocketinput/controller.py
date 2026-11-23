"""Connection selection, pause state, reconnect and non-sensitive diagnostics."""

import logging
import threading
import time
from collections import Counter

from .config import Settings
from .injector import Injector
from .protocol import Error, ProtocolError
from .session import InputLane, session

LOG = logging.getLogger(__name__)
AUTH_ERRORS = {Error.AUTH, Error.VERSION}


class Controller:
    def __init__(self, store, backend, marker, connect, updater=None):
        self.store = store
        self.backend = backend
        self.marker = marker
        self.connect = connect
        self.settings = Settings()
        self.updater = updater
        self._update_lock = threading.Lock()
        self.lane = InputLane(Injector(backend), marker)
        self._lock = threading.RLock()
        self._stop = threading.Event()
        self._restart = threading.Event()
        self._pause_reason = 0
        self._windows_locked = False
        self._active = False
        self._last = {"state": "waiting", "mode": "", "peer": "", "error": ""}
        self._counters = Counter()
        self._peer_errors = {}
        self._thread = threading.Thread(target=self._run, name="bluetooth", daemon=True)
        self._thread.start()

    def snapshot(self):
        with self._lock:
            return {**self._last, "counters": dict(self._counters), "locked": bool(self._pause_reason),
                    "update_available": bool(self.updater and self.updater.candidate)}

    def count(self, name):
        with self._lock:
            self._counters[name] += 1

    def check_updates(self):
        with self._update_lock:
            return self.updater.check()

    def apply_update(self):
        with self._update_lock:
            return self.updater.apply()

    def _state(self, state, *, mode="", peer="", error=""):
        with self._lock:
            current = {"state": state, "mode": mode, "peer": peer, "error": error}
            if current != self._last:
                LOG.info("link_state state=%s transport=%s error=%s", state, mode, error or "-")
                self._last = current

    def authenticated(self, peer, mode):
        self._active = True
        self.count("connections")
        self._state("authenticated", mode=mode, peer=peer)

    def link_state(self, reason):
        with self._lock:
            self._state("locked" if reason else "active", mode=self._last["mode"],
                        peer=self._last["peer"], error={1: "idle", 2: "windows_locked",
                                                       3: "paused", 4: "desktop_unavailable"}.get(reason, ""))

    def lock_reason(self):
        with self._lock:
            return 2 if self._windows_locked else self._pause_reason

    def _lock_input(self, reason):
        with self._lock:
            self._pause_reason = reason
        self.lane.disable()
        self._restart.set()

    def idle_lock(self):
        self._lock_input(1)

    def pause(self):
        self._lock_input(3)

    def unlock(self):
        if self.backend.interactive():
            with self._lock:
                self._windows_locked = False
                self._pause_reason = 0

    def set_windows_locked(self, value):
        with self._lock:
            self._windows_locked = bool(value)
        if value:
            self._lock_input(2)

    def cancelled(self):
        return self._stop.is_set() or self._restart.is_set()

    def reconnect(self):
        self._restart.set()
        self.lane.disable()

    def close(self):
        if self._stop.is_set():
            return
        self._stop.set()
        self.reconnect()
        self._thread.join(3)
        self.lane.close()
        self.marker.close()

    def reload(self, device=None):
        try:
            settings = self.store.load()
        except (ValueError, OSError):
            self.count("config_errors")
            return self.settings
        self.settings = settings
        if device is not None and settings.selected != device:
            self.lane.disable()
            raise ProtocolError(Error.AUTH)
        return settings

    def _wait(self, seconds):
        self._restart.wait(seconds)

    def _auth_failed(self, device, code, mode):
        count, _ = self._peer_errors.get(device.address, (0, 0.0))
        count += 1
        self._peer_errors[device.address] = (count, time.monotonic() + 60 if count >= 3 else 0)
        self.count("authentication_failures")
        self._state("error", mode=mode, error=code.name)

    def _run(self):
        preferred = None
        incompatible = None
        failures = 0
        last_summary = time.monotonic()
        while not self._stop.is_set():
            now = time.monotonic()
            if now - last_summary >= 60:
                LOG.info("counters %s", self.snapshot()["counters"])
                last_summary = now
            manual = self._restart.is_set()
            self._restart.clear()
            settings = self.reload()
            device = settings.selected
            if manual or preferred != device:
                preferred = device
                incompatible = None
                failures = 0
            if device is None:
                self._state("waiting")
                self._wait(1)
                continue
            if device == incompatible:
                self._wait(1)
                continue
            rejected, deadline = self._peer_errors.get(device.address, (0, 0))
            if deadline > now:
                self._wait(min(1, deadline - now))
                continue
            if rejected >= 3:
                del self._peer_errors[device.address]
            if failures >= 4:
                failures = 0
            mode = "ble" if failures == 3 else "rfcomm"
            self._active = False
            self._state("connecting", mode=mode, peer=device.name)
            stream = None
            protocol_failed = False
            try:
                stream = self.connect(device, mode)
                if not self.cancelled():
                    session(stream, device, self)
            except ProtocolError as error:
                protocol_failed = error.code in AUTH_ERRORS
                if error.code == Error.VERSION:
                    incompatible = device
                    self._state("error", mode=mode, peer=device.name, error=Error.VERSION.name)
                elif protocol_failed:
                    self._auth_failed(device, error.code, mode)
                else:
                    self._state("error", mode=mode, peer=device.name, error=error.code.name)
                self.count("protocol_errors")
            except (EOFError, OSError) as error:
                if not self.cancelled():
                    self._state("disconnected", mode=mode, peer=device.name, error=type(error).__name__)
                    self.count("transport_errors")
            except Exception:
                LOG.exception("connection_worker_failed")
                self._state("error", mode=mode, error="internal_error")
            finally:
                if stream is not None:
                    stream.close()
            if self.cancelled():
                continue
            if protocol_failed:
                failures = 0
                self._wait(2)
                continue
            if self._active:
                failures = 0
            delay = settings.backoff[min(failures, len(settings.backoff) - 1)]
            failures += 1
            self._wait(delay)
