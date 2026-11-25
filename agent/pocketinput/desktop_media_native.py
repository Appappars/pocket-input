"""Windows media sessions and their supported controls."""

import asyncio
import math
from dataclasses import dataclass
from datetime import datetime, timedelta
from enum import IntEnum
from itertools import count, islice
from pathlib import PureWindowsPath

from .desktop_media_volume import get_volume, set_volume

MAX_PLAYERS = 32
NATIVE_ERRORS = (OSError, RuntimeError, ImportError)


class Action(IntEnum):
    PLAY = 1
    PAUSE = 2
    BACK = 3
    FORWARD = 4
    PREVIOUS = 5
    NEXT = 6
    VOLUME = 7


class Result(IntEnum):
    APPLIED = 0
    REJECTED = 1
    GONE = 2
    UNSUPPORTED = 3
    BUSY = 4
    UNCONFIRMED = 5


class Playback(IntEnum):
    UNKNOWN = 0
    PLAYING = 1
    PAUSED = 2
    STOPPED = 3


PLAY, PAUSE, SEEK, PREVIOUS, NEXT = 1, 2, 4, 8, 16
_COMMANDS = {
    Action.PLAY: (PLAY, "try_play_async"),
    Action.PAUSE: (PAUSE, "try_pause_async"),
    Action.PREVIOUS: (PREVIOUS, "try_skip_previous_async"),
    Action.NEXT: (NEXT, "try_skip_next_async"),
}


@dataclass(frozen=True)
class Player:
    id: int
    controls: int
    playback: int
    name: str
    title: str


@dataclass(frozen=True)
class Snapshot:
    available: bool = False
    current: int = 0
    players: tuple[Player, ...] = ()
    volume_id: int = 0
    volume: int = 255
    volume_name: str = ""


def _playback(info):
    return {
        "PLAYING": Playback.PLAYING,
        "PAUSED": Playback.PAUSED,
        "STOPPED": Playback.STOPPED,
    }.get(info.playback_status.name, Playback.UNKNOWN)


def _controls(session, info):
    controls = info.controls
    if controls is None:
        return 0, None
    supported = (PLAY * controls.is_play_enabled | PAUSE * controls.is_pause_enabled
                 | PREVIOUS * controls.is_previous_enabled | NEXT * controls.is_next_enabled)
    if controls.is_play_pause_toggle_enabled:
        playback = _playback(info)
        if playback == Playback.PLAYING:
            supported |= PAUSE
        elif playback in (Playback.PAUSED, Playback.STOPPED):
            supported |= PLAY
    if controls.is_playback_position_enabled:
        timeline = session.get_timeline_properties()
        if timeline is not None and timeline.min_seek_time < timeline.max_seek_time:
            return supported | SEEK, timeline
    return supported, None


def _seek_ticks(timeline, info, delta, now=None):
    position = timeline.position.total_seconds()
    if _playback(info) == Playback.PLAYING:
        updated = timeline.last_updated_time
        now = datetime.now(updated.tzinfo) if now is None else now
        elapsed = now - updated
        rate = info.playback_rate if info.playback_rate is not None else 1.0
        if timedelta(0) <= elapsed and updated.year > 1601 and math.isfinite(rate):
            position += elapsed.total_seconds() * rate
    start, end = timeline.min_seek_time.total_seconds(), timeline.max_seek_time.total_seconds()
    position = max(start, min(end, position))
    seconds = max(start, min(end, position + delta))
    return round(seconds * 10_000_000)


