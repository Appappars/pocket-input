import contextlib
import os
import subprocess
import sys
from uuid import uuid4

import pytest

from pocketinput import __main__, single_instance, startup, startup_diagnostics

pytestmark = pytest.mark.skipif(sys.platform != "win32", reason="Windows startup")


def _run_python(code, *arguments):
    return subprocess.run([sys.executable, "-c", code, *map(str, arguments)], capture_output=True,
                          text=True, encoding="utf-8", timeout=8, creationflags=subprocess.CREATE_NO_WINDOW)


def test_existing_agent_gets_one_activation_from_a_separate_process():
    name = rf"Local\PocketInput.Test.{uuid4()}"
    code = """
import sys
from pocketinput.single_instance import AgentInstance
with AgentInstance(sys.argv[1]) as instance:
    assert not instance.primary
    assert instance.request_activation()
"""
    with single_instance.AgentInstance(name) as primary:
        assert primary.primary
        assert not primary.take_activation()
        child = _run_python(code, name)
        assert child.returncode == 0, child.stderr
        assert primary.take_activation()
        assert not primary.take_activation()
    with single_instance.AgentInstance(name) as fresh:
        assert fresh.primary
        assert not fresh.take_activation()


@pytest.mark.parametrize("first", [False, True])
@pytest.mark.parametrize("automatic", [False, True])
def test_only_manual_launches_request_foreground_window(monkeypatch, tmp_path, first, automatic):
    calls = []

    class Instance(contextlib.nullcontext):
        primary = first

        def request_activation(self):
            calls.append("activate")
            return True

    monkeypatch.setattr(single_instance, "AgentInstance", Instance)
    monkeypatch.setattr(startup_diagnostics, "crash_diagnostics", lambda _: contextlib.nullcontext())
    monkeypatch.setattr(__main__, "_configure_logging", lambda: tmp_path)
    monkeypatch.setattr(__main__, "_run_agent", lambda _instance: calls.append("run") or 0)
    assert __main__.main([startup.AUTOSTART_FLAG] if automatic else []) == 0
    assert calls == ([] if automatic else ["activate"]) + (["run"] if first else [])


def test_tray_startup_only_migrates_an_existing_registration_for_this_binary(monkeypatch):
    import winreg

    entry = {}

    def read(_key, name):
        if name not in entry:
            raise FileNotFoundError
        return entry[name]

    def set_value(_key, name, reserved, kind, value):
        entry[name] = value, kind

    monkeypatch.setattr(winreg, "OpenKey", lambda *_: contextlib.nullcontext(None))
    monkeypatch.setattr(winreg, "CreateKeyEx", lambda *_: contextlib.nullcontext(None))
    monkeypatch.setattr(winreg, "QueryValueEx", read)
    monkeypatch.setattr(winreg, "SetValueEx", set_value)
    monkeypatch.setattr(winreg, "DeleteValue", lambda _key, name: entry.pop(name))
    monkeypatch.setattr(sys, "frozen", True, raising=False)
    monkeypatch.setattr(sys, "executable", r"C:\Test App\PocketInput.exe")

    startup.update_legacy_entry()
    assert not entry
    assert not startup.is_enabled()
    entry[startup.STARTUP_NAME] = (r"C:\Other\PocketInput.exe", winreg.REG_SZ)
    startup.update_legacy_entry()
    assert not startup.is_enabled()
    assert entry[startup.STARTUP_NAME][0] == r"C:\Other\PocketInput.exe"
    entry[startup.STARTUP_NAME] = ('"C:\\Test App\\PocketInput.exe"', winreg.REG_SZ)
    assert startup.is_enabled()
    startup.update_legacy_entry()
    command = '"C:\\Test App\\PocketInput.exe" --autostart'
    assert entry[startup.STARTUP_NAME] == (command, winreg.REG_SZ)
    startup.toggle()
    assert not entry
    startup.toggle()
    assert entry[startup.STARTUP_NAME] == (command, winreg.REG_SZ)


def test_worker_error_records_type_without_exception_payload_in_an_isolated_process(tmp_path):
    code = """
from pathlib import Path
from threading import Thread
import logging
import sys
from pocketinput.startup_diagnostics import crash_diagnostics
logging.basicConfig(level=logging.INFO)
def fail():
    raise RuntimeError("private-test-payload")
with crash_diagnostics(Path(sys.argv[1])):
    worker = Thread(target=fail)
    worker.start()
    worker.join()
"""
    result = _run_python(code, os.fspath(tmp_path))
    assert result.returncode == 0, result.stderr
    assert "worker_failed reason=RuntimeError" in result.stderr
    assert "private-test-payload" not in result.stderr
    assert (tmp_path / "fault.log").is_file()
