#include "win_abi.h"

static_assert(sizeof(NgbCapsV1) == 32 && offsetof(NgbCapsV1, adapter_luid) == 16);
static_assert(sizeof(NgbDescV1) == 64 && offsetof(NgbDescV1, format) == 32 && offsetof(NgbDescV1, generation) == 56);
static_assert(sizeof(NgbShareV1) == 240 && offsetof(NgbShareV1, tex) == 48 && offsetof(NgbShareV1, ready_fence) == 176
    && offsetof(NgbShareV1, release_fence) == 208 && offsetof(NgbShareV1, target_process_created) == 32);
static_assert(sizeof(NgbViewV1) == 48 && offsetof(NgbViewV1, gl_name) == 16 && offsetof(NgbViewV1, cycle) == 32);
static_assert(sizeof(NgbCompletionV1) == 96 && offsetof(NgbCompletionV1, ready) == 16
    && offsetof(NgbCompletionV1, released) == 48 && offsetof(NgbCompletionV1, sampled_qpc) == 88);
static_assert(sizeof(NgbStatsV1) == 72 && offsetof(NgbStatsV1, submitted) == 16 && offsetof(NgbStatsV1, max_call_qpc) == 64);

namespace {
constexpr U32 MAX_STREAMS = 12;
constexpr U64 D3D_INVALID = ~U64{0};
constexpr U32 SYNC_GPU_COMPLETE = 0x9117, ALREADY_SIGNALED = 0x911a, CONDITION_SATISFIED = 0x911c, WAIT_FAILED = 0x911d;
constexpr Hr GL_SYNC_ERROR = static_cast<Hr>(0x80040100);
using GlLookup = void *(*)(const char *);
using CurrentGl = Handle (*)();
using MakeFactory = Hr (*)(const Guid *, void **);
using MakeDevice = Hr (*)(void *, U32, Module, U32, const U32 *, U32, U32, void **, U32 *, void **);

struct System {
    Module gl;
    GlLookup lookup;
    CurrentGl current;
    MakeFactory factory;
    MakeDevice device;
};
System sys{};
void *system_lock;
bool system_initialized;

struct Cell { void *lock; Stream state; };
Cell cells[MAX_STREAMS]{};
void *pool_lock;
U64 stream_seq;
U64 imported_generation[NGB_FINAL + 1]{};

void system_api() {
    AcquireSRWLockExclusive(&system_lock);
    if (!system_initialized) {
        sys.gl = LoadLibraryExW(L"opengl32.dll", nullptr, SYSTEM32);
        auto dxgi = LoadLibraryExW(L"dxgi.dll", nullptr, SYSTEM32);
        auto d3d = LoadLibraryExW(L"d3d11.dll", nullptr, SYSTEM32);
        if (sys.gl) {
            sys.lookup = reinterpret_cast<GlLookup>(GetProcAddress(sys.gl, "wglGetProcAddress"));
            sys.current = reinterpret_cast<CurrentGl>(GetProcAddress(sys.gl, "wglGetCurrentContext"));
        }
        if (dxgi) sys.factory = reinterpret_cast<MakeFactory>(GetProcAddress(dxgi, "CreateDXGIFactory1"));
        if (d3d) sys.device = reinterpret_cast<MakeDevice>(GetProcAddress(d3d, "D3D11CreateDevice"));
        system_initialized = true;
    }
    ReleaseSRWLockExclusive(&system_lock);
}

template<class T> bool v1(const T *value) { return value && value->size == sizeof(T) && value->abi == NGB_ABI; }

struct Locked {
    Cell *cell = nullptr;
    Stream *stream = nullptr;
    int32_t error = NGB_STALE;
    U64 start = counter();

    explicit Locked(ngb_stream id) {
        U32 index = static_cast<U32>(id & 255);
        if (!index || index > MAX_STREAMS) return;
        Cell &candidate = cells[index - 1];
        if (!TryAcquireSRWLockExclusive(&candidate.lock)) { error = NGB_BUSY; return; }
        cell = &candidate;
        if (candidate.state.id == id) stream = &candidate.state;
    }

    ~Locked() { if (cell) ReleaseSRWLockExclusive(&cell->lock); }

