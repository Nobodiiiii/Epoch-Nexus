#include "win_abi.h"

struct Rectangle { int32_t left, top, right, bottom; };
struct Point { int32_t x, y; };
struct MonitorInfo { U32 size; Rectangle screen, work; U32 flags; };

extern "C" {
__declspec(dllimport) Handle wglGetCurrentDC();
__declspec(dllimport) Handle WindowFromDC(Handle);
__declspec(dllimport) U32 GetWindowThreadProcessId(Handle, U32 *);
__declspec(dllimport) U32 GetCurrentThreadId();
__declspec(dllimport) int GetWindowLongW(Handle, int);
__declspec(dllimport) int SetWindowLongW(Handle, int, int);
__declspec(dllimport) Handle MonitorFromWindow(Handle, U32);
__declspec(dllimport) Bool GetMonitorInfoW(Handle, MonitorInfo *);
__declspec(dllimport) int GetWindowRect(Handle, Rectangle *);
__declspec(dllimport) int GetClientRect(Handle, Rectangle *);
__declspec(dllimport) int ClientToScreen(Handle, Point *);
__declspec(dllimport) Handle GetForegroundWindow();
__declspec(dllimport) int IsWindowVisible(Handle);
__declspec(dllimport) int IsIconic(Handle);
__declspec(dllimport) int IsZoomed(Handle);
__declspec(dllimport) int ShowWindow(Handle, int);
__declspec(dllimport) int SetWindowPos(Handle, Handle, int, int, int, int, U32);
__declspec(dllimport) int AllowSetForegroundWindow(U32);
__declspec(dllimport) int SetForegroundWindow(Handle);
__declspec(dllimport) U32 MapVirtualKeyW(U32, U32);
__declspec(dllimport) short GetKeyState(int);
}

namespace {
constexpr U32 NO_ACTIVATE = 0x0010, SHOW = 0x0040, HIDE = 0x0080;
constexpr int SHOW_NO_ACTIVATE = 4;
constexpr U32 SCAN_TO_VK_EX = 3;

bool belongs(Handle window, U32 pid) {
    U32 owner = 0;
    return window && pid && GetWindowThreadProcessId(window, &owner) && owner == pid;
}

bool client_rect(Handle window, Rectangle &rect) {
    Point origin{};
    if (!GetClientRect(window, &rect) || !ClientToScreen(window, &origin)) return false;
    rect = {origin.x, origin.y, origin.x + rect.right, origin.y + rect.bottom};
    return true;
}

bool same_rect(const Rectangle &a, const Rectangle &b) {
    return a.left == b.left && a.top == b.top && a.right == b.right && a.bottom == b.bottom;
}

Handle context_window() {
    auto context_dc = wglGetCurrentDC();
    auto window = context_dc ? WindowFromDC(context_dc) : nullptr;
    return belongs(window, GetCurrentProcessId()) ? window : nullptr;
}

// SDL can create the window on a different thread from its GL context. Permit
// only that owner to use the render thread's window during a synchronous call.
void *dispatch_lock{};
Handle dispatched{};
U32 sender{};

Handle current_window() {
    AcquireSRWLockExclusive(&dispatch_lock);
    Handle local = dispatched;
    ReleaseSRWLockExclusive(&dispatch_lock);
    if (local) {
        U32 pid{};
        if (GetWindowThreadProcessId(local, &pid) == GetCurrentThreadId() && pid == GetCurrentProcessId())
            return local;
    }
    return context_window();
}
}

int32_t ngb_dispatch_window(bool start) {
    Handle local = start ? context_window() : nullptr;
    if (start && !local) return NGB_UNSUPPORTED;
    U32 thread = GetCurrentThreadId();
    AcquireSRWLockExclusive(&dispatch_lock);
    bool allowed = start ? !dispatched : sender == thread;
    if (allowed) {
        dispatched = local;
        sender = start ? thread : 0;
    }
    ReleaseSRWLockExclusive(&dispatch_lock);
    return allowed ? NGB_OK : NGB_BUSY;
}

static_assert(sizeof(NgbWindowV1) == 40 && offsetof(NgbWindowV1, hwnd) == 8);

