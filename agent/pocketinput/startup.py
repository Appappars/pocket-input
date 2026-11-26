"""Manage the current user's optional Windows sign-in launch."""

import os
import subprocess
import sys

STARTUP_PATH = r"Software\Microsoft\Windows\CurrentVersion\Run"
STARTUP_NAME = "PocketInput"
AUTOSTART_FLAG = "--autostart"


def _command(*, legacy=False) -> str:
    return subprocess.list2cmdline([sys.executable] if legacy else [sys.executable, AUTOSTART_FLAG])


def _matches(command, value_type, *, legacy=False) -> bool:
    from winreg import REG_SZ

    return (value_type == REG_SZ and isinstance(command, str)
            and os.path.normcase(command) == os.path.normcase(_command(legacy=legacy)))


def is_enabled() -> bool:
    import winreg

    try:
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, STARTUP_PATH) as key:
            command, value_type = winreg.QueryValueEx(key, STARTUP_NAME)
    except OSError:
        return False
    return _matches(command, value_type) or _matches(command, value_type, legacy=True)


def update_legacy_entry():
    import winreg

    if not getattr(sys, "frozen", False) or len(_command()) > 260:
        return
    try:
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, STARTUP_PATH, 0,
                            winreg.KEY_QUERY_VALUE | winreg.KEY_SET_VALUE) as key:
            command, value_type = winreg.QueryValueEx(key, STARTUP_NAME)
            if _matches(command, value_type, legacy=True):
                winreg.SetValueEx(key, STARTUP_NAME, 0, winreg.REG_SZ, _command())
    except FileNotFoundError:
        pass


def toggle():
    import winreg

    command = _command()
    if not getattr(sys, "frozen", False) or len(command) > 260:
        raise OSError("Could not change startup settings")
    try:
        enabled = is_enabled()
        with winreg.CreateKeyEx(winreg.HKEY_CURRENT_USER, STARTUP_PATH, 0, winreg.KEY_SET_VALUE) as key:
            if enabled:
                winreg.DeleteValue(key, STARTUP_NAME)
            else:
                winreg.SetValueEx(key, STARTUP_NAME, 0, winreg.REG_SZ, command)
    except OSError:
        raise OSError("Could not change startup settings") from None
