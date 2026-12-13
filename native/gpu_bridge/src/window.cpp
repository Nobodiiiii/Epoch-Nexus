#include "win_abi.h"

struct Rectangle { int32_t left, top, right, bottom; };
struct Point { int32_t x, y; };

extern "C" {
__declspec(dllimport) Handle wglGetCurrentDC();
__declspec(dllimport) Handle WindowFromDC(Handle);
__declspec(dllimport) U32 GetWindowThreadProcessId(Handle, U32 *);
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
constexpr U32 NO_SIZE = 0x0001, NO_MOVE = 0x0002, NO_ACTIVATE = 0x0010, SHOW = 0x0040, HIDE = 0x0080;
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

Handle current_window() {
    auto context_dc = wglGetCurrentDC();
    auto window = context_dc ? WindowFromDC(context_dc) : nullptr;
    return belongs(window, GetCurrentProcessId()) ? window : nullptr;
}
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
            if (!park && (IsIconic(local) || (IsZoomed(local) && client_rect(local, client)
                && (client.left != target.left || client.top != target.top || client.right != target.right || client.bottom != target.bottom))))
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
            if (foreground == local) return NGB_OK;
            if (foreground != peer || IsIconic(local) || !IsWindowVisible(local)) return NGB_PENDING;
            if (!SetWindowPos(local, nullptr, 0, 0, 0, 0, NO_MOVE | NO_SIZE | NO_ACTIVATE)) return NGB_PENDING;
            if (SetForegroundWindow(local) && GetForegroundWindow() == local) return NGB_OK;
            SetWindowPos(local, peer, 0, 0, 0, 0, NO_MOVE | NO_SIZE | NO_ACTIVATE);
            return NGB_PENDING;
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
