import socket
import struct
import threading
from collections import Counter
from contextlib import suppress
from time import monotonic
from types import SimpleNamespace

import pytest
from pocketinput.injector import Event, Injector, Monitor
from pocketinput.pairing import PAIR_READY
from pocketinput.protocol import (
    CAP_INPUT,
    CAP_POINTER,
    CAP_POINTER_FEEDBACK,
    CAP_POINTER_LIVE,
    CAP_POINTER_OPTICAL,
    CAP_POINTER_SPATIAL,
    CAP_STATUS,
    CAP_TEXT,
    Error,
    Frame,
    Kind,
    PointerState,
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


@pytest.mark.parametrize("minor", [5, 6])
def test_practice_targets_require_protocol_minor_six(minor):
    controller = Controller()
    controller.backend.monitors = lambda: [Monitor(0, 0, 1920, 1080, True, ("monitor",), 0)]
    shown = []
    controller.marker.show = lambda *point: shown.append(point)
    device = SimpleNamespace(key=bytes(range(16)), name="practice")
    endpoints = socket.socketpair()
    pc, phone = map(SocketStream, endpoints)

    def serve():
        with suppress(EOFError, ProtocolError):
            session(pc, device, controller)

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
        writer.send(Kind.HELLO, bytes((1, minor, CAP_INPUT | CAP_POINTER | CAP_STATUS)))
        assert receive(Kind.HELLO)[1] == minor
        receive(Kind.GEOMETRY)
        writer.send(Kind.CAL_RESTORE, bytes(2))
        assert receive(Kind.ACK) == b"\x01\x00\x00"
        writer.send(Kind.CAL_BEGIN, b"\x05\x00")
        if minor == 5:
            assert receive(Kind.ERROR) == bytes((Error.TYPE, Kind.CAL_BEGIN))
            assert not shown
        else:
            assert receive(Kind.ANCHOR) == struct.pack("<HHBB", 518, 291, 0, 10)
            assert receive(Kind.ACK) == b"\x02\x00\x00"
            assert shown == [(518, 291)]
    finally:
        with suppress(OSError):
            endpoints[1].shutdown(socket.SHUT_WR)
        worker.join(2)
        for endpoint in endpoints:
            endpoint.close()
        controller.lane.close()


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
        challenge = reader.until(lambda: reader.exact(28), monotonic() + 2)
        win_nonce = challenge[4:20]
        android_nonce = bytes(range(16, 32))
        phone.write(auth_record(1, android_nonce, auth_tag(key, b"android", "rfcomm", win_nonce, android_nonce)))
        proof = reader.until(lambda: reader.exact(28), monotonic() + 2)
        assert proof[20:] == auth_tag(key, b"windows", "rfcomm", win_nonce, android_nonce)
        assert controller.backend.events == []

        writer.send(Kind.HELLO, bytes((1, 1, CAP_INPUT | CAP_TEXT | CAP_STATUS)))
        assert reader.frame().kind == Kind.HELLO
        assert reader.frame().kind == Kind.STATUS
        assert reader.frame().kind == Kind.HEARTBEAT
        assert controller.lane.pointer_state is None

        def ack(sequence):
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


@pytest.mark.parametrize(("feedback", "live"), [(False, False), (True, False), (True, True), (False, True)])
def test_pointer_calibration_confirms_applied_movement_only_to_capable_peer(feedback, live):
    controller = Controller()
    controller.marker.show = lambda _x, _y: None
    device = SimpleNamespace(key=bytes(range(16)), name="test phone")

    def serve():
        with suppress(EOFError):
            session(pc, device, controller)

    endpoints = socket.socketpair()
    pc, phone = map(SocketStream, endpoints)
    write = pc.write
    movement_receipts = []

    def record_movement_receipt(data):
        if len(data) == 6 and data[1] == Kind.POINTER_STATUS and data[4] == PointerState.MOVEMENT_APPLIED:
            movement_receipts.append(monotonic())
        write(data)

    pc.write = record_movement_receipt
    worker = threading.Thread(target=serve, daemon=True)
    worker.start()
    try:
        reader, writer = Reader(phone), Writer(phone)

        def expect(kind, payload=None):
            deadline = monotonic() + 1
            while (message := reader.until(reader.frame, deadline)).kind == Kind.HEARTBEAT:
                pass
            assert message.kind == kind
            if payload is not None:
                assert message.data == payload

        def pointer_status(state):
            if feedback:
                expect(Kind.POINTER_STATUS, bytes((state, 0)))

        challenge = reader.until(lambda: reader.exact(28), monotonic() + 2)
        windows_nonce, android_nonce = challenge[4:20], bytes(range(16, 32))
        phone.write(auth_record(1, android_nonce, auth_tag(device.key, b"android", "rfcomm", windows_nonce, android_nonce)))
        reader.until(lambda: reader.exact(28), monotonic() + 2)
        caps = CAP_INPUT | CAP_STATUS | CAP_POINTER
        if feedback:
            caps |= CAP_POINTER_FEEDBACK
        if live:
            caps |= CAP_POINTER_LIVE
        writer.send(Kind.HELLO, bytes((1, 1, caps)))
        expect(Kind.HELLO)
        expect(Kind.STATUS, b"\x00\x00")
        expect(Kind.GEOMETRY)
        pointer_status(PointerState.NEEDS_CALIBRATION)

        writer.send(Kind.CAL_BEGIN, b"\x00\x00")
        expect(Kind.ANCHOR)
        expect(Kind.ACK, b"\x01\x00\x00")
        pointer_status(PointerState.CALIBRATING)
        for step in range(4):
            writer.send(Kind.CAL_CORNER, bytes((step, 0, 0, 0, 0)))
            expect(Kind.ANCHOR)
            expect(Kind.ACK, bytes((step + 2, 0, 0)))
        writer.send(Kind.CAL_END, b"\x00\x00\x00")
        expect(Kind.ACK, b"\x06\x00\x00")
        pointer_status(PointerState.READY)
        assert controller.backend.events == [Event("absolute", 32785, 32798)]
        assert movement_receipts == []

        writer.send(Kind.ABS, struct.pack("<HHBB", 1919, 1079, 0, 0))
        pointer_status(PointerState.MOVEMENT_APPLIED)
        writer.send(Kind.ABS, struct.pack("<HHBB", 1900, 1079, 0, 0))
        if feedback and live:
            pointer_status(PointerState.MOVEMENT_APPLIED)
            assert len(movement_receipts) == 2
            assert movement_receipts[1] - movement_receipts[0] >= 0.5
            with pytest.raises(TimeoutError):
                deadline = monotonic() + 0.6
                while (frame := reader.until(reader.frame, deadline)).kind == Kind.HEARTBEAT:
                    pass
                pytest.fail(f"Unexpected idle frame {frame.kind}")
        writer.send(Kind.KEY, b"\x00\x04\x00")
        expect(Kind.ACK, b"\x09\x00\x00")
        assert controller.backend.events[1] == Event("absolute", 65535, 65535)

        controller.reason = 3
        expect(Kind.STATUS, b"\x01\x03")
        assert controller.lane.pointer_update is None
        assert len(movement_receipts) == (2 if feedback and live else int(feedback))
    finally:
        with suppress(OSError):
            endpoints[1].shutdown(socket.SHUT_WR)
        worker.join(1)
        endpoints[1].close()
        endpoints[0].close()
        controller.lane.close()


@pytest.mark.parametrize(("medium", "offered", "feedback"),
                         [("rfcomm", True, True), ("rfcomm", False, True), ("rfcomm", True, False), ("ble", True, True)])
@pytest.mark.parametrize(("mode", "minor"), [(2, 1), (3, 1), (4, 1), (4, 2), (4, 4)])
def test_reference_marker_acknowledges_without_anchor_and_hides_on_lock(medium, offered, feedback, mode, minor):
    negotiated = medium == "rfcomm" and offered and feedback
    controller = Controller()
    controller.backend.monitors = lambda: [Monitor(-2560, -1440, 2560, 1440, True)]
    shown = []
    hidden = threading.Event()

    def show_spatial(x, y, side):
        shown.append((x, y, side))
        hidden.clear()

    controller.marker.show_spatial = show_spatial
    controller.marker.show_optical = show_spatial
    controller.marker.hide = hidden.set
    device = SimpleNamespace(key=bytes(range(16)), name="test phone")
    endpoints = socket.socketpair()
    pc, phone = map(SocketStream, endpoints)
    pc.mode = phone.mode = medium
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

        def next_frame():
            deadline = monotonic() + 1
            while (frame := reader.until(reader.frame, deadline)).kind == Kind.HEARTBEAT:
                pass
            return frame

        def expect(kind, payload):
            frame = next_frame()
            assert (frame.kind, frame.data) == (kind, payload)

        challenge = reader.until(lambda: reader.exact(28), monotonic() + 2)
        windows_nonce, android_nonce = challenge[4:20], bytes(range(16, 32))
        phone.write(auth_record(1, android_nonce, auth_tag(device.key, b"android", medium, windows_nonce, android_nonce)))
        reader.until(lambda: reader.exact(28), monotonic() + 2)
        caps = CAP_INPUT | CAP_STATUS | CAP_POINTER
        option = CAP_POINTER_SPATIAL if mode == 2 else CAP_POINTER_OPTICAL
        if feedback:
            caps |= CAP_POINTER_FEEDBACK
        if offered:
            caps |= option
        writer.send(Kind.HELLO, bytes((1, minor, caps)))
        hello = next_frame()
        assert hello.kind == Kind.HELLO
        assert hello.data[1] == minor
        assert bool(hello.data[2] & option) == (medium == "rfcomm")
        expect(Kind.STATUS, b"\x00\x00")
        if medium == "rfcomm":
            if minor >= 4:
                expect(Kind.DISPLAY_ORIGIN, struct.pack("<BiB", 0, -2560, 0))
                expect(Kind.DISPLAY_ORIGIN, struct.pack("<BiB", 0, -1440, 1))
            assert next_frame().kind == Kind.GEOMETRY
            if feedback:
                expect(Kind.POINTER_STATUS, bytes((PointerState.NEEDS_CALIBRATION, 0)))

        begin = bytes((min(mode, 3), 0))
        writer.send(Kind.CAL_BEGIN, begin)
        if not negotiated:
            expect(Kind.ERROR, bytes((Error.TYPE, Kind.CAL_BEGIN)))
            worker.join(1)
            assert errors == [Error.TYPE]
            assert not shown
            return

        expect(Kind.ACK, b"\x01\x00\x00")
        expect(Kind.POINTER_STATUS, bytes((PointerState.CALIBRATING, 0)))
        assert shown == [(-1520, -960, 480)]
        assert not hidden.is_set()
        if mode == 4:
            writer.send(Kind.CAL_BEGIN, b"\x04\x00")
            if minor == 1:
                expect(Kind.ERROR, bytes((Error.TYPE, Kind.CAL_BEGIN)))
                worker.join(1)
                assert errors == [Error.TYPE]
                assert hidden.wait(1)
                return
            expect(Kind.ACK, b"\x02\x00\x00")
            expect(Kind.POINTER_STATUS, bytes((PointerState.READY, 0)))
            assert shown == [(-1520, -960, 480)]
            assert not hidden.is_set()
            writer.send(Kind.ABS, struct.pack("<HHBB", 2559, 1439, 0, 1))
            expect(Kind.POINTER_STATUS, bytes((PointerState.MOVEMENT_APPLIED, 0)))
            writer.send(Kind.BUTTON, b"\x01\x01\x00\x00")
            expect(Kind.ACK, b"\x04\x00\x00")
            point = Event("absolute", 65535, 65535)
            assert controller.backend.events == [point, point, Event("button", 0, 1)]
            writer.send(Kind.CAL_END, b"\x01\x00\x00")
            expect(Kind.ACK, b"\x05\x00\x00")
            expect(Kind.POINTER_STATUS, bytes((PointerState.NEEDS_CALIBRATION, 0)))
            assert hidden.is_set()
            assert controller.backend.events[-1] == Event("button", 0)
            writer.send(Kind.CAL_BEGIN, b"\x03\x00")
            expect(Kind.ACK, b"\x06\x00\x00")
            expect(Kind.POINTER_STATUS, bytes((PointerState.CALIBRATING, 0)))
            writer.send(Kind.CAL_BEGIN, b"\x04\x00")
            expect(Kind.ACK, b"\x07\x00\x00")
            expect(Kind.POINTER_STATUS, bytes((PointerState.READY, 0)))
            with controller.lane.condition:
                controller.lane.session.calibration_deadline = 0
                controller.lane.condition.notify()
            expect(Kind.POINTER_STATUS, bytes((PointerState.OPTICAL_EXPIRED, 0)))
            assert hidden.is_set()
            writer.send(Kind.CAL_END, b"\x01\x00\x00")
            expect(Kind.ACK, b"\x08\x00\x00")
            expect(Kind.POINTER_STATUS, bytes((PointerState.NEEDS_CALIBRATION, 0)))
            return
        writer.send(Kind.CAL_END, bytes(3) if mode == 2 else b"\x01\x00\x00")
        expect(Kind.ACK, b"\x02\x00\x00")
        complete = PointerState.READY if mode == 2 else PointerState.NEEDS_CALIBRATION
        expect(Kind.POINTER_STATUS, bytes((complete, 0)))
        assert hidden.is_set()

        if mode == 2:
            writer.send(Kind.ABS, struct.pack("<HHBB", 2559, 1439, 0, 0))
            expect(Kind.POINTER_STATUS, bytes((PointerState.MOVEMENT_APPLIED, 0)))
            assert controller.backend.events == [Event("absolute", 65535, 65535)]
        else:
            assert not controller.backend.events
        writer.send(Kind.CAL_BEGIN, begin)
        expect(Kind.ACK, bytes((4 if mode == 2 else 3, 0, 0)))
        expect(Kind.POINTER_STATUS, bytes((PointerState.CALIBRATING, 0)))
        assert not hidden.is_set()
        controller.reason = 3
        expect(Kind.STATUS, b"\x01\x03")
        assert hidden.wait(1)
        assert not errors
    finally:
        with suppress(OSError):
            endpoints[1].shutdown(socket.SHUT_WR)
        worker.join(1)
        for endpoint in endpoints:
            endpoint.close()
        controller.lane.close()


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
        challenge = reader.until(lambda: reader.exact(28), monotonic() + 2)
        windows_nonce, android_nonce = challenge[4:20], bytes(range(16, 32))
        phone.write(auth_record(1, android_nonce, auth_tag(key, b"android", "rfcomm", windows_nonce, android_nonce)))
        reader.until(lambda: reader.exact(28), monotonic() + 2)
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
