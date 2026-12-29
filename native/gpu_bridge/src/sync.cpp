#include "win_abi.h"

extern "C" void *memcpy(void *, const void *, size_t);
extern "C" void *memset(void *, int, size_t);

namespace {
enum Kind : U32 { FRAME, TERRAIN, METHODS };
constexpr U32 FRAME_SYNCS = 4, MAX_SYNCS = 3 * FRAME_SYNCS;
constexpr size_t SHM_BYTES = 4096;
constexpr size_t HALF_BYTES = 2048;
// Frame pipeline 17: keep one atomic camera sample, including all 128 held cells.
constexpr size_t CAM_OFFSET = 0, CAM_MAX = 1520;
constexpr size_t SCENE_OFFSET = 1536, SCENE_MAX = 240;
constexpr size_t INFLIGHT_OFFSET = 1792;

struct SyncShare {
    U32 size, abi, target_pid, terrain;
    U64 target_process_created;
    U64 mapping, cam01, cam10, scene01, scene10;
};
static_assert(sizeof(SyncShare) == 64);

struct MailboxHeader {
    U64 seq;
    U32 length, reserved;
};
static_assert(sizeof(MailboxHeader) == 16);

struct InFlight {
    U64 sample_id, epoch;
};
static_assert(sizeof(InFlight) == 16);
static_assert(CAM_OFFSET + sizeof(MailboxHeader) + CAM_MAX <= SCENE_OFFSET);
static_assert(SCENE_OFFSET + sizeof(MailboxHeader) + SCENE_MAX <= INFLIGHT_OFFSET);
static_assert(INFLIGHT_OFFSET + sizeof(InFlight) <= HALF_BYTES);

struct SyncChannel {
    U64 id;
    U32 side, waiters;
    bool closed, eof;
    Kind kind;
    Handle mapping, wake_out, wake_in, scene_out, scene_in;
    unsigned char *view;
};

struct SyncCell {
    void *lock;
    SyncChannel state;
};

SyncCell sync_cells[MAX_SYNCS]{};
void *sync_pool_lock = nullptr;
U64 sync_seq = 0;

struct SyncLocked {
    SyncCell *cell = nullptr;
    SyncChannel *ch = nullptr;

    explicit SyncLocked(U64 id) {
        U32 idx = static_cast<U32>(id & 255);
        if (!idx || idx > MAX_SYNCS) return;
        SyncCell &candidate = sync_cells[idx - 1];
        AcquireSRWLockExclusive(&candidate.lock);
        cell = &candidate;
        if (candidate.state.id == id && !candidate.state.closed) ch = &candidate.state;
    }