    int32_t result(int32_t status) const {
        if (stream && stream->id) {
            auto &stats = stream->stats;
            stats.last_status = status;
            if (status == NGB_BUSY) ++stats.busy;
            U64 elapsed = counter() - start;
            if (elapsed > stats.max_call_qpc) stats.max_call_qpc = elapsed;
        }
        return status;
    }
};

Cell *reserve() {
    for (U32 i = 0; i < MAX_STREAMS; ++i) {
        Cell &cell = cells[i];
        if (!TryAcquireSRWLockExclusive(&cell.lock)) continue;
        if (!cell.state.id) {
            AcquireSRWLockExclusive(&pool_lock);
            cell.state.id = (++stream_seq << 8) | (i + 1);
            ReleaseSRWLockExclusive(&pool_lock);
            return &cell;
        }
        ReleaseSRWLockExclusive(&cell.lock);
    }
    return nullptr;
}

bool descriptor(const NgbDescV1 &desc) {
    if ((desc.backend != NGB_EXT && desc.backend != NGB_WGL) || desc.lane < NGB_DEPTH || desc.lane > NGB_FINAL
        || !desc.width || !desc.height || desc.width > 8192 || desc.height > 8192
        || !desc.slot_count || desc.slot_count > NGB_MAX_SLOTS || !desc.plane_count || desc.plane_count > NGB_MAX_PLANES
        || !desc.generation || !desc.adapter_luid) return false;
    // SCENE owns an atomic opaque color/depth, packed transparency and solid backing set.
    if (desc.lane == NGB_SCENE && (desc.plane_count != 4 || desc.format[0] != NGB_RGBA8
        || desc.format[1] != NGB_R32F || desc.format[2] != NGB_RGBA8 || desc.format[3] != NGB_RGBA8)) return false;
    if (U64{desc.width} * desc.height * desc.slot_count * desc.plane_count * 4 > 512 * 1024 * 1024) return false;
    for (U32 i = 0; i < NGB_MAX_PLANES; ++i) {
        if (i < desc.plane_count ? desc.format[i] != NGB_RGBA8 && desc.format[i] != NGB_R32F : desc.format[i] != 0) return false;
    }
    return true;
}

void *find_adapter(U64 wanted, U64 &actual) {
    void *factory = nullptr;
    if (!sys.factory || sys.factory(&FACTORY1, &factory) < 0) return nullptr;
    void *adapter = nullptr;
    for (U32 index = 0; index < 32; ++index) {
        if (com<Hr (*)(void *, U32, void **)>(factory, ENUM_ADAPTERS1)(factory, index, &adapter) < 0) break;
        AdapterDesc desc{};
        Hr status = com<Hr (*)(void *, AdapterDesc *)>(adapter, ADAPTER_DESC1)(adapter, &desc);
        U64 luid = U64{desc.luid_high} << 32 | desc.luid_low;
        if (status >= 0 && !(desc.flags & 2) && luid && (!wanted || wanted == luid)) { actual = luid; break; }
        release(adapter);
    }
    release(factory);
    return adapter;
}

U64 gl_adapter(const Gl &gl) {
    if (!gl.luid || !gl_has(gl, "GL_EXT_memory_object_win32")) return 0;
    unsigned char value[8]{};
    gl.luid(0x9599, value);
    U64 result = 0;
    for (U32 i = 0; i < 8; ++i) result |= U64{value[i]} << (8 * i);
    return gl.error() == 0 ? result : 0;
}

int32_t check_device(Stream &stream) {
    if (stream.lost) return NGB_DEVICE_LOST;
    Hr hr = com<Hr (*)(void *)>(stream.device, REMOVED_REASON)(stream.device);
    if (hr >= 0) return NGB_OK;
    stream.stats.last_hresult = hr;
    ++stream.stats.device_losses;
    stream.retired = stream.lost = true;
    return NGB_DEVICE_LOST;
}

int32_t health(Stream &stream) {
    if (stream.peer && WaitForSingleObject(stream.peer, 0) == 0) {
        stream.retired = true;
        return NGB_PEER_GONE;
    }
    int32_t status = check_device(stream);
    return status < 0 ? status : stream.retired ? NGB_STALE : NGB_OK;
}

int32_t fault(Stream &stream, Hr hr) {
    stream.stats.last_hresult = hr;
    stream.retired = true;
    if (stream.peer && WaitForSingleObject(stream.peer, 0) == 0) return NGB_PEER_GONE;
    return check_device(stream) == NGB_DEVICE_LOST ? NGB_DEVICE_LOST : NGB_DRIVER_ERROR;
}

Hr open_device(Stream &stream) {
    U64 detected = gl_adapter(stream.gl);
    if ((detected && detected != stream.desc.adapter_luid) || (stream.desc.backend == NGB_EXT && !detected)) return NGB_WRONG_ADAPTER;
    U64 found = 0;
    void *adapter = find_adapter(stream.desc.adapter_luid, found);
    if (!adapter) return NGB_WRONG_ADAPTER;
    void *device = nullptr, *context = nullptr;
    Hr hr = sys.device(adapter, 0, nullptr, 0x20, nullptr, 0, 7, &device, nullptr, &context);
    release(adapter);
    if (hr >= 0) hr = query(device, DEVICE5, &stream.device);
    if (hr >= 0) hr = query(context, CONTEXT4, &stream.context);
    release(context);
    release(device);
    if (hr < 0) stream.stats.last_hresult = hr;
    return hr < 0 ? NGB_UNSUPPORTED : NGB_OK;
}

bool share_texture(Plane &plane) {
    void *resource = nullptr;
    if (query(plane.texture, RESOURCE1, &resource) < 0) return false;
    Hr hr = com<Hr (*)(void *, const void *, U32, const wchar_t *, Handle *)>(resource, RESOURCE_SHARE)(
        resource, nullptr, SHARE_READ_WRITE, nullptr, &plane.shared);
    release(resource);
    return hr >= 0;
}

U32 shared_flags(const Stream &stream) {
    // NTHANDLE alone does not open a shared texture. Only WGL uses DXGI keys.
    return MISC_NT | (stream.desc.backend == NGB_EXT ? MISC_SHARED : MISC_KEYED);
}

bool valid_texture(Stream &stream, const Plane &plane, U32 index) {
    TextureDesc desc{};
    com<void (*)(void *, TextureDesc *)>(plane.texture, TEXTURE_DESC)(plane.texture, &desc);
    return desc.width == stream.desc.width && desc.height == stream.desc.height && desc.mip == 1 && desc.layers == 1
        && desc.samples == 1 && desc.format == (stream.desc.format[index] == NGB_RGBA8 ? DX_RGBA8 : DX_R32F)
        && (desc.misc & (MISC_NT | MISC_SHARED | MISC_KEYED)) == shared_flags(stream);
}

bool make_fence(Stream &stream, void **out, Handle *handle) {
    Hr hr = com<Hr (*)(void *, U64, U32, const Guid *, void **)>(stream.device, CREATE_FENCE)(
        stream.device, 0, handle ? 2 : 0, &FENCE, out);
    if (hr >= 0 && handle)
        hr = com<Hr (*)(void *, const void *, U32, const wchar_t *, Handle *)>(*out, FENCE_SHARE)(
            *out, nullptr, GENERIC_ALL_ACCESS, nullptr, handle);
    if (hr < 0) stream.stats.last_hresult = hr;
    return hr >= 0;
}

bool use_fence(Stream &stream, U64 handle, void **out) {
    Hr hr = com<Hr (*)(void *, Handle, const Guid *, void **)>(stream.device, OPEN_FENCE)(
        stream.device, reinterpret_cast<Handle>(handle), &FENCE, out);
    if (hr < 0) stream.stats.last_hresult = hr;
    return hr >= 0;
}

Hr signal(Stream &stream, void *fence, U64 value) {
    Hr hr = com<Hr (*)(void *, void *, U64)>(stream.context, SIGNAL_CONTEXT)(stream.context, fence, value);
    com<void (*)(void *)>(stream.context, FLUSH_CONTEXT)(stream.context);
    return hr;
}

bool valid_area(const NgbDescV1 &desc, const CopyArea &area) {
    return area.left < area.right && area.right <= desc.width && area.top < area.bottom && area.bottom <= desc.height
        && (area.planes == desc.plane_count || (desc.lane == NGB_SCENE && area.planes == 3));
}

void copy(Stream &stream, Slot &slot) {
    auto copy_region = com<void (*)(void *, void *, U32, U32, U32, U32, void *, U32, const void *)>(stream.context, COPY_REGION);
    // WGL exposes row zero at GL y=0. Match both GL blits, including odd crops.
    auto &area = slot.area;
    U32 y = stream.desc.height - area.bottom;
    const U32 box[6] = {area.left, y, 0, area.right, stream.desc.height - area.top, 1};
    for (U32 i = 0; i < area.planes; ++i) {
        auto &plane = slot.planes[i];
        copy_region(stream.context, stream.writer ? plane.texture : plane.local, 0, area.left, y, 0,
            stream.writer ? plane.local : plane.texture, 0, box);
        ++stream.stats.bridge_copies;
    }
}

Hr d3d_unlock(Slot &slot, U64 key) {
    Hr status = 0;
    while (slot.keys) {
        void *object = slot.planes[--slot.keys].key;
        Hr hr = com<Hr (*)(void *, U64)>(object, KEY_RELEASE)(object, key);
        if (hr < 0) status = hr;
    }
    return status;
}

Hr d3d_lock(Stream &stream, Slot &slot, U64 key) {
    while (slot.keys < stream.desc.plane_count) {
        void *object = slot.planes[slot.keys].key;
        Hr hr = com<Hr (*)(void *, U64, U32)>(object, KEY_ACQUIRE)(object, key, 0);
        if (hr != 0) {
            d3d_unlock(slot, key);
            return hr;
        }
        ++slot.keys;
    }
    return 0;
}

int32_t try_key(Stream &stream, Slot &slot, U64 key) {
    Hr status = d3d_lock(stream, slot, key);
    if (!status) return NGB_OK;
    if (status == WAIT_TIMEOUT) return NGB_PENDING;
    if (status == WAIT_ABANDONED) { stream.retired = true; return NGB_PEER_GONE; }
    return fault(stream, status);
}

bool open_slot(Stream &stream, U32 index, const NgbShareV1 *share) {
    auto &slot = stream.slots[index];
    for (U32 i = 0; i < stream.desc.plane_count; ++i) {
        auto &plane = slot.planes[i];
        if (!share) {
            if (create_texture(stream, i, true, &plane.texture) < 0 || !share_texture(plane)) return false;
        } else {
            Hr hr = com<Hr (*)(void *, Handle, const Guid *, void **)>(stream.device, OPEN_RESOURCE1)(
                stream.device, reinterpret_cast<Handle>(share->tex[index][i]), &TEXTURE2D, &plane.texture);
            if (hr < 0 || !valid_texture(stream, plane, i)) return false;
        }
        if (stream.desc.backend == NGB_WGL && query(plane.texture, KEYED_MUTEX, &plane.key) < 0) return false;
    }
    if (share) {
        if (!use_fence(stream, share->ready_fence[index], &slot.ready) || !use_fence(stream, share->release_fence[index], &slot.releasing))
            return false;
    } else if (!make_fence(stream, &slot.ready, &slot.shared_ready) || !make_fence(stream, &slot.releasing, &slot.shared_releasing)) {
        return false;
    }
    if (stream.desc.backend == NGB_EXT) return ext_import(stream, slot, share, index);
    return (stream.writer || make_fence(stream, &slot.local_fence, nullptr)) && wgl_import(stream, slot);
}

void destroy(Stream &stream) {
    for (U32 s = 0; s < stream.desc.slot_count; ++s) {
        auto &slot = stream.slots[s];
        if (slot.gl_fence) stream.gl.delete_sync(slot.gl_fence);
        if (stream.desc.backend == NGB_EXT) ext_close(stream, slot);
        else wgl_close(stream, slot);
        for (U32 i = 0; i < stream.desc.plane_count; ++i) {
            auto &plane = slot.planes[i];
            close_handle(plane.shared);
            release(plane.key);
            release(plane.texture);
        }
        close_handle(slot.shared_ready);
        close_handle(slot.shared_releasing);
        release(slot.ready);
        release(slot.releasing);
        release(slot.local_fence);
    }
    if (stream.wgl_device) stream.wgl.close(stream.wgl_device);
    close_handle(stream.peer);
    release(stream.context);
    release(stream.device);
    stream = {};
}

int32_t create(const NgbDescV1 &desc, const NgbShareV1 *share, ngb_stream *out) {
    system_api();
    if (!sys.device || !sys.factory || !current_gl()) return NGB_UNSUPPORTED;
    auto *cell = reserve();
    if (!cell) return NGB_BUSY;
    auto &stream = cell->state;
    stream.desc = desc;
    stream.stats = {sizeof(NgbStatsV1), NGB_ABI};
    stream.writer = !share;
    stream.gl_context = current_gl();
    int32_t result = NGB_UNSUPPORTED;
    if (gl_core(stream.gl) && (desc.backend == NGB_EXT ? ext_api(stream.gl, stream.ext) : wgl_api(stream.wgl))) {
        result = open_device(stream);
        if (!result) {
            for (U32 i = 0; i < desc.slot_count; ++i) {
                if (!open_slot(stream, i, share)) { result = NGB_UNSUPPORTED; break; }
            }
        }
    }
    if (result == NGB_OK) *out = stream.id;
    else destroy(stream);
    ReleaseSRWLockExclusive(&cell->lock);
    return result;
}

bool share_shape(const NgbShareV1 &offer, const NgbDescV1 &desc) {
    if (offer.target_pid != GetCurrentProcessId() || offer.target_process_created != process_time(GetCurrentProcess())
        || !offer.target_process_created || offer.backend != desc.backend || offer.generation != desc.generation
        || offer.adapter_luid != desc.adapter_luid || offer.slot_count != desc.slot_count || offer.plane_count != desc.plane_count)
        return false;
    U64 seen[NGB_MAX_SLOTS * (NGB_MAX_PLANES + 2)]{};
    U32 count = 0;
    for (U32 s = 0; s < NGB_MAX_SLOTS; ++s) {
        for (U32 p = 0; p < NGB_MAX_PLANES + 2; ++p) {
            U64 raw = p == NGB_MAX_PLANES ? offer.ready_fence[s] : p == NGB_MAX_PLANES + 1 ? offer.release_fence[s] : offer.tex[s][p];
            bool expected = s < desc.slot_count && (p < desc.plane_count || p >= NGB_MAX_PLANES);
            if (!expected && !raw) continue;
            if (!expected || !raw || (raw & 3) || raw == D3D_INVALID) return false;
            for (U32 i = 0; i < count; ++i) if (seen[i] == raw) return false;
            seen[count++] = raw;
        }
    }
    return true;
}

bool claim_offer(const NgbDescV1 &desc) {
    AcquireSRWLockExclusive(&pool_lock);
    bool fresh = imported_generation[desc.lane] < desc.generation;
    if (fresh) imported_generation[desc.lane] = desc.generation;
    ReleaseSRWLockExclusive(&pool_lock);
    return fresh;
}

void close_offer(const NgbShareV1 &offer) {
    for (U32 i = 0; i < offer.slot_count; ++i) {
        for (U32 p = 0; p < offer.plane_count; ++p) CloseHandle(reinterpret_cast<Handle>(offer.tex[i][p]));
        CloseHandle(reinterpret_cast<Handle>(offer.ready_fence[i]));
        CloseHandle(reinterpret_cast<Handle>(offer.release_fence[i]));
    }
}

bool send_handle(Handle peer, Handle original, U64 &remote) {
    Handle duplicate = nullptr;
    if (!DuplicateHandle(GetCurrentProcess(), original, peer, &duplicate, 0, 0, SAME_ACCESS)) return false;
    remote = reinterpret_cast<uintptr_t>(duplicate);
    return true;
}

void undo_duplicate(Handle peer, U64 raw) {
    if (!raw) return;
    // The failed offer has never been sent. No peer can have reused the numeric handle.
    Handle recovered = nullptr;
    DuplicateHandle(peer, reinterpret_cast<Handle>(raw), GetCurrentProcess(), &recovered, 0, 0, CLOSE_SOURCE | SAME_ACCESS);
    close_handle(recovered);
}

void view(const Stream &stream, const Slot &slot, U32 index, NgbViewV1 &out) {
    out = {sizeof(NgbViewV1), NGB_ABI, index, stream.desc.plane_count};
    out.cycle = slot.cycle;
    out.generation = stream.desc.generation;
    for (U32 p = 0; p < stream.desc.plane_count; ++p) out.gl_name[p] = slot.planes[p].name;
}

int32_t start_gl_fence(Stream &stream, Slot &slot, Phase phase) {
    slot.gl_fence = stream.gl.fence(SYNC_GPU_COMPLETE, 0);
    if (!slot.gl_fence) return fault(stream, -1);
    stream.gl.flush();
    slot.phase = phase;
    return NGB_OK;
}

int32_t collect_gl_fence(Stream &stream, Slot &slot) {
    if (!slot.gl_fence) return NGB_OK;
    U32 result = stream.gl.try_sync(slot.gl_fence, 0, 0);
    if (result == WAIT_FAILED) return fault(stream, GL_SYNC_ERROR);
    if (result != ALREADY_SIGNALED && result != CONDITION_SATISFIED) return NGB_PENDING;
    stream.gl.delete_sync(slot.gl_fence);
    slot.gl_fence = nullptr;
    return NGB_OK;
}

int32_t complete_read(Stream &stream, Slot &slot, bool ext) {
    if (ext) {
        if (!ext_barrier(stream, slot, false, true, slot.cycle)) return fault(stream, stream.stats.last_hresult);
    } else {
        Hr hr = d3d_unlock(slot, 0);
        if (hr >= 0) hr = signal(stream, slot.releasing, slot.cycle);
        if (hr < 0) return fault(stream, hr);
    }
    slot.phase = RELEASE_PENDING;
    return NGB_OK;
}

void publish_slot(Stream &stream, Slot &slot) {
    slot.published = slot.cycle;
    slot.phase = PUBLISHED;
    ++stream.stats.ready;
}

int32_t progress(Stream &stream, Slot &slot) {
    bool ext = stream.desc.backend == NGB_EXT;
    if (slot.phase == GL_WRITE || slot.phase == GL_READ) {
        int32_t status = collect_gl_fence(stream, slot);
        if (status != NGB_OK) return status;
        if (!ext && !wgl_unlock(stream, slot)) return fault(stream, -1);
        if (slot.phase == GL_READ) return complete_read(stream, slot, ext);
        // EXT reaches GL_WRITE only on cancellation or retirement.
        if (ext || !slot.publish || stream.retired) {
            slot.phase = FREE;
            return NGB_OK;
        }
        // Only WGL needs a private GL texture followed by a D3D copy.
        status = try_key(stream, slot, 0);
        if (status != NGB_OK) return status;
        copy(stream, slot);
        Hr hr = signal(stream, slot.ready, slot.cycle);
        if (hr < 0) return fault(stream, hr);
        slot.phase = COPY_WRITE;
    }
    if (slot.phase == COPY_WRITE) {
        U64 value = completed(slot.ready);
        if (value == D3D_INVALID) return fault(stream, -1);
        if (value < slot.cycle) return NGB_PENDING;
        Hr hr = d3d_unlock(slot, stream.retired ? 0 : 1);
        if (hr < 0) return fault(stream, hr);
        publish_slot(stream, slot);
    } else if (slot.phase == DISCARD_READ || (slot.phase == COPY_READ && stream.retired)) {
        U64 value = completed(slot.local_fence);
        if (value == D3D_INVALID) return fault(stream, -1);
        if (value < slot.cycle) return NGB_PENDING;
        return complete_read(stream, slot, false);
    } else if (slot.phase == RELEASE_PENDING) {
        U64 value = completed(slot.releasing);
        if (value == D3D_INVALID) return fault(stream, -1);
        if (value < slot.cycle) return NGB_PENDING;
        slot.phase = FREE;
    }
    return NGB_OK;
}

int32_t completion(Stream &stream, NgbCompletionV1 &out) {
    out = {sizeof(NgbCompletionV1), NGB_ABI, stream.desc.generation};
    out.flags = (stream.retired ? NGB_RETIRED : 0) | (stream.wgl_copy ? NGB_WGL_COPY : 0)
        | (stream.wgl_direct_registered ? NGB_WGL_DIRECT_REGISTERED : 0);
    out.last_hresult = stream.stats.last_hresult;
    out.sampled_qpc = counter();
    if (stream.lost) return NGB_DEVICE_LOST;
    for (U32 i = 0; i < stream.desc.slot_count; ++i) {
        auto &slot = stream.slots[i];
        out.ready[i] = stream.writer ? slot.published : completed(slot.ready);
        out.released[i] = completed(slot.releasing);
        if (out.ready[i] == D3D_INVALID || out.released[i] == D3D_INVALID) return fault(stream, -1);
    }
    return NGB_OK;
}
} // namespace

