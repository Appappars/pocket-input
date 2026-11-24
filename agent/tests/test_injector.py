import logging
import struct
from types import SimpleNamespace

import pytest
from pocketinput.injector import (
    Event,
    InjectionFailure,
    Injector,
    Monitor,
    absolute_position,
)
from pocketinput.input_session import InputSession
from pocketinput.protocol import Error, Frame, Kind, PointerState, ProtocolError


class Backend:
    def __init__(self):
        self.events = []
        self.limit = None
        self.available = True

    def send(self, events):
        accepted = events if self.limit is None else events[:self.limit]
        self.events.extend(accepted)
        return len(accepted)

    def interactive(self):
        return self.available


def test_sendinput_partial_failure_releases_only_actually_pressed_key():
    backend = Backend()
    injector = Injector(backend)
    backend.limit = 1
    with pytest.raises(InjectionFailure):
        injector.key(b"\x00\x04\x00")
    backend.limit = None
    injector.release()
    assert backend.events == [Event("scan", 0x1E, 1), Event("scan", 0x1E)]


def test_cleanup_retries_when_interactive_desktop_returns():
    backend = Backend()
    injector = Injector(backend)
    injector.click(b"\x01\x01\x00\x01")
    backend.available = False
    with pytest.raises(InjectionFailure):
        injector.release()
    backend.available = True
    injector.release()
    assert backend.events == [Event("scan", 0x1D, 1), Event("button", 0, 1),
                              Event("button", 0), Event("scan", 0x1D)]


def test_absolute_position_accounts_for_negative_desktop_origin():
    monitors = [Monitor(0, 0, 1920, 1080, True), Monitor(-1280, -1024, 1280, 1024)]
    assert absolute_position(monitors, 1, 0, 0) == (0, 0)
    assert absolute_position(monitors, 0, 1919, 1079) == (65535, 65535)


@pytest.mark.parametrize("display", [0, 1])
def test_calibration_and_recenter_move_only_to_the_selected_monitor_center(display):
    backend = Backend()
    anchors = []
    marker = SimpleNamespace(show=lambda x, y: anchors.append((x, y)), hide=lambda: True)
    monitors = [Monitor(0, 0, 1920, 1080, True), Monitor(-1279, -100, 1279, 1023)]
    pointer = InputSession(Injector(backend), monitors, marker, multi_display=True)
    screen = monitors[display]
    x, y = screen.width // 2, screen.height // 2
    center_event = Event("absolute", *absolute_position(monitors, display, x, y))

    def handle(kind, data):
        return pointer.handle(Frame(kind, 0, data), None)

    handle(Kind.CAL_BEGIN, bytes((0, display)))
    for step in range(4):
        handle(Kind.CAL_CORNER, bytes((step, 0, 0, 0, 0)))
    assert anchors[-1] == (screen.left + x, screen.top + y)
    assert backend.events == []
    handle(Kind.CAL_END, bytes(3))
    assert backend.events == [center_event]

    handle(Kind.CAL_BEGIN, bytes((1, display)))
    assert anchors[-1] == (screen.left + x, screen.top + y)
    handle(Kind.RECENTER, bytes(5))
    assert backend.events == [center_event]
    handle(Kind.CAL_END, bytes(3))
    assert backend.events == [center_event, center_event]

    handle(Kind.CAL_BEGIN, bytes((1, display)))
    handle(Kind.RECENTER, bytes(5))
    handle(Kind.CAL_END, b"\x01\x00\x00")
    handle(Kind.CAL_RESTORE, bytes((1 - display, 0)))
    assert backend.events == [center_event, center_event]


def test_calibration_is_not_accepted_if_center_movement_fails():
    backend = Backend()
    marker = SimpleNamespace(show=lambda *_: None, hide=lambda: True)
    pointer = InputSession(Injector(backend), [Monitor(0, 0, 1920, 1080, True)], marker)
    pointer.handle(Frame(Kind.CAL_BEGIN, 0, bytes(2)), None)
    for step in range(4):
        pointer.handle(Frame(Kind.CAL_CORNER, 0, bytes((step, 0, 0, 0, 0))), None)
    backend.limit = 0

    with pytest.raises(InjectionFailure):
        pointer.handle(Frame(Kind.CAL_END, 0, bytes(3)), None)
    assert pointer.calibrated_displays == set()
    assert backend.events == []


