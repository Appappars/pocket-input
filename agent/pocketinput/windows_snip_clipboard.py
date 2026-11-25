"""Write prepared content to the local Windows clipboard."""

import ctypes as ct
from io import BytesIO

from PIL import Image

from .wininput import (
    CLIPBOARD_EXCLUDE_FORMAT,
    CLIPBOARD_WRITE_LOCK,
    CLOSE_CLIPBOARD,
    CREATE_WINDOW,
    DESTROY,
    EMPTY_CLIPBOARD,
    GLOBAL_FREE,
    REGISTER_FORMAT,
    SET_CLIPBOARD,
    BitmapHeader,
    allocate,
    open_clipboard,
)

CF_DIB = 8
CF_UNICODETEXT = 13


def copy_selection(image, cancelled):
    return not cancelled() and _copy_formats(((CF_DIB, _bitmap(image)),), cancelled)


def copy_text(text, cancelled):
    windows_lines = text.replace("\r\n", "\n").replace("\r", "\n").replace("\n", "\r\n")
    return _copy_formats(((CF_UNICODETEXT, (windows_lines + "\x00").encode("utf-16-le")),), cancelled)


def copy_shared_image(image, cancelled):
    if cancelled():
        return False
    image.info.clear()
    with BytesIO() as png:
        image.save(png, "PNG", compress_level=3)
        encoded = png.getvalue()
    with Image.new("RGB", image.size, "white") as opaque, image.getchannel("A") as alpha:
        opaque.paste(image, mask=alpha)
        bitmap = _bitmap(opaque)
    png_format = REGISTER_FORMAT("PNG")
    formats = ((png_format, encoded), (CF_DIB, bitmap)) if png_format else ((CF_DIB, bitmap),)
    return _copy_formats(formats, cancelled)


def _bitmap(image):
    width, height = image.size
    stride = (width * 3 + 3) & ~3
    header = BitmapHeader(size=ct.sizeof(BitmapHeader), width=width, height=height,
                          planes=1, bits=24, image_size=stride * height)
    return bytes(header) + image.tobytes("raw", "BGR", stride, -1)


def _copy_formats(formats, cancelled):
    if cancelled() or not CLIPBOARD_WRITE_LOCK.acquire(blocking=False):
        return False
    owner = None
    handles = {}
    try:
        format_id = REGISTER_FORMAT(CLIPBOARD_EXCLUDE_FORMAT)
        owner = CREATE_WINDOW(0, "STATIC", "Pocket Input", 0, 0, 0, 0, 0, None, None, None, None)
        if not owner or not format_id:
            return False
        for kind, value in formats:
            handles[kind] = allocate(value)
        handles[format_id] = allocate(bytes(4))
        if cancelled() or not open_clipboard(owner):
            return False
        try:
            if cancelled() or not EMPTY_CLIPBOARD() or not SET_CLIPBOARD(format_id, handles[format_id]):
                return False
            del handles[format_id]
            for kind, _ in formats:
                if not SET_CLIPBOARD(kind, handles[kind]):
                    return False
                del handles[kind]
            return True
        finally:
            CLOSE_CLIPBOARD()
    finally:
        for handle in handles.values():
            GLOBAL_FREE(handle)
        if owner:
            DESTROY(owner)
        CLIPBOARD_WRITE_LOCK.release()
