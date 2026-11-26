import platform
from collections.abc import Mapping

from . import __version__

APP_NAME = "Pocket Input"
APP_TITLE = f"{APP_NAME} {__version__}"

STATE_LABELS = {
    "active": "Active", "ready": "Active", "connected": "Active",
    "paused": "Paused", "locked": "Locked", "blocked": "Locked",
    "cleanup_pending": "Locked", "connecting": "Connecting", "handshake": "Connecting",
    "reconnecting": "Connecting", "authenticated": "Connecting", "degraded": "Link error", "error": "Link error",
    "waiting": "No phone selected", "unpaired": "No phone selected", "no_device": "No phone selected",
}
ERROR_LABELS = {
    "AUTH": "Could not verify the pairing key",
    "VERSION": "Agent and phone protocol versions differ",
    "INJECT": "Windows rejected input",
    "idle": "Idle timeout",
    "paused": "Paused manually",
    "windows_locked": "Windows is locked",
    "desktop_unavailable": "Windows desktop is unavailable",
}
POINTER_LABELS = {
    "needs_calibration": "Calibration required",
    "calibrating": "Calibrating",
    "ready": "Calibration accepted. Waiting for the first movement",
    "movement_applied": "Windows accepted movement",
    "optical_expired": "Camera control expired. Show the QR code again",
}


def display_text(value) -> str:
    return "".join(letter for letter in str(value) if letter.isprintable())[:248]


def connection_label(snapshot: Mapping, translate) -> str:
    state = str(snapshot.get("state", "")).lower()
    label = STATE_LABELS.get(state, "Link error" if snapshot.get("error") else "Disconnected")
    if snapshot.get("locked") and state == "active":
        label = "Locked"
    return translate(label)


def connection_status_line(snapshot: Mapping, translate) -> str:
    label = connection_label(snapshot, translate)
    peer = snapshot.get("peer")
    return f"{label} · {display_text(peer)}" if peer else label


def _pointer_label(snapshot, translate):
    state = str(snapshot.get("state", "")).lower()
    pointer = snapshot.get("pointer")
    age = snapshot.get("pointer_motion_age_s")
    if snapshot.get("locked") or state in ("locked", "paused", "blocked", "cleanup_pending"):
        label = "Input is locked"
    elif state not in ("active", "ready", "connected"):
        label = "No active connection"
    elif snapshot.get("pointer_optical") and pointer == "calibrating":
        label = "Camera QR code is visible"
    elif snapshot.get("pointer_optical") and pointer == "ready":
        label = "Camera control active. Waiting for movement"
    elif pointer in ("ready", "movement_applied") and age is not None:
        if age >= 2:
            return translate("Last movement accepted {seconds} s ago").format(seconds=int(age))
        label = POINTER_LABELS["movement_applied"]
    else:
        unavailable = "Unavailable over BLE" if snapshot.get("mode") == "ble" else "Unavailable"
        label = POINTER_LABELS.get(pointer, unavailable)
    return translate(label)


def pointer_line(snapshot, translate):
    return f"{translate('Pointer')}: {_pointer_label(snapshot, translate)}"


def summary(snapshot: Mapping, translate=lambda value: value, warnings=()) -> str:
    mode = str(snapshot.get("mode", "")).lower()
    mode = mode.upper() if mode == "ble" else "RFCOMM" if mode == "rfcomm" else "…"
    lines = [APP_TITLE, f"Windows {platform.release()}",
             f"{translate('State')}: {connection_label(snapshot, translate)}", f"{translate('Transport')}: {mode}",
             pointer_line(snapshot, translate)]
    if snapshot.get("error"):
        reason = display_text(snapshot["error"])
        lines.append(f"{translate('Error')}: {translate(ERROR_LABELS.get(reason, reason))}")
    counters = snapshot.get("counters")
    if isinstance(counters, Mapping):
        useful = [f"{display_text(key)}={value}" for key, value in counters.items() if type(value) in (int, float)]
        if useful:
            lines.append(f"{translate('Counters')}: {', '.join(useful)}")
    lines.extend(translate(warning) for warning in warnings)
    return "\n".join(lines)
