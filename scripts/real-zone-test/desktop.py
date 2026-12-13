"""Private desktop controls and input protection adapted from Ponderer and Epoch."""
# MIT License
#
# Copyright (c) 2026 Nobodiiiii
#
# Permission is hereby granted, free of charge, to any person obtaining a copy
# of this software and associated documentation files (the "Software"), to deal
# in the Software without restriction, including without limitation the rights
# to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
# copies of the Software, and to permit persons to whom the Software is
# furnished to do so, subject to the following conditions:
#
# The above copyright notice and this permission notice shall be included in all
# copies or substantial portions of the Software.
#
# THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
# IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
# FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
# AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
# LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
# OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
# SOFTWARE.

import ctypes
from ctypes import wintypes
import os
import threading
import time


WM_TRAY = 0x8001
WM_CLOSE = 0x0010
CONTROL_ID = 1


class PrivateDesktop:
    """Keep the fixture on its own desktop until the user opens it from the tray."""

    def __init__(self):
        self.c, self.w = ctypes, wintypes
        self.user = ctypes.WinDLL("user32", use_last_error=True)
        self.kernel = ctypes.WinDLL("kernel32", use_last_error=True)
        self.shell = ctypes.WinDLL("shell32", use_last_error=True)
        self.name = f"NexusZone-{os.getpid()}-{time.monotonic_ns()}"
        self.handle = self.home = None
        self.stopping = threading.Event()
        self.input_wake = threading.Event()
        self.switch_lock = threading.Lock()
        self.threads = []
        self.error = None
        self.abort_job = None
        self.clip_rects = {}
        self.input_desktop_after_close = None

        self.bind_api()
        self.home = self.checked(self.user.OpenInputDesktop(0, False, 0x0103))
        try:
            self.home_name = self.desktop_name(self.home)
            # CreateDesktopW can associate its caller with the new desktop.
            # Create it on the return control's thread to keep the caller on work.
            self.start_worker("return", self.control_loop, False)
        except BaseException:
            self.close()
            raise

    def bind_api(self):
        c, w = self.c, self.w
        self.WndProc = c.WINFUNCTYPE(c.c_ssize_t, w.HWND, w.UINT, w.WPARAM, w.LPARAM)
        self.EnumWindowProc = c.WINFUNCTYPE(w.BOOL, w.HWND, w.LPARAM)

        class WindowClass(c.Structure):
            _fields_ = [("style", w.UINT), ("lpfnWndProc", self.WndProc),
                        ("cbClsExtra", c.c_int), ("cbWndExtra", c.c_int),
                        ("hInstance", w.HINSTANCE), ("hIcon", w.HICON),
                        ("hCursor", w.HANDLE), ("hbrBackground", w.HANDLE),
                        ("lpszMenuName", w.LPCWSTR), ("lpszClassName", w.LPCWSTR)]

        class NotifyIcon(c.Structure):
            _fields_ = [("cbSize", w.DWORD), ("hWnd", w.HWND), ("uID", w.UINT),
                        ("uFlags", w.UINT), ("uCallbackMessage", w.UINT),
                        ("hIcon", w.HICON), ("szTip", w.WCHAR * 128),
                        ("dwState", w.DWORD), ("dwStateMask", w.DWORD),
                        ("szInfo", w.WCHAR * 256), ("uVersion", w.UINT),
                        ("szInfoTitle", w.WCHAR * 64), ("dwInfoFlags", w.DWORD),
                        ("guidItem", c.c_byte * 16), ("hBalloonIcon", w.HICON)]

        self.WindowClass, self.NotifyIcon = WindowClass, NotifyIcon

        def bind(dll, name, result, *args):
            fn = getattr(dll, name)
            fn.restype, fn.argtypes = result, args

        u, k, s = self.user, self.kernel, self.shell
        bind(u, "OpenInputDesktop", w.HANDLE, w.DWORD, w.BOOL, w.DWORD)
        bind(u, "CreateDesktopW", w.HANDLE, w.LPCWSTR, c.c_void_p, c.c_void_p,
             w.DWORD, w.DWORD, c.c_void_p)
        bind(u, "CloseDesktop", w.BOOL, w.HANDLE)
        bind(u, "SwitchDesktop", w.BOOL, w.HANDLE)
        bind(u, "SetThreadDesktop", w.BOOL, w.HANDLE)
        bind(u, "GetUserObjectInformationW", w.BOOL, w.HANDLE, c.c_int,
             c.c_void_p, w.DWORD, c.POINTER(w.DWORD))
        bind(u, "RegisterClassW", w.WORD, c.POINTER(WindowClass))
        bind(u, "UnregisterClassW", w.BOOL, w.LPCWSTR, w.HINSTANCE)
        bind(u, "CreateWindowExW", w.HWND, w.DWORD, w.LPCWSTR, w.LPCWSTR, w.DWORD,
             c.c_int, c.c_int, c.c_int, c.c_int, w.HWND, w.HMENU, w.HINSTANCE, c.c_void_p)
        bind(u, "DefWindowProcW", c.c_ssize_t, w.HWND, w.UINT, w.WPARAM, w.LPARAM)
        bind(u, "DestroyWindow", w.BOOL, w.HWND)
        bind(u, "PostMessageW", w.BOOL, w.HWND, w.UINT, w.WPARAM, w.LPARAM)
        bind(u, "PeekMessageW", w.BOOL, c.POINTER(w.MSG), w.HWND, w.UINT, w.UINT, w.UINT)
        bind(u, "MsgWaitForMultipleObjectsEx", w.DWORD, w.DWORD, c.POINTER(w.HANDLE),
             w.DWORD, w.DWORD, w.DWORD)
        bind(u, "TranslateMessage", w.BOOL, c.POINTER(w.MSG))
        bind(u, "DispatchMessageW", c.c_ssize_t, c.POINTER(w.MSG))
        bind(u, "LoadIconW", w.HICON, w.HINSTANCE, c.c_void_p)
        bind(u, "LoadCursorW", w.HANDLE, w.HINSTANCE, c.c_void_p)
        bind(u, "RegisterHotKey", w.BOOL, w.HWND, c.c_int, w.UINT, w.UINT)
        bind(u, "UnregisterHotKey", w.BOOL, w.HWND, c.c_int)
        bind(u, "RegisterWindowMessageW", w.UINT, w.LPCWSTR)
        bind(u, "EnumDesktopWindows", w.BOOL, w.HANDLE, self.EnumWindowProc, w.LPARAM)
        bind(u, "EnumChildWindows", w.BOOL, w.HWND, self.EnumWindowProc, w.LPARAM)
        bind(u, "GetWindowThreadProcessId", w.DWORD, w.HWND, c.POINTER(w.DWORD))
        bind(u, "GetForegroundWindow", w.HWND)
        bind(u, "GetClientRect", w.BOOL, w.HWND, c.POINTER(w.RECT))
        bind(u, "ClientToScreen", w.BOOL, w.HWND, c.POINTER(w.POINT))
        bind(u, "GetSystemMetrics", c.c_int, c.c_int)
        bind(u, "IsWindowEnabled", w.BOOL, w.HWND)
        bind(u, "EnableWindow", w.BOOL, w.HWND, w.BOOL)
        bind(u, "GetClipCursor", w.BOOL, c.POINTER(w.RECT))
        bind(u, "ClipCursor", w.BOOL, c.POINTER(w.RECT))
        bind(u, "SetThreadDpiAwarenessContext", w.HANDLE, w.HANDLE)
        bind(s, "Shell_NotifyIconW", w.BOOL, w.DWORD, c.POINTER(NotifyIcon))
        bind(k, "GetModuleHandleW", w.HINSTANCE, w.LPCWSTR)

    @staticmethod
    def checked(result):
        if not result:
            raise ctypes.WinError(ctypes.get_last_error())
        return result

    def desktop_name(self, handle):
        buffer = ctypes.create_unicode_buffer(256)
        self.checked(self.user.GetUserObjectInformationW(
            handle, 2, buffer, ctypes.sizeof(buffer), None))  # UOI_NAME
        return buffer.value

    def input_desktop_name(self):
        current = self.user.OpenInputDesktop(0, False, 0x0001)
        if current:  # The locked/secure desktop may be inaccessible.
            try:
                return self.desktop_name(current)
            finally:
                self.user.CloseDesktop(current)
        return None

    def switch(self, show_game):
        with self.switch_lock:
            if self.stopping.is_set() or (show_game and self.error is not None):
                return
            source, target = (self.home_name, self.handle) if show_game else (self.name, self.home)
            if self.input_desktop_name() != source:
                return
            if not self.user.SwitchDesktop(target):
                print(f"[桌面] 切换失败（{ctypes.WinError(ctypes.get_last_error())}）", flush=True)
            self.input_wake.set()

    def start_worker(self, role, worker, *args):
        ready = threading.Event()

        def run():
            try:
                worker(ready, *args)
                if not self.stopping.is_set():
                    raise RuntimeError(f"桌面线程意外退出（{role}）")
            except Exception as exc:
                self.record_error(exc)
            finally:
                ready.set()

        thread = threading.Thread(target=run, name=f"nexus-zone-{role}", daemon=True)
        thread.start()
        self.threads.append(thread)
        if not ready.wait(5):
            raise TimeoutError(f"等待桌面线程就绪超时（{role}）")
        self.check()

    def start(self, job_members, abort_job):
        self.abort_job = abort_job
        self.start_worker("input", self.guard_input, job_members)
        self.start_worker("tray", self.control_loop, True)
        print("[桌面] 点击 Epoch Nexus 时区验证托盘图标查看，按 Ctrl+Alt+F10 或点击返回按钮回到工作桌面。",
              flush=True)

    def record_error(self, error):
        with self.switch_lock:
            if self.error is not None or self.stopping.is_set():
                return
            self.error = error
        if self.abort_job is not None:
            self.abort_job()

    def check(self):
        if self.error is not None:
            raise RuntimeError(f"后台桌面保护失败（{self.error}）") from self.error

    def window_owner(self, hwnd):
        pid = wintypes.DWORD()
        thread = self.user.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
        return pid.value, thread

    def job_windows(self, members):
        owned = {}

        @self.EnumWindowProc
        def collect(hwnd, _):
            owner = self.window_owner(hwnd)
            if owner[0] in members:
                owned[hwnd] = owner
            return True

        @self.EnumWindowProc
        def collect_tree(hwnd, _):
            collect(hwnd, 0)
            self.user.EnumChildWindows(hwnd, collect, 0)
            return True

        ctypes.set_last_error(0)
        if not self.user.EnumDesktopWindows(self.handle, collect_tree, 0) and ctypes.get_last_error():
            raise ctypes.WinError(ctypes.get_last_error())
        return owned

    def client_rect(self, hwnd):
        rect = wintypes.RECT()
        u = self.user
        if hwnd and u.GetClientRect(hwnd, ctypes.byref(rect)) and rect.right > 0 and rect.bottom > 0:
            start = wintypes.POINT(rect.left, rect.top)
            end = wintypes.POINT(rect.right, rect.bottom)
            if u.ClientToScreen(hwnd, ctypes.byref(start)) and u.ClientToScreen(hwnd, ctypes.byref(end)):
                return start.x, start.y, end.x, end.y
        return None

    @staticmethod
    def matches_clip(clip, bounds, screen):
        if bounds is None:
            return False
        left, top, right, bottom = bounds
        visible = (max(left, screen[0]), max(top, screen[1]),
                   min(right, screen[2]), min(bottom, screen[3]))
        # Also recognize a point clip at the game's cursor-warp target.
        x, y = (left + right) // 2, (top + bottom) // 2
        return (clip == visible or
                (clip[0] == x and clip[1] == y and clip[2] - x in (0, 1) and clip[3] - y in (0, 1)))

    def release_mouse_clip(self):
        # Win32 reports only the shared rectangle. Match our windows and
        # preserve a clip that also matches the foreground work application.
        u = self.user
        rect = wintypes.RECT()
        if not self.clip_rects or not u.GetClipCursor(ctypes.byref(rect)):
            return
        clip = rect.left, rect.top, rect.right, rect.bottom
        x, y, width, height = (u.GetSystemMetrics(n) for n in (76, 77, 78, 79))
        screen = x, y, x + width, y + height
        if clip == screen or not any(self.matches_clip(clip, bounds, screen) for bounds in self.clip_rects):
            return
        if self.matches_clip(clip, self.client_rect(u.GetForegroundWindow()), screen):
            return
        if not u.ClipCursor(None):
            error = ctypes.WinError(ctypes.get_last_error())
            if self.input_desktop_name() == self.home_name:
                raise error

    def guard_input(self, ready, job_members):
        u, w = self.user, self.w
        self.checked(u.SetThreadDesktop(self.handle))
        previous_dpi = u.SetThreadDpiAwarenessContext(w.HANDLE(-4))  # PER_MONITOR_AWARE_V2
        disabled = {}
        try:
            while not self.stopping.is_set():
                owned = self.job_windows(job_members())
                disabled = {hwnd: owner for hwnd, owner in disabled.items() if owned.get(hwnd) == owner}
                now = time.monotonic()
                # A moved or closed window can leave its previous clip behind.
                rects = {bounds: expires for bounds, expires in self.clip_rects.items() if expires > now}
                for hwnd in owned:
                    bounds = self.client_rect(hwnd)
                    if bounds is not None:
                        rects[bounds] = now + 1

                with self.switch_lock:
                    self.clip_rects = rects
                    current = self.input_desktop_name()
                    if current == self.home_name and rects:
                        self.checked(u.SetThreadDesktop(self.home))
                        try:
                            self.release_mouse_clip()
                        finally:
                            self.checked(u.SetThreadDesktop(self.handle))

                for hwnd, owner in owned.items():
                    if self.stopping.is_set() or self.input_wake.is_set():
                        break
                    if self.window_owner(hwnd) != owner:
                        continue
                    # EnableWindow can call the game synchronously, so leave
                    # the switch lock free for the tray and return controls.
                    if current == self.name:
                        if hwnd in disabled:
                            u.EnableWindow(hwnd, True)
                            disabled.pop(hwnd)
                    elif u.IsWindowEnabled(hwnd) and not u.EnableWindow(hwnd, False):
                        disabled[hwnd] = owner
                        u.PostMessageW(hwnd, 0x0008, 0, 0)  # WM_KILLFOCUS

                ready.set()
                self.input_wake.wait(0.05)
                self.input_wake.clear()
        finally:
            if previous_dpi:
                u.SetThreadDpiAwarenessContext(previous_dpi)
            self.checked(u.SetThreadDesktop(self.home))

    def control_loop(self, ready, tray):
        c, w, u = self.c, self.w, self.user
        hwnd = None
        registered = hotkey = icon_added = False
        role = "tray" if tray else "return"
        class_name = f"{self.name}-{role}"
        instance = self.checked(self.kernel.GetModuleHandleW(None))
        icon = self.NotifyIcon()
        taskbar_created = self.checked(u.RegisterWindowMessageW("TaskbarCreated")) if tray else 0

        def add_icon():
            self.checked(self.shell.Shell_NotifyIconW(0, c.byref(icon)))  # NIM_ADD
            self.shell.Shell_NotifyIconW(4, c.byref(icon))  # NIM_SETVERSION

        @self.WndProc
        def wndproc(window, message, wp, lp):
            try:
                if tray and message == WM_TRAY and (lp & 0xFFFF) in (0x0202, 0x0400, 0x0401):
                    self.switch(True)
                elif not tray and ((message == 0x0312 and wp == CONTROL_ID) or
                                   (message == 0x0111 and wp == CONTROL_ID and lp)):
                    self.switch(False)
                elif message == WM_CLOSE:
                    if not tray:
                        self.switch(False)
                elif tray and message == taskbar_created and not self.stopping.is_set():
                    add_icon()
                else:
                    return u.DefWindowProcW(window, message, wp, lp)
            except Exception as exc:
                self.record_error(exc)
            return 0

        try:
            if not tray:
                self.handle = self.checked(u.CreateDesktopW(self.name, None, None, 0, 0x01FF, None))
            self.checked(u.SetThreadDesktop(self.home if tray else self.handle))
            window_class = self.WindowClass()
            window_class.lpfnWndProc = wndproc
            window_class.hInstance = instance
            window_class.hIcon = u.LoadIconW(None, 32512)
            window_class.hCursor = u.LoadCursorW(None, 32512)
            window_class.hbrBackground = 16  # COLOR_BTNFACE + 1
            window_class.lpszClassName = class_name
            self.checked(u.RegisterClassW(c.byref(window_class)))
            registered = True
            # Topmost, non-activating return panel and a hidden tray owner.
            hwnd = self.checked(u.CreateWindowExW(
                0x80 if tray else 0x08000088, class_name, "Epoch Nexus 时区验证",
                0 if tray else 0x90800000, 16, 16, 440, 44, None, None, instance, None))
            if tray:
                icon.cbSize, icon.hWnd, icon.uID = c.sizeof(icon), hwnd, CONTROL_ID
                icon.uFlags, icon.uCallbackMessage = 0x87, WM_TRAY  # MESSAGE | ICON | TIP | SHOWTIP
                icon.hIcon = window_class.hIcon
                icon.szTip = "Epoch Nexus 时区验证 · 点击查看，Ctrl+Alt+F10 返回"
                icon.uVersion = 4  # NOTIFYICON_VERSION_4
                add_icon()
                icon_added = True
            else:
                self.checked(u.CreateWindowExW(
                    0, "BUTTON", "返回工作桌面（Ctrl+Alt+F10）", 0x50000000,
                    0, 0, 438, 42, hwnd, CONTROL_ID, instance, None))
                hotkey = bool(u.RegisterHotKey(hwnd, CONTROL_ID, 0x4003, 0x79))  # CTRL | ALT | NOREPEAT, F10
                if not hotkey:
                    print("[桌面] Ctrl+Alt+F10 注册失败，仍可点击返回按钮。", flush=True)
            ready.set()
            message = w.MSG()
            while not self.stopping.is_set():
                # A bounded wait lets both desktops stop their own pumps.
                if u.MsgWaitForMultipleObjectsEx(0, None, 100, 0x04FF, 4) == 0xFFFFFFFF:
                    raise c.WinError(c.get_last_error())
                while not self.stopping.is_set() and u.PeekMessageW(c.byref(message), None, 0, 0, 1):
                    if message.message == 0x0012:  # WM_QUIT
                        return
                    u.TranslateMessage(c.byref(message))
                    u.DispatchMessageW(c.byref(message))
        finally:
            if icon_added:
                self.shell.Shell_NotifyIconW(2, c.byref(icon))
            if hotkey:
                u.UnregisterHotKey(hwnd, CONTROL_ID)
            if hwnd:
                u.DestroyWindow(hwnd)
            if registered:
                u.UnregisterClassW(class_name, instance)
            if not tray and self.handle:
                self.checked(u.SetThreadDesktop(self.home))

    def close_handle(self, handle):
        # Python can finish joining a worker just before Win32 releases its desktop association.
        deadline = time.monotonic() + 1
        while not self.user.CloseDesktop(handle):
            error = ctypes.get_last_error()
            if error != 170 or time.monotonic() >= deadline:
                raise ctypes.WinError(error)
            time.sleep(0.02)

    def close(self):
        u = self.user
        try:
            with self.switch_lock:
                self.stopping.set()
                self.input_wake.set()
                if self.handle and self.input_desktop_name() == self.name:
                    self.checked(u.SwitchDesktop(self.home))
                self.input_desktop_after_close = self.input_desktop_name()
                if self.clip_rects and self.input_desktop_name() == self.home_name:
                    previous_dpi = u.SetThreadDpiAwarenessContext(self.w.HANDLE(-4))
                    try:
                        self.release_mouse_clip()
                    finally:
                        if previous_dpi:
                            u.SetThreadDpiAwarenessContext(previous_dpi)
        finally:
            for thread in self.threads:
                thread.join(timeout=5)
            if any(thread.is_alive() for thread in self.threads):
                raise TimeoutError("等待后台桌面线程退出超时")
            try:
                if self.handle:
                    self.close_handle(self.handle)
                    self.handle = None
            finally:
                if self.home:
                    self.close_handle(self.home)
                    self.home = None