    ~SyncLocked() { if (cell) ReleaseSRWLockExclusive(&cell->lock); }
};

void release_channel(SyncChannel &ch) {
    if (ch.view) {
        UnmapViewOfFile(ch.view);
        ch.view = nullptr;
    }
    close_handle(ch.mapping);
    close_handle(ch.wake_out);
    close_handle(ch.wake_in);
    close_handle(ch.scene_out);
    close_handle(ch.scene_in);
    ch.id = 0;
    ch.side = 0;
    ch.waiters = 0;
    ch.closed = false;
}

SyncCell *reserve_sync(Kind kind) {
    // Mounts, method calls and frames have independent slot and lock budgets.
    for (U32 i = kind * FRAME_SYNCS; i < (kind + 1) * FRAME_SYNCS; ++i) {
        SyncCell &cell = sync_cells[i];
        AcquireSRWLockExclusive(&cell.lock);
        if (!cell.state.id) {
            AcquireSRWLockExclusive(&sync_pool_lock);
            cell.state.id = (++sync_seq << 8) | (i + 1);
            ReleaseSRWLockExclusive(&sync_pool_lock);
            cell.state.closed = false;
            cell.state.eof = false;
            cell.state.kind = kind;
            return &cell;
        }
        ReleaseSRWLockExclusive(&cell.lock);
    }
    return nullptr;
}

inline U64 atomic_load64(const volatile U64 *p) {
    return __atomic_load_n(p, __ATOMIC_ACQUIRE);
}

inline void atomic_store64(volatile U64 *p, U64 v) {
    __atomic_store_n(p, v, __ATOMIC_RELEASE);
}

// Only terrain channels have this extension. The anonymous mapping starts zeroed.
// One process-local SyncLocked guards each handle, but the two JVMs have distinct
// locks. Publish the FIFO tail and release the cross-process transaction atomically.
constexpr U32 REGIONS = 32768, CLAIMS = 16384;
constexpr U64 LOCKED = U64{1} << 63, DISABLED = U64{1} << 62, TAIL = DISABLED - 1;
struct Column { int32_t x, z; };
struct Reservation { int32_t x0, z0, x1, z1; };
struct Region { U64 key, occupied[2][16], turn, assigned[16]; };
struct Terrain {
    U64 control, gate, head;
    Reservation reserved[2];
    Column claims[CLAIMS];
    Region regions[REGIONS];
};
static_assert(sizeof(Column) == 8 && SHM_BYTES % alignof(Terrain) == 0);
static_assert(__atomic_always_lock_free(sizeof(U64), nullptr));

// One producer and one consumer per direction. Only complete records count
// towards tail. The largest record must fit even when split at the wrap point.
constexpr U32 RING_BYTES = 2 * 1024 * 1024, MAX_MESSAGE = RING_BYTES / 2;
struct Ring {
    alignas(64) U64 head;
    alignas(64) U64 tail;
    alignas(64) unsigned char data[RING_BYTES];
};
struct Methods { U64 generation; Ring outgoing[2]; };
struct MethodOffer {
    U64 created, generation, mapping, data01, data10, space01, space10;
};
static_assert(sizeof(MethodOffer) == 56);

size_t mapping_bytes(Kind kind) {
    return kind == METHODS ? sizeof(Methods) : SHM_BYTES + (kind == TERRAIN ? sizeof(Terrain) : 0);
}
Terrain &directory(SyncChannel &ch) { return *reinterpret_cast<Terrain *>(ch.view + SHM_BYTES); }

// Even a stopped producer may hold LOCKED. Once disabled, its release CAS must
// fail and its unfinished slot stays invisible. The committed prefix remains readable.
void disable(Terrain &t) { __atomic_fetch_or(&t.control, DISABLED, __ATOMIC_ACQ_REL); }

struct Transaction {
    Terrain &t;
    U64 held = 0;
    explicit Transaction(Terrain &table, U32 attempts) : t(table) {
        while (attempts--) {
            U64 state = atomic_load64(&t.control);
            if (state & DISABLED) return;
            if (!(state & LOCKED) && __atomic_compare_exchange_n(&t.control, &state, state | LOCKED,
                    false, __ATOMIC_ACQUIRE, __ATOMIC_RELAXED)) {
                held = state | LOCKED;
                return;
            }
            __builtin_ia32_pause();
        }
    }
    bool commit(bool append = false) {
        U64 expected = held;
        if (!__atomic_compare_exchange_n(&t.control, &expected, (held & TAIL) + (append ? 1 : 0),
                false, __ATOMIC_RELEASE, __ATOMIC_RELAXED)) return false;
        held = 0;
        return true;
    }
    ~Transaction() {
        if (held) __atomic_fetch_and(&t.control, ~LOCKED, __ATOMIC_RELEASE);
    }
};

Region *region(Terrain &t, int32_t x, int32_t z) {
    // Coordinates are region indices, including negative coordinates. Bias the
    // upper word so the origin is distinct from a never-used (zero) slot.
    U64 key = ((static_cast<U64>(static_cast<U32>(x)) << 32) | static_cast<U32>(z)) ^ (U64{1} << 63);
    U32 hash = static_cast<U32>(x) * 0x9e3779b1U ^ static_cast<U32>(z) * 0x85ebca77U;
    hash ^= hash >> 16;
    for (U32 i = 0; i < REGIONS; ++i) {
        auto &entry = t.regions[(hash + i) & (REGIONS - 1)];
        if (!entry.key) entry.key = key;
        if (entry.key == key) return &entry;
    }
    disable(t);
    return nullptr;
}

int64_t drain(Terrain &t, U64 requested, void *data, size_t capacity) {
    // Both native queues can submit a real demand for the selected owner.
    // Only side 0 drains. Release the slots only once both copies finished.
    U64 head = atomic_load64(&t.head), tail = atomic_load64(&t.control) & TAIL;
    if (tail < head || tail - head > CLAIMS) return NGB_DRIVER_ERROR;
    U64 count = tail - head;
    if (count > requested) count = requested;
    if (!count) return 0;
    if (!data || capacity < count * sizeof(Column)) return NGB_BAD_ARGUMENT;
    U64 start = head & (CLAIMS - 1);
    U64 first = count > CLAIMS - start ? CLAIMS - start : count;
    memcpy(data, t.claims + start, first * sizeof(Column));
    if (first < count) memcpy(static_cast<unsigned char *>(data) + first * sizeof(Column),
        t.claims, (count - first) * sizeof(Column));
    atomic_store64(&t.head, head + count);
    return static_cast<int64_t>(count);
}

inline unsigned char *channel_base(unsigned char *view, U32 side, U32 channel, size_t &max_len) {
    unsigned char *half = view + static_cast<size_t>(side) * HALF_BYTES;
    if (channel == 0) {
        max_len = CAM_MAX;
        return half + CAM_OFFSET;
    }
    max_len = SCENE_MAX;
    return half + SCENE_OFFSET;
}

bool dup_to_peer(Handle peer, Handle src, U64 &out) {
    Handle dup = nullptr;
    if (!DuplicateHandle(GetCurrentProcess(), src, peer, &dup, 0, 0, SAME_ACCESS)) return false;
    out = reinterpret_cast<U64>(dup);
    return true;
}

void close_remote(Handle peer, U64 &value) {
    if (!value) return;
    Handle tmp = nullptr;
    DuplicateHandle(peer, reinterpret_cast<Handle>(value), GetCurrentProcess(), &tmp, 0, 0, CLOSE_SOURCE | SAME_ACCESS);
    close_handle(tmp);
    value = 0;
}
}