def test_pointer_feedback_requires_calibration_and_a_successful_move_on_that_display(caplog):
    caplog.set_level(logging.INFO, logger="pocketinput.input_session")
    backend = Backend()
    monitors = [Monitor(0, 0, 1920, 1080, True), Monitor(1920, 0, 1920, 1080)]
    marker = SimpleNamespace(show=lambda *_: None, hide=lambda: True)
    pointer = InputSession(Injector(backend), monitors, marker)

    def handle(kind, data):
        pointer.handle(Frame(kind, 0, data), None)

    def move(display):
        handle(Kind.ABS, struct.pack("<HHBB", 900, 500, display, 0))

    finish = b"\x00\x00\x00"
    move(0)
    with pytest.raises(ProtocolError) as failure:
        handle(Kind.CAL_BEGIN, b"\x01\x00")
    assert failure.value.code == Error.BUSY
    assert pointer.pointer_state == PointerState.NEEDS_CALIBRATION

    handle(Kind.CAL_BEGIN, b"\x00\x00")
    for step in range(4):
        handle(Kind.CAL_CORNER, bytes((step, 0, 0, 0, 0)))
    handle(Kind.CAL_END, finish)
    assert pointer.pointer_state == PointerState.READY
    assert pointer.last_pointer_motion is None
    stalled_at = pointer.first_motion_deadline
    pointer.report_pointer_stall(stalled_at)
    pointer.report_pointer_stall(stalled_at + 1)
    assert caplog.messages.count("pointer_no_applied_movement_after_calibration") == 1
    with pytest.raises(ProtocolError) as failure:
        handle(Kind.CAL_BEGIN, b"\x01\x01")
    assert failure.value.code == Error.BUSY
    move(1)
    assert pointer.pointer_state == PointerState.READY
    backend.limit = 0
    with pytest.raises(InjectionFailure):
        move(0)
    assert pointer.pointer_state == PointerState.READY
    assert pointer.last_pointer_motion is None
    backend.limit = None
    move(0)
    move(0)
    assert pointer.pointer_state == PointerState.MOVEMENT_APPLIED
    assert pointer.last_pointer_motion is not None
    assert caplog.messages.count("pointer_first_movement_applied") == 1
    last_motion = pointer.last_pointer_motion
    handle(Kind.CAL_BEGIN, b"\x01\x00")
    handle(Kind.CAL_END, b"\x01\x00\x00")
    assert pointer.pointer_state == PointerState.READY
    assert pointer.last_pointer_motion == last_motion
    assert "pointer_calibration_stopped reason=cancelled" in caplog.messages
    handle(Kind.CAL_BEGIN, b"\x01\x00")
    handle(Kind.RECENTER, bytes(5))
    handle(Kind.CAL_END, finish)
    assert pointer.pointer_state == PointerState.READY
    assert pointer.last_pointer_motion is None


def test_spatial_calibration_validates_completion_and_cancellation():
    backend = Backend()
    marker = SimpleNamespace(show_spatial=lambda *_: None, hide=lambda: True)
    pointer = InputSession(Injector(backend), [Monitor(0, 0, 1920, 1080, True)], marker)

    def handle(kind, data):
        return pointer.handle(Frame(kind, 0, data), None)

    with pytest.raises(ProtocolError) as error:
        handle(Kind.CAL_END, bytes(3))
    assert error.value.code == Error.BUSY
    assert handle(Kind.CAL_BEGIN, b"\x02\x00") is None
    with pytest.raises(ProtocolError) as error:
        handle(Kind.CAL_CORNER, bytes(5))
    assert error.value.code == Error.BUSY
    with pytest.raises(ProtocolError) as error:
        handle(Kind.CAL_END, b"\x00\x01\x00")
    assert error.value.code == Error.LENGTH
    handle(Kind.CAL_END, b"\x01\x00\x00")
    assert pointer.step is None
    assert pointer.pointer_state == PointerState.NEEDS_CALIBRATION

    pointer.monitors = [Monitor(0, 0, 200, 199, True)]
    with pytest.raises(ProtocolError) as error:
        handle(Kind.CAL_BEGIN, b"\x02\x00")
    assert error.value.code == Error.LENGTH


