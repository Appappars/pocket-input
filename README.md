# PocketInput 🖱⌨

Turn an Android phone into a Bluetooth mouse and keyboard for Windows. Use the system HID connection or run the portable Windows agent for Unicode input and a motion-controlled pointer.

[![Kotlin](https://img.shields.io/badge/Kotlin-2.0-7F52FF?logo=kotlin)](https://kotlinlang.org)
[![API](https://img.shields.io/badge/API%2028+-44CC11?logo=android)](https://developer.android.com)
[![License](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)

---

## Features

| | |
|---|---|
| **Trackpad** | Tap, drag & drop, right-click (long press), two-finger scroll, pinch zoom, edge auto-move while dragging |
| **Keyboard** | Phone IME, control keys and shortcuts. Agent mode sends Unicode text, including Cyrillic, CJK and emoji. |
| **PC screenshots** | Capture a region from the remote or the Android Quick Settings tile. Save or share the PNG and copy Russian or English text from it offline. |
| **Share to PC** | Send one image, link or text from Android’s Share menu to the Windows clipboard. |
| **PC player** | Select a Windows player, control supported playback actions, adjust the named PC output or start a separate, PC-approved audio stream to the phone. |
| **Gesture tuning** | Adjust double-tap window, hold-to-drag delay, long-press threshold, tap slop — all from settings |
| **Diagnostics** | See your report rate (Hz), queue delay, send failures, connection history — measure, don't guess |
| **Scroll** | Invert, adjust gain, fine-grained control |
| **Modifiers** | Tap Ctrl/Shift/Alt/Win to arm for the next key, double-tap to latch |
| **Themes** | Light and dark |
| **HID** | Standard Bluetooth keyboard and mouse. The PC uses its built-in HID driver. |
| **Windows agent** | Desktop window for Bluetooth input, PC audio and screenshots, with an IMU pointer and one-monitor calibration. |

## How it works

PocketInput uses Android's [`BluetoothHidDevice`](https://developer.android.com/reference/android/bluetooth/BluetoothHidDevice) API (API 28+) to register as a composite HID device. Your PC sees a standard Bluetooth keyboard and mouse.

```
Phone touch → gesture machine → ordered HID queue → Bluetooth sendReport → Windows RAWINPUT
```

The gesture recogniser is a **pure Kotlin state machine** (JVM-tested, no Android dependency). The UI thread only enqueues deltas — the actual send runs on a separate `ScheduledThreadPoolExecutor`, so a held key never blocks cursor motion.

### Design highlights

- **Ordered queue with scheduling.** A click is press → ~40 ms pause → release — scheduled as deadlines on a serial executor, so cursor motion keeps flowing during the pause.
- **Coalescing.** Adjacent motion deltas merge before the 125 Hz send tick; button events between them are preserved.
- **Historical sample replay.** The gesture machine used to receive one touch position per frame (~60 Hz). It now reads `PointerInputChange.historical` to recover the panel's full 120–480 Hz sample rate.
- **Pure gesture state machine.** `IDLE / TAP / POINTER / DRAG / TWO_FINGER / SWIPE` modes, 32+ JVM tests.

## Connecting to the Windows agent

1. Pair the phone and PC in Bluetooth settings if you have not already done so.
2. Run `PocketInput-Agent.exe`. In the main window, choose **Connect a phone**, select the paired phone, and click **Show QR code**.
3. In Pocket Input on the phone, select **Windows agent** and **Scan QR code**. For camera-free setup, show the manual code on Windows and enter it in the Android app.
4. Wait for an active connection, then open the trackpad, keyboard or pointer. The code expires after three minutes. New pairing requires the QR-capable app and agent. Existing saved pairs can reconnect directly.

Keep Pocket Input visible on the phone while controlling the PC. The agent runs as the signed-in user. **Ctrl+Alt+Pause** pauses input from Windows. Open **Overview** for connection and input controls, **Phones** to manage pairing, and **Diagnostics** for the connection summary. Closing the main window keeps the connection in the tray.

To listen on the phone, select **Send sound** on the Windows overview and accept the request on Android. You can remember this permission for the paired PC. Audio continues with the phone screen locked or the app removed from Recents. Stop it from the Android notification or the Windows window or tray.

The Windows agent has a local allowlist. Bluetooth RFCOMM is the primary channel. BLE GATT is available for trackpad and keyboard on compatible paired devices.

## Requirements

- **Phone:** Android 9 (API 28)+ with Bluetooth LE
- **PC:** Bluetooth. The portable agent targets Windows 10 or 11.
- **Pairing:** Start from the PC — "Add Bluetooth device" while the app shows the connection screen

HID sends physical key positions. Its text follows the active Windows keyboard layout.

## Building

```bash
export JAVA_HOME="path/to/jdk-21"
export ANDROID_HOME="path/to/android-sdk"

# Build and test
cd android
./gradlew :app:assembleDebug :app:testDebugUnitTest
```

Debug APK: `android/app/build/outputs/apk/debug/app-debug.apk`

Requires:
- JDK 21
- Android SDK 34 (`platforms;android-34`, `build-tools;34.0.0`)
- Gradle 8.10

### Windows

Run these commands from the repository root in a Windows Python environment:

```powershell
python -m pip install -e './agent[dev]'
python -m pytest agent/tests
python -m pocketinput --diagnose
python -m PyInstaller --onefile --windowed --name PocketInput-Agent --collect-submodules winrt --hidden-import pystray._win32 --collect-data pocketinput --recursive-copy-metadata pocketinput-agent agent/launch.py
```

The last command creates `dist/PocketInput-Agent.exe`. For build checks and signed release publishing, see [Windows agent notes](agent/README.md).
The [implementation plan](spec/PC-AGENT-PLAN.md) and [Bluetooth contract](spec/PC-AGENT-WIRE.md) define the agent scope and supersede the corresponding sections of the original design.

## Measuring latency on the PC

`tools/hid_latency.py` captures RAWINPUT events and reports:

- Report rate (Hz)
- Median / p95 / p99 interval
- Stall/pause breakdown (intervals >1 s are counted as finger pauses)
- Full CSV export

```bash
python tools/hid_latency.py --seconds 30 --csv out.csv
```

## Roadmap

| Phase | What | Status |
|---|---|---|
| **0** | Bluetooth HID registration, basic mouse + keyboard | ✅ Done |
| **1** | Full trackpad + keyboard app UI, IME integration, gesture settings, diagnostics | ✅ Done |
| **2** | Windows agent with authenticated Bluetooth and Unicode | Development builds available, hardware verification pending |
| **3** | IMU pointer with four-corner calibration and one-point recentering | Development builds available, hardware verification pending |
| **4** | ARCore 6DoF pointer | Planned for a later mobile release |

## Project structure

```
pocket-input/
├── android/          # Android app (Kotlin + Compose)
├── agent/            # Windows agent (Python and Win32)
├── spec/             # Design specification (Russian)
├── docs/             # Measurement reports, design docs
└── tools/            # Windows utilities:
    ├── hid_latency.py    # RAWINPUT latency measurement
    └── pc-power-*.ps1    # Windows power tuning for Bluetooth HID
```

## License

MIT