static int64_t open_channel(Kind kind, MethodOffer *offer) {
    SyncCell *cell = reserve_sync(kind);
    if (!cell) return NGB_BUSY;
    SyncChannel &ch = cell->state;
    Handle invalid = reinterpret_cast<Handle>(~uintptr_t{0});
    ch.side = 0;
    size_t bytes = mapping_bytes(kind);
    ch.mapping = CreateFileMappingW(invalid, nullptr, PAGE_READWRITE, 0, static_cast<U32>(bytes), nullptr);
    ch.wake_out = CreateEventW(nullptr, 0, 0, nullptr);
    ch.wake_in = CreateEventW(nullptr, 0, 0, nullptr);
    ch.scene_out = CreateEventW(nullptr, 0, 0, nullptr);
    ch.scene_in = CreateEventW(nullptr, 0, 0, nullptr);
    if (ch.mapping) ch.view = static_cast<unsigned char *>(MapViewOfFile(ch.mapping, FILE_MAP_ALL_ACCESS, 0, 0, bytes));
    if (!ch.mapping || !ch.view || !ch.wake_out || !ch.wake_in || !ch.scene_out || !ch.scene_in) {
        release_channel(ch);
        ReleaseSRWLockExclusive(&cell->lock);
        return NGB_DRIVER_ERROR;
    }
    if (offer) {
        atomic_store64(&reinterpret_cast<Methods *>(ch.view)->generation, ch.id);
        *offer = {process_time(GetCurrentProcess()), ch.id, reinterpret_cast<U64>(ch.mapping),
            reinterpret_cast<U64>(ch.wake_out), reinterpret_cast<U64>(ch.wake_in),
            reinterpret_cast<U64>(ch.scene_out), reinterpret_cast<U64>(ch.scene_in)};
    } else memset(ch.view, 0, SHM_BYTES);
    U64 id = ch.id;
    ReleaseSRWLockExclusive(&cell->lock);
    return static_cast<int64_t>(id);
}

