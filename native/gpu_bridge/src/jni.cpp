#include "win_abi.h"
#include <jni.h>

extern "C" void *memcpy(void *, const void *, size_t);

namespace {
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
        case 6: return output<NgbViewV1>(env, out, [&](NgbViewV1 *v) { return ngb_try_begin_write(stream, slot, cycle, v); });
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
