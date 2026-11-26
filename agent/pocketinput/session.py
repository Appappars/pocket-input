"""The authenticated connection and its bounded, single-owner input queue."""

import logging
import struct
import time
from queue import Empty

from .desktop_controls import DesktopControls
from .desktop_services import DesktopServices
from .input_lane import InputLane, PointerUpdate
from .display_layout import display_layout_digest, send_geometry
from .injector import InjectionFailure
from .pairing import PAIR_READY
from .protocol import (
    DESKTOP_TYPES,
    CAP_INPUT,
    CAP_POINTER,
    CAP_POINTER_FEEDBACK,
    CAP_POINTER_LIVE,
    CAP_POINTER_OPTICAL,
    CAP_POINTER_SPATIAL,
    CAP_STATUS,
    CAP_TEXT,
    MINOR,
    MOTION,
    POINTER,
    PRACTICE_MODE,
    RELIABLE,
    SNIP_MINOR,
    Error,
    Kind,
    PointerState,
    ProtocolError,
    Reader,
    Sequencer,
    Writer,
    authenticate,
)
from .screen_snip import SnipTransfer

LOG = logging.getLogger(__name__)
POINTER_RECEIPT_INTERVAL_S = 0.5
SNIP_COMMANDS = {Kind.SNIP_REQUEST, Kind.SNIP_CANCEL}
ALLOWED = set(DESKTOP_TYPES) | RELIABLE | MOTION | SNIP_COMMANDS | {Kind.WHEEL, Kind.NOOP, Kind.HEARTBEAT, Kind.ACK, Kind.ERROR}


