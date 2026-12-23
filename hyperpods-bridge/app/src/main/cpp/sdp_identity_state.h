#pragma once

#include "l2c_fcr_hook.h"
#include <cstdint>
#include <mutex>

// State only. The caller dispatches tickets on the Bluetooth main loop; no stack
// or alarm API is called with this lock held. Every record is a full value copy.
class SdpIdentityState {
public:
    struct Attempt {
        tSDP_DI_RECORD record{};
        uint64_t revision = 0;
        uint64_t stack = 0;
        bool rewrite = false;
    };

    uint64_t setDesired(bool enabled);
    void activate();
    void reset();
    bool preparePrimary(const tSDP_DI_RECORD& original, Attempt& attempt);
    bool take(uint64_t ticket, Attempt& attempt);
    uint64_t complete(const Attempt& attempt, bool success);
    bool pending(uint64_t ticket) const;
    bool applied() const;
    bool desired() const;

private:
    Attempt attemptLocked() const;
    uint64_t queueLocked();
    mutable std::mutex mutex_;
    bool desired_ = false;
    bool live_ = false;
    bool hasPrimary_ = false;
    uint64_t stack_ = 1;
    uint64_t revision_ = 1;
    uint64_t pending_ = 0;
    uint64_t applied_ = 0;
    tSDP_DI_RECORD original_{};
};