int64_t ngb_sync_open(bool terrain) { return open_channel(terrain ? TERRAIN : FRAME, nullptr); }

// Import pulls handles from the authenticated, still-open host. An interrupted
// offer never leaves unclaimed handles in the other JVM.
int64_t ngb_methods_open(void *out) {
    MethodOffer offer{};
    auto id = open_channel(METHODS, &offer);
    if (id > NGB_BUSY) memcpy(out, &offer, sizeof(offer));
    return id;
}

int64_t ngb_methods_join(U32 pid, U64 started, const void *in) {
    MethodOffer offer{};
    memcpy(&offer, in, sizeof(offer));
    if (!pid || !offer.generation || !offer.created ||
        offer.created / 10000 != started + 11644473600000ULL) return NGB_BAD_ARGUMENT;
    Handle host = OpenProcess(PROCESS_SHARE, 0, pid);
    if (!host || process_time(host) != offer.created || WaitForSingleObject(host, 0) != WAIT_TIMEOUT) {
        close_handle(host);
        return NGB_PEER_GONE;
    }
    SyncCell *cell = reserve_sync(METHODS);
    if (!cell) {
        close_handle(host);
        return NGB_BUSY;
    }
    SyncChannel &ch = cell->state;
    ch.side = 1;
    auto pull = [host](U64 raw, Handle &to) {
        return raw && DuplicateHandle(host, reinterpret_cast<Handle>(raw), GetCurrentProcess(), &to, 0, 0, SAME_ACCESS);
    };
    if (pull(offer.mapping, ch.mapping) && pull(offer.data01, ch.wake_in) && pull(offer.data10, ch.wake_out)
        && pull(offer.space01, ch.scene_in) && pull(offer.space10, ch.scene_out))
        ch.view = static_cast<unsigned char *>(MapViewOfFile(ch.mapping, FILE_MAP_ALL_ACCESS, 0, 0, sizeof(Methods)));
    close_handle(host);
    if (!ch.view || atomic_load64(&reinterpret_cast<Methods *>(ch.view)->generation) != offer.generation) {
        release_channel(ch);
        ReleaseSRWLockExclusive(&cell->lock);
        return NGB_DRIVER_ERROR;
    }
    U64 id = ch.id;
    ReleaseSRWLockExclusive(&cell->lock);
    return static_cast<int64_t>(id);
}

static void ring_copy(Ring &ring, U64 offset, void *buffer, U32 bytes, bool writing) {
    U32 start = static_cast<U32>(offset & (RING_BYTES - 1));
    U32 first = bytes < RING_BYTES - start ? bytes : RING_BYTES - start;
    auto *p = static_cast<unsigned char *>(buffer);
    if (writing) {
        memcpy(ring.data + start, p, first);
        if (bytes > first) memcpy(ring.data, p + first, bytes - first);
    } else {
        memcpy(p, ring.data + start, first);
        if (bytes > first) memcpy(p + first, ring.data, bytes - first);
    }
}

