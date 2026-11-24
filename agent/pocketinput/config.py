from __future__ import annotations

import base64
import binascii
import ctypes
import os
import re
import tempfile
from ctypes import wintypes
from dataclasses import dataclass, field
from pathlib import Path
from threading import RLock

import yaml


class ConfigError(ValueError):
    pass


def normalize_address(value: str) -> str:
    if not isinstance(value, str):
        raise ConfigError("Invalid Bluetooth address")
    value = value.strip()
    if not re.fullmatch(r"(?:[0-9A-Fa-f]{12}|(?:[0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2})", value):
        raise ConfigError("Invalid Bluetooth address")
    digits = value.replace(":", "").upper()
    if digits in {"000000000000", "FFFFFFFFFFFF"}:
        raise ConfigError("Invalid Bluetooth address")
    return ":".join(digits[offset:offset + 2] for offset in range(0, 12, 2))


def parse_key(value: str) -> bytes:
    digits = "".join(value.split())
    if not re.fullmatch(r"[0-9A-Fa-f]{32}", digits):
        raise ConfigError("Expected the 32 hexadecimal characters shown on the phone")
    return bytes.fromhex(digits)


@dataclass(frozen=True)
class Device:
    name: str
    address: str
    key: bytes = field(repr=False)
    ble_address: str | None = None


@dataclass(frozen=True)
class Settings:
    devices: tuple[Device, ...] = ()
    selected: Device | None = None
    idle_lock_s: int = 600
    inject_method: str = "auto"
    pointer_speed: float = 1.0
    acceleration: float = 0.35
    sticky_timeout_s: float = 8.0
    backoff: tuple[float, ...] = (0.5, 1.0, 2.0, 4.0, 8.0)
    autostart: bool = False


class _DataBlob(ctypes.Structure):
    _fields_ = (("size", wintypes.DWORD), ("data", ctypes.POINTER(ctypes.c_ubyte)))


def _dpapi(data: bytes, *, protect: bool) -> bytes:
    if os.name != "nt":
        raise ConfigError("Bluetooth keys require Windows user protection")
    crypt32 = ctypes.WinDLL("crypt32", use_last_error=True)
    kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
    pointer = ctypes.POINTER(_DataBlob)
    function = crypt32.CryptProtectData if protect else crypt32.CryptUnprotectData
    function.argtypes = (pointer, ctypes.c_void_p, pointer, ctypes.c_void_p,
                         ctypes.c_void_p, wintypes.DWORD, pointer)
    function.restype = wintypes.BOOL
    free = kernel32.LocalFree
    free.argtypes = (ctypes.c_void_p,)
    free.restype = ctypes.c_void_p
    source_bytes = (ctypes.c_ubyte * len(data)).from_buffer_copy(data)
    source = _DataBlob(len(data), source_bytes)
    destination = _DataBlob()
    try:
        if not function(ctypes.byref(source), None, None, None, None, 1, ctypes.byref(destination)):
            raise ConfigError("Windows could not protect the Bluetooth key" if protect
                              else "Windows could not read the Bluetooth key for this user")
        return ctypes.string_at(destination.data, destination.size)
    finally:
        ctypes.memset(source.data, 0, source.size)
        if destination.data:
            ctypes.memset(destination.data, 0, destination.size)
            free(destination.data)


class _SettingsLoader(yaml.SafeLoader):
    def construct_mapping(self, node, deep=False):
        result = super().construct_mapping(node, deep=deep)
        if len(result) != len(node.value):
            raise ConfigError("Configuration has duplicate fields")
        return result


def _mapping(value, fields, label):
    if not isinstance(value, dict) or value.keys() - fields:
        raise ConfigError(f"Invalid configuration section {label}")
    return value


def _number(value, lower, upper, label, *, integer=False):
    allowed = (int,) if integer else (int, float)
    if type(value) not in allowed or not lower <= value <= upper:
        raise ConfigError(f"Invalid configuration value {label}")
    return value


def _device_name(name):
    if not isinstance(name, str):
        raise ConfigError("Invalid Bluetooth device name")
    name = name.strip()
    if not 1 <= len(name) <= 248 or any(not letter.isprintable() for letter in name):
        raise ConfigError("Invalid Bluetooth device name")
    return name


