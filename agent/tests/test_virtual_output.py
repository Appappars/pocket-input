import ctypes
from types import SimpleNamespace
from zipfile import ZipFile

import pytest

from pocketinput import virtual_output


@pytest.mark.parametrize(
    ("machine", "x64_emulation", "name"),
    [
        (0x014C, False, "VBCABLE_Setup.exe"),
        (0x8664, False, "VBCABLE_Setup_x64.exe"),
        (0xAA64, True, "VBCABLE_Setup_x64.exe"),
    ],
)
def test_selects_installer_for_native_windows_architecture(machine, x64_emulation, name):
    assert virtual_output._setup_name(machine, x64_emulation=x64_emulation) == name


def test_arm64_without_amd64_emulation_fails_before_launch():
    with pytest.raises(OSError, match="x64 emulation"):
        virtual_output._setup_name(0xAA64)


def test_extracts_original_vendor_archive_and_cleans_after_process_exit(monkeypatch):
    paths = []
    with (virtual_output._archive_resource().open("rb") as bundle, ZipFile(bundle) as archive):
        names = set(archive.namelist())
        setup = archive.read("VBCABLE_Setup_x64.exe")

    def launch(executable):
        assert executable.name == "VBCABLE_Setup_x64.exe"
        assert executable.read_bytes() == setup
        assert {member.name for member in executable.parent.iterdir()} == names
        paths.append(executable.parent)
        return True

    monkeypatch.setattr(virtual_output, "_windows_setup_name", lambda: "VBCABLE_Setup_x64.exe")
    monkeypatch.setattr(virtual_output, "_launch_setup", launch)
    assert virtual_output.run_setup() is True
    assert not paths[0].exists()


def test_cancelled_launch_propagates_and_cleans_extracted_files(monkeypatch):
    paths = []

    def cancel(executable):
        paths.append(executable.parent)
        error = OSError("Cancelled by the user")
        error.winerror = 1223
        raise error

    monkeypatch.setattr(virtual_output, "_windows_setup_name", lambda: "VBCABLE_Setup.exe")
    monkeypatch.setattr(virtual_output, "_launch_setup", cancel)
    with pytest.raises(OSError) as failure:
        virtual_output.run_setup()
    assert failure.value.winerror == 1223
    assert not paths[0].exists()


def test_modified_archive_does_not_reach_architecture_probe_or_launcher(tmp_path, monkeypatch):
    modified = tmp_path / "modified.zip"
    modified.write_bytes(virtual_output._archive_resource().read_bytes() + b"changed")
    monkeypatch.setattr(virtual_output, "_archive_resource", lambda: modified)
    monkeypatch.setattr(virtual_output, "_windows_setup_name", lambda: pytest.fail("Unchecked archive"))
    monkeypatch.setattr(virtual_output, "_launch_setup", lambda _: pytest.fail("Unchecked executable"))
    with pytest.raises(OSError, match="checksum"):
        virtual_output.run_setup()


@pytest.mark.parametrize(("exit_code", "normal"), [(0, True), (1, False), (None, None)])
def test_interactive_elevation_waits_and_closes_process_handle(tmp_path, monkeypatch, exit_code, normal):
    executable = tmp_path / "VBCABLE_Setup_x64.exe"
    events = []

    def execute(pointer):
        info = ctypes.cast(pointer, ctypes.POINTER(virtual_output._ShellExecuteInfo)).contents
        assert info.lpVerb == "runas"
        assert info.lpFile == str(executable)
        assert info.lpDirectory == str(executable.parent)
        assert info.lpParameters is None
        assert info.fMask == 0x140
        events.append("elevate")
        if exit_code is None:
            return False
        info.hProcess = 123
        return True

    def wait(handle, timeout):
        assert handle == 123 and timeout == 0xFFFFFFFF
        events.append("wait")
        return 0

    def status(handle, result):
        assert handle == 123
        ctypes.cast(result, ctypes.POINTER(virtual_output.win.DWORD)).contents.value = exit_code
        events.append("status")
        return True

    def initialize(_, flags):
        assert flags == 6
        events.append("initialize")
        return 0

    def close(handle):
        assert handle == 123
        events.append("close")
        return True

    def uninitialize():
        events.append("uninitialize")

    dlls = {
        "shell32": SimpleNamespace(ShellExecuteExW=execute),
        "kernel32": SimpleNamespace(WaitForSingleObject=wait, GetExitCodeProcess=status, CloseHandle=close),
        "ole32": SimpleNamespace(CoInitializeEx=initialize, CoUninitialize=uninitialize),
    }
    monkeypatch.setattr(ctypes, "WinDLL", lambda name, **_: dlls[name], raising=False)
    if exit_code is None:
        def win_error(code):
            error = OSError("Cancelled by the user")
            error.winerror = code
            return error

        monkeypatch.setattr(ctypes, "get_last_error", lambda: 1223, raising=False)
        monkeypatch.setattr(ctypes, "WinError", win_error, raising=False)
        with pytest.raises(OSError) as failure:
            virtual_output._launch_setup(executable)
        assert failure.value.winerror == 1223
        assert events == ["initialize", "elevate", "uninitialize"]
    else:
        assert virtual_output._launch_setup(executable) is normal
        assert events == ["initialize", "elevate", "wait", "status", "close", "uninitialize"]
