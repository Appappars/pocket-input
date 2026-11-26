import socket
import struct
import threading
import time
from contextlib import suppress
from types import SimpleNamespace

from pocketinput import desktop_audio as audio
from pocketinput.desktop_controls import DesktopControls, OFFER, ACCEPT, AUDIBLE
from pocketinput.protocol import CAP_INPUT, CAP_STATUS, Kind, ProtocolError, Reader, Writer, auth_record, auth_tag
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

def test_remote_click_on_an_agent_window_is_acknowledged_without_injecting_input():
    from pocketinput.protocol import Frame
    controller = Controller()
    controller.backend.targets_agent = lambda mouse: mouse
    lane = controller.lane
    try:
        assert lane.enable(controller.settings, [])
        click = Frame(Kind.BUTTON, 9, bytes((0, 0, 0, 0)))
        lane.submit(click, controller.settings)
        assert lane.results.get(timeout=1) == (click, None)
        assert not controller.backend.events
        assert time.monotonic() - lane.last_remote_action < 1
    finally:
        lane.close()
