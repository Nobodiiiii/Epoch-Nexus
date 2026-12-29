#pragma once

#include "nexus_gpu_bridge.h"
#include <stddef.h>

// Win64 system ABI subset. COM entries are indexed from IUnknown::QueryInterface.
using Handle = void *;
using Module = void *;
using Hr = int32_t;
using U32 = uint32_t;
using U64 = uint64_t;
using Bool = int32_t;
using WinTime = struct { U32 low, high; };
struct Guid { U32 a; uint16_t b, c; uint8_t d[8]; };
struct AdapterDesc {
    wchar_t name[128];
    U32 vendor, device, subsystem, revision;
    size_t video, system, shared;
    U32 luid_low, luid_high, flags;
};
struct TextureDesc {
    U32 width, height, mip, layers, format, samples, quality, usage, bind, cpu, misc;
};
static_assert(sizeof(void *) == 8 && sizeof(wchar_t) == 2);
static_assert(sizeof(Guid) == 16 && sizeof(AdapterDesc) == 312 && offsetof(AdapterDesc, luid_low) == 296);
static_assert(sizeof(TextureDesc) == 44 && offsetof(TextureDesc, misc) == 40);

extern "C" {
__declspec(dllimport) Module LoadLibraryExW(const wchar_t *, Handle, U32);
__declspec(dllimport) void *GetProcAddress(Module, const char *);
__declspec(dllimport) Bool QueryPerformanceCounter(int64_t *);
__declspec(dllimport) Bool QueryPerformanceFrequency(int64_t *);
__declspec(dllimport) Handle GetCurrentProcess();
__declspec(dllimport) U32 GetCurrentProcessId();
__declspec(dllimport) Handle OpenProcess(U32, Bool, U32);
__declspec(dllimport) Bool GetProcessTimes(Handle, WinTime *, WinTime *, WinTime *, WinTime *);
__declspec(dllimport) Bool DuplicateHandle(Handle, Handle, Handle, Handle *, U32, Bool, U32);
__declspec(dllimport) Bool CloseHandle(Handle);
__declspec(dllimport) U32 WaitForSingleObject(Handle, U32);
__declspec(dllimport) U32 WaitForMultipleObjects(U32, const Handle *, Bool, U32);
__declspec(dllimport) Handle CreateFileMappingW(Handle, void *, U32, U32, U32, const wchar_t *);
__declspec(dllimport) void *MapViewOfFile(Handle, U32, U32, U32, size_t);
__declspec(dllimport) Bool UnmapViewOfFile(const void *);
__declspec(dllimport) Handle CreateEventW(void *, Bool, Bool, const wchar_t *);
__declspec(dllimport) Bool SetEvent(Handle);
__declspec(dllimport) uint8_t TryAcquireSRWLockExclusive(void **);
__declspec(dllimport) void AcquireSRWLockExclusive(void **);
__declspec(dllimport) void ReleaseSRWLockExclusive(void **);
__declspec(dllimport) void ExitProcess(U32);
__declspec(dllimport) Handle GetStdHandle(U32);
__declspec(dllimport) Bool WriteFile(Handle, const void *, U32, U32 *, void *);
}

constexpr U32 SYSTEM32 = 0x800, SAME_ACCESS = 2, CLOSE_SOURCE = 1;
constexpr U32 PROCESS_DUP_HANDLE = 0x0040, PROCESS_QUERY_LIMITED_INFORMATION = 0x1000, SYNCHRONIZE = 0x100000;
constexpr U32 PROCESS_SHARE = PROCESS_DUP_HANDLE | PROCESS_QUERY_LIMITED_INFORMATION | SYNCHRONIZE;
static_assert(PROCESS_SHARE == 0x101040, "GPU sharing requires only duplication, creation-time checks and exit monitoring");
constexpr Hr WAIT_TIMEOUT = 258, WAIT_ABANDONED = 128;
constexpr U32 PAGE_READWRITE = 0x04, FILE_MAP_ALL_ACCESS = 0x000F001F;
constexpr U32 SHARE_READ_WRITE = 0x80000001u, GENERIC_ALL_ACCESS = 0x10000000u;
constexpr U32 MISC_SHARED = 0x2, MISC_KEYED = 0x100, MISC_NT = 0x800;
constexpr U32 DX_RGBA8 = 28, DX_R32F = 41;
constexpr U32 GL_TEXTURE_2D_ID = 0x0DE1, GL_RGBA8_ID = 0x8058, GL_R32F_ID = 0x822E;

constexpr Guid FACTORY1 = {0x770aae78,0xf26f,0x4dba,{0xa8,0x29,0x25,0x3c,0x83,0xd1,0xb3,0x87}};
constexpr Guid DEVICE5 = {0x8ffde202,0xa0e7,0x45df,{0x9e,0x01,0xe8,0x37,0x80,0x1b,0x5e,0xa0}};
constexpr Guid CONTEXT4 = {0x917600da,0xf58c,0x4c33,{0x98,0xd8,0x3e,0x15,0xb3,0x90,0xfa,0x24}};
constexpr Guid FENCE = {0xaffde9d1,0x1df7,0x4bb7,{0x8a,0x34,0x0f,0x46,0x25,0x1d,0xab,0x80}};
constexpr Guid TEXTURE2D = {0x6f15aaf2,0xd208,0x4e89,{0x9a,0xb4,0x48,0x95,0x35,0xd3,0x4f,0x9c}};
constexpr Guid RESOURCE1 = {0x30961379,0x4609,0x4a41,{0x99,0x8e,0x54,0xfe,0x56,0x7e,0xe0,0xc1}};
constexpr Guid KEYED_MUTEX = {0x9d8e1289,0xd7b3,0x465f,{0x81,0x26,0x25,0x0e,0x34,0x9a,0xf8,0x5d}};

