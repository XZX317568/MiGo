#include "sdp_identity_state.h"

uint64_t SdpIdentityState::queueLocked() {
    if (!live_ || !hasPrimary_) return 0;
    pending_ = revision_;
    return pending_;
}

uint64_t SdpIdentityState::setDesired(bool enabled) {
    std::lock_guard lock(mutex_);
    if (desired_ == enabled) return 0;
    desired_ = enabled;
    ++revision_;
    applied_ = 0;
    return queueLocked();
}

void SdpIdentityState::activate() {
    std::lock_guard lock(mutex_);
    live_ = true;
}

void SdpIdentityState::reset() {
    std::lock_guard lock(mutex_);
    live_ = false;
    hasPrimary_ = false;
    ++stack_;
    ++revision_;
    pending_ = applied_ = 0;
    original_ = {};
}

SdpIdentityState::Attempt SdpIdentityState::attemptLocked() const {
    Attempt attempt{original_, revision_, stack_, desired_};
    if (attempt.rewrite) {
        attempt.record.vendor = 0x004c;
        attempt.record.vendor_id_source = 0x0001;
    }
    return attempt;
}

bool SdpIdentityState::preparePrimary(const tSDP_DI_RECORD& original, Attempt& attempt) {
    std::lock_guard lock(mutex_);
    if (!live_ || !original.primary_record) return false;
    original_ = original;
    hasPrimary_ = true;
    ++revision_;
    pending_ = applied_ = 0;
    attempt = attemptLocked();
    return true;
}

bool SdpIdentityState::take(uint64_t ticket, Attempt& attempt) {
    std::lock_guard lock(mutex_);
    if (!ticket || pending_ != ticket || revision_ != ticket || !live_ || !hasPrimary_) {
        return false;
    }
    pending_ = 0;
    attempt = attemptLocked();
    return true;
}

uint64_t SdpIdentityState::complete(const Attempt& attempt, bool success) {
    std::lock_guard lock(mutex_);
    if (!live_ || !hasPrimary_ || stack_ != attempt.stack) return 0;
    if (revision_ != attempt.revision) {
        // A preference changed while the stack was publishing. Its success is
        // never current evidence; arrange the latest intent once on this loop.
        return queueLocked();
    }
    applied_ = success && attempt.rewrite ? revision_ : 0;
    // A failed publication is not retried indefinitely. A new preference,
    // natural registration or stack generation supplies the next attempt.
    return 0;
}

bool SdpIdentityState::pending(uint64_t ticket) const {
    std::lock_guard lock(mutex_);
    return ticket && pending_ == ticket && revision_ == ticket && live_ && hasPrimary_;
}

bool SdpIdentityState::applied() const {
    std::lock_guard lock(mutex_);
    return desired_ && live_ && hasPrimary_ && applied_ == revision_;
}

bool SdpIdentityState::desired() const {
    std::lock_guard lock(mutex_);
    return desired_;
}
