"""The Windows default render endpoint's master volume."""

import ctypes as c
from contextlib import contextmanager
from uuid import UUID


def _guid(value):
    return (c.c_ubyte * 16).from_buffer_copy(UUID(value).bytes_le)


_DEVICE_ENUMERATOR = _guid("bcde0395-e52f-467c-8e3d-c4579291692e")
_DEVICE_ENUMERATOR_IID = _guid("a95664d2-9614-4f35-a746-de8db63617e6")
_ENDPOINT_VOLUME_IID = _guid("5cdf2c82-841e-4546-9722-0cf74078229a")
_CLSCTX_INPROC_SERVER = 1
_RENDER = 0
_MULTIMEDIA = 1
_GET_DEFAULT_AUDIO_ENDPOINT = 4
_ACTIVATE = 3
_OPEN_PROPERTY_STORE = 4
_GET_ID = 5
_GET_PROPERTY_VALUE = 5
_SET_MASTER_SCALAR = 7
_GET_MASTER_SCALAR = 9
_VT_LPWSTR = 31
_E_NOTFOUND = 0x80070490
_RPC_E_CHANGED_MODE = 0x80010106


class _PropertyKey(c.Structure):
    _fields_ = [("format", c.c_ubyte * 16), ("property_id", c.c_uint32)]


class _PropertyData(c.Union):
    _fields_ = [("pointer", c.c_void_p), ("blob", c.c_uint64 * 2)]


class _PropertyVariant(c.Structure):
    _fields_ = [("type", c.c_uint16), ("reserved", c.c_uint16 * 3), ("data", _PropertyData)]


_FRIENDLY_NAME = _PropertyKey(_guid("a45c254e-df1c-4efd-8020-67d146a850e0"), 14)


def _check(code):
    if code < 0:
        error = OSError(f"Core Audio HRESULT {code & 0xffffffff:08x}")
        error.hresult = code & 0xffffffff
        raise error


def _call(pointer, slot, result, types, *args):
    table = c.cast(pointer, c.POINTER(c.POINTER(c.c_void_p)))[0]
    return c.WINFUNCTYPE(result, c.c_void_p, *types)(table[slot])(pointer, *args)


@contextmanager
def _interface():
    pointer = c.c_void_p()
    try:
        yield c.byref(pointer), pointer
    finally:
        if pointer:
            _call(pointer, 2, c.c_ulong, ())


@contextmanager
def _render_device():
    ole32 = c.WinDLL("ole32")
    create = ole32.CoCreateInstance
    create.argtypes = (c.c_void_p, c.c_void_p, c.c_uint32, c.c_void_p, c.c_void_p)
    create.restype = c.c_long
    with _interface() as (enumerator_out, enumerator), _interface() as (device_out, device):
        _check(create(c.byref(_DEVICE_ENUMERATOR), None, _CLSCTX_INPROC_SERVER,
                      c.byref(_DEVICE_ENUMERATOR_IID), enumerator_out))
        _check(_call(enumerator, _GET_DEFAULT_AUDIO_ENDPOINT, c.c_long,
                     (c.c_int, c.c_int, c.c_void_p), _RENDER, _MULTIMEDIA, device_out))
        yield device, ole32


@contextmanager
def _default_endpoint():
    with _render_device() as (device, ole32):
        free = ole32.CoTaskMemFree
        free.argtypes = (c.c_void_p,)
        free.restype = None
        name = c.c_void_p()
        try:
            _check(_call(device, _GET_ID, c.c_long, (c.c_void_p,), c.byref(name)))
            identity = c.wstring_at(name)
        finally:
            free(name)
        with _interface() as (volume_out, volume):
            _check(_call(device, _ACTIVATE, c.c_long, (c.c_void_p, c.c_uint32, c.c_void_p, c.c_void_p),
                         c.byref(_ENDPOINT_VOLUME_IID), _CLSCTX_INPROC_SERVER, None, volume_out))
            yield identity, device, volume, ole32


def _endpoint_name(device, ole32):
    clear = ole32.PropVariantClear
    clear.argtypes = (c.c_void_p,)
    clear.restype = c.c_long
    with _interface() as (store_out, store):
        _check(_call(device, _OPEN_PROPERTY_STORE, c.c_long, (c.c_uint32, c.c_void_p), 0, store_out))
        value = _PropertyVariant()
        try:
            _check(_call(store, _GET_PROPERTY_VALUE, c.c_long, (c.c_void_p, c.c_void_p),
                         c.byref(_FRIENDLY_NAME), c.byref(value)))
            if value.type == _VT_LPWSTR and value.data.pointer:
                return c.wstring_at(value.data.pointer)
            return ""
        finally:
            clear(c.byref(value))


def get_render_source():
    ole32 = c.WinDLL("ole32")
    hr = ole32.CoInitializeEx(None, 0)
    if hr < 0 and hr & 0xffffffff != _RPC_E_CHANGED_MODE:
        return "", False
    try:
        with _render_device() as (device, ole32):
            try:
                return _endpoint_name(device, ole32), False
            except OSError:
                return "", False
    except OSError as error:
        return "", getattr(error, "hresult", 0) == _E_NOTFOUND
    finally:
        if hr >= 0:
            ole32.CoUninitialize()


def get_volume():
    with _default_endpoint() as (identity, device, volume, ole32):
        level = c.c_float()
        _check(_call(volume, _GET_MASTER_SCALAR, c.c_long, (c.c_void_p,), c.byref(level)))
        try:
            name = _endpoint_name(device, ole32)
        except OSError:
            name = ""
        return identity, min(100, max(0, round(level.value * 100))), name


def set_volume(expected_identity, level):
    with _default_endpoint() as (identity, _, volume, _):
        if identity != expected_identity:
            return False
        _check(_call(volume, _SET_MASTER_SCALAR, c.c_long, (c.c_float, c.c_void_p), level / 100, None))
        return True
