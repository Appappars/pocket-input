# Windows agent

The portable EXE runs in the interactive Windows 10 or 11 user session. Open the main window and choose **Connect a phone**, choose the phone from the Windows Bluetooth bond list, and show the QR code. Scan it in **Windows agent** mode in the Android app. For manual setup, reveal the code in the same Windows dialog and type it on the phone. The code expires after three minutes. The agent keeps confirmed profiles in `%APPDATA%\PocketInput\agent.yaml`, with keys protected by Windows DPAPI. Diagnostic logs rotate under `%LOCALAPPDATA%\PocketInput\logs`.

The app uses secure RFCOMM by default. BLE GATT is available for keyboard and trackpad when the phone supports advertising and both sides can use the system Bluetooth bond. Set the optional BLE address in the trust dialog if the paired device uses a different BLE address.

Use **Pause input** or **Ctrl+Alt+Pause** to stop input from Windows. A manual pause or idle timeout releases held inputs. An active audio stream using protocol 1.9 can continue. Locking Windows stops the stream and suspends remote control until you allow input again.

To listen to PC sound, connect the headphones to the phone and choose **Send sound** in Pocket Input. When Windows has no playback device, **Choose a tab** can capture a video directly in Chrome or Edge. Open the video in the same browser profile and enable tab audio in the sharing dialog.

For games and several apps on a PC without a playback device, open **Sound for all apps**. Its optional, interactive VB-CABLE installer adds a virtual Windows output. After installation, restart Windows, select **CABLE Input** as the default playback device and start a new sound session. The agent includes the original VB-CABLE package from VB-Audio. VB-CABLE is donationware and users can support its developer. [VB-Audio product page](https://vb-audio.com/Cable/) · [Licensing and distribution](https://vb-audio.com/Services/licensing.htm)

Unicode and Auto send UTF-16 through Windows SendInput. If a specific application expects paste, select **Clipboard** in Settings before typing. The agent temporarily stages text, checks the foreground window and restores the previous clipboard if Windows still reports the same clipboard sequence. Clipboard contents that cannot be preserved cause the paste to be declined.

The pointer uses RFCOMM. Aim at the four Windows markers and then check the center. With Android 0.5.4 and agent 0.1.10, open **Pointer settings**, select another monitor and calibrate it from the same position. **All calibrated monitors** lets the pointer cross between them. Changing the desktop layout or starting a new session requires calibration. Use **Recenter pointer** on the selected monitor after changing position.

**Camera pointer** uses ARCore on a compatible Android phone. Open it from **Pointer**, choose the monitor and show the temporary mark on Windows. Point the rear camera at the mark and move the phone slightly sideways until Windows confirms calibration. The mark clears after calibration. Point with the crosshair and move or rotate the phone to move the cursor. Tracking pauses when the camera loses the reference pose.

**Monitor through camera** works with the rear camera and Windows agent 0.1.9 or later. Show the QR reference, aim at the monitor and select **Control cursor**. Keep the QR in view and slide, raise or lower the phone to move the cursor. Select **Click** to click at the crosshair or **Stop** to hide the reference.

## Build and check

From the repository root, use Windows Python 3.11 or later:

```powershell
python -m pip install -e './agent[dev]'
python -m pytest agent/tests
python -m pocketinput --diagnose
python -m PyInstaller --onefile --windowed --name PocketInput-Agent --collect-submodules winrt --collect-data winrt --hidden-import pystray._win32 --collect-data pocketinput --recursive-copy-metadata pocketinput-agent agent/launch.py
```

A packaged smoke test can run without a tray, input or Bluetooth pairing:

```powershell
$report = Join-Path $PWD 'agent-smoke.txt'
$run = Start-Process '.\dist\PocketInput-Agent.exe' -ArgumentList '--diagnose-output', ('"' + $report + '"') -WindowStyle Hidden -Wait -PassThru
$run.ExitCode
Get-Content -LiteralPath $report
```

The unit tests exercise authenticated framing, duplicate ACKs and rollover, Unicode delivery, negative virtual monitor origins, release after interrupted input, DPAPI, and Win32 Bluetooth socket configuration. The packaged smoke test checks native ABI and dependency loading. A physical Android/Windows pair is required for Bluetooth service discovery and GATT, actual input delivery, sleep/lock recovery, focus and clipboard compatibility, and pointer accuracy.

## Signed Windows releases

Update checking requires the trusted 32-byte Ed25519 public key in `%APPDATA%\PocketInput\update-key.hex`. The project release owner supplies this key independently of the update files.

Publish the portable executable as `PocketInput-Agent.exe` in the `agent-vX.Y.Z` GitHub release. Include `pocket-input-agent-update.json` with `version`, the lowercase hex SHA-256 `sha256`, and the hex Ed25519 `signature` over the ASCII string `Pocket Input Windows update v1\n<version>\n<sha256>\n`, with literal line feeds. The update check reads the manifest from the latest GitHub release of this project. Installation requires a newer signed version, downloads a matching executable into the user's update directory, and preserves the previous executable beside the installed one for manual rollback.