// Only the dedicated reader and writer can wait. Events carry no counts:
// recheck the ring after every wake. close() signals both and the last
// returning waiter owns disposal. A normal TCP FIN follows all publications.
int64_t ngb_methods_transfer(U64 id, bool writing, void *buffer, U32 capacity) {
    SyncLocked guard(id);
    if (!guard.ch || guard.ch->kind != METHODS) return NGB_STALE;
    auto &ch = *guard.ch;
    if (!buffer) {
        ch.eof = true;
        SetEvent(ch.wake_in);
        SetEvent(ch.scene_in);
        return NGB_OK;
    }
    if (!capacity || capacity > MAX_MESSAGE) return NGB_BAD_ARGUMENT;
    auto &ring = reinterpret_cast<Methods *>(ch.view)->outgoing[writing ? ch.side : 1 - ch.side];
    for (;;) {
        U64 head = atomic_load64(&ring.head), tail = atomic_load64(&ring.tail);
        U64 used = tail - head;
        if (used > RING_BYTES) return NGB_DRIVER_ERROR;
        if (writing) {
            if (ch.eof) return NGB_PEER_GONE;
            if (RING_BYTES - used >= sizeof(U32) + capacity) {
                ring_copy(ring, tail, &capacity, sizeof(U32), true);
                ring_copy(ring, tail + sizeof(U32), buffer, capacity, true);
                atomic_store64(&ring.tail, tail + sizeof(U32) + capacity);
                if (!SetEvent(ch.wake_out)) return NGB_DRIVER_ERROR;
                return capacity;
            }
        } else if (used) {
            U32 length = 0;
            if (used < sizeof(U32)) return NGB_DRIVER_ERROR;
            ring_copy(ring, head, &length, sizeof(U32), false);
            if (!length || length > capacity || length > used - sizeof(U32)) return NGB_DRIVER_ERROR;
            ring_copy(ring, head + sizeof(U32), buffer, length, false);
            atomic_store64(&ring.head, head + sizeof(U32) + length);
            if (!SetEvent(ch.scene_out)) return NGB_DRIVER_ERROR;
            return length;
        } else if (ch.eof) return 0;

        Handle event = writing ? ch.scene_in : ch.wake_in;
        ++ch.waiters;
        ReleaseSRWLockExclusive(&guard.cell->lock);
        U32 result = WaitForSingleObject(event, 0xffffffffu);
        AcquireSRWLockExclusive(&guard.cell->lock);
        --ch.waiters;
        if (ch.closed) {
            if (!ch.waiters) release_channel(ch);
            return NGB_STALE;
        }
        if (result != 0) return NGB_DRIVER_ERROR;
    }
}

int32_t ngb_sync_export(U64 id, U32 pid, U64 created, void *out_bytes) {
    if (!pid || !created || !out_bytes) return NGB_BAD_ARGUMENT;
    SyncLocked guard(id);
    if (!guard.ch || guard.ch->side != 0 || guard.ch->kind == METHODS) return NGB_STALE;
    Handle peer = OpenProcess(PROCESS_SHARE, 0, pid);
    if (!peer) return NGB_PEER_GONE;
    U64 actual = process_time(peer);
    if (!actual || actual != created || WaitForSingleObject(peer, 0) != WAIT_TIMEOUT) {
        close_handle(peer);
        return NGB_PEER_GONE;
    }
    SyncShare share{};
    share.size = sizeof(SyncShare);
    share.abi = NGB_ABI;
    share.target_pid = pid;
    share.terrain = guard.ch->kind == TERRAIN;
    share.target_process_created = created;
    bool ok = dup_to_peer(peer, guard.ch->mapping, share.mapping)
        && dup_to_peer(peer, guard.ch->wake_out, share.cam01)
        && dup_to_peer(peer, guard.ch->wake_in, share.cam10)
        && dup_to_peer(peer, guard.ch->scene_out, share.scene01)
        && dup_to_peer(peer, guard.ch->scene_in, share.scene10);
    if (!ok) {
        close_remote(peer, share.mapping);
        close_remote(peer, share.cam01);
        close_remote(peer, share.cam10);
        close_remote(peer, share.scene01);
        close_remote(peer, share.scene10);
        close_handle(peer);
        return NGB_DRIVER_ERROR;
    }
    close_handle(peer);
    memcpy(out_bytes, &share, sizeof(share));
    return NGB_OK;
}