enum ComSlot {
    QUERY = 0, RELEASE = 2,
    ENUM_ADAPTERS1 = 12, ADAPTER_DESC1 = 10, TEXTURE_DESC = 10, RESOURCE_SHARE = 13, KEY_ACQUIRE = 8, KEY_RELEASE = 9,
    CREATE_TEXTURE = 5, REMOVED_REASON = 39, OPEN_RESOURCE1 = 48, OPEN_FENCE = 67, CREATE_FENCE = 68,
    COPY_REGION = 46, FLUSH_CONTEXT = 111, SIGNAL_CONTEXT = 147, FENCE_SHARE = 7, FENCE_COMPLETED = 8
};

template<class Function> Function com(void *object, ComSlot slot) {
    return reinterpret_cast<Function>((*static_cast<void ***>(object))[slot]);
}
inline Hr query(void *object, const Guid &iid, void **out) {
    return com<Hr (*)(void *, const Guid *, void **)>(object, QUERY)(object, &iid, out);
}
inline void release(void *&object) {
    if (object) com<U32 (*)(void *)>(object, RELEASE)(object);
    object = nullptr;
}
inline void close_handle(Handle &handle) {
    if (handle) CloseHandle(handle);
    handle = nullptr;
}
inline U64 process_time(Handle process) {
    WinTime created{}, ended{}, kernel{}, user{};
    return GetProcessTimes(process, &created, &ended, &kernel, &user) ? (U64{created.high} << 32) | created.low : 0;
}
inline U64 counter() { int64_t value = 0; QueryPerformanceCounter(&value); return static_cast<U64>(value); }
inline U64 completed(void *fence) { return com<U64 (*)(void *)>(fence, FENCE_COMPLETED)(fence); }

struct Gl {
    const unsigned char *(*get_string)(U32);
    const unsigned char *(*get_string_i)(U32, U32);
    void (*get_int)(U32, int *);
    U32 (*error)();
    void (*textures)(int, U32 *);
    void (*delete_textures)(int, const U32 *);
    void *(*fence)(U32, U32);
    U32 (*try_sync)(void *, U32, U64);
    void (*delete_sync)(void *);
    void (*flush)();
    void (*luid)(U32, unsigned char *);
};

struct ExtApi {
    void (*create_memory)(int, U32 *);
    void (*delete_memory)(int, const U32 *);
    void (*memory_parameter)(U32, U32, const int *);
    void (*import_memory)(U32, U64, U32, Handle);
    void (*storage)(U32, int, U32, int, int, U32, U64);
    void (*make_textures)(U32, int, U32 *);
    void (*make_semaphores)(int, U32 *);
    void (*delete_semaphores)(int, const U32 *);
    void (*import_semaphore)(U32, U32, Handle);
    void (*value)(U32, U32, const U64 *);
    void (*wait)(U32, U32, const U32 *, U32, const U32 *, const U32 *);
    void (*signal)(U32, U32, const U32 *, U32, const U32 *, const U32 *);
};

struct WglApi {
    Handle (*open)(void *);
    Bool (*close)(Handle);
    Handle (*attach)(Handle, void *, U32, U32, U32);
    Bool (*detach)(Handle, Handle);
    Bool (*lock)(Handle, int, Handle *);
    Bool (*unlock)(Handle, int, Handle *);
};

enum Phase { FREE, WRITING, GL_WRITE, COPY_WRITE, PUBLISHED, COPY_READ, DISCARD_READ, READING, GL_READ, RELEASE_PENDING };

// Internal JNI hint. The public ABI still transfers all planes over the full viewport.
struct CopyArea { U32 left, top, right, bottom, planes; };

struct Plane {
    void *texture, *local, *key;
    Handle shared, wgl;
    U32 name, memory;
};

struct Slot {
    Plane planes[NGB_MAX_PLANES];
    void *ready, *releasing, *local_fence, *gl_fence;
    Handle shared_ready, shared_releasing;
    U32 semaphore_ready, semaphore_release, keys;
    U64 cycle, published;
    CopyArea area;
    Phase phase;
    bool publish, gl_locked;
};

struct Stream {
    ngb_stream id;
    NgbDescV1 desc;
    NgbStatsV1 stats;
    void *device, *context;
    Handle gl_context, wgl_device, peer;
    Gl gl;
    ExtApi ext;
    WglApi wgl;
    Slot slots[NGB_MAX_SLOTS];
    bool writer, retired, lost, wgl_copy, wgl_direct_registered;
};

void *gl_proc(const char *name);
Handle current_gl();
bool gl_has(const Gl &gl, const char *name);
bool has_word(const char *list, const char *word);
bool gl_core(Gl &gl);
bool ext_api(const Gl &gl, ExtApi &ext);
bool wgl_api(WglApi &wgl);
bool ext_import(Stream &stream, Slot &slot, const NgbShareV1 *share, U32 index);
void ext_close(Stream &stream, Slot &slot);
bool ext_barrier(Stream &stream, Slot &slot, bool ready_fence, bool signal, U64 value);
bool wgl_import(Stream &stream, Slot &slot);
void wgl_close(Stream &stream, Slot &slot);
bool wgl_lock(Stream &stream, Slot &slot);
bool wgl_unlock(Stream &stream, Slot &slot);
Hr create_texture(Stream &stream, U32 plane, bool shared, void **out);
bool owner_context(const Stream &stream);
int32_t begin_write(ngb_stream id, U32 index, U64 cycle, NgbViewV1 *out, const CopyArea *area);
int32_t begin_read(ngb_stream id, U32 index, U64 cycle, NgbViewV1 *out, bool announced, const CopyArea *area);
