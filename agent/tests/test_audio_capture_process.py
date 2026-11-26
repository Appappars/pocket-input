import os
import threading
import time

import pytest

pytestmark = pytest.mark.skipif(os.name != "nt", reason="Windows capture lifetime job")


def signal_worker(channel, _pid):
    with channel:
        assert channel.recv_bytes() == b"G"
        channel.send_bytes(b"E\0Headphones")
        channel.send_bytes(b"R")
        channel.send_bytes(b"A" + bytes([34]) * 160)
        time.sleep(20)  # Simulate a driver stuck in its stop callback.


def crashing_worker(channel, _pid):
    assert channel.recv_bytes() == b"G"
    os._exit(7)


def test_synthetic_source_and_stalled_driver_stop_without_blocking_ui():
    from pocketinput.audio_capture_process import capture_isolated
    stop = threading.Event()
    calls = []
    def emit(block):
        calls.append(block)
        stop.set()
    start = time.monotonic()
    capture_isolated(emit, stop.is_set, lambda: calls.append("ready"),
                     worker=signal_worker, source_changed=lambda *data: calls.append(data))
    assert calls == [("endpoint", "Headphones", False), "ready", bytes([34]) * 160]
    assert time.monotonic() - start < 6


def test_abnormal_driver_exit_only_ends_this_stream():
    from pocketinput.audio_capture_process import capture_isolated
    with pytest.raises(OSError, match="worker ended"):
        capture_isolated(lambda _: pytest.fail("unexpected audio"), lambda: False,
                         lambda: pytest.fail("unexpected ready"), worker=crashing_worker)

def stalled_worker(channel, _pid):
    assert channel.recv_bytes() == b"G"
    time.sleep(20)


def test_stalled_initialization_reports_failure_and_closes_the_worker(monkeypatch):
    from pocketinput import audio_capture_process as backend
    monkeypatch.setattr(backend, "STARTUP_TIMEOUT", 0.4)
    with pytest.raises(OSError, match="timed out during startup"):
        backend.capture_isolated(lambda _: None, lambda: False, lambda: None, worker=stalled_worker)