void *gl_proc(const char *name) {
    void *pointer = sys.lookup ? sys.lookup(name) : nullptr;
    auto address = reinterpret_cast<uintptr_t>(pointer);
    if (address > 3 && address != UINTPTR_MAX) return pointer;
    return sys.gl ? GetProcAddress(sys.gl, name) : nullptr;
}

Handle current_gl() { return sys.current ? sys.current() : nullptr; }
bool owner_context(const Stream &stream) { return stream.gl_context == current_gl(); }

bool has_word(const char *list, const char *word) {
    if (!list) return false;
    for (const char *start = list; *start;) {
        const char *a = start, *b = word;
        while (*a && *a == *b) { ++a; ++b; }
        if (!*b && (!*a || *a == ' ')) return true;
        while (*start && *start != ' ') ++start;
        while (*start == ' ') ++start;
    }
    return false;
}

bool gl_has(const Gl &gl, const char *name) {
    int count = 0;
    gl.get_int(0x821d, &count);
    for (int i = 0; i < count; ++i)
        if (has_word(reinterpret_cast<const char *>(gl.get_string_i(0x1f03, i)), name)) return true;
    return false;
}

bool gl_core(Gl &gl) {
#define PROC(field, symbol) gl.field = reinterpret_cast<decltype(gl.field)>(gl_proc(symbol)); if (!gl.field) return false
    PROC(get_string, "glGetString");
    PROC(get_string_i, "glGetStringi");
    PROC(get_int, "glGetIntegerv");
    PROC(error, "glGetError");
    PROC(textures, "glGenTextures");
    PROC(delete_textures, "glDeleteTextures");
    PROC(fence, "glFenceSync");
    PROC(try_sync, "glClientWaitSync");
    PROC(delete_sync, "glDeleteSync");
    PROC(flush, "glFlush");
#undef PROC
    gl.luid = reinterpret_cast<decltype(gl.luid)>(gl_proc("glGetUnsignedBytevEXT"));
    return gl.get_string(0x1f02) != nullptr;
}