@pytest.mark.parametrize("finish", ["applied", "cancelled", "timeout"])
def test_practice_shows_eight_monitor_relative_targets_and_preserves_calibrated_displays(finish):
    backend = Backend()
    shown, hidden = [], []
    monitor = Monitor(-1200, -800, 1001, 801)
    marker = SimpleNamespace(show=lambda *xy: shown.append(xy), hide=lambda: hidden.append(True))
    pointer = InputSession(Injector(backend), [Monitor(0, 0, 1920, 1080, True), monitor], marker, multi_display=True)

    def handle(kind, data):
        return pointer.handle(Frame(kind, 0, data), None)

    for display in (0, 1):
        handle(Kind.CAL_RESTORE, bytes((display, 0)))
    handle(Kind.BUTTON, b"\x01\x01\x00\x00")
    anchor = handle(Kind.CAL_BEGIN, b"\x05\x01")
    assert pointer.reported_pointer_state == PointerState.CALIBRATING

    handle(Kind.ABS, struct.pack("<HHBB", 500, 400, 1, 0))
    handle(Kind.MOVE, b"\x10\x10")
    handle(Kind.WHEEL, b"\x00\x01")
    handle(Kind.BUTTON, b"\x03\x02\x00\x00")
    handle(Kind.BUTTON, b"\x00\x01\x00\x00")
    assert backend.events == [Event("button", 0, 1), Event("button", 0, 0)]

    for kind, payload in (
        (Kind.CAL_BEGIN, bytes(2)),
        (Kind.CAL_CORNER, bytes((11, 0, 0, 0, 0))),
        (Kind.CAL_END, bytes(3)),
    ):
        with pytest.raises(ProtocolError) as error:
            handle(kind, payload)
        assert error.value.code == Error.BUSY

    if finish == "applied":
        for flag, (x, y) in enumerate(
            [(270, 216), (170, 280), (730, 216), (830, 280),
             (730, 584), (830, 520), (270, 584), (170, 520)], start=10,
        ):
            assert anchor == (Kind.ANCHOR, struct.pack("<HHBB", x, y, 1, flag))
            assert shown[-1] == (monitor.left + x, monitor.top + y)
            anchor = handle(Kind.CAL_CORNER, bytes((flag, 0, 0, 0, 0)))
        assert anchor is None
        assert len(shown) == 8
        assert hidden
        handle(Kind.CAL_END, bytes(3))
    elif finish == "cancelled":
        handle(Kind.CAL_END, b"\x01\x00\x00")
    else:
        pointer.finish_calibration(accepted=False, reason="timeout")

    assert pointer.step is None
    assert hidden
    assert pointer.calibrated_displays == {0, 1}
    for display in (0, 1):
        handle(Kind.ABS, struct.pack("<HHBB", 500, 400, display, 0))
        assert pointer.reported_pointer_state == PointerState.MOVEMENT_APPLIED


def test_practice_requires_ordinary_calibration_on_the_selected_monitor():
    marker = SimpleNamespace(show_spatial=lambda *_: None, hide=lambda: True)
    monitors = [Monitor(0, 0, 1920, 1080, True), Monitor(-1280, 0, 1280, 1024)]
    pointer = InputSession(Injector(Backend()), monitors, marker, multi_display=True)

    def handle(kind, data):
        return pointer.handle(Frame(kind, 0, data), None)

    for display in (0, 1):
        with pytest.raises(ProtocolError) as error:
            handle(Kind.CAL_BEGIN, bytes((5, display)))
        assert error.value.code == Error.BUSY
    handle(Kind.CAL_BEGIN, b"\x02\x00")
    handle(Kind.CAL_END, bytes(3))
    for display in (0, 1):
        with pytest.raises(ProtocolError) as error:
            handle(Kind.CAL_BEGIN, bytes((5, display)))
        assert error.value.code == Error.BUSY


