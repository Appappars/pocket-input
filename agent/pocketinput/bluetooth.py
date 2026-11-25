from __future__ import annotations

import asyncio
import ctypes
import logging
import os
import select
import socket
import struct
import threading
from concurrent.futures import TimeoutError as FutureTimeout
from contextlib import suppress
from ctypes import wintypes
from dataclasses import dataclass
from typing import Protocol
from uuid import UUID

from .config import Device, normalize_address

SERVICE_UUID = "30b802f1-ee7a-4d5c-8b8f-ab600a5b9181"
BLE_RX_UUID = "30b802f2-ee7a-4d5c-8b8f-ab600a5b9181"
BLE_TX_UUID = "30b802f3-ee7a-4d5c-8b8f-ab600a5b9181"
READ_TIMEOUT = 0.04
BULK_WRITE_TIMEOUT = 0.18
CONNECT_TIMEOUT = 5.0
BLE_WRITE_TIMEOUT = 1.5
BLE_PORTION = 20
BLE_RECEIVE_LIMIT = 4096
AF_BTH = 32
BTHPROTO_RFCOMM = 3
SO_BTH_AUTHENTICATE = ctypes.c_int(0x80000001).value
SO_BTH_ENCRYPT = 2
WSAEWOULDBLOCK = 10035
ERROR_NO_MORE_ITEMS = 259


class Stream(Protocol):
    mode: str

    def read(self, max_bytes: int) -> bytes: ...
    def write(self, data: bytes) -> None: ...
    def close(self) -> None: ...


@dataclass(frozen=True)
class PairedDevice:
    name: str
    address: str


class _DeviceSearch(ctypes.Structure):
    _fields_ = (("size", wintypes.DWORD), ("authenticated", wintypes.BOOL),
                ("remembered", wintypes.BOOL), ("unknown", wintypes.BOOL),
                ("connected", wintypes.BOOL), ("inquiry", wintypes.BOOL),
                ("timeout", ctypes.c_ubyte), ("radio", wintypes.HANDLE))


class _SystemTime(ctypes.Structure):
    _fields_ = tuple((field, wintypes.WORD) for field in (
        "year", "month", "day_of_week", "day", "hour", "minute", "second", "milliseconds"))


class _DeviceInfo(ctypes.Structure):
    _fields_ = (("size", wintypes.DWORD), ("address", ctypes.c_uint64),
                ("class_of_device", wintypes.ULONG), ("connected", wintypes.BOOL),
                ("remembered", wintypes.BOOL), ("authenticated", wintypes.BOOL),
                ("last_seen", _SystemTime), ("last_used", _SystemTime),
                ("name", wintypes.WCHAR * 248))


def paired_devices() -> tuple[PairedDevice, ...]:
    if os.name != "nt":
        raise OSError("Bluetooth device enumeration requires Windows")
    platform = ctypes.WinDLL("bthprops.cpl", use_last_error=True)
    first = platform.BluetoothFindFirstDevice
    first.argtypes = (ctypes.POINTER(_DeviceSearch), ctypes.POINTER(_DeviceInfo))
    first.restype = wintypes.HANDLE
    next_device = platform.BluetoothFindNextDevice
    next_device.argtypes = (wintypes.HANDLE, ctypes.POINTER(_DeviceInfo))
    next_device.restype = wintypes.BOOL
    close = platform.BluetoothFindDeviceClose
    close.argtypes = (wintypes.HANDLE,)
    close.restype = wintypes.BOOL

    search = _DeviceSearch(size=ctypes.sizeof(_DeviceSearch), authenticated=True)
    info = _DeviceInfo(size=ctypes.sizeof(_DeviceInfo))
    handle = first(ctypes.byref(search), ctypes.byref(info))
    if not handle:
        if ctypes.get_last_error() in (0, ERROR_NO_MORE_ITEMS):
            return ()
        raise ctypes.WinError(ctypes.get_last_error())
    devices = {}
    try:
        while True:
            if info.authenticated and info.address:
                address = normalize_address(f"{info.address:012X}")
                name = "".join(letter for letter in info.name if letter.isprintable()).strip()
                devices[address] = PairedDevice(name or address, address)
            if not next_device(handle, ctypes.byref(info)):
                if ctypes.get_last_error() not in (0, ERROR_NO_MORE_ITEMS):
                    raise ctypes.WinError(ctypes.get_last_error())
                return tuple(sorted(devices.values(), key=lambda device: (device.name.casefold(), device.address)))
    finally:
        close(handle)


def _rfcomm_address(address: str) -> bytes:
    # ws2bth.h packs SOCKADDR_BTH to 1 byte. A zero port resolves the service UUID via SDP.
    number = int(normalize_address(address).replace(":", ""), 16)
    return struct.pack("<HQ16sI", AF_BTH, number, UUID(SERVICE_UUID).bytes_le, 0)


class _RfcommStream:
    mode = "rfcomm"

    def __init__(self, client: socket.socket):
        self._client = client
        self._write_lock = threading.Lock()

    def read(self, max_bytes: int) -> bytes:
        return self._client.recv(max_bytes)

    def read_ready(self) -> bool:
        readable, _, _ = select.select([self._client], [], [], 0)
        return bool(readable)

    def write(self, data: bytes) -> None:
        with self._write_lock:
            self._client.sendall(data)

    def write_bulk(self, data: bytes) -> None:
        with self._write_lock:
            self._client.settimeout(BULK_WRITE_TIMEOUT)
            try:
                self._client.sendall(data)
            finally:
                self._client.settimeout(READ_TIMEOUT)

    def close(self) -> None:
        with suppress(OSError):
            self._client.shutdown(socket.SHUT_RDWR)
        self._client.close()


