"""Test peer for PointerLoopbackTest. Records input instead of calling Win32."""

import select
import socket
import sys
from contextlib import suppress
from pathlib import Path
from types import SimpleNamespace

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from pocketinput.injector import Injector, Monitor
from pocketinput.session import InputLane, session


class Stream:
    mode = "rfcomm"

    def __init__(self, socket_):
        self.socket = socket_
        self.socket.settimeout(0.03)

    def read(self, size):
        return self.socket.recv(size)

    def read_ready(self):
        return bool(select.select([self.socket], [], [], 0)[0])

    def write(self, data):
        self.socket.sendall(data)


class RecordingBackend:
    def __init__(self):
        self.events = []

    def monitors(self):
        return [
            Monitor(0, 0, 1920, 1080, True, ("loopback-primary",), 0),
            Monitor(-1280, -120, 1280, 1024, False, ("loopback-secondary",), 0),
        ]

    def interactive(self):
        return True

    def send(self, events):
        self.events.extend(events)
        return len(events)


class Controller:
    def __init__(self):
        self.backend = RecordingBackend()
        self.marker = SimpleNamespace(
            show=lambda _x, _y: None,
            show_spatial=lambda _x, _y, _size: None,
            show_optical=lambda _x, _y, _size: None,
            hide=lambda: None,
        )
        self.lane = InputLane(Injector(self.backend), self.marker)
        self.settings = SimpleNamespace(sticky_timeout_s=8, idle_lock_s=600, pointer_speed=1.0, acceleration=0.0)

    def reload(self, _device):
        return self.settings

    def authenticated(self, _name, _mode):
        pass

    def link_state(self, _reason):
        pass

    def count(self, _name):
        pass

    def cancelled(self):
        return False

    def lock_reason(self):
        return 0


def synthetic_snip(_monitors, _cancelled):
    import hashlib
    from PIL import Image

    # Enough incompressible pixels to wrap the one-byte frame sequence twice.
    size = (320, 150)
    pixels = hashlib.shake_256(b"Pocket Input snip test").digest(size[0] * size[1] * 3)
    return Image.frombytes("RGB", size, pixels)


def main(port):
    controller = Controller()
    device = SimpleNamespace(key=bytes(range(16)), name="synthetic phone")
    try:
        with socket.create_connection(("127.0.0.1", port), timeout=5) as connection, suppress(EOFError, ConnectionResetError):
            if "--desktop" in sys.argv[2:]:
                from desktop_loopback_fixture import desktop_fixture
                with desktop_fixture():
                    session(Stream(connection), device, controller, screen_snip=synthetic_snip)
            elif "--simulate-snip" in sys.argv[2:]:
                session(Stream(connection), device, controller, screen_snip=synthetic_snip)
            else:
                session(Stream(connection), device, controller)
    finally:
        controller.lane.close()
    for event in controller.backend.events:
        if event.kind == "absolute":
            print(f"ABS {event.x} {event.y}")
        elif event.kind == "move":
            print(f"MOVE {event.x} {event.y}")
        elif event.kind == "button":
            print(f"BTN {event.x} {event.y}")


if __name__ == "__main__":
    main(int(sys.argv[1]))
