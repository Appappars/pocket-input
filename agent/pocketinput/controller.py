"""Connection selection, pause state, reconnect and non-sensitive diagnostics."""

import logging
import threading
import time
from collections import Counter
from functools import partial

from .desktop_controls import unavailable
from .config import ConfigError, Settings, normalize_address
from .injector import Injector
from .pairing import PairingAttempt
from .protocol import Error, ProtocolError
from .session import InputLane, session

LOG = logging.getLogger(__name__)
AUTH_ERRORS = {Error.AUTH, Error.VERSION}


class Controller:
    def __init__(self, store, backend, marker, connect, updater=None, *, screen_snip=None):
        self.store = store
        self.backend = backend
        self.marker = marker
        self.connect = connect
        self.screen_snip = screen_snip
        self.settings = Settings()
        self.updater = updater
        self._update_lock = threading.Lock()
        self.lane = InputLane(Injector(backend), marker)
        self._lock = threading.RLock()
        self._stop = threading.Event()
        self._restart = threading.Event()
        self._pause_reason = 0
        self._windows_locked = False
        self.desktop_controls = None
        self._active = False
        self._last = {"state": "waiting", "mode": "", "peer": "", "error": ""}
        self._counters = Counter()
        self._peer_errors = {}
        self._pairing = None
        self._thread = threading.Thread(target=self._run, name="bluetooth", daemon=True)
        self._thread.start()

    def bind_desktop(self, controls):
        self.desktop_controls = controls

    def _desktop_command(self, command, *args):
        if command in ("start", "answer") and time.monotonic() - self.lane.last_remote_action < 0.35:
            return False
        controls = self.desktop_controls
        return bool(controls and controls.command(command, *args))

    def start_audio(self):
        return self._desktop_command("start")

    def stop_audio(self):
        return self._desktop_command("stop")

    def open_tab_audio(self):
        return self._desktop_command("tab")

    def answer_audio(self, allowed, request_id):
        return self._desktop_command("answer", allowed, request_id)

    def start_snip(self):
        return self._desktop_command("snip")

    def snapshot(self):
        controls = self.desktop_controls
        desktop = controls.snapshot() if controls else unavailable()
        with self._lock:
            pointer = self.lane.pointer_update if self._last["state"] == "active" and not self.lock_reason() else None
            return {**self._last, **desktop, "counters": dict(self._counters), "locked": bool(self._pause_reason),
                    "pointer": pointer.state.name.lower() if pointer is not None else "unavailable",
                    "pointer_optical": pointer is not None and pointer.optical,
                    "pointer_motion_age_s": max(0, time.monotonic() - pointer.last_motion)
                    if pointer is not None and pointer.last_motion is not None else None,
                    "update_available": bool(self.updater and self.updater.candidate),
                    "pairing_pending": self._pairing is not None}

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
        if reason == 2:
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

    def begin_pairing(self, phone, ble_address=None):
        address = normalize_address(phone.address)
        settings = self.store.load()
        saved = next((device for device in settings.devices if device.address == address), None)
        alias = normalize_address(ble_address) if ble_address else (saved.ble_address if saved else None)
        attempt = PairingAttempt.start(phone.name, address, alias, (settings.selected, saved))
        with self._lock:
            if self._pairing is not None:
                raise ConfigError("Finish the current pairing first.")
            self._pairing = attempt
            self.reconnect()
        return attempt

    def _finish_pairing(self, attempt, state):
        with self._lock:
            if self._pairing is attempt:
                self._pairing = None
                attempt.state = state
                self.reconnect()

    def cancel_pairing(self, attempt):
        self._finish_pairing(attempt, "cancelled")

    def pairing_status(self, attempt):
        with self._lock:
            if time.monotonic() >= attempt.deadline:
                self._finish_pairing(attempt, "expired")
            remaining = max(0.0, attempt.deadline - time.monotonic())
            return attempt.state, remaining

    def _pairing_target(self, saved):
        with self._lock:
            attempt = self._pairing
            if attempt is not None and self.pairing_status(attempt)[0] == "pending":
                return attempt.device, attempt
            return saved, None

    def _confirm_pairing(self, attempt):
        with self._lock:
            if self.cancelled() or self._pairing is not attempt or self.pairing_status(attempt)[0] != "pending":
                raise ProtocolError(Error.AUTH)
            device = attempt.device
            try:
                self.settings = self.store.pair(device.name, device.address, device.key, device.ble_address,
                                                expected_trust=attempt.previous_trust)
            except (ConfigError, OSError):
                self._finish_pairing(attempt, "failed")
                raise ProtocolError(Error.AUTH) from None
            attempt.state = "paired"
            self._pairing = None
            self._peer_errors.pop(device.address, None)

    def _pairing_cancelled(self, attempt):
        return self.pairing_status(attempt)[0] != "pending"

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
            device, pairing = self._pairing_target(settings.selected)
            if self.cancelled():
                continue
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
            rejected, deadline = self._peer_errors.get(device.address, (0, 0)) if pairing is None else (0, 0)
            if deadline > now:
                self._wait(min(1, deadline - now))
                continue
            if rejected >= 3:
                del self._peer_errors[device.address]
            if pairing is None and failures >= 4:
                failures = 0
            mode = "ble" if pairing is None and failures == 3 else "rfcomm"
            self._active = False
            self._state("connecting", mode=mode, peer=device.name)
            stream = None
            protocol_failed = False
            attempt_started = time.monotonic()
            try:
                stream = self.connect(device, mode)
                if not self.cancelled():
                    confirm = None if pairing is None else partial(self._confirm_pairing, pairing)
                    cancelled = None if pairing is None else partial(self._pairing_cancelled, pairing)
                    session(stream, device, self, confirm_pairing=confirm, pairing_cancelled=cancelled,
                            screen_snip=self.screen_snip)
            except ProtocolError as error:
                protocol_failed = error.code in AUTH_ERRORS
                if error.code == Error.VERSION:
                    incompatible = device
                    self._state("error", mode=mode, peer=device.name, error=Error.VERSION.name)
                elif protocol_failed and pairing is None:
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
            if mode == "ble" and not self._active:
                delay = max(0.0, delay - (time.monotonic() - attempt_started))
            failures += 1
            self._wait(delay)
