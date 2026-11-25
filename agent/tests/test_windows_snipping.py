from pocketinput.injector import Event, Injector
from pocketinput.input_session import InputSession
from pocketinput.protocol import Frame, Kind
from test_injector import Backend


def test_windows_snipping_packets_press_and_release_win_shift_and_s():
    backend = Backend()
    injector = Injector(backend)
    session = InputSession(injector, [], None)
    injector.set_mods(0x08)
    injector.expire_mods(float("inf"), timeout=10)
    backend.events.clear()

    for kind, payload in (
        (Kind.MODS, b"\x00\xff"),
        (Kind.KEY, b"\x0a\x16\x00"),
        (Kind.MODS, b"\x00\xff"),
    ):
        session.handle(Frame(kind, 0, payload), None)

    assert backend.events == [
        Event("scan", 0x2A, 1),
        Event("scan", 0xE05B, 1),
        Event("scan", 0x1F, 1),
        Event("scan", 0x1F),
        Event("scan", 0x2A),
        Event("scan", 0xE05B),
    ]
    assert not injector.held