Hr create_texture(Stream &stream, U32 plane, bool shared, void **out) {
    TextureDesc desc{stream.desc.width, stream.desc.height, 1, 1, stream.desc.format[plane] == NGB_RGBA8 ? DX_RGBA8 : DX_R32F,
        1, 0, 0, 0x28, 0, shared ? shared_flags(stream) : 0};
    Hr status = com<Hr (*)(void *, const TextureDesc *, const void *, void **)>(stream.device, CREATE_TEXTURE)(
        stream.device, &desc, nullptr, out);
    if (status < 0) stream.stats.last_hresult = status;
    return status;
}

uint32_t ngb_abi_version() { return NGB_ABI; }

int32_t ngb_clock(U64 *qpc, U64 *frequency) {
    int64_t ticks = 0, hz = 0;
    if (!qpc || !frequency) return NGB_BAD_ARGUMENT;
    if (!QueryPerformanceCounter(&ticks) || !QueryPerformanceFrequency(&hz) || hz <= 0) return NGB_DRIVER_ERROR;
    *qpc = ticks;
    *frequency = hz;
    return NGB_OK;
}

int32_t ngb_probe(NgbCapsV1 *caps) {
    if (!v1(caps)) return NGB_BAD_ABI;
    *caps = {sizeof(NgbCapsV1), NGB_ABI};
    U64 qpc;
    if (ngb_clock(&qpc, &caps->qpc_frequency) != NGB_OK) return NGB_DRIVER_ERROR;
    system_api();
    Gl gl{};
    if (!current_gl() || !gl_core(gl) || !sys.device) return NGB_UNSUPPORTED;
    U64 wanted = gl_adapter(gl);
    void *adapter = find_adapter(wanted, caps->adapter_luid);
    if (!adapter) return NGB_WRONG_ADAPTER;
    release(adapter);
    ExtApi ext{};
    WglApi wgl{};
    if (wanted && ext_api(gl, ext)) caps->backend_mask |= NGB_EXT;
    if (wgl_api(wgl)) caps->backend_mask |= NGB_WGL;
    if (caps->backend_mask) caps->format_mask = NGB_RGBA8 | NGB_R32F;
    return caps->backend_mask ? NGB_OK : NGB_UNSUPPORTED;
}

