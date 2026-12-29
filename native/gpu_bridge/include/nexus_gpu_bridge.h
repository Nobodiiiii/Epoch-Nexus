#ifndef NEXUS_GPU_BRIDGE_H
#define NEXUS_GPU_BRIDGE_H

#include <stdint.h>

#if defined(_WIN32)
#define NGB_CALL __cdecl
#else
#define NGB_CALL
#endif

#ifdef __cplusplus
extern "C" {
#endif

typedef uint64_t ngb_stream;

enum {
    NGB_OK = 0, NGB_PENDING = 1, NGB_BUSY = 2,
    NGB_BAD_ABI = -1, NGB_BAD_ARGUMENT = -2, NGB_UNSUPPORTED = -3,
    NGB_WRONG_ADAPTER = -4, NGB_DEVICE_LOST = -5, NGB_PEER_GONE = -6,
    NGB_STALE = -7, NGB_DRIVER_ERROR = -8
};
/* ABI 2 requires four SCENE planes. The V1 structure layouts remain unchanged. */
enum { NGB_ABI = 2, NGB_MAX_SLOTS = 4, NGB_MAX_PLANES = 4 };
enum { NGB_EXT = 1, NGB_WGL = 2 };
enum { NGB_RGBA8 = 1, NGB_R32F = 2 };
enum { NGB_DEPTH = 1, NGB_SCENE = 2, NGB_FINAL = 3 };
enum { NGB_RETIRED = 1, NGB_WGL_COPY = 2, NGB_WGL_DIRECT_REGISTERED = 4 };
enum { NGB_WINDOW_VISIBLE = 1, NGB_WINDOW_ICONIC = 2, NGB_WINDOW_FOREGROUND = 4 };
enum { NGB_WINDOW_ALIGN = 1, NGB_WINDOW_ALLOW = 2, NGB_WINDOW_RAISE = 3, NGB_WINDOW_PARK = 4,
       NGB_WINDOW_PASS = 5 };

#pragma pack(push, 8)
typedef struct {
    uint32_t size, abi, backend_mask, format_mask;
    uint64_t adapter_luid, qpc_frequency;
} NgbCapsV1;

typedef struct {
    uint32_t size, abi, backend, lane;
    uint32_t width, height, slot_count, plane_count;
    uint32_t format[NGB_MAX_PLANES];
    uint64_t adapter_luid, generation;
} NgbDescV1;

typedef struct {
    uint32_t size, abi, target_pid, backend;
    uint64_t generation, adapter_luid, target_process_created;
    uint32_t slot_count, plane_count;
    uint64_t tex[NGB_MAX_SLOTS][NGB_MAX_PLANES];
    uint64_t ready_fence[NGB_MAX_SLOTS], release_fence[NGB_MAX_SLOTS];
} NgbShareV1;

typedef struct {
    uint32_t size, abi, slot, plane_count;
    uint32_t gl_name[NGB_MAX_PLANES];
    uint64_t cycle, generation;
} NgbViewV1;

typedef struct {
    uint32_t size, abi;
    uint64_t generation, ready[NGB_MAX_SLOTS], released[NGB_MAX_SLOTS];
    int32_t last_hresult;
    uint32_t flags;
    uint64_t sampled_qpc;
} NgbCompletionV1;

typedef struct {
    uint32_t size, abi;
    int32_t last_status, last_hresult;
    uint64_t submitted, ready, consumed, busy, bridge_copies;
    uint64_t device_losses, max_call_qpc;
} NgbStatsV1;

typedef struct {
    uint32_t size, abi;
    uint64_t hwnd;
    uint32_t pid, flags;
    int32_t left, top, right, bottom;
} NgbWindowV1;
#pragma pack(pop)

uint32_t NGB_CALL ngb_abi_version(void);
int32_t NGB_CALL ngb_clock(uint64_t *qpc, uint64_t *frequency);
int32_t NGB_CALL ngb_probe(NgbCapsV1 *caps);
int32_t NGB_CALL ngb_open_producer(const NgbDescV1 *desc, ngb_stream *out);
/* On success ownership of the duplicate handles passes to the identified peer. */
int32_t NGB_CALL ngb_export_to(ngb_stream stream, uint32_t pid, uint64_t process_created, NgbShareV1 *out);
/* Submit each authenticated offer once. An offer with valid shape and recipient is consumed on import. */
int32_t NGB_CALL ngb_open_consumer(const NgbDescV1 *desc, const NgbShareV1 *share, ngb_stream *out);
int32_t NGB_CALL ngb_try_begin_write(ngb_stream stream, uint32_t slot, uint64_t cycle, NgbViewV1 *out);
int32_t NGB_CALL ngb_end_write(ngb_stream stream, uint32_t slot, uint64_t cycle, uint32_t publish);
int32_t NGB_CALL ngb_try_begin_read(ngb_stream stream, uint32_t slot, uint64_t cycle, NgbViewV1 *out);
int32_t NGB_CALL ngb_end_read(ngb_stream stream, uint32_t slot, uint64_t cycle);
int32_t NGB_CALL ngb_ack_unread(ngb_stream stream, uint32_t slot, uint64_t cycle);
int32_t NGB_CALL ngb_poll_device(ngb_stream stream, NgbCompletionV1 *out);
int32_t NGB_CALL ngb_collect_gl(ngb_stream stream, NgbCompletionV1 *out);
int32_t NGB_CALL ngb_stats(ngb_stream stream, NgbStatsV1 *out);
int32_t NGB_CALL ngb_retire(ngb_stream stream);
int32_t NGB_CALL ngb_close_gl(ngb_stream stream);
/* The current WGL drawable must be the calling process's game window. */
int32_t NGB_CALL ngb_window_info(NgbWindowV1 *out);
int32_t NGB_CALL ngb_window_transfer(uint64_t peer, uint32_t pid, uint32_t action);
/* Scan code from a GLFW callback, queried only on the foreground drawable's message thread. */
int32_t NGB_CALL ngb_window_key(uint32_t scan);

#ifdef __cplusplus
}
#endif

#endif
