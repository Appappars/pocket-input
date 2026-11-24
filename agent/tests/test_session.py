import socket
import struct
import threading
from collections import Counter
from contextlib import suppress
from types import SimpleNamespace

import pytest
from pocketinput.injector import Event, Injector, Monitor
from pocketinput.pairing import PAIR_READY
from pocketinput.protocol import (
    CAP_INPUT,
    CAP_STATUS,
    CAP_TEXT,
    Error,
    Frame,
    Kind,
    ProtocolError,
    Reader,
    Writer,
    auth_record,
    auth_tag,
)
from pocketinput.session import InputLane, session


class SocketStream:
    mode = "rfcomm"

    def __init__(self, endpoint):
        self.endpoint = endpoint
        endpoint.settimeout(0.03)

    def read(self, size):
        return self.endpoint.recv(size)

    def write(self, data):
        self.endpoint.sendall(data)


class MonitorBackend:
    def __init__(self):
        self.events = []

    def interactive(self):
        return True

    def monitors(self):
        return [Monitor(0, 0, 1920, 1080, True)]

    def send(self, events):
        self.events.extend(events)
        return len(events)


class Controller:
    def __init__(self):
        self.backend = MonitorBackend()
        self.marker = SimpleNamespace(hide=lambda: None)
        self.lane = InputLane(Injector(self.backend), self.marker)
        self.settings = SimpleNamespace(sticky_timeout_s=8, idle_lock_s=600, inject_method="auto",
                                        pointer_speed=1, acceleration=0)
        self.counters = Counter()
        self.reason = 0

    def count(self, name):
        self.counters[name] += 1

    def reload(self, _device):
        return self.settings

    def authenticated(self, _name, _mode):
        pass

    def link_state(self, _reason):
        pass

    def cancelled(self):
        return False

    def lock_reason(self):
        return self.reason

    def idle_lock(self):
        self.reason = 1


def test_bluetooth_session_delivers_unicode_once_and_releases_owned_input_on_eof():
    controller = Controller()
    key = bytes(range(16))
    device = SimpleNamespace(key=key, name="test phone")
    done = threading.Event()

    def serve(stream):
        try:
            session(stream, device, controller)
        except EOFError:
            done.set()

    # The paired sockets model the ordered byte stream without opening Bluetooth or injecting input.
    ends = socket.socketpair()
    try:
        pc, phone = map(SocketStream, ends)
        thread = threading.Thread(target=serve, args=(pc,), daemon=True)
        thread.start()
        reader, writer = Reader(phone), Writer(phone)
        challenge = reader.exact(28)
        win_nonce = challenge[4:20]
        android_nonce = bytes(range(16, 32))
        phone.write(auth_record(1, android_nonce, auth_tag(key, b"android", "rfcomm", win_nonce, android_nonce)))
        proof = reader.exact(28)
        assert proof[20:] == auth_tag(key, b"windows", "rfcomm", win_nonce, android_nonce)
        assert controller.backend.events == []

        writer.send(Kind.HELLO, bytes((1, 1, CAP_INPUT | CAP_TEXT | CAP_STATUS)))
        assert reader.frame().kind == Kind.HELLO
        assert reader.frame().kind == Kind.STATUS
        assert reader.frame().kind == Kind.HEARTBEAT

        def ack(sequence):
            from time import monotonic
            deadline = monotonic() + 1
            while (message := reader.until(reader.frame, deadline)).kind != Kind.ACK:
                pass
            assert message.data == bytes((sequence, 0, 0))

        writer.send(Kind.BUTTON, b"\x01\x01\x00\x00")
        ack(1)
        text = Frame(Kind.TEXT, 2, struct.pack("<BHHB", 0, 0x0436, 0, 1))
        writer.send(text.kind, text.data)
        ack(2)
        phone.write(text.encode())
        ack(2)
        ends[1].shutdown(socket.SHUT_RDWR)
        assert done.wait(1)
        thread.join(1)
    finally:
        for endpoint in ends:
            endpoint.close()
        controller.lane.close()

    assert controller.backend.events == [
        Event("button", 0, 1), Event("unicode", 0x0436, 1), Event("unicode", 0x0436), Event("button", 0),
    ]


def test_pause_revokes_input_while_a_clipboard_provider_is_blocked():
    controller = Controller()
    started = threading.Event()
    resume = threading.Event()
    attempted = threading.Event()

    def paste(_text, send_paste, _allowed):
        started.set()
        if resume.wait(1):
            try:
                send_paste()
            finally:
                attempted.set()

    controller.backend.paste = paste
    lane = controller.lane
    controller.settings.inject_method = "clipboard"
    assert lane.enable(controller.settings, [])
    lane.submit(Frame(Kind.TEXT, 0, struct.pack("<BHHB", 0, 0x0436, 0, 1)), controller.settings)
    try:
        assert started.wait(1)
        lane.disable()
        assert not lane.enabled()
    finally:
        resume.set()
        lane.close()
    assert attempted.is_set()
    assert controller.backend.events == []


@pytest.mark.parametrize("send_ready", [True, False])
def test_new_pair_waits_for_phone_storage_confirmation(send_ready):
    controller = Controller()
    key = bytes(range(16))
    device = SimpleNamespace(key=key, name="test phone")
    confirmed = threading.Event()
    errors = []

    def serve(stream):
        try:
            session(stream, device, controller, confirm_pairing=confirmed.set)
        except ProtocolError as error:
            errors.append(error.code)
        except EOFError:
            pass

    endpoints = socket.socketpair()
    pc, phone = map(SocketStream, endpoints)
    worker = threading.Thread(target=serve, args=(pc,), daemon=True)
    worker.start()
    try:
        reader, writer = Reader(phone), Writer(phone)
        challenge = reader.exact(28)
        windows_nonce, android_nonce = challenge[4:20], bytes(range(16, 32))
        phone.write(auth_record(1, android_nonce, auth_tag(key, b"android", "rfcomm", windows_nonce, android_nonce)))
        reader.exact(28)
        writer.send(Kind.HELLO, bytes((1, 1, CAP_INPUT | CAP_STATUS)))
        assert reader.frame().kind == Kind.HELLO
        assert not confirmed.is_set()
        if send_ready:
            writer.send(Kind.NOOP, PAIR_READY)
            assert reader.frame().kind == Kind.STATUS
            assert confirmed.is_set()
        else:
            writer.send(Kind.KEY, b"\x00\x04\x00")
            worker.join(1)
            assert not confirmed.is_set()
            assert errors == [Error.AUTH]
            assert controller.backend.events == []
    finally:
        with suppress(OSError):
            endpoints[1].shutdown(socket.SHUT_WR)
        worker.join(1)
        endpoints[1].close()
        endpoints[0].close()
        controller.lane.close()
