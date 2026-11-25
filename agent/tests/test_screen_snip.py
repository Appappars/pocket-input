import struct
import threading
import time
from io import BytesIO
from random import Random

import pytest
from PIL import Image

from pocketinput.protocol import SNIP_CHUNK_BYTES, Frame, Kind, ProtocolError, Reader, Writer
from pocketinput.screen_snip import MAX_BYTES, MAX_PIXELS, MAX_SIDE, SnipStatus, SnipTransfer, encode_png


class RecordingStream:
    def __init__(self):
        self.messages = []
        self.bulk_sizes = []

    def write(self, data):
        self.messages.append(bytes(data))

    def write_bulk(self, data):
        self.bulk_sizes.append(len(data))
        self.write(data)

    def frames(self):
        reader = Reader(BytesIO(b"".join(self.messages)))
        while True:
            try:
                frame = reader.frame()
            except EOFError:
                return
            frame.validate()
            yield frame


def test_sends_the_selected_png_in_bounded_batches_with_sequenced_records():
    image = Image.frombytes("RGB", (190, 180), Random(2026).randbytes(190 * 180 * 3))
    image.info["icc_profile"] = b"metadata must not travel with the selection"
    stream = RecordingStream()
    writer = Writer(stream)
    writer.seq = 251
    transfer = SnipTransfer(lambda _monitors, _cancelled: image, [], lambda: True)
    transfer.request(writer, 3124, active=True)
    assert transfer.active.finished.wait(2)
    while transfer.active is not None:
        transfer.pump(writer, time.monotonic())
    begin, *chunks, end = list(stream.frames())
    identity, size = struct.unpack("<HI", begin.data)
    assert begin.kind == Kind.SNIP_BEGIN and identity == 3124
    assert (end.kind, end.data) == (Kind.SNIP_STATUS, struct.pack("<HB", identity, SnipStatus.COMPLETE))
    assert len(stream.bulk_sizes) > 1 and max(stream.bulk_sizes) <= 4 * 1024
    assert [f.seq for f in (begin, *chunks, end)] == [(251 + n) % 256 for n in range(len(chunks) + 2)]
    selected_id = struct.pack("<H", identity)
    assert all(f.kind == Kind.SNIP_CHUNK and f.data[:2] == selected_id for f in chunks)
    assert all(1 <= len(f.data[2:]) <= SNIP_CHUNK_BYTES for f in chunks)
    payload = b"".join(f.data[2:] for f in chunks)
    assert len(payload) == size
    with Image.open(BytesIO(payload)) as decoded:
        assert decoded.format == "PNG" and decoded.mode == "RGB" and not decoded.info
        assert decoded.size == image.size and decoded.tobytes() == image.tobytes()


def test_png_fits_the_pixel_and_wire_budgets():
    size = (1400, 1000)
    noisy = Image.frombytes("RGB", size, Random(11).randbytes(size[0] * size[1] * 3))
    image = encode_png(noisy, lambda: False)
    assert 0 < len(image) <= MAX_BYTES
    with Image.open(BytesIO(image)) as decoded:
        width, height = decoded.size
        assert width < size[0] and height < size[1]
    image = encode_png(Image.new("RGB", (4500, 2200)), lambda: False)
    with Image.open(BytesIO(image)) as decoded:
        width, height = decoded.size
        assert max(width, height) <= MAX_SIDE and width * height <= MAX_PIXELS


@pytest.mark.parametrize("action", ["phone_cancel", "lock", "disconnect"])
def test_cancelled_windows_work_cannot_publish_a_late_result(action):
    armed = threading.Event()
    return_image = threading.Event()
    permission = threading.Event()
    permission.set()

    def select(_monitors, cancelled):
        armed.set()
        assert return_image.wait(2) and cancelled()
        return Image.new("RGB", (10, 10))

    stream = RecordingStream()
    writer = Writer(stream)
    transfer = SnipTransfer(select, [], permission.is_set)
    transfer.request(writer, 101, active=True)
    try:
        assert armed.wait(2)
        transfer.request(writer, 102, active=True)
        transfer.cancel(102)
        transfer.pump(writer, time.monotonic())
        assert transfer.active.identity == 101
        if action == "phone_cancel":
            transfer.cancel(101)
        elif action == "lock":
            permission.clear()
        else:
            transfer.close()
        transfer.pump(writer, time.monotonic())
    finally:
        return_image.set()
        transfer.worker.join(2)
    transfer.pump(writer, time.monotonic())
    statuses = [(102, SnipStatus.BUSY)]
    if action != "disconnect":
        statuses.append((101, SnipStatus.CANCELLED))
    assert list(stream.frames()) == [Frame(Kind.SNIP_STATUS, seq, struct.pack("<HB", *status))
                                      for seq, status in enumerate(statuses)]


def test_only_screenshot_chunks_accept_an_extended_payload():
    frame = Frame(Kind.SNIP_CHUNK, 0, bytes(SNIP_CHUNK_BYTES + 2))
    assert Reader(BytesIO(frame.encode())).frame() == frame
    for kind, size in ((Kind.SNIP_CHUNK, 2), (Kind.SNIP_CHUNK, SNIP_CHUNK_BYTES + 3), (Kind.NOOP, 7)):
        with pytest.raises(ProtocolError):
            Frame(kind, 0, bytes(size)).encode()
