import struct

import pytest
from pocketinput.injector import (
    Event,
    InjectionFailure,
    Injector,
    Monitor,
    absolute_position,
)


class Backend:
    def __init__(self):
        self.events = []
        self.limit = None
        self.available = True

    def send(self, events):
        accepted = events if self.limit is None else events[:self.limit]
        self.events.extend(accepted)
        return len(accepted)

    def interactive(self):
        return self.available


def test_sendinput_partial_failure_releases_only_actually_pressed_key():
    backend = Backend()
    injector = Injector(backend)
    backend.limit = 1
    with pytest.raises(InjectionFailure):
        injector.key(b"\x00\x04\x00")
    backend.limit = None
    injector.release()
    assert backend.events == [Event("scan", 0x1E, 1), Event("scan", 0x1E)]


def test_cleanup_retries_when_interactive_desktop_returns():
    backend = Backend()
    injector = Injector(backend)
    injector.click(b"\x01\x01\x00\x01")
    backend.available = False
    with pytest.raises(InjectionFailure):
        injector.release()
    backend.available = True
    injector.release()
    assert backend.events == [Event("scan", 0x1D, 1), Event("button", 0, 1),
                              Event("button", 0), Event("scan", 0x1D)]


def test_absolute_position_accounts_for_negative_desktop_origin():
    monitors = [Monitor(0, 0, 1920, 1080, True), Monitor(-1280, -1024, 1280, 1024)]
    assert absolute_position(monitors, 1, 0, 0) == (0, 0)
    assert absolute_position(monitors, 0, 1919, 1079) == (65535, 65535)


def test_unicode_prints_lowercase_and_surrogates_after_suspending_modifiers():
    backend = Backend()
    injector = Injector(backend)
    injector.set_mods(1)
    injector.text("я🙂", "unicode")
    expected = [Event("scan", 0x1D, 1), Event("scan", 0x1D)]
    for (unit,) in struct.iter_unpack("<H", "я🙂".encode("utf-16-le")):
        expected.extend([Event("unicode", unit, 1), Event("unicode", unit)])
    assert backend.events == expected + [Event("scan", 0x1D, 1)]


def test_modified_wheel_restores_exact_prior_modifiers():
    backend = Backend()
    injector = Injector(backend)
    injector.set_mods(2)
    injector.wheel(b"\x00\xff\x01")
    assert backend.events == [Event("scan", 0x2A, 1), Event("scan", 0x1D, 1),
                              Event("wheel", -120), Event("scan", 0x1D)]
    assert injector.modifier_mask() == 2
