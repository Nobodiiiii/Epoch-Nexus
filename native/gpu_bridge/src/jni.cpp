#include "win_abi.h"
#include <jni.h>

int32_t ngb_show_current();
int32_t ngb_dispatch_window(bool start);
int32_t ngb_borderless_current(bool enabled, const int32_t *bounds);
int32_t ngb_window_style(U32 *out);
int32_t ngb_window_popup(bool enabled);
int64_t ngb_sync_open(bool terrain);
int64_t ngb_terrain(U64 id, U32 op, int32_t x, int32_t z, U64 value, void *data, size_t capacity);
int32_t ngb_sync_export(U64 id, U32 pid, U64 created, void *out_bytes);
int64_t ngb_sync_import(const void *in_bytes);
int64_t ngb_sync_write(U64 id, U32 channel, U32 length, const void *payload);
int64_t ngb_sync_read(U64 id, U32 channel, U64 last_seq, void *out_bytes, size_t capacity);
int32_t ngb_sync_wait(U64 id, U32 timeout_ms);
int32_t ngb_sync_inflight(U64 id, U32 write, U64 sample_id, U64 epoch, void *out_bytes);
int32_t ngb_sync_close(U64 id);
int64_t ngb_methods_open(void *out);
int64_t ngb_methods_join(U32 pid, U64 started, const void *in);
int64_t ngb_methods_transfer(U64 id, bool writing, void *buffer, U32 capacity);

extern "C" void *memcpy(void *, const void *, size_t);

extern "C" {
__declspec(dllimport) Bool OpenProcessToken(Handle, U32, Handle *);
__declspec(dllimport) Bool GetTokenInformation(Handle, U32, void *, U32, U32 *);
__declspec(dllimport) Bool EqualSid(void *, void *);
}

namespace {
// TOKEN_USER has an embedded SID whose Windows maximum size is 68 bytes.
struct TokenUser { void *sid; U32 attributes; unsigned char storage[72]; };

bool user_of(Handle process, TokenUser &user) {
    constexpr U32 TOKEN_QUERY = 8, TOKEN_USER = 1;
    Handle token{};
    if (!OpenProcessToken(process, TOKEN_QUERY, &token)) return false;
    U32 used{};
    bool ok = GetTokenInformation(token, TOKEN_USER, &user, sizeof(user), &used) && user.sid;
    close_handle(token);
    return ok;
}

// Boolean only. Do not return any account details or retain handles outside the call.
bool same_user_process(U32 pid, U64 started) {
    Handle peer = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION | SYNCHRONIZE, 0, pid);
    if (!peer) return false;
    U64 created = process_time(peer);
    TokenUser local{}, remote{};
    bool match = created && created / 10000 == started + 11644473600000ULL
        && user_of(GetCurrentProcess(), local) && user_of(peer, remote)
        && EqualSid(local.sid, remote.sid) && WaitForSingleObject(peer, 0) == WAIT_TIMEOUT;
    close_handle(peer);
    return match;
}

void *direct(JNIEnv *env, jobject buffer, size_t bytes) {
    return buffer && env->GetDirectBufferCapacity(buffer) >= static_cast<jlong>(bytes)
        ? env->GetDirectBufferAddress(buffer) : nullptr;
}

template<class T> bool input(JNIEnv *env, jobject buffer, T &value) {
    auto *address = direct(env, buffer, sizeof(T));
    if (!address) return false;
    memcpy(&value, address, sizeof(T));
    return true;
}

template<class T, class Call> jlong output(JNIEnv *env, jobject buffer, Call call) {
    auto *address = direct(env, buffer, sizeof(T));
    if (!address) return NGB_BAD_ARGUMENT;
    T value{};
    memcpy(&value, address, sizeof(T));
    if (value.size != sizeof(T) || value.abi != NGB_ABI) return NGB_BAD_ABI;
    int32_t result = call(&value);
    memcpy(address, &value, sizeof(T));
    return result;
}

