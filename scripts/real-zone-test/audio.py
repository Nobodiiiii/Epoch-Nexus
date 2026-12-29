"""Mute only render sessions belonging to the private desktop's process tree."""
import ctypes as c
from contextlib import contextmanager
from ctypes import wintypes as w
from uuid import UUID


def guid(value):
    return (c.c_byte * 16).from_buffer_copy(UUID(value).bytes_le)


DEVICES = guid("bcde0395-e52f-467c-8e3d-c4579291692e")
ENUMERATOR = guid("a95664d2-9614-4f35-a746-de8db63617e6")
MANAGER = guid("77aa99a0-1bd6-484f-8bc7-2c654c9a9b6f")
SESSION = guid("bfb7ff88-7239-4fc9-8fa2-07c950be9c6d")
VOLUME = guid("87ce5498-68d6-44e5-9215-6da47ef883d8")
PTR = c.c_void_p
CLSCTX_ALL = 23


def call(obj, slot, types=(), *args):
    table = c.cast(obj, c.POINTER(c.POINTER(PTR))).contents
    method = c.WINFUNCTYPE(c.HRESULT, PTR, *types)(table[slot])
    return method(obj, *args)


def release(obj):
    table = c.cast(obj, c.POINTER(c.POINTER(PTR))).contents
    c.WINFUNCTYPE(w.ULONG, PTR)(table[2])(obj)


@contextmanager
def interface(obj, slot, types=(), *args):
    result = PTR()
    call(obj, slot, (*types, PTR), *args, c.byref(result))
    try:
        yield result
    finally:
        release(result)


def collection(items, count_slot):
    count = w.DWORD()
    call(items, count_slot, (PTR,), c.byref(count))
    return range(count.value)


def mute_session(control, members, held):
    # IAudioSessionControl2.GetProcessId returns a positive status when the
    # session spans processes. Never mute one of those or PID 0 (system audio).
    with interface(control, 0, (PTR,), SESSION) as session:
        pid = w.DWORD()
        if call(session, 14, (PTR,), c.byref(pid)) != 0 or not pid.value or pid.value not in members:
            return
        with interface(control, 0, (PTR,), VOLUME) as volume:
            muted = w.BOOL()
            call(volume, 6, (PTR,), c.byref(muted))
            if muted.value:
                return
            call(volume, 5, (w.BOOL, PTR), True, None)
            # Keep the exact COM object, not a PID which may later be reused.
            # Release it only after restoring the mute state we changed.
            if volume.value not in held:
                table = c.cast(volume, c.POINTER(c.POINTER(PTR))).contents
                c.WINFUNCTYPE(w.ULONG, PTR)(table[1])(volume)
                held[volume.value] = volume


def scan(devices, members, held):
    # eRender, DEVICE_STATE_ACTIVE. Re-enumerate to include hot-plugged devices.
    with interface(devices, 3, (w.DWORD, w.DWORD), 0, 1) as endpoints:
        for i in collection(endpoints, 3):
            with interface(endpoints, 4, (w.DWORD,), i) as device, \
                    interface(device, 3, (PTR, w.DWORD, PTR), MANAGER, CLSCTX_ALL, None) as manager, \
                    interface(manager, 5) as sessions:
                for j in collection(sessions, 3):
                    with interface(sessions, 4, (c.c_int,), j) as control:
                        mute_session(control, members, held)


def guard(ready, stopping, job_members, report):
    # One MTA thread owns every interface, independent of the desktop controls.
    ole = c.OleDLL("ole32")
    ole.CoUninitialize.restype = None
    ole.CoInitializeEx(None, 0)
    devices, held = PTR(), {}
    report.update(mutedSessions=0, restoredSessions=0, scans=0)
    try:
        ole.CoCreateInstance(DEVICES, None, CLSCTX_ALL, ENUMERATOR, c.byref(devices))
        while not stopping.is_set():
            try:
                scan(devices, job_members(), held)
                report.update(mutedSessions=len(held), scans=report["scans"] + 1)
                ready.set()
            except OSError as exc:
                # A removed endpoint invalidates outstanding enumeration handles.
                if not ready.is_set() or getattr(exc, "winerror", 0) != -2004287484:
                    raise
                report["deviceChanges"] = report.get("deviceChanges", 0) + 1
            stopping.wait(0.1)
    finally:
        for volume in held.values():
            try:
                call(volume, 5, (w.BOOL, PTR), False, None)
                report["restoredSessions"] += 1
            except OSError as exc:
                report.setdefault("restoreErrors", []).append(str(exc))
            finally:
                release(volume)
        if devices:
            release(devices)
        ole.CoUninitialize()
