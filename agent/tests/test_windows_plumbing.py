import ctypes
import os
import socket
import struct
import subprocess
import sys
import tempfile
import unittest
from contextlib import nullcontext
from pathlib import Path
from unittest.mock import Mock, patch
from uuid import UUID

from pocketinput import __version__, bluetooth, config, tray
from pocketinput.tray_strings import RUSSIAN

ADDRESS = "12:34:56:78:9A:BC"
BLE_ADDRESS = "21:43:65:87:A9:CB"
KEY = bytes.fromhex("00112233445566778899AABBCCDDEEFF")


class ConfigTests(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.path = Path(folder.name) / "agent.yaml"
        self.store = config.ConfigStore(self.path)

    @unittest.skipUnless(os.name == "nt", "Requires Windows DPAPI")
    def test_allowlist_reloads_replaces_and_revokes_dpapi_key(self):
        self.assertIsNone(self.store.load().selected)
        self.store.pair("Телефон", ADDRESS.lower(), KEY, BLE_ADDRESS)
        persisted = self.path.read_text(encoding="utf-8")
        self.assertNotIn(KEY.hex(), persisted.lower())
        self.assertNotIn("ABEiM0RVZneImaq7zN3u/w==", persisted)
        other = config.ConfigStore(self.path)
        self.assertEqual(other.load().selected, config.Device("Телефон", ADDRESS, KEY, BLE_ADDRESS))
        self.assertNotIn(repr(KEY), repr(other.load()))
        self.store.pair("Телефон", ADDRESS, b"x" * 16)
        self.assertEqual(other.load().selected.key, b"x" * 16)
        self.store.revoke(ADDRESS)
        self.assertEqual(other.load().devices, ())
        self.assertIsNone(other.load().selected)

    @unittest.skipUnless(os.name == "nt", "Requires Windows DPAPI")
    def test_failed_replace_keeps_old_allowlist(self):
        self.store.pair("Phone", ADDRESS, KEY)
        saved = self.path.read_bytes()
        with (patch.object(config.os, "replace", side_effect=PermissionError),
              self.assertRaisesRegex(config.ConfigError, "Could not save")):
            self.store.revoke(ADDRESS)
        self.assertEqual(self.path.read_bytes(), saved)
        self.assertEqual(self.store.load().selected.key, KEY)
        self.assertEqual(list(self.path.parent.iterdir()), [self.path])

    def test_external_edit_is_loaded_and_bad_content_cannot_replace_snapshot(self):
        self.store.set_inject_method("unicode")
        self.path.write_text("version: 1\ninput: {inject_method: clipboard}\n", encoding="utf-8")
        self.assertEqual(self.store.load().inject_method, "clipboard")
        self.path.write_text("version: 1\nversion: 2\n", encoding="utf-8")
        with self.assertRaisesRegex(config.ConfigError, "duplicate"):
            self.store.load()
        with self.assertRaises(config.ConfigError):
            self.store.set_inject_method("unicode")

    def test_normalizes_grouped_key_and_rejects_invalid_address(self):
        self.assertEqual(config.parse_key("0011 2233 4455 6677\n8899 AABB CCDD EEFF"), KEY)
        for value in (None, "foo", "00:00:00:00:00:00", "FF:FF:FF:FF:FF:FF"):
            with self.assertRaises(config.ConfigError):
                config.normalize_address(value)


class BluetoothTests(unittest.TestCase):
    def test_rfcomm_sdp_sockaddr(self):
        raw = bluetooth._rfcomm_address(ADDRESS)
        self.assertEqual(len(raw), 30)
        family, address, service, channel = struct.unpack("<HQ16sI", raw)
        self.assertEqual(family, 32)
        self.assertEqual(address, 0x123456789ABC)
        self.assertEqual(UUID(bytes_le=service), UUID(bluetooth.SERVICE_UUID))
        self.assertEqual(channel, 0)

    @unittest.skipUnless(os.name == "nt", "Requires Windows AF_BTH")
    def test_native_rfcomm_security_flags_and_device_enumeration_abi(self):
        try:
            client = socket.socket(32, socket.SOCK_STREAM, 3)
        except OSError as error:
            self.skipTest(f"Bluetooth socket unavailable, winerror={error.winerror}")
        with client:
            client.setsockopt(3, bluetooth.SO_BTH_AUTHENTICATE, 1)
            client.setsockopt(3, bluetooth.SO_BTH_ENCRYPT, 1)
        api = ctypes.WinDLL("bthprops.cpl")
        self.assertTrue(api.BluetoothFindFirstDevice)
        self.assertEqual(ctypes.sizeof(bluetooth._DeviceInfo), 560)
        self.assertEqual(bluetooth._DeviceInfo.address.offset, 8)
        self.assertEqual(bluetooth._DeviceInfo.name.offset, 64)

    @unittest.skipUnless(os.name == "nt", "Requires Windows transport selector")
    def test_connect_refuses_unpaired_and_uses_configured_ble_address(self):
        device = config.Device("Phone", ADDRESS, KEY, BLE_ADDRESS)
        with patch.object(bluetooth, "paired_devices", return_value=()), patch.object(bluetooth, "_BleStream") as stream:
            with self.assertRaisesRegex(OSError, "no longer paired"):
                bluetooth.connect(device, "ble")
            stream.assert_not_called()
        peers = (bluetooth.PairedDevice("Phone", ADDRESS),)
        with patch.object(bluetooth, "paired_devices", return_value=peers), patch.object(bluetooth, "_BleStream") as stream:
            bluetooth.connect(device, "ble")
            bluetooth.connect(config.Device("Phone", ADDRESS, KEY), "ble")
            self.assertEqual([call.args for call in stream.call_args_list], [(BLE_ADDRESS,), (ADDRESS,)])

    def test_ble_fragmentation_partial_reads_eof_and_write_with_response(self):
        try:
            import bleak
        except ImportError:
            self.skipTest("Bleak not installed")

        class Client:
            async def connect(self):
                pass

            async def start_notify(self, uuid, callback):
                self.notification_uuid = uuid
                self.callback = callback

            async def write_gatt_char(self, uuid, data, *, response):
                writes.append((uuid, data, response))

            async def disconnect(self):
                pass

        client = Client()
        writes = []
        with patch.object(bleak, "BleakClient", return_value=client) as create:
            stream = bluetooth._BleStream(BLE_ADDRESS)
        self.addCleanup(stream.close)
        self.assertFalse(create.call_args.kwargs["pair"])
        self.assertEqual(client.notification_uuid, bluetooth.BLE_TX_UUID)
        stream.write(bytes(range(28)))
        self.assertEqual(writes, [(bluetooth.BLE_RX_UUID, bytes(range(20)), True),
                                  (bluetooth.BLE_RX_UUID, bytes(range(20, 28)), True)])
        with self.assertRaises(socket.timeout):
            stream.read(28)
        client.callback(None, bytes(range(20)))
        client.callback(None, bytes(range(20, 28)))
        self.assertEqual(stream.read(16), bytes(range(16)))
        self.assertEqual(stream.read(28), bytes(range(16, 28)))
        client.callback(None, bytes(21))
        self.assertEqual(stream.read(28), b"")
        with self.assertRaises(OSError):
            stream.write(b"x")


@unittest.skipUnless(os.name == "nt", "Requires the Win32 marker bindings")
class CalibrationMarkerTests(unittest.TestCase):
    def test_timed_out_hide_retries_without_hiding_a_new_generation(self):
        from pocketinput import wininput

        marker = wininput.CalibrationMarker()
        marker.handle = 1
        marker.marker_generation = 3
        with (
            patch.object(marker, "_call", return_value=False),
            patch.object(wininput, "POST_WINDOW") as post,
            patch.object(wininput, "SHOW") as show,
        ):
            self.assertFalse(marker.hide())
            post.assert_called_once_with(1, wininput.MARK_HIDE, 3, 0)
            marker.marker_generation = 4
            marker._dispatch(1, wininput.MARK_HIDE, 3, 0)
            show.assert_not_called()
            marker._dispatch(1, wininput.MARK_HIDE, 4, 0)
            show.assert_called_once_with(1, 0)

    def test_spatial_bitmap_is_painted_before_success_and_hidden_on_failure(self):
        from pocketinput import wininput

        marker = wininput.CalibrationMarker()
        marker.handle = 1
        position = Mock(return_value=True)
        opacity = Mock(return_value=True)
        dib = Mock(return_value=432)
        hide = Mock()

        def dispatch(message, x=0, y=0):
            return marker._dispatch(marker.handle, message, x, y)

        with (
            patch.object(marker, "_ensure_window"),
            patch.object(marker, "_call", side_effect=dispatch),
            patch.object(wininput, "POSITION", position),
            patch.object(wininput, "LAYER", opacity),
            patch.object(wininput, "INVALIDATE", return_value=True),
            patch.object(wininput, "UPDATE_WINDOW", side_effect=lambda _window: dispatch(wininput.WM_PAINT) == 0),
            patch.object(wininput, "BEGIN_PAINT", return_value=1),
            patch.object(wininput, "END_PAINT"),
            patch.object(wininput, "SET_DIB", dib),
            patch.object(wininput, "SHOW", hide),
        ):
            marker.show_spatial(-300, -400, 432)
            self.assertEqual(position.call_args.args[2:], (-300, -400, 432, 432, 0x0050))
            opacity.assert_called_with(marker.handle, 0, 255, 2)
            header, pixels = marker.bitmap
            self.assertEqual((header.size, header.width, header.height, header.bits), (40, 432, -432, 32))
            self.assertEqual(len(pixels.raw), 432 * 432 * 4 + 1)
            dib.assert_called_once()
            self.assertTrue(marker.hide())
            self.assertIsNone(marker.bitmap)
            marker.show_optical(-310, -410, 432)
            self.assertEqual(position.call_args.args[2:], (-310, -410, 432, 432, 0x0050))
            self.assertEqual(marker.bitmap[1].raw[:4], b"\xff" * 4)
            self.assertTrue(marker.hide())
            marker.show(10, 20)
            self.assertEqual(position.call_args.args[2:], (-3, 7, 27, 27, 0x0050))
            opacity.assert_called_with(marker.handle, 0, 240, 2)
            dib.return_value = 0
            with self.assertRaises(wininput.InjectionFailure):
                marker.show_spatial(0, 0, 432)
            hide.assert_called_with(marker.handle, 0)
            self.assertIsNone(marker.bitmap)


class TrayTests(unittest.TestCase):
    @unittest.skipUnless(os.name == "nt", "Requires Windows registry")
    def test_startup_only_checked_for_current_executable(self):
        import winreg

        command = subprocess.list2cmdline([sys.executable])
        with patch.object(winreg, "OpenKey", return_value=nullcontext(None)), patch.object(winreg, "QueryValueEx") as query:
            query.return_value = (command, winreg.REG_SZ)
            self.assertTrue(tray._startup_enabled())
            query.return_value = ('"C:\\Previous Windows agent\\PocketInput-Agent.exe"', winreg.REG_SZ)
            self.assertFalse(tray._startup_enabled())

    def test_resume_does_not_clear_windows_lock_and_shortcut_pauses(self):
        controller = Mock()
        events = tray._WinEvents(controller)
        events.session(7, 1)
        events.power(4, 0)
        events.power(18, 0)
        controller.set_windows_locked.assert_called_once_with(True)
        events.session(8, 1)
        self.assertEqual([call.args for call in controller.set_windows_locked.call_args_list], [(True,), (False,)])
        events.hotkey(0, 0)
        controller.pause.assert_not_called()
        events.hotkey(tray.EMERGENCY_HOTKEY, 0)
        controller.pause.assert_called_once_with()

    def test_summary_uses_only_session_state_and_numeric_counters(self):
        result = tray.summary({"state": "active", "mode": "rfcomm", "peer": "Private phone",
                               "counters": {"frames": 3, "key": "private"}})
        self.assertIn("State: Active", result)
        self.assertIn("RFCOMM", result)
        self.assertIn("frames=3", result)
        self.assertNotIn("Private phone", result)
        self.assertNotIn("private", result)

    def test_summary_distinguishes_negotiation_calibration_and_applied_pointer_movement(self):
        active = {"state": "active", "mode": "rfcomm"}
        for pointer, expected in (
            ("needs_calibration", "Calibration required"),
            ("calibrating", "Calibrating"),
            ("ready", "Calibration accepted"),
            ("movement_applied", "Windows accepted movement"),
        ):
            with self.subTest(pointer=pointer):
                self.assertIn(f"Pointer: {expected}", tray.summary({**active, "pointer": pointer}))
        self.assertIn("Pointer: Unavailable over BLE",
                      tray.summary({"state": "active", "mode": "ble", "pointer": "unavailable"}))
        self.assertIn("Pointer: Input is locked", tray.summary({**active, "locked": True, "pointer": "movement_applied"}))
        self.assertIn("Pointer: No active connection",
                      tray.summary({"state": "disconnected", "pointer": "movement_applied"}))
        self.assertIn("Указка: Windows приняла движение", tray.summary(
            {**active, "pointer": "movement_applied"}, lambda value: RUSSIAN.get(value, value),
        ))
        recent = {**active, "pointer": "movement_applied", "pointer_motion_age_s": 0.5}
        self.assertIn("Pointer: Windows accepted movement", tray.summary(recent))
        self.assertIn("Указка: Последнее движение принято 9 с назад", tray.summary(
            {**recent, "pointer_motion_age_s": 9.25}, lambda value: RUSSIAN.get(value, value),
        ))
        self.assertIn("Pointer: Camera QR code is visible", tray.summary(
            {**active, "pointer": "calibrating", "pointer_optical": True},
        ))
        self.assertIn("Pointer: Camera control active. Waiting for movement", tray.summary(
            {**active, "pointer": "ready", "pointer_optical": True},
        ))
        self.assertIn("Pointer: Camera control expired", tray.summary({**active, "pointer": "optical_expired"}))

    @unittest.skipUnless(os.name == "nt", "Requires pystray Windows backend")
    def test_win32_menu_wires_reconnect_updates_and_exit_without_opening_windows(self):
        try:
            import pystray
        except ImportError:
            self.skipTest("pystray not installed")
        controller = Mock()
        controller.snapshot.return_value = {
            "state": "active", "mode": "rfcomm", "update_available": True, "pointer": "needs_calibration",
        }
        device = config.Device("Phone", ADDRESS, KEY)
        store = Mock()
        store.load.return_value = config.Settings((device,), device)
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        store.path = Path(folder.name) / "agent.yaml"
        seen = []

        def inspect_menu(icon):
            icon.refresh()
            self.assertTrue(icon.title.startswith(f"Pocket Input {__version__}"))
            version, = (entry for entry in icon.menu if entry.text == f"Pocket Input {__version__}")
            self.assertFalse(version.enabled)
            pointer, = (entry for entry in icon.menu if entry.text in (
                "Pointer: Calibration required", "Указка: Нужна калибровка",
            ))
            self.assertFalse(pointer.enabled)
            with patch.object(icon, "refresh"), patch.object(icon, "notify"), patch.object(icon, "stop") as stop:
                icon.update_check_after = float("inf")
                label = "Updates require a release key"
                unconfigured, = (entry for entry in icon.menu if entry.text in (label, RUSSIAN[label]))
                self.assertFalse(unconfigured.enabled)
                self.assertNotIn("Check for updates", [entry.text for entry in icon.menu])
                store.path.with_name("update-key.hex").write_text("00" * 32, encoding="ascii")
                seen.extend(entry.text for entry in icon.menu)
                for english, russian in (("Reconnect", "Переподключить"),
                                         ("Check for updates", "Проверить обновления"),
                                         ("Install update", "Установить обновление")):
                    match, = (entry for entry in icon.menu if entry.text in (english, russian))
                    self.assertTrue(match.enabled)
                    match(icon)
                    icon.on_timer(0, 0)
                stop.assert_called_once_with()
                match, = (entry for entry in icon.menu if entry.text in ("Exit", "Выход"))
                match(icon)
                self.assertEqual(stop.call_count, 2)

        def launch_inline(*, target, **_kwargs):
            return Mock(start=target)

        with patch.object(pystray.Icon, "run", inspect_menu), patch.object(tray, "Thread", launch_inline):
            tray.run(controller, store)
        controller.reconnect.assert_called_once_with()
        controller.check_updates.assert_called_once_with()
        controller.apply_update.assert_called_once_with()
        controller.close.assert_called_once_with()
        self.assertTrue(seen)


if __name__ == "__main__":
    unittest.main()
