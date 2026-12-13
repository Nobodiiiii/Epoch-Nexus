#include "win_abi.h"

namespace {
bool probe_shared_registration(Stream &stream, Slot &slot) {
    for (U32 i = 0; i < stream.desc.plane_count; ++i) {
        auto &plane = slot.planes[i];
        stream.gl.textures(1, &plane.name);
        plane.wgl = stream.wgl.attach(stream.wgl_device, plane.texture, plane.name, GL_TEXTURE_2D_ID, stream.writer ? 1 : 0);
        bool registered = plane.wgl != nullptr;
        if (registered && !stream.wgl.detach(stream.wgl_device, plane.wgl)) return false;
        stream.gl.delete_textures(1, &plane.name);
        plane.wgl = nullptr;
        plane.name = 0;
        if (!registered) return true;
    }
    stream.wgl_direct_registered = true;
    return true;
}
}

bool wgl_api(WglApi &wgl) {
    auto dc = reinterpret_cast<Handle (*)()>(gl_proc("wglGetCurrentDC"));
    auto extensions = reinterpret_cast<const char *(*)(Handle)>(gl_proc("wglGetExtensionsStringARB"));
    if (!dc || !extensions || !has_word(extensions(dc()), "WGL_NV_DX_interop2")) return false;
#define PROC(field, symbol) wgl.field = reinterpret_cast<decltype(wgl.field)>(gl_proc(symbol)); if (!wgl.field) return false
    PROC(open, "wglDXOpenDeviceNV");
    PROC(close, "wglDXCloseDeviceNV");
    PROC(attach, "wglDXRegisterObjectNV");
    PROC(detach, "wglDXUnregisterObjectNV");
    PROC(lock, "wglDXLockObjectsNV");
    PROC(unlock, "wglDXUnlockObjectsNV");
#undef PROC
    return true;
}

bool wgl_import(Stream &stream, Slot &slot) {
    if (!stream.wgl_device) {
        stream.wgl_device = stream.wgl.open(stream.device);
        if (!stream.wgl_device || !probe_shared_registration(stream, slot)) return false;
    }
    for (U32 i = 0; i < stream.desc.plane_count; ++i) {
        auto &plane = slot.planes[i];
        // Only privately owned textures are locked by WGL. The peer's GPU never
        // participates in this lock. The keyed NT texture is the copy boundary.
        if (create_texture(stream, i, false, &plane.local) < 0) return false;
        stream.gl.textures(1, &plane.name);
        plane.wgl = stream.wgl.attach(stream.wgl_device, plane.local, plane.name, GL_TEXTURE_2D_ID, stream.writer ? 1 : 0);
        if (!plane.wgl) return false;
    }
    stream.wgl_copy = true;
    return true;
}

void wgl_close(Stream &stream, Slot &slot) {
    for (U32 i = 0; i < stream.desc.plane_count; ++i) {
        auto &plane = slot.planes[i];
        if (plane.wgl) stream.wgl.detach(stream.wgl_device, plane.wgl);
        if (plane.name) stream.gl.delete_textures(1, &plane.name);
        release(plane.local);
    }
}

bool wgl_lock(Stream &stream, Slot &slot) {
    Handle planes[NGB_MAX_PLANES]{};
    for (U32 i = 0; i < stream.desc.plane_count; ++i) planes[i] = slot.planes[i].wgl;
    slot.gl_locked = stream.wgl.lock(stream.wgl_device, stream.desc.plane_count, planes) != 0;
    return slot.gl_locked;
}

bool wgl_unlock(Stream &stream, Slot &slot) {
    if (!slot.gl_locked) return true;
    Handle planes[NGB_MAX_PLANES]{};
    for (U32 i = 0; i < stream.desc.plane_count; ++i) planes[i] = slot.planes[i].wgl;
    if (!stream.wgl.unlock(stream.wgl_device, stream.desc.plane_count, planes)) return false;
    slot.gl_locked = false;
    return true;
}
