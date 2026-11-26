import socket
import struct
import threading
from contextlib import suppress
from time import monotonic
from types import SimpleNamespace

import pytest

from pocketinput import desktop_audio as audio
from pocketinput.protocol import CAP_INPUT, CAP_STATUS, Kind, ProtocolError, Reader, Writer, auth_record, auth_tag
from pocketinput.screen_snip import SnipStatus
from pocketinput.session import session
from test_session import Controller, SocketStream


@pytest.mark.parametrize("cancel_snip", [False, True])
def test_snip_waits_for_pending_audio_consent_to_close(monkeypatch, cancel_snip):
    consent_opened = threading.Event()
    consent_cancelled = threading.Event()
    consent_closed = threading.Event()
    close_consent = threading.Event()
    selections = []
    captures = []

    def consent(cancelled, accept):
        consent_opened.set()
        deadline = monotonic() + 2
        while not cancelled() and monotonic() < deadline:
            if close_consent.wait(0.01):
                break
        if cancelled():
            consent_cancelled.set()
        close_consent.wait(2)
        accept()
        consent_closed.set()

    def select(_monitors, _cancelled):
        selections.append(consent_closed.is_set())

    desktop_audio = audio.DesktopAudio
    monkeypatch.setattr(audio, "DesktopAudio", lambda **kwargs: desktop_audio(
        **kwargs, consent=consent, capture=lambda *_: captures.append(True),
    ))
    controller = Controller()
    device = SimpleNamespace(key=bytes(range(16)), name="test phone")
    endpoints = socket.socketpair()
    pc, phone = map(SocketStream, endpoints)

    def serve():
        with suppress(EOFError, ProtocolError):
            session(pc, device, controller, screen_snip=select)

    worker = threading.Thread(target=serve, daemon=True)
    worker.start()
    try:
        reader, writer = Reader(phone), Writer(phone)

        def receive(kind):
            deadline = monotonic() + 2
            while (frame := reader.until(reader.frame, deadline)).kind != kind:
                assert frame.kind != Kind.ERROR
            return frame.data

        challenge = reader.until(lambda: reader.exact(28), monotonic() + 2)
        nonce = bytes(range(16, 32))
        phone.write(auth_record(1, nonce, auth_tag(device.key, b"android", "rfcomm", challenge[4:20], nonce)))
        reader.until(lambda: reader.exact(28), monotonic() + 2)
        writer.send(Kind.HELLO, bytes((1, 8, CAP_INPUT | CAP_STATUS)))
        assert receive(Kind.HELLO)[1] == 8
        assert receive(Kind.STATUS) == b"\x00\x00"

        writer.send(audio.CONTROL, struct.pack("<BH", audio.START, 10))
        assert receive(audio.STATUS) == struct.pack("<HB", 10, audio.WAITING)
        assert consent_opened.wait(2)
        writer.send(Kind.SNIP_REQUEST, struct.pack("<H", 20))
        assert consent_cancelled.wait(2)
        writer.send(Kind.SNIP_REQUEST, struct.pack("<H", 21))
        assert receive(Kind.SNIP_STATUS) == struct.pack("<HB", 21, SnipStatus.BUSY)
        key_sequence = writer.seq
        writer.send(Kind.KEY, b"\x00\x04\x00")
        assert receive(Kind.ACK) == bytes((key_sequence, 0, 0))
        assert not selections
        if cancel_snip:
            writer.send(Kind.SNIP_CANCEL, struct.pack("<H", 20))
            assert receive(Kind.SNIP_STATUS) == struct.pack("<HB", 20, SnipStatus.CANCELLED)
        close_consent.set()
        assert receive(audio.STATUS) == struct.pack("<HB", 10, audio.DECLINED)
        if cancel_snip:
            assert not selections
            writer.send(Kind.SNIP_REQUEST, struct.pack("<H", 22))
        assert receive(Kind.SNIP_STATUS) == struct.pack("<HB", 22 if cancel_snip else 20, SnipStatus.CANCELLED)
        assert selections == [True]
        assert not captures and not controller.backend.events
    finally:
        close_consent.set()
        with suppress(OSError):
            endpoints[1].shutdown(socket.SHUT_WR)
        worker.join(2)
        for endpoint in endpoints:
            endpoint.close()
        controller.lane.close()