def _open_rfcomm(address: str) -> Stream:
    winsock = ctypes.WinDLL("ws2_32")
    connect = winsock.connect
    connect.argtypes = (ctypes.c_size_t, ctypes.c_void_p, ctypes.c_int)
    connect.restype = ctypes.c_int
    last_error = winsock.WSAGetLastError
    last_error.argtypes = ()
    last_error.restype = ctypes.c_int
    client = socket.socket(AF_BTH, socket.SOCK_STREAM, BTHPROTO_RFCOMM)
    try:
        client.setsockopt(BTHPROTO_RFCOMM, SO_BTH_AUTHENTICATE, 1)
        client.setsockopt(BTHPROTO_RFCOMM, SO_BTH_ENCRYPT, 1)
        client.setblocking(False)
        target = _rfcomm_address(address)
        if connect(client.fileno(), target, len(target)) != 0:
            error = last_error()
            if error != WSAEWOULDBLOCK:
                raise ctypes.WinError(error)
            _, writable, failed = select.select([], [client], [client], CONNECT_TIMEOUT)
            if not writable and not failed:
                raise TimeoutError("RFCOMM connection timed out")
            error = client.getsockopt(socket.SOL_SOCKET, socket.SO_ERROR)
            if error:
                raise ctypes.WinError(error)
            if failed:
                raise OSError("RFCOMM connection failed")
        client.settimeout(READ_TIMEOUT)
        return _RfcommStream(client)
    except BaseException:
        client.close()
        raise


class _BleStream:
    mode = "ble"

    def __init__(self, address: str):
        # Bleak debug logs include raw characteristic payloads.
        logging.getLogger("bleak").setLevel(logging.WARNING)
        self._condition = threading.Condition()
        self._write_lock = threading.Lock()
        self._close_lock = threading.Lock()
        self._received = bytearray()
        self._stopped = False
        self._client = None
        self._loop = asyncio.new_event_loop()
        self._thread = threading.Thread(target=self._run, name="PocketInput BLE", daemon=True)
        self._thread.start()
        try:
            self._submit(self._open(address), CONNECT_TIMEOUT)
        except BaseException:
            self.close()
            raise

    def _run(self):
        asyncio.set_event_loop(self._loop)
        try:
            self._loop.run_forever()
        finally:
            pending = asyncio.all_tasks(self._loop)
            for task in pending:
                task.cancel()
            if pending:
                self._loop.run_until_complete(asyncio.gather(*pending, return_exceptions=True))
            self._loop.close()

    def _submit(self, operation, timeout: float):
        try:
            future = asyncio.run_coroutine_threadsafe(operation, self._loop)
        except RuntimeError:
            operation.close()
            raise OSError("BLE stream is closed") from None
        try:
            return future.result(timeout)
        except FutureTimeout:
            future.cancel()
            raise TimeoutError("BLE operation timed out") from None
        # GATT backends raise platform-specific errors whose contents may include transport data.
        except Exception:  # noqa: BLE001
            raise OSError("BLE operation failed. Check Windows Bluetooth pairing and radio permissions") from None

    async def _open(self, address: str):
        from bleak import BleakClient

        self._client = BleakClient(address, disconnected_callback=self._disconnected,
                                   services=[SERVICE_UUID], timeout=CONNECT_TIMEOUT, pair=False)
        await self._client.connect()
        await self._client.start_notify(BLE_TX_UUID, self._notification)

    def _mark_stopped(self):
        with self._condition:
            self._stopped = True
            self._received.clear()
            self._condition.notify_all()

    def _disconnected(self, _client):
        self._mark_stopped()

    def _notification(self, _characteristic, payload):
        with self._condition:
            if self._stopped:
                return
            if not 1 <= len(payload) <= BLE_PORTION or len(self._received) + len(payload) > BLE_RECEIVE_LIMIT:
                self._mark_stopped()
                return
            self._received.extend(payload)
            self._condition.notify()

    def read(self, max_bytes: int) -> bytes:
        if max_bytes <= 0:
            raise ValueError("Read size must be positive")
        with self._condition:
            if not self._condition.wait_for(lambda: self._received or self._stopped, READ_TIMEOUT):
                raise TimeoutError("BLE read timed out")
            length = min(max_bytes, len(self._received))
            result = bytes(self._received[:length])
            del self._received[:length]
            return result

    async def _write(self, data: bytes):
        for start in range(0, len(data), BLE_PORTION):
            await self._client.write_gatt_char(BLE_RX_UUID, data[start:start + BLE_PORTION], response=True)

    def write(self, data: bytes) -> None:
        with self._write_lock:
            with self._condition:
                if self._stopped:
                    raise OSError("BLE stream is closed")
            try:
                self._submit(self._write(data), BLE_WRITE_TIMEOUT)
            except OSError:
                self._mark_stopped()
                raise

    async def _disconnect(self):
        if self._client is not None:
            await self._client.disconnect()

    def close(self) -> None:
        with self._close_lock:
            self._mark_stopped()
            if self._loop.is_closed():
                return
            with suppress(OSError):
                self._submit(self._disconnect(), 1.0)
            with suppress(RuntimeError):
                self._loop.call_soon_threadsafe(self._loop.stop)
            self._thread.join(1.0)


def connect(device: Device, mode: str) -> Stream:
    if mode not in ("rfcomm", "ble"):
        raise ValueError("Unknown Bluetooth transport")
    if os.name != "nt":
        raise OSError("The Bluetooth agent requires Windows")
    address = normalize_address(device.address)
    if address not in {peer.address for peer in paired_devices()}:
        raise OSError("This phone is no longer paired in Windows Bluetooth settings")
    if mode == "rfcomm":
        return _open_rfcomm(address)
    return _BleStream(normalize_address(device.ble_address) if device.ble_address else address)
