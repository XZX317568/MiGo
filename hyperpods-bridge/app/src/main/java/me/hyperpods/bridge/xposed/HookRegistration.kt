package me.hyperpods.bridge.xposed

import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.lang.reflect.Member

/** Failed registrations remain retryable; separate injectors may observe the same method. */
internal object HookRegistration {
    private val registrations = SuccessfulRegistration<Pair<String, Member>>()

    fun hookMethod(owner: String, member: Member, callback: XC_MethodHook) {
        registrations.install(owner to member) { XposedBridge.hookMethod(member, callback) }
    }

    fun findAndHookMethod(owner: String, type: Class<*>, name: String, vararg args: Any?) {
        val callback = args.last() as XC_MethodHook
        val method = XposedHelpers.findMethodExact(type, name, *args.dropLast(1).toTypedArray())
        hookMethod(owner, method, callback)
    }
}
