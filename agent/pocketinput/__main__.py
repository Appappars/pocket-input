"""Run the Windows agent in the signed-in user's desktop session."""

import argparse
import ctypes as ct
import logging
import os
import sys
from ctypes import wintypes as wt
from logging.handlers import RotatingFileHandler
from pathlib import Path

from . import __version__

LOG = logging.getLogger(__name__)

def main():
    parser = argparse.ArgumentParser(prog="Pocket Input")
    parser.add_argument("--version", action="version", version=__version__)
    parser.add_argument("--diagnose", action="store_true", help="check the executable and Windows API without input")
    parser.add_argument("--diagnose-output", type=Path, help="write the smoke-test result to a file")
    parser.add_argument("--apply-staged-update", nargs=2, metavar=("TARGET", "PID"), help=argparse.SUPPRESS)
    options = parser.parse_args()
    if os.name != "nt":
        parser.exit(1, "Pocket Input agent requires Windows.\n")

    from .wininput import (
        CalibrationMarker,
        Input,
        WindowsInput,
        api,
        enable_dpi,
        kernel32,
    )
    from .windows_snip import WindowsScreenSnip

    dpi = enable_dpi()
    backend = WindowsInput(dpi)
    if options.diagnose or options.diagnose_output:
        from bleak.backends.winrt.client import BleakClientWinRT
        from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PublicKey
        from pystray._win32 import Icon

        import pyaudiowpatch
        from winrt.windows.media.control import GlobalSystemMediaTransportControlsSessionManager
        from .desktop_audio import MonoEncoder
        from .tab_audio import PAGE
        from .windows_audio_mix import WaveFormat
        from . import bluetooth
        from .pairing import QR_PREFIX
        from .pairing_dialog import qr_image

        MonoEncoder(1, 16000)
        qr_width = qr_image(QR_PREFIX + "0123456789abcdef" * 2).width
        result = (f"Pocket Input {__version__}; SendInput ABI {ct.sizeof(Input)} bytes; "
                  f"DPI aware {dpi}; monitors {len(backend.monitors())}; "
                  f"RFCOMM address ABI {len(bluetooth._rfcomm_address('12:34:56:78:90:AB'))} bytes; "
                  f"BLE {BleakClientWinRT.__name__}; signing {Ed25519PublicKey.__name__}; "
                  f"tray {Icon.__module__}; pairing QR {qr_width}px; "
                  f"media {GlobalSystemMediaTransportControlsSessionManager.__name__}; audio {pyaudiowpatch.paInt16}; "
                  f"WASAPI format {ct.sizeof(WaveFormat)} bytes; browser audio page {PAGE.stat().st_size} bytes")
        if options.diagnose_output:
            options.diagnose_output.write_text(result + "\n", encoding="utf-8")
        else:
            print(result)
        return 0

    logs = Path(os.environ.get("LOCALAPPDATA", Path.home())) / "PocketInput" / "logs"
    logs.mkdir(parents=True, exist_ok=True)
    handler = RotatingFileHandler(logs / "agent.log", maxBytes=1048576, backupCount=5, encoding="utf-8")
    logging.basicConfig(level=logging.INFO, handlers=[handler],
                        format="%(asctime)s %(levelname)s %(threadName)s %(message)s")
    if options.apply_staged_update:
        from .update import Updater
        directory = Path(os.environ["APPDATA"]) / "PocketInput"
        try:
            Updater(directory).replace(Path(options.apply_staged_update[0]).resolve(),
                                       int(options.apply_staged_update[1]))
        except Exception:
            LOG.exception("signed_update_install_failed")
            from tkinter import messagebox

            from .tray_strings import RUSSIAN

            language = api(kernel32, "GetUserDefaultUILanguage", wt.WORD)()
            message = "Could not finish the update. Open Pocket Input again. Details are in the event log."
            messagebox.showerror("Pocket Input", RUSSIAN[message] if language & 0x3FF == 0x19 else message)
            return 5
        return 6

    create_mutex = api(kernel32, "CreateMutexW", wt.HANDLE, ct.c_void_p, wt.BOOL, wt.LPCWSTR)
    close_handle = api(kernel32, "CloseHandle", wt.BOOL, wt.HANDLE)
    mutex = create_mutex(None, False, "Local\\PocketInput.Agent")
    if not mutex:
        return 3
    if ct.get_last_error() == 183:
        close_handle(mutex)
        return 3
    LOG.info("start version=%s dpi_aware=%s", __version__, dpi)
    controller = None
    try:
        from . import bluetooth, tray
        from .config import ConfigStore
        from .controller import Controller
        from .update import Updater

        store = ConfigStore()
        controller = Controller(store, backend, CalibrationMarker(), bluetooth.connect, Updater(store.path.parent),
                                screen_snip=WindowsScreenSnip())
        tray.run(controller, store)
        return 0
    except Exception:
        LOG.exception("agent_start_or_tray_failed")
        return 5
    finally:
        if controller is not None:
            controller.close()
        close_handle(mutex)
        LOG.info("stop")


if __name__ == "__main__":
    sys.exit(main())
