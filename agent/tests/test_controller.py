from types import SimpleNamespace
from unittest.mock import Mock, patch

import pytest

from pocketinput import controller
from pocketinput.config import Device, Settings
from pocketinput.controller import Controller
from pocketinput.protocol import Error, ProtocolError


@pytest.fixture
def connection_worker(monkeypatch):
    phone = Device("Test phone", "12:34:56:78:90:AB", bytes(16))
    settings = Settings(devices=(phone,), selected=phone)
    monkeypatch.setattr(controller, "InputLane", Mock())
    with patch.object(Controller, "_run"):
        application = Controller(Mock(load=Mock(return_value=settings)), Mock(), Mock(), Mock())

    clock = SimpleNamespace(now=0.0)
    monkeypatch.setattr(controller, "time", SimpleNamespace(monotonic=lambda: clock.now))

    def wait(seconds):
        clock.now += seconds

    monkeypatch.setattr(application, "_wait", wait)
    try:
        yield application, clock
    finally:
        application.close()


@pytest.mark.parametrize(("ble_duration", "authenticated", "next_rfcomm"), [
    (1.0, False, 7.5),
    (5.0, False, 8.5),
    (5.0, True, 9.0),
])
def test_next_rfcomm_retry_after_ble(connection_worker, monkeypatch, ble_duration, authenticated, next_rfcomm):
    application, clock = connection_worker
    attempts = []

    def connect(_device, mode):
        attempts.append((mode, clock.now))
        if mode == "ble":
            clock.now += ble_duration
            if authenticated:
                return Mock()
        if len(attempts) == 5:
            application._stop.set()
        raise TimeoutError

    application.connect = connect
    monkeypatch.setattr(controller, "session", lambda *_args, **_kwargs: application.authenticated("Phone", "ble"))
    application._run()

    assert attempts == [("rfcomm", 0.0), ("rfcomm", 0.5), ("rfcomm", 1.5),
                        ("ble", 3.5), ("rfcomm", next_rfcomm)]


def test_invalid_key_keeps_authentication_cooldown(connection_worker, monkeypatch):
    application, clock = connection_worker
    attempts = []

    def connect(_device, mode):
        attempts.append((mode, clock.now))
        if len(attempts) == 4:
            application._stop.set()
        return Mock()

    application.connect = connect
    monkeypatch.setattr(controller, "session", Mock(side_effect=ProtocolError(Error.AUTH)))
    application._run()

    assert attempts == [("rfcomm", 0.0), ("rfcomm", 2.0), ("rfcomm", 4.0), ("rfcomm", 64.0)]
