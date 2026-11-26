import os
import socket
import struct
import threading
import time
from contextlib import suppress
from types import SimpleNamespace

import pytest

from pocketinput import desktop_audio as audio
from pocketinput.desktop_controls import DesktopControls, OFFER, ACCEPT, AUDIBLE
from pocketinput.input_session import OPTICAL_CONTROL_STEP
from pocketinput.protocol import CAP_INPUT, CAP_STATUS, Error, Frame, Kind, ProtocolError, Reader, Writer, auth_record, auth_tag
from pocketinput.session import session
from test_session import Controller, SocketStream


def until(predicate):
    end = time.monotonic() + 3
    while time.monotonic() < end:
        if result := predicate():
            return result
        time.sleep(0.01)
    raise AssertionError("Expected state did not arrive")


def test_authenticated_pc_offer_pause_playback_stop_and_local_consent(monkeypatch):
    captures = []
    def capture(emit, cancelled, ready):
        captures.append(True)
        ready()
        while not cancelled():
            emit(bytes([34]) * 160)
            time.sleep(0.01)
    implementation = audio.DesktopAudio
    monkeypatch.setattr(audio, "DesktopAudio", lambda **kwargs: implementation(capture=capture, **kwargs))
    controller = Controller()
    controller.bind_desktop = lambda bridge: setattr(controller, "controls", bridge)
    controller.controls = None
    device = SimpleNamespace(key=bytes(range(16)), name="Demo")
    ends = socket.socketpair()
    pc, phone = map(SocketStream, ends)
    def serve():
        with suppress(EOFError, ProtocolError):
            session(pc, device, controller, screen_snip=lambda *_: None)
    worker = threading.Thread(target=serve, daemon=True)
    worker.start()
    reader, writer = Reader(phone), Writer(phone)

    def receive(kind):
        end = time.monotonic() + 3
        while (frame := reader.until(reader.frame, end)).kind != kind:
            assert frame.kind != Kind.ERROR
        return frame.data
    def control(action, identity):
        writer.send(audio.CONTROL, struct.pack("<BH", action, identity))
    try:
        challenge = reader.until(lambda: reader.exact(28), time.monotonic() + 3)
        nonce = bytes(range(16, 32))
        phone.write(auth_record(1, nonce, auth_tag(device.key, b"android", "rfcomm", challenge[4:20], nonce)))
        reader.until(lambda: reader.exact(28), time.monotonic() + 3)
        writer.send(Kind.HELLO, bytes((1, 9, CAP_INPUT | CAP_STATUS)))
        assert receive(Kind.HELLO)[1] == 9
        assert receive(Kind.STATUS) == bytes((0, 0))
        controls = until(lambda: controller.controls)
        assert controls.command("start")
        action, ident = struct.unpack("<BH", receive(OFFER))
        assert action == 1 and ident >= 32768 and not captures
        control(ACCEPT, ident-1)
        writer.send(Kind.HEARTBEAT, bytes(3))
        assert controls.snapshot()["audio"]["state"] == "offered"
        control(ACCEPT, ident)
        assert receive(audio.AUDIO)[4:] == bytes([34]) * 160
        control(AUDIBLE, ident)
        until(lambda: controls.snapshot()["audio"]["state"] == "playing")
        controller.reason = 3
        assert receive(Kind.STATUS) == bytes((1, 3))
        control(audio.KEEP, ident)
        assert receive(audio.AUDIO)[4:] == bytes([34]) * 160
        assert not controls.command("snip")
        assert controls.command("stop")
        assert receive(OFFER) == struct.pack("<BH", 2, ident)
        receive(audio.STATUS)
        until(lambda: controls.snapshot()["audio"]["state"] == "idle")
        controller.reason = 0
        assert receive(Kind.STATUS) == bytes((0, 0))
        control(audio.START, 10)
        until(lambda: controls.snapshot()["audio"]["state"] == "request")
        prompt = controls.snapshot()["audio"]["request_id"]
        control(audio.START, 10)
        receive(audio.STATUS)
        assert controls.snapshot()["audio"]["state"] == "request"
        assert len(captures) == 1
        assert not controls.command("answer", True, prompt-1)
        assert controls.command("answer", False, prompt)
        until(lambda: controls.snapshot()["audio"]["state"] == "declined")
        assert len(captures) == 1
        assert controls.command("snip")
        action, snip_id = struct.unpack("<BH", receive(OFFER))
        assert action == 3 and snip_id >= 32768
        writer.send(Kind.SNIP_REQUEST, struct.pack("<H", snip_id))
        assert receive(Kind.SNIP_STATUS) == struct.pack("<HB", snip_id, 0)
        until(lambda: controls.snapshot()["snip"]["state"] == "cancelled")
        assert controls.command("start")
        _, pending = struct.unpack("<BH", receive(OFFER))
        controller.reason = 2
        assert receive(Kind.STATUS) == bytes((1, 2))
        assert controller.controls is None and not controls.command("start")
        control(ACCEPT, pending)
        assert len(captures) == 1
    finally:
        with suppress(OSError):
            ends[1].shutdown(socket.SHUT_WR)
        worker.join(3)
        for end in ends:
            end.close()
        controller.lane.close()