int64_t ngb_sync_import(const void *in_bytes) {
    if (!in_bytes) return NGB_BAD_ARGUMENT;
    SyncShare share{};
    memcpy(&share, in_bytes, sizeof(share));
    if (share.size != sizeof(SyncShare) || share.abi != NGB_ABI || share.terrain > 1) return NGB_BAD_ABI;
    if (!share.mapping || !share.cam01 || !share.cam10 || !share.scene01 || !share.scene10
        || share.target_pid != GetCurrentProcessId()
        || share.target_process_created != process_time(GetCurrentProcess())) {
        return NGB_BAD_ARGUMENT;
    }
    Handle mapping = reinterpret_cast<Handle>(share.mapping);
    Handle cam01 = reinterpret_cast<Handle>(share.cam01);
    Handle cam10 = reinterpret_cast<Handle>(share.cam10);
    Handle scene01 = reinterpret_cast<Handle>(share.scene01);
    Handle scene10 = reinterpret_cast<Handle>(share.scene10);
    SyncCell *cell = reserve_sync(share.terrain ? TERRAIN : FRAME);
    if (!cell) {
        close_handle(mapping); close_handle(cam01); close_handle(cam10); close_handle(scene01); close_handle(scene10);
        return NGB_BUSY;
    }
    SyncChannel &ch = cell->state;
    ch.side = 1;
    ch.mapping = mapping;
    ch.wake_in = cam01;
    ch.wake_out = cam10;
    ch.scene_in = scene01;
    ch.scene_out = scene10;
    ch.view = static_cast<unsigned char *>(MapViewOfFile(ch.mapping, FILE_MAP_ALL_ACCESS, 0, 0, mapping_bytes(ch.kind)));
    if (!ch.view) {
        release_channel(ch);
        ReleaseSRWLockExclusive(&cell->lock);
        return NGB_DRIVER_ERROR;
    }
    U64 id = ch.id;
    ReleaseSRWLockExclusive(&cell->lock);
    return static_cast<int64_t>(id);
}

