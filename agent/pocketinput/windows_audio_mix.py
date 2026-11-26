"""Capture the Windows application mix across output devices using process loopback."""

import ctypes as ct
import os
import threading
import time
from contextlib import ExitStack
from ctypes import wintypes as wt
from uuid import UUID



P = ct.c_void_p
U32 = ct.c_uint32
GUID = ct.c_ubyte * 16


def guid(value):
    return GUID.from_buffer_copy(UUID(value).bytes_le)


AUDIO_CLIENT = guid("1CB9AD4C-DBFA-4C32-B178-C2F568A703B2")
CAPTURE_CLIENT = guid("C8ADBD64-E71E-48A0-A4DE-185C395CD317")
HANDLER_INTERFACES = {UUID(value).bytes_le for value in (
    "00000000-0000-0000-C000-000000000046",  # IUnknown
    "41D949AB-9862-444A-80F6-C261334DA5EB",  # IActivateAudioInterfaceCompletionHandler
    "94EA2B94-E9CC-49E0-C0FF-EE64CA8F5B90",  # IAgileObject
)}
Query = ct.WINFUNCTYPE(ct.c_long, P, P, ct.POINTER(P))
RefCount = ct.WINFUNCTYPE(U32, P)
Completed = ct.WINFUNCTYPE(ct.c_long, P, P)


class HandlerTable(ct.Structure):
    _fields_ = [("query", Query), ("add_ref", RefCount), ("release", RefCount),
                ("activate_completed", Completed)]


class Completion:
    # Windows can keep this agile COM callback after its calling thread cancels.
    live = {}
    lock = threading.Lock()

    def __init__(self, params):
        self.params = params
        self.blob = ActivationBlob(65, (ct.c_ushort * 3)(), ct.sizeof(params), ct.addressof(params))
        self.done = threading.Event()
        self.refs = 1
        self.table_pointer = ct.pointer(HANDLER_TABLE)
        self.pointer = ct.cast(ct.pointer(self.table_pointer), P)
        with self.lock:
            self.live[self.pointer.value] = self

    def query(self, this, iid, out):
        out[0] = None
        if ct.string_at(iid, 16) not in HANDLER_INTERFACES:
            return -2147467262  # E_NOINTERFACE
        self.add_ref(this)
        out[0] = this
        return 0

    def add_ref(self, this):
        with self.lock:
            self.refs += 1
            return self.refs

    def release(self, this):
        with self.lock:
            self.refs -= 1
            if not self.refs:
                self.live.pop(this)
            return self.refs

    def completed(self, this, operation):
        self.done.set()
        return 0


# The executable COM thunks must outlive the final Release call on any Windows thread.
HANDLER_TABLE = HandlerTable(
    Query(lambda this, iid, out: Completion.live[this].query(this, iid, out)),
    RefCount(lambda this: Completion.live[this].add_ref(this)),
    RefCount(lambda this: Completion.live[this].release(this)),
    Completed(lambda this, op: Completion.live[this].completed(this, op)),
)


class ActivationBlob(ct.Structure):
    _fields_ = [("vt", ct.c_ushort), ("reserved", ct.c_ushort * 3),
                ("size", U32), ("data", P)]


class WaveFormat(ct.Structure):
    _pack_ = 2
    _fields_ = [("format", ct.c_ushort), ("channels", ct.c_ushort), ("rate", U32),
                ("bytes_per_second", U32), ("block_align", ct.c_ushort),
                ("bits", ct.c_ushort), ("extra", ct.c_ushort)]


def _check(hr):
    if hr < 0:
        raise OSError(f"Windows audio HRESULT 0x{hr & 0xffffffff:08X}")


def _method(obj, slot, *types):
    table = ct.cast(obj, ct.POINTER(ct.POINTER(P))).contents
    return ct.WINFUNCTYPE(ct.c_long, P, *types)(table[slot])