def test_legacy_peer_requires_update_only_for_pc_initiated_actions():
    bridge = DesktopControls(8, lambda: True)
    assert bridge.snapshot()["audio"]["state"] == "update"
    assert not bridge.command("start") and not bridge.command("snip")


def test_capture_failure_during_consent_handoff_keeps_source_choices_visible():
    bridge = DesktopControls(9, lambda: True)
    bridge.audio_id = 42
    bridge.local_offer = True
    bridge.audio_state = "waiting_signal"

    def accept():
        bridge.observe(audio.STATUS, struct.pack("<HB", 42, audio.CHOOSE_TAB))
        return lambda: "test tab"

    bridge.consent(lambda: bridge.tab is not None, accept)
    assert bridge.snapshot()["audio"]["state"] == "no_output"


@pytest.mark.parametrize("closed", [False, True])
def test_failed_browser_launch_is_reported_only_for_the_current_session(monkeypatch, closed):
    bridge = DesktopControls(9, lambda: True)
    bridge.local_offer = True
    finished = threading.Event()

    def accept():
        bridge.tab_requested = True
        return lambda: "http://127.0.0.1/test"

    def launch(_url):
        if closed:
            bridge.close()
        finished.set()
        return False

    monkeypatch.setattr("pocketinput.desktop_controls.webbrowser.open", launch)
    bridge.consent(finished.is_set, accept)
    assert bridge.snapshot()["audio"]["tab_open_failed"] is (not closed)

def test_remote_click_on_an_agent_window_is_acknowledged_without_injecting_input():
    controller = Controller()
    controller.backend.targets_agent = lambda kind, **kwargs: kind == Kind.BUTTON
    lane = controller.lane
    try:
        assert lane.enable(controller.settings, [])
        click = Frame(Kind.BUTTON, 9, bytes((1, 1, 0, 0)))
        lane.submit(click, controller.settings)
        assert lane.results.get(timeout=1) == (click, None)
        assert not controller.backend.events
        assert time.monotonic() - lane.last_remote_action < 1
    finally:
        lane.close()


@pytest.fixture
def window_input(monkeypatch):
    if os.name != "nt":
        pytest.skip("Requires Win32 input bindings")
    from pocketinput import wininput

    windows = SimpleNamespace(foreground=1, target=2, capture=None, menu_owner=None, move_size=None)

    def window_process(window, pid):
        if window == 3:
            return 0
        pid._obj.value = os.getpid() if window == 1 else os.getpid() + 1
        return 10

    def gui_info(_thread, info):
        info._obj.capture = windows.capture
        info._obj.menu_owner = windows.menu_owner
        info._obj.move_size = windows.move_size
        return True

    sent = []

    def send(count, events, _size):
        sent.extend((event.type, event.key.flags if event.type else event.mouse.flags) for event in events)
        return count

    monkeypatch.setattr(wininput, "FOREGROUND", lambda: windows.foreground)
    monkeypatch.setattr(wininput, "WINDOW_PROCESS", window_process)
    monkeypatch.setattr(wininput, "GUI_THREAD_INFO", gui_info)
    monkeypatch.setattr(wininput, "CURSOR", lambda _point: True)
    monkeypatch.setattr(wininput, "WINDOW_AT", lambda _point: windows.target)
    monkeypatch.setattr(wininput, "SEND", send)
    controller = Controller()
    backend = wininput.WindowsInput(dpi=False)
    controller.backend.targets_agent = backend.targets_agent
    controller.backend.send = backend.send
    lane = controller.lane
    try:
        assert lane.enable(controller.settings, [])
        yield windows, controller, sent
    finally:
        lane.close()


def deliver(controller, kind, sequence, *data):
    frame = Frame(kind, sequence, bytes(data))
    controller.lane.submit(frame, controller.settings)
    assert controller.lane.results.get(timeout=1) == (frame, None)


