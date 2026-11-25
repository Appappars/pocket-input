import struct
import threading
import time

import pytest

from pocketinput.desktop_audio import (
    AUDIO, CONTROL, DECLINED, KEEP, NO_OUTPUT, PLAYING, START, STATUS, STOP, STOPPED, WAITING,
    DesktopAudio, MonoEncoder, NoRenderEndpoint,
)
from pocketinput.desktop_services import DesktopServices
from pocketinput.protocol import ProtocolError


def command(service, action, key=123):
    service.receive(CONTROL, struct.pack("<BH", action, key))


def status(service, phase):
    assert service.poll() == (STATUS, struct.pack("<HB", 123, phase))


def test_declined_local_permission_never_opens_an_audio_device():
    service = DesktopAudio(lambda: True, consent=lambda cancelled, allow: None,
                           capture=lambda *_: pytest.fail("capture accessed"))
    command(service, START)
    service.worker.join(1)
    status(service, WAITING)
    status(service, DECLINED)
    assert service.poll() is None


def test_missing_default_render_endpoint_is_reported_after_consent():
    def capture(*_):
        raise NoRenderEndpoint
    service = DesktopAudio(lambda: True, consent=lambda _, allow: allow(), capture=capture)
    command(service, START)
    service.worker.join(1)
    status(service, WAITING)
    status(service, NO_OUTPUT)


@pytest.mark.parametrize("end", ["stop", "lost_lease", "session_closed", "locked"])
def test_audio_ends_on_stop_or_lost_permission(end):
    now = [100.0]
    unlocked = threading.Event()
    unlocked.set()
    running = threading.Event()

    def consent(cancelled, allow):
        allow()
        while not cancelled():
            time.sleep(0.002)

    def capture(emit, cancelled, ready):
        ready()
        for i in range(20):
            emit(bytes([i]) * 160)
        running.set()
        while not cancelled():
            time.sleep(0.002)

    service = DesktopAudio(unlocked.is_set, consent=consent, capture=capture, clock=lambda: now[0])
    command(service, START)
    assert running.wait(1)
    status(service, WAITING)
    status(service, PLAYING)
    kind, block = service.poll()
    assert kind == AUDIO and struct.unpack("<HH", block[:4]) == (123, 8)
    command(service, STOP, 124)
    assert not service.stop.is_set()
    if end == "stop":
        command(service, STOP)
    elif end == "lost_lease":
        now[0] += 6
        command(service, KEEP)
        now[0] += 8
    elif end == "session_closed":
        service.close()
    else:
        unlocked.clear()
    service.worker.join(1)
    assert not service.worker.is_alive()
    status(service, STOPPED)
    assert service.poll() is None


def test_mono_encoder_converts_one_second_and_preserves_signal_polarity():
    encoder = MonoEncoder(2, 48000)
    raw = struct.pack("<hh", 10000, 10000) * 480 + struct.pack("<hh", -10000, -10000) * 480
    blocks = list(encoder.packets(raw * 50))
    assert len(blocks) == 100
    assert all(len(block) == 160 for block in blocks)
    assert blocks[0][0] & 0x80 and blocks[1][0] & 0x80 == 0


def test_desktop_dispatch_rejects_wrong_direction_and_revokes_handlers():
    permitted = True
    bus = DesktopServices(lambda: permitted)
    with pytest.raises(ProtocolError):
        bus.receive(STATUS, b"xx")
    bus.close()
    bus.receive(CONTROL, bytes([START, 1, 0]))
    assert not bus.services


def test_consent_requires_quiet_input_and_expired_lease_cannot_be_revived():
    now = [10]
    service = DesktopAudio(lambda: True, quiet=lambda: False, clock=lambda: now[0],
                           consent=lambda *_: pytest.fail("not a local interaction"))
    command(service, START)
    service.worker.join(1)
    status(service, WAITING)
    status(service, DECLINED)
    service.stop.clear()
    now[0] = service.deadline + 1
    command(service, KEEP)
    assert service.deadline < now[0]


def test_new_request_cannot_read_previous_audio_before_consent():
    prompt = threading.Event()
    service = DesktopAudio(lambda: True, consent=lambda *_: prompt.wait(1))
    service.audio.put((AUDIO, bytes(164)))
    command(service, START)
    status(service, WAITING)
    assert service.poll() is None
    prompt.set()
    service.worker.join(1)
