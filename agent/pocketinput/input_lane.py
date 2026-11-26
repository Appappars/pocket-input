"""Bounded, single-owner Windows input queue."""

import logging
import threading
import time
from collections import deque
from dataclasses import dataclass
from queue import SimpleQueue

from .display_layout import display_layout_digest
from .injector import InjectionFailure
from .input_session import OPTICAL_STEPS, InputSession
from .protocol import POINTER, MOTION, RELIABLE, Error, Kind, PointerState, ProtocolError

LOG = logging.getLogger(__name__)
BACKPRESSURE = 32


@dataclass
class Work:
    frame: object
    settings: object


@dataclass(frozen=True)
class PointerUpdate:
    state: PointerState
    last_motion: float | None
    optical: bool


def droppable(frame):
    return frame.kind in MOTION and not (frame.kind == Kind.ABS and frame.data[5] & 1)


class InputLane:
    def __init__(self, injector, marker):
        self.injector = injector
        self.marker = marker
        self.condition = threading.Condition()
        self.permitted = threading.Event()
        self.invalidate_requested = threading.Event()
        self.injector.permitted = self.enabled
        self.last_remote_action = float("-inf")
        self.pending: deque[Work] = deque()
        self.session = None
        self.cleanup = False
        self.stop = False
        self.stop_deadline = 0.0
        self.results = SimpleQueue()
        self.settings = None
        self.last_fault = None
        self.thread = threading.Thread(target=self._run, name="input", daemon=True)
        self.thread.start()

    def enable(self, settings, monitors, *, multi_display=False) -> bool:
        with self.condition:
            if (self.stop or self.cleanup or self.session is not None or self.invalidate_requested.is_set()
                    or not self.injector.backend.interactive()):
                return False
            self.session = InputSession(self.injector, monitors, self.marker, multi_display=multi_display)
            self.settings = settings
            self.last_fault = None
            self.results = SimpleQueue()
            self.permitted.set()
            return True

    def _invalidate(self):
        self.permitted.clear()
        self.pending.clear()
        if self.session is not None:
            self.session.clear()
            self.session = None
            self.cleanup = True
        self.condition.notify_all()

    def disable(self):
        self.invalidate_requested.set()
        self.permitted.clear()
        if self.condition.acquire(blocking=False):
            try:
                self.condition.notify_all()
            finally:
                self.condition.release()

    def enabled(self):
        return self.permitted.is_set() and not self.invalidate_requested.is_set() and not self.stop

    @property
    def pointer_update(self):
        current = self.session
        if current is not None and current.monitors and self.enabled():
            state = current.reported_pointer_state
            motion = current.last_pointer_motion if state == PointerState.MOVEMENT_APPLIED else None
            return PointerUpdate(state, motion, current.step in OPTICAL_STEPS)
        return None

    @property
    def pointer_state(self):
        update = self.pointer_update
        return update.state if update is not None else None

    def quiet_for_local_prompt(self):
        with self.condition:
            return (self.enabled() and not self.pending and not self.injector.held
                    and not getattr(self.injector.backend, "clipboard", None))

    def cleanup_pending(self):
        with self.condition:
            return self.cleanup

    def submit(self, frame, settings):
        with self.condition:
            if self.session is None:
                raise ProtocolError(self.last_fault or Error.BUSY, frame.kind)
            self.settings = settings
            dropped = False
            if len(self.pending) == BACKPRESSURE:
                movement = next((i for i, work in enumerate(self.pending) if droppable(work.frame)), None)
                if movement is not None:
                    del self.pending[movement]
                    dropped = True
                elif droppable(frame):
                    return True
                else:
                    self._invalidate()
                    raise ProtocolError(Error.BUSY, frame.kind)
            self.pending.append(Work(frame, settings))
            self.condition.notify()
            return dropped

    def _perform(self):
        if self.invalidate_requested.is_set():
            self.invalidate_requested.clear()
            self._invalidate()
        maintenance = getattr(self.injector.backend, "maintenance", None)
        if maintenance:
            maintenance()
        if self.cleanup:
            try:
                self.injector.release()
            except InjectionFailure:
                return
            self.cleanup = False
        if self.session is None:
            return
        now = time.monotonic()
        if self.session.step is not None and now >= self.session.calibration_deadline:
            self.session.finish_calibration(accepted=False, reason="timeout")
            self._publish_pointer_state()
        self.session.report_pointer_stall(now)
        if self.session.text.pending and now >= self.session.text.deadline:
            raise ProtocolError(Error.LENGTH, Kind.TEXT)
        self.injector.expire_mods(now, self.settings.sticky_timeout_s)
        if self.pending:
            work = self.pending.popleft()
            kind = work.frame.kind
            if kind == Kind.BUTTON:
                work.frame.validate()
            if kind in (Kind.BUTTON, Kind.KEY, Kind.MODS, Kind.TEXT, Kind.WHEEL):
                self.last_remote_action = now
                guard = getattr(self.injector.backend, "targets_agent", None)
                needs_external_focus = kind == Kind.BUTTON and (
                    self.session.optical_pin is not None or self.injector.changes_modifiers(work.frame.data[3])
                )
                dragging = kind == Kind.BUTTON and bool(self.injector.button_mask())
                if guard and guard(kind, needs_external_focus=needs_external_focus, dragging=dragging):
                    if kind == Kind.BUTTON:
                        self.session.optical_pin = None
                        self.injector.click(work.frame.data, releases_only=True)
                    else:
                        self.injector.release()
                    self.session.text.pending.clear()
                    if kind in RELIABLE or kind == Kind.WHEEL:
                        self.results.put((work.frame, None))
                    return
            previous = self.session.reported_pointer_state
            previous_step = self.session.step
            try:
                if work.frame.kind == Kind.CAL_RESTORE:
                    saved_layout = display_layout_digest(self.session.monitors)
                    if saved_layout is None or display_layout_digest(self.injector.backend.monitors()) != saved_layout:
                        raise ProtocolError(Error.BUSY, Kind.GEOMETRY)
                response = self.session.handle(work.frame, work.settings)
            except (ProtocolError, InjectionFailure) as error:
                if work.frame.kind in POINTER and self.enabled():
                    reason = error.code.name if isinstance(error, ProtocolError) else "INJECT"
                    LOG.warning("pointer_command_failed command=%s reason=%s", Kind(work.frame.kind).name, reason)
                raise
            if response or work.frame.kind in RELIABLE or work.frame.kind == Kind.WHEEL:
                self.results.put((work.frame, response))
            if (self.session.reported_pointer_state != previous
                    or (previous_step in OPTICAL_STEPS and self.session.step is None)):
                self._publish_pointer_state()

    def _publish_pointer_state(self):
        if (update := self.pointer_update) is not None:
            self.results.put(update)

    def _run(self):
        while True:
            with self.condition:
                try:
                    self._perform()
                except (ProtocolError, InjectionFailure) as error:
                    if not self.invalidate_requested.is_set():
                        self.last_fault = error.code if isinstance(error, ProtocolError) else Error.INJECT
                        self.results.put(error)
                    self._invalidate()
                except Exception:
                    LOG.exception("input_worker_failed")
                    self.last_fault = Error.INJECT
                    self.results.put(InjectionFailure())
                    self._invalidate()
                clipboard_pending = bool(getattr(self.injector.backend, "clipboard", None))
                if self.stop and ((not self.cleanup and not clipboard_pending)
                                  or time.monotonic() >= self.stop_deadline):
                    return
                if not self.pending:
                    self.condition.wait(0.05 if self.session is not None else 0.25)

    def close(self):
        self.stop_deadline = time.monotonic() + 0.75
        self.stop = True
        self.disable()
        self.thread.join(2)
        if self.cleanup:
            LOG.warning("input_release_deferred_desktop_unavailable")
        if getattr(self.injector.backend, "clipboard", None):
            LOG.warning("clipboard_restore_blocked_at_shutdown")
