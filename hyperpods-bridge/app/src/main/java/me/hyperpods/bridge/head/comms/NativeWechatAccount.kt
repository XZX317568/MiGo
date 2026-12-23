package me.hyperpods.bridge.head.comms

import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import java.util.concurrent.atomic.AtomicLong

/** WeChat 8.0.77 account identity. Username/UIN never leave this process. */
internal class NativeWechatAccount(private val runtime: NativeCommsRuntime) {
    data class Snapshot(val generation: Long, val username: String)
    private val generation = AtomicLong()
    private val kernel = XposedHelpers.findClass("ho0.j1", runtime.loader)
    private val account = XposedHelpers.findClass("u21.z1", runtime.loader)

    fun install() {
        val release = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                generation.incrementAndGet()
                runtime.onMain { runtime.prune() }
            }
        }
        XposedHelpers.findAndHookMethod(kernel, "s", release)
        XposedHelpers.findAndHookMethod(kernel, "m", String::class.java, release)
        XposedHelpers.findAndHookMethod("ho0.m", runtime.loader, "y", release)
    }

    fun current(): Snapshot? = runCatching {
        val before = generation.get()
        if (XposedHelpers.callStaticMethod(kernel, "a") != true) return null
        val username = XposedHelpers.callStaticMethod(account, "u") as? String ?: return null
        if (username.isBlank() || before != generation.get()) return null
        Snapshot(before, username)
    }.getOrNull()

    fun matches(snapshot: Snapshot): Boolean = current() == snapshot
}