int64_t ngb_terrain(U64 id, U32 op, int32_t x, int32_t z, U64 value, void *data, size_t capacity) {
    SyncLocked guard(id);
    if (!guard.ch || !guard.ch->view || guard.ch->kind != TERRAIN) return NGB_STALE;
    U32 side = guard.ch->side;
    if (op > 8 || ((op == 3 || op == 5) && (side || value >> 63)) || (op == 7 && !side))
        return NGB_BAD_ARGUMENT;
    Terrain &t = directory(*guard.ch);
    if (op == 2) {
        disable(t);
        return 1;
    }
    if (op == 5) return drain(t, value, data, capacity);
    if (op == 6) {
        U64 gate = atomic_load64(&t.gate);
        return (atomic_load64(&t.control) & DISABLED) ? 0 : static_cast<int64_t>(gate);
    }
    if (op == 1 && (!data || capacity < 128 || x < -67108864 || x >= 67108864
            || z < -67108864 || z >= 67108864)) return NGB_BAD_ARGUMENT;

    // A contested admission can take the ordinary path. Losing an occupancy
    // update or a gate transition instead invalidates all future fast admissions.
    bool attempt = op == 4 || op == 7;
    Transaction tx(t, attempt ? 128 : 16384);
    if (!tx.held) {
        if (!attempt) disable(t);
        return op == 3 && !value ? 1 : 0;
    }
    if (op == 3) {
        atomic_store64(&t.gate, value);
        return tx.commit() || !value ? 1 : 0;
    }
    if (op == 8) {
        int32_t x1 = static_cast<int32_t>(value >> 32), z1 = static_cast<int32_t>(value);
        if (x1 <= x || z1 <= z) return NGB_BAD_ARGUMENT;
        t.reserved[side] = {x, z, x1, z1};
        return tx.commit();
    }
    if (op == 1) {
        auto *entry = region(t, x, z);
        if (!entry) return 0;
        U64 words[16];
        memcpy(words, data, sizeof(words));
        for (U32 i = 0; i < 16; ++i) entry->occupied[side][i] |= words[i];
        return tx.commit();
    }
    // The low bit selects the owner. Both paths must present the exact
    // directory generation, including a carrier after a switch back to main.
    if (attempt && (!value || value != atomic_load64(&t.gate) || (value & 1) != (op == 7)))
        return 0;
    if (op == 4) {
        for (const auto &r : t.reserved)
            if (x >= r.x0 && z >= r.z0 && x < r.x1 && z < r.z1) return 0;
    }
    auto *entry = region(t, x >> 5, z >> 5);
    if (!entry) return 0;
    U32 bit = (static_cast<U32>(x) & 31) | ((static_cast<U32>(z) & 31) << 5);
    U32 word = bit >> 6;
    U64 mask = U64{1} << (bit & 63);
    // The other endpoint may already have claimed this column for the same
    // owner before its directory delta arrived. There is only one log entry.
    if (op == 4 && entry->turn == value && (entry->assigned[word] & mask)) return tx.commit() ? 2 : 0;
    if (op == 4 && ((entry->occupied[0][word] | entry->occupied[1][word]) & mask)) return 0;
    bool append = op == 4;
    if (append) {
        U64 tail = tx.held & TAIL;
        if (tail == TAIL || tail - atomic_load64(&t.head) >= CLAIMS) return 0;
        t.claims[tail & (CLAIMS - 1)] = {x, z};
        if (entry->turn != value) {
            entry->turn = value;
            memset(entry->assigned, 0, sizeof(entry->assigned));
        }
        entry->assigned[word] |= mask;
    }
    entry->occupied[side][word] |= mask;
    return tx.commit(append);
}

int64_t ngb_sync_write(U64 id, U32 channel, U32 length, const void *payload) {
    if (channel > 1 || !payload) return NGB_BAD_ARGUMENT;
    SyncLocked guard(id);
    if (!guard.ch || !guard.ch->view || guard.ch->kind != FRAME) return NGB_STALE;
    size_t max_len = 0;
    unsigned char *slot = channel_base(guard.ch->view, guard.ch->side, channel, max_len);
    if (!length || length > max_len) return NGB_BAD_ARGUMENT;
    auto *hdr = reinterpret_cast<MailboxHeader *>(slot);
    U64 seq = atomic_load64(&hdr->seq);
    if (seq & 1) ++seq;
    atomic_store64(&hdr->seq, seq + 1);
    hdr->length = length;
    memcpy(slot + sizeof(MailboxHeader), payload, length);
    U64 published = seq + 2;
    atomic_store64(&hdr->seq, published);
    SetEvent(channel == 0 ? guard.ch->wake_out : guard.ch->scene_out);
    return static_cast<int64_t>(published);
}

int64_t ngb_sync_read(U64 id, U32 channel, U64 last_seq, void *out_bytes, size_t capacity) {
    if (channel > 1 || !out_bytes || capacity < 4) return NGB_BAD_ARGUMENT;
    SyncLocked guard(id);
    if (!guard.ch || !guard.ch->view || guard.ch->kind != FRAME) return NGB_STALE;
    size_t max_len = 0;
    unsigned char *slot = channel_base(guard.ch->view, 1 - guard.ch->side, channel, max_len);
    auto *hdr = reinterpret_cast<const MailboxHeader *>(slot);
    for (int attempt = 0; attempt < 16; ++attempt) {
        U64 s1 = atomic_load64(&hdr->seq);
        if (!s1 || s1 == last_seq) return 0;
        if (s1 & 1) continue;
        U32 len = hdr->length;
        if (!len || len > max_len || static_cast<size_t>(len) + 4 > capacity) return NGB_BAD_ARGUMENT;
        memcpy(static_cast<unsigned char *>(out_bytes) + 4, slot + sizeof(MailboxHeader), len);
        __atomic_thread_fence(__ATOMIC_ACQUIRE);
        U64 s2 = atomic_load64(&hdr->seq);
        if (s1 == s2) {
            memcpy(out_bytes, &len, 4);
            return static_cast<int64_t>(s1);
        }
    }
    return 0;
}