int32_t ngb_open_producer(const NgbDescV1 *desc, ngb_stream *out) {
    if (!v1(desc)) return NGB_BAD_ABI;
    if (!out || !descriptor(*desc)) return NGB_BAD_ARGUMENT;
    *out = 0;
    return create(*desc, nullptr, out);
}

int32_t ngb_export_to(ngb_stream id, U32 pid, U64 created, NgbShareV1 *out) {
    if (!v1(out)) return NGB_BAD_ABI;
    if (!pid || !created || pid == GetCurrentProcessId()) return NGB_BAD_ARGUMENT;
    Locked lock(id);
    if (!lock.stream) return lock.error;
    auto &s = *lock.stream;
    int32_t status = health(s);
    if (status < 0) return lock.result(status);
    if (!s.writer || s.peer) return lock.result(NGB_BAD_ARGUMENT);
    Handle peer = OpenProcess(PROCESS_SHARE, 0, pid);
    if (!peer || process_time(peer) != created || WaitForSingleObject(peer, 0) != WAIT_TIMEOUT) {
        close_handle(peer);
        return lock.result(NGB_PEER_GONE);
    }
    NgbShareV1 share{sizeof(NgbShareV1), NGB_ABI, pid, s.desc.backend, s.desc.generation,
        s.desc.adapter_luid, created, s.desc.slot_count, s.desc.plane_count};
    bool success = true;
    for (U32 i = 0; i < share.slot_count && success; ++i) {
        const auto &slot = s.slots[i];
        for (U32 p = 0; p < share.plane_count && success; ++p)
            success = send_handle(peer, slot.planes[p].shared, share.tex[i][p]);
        success = success && send_handle(peer, slot.shared_ready, share.ready_fence[i])
            && send_handle(peer, slot.shared_releasing, share.release_fence[i]);
    }
    if (!success) {
        for (U32 i = 0; i < share.slot_count; ++i) {
            for (U32 p = 0; p < share.plane_count; ++p) undo_duplicate(peer, share.tex[i][p]);
            undo_duplicate(peer, share.ready_fence[i]);
            undo_duplicate(peer, share.release_fence[i]);
        }
        close_handle(peer);
        return lock.result(NGB_PEER_GONE);
    }
    s.peer = peer;
    *out = share;
    return lock.result(NGB_OK);
}

