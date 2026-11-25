import struct
import sys
import threading
from io import BytesIO

import pytest
from PIL import Image

from pocketinput.desktop_share import BEGIN, CANCEL, CHECKPOINT, CHUNK, COMMIT, STATUS, DesktopShare, Result


def send(receiver, data, *, content=1, identity=41):
    receiver.receive(BEGIN, struct.pack("<HBI", identity, content, len(data)))
    assert receiver.poll() == (STATUS, struct.pack("<HIB", identity, 0, Result.READY))
    for start in range(0, len(data), 234):
        receiver.receive(CHUNK, struct.pack("<HI", identity, start) + data[start:start + 234])
    receiver.receive(CHECKPOINT, struct.pack("<HI", identity, len(data)))
    assert receiver.poll() == (STATUS, struct.pack("<HIB", identity, len(data), Result.RECEIVED))


def finish(receiver, identity=41):
    receiver.receive(COMMIT, struct.pack("<H", identity))
    if receiver.worker is not None:
        receiver.worker.join(timeout=2)
    return receiver.poll()


def test_text_is_copied_after_commit_only():
    copied = []
    receiver = DesktopShare(copy_text=lambda text, _: copied.append(text) or True)
    data = "Привет 👋 https://example.org\n".encode()
    send(receiver, data)
    assert not copied
    assert finish(receiver) == (STATUS, struct.pack("<HIB", 41, len(data), Result.COMPLETE))
    assert copied == [data.decode()]


def test_image_copy_uses_decoded_pixels():
    copied = []
    receiver = DesktopShare(copy_image=lambda image, _: copied.append(image.getpixel((0, 0))) or True)
    output = BytesIO()
    Image.new("RGBA", (3, 2), (10, 20, 30, 40)).save(output, "PNG")
    data = output.getvalue()
    send(receiver, data, content=2)
    assert finish(receiver) == (STATUS, struct.pack("<HIB", 41, len(data), Result.COMPLETE))
    assert copied == [(10, 20, 30, 40)]


def test_malformed_transfer_never_copies():
    copied = []
    receiver = DesktopShare(copy_text=lambda *_: copied.append(True))
    receiver.receive(BEGIN, struct.pack("<HBI", 41, 1, 5))
    receiver.poll()
    receiver.receive(CHUNK, struct.pack("<HI", 41, 1) + b"wrong")
    assert receiver.poll() == (STATUS, struct.pack("<HIB", 41, 0, Result.REJECTED))
    assert finish(receiver) is None
    assert not copied


def test_invalid_bytes_and_expired_or_cancelled_transfers_never_copy():
    copied = []
    now = [0.0]
    receiver = DesktopShare(clock=lambda: now[0], copy_text=lambda *_: copied.append(True))
    send(receiver, b"bad\x00text")
    assert finish(receiver) == (STATUS, struct.pack("<HIB", 41, 8, Result.REJECTED))
    send(receiver, b"hey", identity=42)
    receiver.receive(CANCEL, struct.pack("<H", 42))
    assert finish(receiver, 42) is None
    send(receiver, b"hey", identity=43)
    now[0] = 120.0
    assert finish(receiver, 43) == (STATUS, struct.pack("<HIB", 43, 3, Result.REJECTED))
    assert not copied


def test_revoking_permission_after_receipt_blocks_clipboard_write():
    copied = []
    allowed = [True]
    receiver = DesktopShare(permitted=lambda: allowed[0], copy_text=lambda *_: copied.append(True))
    send(receiver, b"hello")
    allowed[0] = False
    assert finish(receiver) == (STATUS, struct.pack("<HIB", 41, 5, Result.REJECTED))
    assert not copied


def test_disconnect_during_copy_invalidates_the_clipboard_job():
    entered = threading.Event()
    before_write = threading.Event()
    copied = []

    def write(text, cancelled):
        entered.set()
        assert before_write.wait(2)
        if cancelled():
            return False
        copied.append(text)
        return True

    receiver = DesktopShare(copy_text=write)
    send(receiver, b"hello")
    receiver.receive(COMMIT, struct.pack("<H", 41))
    assert entered.wait(2)
    receiver.close()
    before_write.set()
    receiver.worker.join(2)
    assert receiver.poll() is None
    assert not copied


@pytest.mark.skipif(sys.platform != "win32", reason="Windows clipboard API")
def test_real_clipboard_writer_sets_only_windows_text_or_image_formats(monkeypatch):
    from pocketinput import windows_snip_clipboard as clipboard

    items = {}
    recorded = []

    def allocate(value):
        items[len(items) + 1] = value
        return len(items)

    def install(format_id, handle):
        recorded.append((format_id, items[handle]))
        return True

    privacy = 49159
    png = 49160
    monkeypatch.setattr(clipboard, "CREATE_WINDOW", lambda *_: 100)
    monkeypatch.setattr(clipboard, "DESTROY", lambda _: None)
    monkeypatch.setattr(clipboard, "REGISTER_FORMAT", {clipboard.CLIPBOARD_EXCLUDE_FORMAT: privacy, "PNG": png}.get)
    monkeypatch.setattr(clipboard, "allocate", allocate)
    monkeypatch.setattr(clipboard, "open_clipboard", lambda owner: owner == 100)
    monkeypatch.setattr(clipboard, "EMPTY_CLIPBOARD", lambda: True)
    monkeypatch.setattr(clipboard, "CLOSE_CLIPBOARD", lambda: None)
    monkeypatch.setattr(clipboard, "SET_CLIPBOARD", install)
    assert clipboard.copy_text("Я\n🖱", lambda: False)
    assert recorded == [(privacy, bytes(4)), (clipboard.CF_UNICODETEXT, "Я\r\n🖱\x00".encode("utf-16-le"))]

    recorded.clear()
    with Image.new("RGBA", (3, 2), (0, 20, 40, 128)) as source:
        source.info["description"] = "private"
        assert clipboard.copy_shared_image(source, lambda: False)
    assert [format_id for format_id, _ in recorded] == [privacy, png, clipboard.CF_DIB]
    with Image.open(BytesIO(recorded[1][1])) as decoded:
        assert decoded.getpixel((0, 0)) == (0, 20, 40, 128)
        assert "description" not in decoded.info
