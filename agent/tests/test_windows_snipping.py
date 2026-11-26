import ctypes as ct
import struct
import sys
from threading import Event as ThreadEvent
from time import monotonic, sleep
from types import SimpleNamespace

import pytest
from PIL import Image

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


@pytest.mark.skipif(sys.platform != "win32", reason="Windows GDI")
def test_gdi_captures_only_the_selected_rectangle_from_a_fake_display(monkeypatch):
    from pocketinput import windows_snip as snip

    width, height = 35, 29
    header = snip.BitmapHeader(size=ct.sizeof(snip.BitmapHeader), width=width, height=-height,
                               planes=1, bits=32)
    source = snip.CREATE_DC(None)
    pixels = ct.c_void_p()
    bitmap = snip.CREATE_BITMAP(source, ct.byref(header), 0, ct.byref(pixels), None, 0)
    assert source and bitmap and pixels.value
    previous = snip.SELECT_OBJECT(source, bitmap)
    assert previous
    colors = bytes(v for y in range(height) for x in range(width) for v in (x, y, x + y, 0))
    ct.memmove(pixels, colors, len(colors))
    bit_blt = snip.BIT_BLT
    monkeypatch.setattr(snip, "GET_DC", lambda _window: source)
    monkeypatch.setattr(snip, "RELEASE_DC", lambda _window, _source: None)

    def copy_fake_display(dest, dx, dy, output_width, output_height, dc, x, y, mode):
        assert (dx, dy, output_width, output_height, dc, x, y, mode) == (0, 0, 11, 7, source, -13, -9, snip.SCREEN_COPY)
        return bit_blt(dest, dx, dy, output_width, output_height, dc, x + 20, y + 20, 0x00CC0020)

    monkeypatch.setattr(snip, "BIT_BLT", copy_fake_display)
    try:
        image = snip.capture_box((-13, -9, -2, -2))
        assert image.size == (11, 7)
        assert image.getpixel((0, 0)) == (18, 11, 7)
        assert image.getpixel((10, 6)) == (34, 17, 17)
    finally:
        snip.SELECT_OBJECT(source, previous)
        snip.DELETE_OBJECT(bitmap)
        snip.DELETE_DC(source)


@pytest.mark.skipif(sys.platform != "win32", reason="Windows picker")
@pytest.mark.parametrize("clipboard", ["ready", "busy", "cancelled"])
def test_picker_is_destroyed_before_capture_and_clipboard_contention_preserves_result(monkeypatch, clipboard):
    from pocketinput import windows_snip as snip

    events = []
    cancelled = ThreadEvent()
    selected = (-20, 15, 160, 80)
    image = object()
    monitors = [object()]

    def destroy():
        events.append("destroy")
        if clipboard == "cancelled":
            cancelled.set()

    class Root:
        def withdraw(self):
            events.append("withdraw")

        def destroy(self):
            destroy()

    def selection():
        events.append("selection")
        return selected

    def flush():
        events.append("flush")
        return 0

    def capture_box(box):
        assert box == selected
        events.append("capture")
        return image

    def copy_selection(selected_image, is_cancelled):
        assert selected_image is image and not is_cancelled()
        events.append("clipboard")
        return clipboard == "ready"

    monkeypatch.setattr(snip.tk, "Tk", Root)
    monkeypatch.setattr(snip, "AreaSelector", lambda *_: SimpleNamespace(select=selection))
    monkeypatch.setattr(snip, "FLUSH_COMPOSITOR", flush)
    monkeypatch.setattr(snip, "active_monitors", lambda: monitors)
    monkeypatch.setattr(snip, "capture_box", capture_box)
    monkeypatch.setattr(snip, "copy_selection", copy_selection)
    result = snip.WindowsScreenSnip(snip.select_area)(monitors, cancelled.is_set)
    if clipboard == "cancelled":
        assert result is None and events == ["withdraw", "selection", "destroy"]
    else:
        assert result is image and events == ["withdraw", "selection", "destroy", "flush", "capture", "clipboard"]