def _owned(stack):
    obj = P()
    def release():
        if obj:
            _method(obj, 2)(obj)
    stack.callback(release)
    return obj


def capture_mix(emit_pcm, cancelled, ready, *, pid=None, exclude_pid=None):
    """By default exclude the agent. A supplied PID restricts capture to that tree."""
    mmdev = ct.WinDLL("Mmdevapi")
    activate = mmdev.ActivateAudioInterfaceAsync
    activate.argtypes = [wt.LPCWSTR, ct.POINTER(GUID), ct.POINTER(ActivationBlob), P, ct.POINTER(P)]
    activate.restype = ct.c_long
    ole = ct.windll.ole32
    hr = ole.CoInitializeEx(None, 0)
    if hr != -2147417850:  # RPC_E_CHANGED_MODE means this thread already has an apartment.
        _check(hr)
    with ExitStack() as stack:
        if hr >= 0:
            stack.callback(ole.CoUninitialize)
        target_pid = pid if pid is not None else (exclude_pid or os.getpid())
        params = (U32 * 3)(1, target_pid, int(pid is None))
        completion = Completion(params)
        stack.callback(completion.release, completion.pointer.value)
        operation = _owned(stack)
        _check(activate(r"VAD\Process_Loopback", ct.byref(AUDIO_CLIENT), ct.byref(completion.blob),
                        completion.pointer, ct.byref(operation)))
        deadline = time.monotonic() + 3
        while not completion.done.wait(0.025):
            if cancelled():
                return
            if time.monotonic() >= deadline:
                raise OSError("Windows audio activation timed out")
        if cancelled():
            return
        result = ct.c_long()
        unknown = _owned(stack)
        _check(_method(operation, 3, P, P)(operation, ct.byref(result), ct.byref(unknown)))
        _check(result.value)
        client = _owned(stack)
        _check(_method(unknown, 0, P, P)(unknown, ct.byref(AUDIO_CLIENT), ct.byref(client)))
        fmt = WaveFormat(1, 2, 44100, 176400, 4, 16, 0)
        flags = 0x20000 | 0x40000 | 0x80000000  # LOOPBACK, EVENTCALLBACK, AUTOCONVERTPCM
        _check(_method(client, 3, U32, U32, ct.c_int64, ct.c_int64, P, P)(
            client, 0, flags, 0, 0, ct.byref(fmt), None))
        capture = _owned(stack)
        _check(_method(client, 14, P, P)(client, ct.byref(CAPTURE_CLIENT), ct.byref(capture)))
        kernel = ct.WinDLL("kernel32", use_last_error=True)
        kernel.CreateEventW.restype = wt.HANDLE
        event = kernel.CreateEventW(None, False, False, None)
        if not event:
            raise ct.WinError(ct.get_last_error())
        event = wt.HANDLE(event)
        stack.callback(kernel.CloseHandle, event)
        _check(_method(client, 13, P)(client, event))
        if cancelled():
            return
        _check(_method(client, 10)(client))
        stack.callback(_method(client, 11), client)
        ready()
        size, frames, flags, data = U32(), U32(), U32(), P()
        next_packet = _method(capture, 5, P)
        acquire = _method(capture, 3, P, P, P, P, P)
        release = _method(capture, 4, U32)
        while not cancelled():
            if kernel.WaitForSingleObject(event, 30) == -1:
                raise ct.WinError(ct.get_last_error())
            _check(next_packet(capture, ct.byref(size)))
            while size.value and not cancelled():
                _check(acquire(capture, ct.byref(data), ct.byref(frames), ct.byref(flags), None, None))
                if not frames.value:
                    break
                try:
                    length = frames.value * fmt.block_align
                    block = bytes(length) if flags.value & 2 else ct.string_at(data, length)
                finally:
                    _check(release(capture, frames))
                emit_pcm(block)
                _check(next_packet(capture, ct.byref(size)))
