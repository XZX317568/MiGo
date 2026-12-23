/*
 * Minimal AArch64 inline hook for HyperPods VendorID spoof fallback
 * when LSPosed native_init / hook_func is unavailable.
 */
#pragma once

#include <cstdint>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * Hook a function. Returns 0 on success.
 * @param target  Function to replace
 * @param replace Replacement (must not return into original mid-prologue)
 * @param backup  Out: trampoline that calls original
 */
int a64_hook(void *target, void *replace, void **backup);

#ifdef __cplusplus
}
#endif
