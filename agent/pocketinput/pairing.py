"""Short-lived enrollment of one Bluetooth phone chosen in the Windows UI."""

import secrets
import time
from dataclasses import dataclass, field

from .config import Device

PAIRING_TTL = 180
PAIR_READY = b"PI"
QR_PREFIX = "pocketinput:pair:v1:"


@dataclass(eq=False)
class PairingAttempt:
    device: Device = field(repr=False)
    previous_trust: tuple[Device | None, Device | None] = field(repr=False)
    deadline: float
    state: str = "pending"

    @classmethod
    def start(cls, name, address, ble_address, previous_trust):
        device = Device(name, address, secrets.token_bytes(16), ble_address)
        return cls(device, previous_trust, time.monotonic() + PAIRING_TTL)

    @property
    def payload(self):
        return QR_PREFIX + self.device.key.hex()

    @property
    def manual_code(self):
        secret = self.device.key.hex()
        return " ".join(secret[index:index + 4] for index in range(0, len(secret), 4))