int32_t ngb_open_consumer(const NgbDescV1 *desc, const NgbShareV1 *share, ngb_stream *out) {
    if (!v1(desc) || !v1(share)) return NGB_BAD_ABI;
    if (!out || !descriptor(*desc) || !share_shape(*share, *desc)) return NGB_BAD_ARGUMENT;
    *out = 0;
    if (!claim_offer(*desc)) return NGB_STALE;
    int32_t result = create(*desc, share, out);
    close_offer(*share);
    return result;
}

int32_t ngb_try_begin_write(ngb_stream id, U32 index, U64 cycle, NgbViewV1 *out) {
    return begin_write(id, index, cycle, out, nullptr);
}

int32_t begin_write(ngb_stream id, U32 index, U64 cycle, NgbViewV1 *out, const CopyArea *area) {
    if (!v1(out)) return NGB_BAD_ABI;
    Locked lock(id);
    if (!lock.stream) return lock.error;
    auto &s = *lock.stream;
    if (!s.writer || index >= s.desc.slot_count || !cycle || !owner_context(s)) return lock.result(NGB_BAD_ARGUMENT);
    if (area && !valid_area(s.desc, *area)) return lock.result(NGB_BAD_ARGUMENT);
    int32_t status = health(s);
    if (status < 0) return lock.result(status);
    auto &slot = s.slots[index];
    if (cycle <= slot.cycle) return lock.result(NGB_STALE);
    if (slot.phase != FREE && slot.phase != PUBLISHED) return lock.result(NGB_BUSY);
    if (slot.published) {
        U64 released = completed(slot.releasing);
        if (released == D3D_INVALID) return lock.result(fault(s, -1));
        if (released < slot.published) return lock.result(NGB_BUSY);
    }
    if (s.desc.backend == NGB_EXT) {
        if (slot.published && !ext_barrier(s, slot, false, false, slot.published))
            return lock.result(fault(s, s.stats.last_hresult));
    } else if (!wgl_lock(s, slot)) return lock.result(fault(s, -1));
    slot.cycle = cycle;
    slot.area = area ? *area : CopyArea{0, 0, s.desc.width, s.desc.height, s.desc.plane_count};
    slot.phase = WRITING;
    view(s, slot, index, *out);
    return lock.result(NGB_OK);
}

