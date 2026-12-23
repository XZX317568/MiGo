#pragma once

#include "l2c_fcr_hook.h"
#include <cstdint>

struct alarm_t;

// Populated once by the atomically claimed installer before the DID hook goes
// live. These are plain function interfaces, not platform C++ closure objects.
struct SdpHookPlatform {
    bool (*modern)(tSDP_DI_RECORD*) = nullptr;
    tBTA_STATUS (*legacy)(tSDP_DI_RECORD*, uint32_t*) = nullptr;
    void (*init)() = nullptr;
    void (*free)() = nullptr;
    void (*cleanup)() = nullptr;
    alarm_t* (*alarmNew)(const char*) = nullptr;
    void (*alarmSet)(alarm_t*, uint64_t, void (*)(void*), void*) = nullptr;
    void (*alarmFree)(alarm_t*) = nullptr;
};

extern SdpHookPlatform sdpPlatform;
bool sdpHookInstalled();
bool sdpRewriteApplied();
bool sdpRewriteDesired();
void setSdpDesired(bool enabled);
void sdpSetChangeListener(void (*listener)());
bool fake_BTA_DmSetLocalDiRecordModern(tSDP_DI_RECORD* record);
tBTA_STATUS fake_BTA_DmSetLocalDiRecordLegacy(tSDP_DI_RECORD* record, uint32_t* handle);
void fake_sdp_init();
void fake_sdp_free();
void fake_alarm_cleanup();
