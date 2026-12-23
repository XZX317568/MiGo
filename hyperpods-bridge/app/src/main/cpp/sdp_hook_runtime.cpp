#include "sdp_hook_runtime.h"
#include "sdp_identity_state.h"
#include <android/log.h>
#include <cstddef>
#include <atomic>
#include <mutex>

static_assert(sizeof(tSDP_DI_RECORD) == 1210);
static_assert(offsetof(tSDP_DI_RECORD, client_executable_url) == 9);
static_assert(offsetof(tSDP_DI_RECORD, service_description) == 409);
static_assert(offsetof(tSDP_DI_RECORD, documentation_url) == 809);
static_assert(sizeof(uintptr_t) >= sizeof(uint64_t));

SdpHookPlatform sdpPlatform;

namespace {
std::atomic<void (*)()> changeListener(nullptr);
void changed() {
    if (auto listener = changeListener.load(std::memory_order_acquire)) listener();
}
struct Runtime {
    SdpIdentityState state;
    // This lock protects alarm ownership and set-vs-detach, never hook setup or
    // dlopen. Callback cancellation/free must run after releasing this lock.
    std::mutex dispatchMutex;
    alarm_t* alarm = nullptr;
    bool stopped = false;
};

Runtime& runtime() {
    static Runtime value;
    return value;
}

void runPublication(void* cookie);

void schedule(uint64_t ticket) {
    if (!ticket) return;
    auto& rt = runtime();
    std::lock_guard lock(rt.dispatchMutex);
    if (!rt.stopped && rt.alarm && rt.state.pending(ticket)) {
        sdpPlatform.alarmSet(rt.alarm, 0, runPublication,
                            reinterpret_cast<void*>(static_cast<uintptr_t>(ticket)));
    }
}

// Called only by natural primary registration on the live Bluetooth stack.
bool prepare(tSDP_DI_RECORD* record, SdpIdentityState::Attempt& attempt) {
    if (!record || !record->primary_record) return false;
    auto& rt = runtime();
    std::lock_guard lock(rt.dispatchMutex);
    if (rt.stopped || !sdpPlatform.alarmNew || !sdpPlatform.alarmSet || !sdpPlatform.alarmFree) {
        return false;
    }
    if (!rt.alarm) rt.alarm = sdpPlatform.alarmNew("hyperpods.vendor_identity");
    if (!rt.alarm) return false;
    rt.state.activate();
    return rt.state.preparePrimary(*record, attempt);
}

void finish(const SdpIdentityState::Attempt& attempt, bool success) {
    schedule(runtime().state.complete(attempt, success));
    __android_log_print(ANDROID_LOG_INFO, "HyperPodsHook",
                       "SDP publication stack=%llu revision=%llu rewrite=%d success=%d currentApplied=%d",
                       static_cast<unsigned long long>(attempt.stack),
                       static_cast<unsigned long long>(attempt.revision),
                       attempt.rewrite, success, runtime().state.applied());
    changed();
}

void runPublication(void* cookie) {
    SdpIdentityState::Attempt attempt;
    if (!runtime().state.take(static_cast<uint64_t>(reinterpret_cast<uintptr_t>(cookie)), attempt)) return;
    bool success = false;
    if (const auto modern = loadHookOriginal(&sdpPlatform.modern)) {
        success = modern(&attempt.record);
    } else if (const auto legacy = loadHookOriginal(&sdpPlatform.legacy)) {
        uint32_t handle = 0;
        success = legacy(&attempt.record, &handle) == BTA_SUCCESS;
    }
    finish(attempt, success);
}

void detach() {
    auto& rt = runtime();
    alarm_t* detached;
    {
        std::lock_guard lock(rt.dispatchMutex);
        rt.stopped = true;
        rt.state.reset();
        detached = rt.alarm;
        rt.alarm = nullptr;
    }
    // alarm_free cancels a queued closure and waits for an executing callback.
    // That callback can finish/state-check/schedule, so no lock is held here.
    if (detached) sdpPlatform.alarmFree(detached);
    changed();
}
} // namespace

bool sdpHookInstalled() {
    return loadHookOriginal(&sdpPlatform.modern) || loadHookOriginal(&sdpPlatform.legacy);
}
bool sdpRewriteApplied() { return runtime().state.applied(); }
bool sdpRewriteDesired() { return runtime().state.desired(); }
void setSdpDesired(bool enabled) {
    schedule(runtime().state.setDesired(enabled));
    changed();
}
void sdpSetChangeListener(void (*listener)()) {
    changeListener.store(listener, std::memory_order_release);
}

bool fake_BTA_DmSetLocalDiRecordModern(tSDP_DI_RECORD* record) {
    const auto original = loadHookOriginal(&sdpPlatform.modern);
    if (!original) return false;
    SdpIdentityState::Attempt attempt;
    const bool tracked = prepare(record, attempt);
    const bool result = original(tracked ? &attempt.record : record);
    if (tracked) finish(attempt, result);
    return result;
}

tBTA_STATUS fake_BTA_DmSetLocalDiRecordLegacy(tSDP_DI_RECORD* record, uint32_t* handle) {
    const auto original = loadHookOriginal(&sdpPlatform.legacy);
    if (!original) return BTA_FAILURE;
    SdpIdentityState::Attempt attempt;
    const bool tracked = prepare(record, attempt);
    const tBTA_STATUS result = original(tracked ? &attempt.record : record, handle);
    if (tracked) finish(attempt, result == BTA_SUCCESS);
    return result;
}

void fake_sdp_init() {
    const auto original = loadHookOriginal(&sdpPlatform.init);
    detach();
    if (original) original();
    auto& rt = runtime();
    std::lock_guard lock(rt.dispatchMutex);
    rt.stopped = false;
}

void fake_sdp_free() {
    const auto original = loadHookOriginal(&sdpPlatform.free);
    detach();
    if (original) original();
}

void fake_alarm_cleanup() {
    const auto original = loadHookOriginal(&sdpPlatform.cleanup);
    detach();
    if (original) original();
}