int32_t ngb_end_write(ngb_stream id, U32 index, U64 cycle, U32 publish) {
    Locked lock(id);
    if (!lock.stream) return lock.error;
    auto &s = *lock.stream;
    if (!s.writer || index >= s.desc.slot_count || publish > 1 || !owner_context(s)) return lock.result(NGB_BAD_ARGUMENT);
    auto &slot = s.slots[index];
    if (slot.phase != WRITING || slot.cycle != cycle) return lock.result(NGB_STALE);
    slot.publish = publish != 0;
    ++s.stats.submitted;
    if (s.desc.backend == NGB_EXT && publish && !s.retired) {
        if (!ext_barrier(s, slot, true, true, cycle)) return lock.result(fault(s, s.stats.last_hresult));
        publish_slot(s, slot);
        return lock.result(NGB_OK);
    }
    return lock.result(start_gl_fence(s, slot, GL_WRITE));
}

int32_t ngb_try_begin_read(ngb_stream id, U32 index, U64 cycle, NgbViewV1 *out) {
    return begin_read(id, index, cycle, out, false, nullptr);
}

int32_t begin_read(ngb_stream id, U32 index, U64 cycle, NgbViewV1 *out, bool announced, const CopyArea *area) {
    if (!v1(out)) return NGB_BAD_ABI;
    Locked lock(id);
    if (!lock.stream) return lock.error;
    auto &s = *lock.stream;
    if (s.writer || index >= s.desc.slot_count || !cycle || !owner_context(s)) return lock.result(NGB_BAD_ARGUMENT);
    if (area && !valid_area(s.desc, *area)) return lock.result(NGB_BAD_ARGUMENT);
    int32_t status = health(s);
    if (status < 0) return lock.result(status);
    auto &slot = s.slots[index];
    if (slot.phase == COPY_READ && slot.cycle == cycle) {
        U64 value = completed(slot.local_fence);
        if (value == D3D_INVALID) return lock.result(fault(s, -1));
        if (value < cycle) return lock.result(NGB_PENDING);
        if (!wgl_lock(s, slot)) return lock.result(fault(s, -1));
    } else {
        if (cycle <= slot.cycle) return lock.result(NGB_STALE);
        if (slot.phase != FREE) return lock.result(NGB_BUSY);
        // A speculative ABI probe cannot queue a wait for an unpublished
        // (possibly cancelled) cycle. A validated notice follows GL submission.
        if (!announced || s.desc.backend != NGB_EXT) {
            U64 ready = completed(slot.ready);
            if (ready == D3D_INVALID) return lock.result(fault(s, -1));
            if (ready != cycle) return lock.result(ready < cycle ? NGB_PENDING : NGB_STALE);
        }
        if (s.desc.backend == NGB_EXT) {
            if (!ext_barrier(s, slot, true, false, cycle))
                return lock.result(fault(s, s.stats.last_hresult));
        } else {
            status = try_key(s, slot, 1);
            if (status != NGB_OK) return lock.result(status);
            slot.area = area ? *area : CopyArea{0, 0, s.desc.width, s.desc.height, s.desc.plane_count};
            copy(s, slot);
            Hr hr = signal(s, slot.local_fence, cycle);
            if (hr < 0) return lock.result(fault(s, hr));
            slot.cycle = cycle;
            slot.phase = COPY_READ;
            return lock.result(NGB_PENDING);
        }
    }
    slot.cycle = cycle;
    slot.phase = READING;
    view(s, slot, index, *out);
    return lock.result(NGB_OK);
}

