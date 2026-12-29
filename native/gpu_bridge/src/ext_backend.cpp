#include "win_abi.h"

namespace {
constexpr U32 DEDICATED = 0x9581, D3D11_IMAGE = 0x958b, D3D12_FENCE = 0x9594;
constexpr U32 FENCE_VALUE = 0x9595, GENERAL = 0x958d;
}

bool ext_api(const Gl &gl, ExtApi &ext) {
    if (!gl.luid || !gl_has(gl, "GL_EXT_memory_object_win32") || !gl_has(gl, "GL_EXT_semaphore_win32")) return false;
#define PROC(field, symbol) ext.field = reinterpret_cast<decltype(ext.field)>(gl_proc(symbol)); if (!ext.field) return false
    PROC(create_memory, "glCreateMemoryObjectsEXT");
    PROC(delete_memory, "glDeleteMemoryObjectsEXT");
    PROC(memory_parameter, "glMemoryObjectParameterivEXT");
    PROC(import_memory, "glImportMemoryWin32HandleEXT");
    PROC(storage, "glTextureStorageMem2DEXT");
    PROC(make_textures, "glCreateTextures");
    PROC(make_semaphores, "glGenSemaphoresEXT");
    PROC(delete_semaphores, "glDeleteSemaphoresEXT");
    PROC(import_semaphore, "glImportSemaphoreWin32HandleEXT");
    PROC(value, "glSemaphoreParameterui64vEXT");
    PROC(wait, "glWaitSemaphoreEXT");
    PROC(signal, "glSignalSemaphoreEXT");
#undef PROC
    return true;
}

bool ext_import(Stream &stream, Slot &slot, const NgbShareV1 *share, U32 index) {
    const auto &ext = stream.ext;
    for (U32 i = 0; i < stream.desc.plane_count; ++i) {
        auto &plane = slot.planes[i];
        Handle handle = share ? reinterpret_cast<Handle>(share->tex[index][i]) : plane.shared;
        int dedicated = 1;
        ext.create_memory(1, &plane.memory);
        ext.memory_parameter(plane.memory, DEDICATED, &dedicated);
        ext.import_memory(plane.memory, 0, D3D11_IMAGE, handle);
        if (stream.gl.error() != 0) return false;
        ext.make_textures(GL_TEXTURE_2D_ID, 1, &plane.name);
        U32 format = stream.desc.format[i] == NGB_RGBA8 ? GL_RGBA8_ID : GL_R32F_ID;
        ext.storage(plane.name, 1, format, stream.desc.width, stream.desc.height, plane.memory, 0);
        if (stream.gl.error() != 0) return false;
    }
    ext.make_semaphores(1, &slot.semaphore_ready);
    ext.make_semaphores(1, &slot.semaphore_release);
    auto ready = share ? reinterpret_cast<Handle>(share->ready_fence[index]) : slot.shared_ready;
    auto released = share ? reinterpret_cast<Handle>(share->release_fence[index]) : slot.shared_releasing;
    ext.import_semaphore(slot.semaphore_ready, D3D12_FENCE, ready);
    ext.import_semaphore(slot.semaphore_release, D3D12_FENCE, released);
    return stream.gl.error() == 0;
}

void ext_close(Stream &stream, Slot &slot) {
    const auto &ext = stream.ext;
    for (U32 i = 0; i < stream.desc.plane_count; ++i) {
        auto &plane = slot.planes[i];
        if (plane.name) stream.gl.delete_textures(1, &plane.name);
        if (plane.memory) ext.delete_memory(1, &plane.memory);
    }
    if (slot.semaphore_ready) ext.delete_semaphores(1, &slot.semaphore_ready);
    if (slot.semaphore_release) ext.delete_semaphores(1, &slot.semaphore_release);
}

bool ext_barrier(Stream &stream, Slot &slot, bool ready_fence, bool signal, U64 value) {
    U32 names[NGB_MAX_PLANES]{}, layouts[NGB_MAX_PLANES]{};
    for (U32 i = 0; i < stream.desc.plane_count; ++i) {
        names[i] = slot.planes[i].name;
        layouts[i] = GENERAL;
    }
    U32 semaphore = ready_fence ? slot.semaphore_ready : slot.semaphore_release;
    stream.ext.value(semaphore, FENCE_VALUE, &value);
    (signal ? stream.ext.signal : stream.ext.wait)(semaphore, 0, nullptr, stream.desc.plane_count, names, layouts);
    // A notice may wake the peer immediately after this returns.
    if (signal) stream.gl.flush();
    U32 error = stream.gl.error();
    if (error) stream.stats.last_hresult = static_cast<Hr>(0x80040000 | error);
    return error == 0;
}
