#include "sdp_hook_runtime.h"
#include <jni.h>
#include <mutex>

namespace {
std::mutex listenerMutex;
JavaVM* listenerVm = nullptr;
jobject listenerObject = nullptr;
jmethodID listenerRun = nullptr;

// The Runnable only posts to the host main Handler. Provider I/O and capability
// delivery do not execute on the Bluetooth stack callback thread.
void notifyJava() {
    JavaVM* vm;
    {
        std::lock_guard lock(listenerMutex);
        vm = listenerVm;
    }
    if (!vm) return;
    JNIEnv* env = nullptr;
    const jint status = vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    bool attached = false;
    if (status == JNI_EDETACHED) {
        if (vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
        attached = true;
    } else if (status != JNI_OK) return;
    jobject listener;
    jmethodID run;
    {
        std::lock_guard lock(listenerMutex);
        listener = listenerObject ? env->NewLocalRef(listenerObject) : nullptr;
        run = listenerRun;
    }
    if (listener && run) env->CallVoidMethod(listener, run);
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (listener) env->DeleteLocalRef(listener);
    if (attached) vm->DetachCurrentThread();
}
}

extern "C" JNIEXPORT void JNICALL
Java_me_hyperpods_bridge_xposed_NativeBridge_setSdpStateListener(JNIEnv* env, jobject, jobject listener) {
    if (!listener) return;
    JavaVM* vm = nullptr;
    if (env->GetJavaVM(&vm) != JNI_OK) return;
    jclass type = env->GetObjectClass(listener);
    jmethodID run = type ? env->GetMethodID(type, "run", "()V") : nullptr;
    if (type) env->DeleteLocalRef(type);
    if (!run || env->ExceptionCheck()) { env->ExceptionClear(); return; }
    jobject retained = env->NewGlobalRef(listener);
    if (!retained) { if (env->ExceptionCheck()) env->ExceptionClear(); return; }
    {
        std::lock_guard lock(listenerMutex);
        if (listenerObject) env->DeleteGlobalRef(listenerObject);
        listenerVm = vm;
        listenerObject = retained;
        listenerRun = run;
    }
    sdpSetChangeListener(notifyJava);
    notifyJava();
}
