import asyncio
import ctypes
import struct
import time
from contextlib import contextmanager
from datetime import datetime, timedelta, timezone
from types import SimpleNamespace

from pocketinput import desktop_media_volume as volume
from pocketinput.desktop_media import DesktopMedia
from pocketinput.desktop_media_native import Action, Player, Result, Snapshot, WindowsMedia, _seek_ticks


class FakeBackend:
    def __init__(self):
        self.calls = []

    async def snapshot(self):
        return Snapshot(True, 3, (Player(3, 18, 1, "Player", "Название"),), 7, 39, "Наушники (USB)")

    async def command(self, action, target, value):
        self.calls.append((action, target, value))
        return Result.APPLIED if target in (3, 7) else Result.GONE

    def close(self):
        pass


def next_frame(media):
    deadline = time.monotonic() + 1
    while time.monotonic() < deadline:
        if frame := media.poll():
            return frame
        time.sleep(0.005)
    raise AssertionError("Expected media frame")


def test_roster_and_acknowledgement_use_the_active_subscription():
    backend = FakeBackend()
    media = DesktopMedia(lambda: backend)
    subscribe = struct.pack("<I", 9)
    try:
        media.receive(0x3C, struct.pack("<IIBIB", 9, 1, Action.PAUSE, 3, 0))
        assert media.poll() is None
        media.receive(0x38, subscribe)
        assert next_frame(media) == (0x3A, struct.pack("<IIBBBI", 9, 3, 1, 1, 39, 7) + "Наушники (USB)".encode())
        kind, player = next_frame(media)
        assert kind == 0x3B
        assert player == struct.pack("<IIBBB", 9, 3, 18, 1, 6) + "PlayerНазвание".encode()
        command = struct.pack("<IIBIB", 9, 1, Action.PAUSE, 3, 0)
        media.receive(0x3C, command)
        media.receive(0x3C, command)
        assert next_frame(media) == (0x3D, struct.pack("<IIB", 9, 1, Result.APPLIED))
        assert backend.calls == [(Action.PAUSE, 3, 0)]
        media.receive(0x39, subscribe)
        media.receive(0x3C, struct.pack("<IIBIB", 9, 2, Action.PAUSE, 3, 0))
        assert media.poll() is None
        assert backend.calls == [(Action.PAUSE, 3, 0)]
    finally:
        media.close()


def test_a_closed_roster_cannot_leak_to_a_reopened_screen():
    media = DesktopMedia(FakeBackend)
    try:
        media.receive(0x38, struct.pack("<I", 5))
        assert next_frame(media)[0] == 0x3A
        media.receive(0x38, struct.pack("<I", 6))
        media.receive(0x39, struct.pack("<I", 5))
        assert next_frame(media) == (0x3A, struct.pack("<IIBBBI", 6, 3, 1, 1, 39, 7) + "Наушники (USB)".encode())
        assert next_frame(media)[1][:4] == struct.pack("<I", 6)
    finally:
        media.close()


def test_lock_drops_buffered_metadata_and_revokes_subscription():
    allowed = True
    backend = FakeBackend()
    media = DesktopMedia(lambda: backend, permitted=lambda: allowed)
    try:
        media.receive(0x38, struct.pack("<I", 12))
        assert next_frame(media)[0] == 0x3A
        allowed = False
        assert media.poll() is None
        media.receive(0x3C, struct.pack("<IIBIB", 12, 1, Action.PAUSE, 3, 0))
        allowed = True
        assert media.poll() is None
        assert not backend.calls
    finally:
        media.close()


def test_native_commands_recheck_presence_and_actual_capability():
    calls = []
    controls = SimpleNamespace(
        is_play_enabled=False, is_pause_enabled=False, is_play_pause_toggle_enabled=True,
        is_previous_enabled=False, is_next_enabled=False, is_playback_position_enabled=False,
    )
    info = SimpleNamespace(controls=controls, playback_status=SimpleNamespace(name="PLAYING"))

    async def toggle():
        calls.append("toggle")
        return True

    pinned = SimpleNamespace(
        get_playback_info=lambda: info,
        try_toggle_play_pause_async=toggle,
    )
    current = object()
    live = [pinned, current]
    backend = WindowsMedia.__new__(WindowsMedia)
    backend._sessions = SimpleNamespace(items=lambda: ((pinned, 3), (current, 4)))
    backend._manager = SimpleNamespace(get_sessions=lambda: live)
    assert asyncio.run(backend.command(Action.NEXT, 3, 0)) == Result.UNSUPPORTED
    assert asyncio.run(backend.command(Action.PAUSE, 3, 0)) == Result.APPLIED
    live.remove(pinned)
    assert asyncio.run(backend.command(Action.PAUSE, 3, 0)) == Result.GONE
    assert calls == ["toggle"]


def test_relative_seek_uses_current_position_rate_and_seekable_bounds():
    now = datetime(2026, 1, 1, tzinfo=timezone.utc)
    timeline = SimpleNamespace(
        position=timedelta(seconds=40),
        last_updated_time=now - timedelta(seconds=3),
        min_seek_time=timedelta(seconds=2),
        max_seek_time=timedelta(seconds=60),
    )
    info = SimpleNamespace(playback_status=SimpleNamespace(name="PLAYING"), playback_rate=2)
    assert _seek_ticks(timeline, info, -10, now) == 36 * 10_000_000
    assert _seek_ticks(timeline, info, 10, now) == 56 * 10_000_000
    timeline.position = timedelta(seconds=59)
    assert _seek_ticks(timeline, info, -10, now) == 50 * 10_000_000
    timeline.position = timedelta(seconds=9)
    info.playback_status.name = "PAUSED"
    assert _seek_ticks(timeline, info, -10, now) == 2 * 10_000_000


def test_core_audio_reads_friendly_name_and_refuses_a_changed_output(monkeypatch):
    endpoint_name = ctypes.create_unicode_buffer("Наушники (USB)")
    changed_volume = []

    def clear(value):
        return 0

    @contextmanager
    def endpoint():
        yield "current-id", ctypes.c_void_p(1), ctypes.c_void_p(2), SimpleNamespace(PropVariantClear=clear)

    def invoke(pointer, slot, result, types, *args):
        if pointer.value == 1 and slot == 4:
            ctypes.cast(args[1], ctypes.POINTER(ctypes.c_void_p))[0] = 3
        elif pointer.value == 3 and slot == 5:
            key = ctypes.cast(args[0], ctypes.POINTER(volume._PropertyKey)).contents
            assert key.property_id == 14
            property_value = ctypes.cast(args[1], ctypes.POINTER(volume._PropertyVariant)).contents
            property_value.type = 31
            property_value.data.pointer = ctypes.addressof(endpoint_name)
        elif pointer.value == 2 and slot == 9:
            ctypes.cast(args[0], ctypes.POINTER(ctypes.c_float))[0] = 0.62
        elif pointer.value == 2 and slot == 7:
            changed_volume.append(args[0])
        return 0

    monkeypatch.setattr(volume, "_default_endpoint", endpoint)
    monkeypatch.setattr(volume, "_call", invoke)
    assert volume.get_volume() == ("current-id", 62, "Наушники (USB)")
    assert not volume.set_volume("old-id", 31)
    assert changed_volume == []
    assert volume.set_volume("current-id", 31)
    assert changed_volume == [0.31]