int32_t ngb_end_read(ngb_stream id, U32 index, U64 cycle) {
    Locked lock(id);
    if (!lock.stream) return lock.error;
    auto &s = *lock.stream;
    if (s.writer || index >= s.desc.slot_count || !owner_context(s)) return lock.result(NGB_BAD_ARGUMENT);
    auto &slot = s.slots[index];
    if (slot.phase != READING || slot.cycle != cycle) return lock.result(NGB_STALE);
    ++s.stats.consumed;
    if (s.desc.backend == NGB_EXT) return lock.result(complete_read(s, slot, true));
    return lock.result(start_gl_fence(s, slot, GL_READ));
}

int32_t ngb_ack_unread(ngb_stream id, U32 index, U64 cycle) {
    Locked lock(id);
    if (!lock.stream) return lock.error;
    auto &s = *lock.stream;
    if (s.writer || index >= s.desc.slot_count || !cycle) return lock.result(NGB_BAD_ARGUMENT);
    int32_t status = health(s);
    if (status < 0) return lock.result(status);
    auto &slot = s.slots[index];
    if (slot.phase == COPY_READ && slot.cycle == cycle) {
        // Keep the keyed mutex until progress() proves the private D3D copy finished.
        slot.phase = DISCARD_READ;
        return lock.result(NGB_OK);
    }
    if (cycle <= slot.cycle) return lock.result(NGB_STALE);
    if (slot.phase != FREE) return lock.result(NGB_BUSY);
    U64 ready = completed(slot.ready);
    if (ready == D3D_INVALID) return lock.result(fault(s, -1));
    if (ready != cycle) return lock.result(ready < cycle ? NGB_PENDING : NGB_STALE);
    if (s.desc.backend == NGB_WGL) {
        status = try_key(s, slot, 1);
        if (status != NGB_OK) return lock.result(status);
    }
    slot.cycle = cycle;
    return lock.result(complete_read(s, slot, false));
}

int32_t ngb_poll_device(ngb_stream id, NgbCompletionV1 *out) {
    if (!v1(out)) return NGB_BAD_ABI;
    Locked lock(id);
    if (!lock.stream) return lock.error;
    int32_t status = health(*lock.stream);
    int32_t observed = completion(*lock.stream, *out);
    return lock.result(status < 0 ? status : observed);
}

int32_t ngb_collect_gl(ngb_stream id, NgbCompletionV1 *out) {
    if (!v1(out)) return NGB_BAD_ABI;
    Locked lock(id);
    if (!lock.stream) return lock.error;
    auto &s = *lock.stream;
    if (!owner_context(s)) return lock.result(NGB_BAD_ARGUMENT);
    int32_t status = health(s), pending = NGB_OK;
    if (!s.lost) for (U32 i = 0; i < s.desc.slot_count; ++i) {
        int32_t result = progress(s, s.slots[i]);
        if (result < 0) return lock.result(result);
        if (result == NGB_PENDING) pending = result;
    }
    int32_t observed = completion(s, *out);
    return lock.result(status < 0 ? status : observed < 0 ? observed : pending);
}

int32_t ngb_stats(ngb_stream id, NgbStatsV1 *out) {
    if (!v1(out)) return NGB_BAD_ABI;
    Locked lock(id);
    if (!lock.stream) return lock.error;
    *out = lock.stream->stats;
    return NGB_OK;
}

int32_t ngb_retire(ngb_stream id) {
    Locked lock(id);
    if (!lock.stream) return lock.error;
    lock.stream->retired = true;
    return lock.result(NGB_OK);
}

int32_t ngb_close_gl(ngb_stream id) {
    Locked lock(id);
    if (!lock.stream) return lock.error;
    auto &s = *lock.stream;
    if (!owner_context(s)) return lock.result(NGB_BAD_ARGUMENT);
    s.retired = true;
    check_device(s);
    if (!s.lost) for (U32 i = 0; i < s.desc.slot_count; ++i) {
        auto &slot = s.slots[i];
        if (s.desc.backend == NGB_EXT && slot.phase == PUBLISHED && completed(slot.ready) < slot.published)
            return lock.result(NGB_PENDING);
        if (slot.phase == WRITING || slot.phase == READING) {
            slot.publish = false;
            int32_t status = start_gl_fence(s, slot, slot.phase == WRITING ? GL_WRITE : GL_READ);
            if (status < 0) return lock.result(status);
        }
        int32_t status = progress(s, slot);
        if (status != NGB_OK || slot.phase == RELEASE_PENDING) return lock.result(status != NGB_OK ? status : NGB_PENDING);
    }
    destroy(s);
    return NGB_OK;
}
