"""Desktop features scoped to a single authenticated, unlocked RFCOMM connection."""

from .protocol import Error, ProtocolError


class DesktopServices:
    def __init__(self, permitted, quiet=lambda: True):
        self._permitted = permitted
        self.quiet = quiet
        self.closed = False
        self.services = {}

    @property
    def awaiting_local(self):
        audio = self.services.get("audio")
        return audio is not None and audio.awaiting_local.is_set()

    def prepare_snip(self):
        audio = self.services.get("audio")
        if audio is not None:
            audio.cancel_pending_consent()
        return not self.awaiting_local

    def permitted(self):
        return not self.closed and self._permitted()

    def receive(self, kind, data):
        if not self.permitted():
            return
        if 0x30 <= kind <= 0x34:
            group = "share"
        elif 0x38 <= kind <= 0x39 or kind == 0x3C:
            group = "media"
        elif kind == 0x40:
            group = "audio"
        else:
            raise ProtocolError(Error.TYPE, kind)
        if group not in self.services:
            if group == "share":
                from .desktop_share import DesktopShare
                service = DesktopShare(permitted=self.permitted)
            elif group == "media":
                from .desktop_media import DesktopMedia
                service = DesktopMedia(permitted=self.permitted)
            else:
                from .desktop_audio import DesktopAudio
                service = DesktopAudio(permitted=self.permitted, quiet=self.quiet)
            self.services[group] = service
        self.services[group].receive(kind, data)

    def pump(self, writer):
        sent = False
        if self.services and self.permitted():
            for service in self.services.values():
                for _ in range(8):
                    packet = service.poll()
                    if packet is None:
                        break
                    if not self.permitted():
                        return sent
                    writer.send(*packet)
                    sent = True
        return sent

    def close(self):
        self.closed = True
        for service in self.services.values():
            service.close()
        self.services.clear()
