"""Copy an already selected image to the local Windows clipboard."""

import ctypes as ct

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


def copy_selection(image, cancelled):
    if cancelled() or not CLIPBOARD_WRITE_LOCK.acquire(blocking=False):
        return False
    owner = bitmap = exclusion = None
    try:
        format_id = REGISTER_FORMAT(CLIPBOARD_EXCLUDE_FORMAT)
        owner = CREATE_WINDOW(0, "STATIC", "Pocket Input", 0, 0, 0, 0, 0, None, None, None, None)
        if not owner or not format_id:
            return False
        width, height = image.size
        stride = (width * 3 + 3) & ~3
        header = BitmapHeader(size=ct.sizeof(BitmapHeader), width=width, height=height,
                              planes=1, bits=24, image_size=stride * height)
        bitmap = allocate(bytes(header) + image.tobytes("raw", "BGR", stride, -1))
        exclusion = allocate(bytes(4))
        if cancelled() or not open_clipboard(owner):
            return False
        try:
            if cancelled() or not EMPTY_CLIPBOARD() or not SET_CLIPBOARD(format_id, exclusion):
                return False
            exclusion = None
            if not SET_CLIPBOARD(CF_DIB, bitmap):
                return False
            bitmap = None
            return True
        finally:
            CLOSE_CLIPBOARD()
    finally:
        if bitmap:
            GLOBAL_FREE(bitmap)
        if exclusion:
            GLOBAL_FREE(exclusion)
        if owner:
            DESTROY(owner)
        CLIPBOARD_WRITE_LOCK.release()