@pytest.mark.parametrize("multi_display", [True, False])
def test_ordinary_pointer_retains_calibration_on_each_monitor(multi_display):
    backend = Backend()
    marker = SimpleNamespace(show=lambda *_: None, show_optical=lambda *_: None, show_spatial=lambda *_: None,
                             hide=lambda: True)
    monitors = [Monitor(0, 0, 1920, 1080, True), Monitor(-1280, -100, 1280, 1024)]
    pointer = InputSession(Injector(backend), monitors, marker, multi_display=multi_display)

    def handle(kind, data):
        pointer.handle(Frame(kind, 0, data), None)

    def move(display):
        handle(Kind.ABS, struct.pack("<HHBB", 300, 400, display, 0))
        assert backend.events[-1] == Event("absolute", *absolute_position(monitors, display, 300, 400))
        assert pointer.reported_pointer_state == PointerState.MOVEMENT_APPLIED

    def calibrate(display):
        handle(Kind.CAL_BEGIN, bytes((0, display)))
        for step in range(4):
            handle(Kind.CAL_CORNER, bytes((step, 0, 0, 0, 0)))
        handle(Kind.CAL_END, bytes(3))

    calibrate(0)
    calibrate(1)
    if not multi_display:
        with pytest.raises(ProtocolError) as error:
            handle(Kind.CAL_BEGIN, b"\x01\x00")
        assert error.value.code == Error.BUSY
        move(1)
        return

    for display in range(2):
        handle(Kind.CAL_BEGIN, bytes((1, display)))
        assert pointer.reported_pointer_state == PointerState.CALIBRATING
        handle(Kind.RECENTER, bytes(5))
        handle(Kind.CAL_END, bytes(3))
        assert pointer.reported_pointer_state == PointerState.READY
        move(display)

    handle(Kind.CAL_BEGIN, b"\x00\x00")
    handle(Kind.CAL_END, b"\x01\x00\x00")
    move(0)
    move(1)
    handle(Kind.CAL_BEGIN, b"\x03\x01")
    handle(Kind.CAL_BEGIN, b"\x04\x01")
    handle(Kind.CAL_END, b"\x01\x00\x00")
    assert pointer.reported_pointer_state == PointerState.READY
    move(0)
    move(1)

    handle(Kind.CAL_BEGIN, b"\x02\x00")
    handle(Kind.CAL_END, bytes(3))
    assert pointer.calibrated_displays == {0}
    move(0)
    calibrate(1)
    assert pointer.calibrated_displays == {1}
    move(1)


def test_optical_reference_never_commits_a_calibration_and_preserves_other_display():
    backend = Backend()
    references = []
    marker = SimpleNamespace(show_spatial=lambda *_: None, show_optical=lambda *bounds: references.append(bounds),
                             hide=lambda: True)
    monitors = [Monitor(0, 0, 1920, 1080, True), Monitor(-1366, -100, 1366, 801)]
    pointer = InputSession(Injector(backend), monitors, marker)

    def handle(kind, data):
        return pointer.handle(Frame(kind, 0, data), None)

    handle(Kind.CAL_BEGIN, b"\x02\x00")
    handle(Kind.CAL_END, bytes(3))
    motion = struct.pack("<HHBB", 960, 540, 0, 0)
    handle(Kind.ABS, motion)
    prior_motion = pointer.last_pointer_motion
    handle(Kind.BUTTON, b"\x01\x01\x00\x00")
    assert handle(Kind.CAL_BEGIN, b"\x03\x01") is None
    assert references == [(-843, 140, 320)]
    handle(Kind.ABS, motion)
    handle(Kind.MOVE, b"\x10\x10")
    handle(Kind.MOVE16, b"\x10\x00\x10\x00")
    handle(Kind.WHEEL, b"\x00\x01")
    handle(Kind.BUTTON, b"\x03\x02\x00\x00")
    assert len(backend.events) == 2
    handle(Kind.BUTTON, b"\x02\x01\x00\x00")
    assert backend.events[1:] == [Event("button", 0, 1), Event("button", 0, 0)]

    for kind, payload, reason in (
        (Kind.CAL_BEGIN, b"\x00\x00", Error.BUSY),
        (Kind.CAL_END, bytes(3), Error.BUSY),
        (Kind.CAL_END, b"\x02\x00\x00", Error.LENGTH),
        (Kind.CAL_END, b"\x01\x01\x00", Error.LENGTH),
    ):
        with pytest.raises(ProtocolError) as error:
            handle(kind, payload)
        assert error.value.code == reason

    handle(Kind.CAL_END, b"\x01\x00\x00")
    assert pointer.step is None
    assert pointer.calibrated_displays == {0}
    assert pointer.last_pointer_motion == prior_motion
    handle(Kind.ABS, motion)
    assert len(backend.events) == 4
    assert pointer.pointer_state == PointerState.MOVEMENT_APPLIED


