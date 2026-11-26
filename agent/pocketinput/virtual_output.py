"""Open the bundled, interactive VB-CABLE setup on explicit user request."""

import ctypes
import hashlib
from ctypes import wintypes as win
from importlib.resources import files
from io import BytesIO
from pathlib import Path
from tempfile import TemporaryDirectory
from zipfile import ZipFile

_ARCHIVE = "VBCABLE_Driver_Pack46.zip"
_SHA256 = "bc44e8974191a5a2427d6c979e2dab08dbb09925f3f435dfa2f0ba3e45b6eb90"
_X86, _AMD64, _ARM64 = 0x014C, 0x8664, 0xAA64
_SEE_MASK_NOCLOSEPROCESS = 0x00000040
_SEE_MASK_NOASYNC = 0x00000100
_COINIT_STA_NO_OLE1DDE = 0x2 | 0x4
_RPC_E_CHANGED_MODE = 0x80010106
_WAIT_OBJECT_0, _INFINITE = 0, 0xFFFFFFFF
_SW_SHOWNORMAL = 1


class _ShellExecuteInfo(ctypes.Structure):
    _fields_ = [
        ("cbSize", win.DWORD), ("fMask", win.ULONG), ("hwnd", win.HWND),
        ("lpVerb", win.LPCWSTR), ("lpFile", win.LPCWSTR), ("lpParameters", win.LPCWSTR),
        ("lpDirectory", win.LPCWSTR), ("nShow", ctypes.c_int), ("hInstApp", win.HINSTANCE),
        ("lpIDList", win.LPVOID), ("lpClass", win.LPCWSTR), ("hkeyClass", win.HKEY),
        ("dwHotKey", win.DWORD), ("hIcon", win.HANDLE), ("hProcess", win.HANDLE),
    ]


def _archive_resource():
    return files("pocketinput").joinpath("vendor", _ARCHIVE)


def _api(dll, name, restype, *argtypes):
    function = getattr(dll, name)
    function.restype = restype
    function.argtypes = argtypes
    return function


def _setup_name(machine, *, x64_emulation=False):
    if machine == _X86:
        return "VBCABLE_Setup.exe"
    if machine == _AMD64 or (machine == _ARM64 and x64_emulation):
        return "VBCABLE_Setup_x64.exe"
    if machine == _ARM64:
        raise OSError("VB-CABLE Setup on ARM64 requires Windows x64 emulation.")
    raise OSError("VB-CABLE Setup does not support this Windows architecture.")


def _windows_setup_name():
    if not hasattr(ctypes, "WinDLL"):
        raise OSError("VB-CABLE Setup requires Windows.")
    kernel = ctypes.WinDLL("kernel32", use_last_error=True)
    current_process = _api(kernel, "GetCurrentProcess", win.HANDLE)
    try:
        query = _api(kernel, "IsWow64Process2", win.BOOL, win.HANDLE,
                     ctypes.POINTER(win.USHORT), ctypes.POINTER(win.USHORT))
    except AttributeError:
        # Windows releases before IsWow64Process2 have no ARM64 version.
        if ctypes.sizeof(ctypes.c_void_p) == 8:
            return _setup_name(_AMD64)
        wow64 = win.BOOL()
        query = _api(kernel, "IsWow64Process", win.BOOL, win.HANDLE, ctypes.POINTER(win.BOOL))
        if not query(current_process(), ctypes.byref(wow64)):
            raise ctypes.WinError(ctypes.get_last_error())
        return _setup_name(_AMD64 if wow64.value else _X86)

    process, native = win.USHORT(), win.USHORT()
    if not query(current_process(), ctypes.byref(process), ctypes.byref(native)):
        raise ctypes.WinError(ctypes.get_last_error())
    if native.value != _ARM64:
        return _setup_name(native.value)
    supported = win.BOOL()
    query_guest = _api(kernel, "IsWow64GuestMachineSupported", ctypes.c_long,
                       win.USHORT, ctypes.POINTER(win.BOOL))
    result = query_guest(_AMD64, ctypes.byref(supported))
    return _setup_name(native.value, x64_emulation=result == 0 and bool(supported.value))


def _launch_setup(executable):
    kernel = ctypes.WinDLL("kernel32", use_last_error=True)
    shell = ctypes.WinDLL("shell32", use_last_error=True)
    ole = ctypes.WinDLL("ole32", use_last_error=True)
    execute = _api(shell, "ShellExecuteExW", win.BOOL, ctypes.POINTER(_ShellExecuteInfo))
    wait = _api(kernel, "WaitForSingleObject", win.DWORD, win.HANDLE, win.DWORD)
    exit_status = _api(kernel, "GetExitCodeProcess", win.BOOL, win.HANDLE, ctypes.POINTER(win.DWORD))
    close = _api(kernel, "CloseHandle", win.BOOL, win.HANDLE)
    initialize_com = _api(ole, "CoInitializeEx", ctypes.c_long, win.LPVOID, win.DWORD)
    uninitialize_com = _api(ole, "CoUninitialize", None)
    info = _ShellExecuteInfo(cbSize=ctypes.sizeof(_ShellExecuteInfo),
                             fMask=_SEE_MASK_NOCLOSEPROCESS | _SEE_MASK_NOASYNC,
                             lpVerb="runas", lpFile=str(executable), lpDirectory=str(executable.parent),
                             nShow=_SW_SHOWNORMAL)

    result = initialize_com(None, _COINIT_STA_NO_OLE1DDE)
    if result < 0 and result & 0xFFFFFFFF != _RPC_E_CHANGED_MODE:
        raise ctypes.WinError(result & 0xFFFFFFFF)
    try:
        if not execute(ctypes.byref(info)):
            raise ctypes.WinError(ctypes.get_last_error())
        if not info.hProcess:
            raise OSError("Windows did not return the VB-CABLE Setup process handle.")
        try:
            if wait(info.hProcess, _INFINITE) != _WAIT_OBJECT_0:
                raise ctypes.WinError(ctypes.get_last_error())
            status = win.DWORD()
            if not exit_status(info.hProcess, ctypes.byref(status)):
                raise ctypes.WinError(ctypes.get_last_error())
            return status.value == 0
        finally:
            close(info.hProcess)
    finally:
        if result >= 0:
            uninitialize_com()


def run_setup() -> bool:
    """Wait for VB-CABLE Setup to close and report its normal exit."""
    data = _archive_resource().read_bytes()
    if hashlib.sha256(data).hexdigest() != _SHA256:
        raise OSError("The bundled VB-CABLE archive checksum does not match.")
    setup = _windows_setup_name()
    with TemporaryDirectory(prefix="PocketInput-VBCABLE-") as directory, ZipFile(BytesIO(data)) as archive:
        archive.extractall(directory)
        return _launch_setup(Path(directory) / setup)
