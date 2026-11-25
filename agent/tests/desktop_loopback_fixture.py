"""Synthetic native boundaries for the authenticated desktop-feature loopback tests."""

import time
from contextlib import ExitStack, contextmanager
from unittest.mock import patch

from pocketinput import desktop_audio, desktop_media, desktop_share
from pocketinput.desktop_media_native import Action, PAUSE, Playback, Player, Result, Snapshot


@contextmanager
def desktop_fixture():
    def consent(stopped, accept):
        time.sleep(0.4)
        if not stopped():
            accept()
        while not stopped():
            time.sleep(0.01)

    def capture(emit, stopped, ready):
        ready()
        while not stopped():
            emit(bytes(range(160)))
            time.sleep(0.01)

    class Players:
        async def snapshot(self):
            return Snapshot(available=True, current=3, players=(
                Player(3, PAUSE, Playback.PLAYING, "Loopback player", "Example lesson"),))

        async def command(self, action, target, value):
            return Result.APPLIED if (action, target) == (Action.PAUSE, 3) else Result.REJECTED

        def close(self):
            pass

    with ExitStack() as stack:
        audio, share, media = desktop_audio.DesktopAudio, desktop_share.DesktopShare, desktop_media.DesktopMedia
        stack.enter_context(patch.object(desktop_audio, "DesktopAudio", lambda **opts: audio(consent=consent, capture=capture, **opts)))
        stack.enter_context(patch.object(desktop_media, "DesktopMedia", lambda **opts: media(Players, **opts)))
        stack.enter_context(patch.object(desktop_share, "DesktopShare", lambda **opts: share(
            copy_text=lambda value, cancelled: value == "Pocket Input ✓" * 3000 and not cancelled(), **opts)))
        yield