int32_t ngb_sync_wait(U64 id, U32 timeout_ms) {
    if (timeout_ms > 50) timeout_ms = 50;
    U32 idx = static_cast<U32>(id & 255);
    if (!idx || idx > FRAME_SYNCS) return NGB_STALE;
    SyncCell &cell = sync_cells[idx - 1];
    Handle events[2]{};
    AcquireSRWLockExclusive(&cell.lock);
    if (cell.state.id != id || cell.state.closed) {
        ReleaseSRWLockExclusive(&cell.lock);
        return NGB_STALE;
    }
    ++cell.state.waiters;
    events[0] = cell.state.wake_in;
    events[1] = cell.state.scene_in;
    ReleaseSRWLockExclusive(&cell.lock);

    U32 r = WaitForMultipleObjects(2, events, 0, timeout_ms);
    int32_t result = NGB_STALE;
    if (r == WAIT_TIMEOUT) result = 0;
    else if (r == 0) {
        result = 1;
        if (WaitForSingleObject(events[1], 0) == 0) result |= 2;
    } else if (r == 1) {
        result = 2;
        if (WaitForSingleObject(events[0], 0) == 0) result |= 1;
    }

    AcquireSRWLockExclusive(&cell.lock);
    if (cell.state.waiters) --cell.state.waiters;
    bool closed = cell.state.id != id || cell.state.closed;
    if (cell.state.id == id && cell.state.closed && cell.state.waiters == 0) release_channel(cell.state);
    ReleaseSRWLockExclusive(&cell.lock);
    return closed ? NGB_STALE : result;
}

int32_t ngb_sync_inflight(U64 id, U32 write, U64 sample_id, U64 epoch, void *out_bytes) {
    SyncLocked guard(id);
    if (!guard.ch || !guard.ch->view || guard.ch->kind != FRAME) return NGB_STALE;
    U32 half = write ? guard.ch->side : (1 - guard.ch->side);
    auto *cell = reinterpret_cast<InFlight *>(guard.ch->view + static_cast<size_t>(half) * HALF_BYTES + INFLIGHT_OFFSET);
    if (write) {
        atomic_store64(&cell->epoch, epoch);
        atomic_store64(&cell->sample_id, sample_id);
        return NGB_OK;
    }
    if (!out_bytes) return NGB_BAD_ARGUMENT;
    U64 vals[2]{atomic_load64(&cell->sample_id), atomic_load64(&cell->epoch)};
    memcpy(out_bytes, vals, sizeof(vals));
    return NGB_OK;
}

int32_t ngb_sync_close(U64 id) {
    U32 idx = static_cast<U32>(id & 255);
    if (!idx || idx > MAX_SYNCS) return NGB_STALE;
    SyncCell &cell = sync_cells[idx - 1];
    AcquireSRWLockExclusive(&cell.lock);
    if (cell.state.id != id) {
        ReleaseSRWLockExclusive(&cell.lock);
        return NGB_STALE;
    }
    cell.state.closed = true;
    if (cell.state.kind == TERRAIN) disable(directory(cell.state));
    if (cell.state.wake_in) SetEvent(cell.state.wake_in);
    if (cell.state.scene_in) SetEvent(cell.state.scene_in);
    if (cell.state.waiters == 0) release_channel(cell.state);
    ReleaseSRWLockExclusive(&cell.lock);
    return NGB_OK;
}