int32_t NGB_CALL ngb_window_info(NgbWindowV1 *out) {
    if (!out) return NGB_BAD_ARGUMENT;
    if (out->size != sizeof(*out) || out->abi != NGB_ABI) return NGB_BAD_ABI;
    Handle local = current_window();
    Rectangle rect{};
    if (!local || !client_rect(local, rect)) return NGB_UNSUPPORTED;
    out->hwnd = reinterpret_cast<U64>(local);
    out->pid = GetCurrentProcessId();
    out->flags = (IsWindowVisible(local) ? NGB_WINDOW_VISIBLE : 0)
        | (IsIconic(local) ? NGB_WINDOW_ICONIC : 0)
        | (GetForegroundWindow() == local ? NGB_WINDOW_FOREGROUND : 0);
    out->left = rect.left;
    out->top = rect.top;
    out->right = rect.right;
    out->bottom = rect.bottom;
    return NGB_OK;
}

int32_t NGB_CALL ngb_window_transfer(U64 handle, U32 pid, U32 action) {
    auto peer = reinterpret_cast<Handle>(handle);
    if (pid == GetCurrentProcessId() || !belongs(peer, pid)) return NGB_BAD_ARGUMENT;
    auto local = current_window();
    if (!local) return NGB_UNSUPPORTED;
    auto foreground = GetForegroundWindow();
    switch (action) {
        case NGB_WINDOW_ALIGN:
        case NGB_WINDOW_PARK: {
            bool park = action == NGB_WINDOW_PARK;
            if (park && (foreground == local || IsIconic(local))) return NGB_PENDING;
            Rectangle target{}, client{}, outer{};
            if (IsIconic(peer) || !IsWindowVisible(peer) || !client_rect(peer, target)
                || target.right <= target.left || target.bottom <= target.top) return NGB_PENDING;
            if (!park && (IsIconic(local) || (IsZoomed(local) && client_rect(local, client) && !same_rect(client, target))))
                ShowWindow(local, SHOW_NO_ACTIVATE);
            if (!client_rect(local, client) || !GetWindowRect(local, &outer)) return NGB_PENDING;
            // Match the client area even when one window has a different nonclient border.
            return SetWindowPos(local, peer, target.left + outer.left - client.left, target.top + outer.top - client.top,
                target.right - target.left + (outer.right - client.right) + (client.left - outer.left),
                target.bottom - target.top + (outer.bottom - client.bottom) + (client.top - outer.top),
                NO_ACTIVATE | (park ? HIDE : SHOW)) ? NGB_OK : NGB_PENDING;
        }
        case NGB_WINDOW_ALLOW:
            return foreground == local && AllowSetForegroundWindow(pid) ? NGB_OK : NGB_PENDING;
        case NGB_WINDOW_RAISE:
        case NGB_WINDOW_PASS: {
            // After a failed grant the still-focused game can complete the transfer
            // to its ready peer. Neither direction may take focus from a third window.
            const auto source = action == NGB_WINDOW_PASS ? local : peer;
            const auto destination = action == NGB_WINDOW_PASS ? peer : local;
            if (foreground == destination) return NGB_OK;
            Rectangle client{}, target{};
            if (foreground != source || IsIconic(local) || IsIconic(peer) || !IsWindowVisible(local)
                || !IsWindowVisible(peer) || !client_rect(local, client) || !client_rect(peer, target)
                || target.right <= target.left || target.bottom <= target.top || !same_rect(client, target))
                return NGB_PENDING;
            // Activation raises the window. A speculative HWND_TOP would expose the rear
            // surface even when Windows refuses the foreground request.
            return GetForegroundWindow() == source && SetForegroundWindow(destination)
                && GetForegroundWindow() == destination ? NGB_OK : NGB_PENDING;
        }
        default: return NGB_BAD_ARGUMENT;
    }
}

int32_t NGB_CALL ngb_window_key(U32 scan) {
    if (!scan || scan > 0x1ff) return NGB_BAD_ARGUMENT;
    auto local = current_window();
    if (!local || GetForegroundWindow() != local) return NGB_STALE;
    const U32 code = scan & 0x100 ? (scan & 0xff) | 0xe000 : scan;
    const U32 key = MapVirtualKeyW(code, SCAN_TO_VK_EX);
    return key && (GetKeyState(static_cast<int>(key)) & 0x8000) ? 1 : 0;
}

// These actions only operate on the calling GL window (or its synchronous owner).
int32_t ngb_show_current() {
    auto local = current_window();
    if (!local) return NGB_UNSUPPORTED;
    ShowWindow(local, SHOW_NO_ACTIVATE);
    return IsWindowVisible(local) ? NGB_OK : NGB_PENDING;
}

