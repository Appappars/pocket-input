"""Desktop features scoped to a single authenticated, unlocked RFCOMM connection."""

from .protocol import Error, ProtocolError


class DesktopServices:
    def __init__(self, permitted, quiet=lambda: True, *, controls=None, audio_permitted=None):
        self.controls = controls
        self._audio_permitted = audio_permitted or permitted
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

    def audio_permitted(self):
        return not self.closed and self._audio_permitted()

    def pause_input(self):
        for name in ("share", "media"):
            service = self.services.pop(name, None)
            if service is not None:
                service.close()

    def receive(self, kind, data):
        if not (self.audio_permitted() if kind == 0x40 else self.permitted()):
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
                options = ({"consent": self.controls.consent, "source_changed": self.controls.source_changed}
                           if self.controls else {})
                service = DesktopAudio(permitted=self.audio_permitted,
                                       quiet=lambda: (self.controls and self.controls.local_offer) or self.quiet(),
                                       **options)
            self.services[group] = service
        if group == "audio" and self.controls:
            self.controls.receive(self.services[group], data)
        else:
            self.services[group].receive(kind, data)

    def pump(self, writer):
        sent = False
        if self.controls and self.audio_permitted():
            self.controls.pump(writer, self.services.get("audio"))
        if self.services:
            for name, service in self.services.items():
                permitted = self.audio_permitted if name == "audio" else self.permitted
                if not permitted():
                    continue
                for _ in range(8):
                    packet = service.poll()
                    if packet is None:
                        break
                    if not permitted():
                        return sent
                    if self.controls and name == "audio":
                        self.controls.observe(*packet)
                    writer.send(*packet)
                    sent = True
        return sent

    def close(self):
        self.closed = True
        if self.controls:
            self.controls.close()
        for service in self.services.values():
            service.close()
        self.services.clear()
