package me.hyperpods.bridge.xposed

/**
 * 蓝牙进程里 native hook 的有界重试（OI-C10）。
 *
 * libbluetooth_jni 在 Android 17 的 APEX 里；蓝牙进程刚重启时首次 `installHooksNow()` 可能太早
 * （库还没 mapped），之前只试一次 → hook 永久缺失、双设备/电量桥静默失效。
 * 纯策略：重试间隔与次数可单测，不 import Android 类。
 */
internal object NativeHookRetryPolicy {
    /** 第一次失败后依次等待这些毫秒再试；次数 = 数组长度 + 1（含首次）。 */
    val DELAYS_MS = longArrayOf(1_000L, 4_000L, 12_000L)

    fun delayFor(attempt: Int): Long? = DELAYS_MS.getOrNull(attempt)

    fun attempts(): Int = DELAYS_MS.size + 1
}