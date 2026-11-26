import struct
import threading
import time
from http.client import HTTPConnection
from urllib.parse import urlsplit

import pytest

from pocketinput.desktop_audio import (
    AUDIO, CHOOSE_TAB, CONTROL, DECLINED, KEEP, PLAYING, START, STATUS, STOP, STOPPED, WAITING,
    DesktopAudio, MonoEncoder, NoRenderEndpoint, capture_output,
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


def test_missing_windows_audio_prompts_for_a_browser_tab_after_consent():
    failed = threading.Event()
    def capture(*_):
        failed.set()
        raise NoRenderEndpoint
    def consent(cancelled, allow):
        allow()
        assert failed.wait(1)
        while service.status.qsize() < 2 and not cancelled():
            time.sleep(0.002)
    service = DesktopAudio(lambda: True, consent=consent, capture=capture)
    command(service, START)
    service.worker.join(1)
    status(service, WAITING)
    status(service, CHOOSE_TAB)
    status(service, STOPPED)


def test_missing_default_offers_a_tab_until_native_audio_contains_signal(monkeypatch):
    from pocketinput import audio_capture_process

    waiting, signal, delivered = (threading.Event() for _ in range(3))
    sources = []
    silent = bytes([127, 255]) * 80
    audible = bytes([34]) * 160

    def capture(emit, cancelled, ready, *, source_changed):
        source_changed("system", "", True)
        ready()
        emit(silent)
        waiting.set()
        if signal.wait(1) and not cancelled():
            emit(audible)
            delivered.set()
        while not cancelled():
            time.sleep(0.002)

    def consent(cancelled, allow):
        allow()
        while not cancelled():
            time.sleep(0.002)

    monkeypatch.setattr(audio_capture_process, "capture_isolated", capture)
    service = DesktopAudio(lambda: True, consent=consent, source_changed=lambda *data: sources.append(data))
    command(service, START)
    try:
        assert waiting.wait(1)
        status(service, WAITING)
        status(service, CHOOSE_TAB)
        assert sources == [("system", "", True)]
        assert service.poll() is None
        signal.set()
        assert delivered.wait(1)
        status(service, PLAYING)
        assert service.poll() == (AUDIO, struct.pack("<HH", 123, 0) + audible)
    finally:
        command(service, STOP)
        service.worker.join(2)
    status(service, STOPPED)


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


def test_system_mix_preserves_browser_samples_without_opening_a_render_device():
    seen = []
    ready = []
    def mix(submit, cancelled, opened):
        opened()
        submit(struct.pack("<hh", 8000, 8000) * 441)
    capture_output(seen.append, lambda: False, lambda: ready.append(True), mix=mix,
                   endpoint=lambda *_: pytest.fail("unexpected endpoint access"))
    assert ready == [True] and len(seen) == 1
    assert len(seen[0]) == 160 and seen[0][0] != 255


@pytest.mark.parametrize("opened,stopped,expected", [(False, False, 1), (False, True, 0), (True, False, 0)])
def test_render_fallback_is_only_opened_for_an_unsupported_live_request(opened, stopped, expected):
    attempted = []
    def mix(submit, cancelled, ready):
        if opened:
            ready()
        raise OSError("source unavailable")
    def run():
        capture_output(None, lambda: stopped, lambda: None, mix=mix, endpoint=lambda *_: attempted.append(True))
    if opened:
        with pytest.raises(OSError):
            run()
    else:
        run()
    assert len(attempted) == expected


@pytest.mark.parametrize("missing", [True, False])
def test_unavailable_loopback_reports_only_a_confirmed_missing_default(monkeypatch, missing):
    from pocketinput import desktop_media_volume

    sources = []

    def unavailable(*_):
        raise OSError("Process loopback unavailable")

    def no_loopback(*_):
        raise NoRenderEndpoint

    monkeypatch.setattr(desktop_media_volume, "get_render_source", lambda: ("", missing))
    with pytest.raises(NoRenderEndpoint):
        capture_output(None, lambda: False, pytest.fail, mix=unavailable, endpoint=no_loopback,
                       source_changed=lambda *data: sources.append(data))
    assert sources == ([("endpoint", "", True)] if missing else [])


def test_browser_tab_takes_over_the_live_audio_session_and_stops_with_the_phone():
    opened, native_ready, native_stopped = (threading.Event() for _ in range(3))
    browser = []
    def consent(cancelled, allow):
        choose_tab = allow()
        assert native_ready.wait(1)
        browser.append(urlsplit(choose_tab()))
        opened.set()
        while not cancelled():
            time.sleep(0.002)
    def system(emit, cancelled, ready):
        ready()
        emit(bytes([17]) * 160)
        native_ready.set()
        while not cancelled():
            time.sleep(0.002)
        native_stopped.set()

    service = DesktopAudio(lambda: True, consent=consent, capture=system)
    command(service, START)
    try:
        assert opened.wait(2)
        status(service, WAITING)
        status(service, PLAYING)
        url = browser[0]
        client = HTTPConnection(url.hostname, url.port, timeout=1)
        try:
            tone = struct.pack("<h", 10000) * 1600
            client.request("POST", "/audio", body=tone, headers={
                "Origin": f"http://{url.netloc}", "X-Pocket-Token": url.fragment,
            })
            assert client.getresponse().status == 204
        finally:
            client.close()
        assert native_stopped.wait(1)
        status(service, PLAYING)
        expected = list(MonoEncoder(1, 16000).packets(tone))
        for index, block in enumerate(expected, 1):
            assert service.poll() == (AUDIO, struct.pack("<HH", 123, index) + block)
        assert service.poll() is None
    finally:
        command(service, STOP)
        service.worker.join(2)
    assert not service.worker.is_alive()
    status(service, STOPPED)