class ConfigStore:
    def __init__(self, path: Path | str | None = None):
        if path is None:
            appdata = os.environ.get("APPDATA")
            if not appdata:
                raise ConfigError("Windows AppData is unavailable")
            path = Path(appdata) / "PocketInput" / "agent.yaml"
        self.path = Path(path)
        self._lock = RLock()
        self._snapshot_bytes: bytes | None = None
        self._snapshot = Settings()

    def _read_bytes(self):
        try:
            with self.path.open("rb") as source:
                raw = source.read(262_145)
        except FileNotFoundError:
            return None
        except OSError:
            raise ConfigError("Could not read the agent configuration") from None
        if not 0 < len(raw) <= 262_144:
            raise ConfigError("Invalid configuration size")
        return raw

    @staticmethod
    def _parse_yaml(raw):
        if raw is None:
            return {"version": 1}
        try:
            return yaml.load(raw.decode("utf-8"), Loader=_SettingsLoader)
        except (UnicodeError, yaml.YAMLError, RecursionError):
            raise ConfigError("Invalid YAML configuration") from None

    def load(self) -> Settings:
        with self._lock:
            raw = self._read_bytes()
            if raw != self._snapshot_bytes:
                self._snapshot = self._parse(self._parse_yaml(raw))
                self._snapshot_bytes = raw
            return self._snapshot

    def _parse(self, data):
        data = _mapping(data, {"version", "selected", "devices", "input", "security", "transport", "autostart"},
                        "agent")
        if type(data.get("version")) is not int or data["version"] != 1:
            raise ConfigError("Unsupported configuration version")
        inputs = _mapping(data.get("input", {}), {"inject_method", "pointer_speed", "acceleration", "sticky_timeout_s"},
                          "input")
        security = _mapping(data.get("security", {}), {"idle_lock_s"}, "security")
        transport = _mapping(data.get("transport", {}), {"backoff"}, "transport")
        method = inputs.get("inject_method", "auto")
        if method not in ("auto", "unicode", "clipboard"):
            raise ConfigError("Invalid injection method")
        backoff = transport.get("backoff", list(Settings().backoff))
        if not isinstance(backoff, list) or not 1 <= len(backoff) <= 10:
            raise ConfigError("Invalid retry delays")
        retries = tuple(_number(delay, 0.1, 60, "backoff") for delay in backoff)
        autostart = data.get("autostart", False)
        if type(autostart) is not bool:
            raise ConfigError("Invalid startup setting")

        stored = data.get("devices", [])
        if not isinstance(stored, list) or len(stored) > 64:
            raise ConfigError("Invalid device list")
        devices = {}
        ble_addresses = set()
        for record in stored:
            _mapping(record, {"address", "ble_address", "key_dpapi", "name"}, "devices")
            address = normalize_address(record.get("address"))
            ble_address = record.get("ble_address")
            if ble_address is not None:
                ble_address = normalize_address(ble_address)
            effective_ble = ble_address or address
            if address in devices or effective_ble in ble_addresses:
                raise ConfigError("Duplicate Bluetooth device address")
            ble_addresses.add(effective_ble)
            name = _device_name(record.get("name"))
            encoded = record.get("key_dpapi")
            if not isinstance(encoded, str) or not 1 <= len(encoded) <= 8192:
                raise ConfigError("Invalid protected Bluetooth key")
            try:
                protected = base64.b64decode(encoded, validate=True)
            except (binascii.Error, ValueError):
                raise ConfigError("Invalid protected Bluetooth key") from None
            key = _dpapi(protected, protect=False)
            if len(key) != 16:
                raise ConfigError("Invalid protected Bluetooth key length")
            devices[address] = Device(name, address, key, ble_address)
        selected = data.get("selected")
        if selected is not None:
            selected = normalize_address(selected)
            if selected not in devices:
                raise ConfigError("Selected Bluetooth device is missing")
        return Settings(
            tuple(devices.values()), devices.get(selected),
            _number(security.get("idle_lock_s", 600), 60, 3600, "idle_lock_s", integer=True),
            method,
            _number(inputs.get("pointer_speed", 1.0), 0.2, 4.0, "pointer_speed"),
            _number(inputs.get("acceleration", 0.35), 0, 1, "acceleration"),
            _number(inputs.get("sticky_timeout_s", 8.0), 0.5, 60, "sticky_timeout_s"),
            retries, autostart,
        )

    def _write(self, data):
        settings = self._parse(data)
        contents = yaml.safe_dump(data, allow_unicode=True, sort_keys=False).encode("utf-8")
        temporary = None
        try:
            self.path.parent.mkdir(parents=True, exist_ok=True)
            with tempfile.NamedTemporaryFile(dir=self.path.parent, prefix="agent-", suffix=".tmp", delete=False) as output:
                temporary = Path(output.name)
                output.write(contents)
                output.flush()
                os.fsync(output.fileno())
            os.replace(temporary, self.path)
            temporary = None
        except OSError:
            raise ConfigError("Could not save the agent configuration") from None
        finally:
            if temporary is not None:
                try:
                    temporary.unlink(missing_ok=True)
                except OSError:
                    pass
        self._snapshot_bytes = contents
        self._snapshot = settings
        return settings

    def pair(self, name: str, address: str, key: bytes, ble_address: str | None = None, *,
             expected_trust: tuple[Device | None, Device | None] | None = None) -> Settings:
        address = normalize_address(address)
        ble_address = normalize_address(ble_address) if ble_address is not None else None
        if not isinstance(key, bytes) or len(key) != 16:
            raise ConfigError("Bluetooth key must be 16 bytes")
        record = {
            "address": address, "name": _device_name(name),
            "key_dpapi": base64.b64encode(_dpapi(key, protect=True)).decode("ascii"),
        }
        if ble_address is not None:
            record["ble_address"] = ble_address
        with self._lock:
            data = self._parse_yaml(self._read_bytes())
            current = self._parse(data)
            existing = next((device for device in current.devices if device.address == address), None)
            if expected_trust is not None and (current.selected, existing) != expected_trust:
                raise ConfigError("Bluetooth trust changed during pairing")
            devices = [entry for entry in data.get("devices", []) if normalize_address(entry["address"]) != address]
            data.update(devices=[*devices, record], selected=address)
            return self._write(data)

    def select(self, address: str) -> Settings:
        with self._lock:
            data = self._parse_yaml(self._read_bytes())
            self._parse(data)
            data["selected"] = normalize_address(address)
            return self._write(data)

    def revoke(self, address: str) -> Settings:
        address = normalize_address(address)
        with self._lock:
            data = self._parse_yaml(self._read_bytes())
            current = self._parse(data)
            data["devices"] = [entry for entry in data.get("devices", []) if normalize_address(entry["address"]) != address]
            if current.selected and current.selected.address == address:
                data["selected"] = None
            return self._write(data)

    def set_inject_method(self, method: str) -> Settings:
        with self._lock:
            data = self._parse_yaml(self._read_bytes())
            self._parse(data)
            data.setdefault("input", {})["inject_method"] = method
            return self._write(data)
