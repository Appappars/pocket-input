import socket
import struct
from collections import deque

import pytest
from pocketinput.protocol import (
    CAP_INPUT,
    CAP_TEXT,
    Error,
    Frame,
    Kind,
    ProtocolError,
    Reader,
    Sequencer,
    TextChunks,
    Writer,
    auth_record,
    auth_tag,
    authenticate,
)


class ScriptedStream:
    mode = "rfcomm"

    def __init__(self, chunks=(), transform=None):
        self.chunks = deque(chunks)
        self.written = []
        self.transform = transform

    def read(self, size):
        chunk = self.chunks.popleft()
        if isinstance(chunk, Exception):
            raise chunk
        if len(chunk) > size:
            self.chunks.appendleft(chunk[size:])
        return chunk[:size]

    def write(self, chunk):
        self.written.append(chunk)
        if self.transform:
            self.chunks.extend(self.transform(chunk))


def test_partial_stream_keeps_bytes_after_timeout():
    frame = Frame(Kind.MOVE, 0, b"\x00\xff")
    data = frame.encode()
    reader = Reader(ScriptedStream([data[:1], TimeoutError(), data[1:5], TimeoutError(), data[5:]]))
    for _ in range(2):
        with pytest.raises(socket.timeout):
            reader.frame()
    assert reader.frame() == frame


@pytest.mark.parametrize(("peer_minor", "max_minor", "common_minor"), [(i, 7, i) for i in range(1, 8)] + [(7, 6, 6)])
def test_auth_verifies_both_proofs_before_negotiated_hello(peer_minor, max_minor, common_minor):
    key = bytes(range(16))
    android = bytes(range(16, 32))
    windows = None

    def peer(data):
        nonlocal windows
        if data[:4] == bytes((0xA5, 1, 24, 0)):
            windows = data[4:20]
            return (auth_record(1, android, auth_tag(key, b"android", "rfcomm", windows, android)),)
        if data[:4] == bytes((0xA5, 1, 24, 2)):
            assert data[4:20] == windows
            assert data[20:] == auth_tag(key, b"windows", "rfcomm", windows, android)
            return (Frame(Kind.HELLO, 0, bytes((1, peer_minor, CAP_INPUT | CAP_TEXT))).encode(),)
        return ()

    stream = ScriptedStream(transform=peer)
    assert authenticate(stream, Reader(stream), Writer(stream), key, CAP_INPUT, Sequencer(),
                        max_minor=max_minor) == (CAP_INPUT, common_minor)
    assert len(stream.written) == 3
    assert stream.written[-1] == Frame(Kind.HELLO, 0, bytes((1, common_minor, CAP_INPUT))).encode()


def test_no_hello_when_peer_proof_is_wrong():
    stream = ScriptedStream([auth_record(1, bytes(16))])
    with pytest.raises(ProtocolError) as failure:
        authenticate(stream, Reader(stream), Writer(stream), bytes(16), CAP_INPUT, Sequencer())
    assert failure.value.code == Error.AUTH
    assert len(stream.written) == 1


def test_duplicate_ack_across_wrap_never_readmits_input():
    router = Sequencer()
    value = b"\x00\x00"
    for i in range(255):
        assert router.accept(Frame(Kind.MOVE, i, value)) == (True, None)
    click = Frame(Kind.BUTTON, 255, bytes(4))
    assert router.accept(click) == (True, None)
    assert router.accept(click) == (False, None)
    router.remember_ack(click, b"\xff\x00\x00")
    assert router.accept(Frame(Kind.MOVE, 0, value)) == (True, None)
    assert router.accept(click) == (False, b"\xff\x00\x00")
    with pytest.raises(ProtocolError):
        router.accept(Frame(Kind.BUTTON, 255, b"\x01\x01\x00\x00"))


def test_text_preserves_surrogate_pairs_and_rejects_nonmonotone_offsets():
    chunks = TextChunks()
    assert chunks.feed(struct.pack("<BHHB", 0, 0x0416, 0xD83D, 0), 3) is None
    assert chunks.feed(struct.pack("<BHHB", 2, 0xDE42, 0x6F22, 1), 4) == "Ж🙂漢"
    assert chunks.feed(struct.pack("<BHHB", 0, 0x0416, 0, 0), 5) is None
    with pytest.raises(ProtocolError):
        chunks.feed(struct.pack("<BHHB", 2, 0x6F22, 0, 1), 6)


def test_header_error_stops_parser_without_guessing_boundary():
    reader = Reader(ScriptedStream([b"\x01\x01\x07\x00Excess!"]))
    with pytest.raises(ProtocolError) as failure:
        reader.frame()
    assert failure.value.code == Error.LENGTH
