#include "../src/win_abi.h"

namespace {
void say(const char *message) {
    U32 length = 0, written = 0;
    while (message[length]) ++length;
    WriteFile(GetStdHandle(static_cast<U32>(-11)), message, length, &written, nullptr);
}

void expect(bool pass, const char *message) {
    if (pass) return;
    say("FAIL ");
    say(message);
    say("\r\n");
    ExitProcess(1);
}
}

extern "C" void abi_entry() {
    void *lock = nullptr;
    static_assert(sizeof(TryAcquireSRWLockExclusive(&lock)) == 1);
    expect(TryAcquireSRWLockExclusive(&lock) != 0 && TryAcquireSRWLockExclusive(&lock) == 0, "busy SRW lock is not acquired");
    ReleaseSRWLockExclusive(&lock);
    expect(TryAcquireSRWLockExclusive(&lock) != 0, "released SRW lock is available");
    ReleaseSRWLockExclusive(&lock);
    expect(ngb_abi_version() == 2, "ABI version");
    expect(sizeof(NgbCapsV1) == 32 && sizeof(NgbDescV1) == 64 && sizeof(NgbShareV1) == 240
        && sizeof(NgbViewV1) == 48 && sizeof(NgbCompletionV1) == 96 && sizeof(NgbStatsV1) == 72, "all v1 structure sizes");
    expect(offsetof(NgbShareV1, tex) == 48 && offsetof(NgbShareV1, ready_fence) == 176
        && offsetof(NgbShareV1, release_fence) == 208 && offsetof(NgbCompletionV1, sampled_qpc) == 88, "critical offsets");
    U64 first = 0, last = 0, frequency = 0, again = 0;
    expect(ngb_clock(&first, &frequency) == NGB_OK && ngb_clock(&last, &again) == NGB_OK
        && frequency && frequency == again && last >= first && ngb_clock(nullptr, &again) == NGB_BAD_ARGUMENT, "context-free QPC");
    NgbWindowV1 window{};
    expect(sizeof(window) == 40 && offsetof(NgbWindowV1, flags) == 20, "window v1 layout");
    expect(ngb_window_info(nullptr) == NGB_BAD_ARGUMENT && ngb_window_info(&window) == NGB_BAD_ABI, "window v1 header");
    window = {sizeof(window), NGB_ABI};
    expect(ngb_window_info(&window) == NGB_UNSUPPORTED && !window.hwnd
        && ngb_window_transfer(0, 1, NGB_WINDOW_ALIGN) == NGB_BAD_ARGUMENT
        && ngb_window_transfer(0, 1, NGB_WINDOW_PARK) == NGB_BAD_ARGUMENT
        && ngb_window_transfer(0, 1, NGB_WINDOW_PASS) == NGB_BAD_ARGUMENT
        && ngb_window_transfer(1, GetCurrentProcessId(), NGB_WINDOW_PASS) == NGB_BAD_ARGUMENT
        && ngb_window_transfer(1, GetCurrentProcessId(), NGB_WINDOW_RAISE) == NGB_BAD_ARGUMENT
        && ngb_window_key(0) == NGB_BAD_ARGUMENT && ngb_window_key(30) == NGB_STALE, "window identity and foreground checks");
    NgbCapsV1 caps{};
    expect(ngb_probe(&caps) == NGB_BAD_ABI, "probe v1 header");
    caps = {sizeof(caps), NGB_ABI};
    expect(ngb_probe(&caps) == NGB_UNSUPPORTED && caps.backend_mask == 0 && caps.qpc_frequency == frequency, "probe without GL");
    NgbDescV1 desc{};
    ngb_stream stream = 0;
    expect(ngb_open_producer(&desc, &stream) == NGB_BAD_ABI, "descriptor v1 header");
    desc = {sizeof(desc), 1, NGB_EXT, NGB_SCENE, 16, 16, 3, 4, {NGB_RGBA8, NGB_R32F, NGB_RGBA8, NGB_RGBA8}, 1, 1};
    expect(ngb_open_producer(&desc, &stream) == NGB_BAD_ABI, "previous ABI rejected");
    desc.abi = NGB_ABI;
    expect(ngb_open_producer(&desc, &stream) == NGB_UNSUPPORTED && stream == 0, "four-plane SCENE accepted without a GL context");
    desc.plane_count = 3;
    desc.format[3] = 0;
    expect(ngb_open_producer(&desc, &stream) == NGB_BAD_ARGUMENT, "three-plane SCENE rejected");
    desc.plane_count = 4;
    desc.format[3] = NGB_R32F;
    expect(ngb_open_producer(&desc, &stream) == NGB_BAD_ARGUMENT, "solid backing requires RGBA8");
    desc.format[3] = NGB_RGBA8;
    desc.width = 3840;
    desc.height = 2160;
    expect(ngb_open_producer(&desc, &stream) == NGB_UNSUPPORTED && stream == 0, "four-plane 4K SCENE fits the native slot budget");
    desc.height = 16;
    desc.width = 0;
    expect(ngb_open_producer(&desc, &stream) == NGB_BAD_ARGUMENT, "zero viewport");
    desc.width = 16;
    desc.slot_count = 5;
    expect(ngb_open_producer(&desc, &stream) == NGB_BAD_ARGUMENT, "slot count budget");
    desc.slot_count = 3;
    NgbShareV1 share{sizeof(share), NGB_ABI};
    expect(ngb_open_consumer(&desc, &share, &stream) == NGB_BAD_ARGUMENT, "recipient validation");
    NgbViewV1 view{sizeof(view), NGB_ABI};
    NgbCompletionV1 complete{sizeof(complete), NGB_ABI};
    NgbStatsV1 stats{sizeof(stats), NGB_ABI};
    expect(ngb_export_to(0, GetCurrentProcessId() + 1, 1, &share) == NGB_STALE
        && ngb_try_begin_write(0, 0, 1, &view) == NGB_STALE && ngb_end_write(0, 0, 1, 1) == NGB_STALE
        && ngb_try_begin_read(0, 0, 1, &view) == NGB_STALE && ngb_end_read(0, 0, 1) == NGB_STALE
        && ngb_ack_unread(0, 0, 1) == NGB_STALE && ngb_poll_device(0, &complete) == NGB_STALE
        && ngb_collect_gl(0, &complete) == NGB_STALE && ngb_stats(0, &stats) == NGB_STALE
        && ngb_retire(0) == NGB_STALE && ngb_close_gl(0) == NGB_STALE, "invalid stream is never dereferenced");
    say("PASS ABI v2, four-plane SCENE, fixed structure layouts, QPC, SRW contention and stale stream invariants\r\n");
    ExitProcess(0);
}
