#pragma once
#include <cstddef>
#include <cstdint>

// Recognize the source-defined complete record accesses in AArch64 SDP code.
// The signature alone does not establish an OEM's configurable string length.
bool hasSdpRecordLayout(const uint8_t* code, size_t size);
bool hasModernSdpBooleanReturn(const uint8_t* code, size_t size);
