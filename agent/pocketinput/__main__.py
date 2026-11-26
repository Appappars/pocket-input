"""Run the Windows agent in the signed-in user's desktop session."""

import argparse
import ctypes as ct
import logging
import multiprocessing
import os
import sys
from logging.handlers import RotatingFileHandler
from pathlib import Path

from . import __version__
from .startup import AUTOSTART_FLAG

LOG = logging.getLogger(__name__)


def _diagnose(destination):
    import pyaudiowpatch
    from bleak.backends.winrt.client import BleakClientWinRT
    from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PublicKey
    from pystray._win32 import Icon
    from winrt.windows.media.control import GlobalSystemMediaTransportControlsSessionManager

    from . import bluetooth
    from .audio_capture_process import probe_worker
    from .desktop_audio import MonoEncoder
    from .pairing import QR_PREFIX
    from .pairing_dialog import qr_image
    from .tab_audio import PAGE
    from .windows_audio_mix import WaveFormat
    from .wininput import Input, WindowsInput, enable_dpi

    dpi = enable_dpi()
    backend = WindowsInput(dpi)
    MonoEncoder(1, 16000)
    try:
        audio_worker_ready = probe_worker()
    except (OSError, RuntimeError):
        audio_worker_ready = False
    qr_width = qr_image(QR_PREFIX + "0123456789abcdef" * 2).width
    result = (f"Pocket Input {__version__}; SendInput ABI {ct.sizeof(Input)} bytes; "
              f"DPI aware {dpi}; monitors {len(backend.monitors())}; "
              f"RFCOMM address ABI {len(bluetooth._rfcomm_address('12:34:56:78:90:AB'))} bytes; "
              f"BLE {BleakClientWinRT.__name__}; signing {Ed25519PublicKey.__name__}; "
              f"tray {Icon.__module__}; pairing QR {qr_width}px; "
              f"media {GlobalSystemMediaTransportControlsSessionManager.__name__}; audio {pyaudiowpatch.paInt16}; "
              f"audio worker ready {audio_worker_ready}; WASAPI format {ct.sizeof(WaveFormat)} bytes; browser audio page {PAGE.stat().st_size} bytes")
    if destination:
        destination.write_text(result + "\n", encoding="utf-8")
    else:
        print(result)
    return 0 if audio_worker_ready else 4


def _configure_logging():
    logs = Path(os.environ.get("LOCALAPPDATA", Path.home())) / "PocketInput" / "logs"
    logs.mkdir(parents=True, exist_ok=True)
    handler = RotatingFileHandler(logs / "agent.log", maxBytes=1048576, backupCount=5, encoding="utf-8")
    logging.basicConfig(level=logging.INFO, handlers=[handler],
                        format="%(asctime)s %(levelname)s %(threadName)s %(message)s")
    return logs


def _apply_update(target, pid):
    from .update import Updater

    directory = Path(os.environ["APPDATA"]) / "PocketInput"
    try:
        Updater(directory).replace(Path(target).resolve(), int(pid))
    except Exception as error:
        LOG.error("signed_update_install_failed reason=%s", type(error).__name__)
        from ctypes import wintypes as wt
        from tkinter import messagebox

        from .tray_strings import RUSSIAN
        from .wininput import api, kernel32

        language = api(kernel32, "GetUserDefaultUILanguage", wt.WORD)()
        message = "Could not finish the update. Open Pocket Input again. Details are in the event log."
        messagebox.showerror("Pocket Input", RUSSIAN[message] if language & 0x3FF == 0x19 else message)
        return 5
    return 6


def _run_agent(instance):
    from .startup import update_legacy_entry

    phase = "initializing"
    result = 5
    controller = None
    try:
        from . import bluetooth, tray
        from .config import ConfigStore
        from .controller import Controller
        from .update import Updater
        from .windows_snip import WindowsScreenSnip
        from .wininput import CalibrationMarker, WindowsInput, enable_dpi

        dpi = enable_dpi()
        LOG.info("desktop_ready dpi_aware=%s", dpi)
        try:
            update_legacy_entry()
        except OSError as error:
            LOG.warning("startup_entry_update_failed reason=%s", type(error).__name__)
        store = ConfigStore()
        controller = Controller(store, WindowsInput(dpi), CalibrationMarker(), bluetooth.connect,
                                Updater(store.path.parent),
                                screen_snip=WindowsScreenSnip())
        phase = "tray"
        tray.run(controller, store, instance=instance)
        result = 0
    except Exception as error:
        LOG.error("agent_start_or_tray_failed phase=%s reason=%s", phase, type(error).__name__)
    finally:
        if controller is not None:
            try:
                controller.close()
            except Exception as error:
                LOG.error("agent_shutdown_failed reason=%s", type(error).__name__)
                result = 5
        LOG.info("stop pid=%d exit=%d", os.getpid(), result)
    return result


def main(argv=None):
    multiprocessing.freeze_support()
    parser = argparse.ArgumentParser(prog="Pocket Input")
    parser.add_argument("--version", action="version", version=__version__)
    parser.add_argument("--diagnose", action="store_true", help="check the executable and Windows API without input")
    parser.add_argument("--diagnose-output", type=Path, help="write the smoke-test result to a file")
    parser.add_argument(AUTOSTART_FLAG, action="store_true", help="start in the system tray")
    parser.add_argument("--apply-staged-update", nargs=2, metavar=("TARGET", "PID"), help=argparse.SUPPRESS)
    options = parser.parse_args(argv)
    if os.name != "nt":
        parser.exit(1, "Pocket Input agent requires Windows.\n")
    if options.diagnose or options.diagnose_output:
        return _diagnose(options.diagnose_output)
    if options.apply_staged_update:
        _configure_logging()
        return _apply_update(*options.apply_staged_update)

    from .single_instance import AgentInstance
    from .startup_diagnostics import crash_diagnostics

    try:
        instance = AgentInstance()
    except OSError:
        return 3
    with instance:
        if not instance.primary:
            if options.autostart or instance.request_activation():
                return 0
            from .windows_snip import UI_LANGUAGE
            russian = UI_LANGUAGE() & 0x3ff == 0x19
            message = ("Pocket Input уже работает. Откройте меню его значка в трее, нажмите «Выйти» "
                       "и снова запустите эту версию." if russian else
                       "Pocket Input is already running. Open its tray menu, choose Exit, then launch this version again.")
            ct.windll.user32.MessageBoxW(None, message, "Pocket Input", 0x40)
            return 3
        logs = _configure_logging()
        with crash_diagnostics(logs):
            LOG.info("start version=%s launch=%s pid=%d", __version__,
                     "sign-in" if options.autostart else "manual", os.getpid())
            if not options.autostart:
                instance.request_activation()
            return _run_agent(instance)


if __name__ == "__main__":
    sys.exit(main())