def session(stream, device, controller, *, confirm_pairing=None, pairing_cancelled=None, screen_snip=None):
    def cancelled():
        return controller.cancelled() or (pairing_cancelled is not None and pairing_cancelled())

    def snip_permitted():
        return not cancelled() and not controller.lock_reason() and controller.backend.interactive()

    reader, writer = Reader(stream, cancelled), Writer(stream)
    incoming = Sequencer()
    monitors = controller.backend.monitors() if stream.mode == "rfcomm" else []
    available = CAP_INPUT | CAP_TEXT | CAP_STATUS
    if monitors:
        available |= CAP_POINTER | CAP_POINTER_FEEDBACK | CAP_POINTER_LIVE | CAP_POINTER_SPATIAL | CAP_POINTER_OPTICAL
    max_minor = MINOR if monitors and screen_snip is not None else SNIP_MINOR - 1
    caps, minor = authenticate(stream, reader, writer, device.key, available, incoming, max_minor=max_minor)
    if not caps & CAP_INPUT:
        raise ProtocolError(Error.VERSION)
    input_monitors = monitors if caps & CAP_POINTER else []
    layout_digest = display_layout_digest(input_monitors) if minor >= 5 else None
    if confirm_pairing is not None:
        if not caps & CAP_STATUS:
            raise ProtocolError(Error.VERSION)
        ready = reader.until(reader.frame, time.monotonic() + 5)
        if ready.kind != Kind.NOOP or ready.data != PAIR_READY or not incoming.accept(ready)[0]:
            raise ProtocolError(Error.AUTH)
        try:
            confirm_pairing()
        except ProtocolError as error:
            try:
                writer.send(Kind.ERROR, bytes((error.code, error.arg)))
            except OSError:
                pass
            raise
        pairing_cancelled = None
    controller.authenticated(device.name, stream.mode)
    lane = controller.lane
    read_ready = getattr(stream, "read_ready", None)
    desktop = None

    def audio_permitted():
        return (not cancelled() and controller.lock_reason() in ((0, 1, 3) if minor >= 9 else (0,))
                and controller.backend.interactive())

    bind_desktop = getattr(controller, "bind_desktop", None)

    def prepare_snip():
        return desktop is None or desktop.prepare_snip()

    def quiet_for_audio_consent():
        quiet = (not lane.enabled() and not lane.cleanup_pending()) if controller.lock_reason() else lane.quiet_for_local_prompt()
        return quiet and (snip is None or not snip.selecting)

    snip = SnipTransfer(screen_snip, monitors, snip_permitted, prepare=prepare_snip) if minor >= SNIP_MINOR else None
    state = None
    cleanup_deadline = None
    now = time.monotonic()
    started = last_rx = last_input = now
    ping = refresh = now
    results = None
    pointer_feedback = caps & CAP_POINTER and caps & CAP_POINTER_FEEDBACK
    pointer_live = pointer_feedback and caps & CAP_POINTER_LIVE
    pointer_spatial = pointer_feedback and caps & CAP_POINTER_SPATIAL
    pointer_optical = pointer_feedback and caps & CAP_POINTER_OPTICAL
    reported_motion = None
    receipt_sent_at = None

    def send_pointer_state(value, motion_at=None):
        nonlocal reported_motion, receipt_sent_at
        if pointer_feedback:
            writer.send(Kind.POINTER_STATUS, bytes((value, 0)))
            reported_motion = motion_at if value == PointerState.MOVEMENT_APPLIED else None
            receipt_sent_at = time.monotonic() if reported_motion is not None else None

    def report_recent_motion(now):
        if not pointer_live or receipt_sent_at is None or now - receipt_sent_at < POINTER_RECEIPT_INTERVAL_S:
            return
        if ((update := lane.pointer_update) is not None and update.state == PointerState.MOVEMENT_APPLIED
                and update.last_motion is not None and update.last_motion != reported_motion):
            send_pointer_state(update.state, update.last_motion)

    def drain():
        if results is None:
            return
        while True:
            try:
                result = results.get_nowait()
            except Empty:
                return
            if isinstance(result, Exception):
                raise result
            if isinstance(result, PointerUpdate):
                if lane.enabled() and not controller.lock_reason():
                    send_pointer_state(result.state, result.last_motion)
                continue
            frame, response = result
            if response is not None:
                writer.send(*response)
            if frame.kind in RELIABLE or frame.kind == Kind.WHEEL:
                payload = bytes((frame.seq, 0, 0))
                incoming.remember_ack(frame, payload)
                writer.send(Kind.ACK, payload)

    try:
        settings = controller.settings
        while not controller.cancelled():
            now = time.monotonic()
            if now - last_rx > 4:
                raise TimeoutError
            if now >= refresh:
                settings = controller.reload(device)
                if stream.mode == "rfcomm":
                    current = controller.backend.monitors()
                    current_digest = display_layout_digest(current) if layout_digest is not None else None
                    if current != monitors or (current_digest is not None and current_digest != layout_digest):
                        raise ProtocolError(Error.BUSY, Kind.GEOMETRY)
                refresh = now + 1
            if state == 0 and now - last_input >= settings.idle_lock_s:
                controller.idle_lock()
            reason = controller.lock_reason()
            if reason in (0, 1, 3) and not controller.backend.interactive():
                controller.set_windows_locked(True)
                reason = 2
            drain()
            if state == 0 and not reason:
                report_recent_motion(now)
            if state != reason or (reason == 0 and not lane.enabled()):
                if reason == 0:
                    if lane.enable(settings, input_monitors, multi_display=minor >= 3):
                        results = lane.results
                        last_input = now
                    else:
                        reason = 4
                else:
                    lane.disable()
                    results = None
                    receipt_sent_at = reported_motion = None
                    cleanup_deadline = now + 0.2
                if state != reason:
                    audio_allowed = minor >= 8 and (reason == 0 or minor >= 9 and reason in (1, 3))
                    if desktop is not None and not audio_allowed:
                        desktop.close()
                        desktop = None
                        if bind_desktop:
                            bind_desktop(None)
                    if audio_allowed and desktop is None:
                        controls = DesktopControls(minor, audio_permitted) if bind_desktop else None
                        desktop = DesktopServices(snip_permitted, quiet_for_audio_consent,
                                                  controls=controls, audio_permitted=audio_permitted)
                        if bind_desktop:
                            bind_desktop(controls)
                    if desktop:
                        if reason:
                            desktop.pause_input()
                        if desktop.controls:
                            desktop.controls.set_input_allowed(reason == 0)
                    state = reason
                    controller.link_state(reason)
                    if caps & CAP_STATUS:
                        writer.send(Kind.STATUS, bytes((int(reason != 0), reason)))
                    if not reason and caps & CAP_POINTER:
                        send_geometry(writer, monitors, minor)
                        send_pointer_state(PointerState.NEEDS_CALIBRATION)
            if cleanup_deadline is not None and now >= cleanup_deadline:
                cleanup_deadline = None
                if lane.cleanup_pending():
                    raise ProtocolError(Error.INJECT)
            if now >= ping:
                uptime = 1 + (int((now - started) * 1000) % 65535)
                writer.send(Kind.HEARTBEAT, struct.pack("<HB", uptime, 255))
                ping = now + 1
            sent_extension = desktop.pump(writer) if desktop is not None else False
            if snip is not None:
                snip.pump(writer, now)
                if desktop and desktop.controls:
                    desktop.controls.snip_progress(snip)
                if (snip.sending or sent_extension) and read_ready is not None and not read_ready():
                    continue
            try:
                frame = reader.frame()
            except TimeoutError:
                continue
            frame.validate()
            if frame.kind not in ALLOWED:
                raise ProtocolError(Error.TYPE, frame.kind)
            if frame.kind in DESKTOP_TYPES and minor < 8:
                raise ProtocolError(Error.TYPE, frame.kind)
            if frame.kind in SNIP_COMMANDS and snip is None:
                raise ProtocolError(Error.TYPE, frame.kind)
            if frame.kind in POINTER and not caps & CAP_POINTER:
                raise ProtocolError(Error.TYPE, frame.kind)
            if frame.kind == Kind.CAL_RESTORE and layout_digest is None:
                raise ProtocolError(Error.TYPE, frame.kind)
            if frame.kind == Kind.CAL_BEGIN:
                mode = frame.data[0]
                if ((mode == 2 and not pointer_spatial) or (mode in (3, 4) and not pointer_optical)
                        or (mode == 4 and minor < 2) or (mode == PRACTICE_MODE and minor < 6)):
                    raise ProtocolError(Error.TYPE, frame.kind)
            if frame.kind == Kind.TEXT and not caps & CAP_TEXT:
                raise ProtocolError(Error.TYPE, Kind.TEXT)
            new, saved = incoming.accept(frame)
            last_rx = time.monotonic()
            if not new:
                if saved is not None:
                    writer.send(Kind.ACK, saved)
                continue
            if frame.kind in {Kind.NOOP, Kind.HEARTBEAT, Kind.ACK}:
                continue
            if frame.kind == Kind.ERROR:
                raise ProtocolError(Error.BUSY, frame.data[0])
            if frame.kind in SNIP_COMMANDS:
                identity, = struct.unpack("<H", frame.data)
                if not identity:
                    raise ProtocolError(Error.LENGTH, frame.kind)
                if frame.kind == Kind.SNIP_REQUEST:
                    controls = desktop.controls if desktop else None
                    allowed = not controls or controls.snip_authorized(identity)
                    snip.request(writer, identity, active=state == 0 and lane.enabled() and allowed)
                    if controls:
                        controls.snip_progress(snip)
                    last_input = last_rx
                else:
                    snip.cancel(identity)
                continue
            if frame.kind == 0x40 and desktop and desktop.audio_permitted():
                desktop.receive(frame.kind, frame.data)
                continue
            if state != 0 or controller.lock_reason():
                # A frame may be in flight when the status is published; ignore it.
                continue
            if frame.kind in DESKTOP_TYPES:
                if desktop is not None:
                    desktop.receive(frame.kind, frame.data)
                    if frame.kind in range(0x30, 0x35) or frame.kind == 0x3C:
                        last_input = last_rx
                continue
            if desktop is not None and desktop.awaiting_local:
                if frame.kind in RELIABLE or frame.kind == Kind.WHEEL:
                    payload = bytes((frame.seq, 0, 0))
                    incoming.remember_ack(frame, payload)
                    writer.send(Kind.ACK, payload)
                continue
            if lane.submit(frame, settings):
                controller.count("motion_dropped")
            controller.count("frames")
            last_input = last_rx
    except (ProtocolError, InjectionFailure) as error:
        code = error.code if isinstance(error, ProtocolError) else Error.INJECT
        arg = error.arg if isinstance(error, ProtocolError) else 0
        try:
            writer.send(Kind.ERROR, bytes((code, arg)))
        except OSError:
            pass
        if isinstance(error, InjectionFailure):
            raise ProtocolError(Error.INJECT) from None
        raise
    finally:
        if bind_desktop:
            bind_desktop(None)
        if desktop is not None:
            desktop.close()
        if snip is not None:
            snip.close()
        lane.disable()
