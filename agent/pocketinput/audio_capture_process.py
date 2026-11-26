"""Keep native audio drivers outside the process that owns the Windows UI."""

import ctypes
import multiprocessing
import os
import threading
import time
from contextlib import contextmanager
from ctypes import wintypes

from .desktop_audio import NoRenderEndpoint, SAMPLES


STARTUP_TIMEOUT = 12


class BasicLimits(ctypes.Structure):
    _fields_ = [
        ("process_time", ctypes.c_int64), ("job_time", ctypes.c_int64), ("flags", wintypes.DWORD),
        ("minimum_working_set", ctypes.c_size_t), ("maximum_working_set", ctypes.c_size_t),
        ("process_limit", wintypes.DWORD), ("affinity", ctypes.c_size_t),
        ("priority", wintypes.DWORD), ("scheduling_class", wintypes.DWORD),
    ]


class ExtendedLimits(ctypes.Structure):
    _fields_ = [("basic", BasicLimits), ("io_counters", ctypes.c_uint64 * 6),
                ("memory_limits_and_peaks", ctypes.c_size_t * 4)]


@contextmanager
def lifetime_job():
    """Windows closes this non-inherited handle if the agent exits unexpectedly."""
    kernel = ctypes.WinDLL("kernel32", use_last_error=True)
    create = kernel.CreateJobObjectW
    create.argtypes = [ctypes.c_void_p, wintypes.LPCWSTR]
    create.restype = wintypes.HANDLE
    configure = kernel.SetInformationJobObject
    configure.argtypes = [wintypes.HANDLE, ctypes.c_int, ctypes.c_void_p, wintypes.DWORD]
    assign = kernel.AssignProcessToJobObject
    assign.argtypes = [wintypes.HANDLE, wintypes.HANDLE]
    close = kernel.CloseHandle
    close.argtypes = [wintypes.HANDLE]
    job = create(None, None)
    if not job:
        raise ctypes.WinError(ctypes.get_last_error())
    try:
        limits = ExtendedLimits()
        limits.basic.flags = 0x2000  # JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
        if not configure(job, 9, ctypes.byref(limits), ctypes.sizeof(limits)):
            raise ctypes.WinError(ctypes.get_last_error())
        def attach(process_handle):
            if not assign(job, process_handle):
                raise ctypes.WinError(ctypes.get_last_error())
        yield attach
    finally:
        close(job)


def _native_capture(channel, owner_pid):
    from functools import partial
    from .desktop_audio import capture_output
    from .windows_audio_mix import capture_mix

    write_lock = threading.Lock()
    def send(data):
        with write_lock:
            channel.send_bytes(data)

    def source(name, endpoint, missing=False):
        send((b"M" if name == "system" else b"E") + bytes([missing]) +
                           endpoint[:160].encode("utf-8", "replace"))
    with channel:
        if channel.recv_bytes(1) != b"G":
            return
        try:
            capture_output(lambda packet: send(b"A" + packet), channel.poll,
                           lambda: send(b"R"), mix=partial(capture_mix, exclude_pid=owner_pid),
                           source_changed=source)
        except NoRenderEndpoint:
            send(b"N")
        except (EOFError, BrokenPipeError):
            return
        except Exception:
            send(b"F")


def capture_isolated(emit, cancelled, ready, *, source_changed=None, worker=_native_capture):
    if cancelled():
        return
    context = multiprocessing.get_context("spawn")
    parent, child = context.Pipe()
    with parent, child, lifetime_job() as attach:
        process = context.Process(target=worker, args=(child, os.getpid()), daemon=True, name="Windows playback")
        process.start()
        try:
            child.close()
            attach(process.sentinel)
            if cancelled():
                return
            parent.send_bytes(b"G")
            ready_by = time.monotonic() + STARTUP_TIMEOUT
            while not cancelled():
                if ready_by is not None and time.monotonic() >= ready_by:
                    raise OSError("Windows audio worker timed out during startup")
                if not parent.poll(0.03):
                    if not process.is_alive():
                        raise OSError("Windows audio worker ended")
                    continue
                try:
                    message = parent.recv_bytes(1024)
                except (EOFError, BrokenPipeError) as error:
                    raise OSError("Windows audio worker ended") from error
                if cancelled():
                    return
                if message == b"R":
                    ready_by = None
                    ready()
                elif message == b"N":
                    raise NoRenderEndpoint()
                elif message.startswith(b"A") and len(message) == SAMPLES + 1:
                    emit(message[1:])
                elif message[:1] in (b"M", b"E") and len(message) >= 2:
                    if source_changed:
                        source_changed("system" if message[0] == ord("M") else "endpoint",
                                       message[2:].decode("utf-8"), bool(message[1]))
                else:
                    raise OSError("Windows audio capture failed")
        finally:
            # Closing either end interrupts a blocked pipe writer. Close the job as
            # a last resort if a driver never returns from its native callback.
            parent.close()
            process.join(0.25)
            if process.is_alive():
                process.terminate()
                process.join(0.25)
            if not process.is_alive():
                process.close()

def _probe_worker(channel, _owner_pid):
    from .windows_audio_mix import WaveFormat
    with channel:
        if channel.recv_bytes(1) == b"G" and ctypes.sizeof(WaveFormat) == 18:
            channel.send_bytes(b"R")


def probe_worker():
    """Verify the packaged child can launch and load WASAPI without recording."""
    from threading import Event
    ready = Event()
    deadline = time.monotonic() + 8
    capture_isolated(lambda _: None, lambda: ready.is_set() or time.monotonic() >= deadline,
                     ready.set, worker=_probe_worker)
    return ready.is_set()
