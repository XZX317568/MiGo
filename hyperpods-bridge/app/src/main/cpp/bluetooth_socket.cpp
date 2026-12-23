#include <jni.h>
#include <pthread.h>
#include <array>
#include <string>

template<size_t N>
constexpr auto encryptString(const char (&str)[N], char key) {
    std::array<char, N> encrypted{};
    for (size_t i = 0; i < N; i++) {
        encrypted[i] = str[i] ^ key;
    }
    return encrypted;
}

template<size_t N>
static std::string decryptString(const std::array<char, N>& encrypted, char key) {
    std::string result(N - 1, '\0');
    for (size_t i = 0; i < N - 1; i++) {
        result[i] = encrypted[i] ^ key;
    }
    return result;
}

#define ENC(str) encryptString(str, 0x47)
#define DEC(arr) decryptString(arr, 0x47).c_str()

__attribute__((visibility("default")))
JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void* reserved) {
    if (vm == nullptr) return JNI_ERR;

    auto fn = [](void* input) -> void* {
        auto* threadVm = static_cast<JavaVM*>(input);
        JNIEnv* env = nullptr;
        if (threadVm->AttachCurrentThread(&env, nullptr) != JNI_OK || env == nullptr) return nullptr;
        bool initialized = false;
        const bool frame = env->PushLocalFrame(8) == JNI_OK;
        if (frame) try {
        constexpr auto c1 = ENC("dalvik/system/VMRuntime");
        constexpr auto c2 = ENC("getRuntime");
        constexpr auto c3 = ENC("()Ldalvik/system/VMRuntime;");
        constexpr auto c4 = ENC("setHiddenApiExemptions");
        constexpr auto c5 = ENC("([Ljava/lang/String;)V");
        constexpr auto c6 = ENC("java/lang/String");
        constexpr auto c7 = ENC("Landroid/bluetooth/BluetoothSocket;");
        constexpr auto c8 = ENC("Landroid/bluetooth/BluetoothDevice;");

        initialized = [&]() {
            jclass runtimeClass = env->FindClass(DEC(c1));
            if (env->ExceptionCheck() || runtimeClass == nullptr) return false;
            jmethodID getRuntime = env->GetStaticMethodID(runtimeClass, DEC(c2), DEC(c3));
            if (env->ExceptionCheck() || getRuntime == nullptr) return false;
            jmethodID setExemptions = env->GetMethodID(runtimeClass, DEC(c4), DEC(c5));
            if (env->ExceptionCheck() || setExemptions == nullptr) return false;
            jobject runtime = env->CallStaticObjectMethod(runtimeClass, getRuntime);
            if (env->ExceptionCheck() || runtime == nullptr) return false;
            jclass stringClass = env->FindClass(DEC(c6));
            if (env->ExceptionCheck() || stringClass == nullptr) return false;
            jobjectArray prefixes = env->NewObjectArray(2, stringClass, nullptr);
            if (env->ExceptionCheck() || prefixes == nullptr) return false;
            jstring socketPrefix = env->NewStringUTF(DEC(c7));
            if (env->ExceptionCheck() || socketPrefix == nullptr) return false;
            jstring devicePrefix = env->NewStringUTF(DEC(c8));
            if (env->ExceptionCheck() || devicePrefix == nullptr) return false;
            env->SetObjectArrayElement(prefixes, 0, socketPrefix);
            if (env->ExceptionCheck()) return false;
            env->SetObjectArrayElement(prefixes, 1, devicePrefix);
            if (env->ExceptionCheck()) return false;
            env->CallVoidMethod(runtime, setExemptions, prefixes);
            return !env->ExceptionCheck();
        }();
        } catch (...) { initialized = false; }
        if (env->ExceptionCheck()) env->ExceptionClear();
        if (frame) env->PopLocalFrame(nullptr);
        if (threadVm->DetachCurrentThread() != JNI_OK) initialized = false;
        return initialized ? reinterpret_cast<void*>(JNI_VERSION_1_6) : nullptr;
    };

    pthread_t t{};
    if (pthread_create(&t, nullptr, fn, vm) != 0) return JNI_ERR;
    void* result = nullptr;
    if (pthread_join(t, &result) != 0) return JNI_ERR;
    return result == reinterpret_cast<void*>(JNI_VERSION_1_6) ? JNI_VERSION_1_6 : JNI_ERR;
}