@pytest.mark.skipif(sys.platform != "win32", reason="Windows clipboard API")
@pytest.mark.parametrize("can_open", [False, True])
def test_clipboard_contains_only_the_selected_bitmap_and_privacy_option(monkeypatch, can_open):
    from pocketinput import windows_snip_clipboard as clipboard

    bitmap = Image.new("RGB", (1, 2), (1, 2, 3))
    bitmap.putpixel((0, 0), (11, 12, 13))
    buffers = []
    calls = []

    def allocate(data):
        buffers.append(data)
        return len(buffers)

    def install(kind, handle):
        calls.append((kind, handle))
        return handle

    monkeypatch.setattr(clipboard, "CREATE_WINDOW", lambda *_: 117)
    monkeypatch.setattr(clipboard, "DESTROY", lambda owner: calls.append(("destroy", owner)))
    monkeypatch.setattr(clipboard, "REGISTER_FORMAT", lambda name: 49159 if name == clipboard.CLIPBOARD_EXCLUDE_FORMAT else 0)
    monkeypatch.setattr(clipboard, "allocate", allocate)
    monkeypatch.setattr(clipboard, "GLOBAL_FREE", lambda handle: calls.append(("free", handle)))
    monkeypatch.setattr(clipboard, "open_clipboard", lambda owner: owner == 117 and can_open)
    monkeypatch.setattr(clipboard, "EMPTY_CLIPBOARD", lambda: calls.append("empty") or True)
    monkeypatch.setattr(clipboard, "CLOSE_CLIPBOARD", lambda: calls.append("close"))
    monkeypatch.setattr(clipboard, "SET_CLIPBOARD", install)
    assert clipboard.copy_selection(bitmap, lambda: False) == can_open
    header = clipboard.BitmapHeader.from_buffer_copy(buffers[0])
    assert (header.width, header.height, header.bits) == (1, 2, 24)
    assert buffers[0][header.size:] == bytes((3, 2, 1, 0, 13, 12, 11, 0))
    assert buffers[1] == bytes(4)
    if can_open:
        assert calls == ["empty", (49159, 2), (clipboard.CF_DIB, 1), "close", ("destroy", 117)]
    else:
        assert calls == [("free", 1), ("free", 2), ("destroy", 117)]


@pytest.mark.skipif(sys.platform != "win32", reason="Windows picker")
def test_disconnected_session_does_not_wait_indefinitely_for_previous_picker(monkeypatch):
    from pocketinput import windows_snip as snip

    selector = snip.WindowsScreenSnip()
    monkeypatch.setattr(snip.tk, "Tk", lambda: pytest.fail("A cancelled request must not show the selector"))
    cancelled = ThreadEvent()
    worker = ThreadEvent()

    def start():
        assert selector([], cancelled.is_set) is None
        worker.set()

    with selector.selector:
        from threading import Thread

        thread = Thread(target=start, daemon=True)
        thread.start()
        cancelled.set()
        assert worker.wait(2)
    thread.join(1)


def _synthetic_selection(_monitors, _cancelled, output):
    with output:
        output.send_bytes(struct.pack("<4i", -20, 15, 160, 80))


def _failed_selection(_monitors, _cancelled, _output):
    raise SystemExit(41)


def _hung_selection(_monitors, _cancelled, _output):
    sleep(15)


@pytest.mark.skipif(sys.platform != "win32", reason="Windows isolated picker")
def test_selection_result_arrives_from_isolated_child_without_screen_capture(monkeypatch):
    from pocketinput import windows_snip as snip

    monkeypatch.setattr(snip, "_select_in_child", _synthetic_selection)
    assert snip.select_in_process([], lambda: False) == (-20, 15, 160, 80)


@pytest.mark.skipif(sys.platform != "win32", reason="Windows isolated picker")
def test_selector_failure_does_not_abort_the_agent(monkeypatch, caplog):
    from pocketinput import windows_snip as snip

    monkeypatch.setattr(snip, "_select_in_child", _failed_selection)
    with pytest.raises(OSError, match="ended without a result"):
        snip.select_in_process([], lambda: False)
    assert "screen_selector_failed exit=41" in caplog.text


@pytest.mark.skipif(sys.platform != "win32", reason="Windows isolated picker")
def test_cancel_ends_unresponsive_child_without_capture(monkeypatch):
    from pocketinput import windows_snip as snip

    monkeypatch.setattr(snip, "_select_in_child", _hung_selection)
    deadline = monotonic() + 0.25
    assert snip.select_in_process([], lambda: monotonic() >= deadline) is None
    assert monotonic() < deadline + 5