namespace {
constexpr int STYLE = -16, EXSTYLE = -20;
constexpr U32 POPUP = 0x80000000u, CHILD = 0x40000000u;
constexpr U32 FRAME_CHANGED = 0x0020, NO_ZORDER = 0x0004, NO_SIZE = 1, NO_MOVE = 2;
constexpr U32 FRAME_FLAGS = FRAME_CHANGED | NO_ZORDER | NO_ACTIVATE;

// GLFW owns monitor selection and sizing. Only the legacy path supplies new
// client bounds. Never change activation, visibility or the topmost band.
bool apply_frame(Handle local, U32 mask, U32 bits, const Rectangle *bounds) {
    U32 style = GetWindowLongW(local, STYLE);
    if (style & CHILD) return false;
    U32 next = (style & ~mask) | (bits & mask);
    if (next == style && !bounds) return true;
    Rectangle outer{}, area{};
    if (!GetWindowRect(local, &outer) || !client_rect(local, area)) return false;
    auto target = bounds ? *bounds : area;
    int w = target.right - target.left, h = target.bottom - target.top;
    if (next != style) SetWindowLongW(local, STYLE, static_cast<int>(next));
    bool ok = SetWindowPos(local, nullptr, target.left, target.top, w, h,
        FRAME_FLAGS | (bounds ? 0 : NO_SIZE | NO_MOVE)) && client_rect(local, area);
    if (ok && bounds && !same_rect(target, area)) {
        // Restored caption and resize borders lie outside the saved client rectangle.
        Rectangle frame{};
        ok = GetWindowRect(local, &frame) && SetWindowPos(local, nullptr,
            target.left + frame.left - area.left, target.top + frame.top - area.top,
            w + (frame.right - frame.left) - (area.right - area.left),
            h + (frame.bottom - frame.top) - (area.bottom - area.top), FRAME_FLAGS)
            && client_rect(local, area);
    }
    U32 live = GetWindowLongW(local, STYLE);
    if (ok && same_rect(area, target) && ((live ^ next) & mask) == 0) return true;
    SetWindowLongW(local, STYLE, static_cast<int>((live & ~mask) | (style & mask)));
    SetWindowPos(local, nullptr, outer.left, outer.top, outer.right - outer.left, outer.bottom - outer.top, FRAME_FLAGS);
    return false;
}
}

int32_t ngb_window_style(U32 *out) {
    auto local = current_window();
    if (!local) return NGB_UNSUPPORTED;
    out[0] = GetWindowLongW(local, STYLE);
    out[1] = GetWindowLongW(local, EXSTYLE);
    return NGB_OK;
}

int32_t ngb_window_popup(bool enabled) {
    auto local = current_window();
    if (!local) return NGB_UNSUPPORTED;
    return apply_frame(local, POPUP, enabled ? POPUP : 0, nullptr) ? NGB_OK : NGB_PENDING;
}

int32_t ngb_borderless_current(bool enabled, const int32_t *bounds) {
    // Leave the native system menu and minimize/maximize capabilities alone.
    constexpr U32 CAPTION = 0x00C00000, THICKFRAME = 0x00040000, NEAREST = 2;
    constexpr U32 DECORATIONS = CAPTION | THICKFRAME | POPUP;
    static Handle owner{};
    static U32 decorations{};
    Handle local = current_window();
    if (!local || !bounds) return NGB_UNSUPPORTED;
    if (enabled) {
        MonitorInfo monitor{};
        monitor.size = sizeof(monitor);
        if (!GetMonitorInfoW(MonitorFromWindow(local, NEAREST), &monitor)) return NGB_PENDING;
        U32 previous = GetWindowLongW(local, STYLE) & DECORATIONS;
        if (!apply_frame(local, DECORATIONS, 0, &monitor.screen)) return NGB_PENDING;
        if (owner != local) decorations = previous;
        owner = local;
    } else {
        int x = bounds[0], y = bounds[1], w = bounds[2], h = bounds[3];
        if (w <= 0 || h <= 0 || w > 65535 || h > 65535 || owner != local
            || x > 0x7fffffff - w || y > 0x7fffffff - h) return NGB_BAD_ARGUMENT;
        Rectangle saved{x, y, x + w, y + h};
        if (!apply_frame(local, DECORATIONS, decorations, &saved)) return NGB_PENDING;
        owner = nullptr;
    }
    return NGB_OK;
}
