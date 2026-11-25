import socket
import struct
import threading
from contextlib import suppress
from time import monotonic
from types import SimpleNamespace

import pytest

from pocketinput import desktop_share as share
from pocketinput.injector import Monitor
from pocketinput.protocol import CAP_INPUT, CAP_STATUS, Error, Kind, ProtocolError, Reader, Writer, auth_record, auth_tag
from pocketinput.session import session
from test_session import Controller, SocketStream


@pytest.mark.parametrize("minor", [7, 8])
def test_desktop_share_is_negotiated_without_using_the_input_lane(monkeypatch, minor):
    copied = []
    receiver = share.DesktopShare
    monkeypatch.setattr(share, "DesktopShare", lambda permitted: receiver(
        permitted, copy_text=lambda value, _: copied.append(value) or True,
    ))
    controller = Controller()
    controller.backend.monitors = lambda: [Monitor(0, 0, 1920, 1080, True, ("monitor",), 0)]
    device = SimpleNamespace(key=bytes(range(16)), name="test phone")
    endpoints = socket.socketpair()
    pc, phone = map(SocketStream, endpoints)

    def serve():
        with suppress(EOFError, ProtocolError):
            session(pc, device, controller, screen_snip=lambda *_: None)

    worker = threading.Thread(target=serve, daemon=True)
    worker.start()
    try:
        reader, writer = Reader(phone), Writer(phone)
        challenge = reader.until(lambda: reader.exact(28), monotonic() + 2)
        nonce = bytes(range(16, 32))
        phone.write(auth_record(1, nonce, auth_tag(device.key, b"android", "rfcomm", challenge[4:20], nonce)))
        reader.until(lambda: reader.exact(28), monotonic() + 2)
        writer.send(Kind.HELLO, bytes((1, minor, CAP_INPUT | CAP_STATUS)))
        assert reader.frame().data[1] == minor
        assert reader.frame().kind == Kind.STATUS

        def next_response():
            deadline = monotonic() + 2
            while (frame := reader.until(reader.frame, deadline)).kind == Kind.HEARTBEAT:
                pass
            return frame

        text = "Буфер"
        data = text.encode("utf-8")
        writer.send(share.BEGIN, struct.pack("<HBI", 1, share.TEXT, len(data)))
        reply = next_response()
        if minor == 7:
            assert reply.kind == Kind.ERROR
            assert reply.data == bytes((Error.TYPE, share.BEGIN))
            assert not copied
        else:
            assert reply.kind == share.STATUS
            assert reply.data == struct.pack("<HIB", 1, 0, share.Result.READY)
            writer.send(share.CHUNK, struct.pack("<HI", 1, 0) + data)
            writer.send(share.COMMIT, struct.pack("<H", 1))
            reply = next_response()
            assert reply.kind == share.STATUS
            assert reply.data == struct.pack("<HIB", 1, len(data), share.Result.COMPLETE)
            assert copied == [text]
        assert not controller.backend.events
    finally:
        with suppress(OSError):
            endpoints[1].shutdown(socket.SHUT_WR)
        worker.join(2)
        for endpoint in endpoints:
            endpoint.close()
        controller.lane.close()
