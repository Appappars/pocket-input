import socket
import struct
import threading
from contextlib import suppress
from dataclasses import replace
from time import monotonic
from types import SimpleNamespace

import pytest
from pocketinput.display_layout import Monitor, display_layout_digest
from pocketinput.injector import Event, absolute_position
from pocketinput.protocol import (
    CAP_INPUT,
    CAP_POINTER,
    CAP_POINTER_FEEDBACK,
    CAP_STATUS,
    Error,
    Kind,
    PointerState,
    ProtocolError,
    Reader,
    Writer,
    auth_record,
    auth_tag,
)
from pocketinput.session import session
from test_session import Controller, SocketStream

LAYOUT = [
    Monitor(0, 0, 1920, 1080, True, ("primary-monitor",), 0),
    Monitor(-1280, -100, 1280, 1024, False, ("second-monitor",), 0),
]


def test_layout_digest_includes_hardware_identity_configuration_and_record_order():
    original = display_layout_digest(LAYOUT)
    assert len(original) == 20
    assert original == display_layout_digest([replace(display) for display in LAYOUT])
    for update in ({"left": -1281}, {"top": -99}, {"width": 1281}, {"height": 1025},
                   {"primary": True}, {"identities": ("other-monitor",)}, {"rotation": 2}):
        assert original != display_layout_digest([LAYOUT[0], replace(LAYOUT[1], **update)])
    assert original != display_layout_digest(LAYOUT[::-1])
    assert original != display_layout_digest(LAYOUT[:1])


@pytest.mark.parametrize("scenario", ["restore", "changed_layout", "unknown_layout", "older_peer"])
def test_saved_pointer_can_be_restored_in_a_new_session_on_matching_layout(scenario):
    controller = Controller()
    monitors = [LAYOUT[0], replace(LAYOUT[1], identities=())] if scenario == "unknown_layout" else LAYOUT
    controller.backend.monitors = lambda: monitors
    markers = []
    controller.marker.show = lambda *point: markers.append(point)
    device = SimpleNamespace(key=bytes(range(16)), name="test phone")
    ends = socket.socketpair()
    pc, phone = map(SocketStream, ends)
    errors = []

    def serve():
        try:
            session(pc, device, controller)
        except ProtocolError as error:
            errors.append(error.code)
        except (EOFError, OSError):
            pass

    worker = threading.Thread(target=serve, daemon=True)
    worker.start()
    try:
        reader, writer = Reader(phone), Writer(phone)

        def expect(kind, data):
            deadline = monotonic() + 2
            while (frame := reader.until(reader.frame, deadline)).kind == Kind.HEARTBEAT:
                pass
            assert (frame.kind, frame.data) == (kind, data)

        challenge = reader.until(lambda: reader.exact(28), monotonic() + 2)
        windows_nonce, android_nonce = challenge[4:20], bytes(range(16, 32))
        phone.write(auth_record(1, android_nonce, auth_tag(device.key, b"android", "rfcomm", windows_nonce, android_nonce)))
        reader.until(lambda: reader.exact(28), monotonic() + 2)
        minor = 4 if scenario == "older_peer" else 5
        caps = CAP_INPUT | CAP_STATUS | CAP_POINTER | CAP_POINTER_FEEDBACK
        writer.send(Kind.HELLO, bytes((1, minor, caps)))
        hello = reader.until(reader.frame, monotonic() + 2)
        assert hello.kind == Kind.HELLO and hello.data[1] == minor
        expect(Kind.STATUS, b"\x00\x00")
        if minor >= 5:
            digest = display_layout_digest(monitors) or bytes(20)
            for index in range(4):
                expect(Kind.DISPLAY_LAYOUT, bytes((index,)) + digest[index * 5:(index + 1) * 5])
        for index, display in enumerate(LAYOUT):
            expect(Kind.DISPLAY_ORIGIN, struct.pack("<BiB", index, display.left, 0))
            expect(Kind.DISPLAY_ORIGIN, struct.pack("<BiB", index, display.top, 1))
            flags = 1 if display.primary else 2
            expect(Kind.GEOMETRY, struct.pack("<HHBB", display.width, display.height, index, flags))
        expect(Kind.POINTER_STATUS, bytes((PointerState.NEEDS_CALIBRATION, 0)))
        if scenario == "changed_layout":
            controller.backend.monitors = lambda: [LAYOUT[0], replace(LAYOUT[1], identities=("replacement",))]

        writer.send(Kind.CAL_RESTORE, b"\x00\x00")
        if scenario != "restore":
            code, kind = ((Error.BUSY, Kind.GEOMETRY) if scenario == "changed_layout" else (Error.TYPE, Kind.CAL_RESTORE))
            expect(Kind.ERROR, bytes((code, kind)))
            worker.join(1)
            assert errors == [code]
            assert not markers and not controller.backend.events
            return

        expect(Kind.ACK, b"\x01\x00\x00")
        expect(Kind.POINTER_STATUS, bytes((PointerState.READY, 0)))
        writer.send(Kind.CAL_RESTORE, b"\x01\x00")
        expect(Kind.ACK, b"\x02\x00\x00")
        assert not markers and not controller.backend.events
        for sequence, index in ((3, 0), (6, 1)):
            width, height = LAYOUT[index].width, LAYOUT[index].height
            center = struct.pack("<HHBB", width // 2, height // 2, index, 5)
            writer.send(Kind.CAL_BEGIN, bytes((1, index)))
            expect(Kind.ANCHOR, center)
            expect(Kind.ACK, bytes((sequence, 0, 0)))
            expect(Kind.POINTER_STATUS, bytes((PointerState.CALIBRATING, 0)))
            writer.send(Kind.CAL_END, b"\x01\x00\x00")
            expect(Kind.ACK, bytes((sequence + 1, 0, 0)))
            expect(Kind.POINTER_STATUS, bytes((PointerState.READY, 0)))
            writer.send(Kind.ABS, struct.pack("<HHBB", 100, 100, index, 0))
            expect(Kind.POINTER_STATUS, bytes((PointerState.MOVEMENT_APPLIED, 0)))
        assert controller.backend.events == [Event("absolute", *absolute_position(LAYOUT, index, 100, 100))
                                             for index in range(2)]
        assert not errors
    finally:
        with suppress(OSError):
            ends[1].shutdown(socket.SHUT_WR)
        worker.join(1)
        for endpoint in ends:
            endpoint.close()
        controller.lane.close()
