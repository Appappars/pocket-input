"""Signal the agent already running in this Windows session."""

import ctypes as ct
import time
from ctypes import wintypes as wt

INSTANCE_NAME = r"Local\PocketInput.Agent"
ALREADY_EXISTS = 183
FILE_NOT_FOUND = 2
EVENT_MODIFY_STATE = 0x0002
WAIT_FAILED = 0xFFFFFFFF


def _api(library, name, result, *arguments):
    function = getattr(library, name)
    function.restype = result
    function.argtypes = arguments
    return function


class AgentInstance:
    def __init__(self, name=INSTANCE_NAME):
        kernel32 = ct.WinDLL("kernel32", use_last_error=True)
        create_event = _api(kernel32, "CreateEventW", wt.HANDLE, ct.c_void_p, wt.BOOL, wt.BOOL, wt.LPCWSTR)
        create_mutex = _api(kernel32, "CreateMutexW", wt.HANDLE, ct.c_void_p, wt.BOOL, wt.LPCWSTR)
        self._open_event = _api(kernel32, "OpenEventW", wt.HANDLE, wt.DWORD, wt.BOOL, wt.LPCWSTR)
        self._close = _api(kernel32, "CloseHandle", wt.BOOL, wt.HANDLE)
        self._set = _api(kernel32, "SetEvent", wt.BOOL, wt.HANDLE)
        self._wait = _api(kernel32, "WaitForSingleObject", wt.DWORD, wt.HANDLE, wt.DWORD)
        self._event = None
        self._event_name = name + ".Activate"
        ct.set_last_error(0)
        self._mutex = create_mutex(None, False, name)
        mutex_error = ct.get_last_error()
        if not self._mutex:
            raise ct.WinError(mutex_error)
        self.primary = mutex_error != ALREADY_EXISTS
        if self.primary:
            self._event = create_event(None, False, False, self._event_name)
            if not self._event:
                error = ct.get_last_error()
                self.close()
                raise ct.WinError(error)

    def request_activation(self) -> bool:
        if not self.primary and self._event is None:
            deadline = time.monotonic() + 0.75
            while self._mutex:
                self._event = self._open_event(EVENT_MODIFY_STATE, False, self._event_name)
                if self._event or ct.get_last_error() != FILE_NOT_FOUND or time.monotonic() >= deadline:
                    break
                time.sleep(0.025)
        return bool(self._event and self._set(self._event))

    def take_activation(self) -> bool:
        if not self.primary or not self._event:
            return False
        result = self._wait(self._event, 0)
        if result == WAIT_FAILED:
            raise ct.WinError(ct.get_last_error())
        return result == 0

    def close(self):
        if self._event:
            self._close(self._event)
            self._event = None
        if self._mutex:
            self._close(self._mutex)
            self._mutex = None

    def __enter__(self):
        return self

    def __exit__(self, *_):
        self.close()