@pytest.mark.parametrize("exit_reason", ["cancelled", "timeout"])
def test_optical_control_requires_fresh_pinned_move_and_restores_gyro_state(exit_reason):
    backend = Backend()
    batches = []
    send = backend.send
    def capture(events):
        batches.append(events)
        return send(events)
    backend.send = capture
    injector = Injector(backend)
    markers = []
    marker = SimpleNamespace(show_spatial=lambda *_: None, show_optical=lambda *bounds: markers.append(bounds),
                             hide=lambda: True)
    monitors = [Monitor(0, 0, 1920, 1080, True), Monitor(1920, 0, 1920, 1080)]
    pointer = InputSession(injector, monitors, marker)

    def handle(kind, data):
        return pointer.handle(Frame(kind, 0, data), None)

    def absolute(display, flags=0):
        return struct.pack("<HHBB", 615, 406, display, flags)

    down = b"\x01\x01\x00\x00"
    with pytest.raises(ProtocolError) as error:
        handle(Kind.CAL_BEGIN, b"\x04\x01")
    assert error.value.code == Error.BUSY
    handle(Kind.CAL_BEGIN, b"\x02\x00")
    handle(Kind.CAL_END, bytes(3))
    handle(Kind.ABS, absolute(0))
    previous_motion = pointer.last_pointer_motion
    injector.click(b"\x02\x02\x00\x00")
    handle(Kind.CAL_BEGIN, b"\x03\x01")
    handle(Kind.ABS, absolute(1, 1))
    handle(Kind.BUTTON, b"\x03\x01\x00\x00")
    assert injector.button_mask() == 2
    with pytest.raises(ProtocolError) as error:
        handle(Kind.CAL_BEGIN, b"\x04\x00")
    assert error.value.code == Error.BUSY
    handle(Kind.CAL_BEGIN, b"\x04\x01")
    assert len(markers) == 1
    assert pointer.pointer_state == PointerState.READY
    assert pointer.calibrated_displays == {0}

    handle(Kind.BUTTON, down)
    handle(Kind.MOVE, b"\x02\x02")
    handle(Kind.WHEEL, b"\x00\x10")
    assert injector.button_mask() == 2
    assert len(backend.events) == 2
    deadline = pointer.calibration_deadline
    pointer.calibration_deadline = deadline - 1
    handle(Kind.ABS, absolute(1))
    assert pointer.calibration_deadline >= deadline
    assert pointer.pointer_state == PointerState.MOVEMENT_APPLIED
    handle(Kind.BUTTON, down)
    handle(Kind.ABS, absolute(1, 1))
    handle(Kind.ABS, absolute(0, 1))
    handle(Kind.BUTTON, down)
    assert injector.button_mask() == 2

    handle(Kind.ABS, absolute(1, 1))
    pinned = backend.events[-1]
    handle(Kind.BUTTON, down)
    assert batches[-1] == [pinned, Event("button", 0, 1)]
    assert injector.button_mask() == 3
    if exit_reason == "timeout":
        pointer.finish_calibration(accepted=False, reason=exit_reason)
    else:
        handle(Kind.CAL_END, b"\x01\x00\x00")
    assert pointer.step is None
    assert pointer.display == 0
    assert pointer.calibrated_displays == {0}
    assert pointer.pointer_state == PointerState.MOVEMENT_APPLIED
    assert pointer.last_pointer_motion == previous_motion
    assert injector.button_mask() == 2
    assert backend.events[-1] == Event("button", 0)

    if exit_reason == "timeout":
        count = len(backend.events)
        assert pointer.reported_pointer_state == PointerState.OPTICAL_EXPIRED
        handle(Kind.ABS, absolute(1, 1))
        handle(Kind.BUTTON, b"\x03\x01\x00\x00")
        assert len(backend.events) == count
        handle(Kind.BUTTON, b"\x00\x02\x00\x00")
        assert injector.button_mask() == 0
        handle(Kind.CAL_END, b"\x01\x00\x00")
        assert pointer.reported_pointer_state == PointerState.READY
        handle(Kind.ABS, absolute(0))
        assert len(backend.events) == count + 2
    else:
        handle(Kind.CAL_BEGIN, b"\x03\x01")
        handle(Kind.CAL_BEGIN, b"\x04\x01")
        handle(Kind.BUTTON, b"\x00\x02\x00\x00")
        assert injector.button_mask() == 0


def test_unicode_prints_lowercase_and_surrogates_after_suspending_modifiers():
    backend = Backend()
    injector = Injector(backend)
    injector.set_mods(1)
    injector.text("я🙂", "unicode")
    expected = [Event("scan", 0x1D, 1), Event("scan", 0x1D)]
    for (unit,) in struct.iter_unpack("<H", "я🙂".encode("utf-16-le")):
        expected.extend([Event("unicode", unit, 1), Event("unicode", unit)])
    assert backend.events == expected + [Event("scan", 0x1D, 1)]


def test_modified_wheel_restores_exact_prior_modifiers():
    backend = Backend()
    injector = Injector(backend)
    injector.set_mods(2)
    injector.wheel(b"\x00\xff\x01")
    assert backend.events == [Event("scan", 0x2A, 1), Event("scan", 0x1D, 1),
                              Event("wheel", -120), Event("scan", 0x1D)]
    assert injector.modifier_mask() == 2