@pytest.mark.parametrize(("target", "agent_gui_mode", "expected"), [
    (2, None, [0x0001, 0x0002, 0x0004, 0x0008, 0x0010]),
    (1, None, [0x0001]),
    (None, None, [0x0001]),
    (3, None, [0x0001]),
    (2, "capture", [0x0001]),
    (2, "menu_owner", [0x0001]),
    (2, "move_size", [0x0001]),
])
def test_remote_click_target_when_agent_is_foreground(window_input, target, agent_gui_mode, expected):
    windows, controller, sent = window_input
    windows.target = target
    if agent_gui_mode:
        setattr(windows, agent_gui_mode, 1)
    controller.lane.submit(Frame(Kind.MOVE, 1, bytes((8, 0))), controller.settings)
    deliver(controller, Kind.BUTTON, 2, 1, 1, 0, 0)
    deliver(controller, Kind.BUTTON, 3, 0, 1, 0, 0)
    deliver(controller, Kind.BUTTON, 4, 2, 2, 0, 0)
    deliver(controller, Kind.BUTTON, 5, 0, 2, 0, 0)
    deliver(controller, Kind.KEY, 6, 0, 4, 0)
    deliver(controller, Kind.WHEEL, 7, 0, 1)
    assert sent == [(0, flags) for flags in expected]
    assert not controller.lane.injector.held


def test_optical_click_cannot_restore_a_pinned_position_when_agent_is_foreground(window_input):
    _, controller, sent = window_input
    lane = controller.lane
    with lane.condition:
        lane.session.step = OPTICAL_CONTROL_STEP
        lane.session.calibration_deadline = time.monotonic() + 5
        lane.session.optical_pin = ((1024, 2048), lane.session.calibration_deadline)
    deliver(controller, Kind.BUTTON, 1, 1, 1, 0, 0)
    assert sent == []
    assert lane.session.optical_pin is None


@pytest.mark.parametrize("foreground", [1, 3])
def test_remote_click_changes_keyboard_modifiers_only_with_known_external_focus(window_input, foreground):
    windows, controller, sent = window_input
    windows.foreground = foreground
    deliver(controller, Kind.BUTTON, 1, 1, 1, 0, 4)
    assert sent == []
    assert not controller.lane.injector.held


@pytest.mark.parametrize("size", [0, 3, 5])
def test_invalid_button_length_reports_protocol_error_and_releases_held_input(window_input, size):
    windows, controller, sent = window_input
    windows.foreground = 2
    deliver(controller, Kind.BUTTON, 1, 1, 1, 0, 0)
    lane = controller.lane
    lane.submit(Frame(Kind.BUTTON, 2, bytes(size)), controller.settings)

    error = lane.results.get(timeout=1)
    assert isinstance(error, ProtocolError)
    assert error.code == Error.LENGTH
    until(lambda: not lane.injector.held)
    assert sent == [(0, 0x0002), (0, 0x0004)]
    assert lane.thread.is_alive()


@pytest.mark.parametrize("external_gui_mode", ["capture", "menu_owner", "move_size"])
def test_fresh_click_over_agent_uses_hit_test_even_with_external_gui_mode(window_input, external_gui_mode):
    windows, controller, sent = window_input
    windows.foreground = 2
    windows.target = 1
    setattr(windows, external_gui_mode, 2)
    deliver(controller, Kind.BUTTON, 1, 1, 1, 0, 0)
    assert sent == []


@pytest.mark.parametrize("capture", [None, 2])
def test_remote_drag_over_agent_window_preserves_held_buttons_and_modifiers(window_input, capture):
    windows, controller, sent = window_input
    windows.foreground = 2
    deliver(controller, Kind.BUTTON, 1, 1, 1, 0, 1)
    assert sent == [(1, 0x0008), (0, 0x0002)]

    windows.target = 1
    windows.capture = capture
    controller.lane.submit(Frame(Kind.MOVE, 2, bytes((8, 0))), controller.settings)
    deliver(controller, Kind.BUTTON, 3, 3, 2, 0, 1)
    deliver(controller, Kind.BUTTON, 4, 1, 2, 0, 1)
    assert controller.lane.injector.button_mask() == 1
    deliver(controller, Kind.BUTTON, 5, 0, 1, 0, 1)

    expected = [(1, 0x0008), (0, 0x0002), (0, 0x0001)]
    if capture is not None:
        expected.extend([(0, 0x0008), (0, 0x0010)])
    assert sent == [*expected, (0, 0x0004)]
    assert controller.lane.injector.button_mask() == 0
    assert controller.lane.injector.modifier_mask() == 1