jlong JNICALL invoke(JNIEnv *env, jclass, jint operation, jlong stream, jlong a, jlong b, jobject in, jobject out) {
    U32 slot = static_cast<U32>(a);
    U64 cycle = static_cast<U64>(b);
    switch (operation) {
        case 0: return ngb_abi_version();
        case 1: {
            U64 values[2]{};
            auto *target = direct(env, out, sizeof(values));
            if (!target) return NGB_BAD_ARGUMENT;
            int32_t status = ngb_clock(&values[0], &values[1]);
            if (status == NGB_OK) memcpy(target, values, sizeof(values));
            return status;
        }
        case 2: return output<NgbCapsV1>(env, out, ngb_probe);
        case 3:
        case 5: {
            NgbDescV1 desc{};
            ngb_stream opened = 0;
            if (!input(env, in, desc)) return NGB_BAD_ARGUMENT;
            int32_t status;
            if (operation == 3) status = ngb_open_producer(&desc, &opened);
            else {
                NgbShareV1 share{};
                if (!input(env, out, share)) return NGB_BAD_ARGUMENT;
                status = ngb_open_consumer(&desc, &share, &opened);
            }
            return status == NGB_OK ? static_cast<jlong>(opened) : status;
        }
        case 4: return output<NgbShareV1>(env, out, [&](NgbShareV1 *v) { return ngb_export_to(stream, slot, cycle, v); });
        case 6:
        case 33: {
            CopyArea area{};
            if (in && !input(env, in, area)) return NGB_BAD_ARGUMENT;
            return output<NgbViewV1>(env, out, [&](NgbViewV1 *v) {
                return operation == 6 ? begin_write(stream, slot, cycle, v, in ? &area : nullptr)
                                       : begin_read(stream, slot, cycle, v, true, in ? &area : nullptr);
            });
        }
        case 7: return ngb_end_write(stream, slot, cycle, 1);
        case 8: return ngb_end_write(stream, slot, cycle, 0);
        case 9: return output<NgbViewV1>(env, out, [&](NgbViewV1 *v) { return ngb_try_begin_read(stream, slot, cycle, v); });
        case 10: return ngb_end_read(stream, slot, cycle);
        case 11: return ngb_ack_unread(stream, slot, cycle);
        case 12: return output<NgbCompletionV1>(env, out, [&](NgbCompletionV1 *v) { return ngb_poll_device(stream, v); });
        case 13: return output<NgbCompletionV1>(env, out, [&](NgbCompletionV1 *v) { return ngb_collect_gl(stream, v); });
        case 14: return output<NgbStatsV1>(env, out, [&](NgbStatsV1 *v) { return ngb_stats(stream, v); });
        case 15: return ngb_retire(stream);
        case 16: return ngb_close_gl(stream);
        case 17: {
            U64 values[2]{GetCurrentProcessId(), process_time(GetCurrentProcess())};
            auto *target = direct(env, out, sizeof(values));
            if (!target) return NGB_BAD_ARGUMENT;
            if (!values[1]) return NGB_DRIVER_ERROR;
            memcpy(target, values, sizeof(values));
            return NGB_OK;
        }
        case 18: return output<NgbWindowV1>(env, out, ngb_window_info);
        case 19: return ngb_window_transfer(static_cast<U64>(stream), slot, static_cast<U32>(b));
        case 20: return ngb_window_key(slot);
        case 21: return a > 0 && b > 0 && same_user_process(slot, cycle);
        case 22: return ngb_show_current();
        case 23: {
            int32_t bounds[4]{};
            void *address = direct(env, in, sizeof(bounds));
            if (!address || (a != 0 && a != 1)) return NGB_BAD_ARGUMENT;
            memcpy(bounds, address, sizeof(bounds));
            return ngb_borderless_current(a != 0, bounds);
        }
        case 24: return ngb_dispatch_window(a != 0);
        case 25: return ngb_sync_open(false);
        case 26: {
            void *target = direct(env, out, 64);
            if (!target) return NGB_BAD_ARGUMENT;
            return ngb_sync_export(static_cast<U64>(stream), slot, cycle, target);
        }
        case 27: {
            void *src = direct(env, in, 64);
            if (!src) return NGB_BAD_ARGUMENT;
            return ngb_sync_import(src);
        }
        case 28: {
            U32 len = static_cast<U32>(b);
            void *src = direct(env, in, len);
            if (!src) return NGB_BAD_ARGUMENT;
            return ngb_sync_write(static_cast<U64>(stream), slot, len, src);
        }
        case 29: {
            if (!out) return NGB_BAD_ARGUMENT;
            jlong cap = env->GetDirectBufferCapacity(out);
            void *target = cap >= 4 ? env->GetDirectBufferAddress(out) : nullptr;
            if (!target) return NGB_BAD_ARGUMENT;
            return ngb_sync_read(static_cast<U64>(stream), slot, cycle, target, static_cast<size_t>(cap));
        }
        case 30: return ngb_sync_wait(static_cast<U64>(stream), slot);
        case 31: {
            U32 write = static_cast<U32>(a >> 63) & 1;
            if (write) {
                U64 sample = static_cast<U64>(a & 0x7fffffffffffffffULL);
                return ngb_sync_inflight(static_cast<U64>(stream), 1, sample, cycle, nullptr);
            }
            void *target = direct(env, out, 16);
            if (!target) return NGB_BAD_ARGUMENT;
            return ngb_sync_inflight(static_cast<U64>(stream), 0, 0, 0, target);
        }
        case 32: return ngb_sync_close(static_cast<U64>(stream));
        case 34: return ngb_sync_open(true);
        case 35: case 36: case 37: case 38: case 39:
        case 40: case 41: case 42: case 43: {
            U32 op = static_cast<U32>(operation - 35);
            jobject buffer = op == 1 ? in : op == 5 ? out : nullptr;
            jlong cap = buffer ? env->GetDirectBufferCapacity(buffer) : 0;
            if (cap < 0) return NGB_BAD_ARGUMENT;
            void *data = cap ? env->GetDirectBufferAddress(buffer) : nullptr;
            return ngb_terrain(static_cast<U64>(stream), op, static_cast<int32_t>(a >> 32),
                static_cast<int32_t>(slot), cycle, data, static_cast<size_t>(cap));
        }
        case 44: case 45: {
            auto *offer = direct(env, operation == 44 ? out : in, 56);
            if (!offer) return NGB_BAD_ARGUMENT;
            return operation == 44 ? ngb_methods_open(offer) : ngb_methods_join(slot, cycle, offer);
        }
        case 46: case 47: {
            auto *data = direct(env, operation == 46 ? in : out, slot);
            if (!data) return NGB_BAD_ARGUMENT;
            return ngb_methods_transfer(stream, operation == 46, data, slot);
        }
        case 48: return ngb_methods_transfer(stream, false, nullptr, 0);
        case 49: {
            U32 styles[2]{};
            auto *target = direct(env, out, sizeof(styles));
            if (!target) return NGB_BAD_ARGUMENT;
            int32_t result = ngb_window_style(styles);
            if (result == NGB_OK) memcpy(target, styles, sizeof(styles));
            return result;
        }
        case 50: return a == 0 || a == 1 ? ngb_window_popup(a != 0) : NGB_BAD_ARGUMENT;
        default: return NGB_BAD_ARGUMENT;
    }
}
}

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *) {
    void *context = nullptr;
    if (vm->GetEnv(&context, JNI_VERSION_1_8) != JNI_OK) return JNI_ERR;
    auto *env = static_cast<JNIEnv *>(context);
    auto bridge = env->FindClass("com/nobodiiiii/nexus/gpu/NativeGpuBridge");
    if (!bridge) return JNI_ERR;
    JNINativeMethod methods[] = {{const_cast<char *>("invoke"),
        const_cast<char *>("(IJJJLjava/nio/ByteBuffer;Ljava/nio/ByteBuffer;)J"), reinterpret_cast<void *>(invoke)}};
    jint status = env->RegisterNatives(bridge, methods, 1);
    env->DeleteLocalRef(bridge);
    return status == JNI_OK ? JNI_VERSION_1_8 : JNI_ERR;
}