class WindowsMedia:
    def __init__(self):
        from winrt.runtime import ApartmentType, init_apartment, uninit_apartment
        from winrt.windows.media.control import GlobalSystemMediaTransportControlsSessionManager

        self._manager_type = GlobalSystemMediaTransportControlsSessionManager
        self._manager = None
        self._ids = count(1)
        self._sessions = {}
        self._app_names = {}
        self._endpoint = None
        self._volume_id = 0
        init_apartment(ApartmentType.MULTI_THREADED)
        self._uninit = uninit_apartment

    async def _live_sessions(self):
        if self._manager is None:
            self._manager = await asyncio.wait_for(self._manager_type.request_async(), 0.8)
        return self._manager.get_sessions()

    def _app_name(self, session):
        source = session.source_app_user_model_id
        if source in self._app_names:
            return self._app_names[source]
        try:
            from winrt.windows.applicationmodel import AppInfo

            name = AppInfo.get_from_app_user_model_id(source).display_info.display_name
        except (*NATIVE_ERRORS, AttributeError):
            name = ""
        if not name:
            path = PureWindowsPath(source)
            name = path.stem if path.suffix.lower() == ".exe" else source
        if len(self._app_names) >= MAX_PLAYERS * 2:
            self._app_names.clear()
        self._app_names[source] = name
        return name

    async def _describe(self, session, identity):
        try:
            name = self._app_name(session)
            info = session.get_playback_info()
            controls = _controls(session, info)[0] if info is not None else 0
            playback = _playback(info) if info is not None else Playback.UNKNOWN
        except NATIVE_ERRORS:
            return None
        try:
            properties = await asyncio.wait_for(session.try_get_media_properties_async(), 0.4)
            title = properties.title if properties is not None else ""
        except NATIVE_ERRORS:
            title = ""
        return Player(identity, controls, playback, name, title)

    async def snapshot(self):
        try:
            live = await self._live_sessions()
            current = self._manager.get_current_session()
            chosen = list(islice(live, MAX_PLAYERS))
            if current is not None and current not in chosen:
                chosen = [current, *chosen[:MAX_PLAYERS - 1]]
            sessions = {}
            for session in chosen:
                identity = self._sessions.get(session)
                sessions[session] = next(self._ids) if identity is None else identity
            self._sessions = sessions
            descriptions = await asyncio.gather(*(self._describe(session, identity)
                                                   for session, identity in sessions.items()))
            players = tuple(sorted((player for player in descriptions if player), key=lambda player: player.id))
            current_id = sessions.get(current, 0)
            if not any(player.id == current_id for player in players):
                current_id = 0
            available = True
        except NATIVE_ERRORS:
            self._sessions = {}
            available, current_id, players = False, 0, ()
        try:
            endpoint, volume, volume_name = get_volume()
            if endpoint != self._endpoint:
                self._endpoint, self._volume_id = endpoint, next(self._ids)
        except OSError:
            self._endpoint, self._volume_id, volume, volume_name = None, 0, 255, ""
        return Snapshot(available, current_id, players, self._volume_id, volume, volume_name)

    async def command(self, action, target, value):
        if action == Action.VOLUME:
            if self._endpoint is None or target != self._volume_id:
                return Result.GONE
            try:
                return Result.APPLIED if set_volume(self._endpoint, value) else Result.GONE
            except OSError:
                return Result.REJECTED
        session = next((session for session, identity in self._sessions.items() if identity == target), None)
        if session is None:
            return Result.GONE
        try:
            if session not in await self._live_sessions():
                return Result.GONE
            info = session.get_playback_info()
            if info is None:
                return Result.UNSUPPORTED
            supported, timeline = _controls(session, info)
            if action in (Action.BACK, Action.FORWARD):
                if not supported & SEEK:
                    return Result.UNSUPPORTED
                ticks = _seek_ticks(timeline, info, -10 if action == Action.BACK else 10)
                operation = session.try_change_playback_position_async(ticks)
            else:
                flag, method = _COMMANDS[action]
                if not supported & flag:
                    return Result.UNSUPPORTED
                if action == Action.PLAY and not info.controls.is_play_enabled:
                    method = "try_toggle_play_pause_async"
                if action == Action.PAUSE and not info.controls.is_pause_enabled:
                    method = "try_toggle_play_pause_async"
                operation = getattr(session, method)()
            return Result.APPLIED if await asyncio.wait_for(operation, 1.4) else Result.REJECTED
        except TimeoutError:
            return Result.UNCONFIRMED
        except NATIVE_ERRORS:
            return Result.REJECTED

    def close(self):
        self._sessions.clear()
        self._manager = None
        self._uninit()
