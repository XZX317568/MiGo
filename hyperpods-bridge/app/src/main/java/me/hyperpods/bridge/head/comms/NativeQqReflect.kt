package me.hyperpods.bridge.head.comms

import de.robv.android.xposed.XposedHelpers
import java.lang.reflect.Proxy

/** Reflection is confined to the pinned QQ contract. Never stringify a native payload or error. */
internal object NativeQqReflect {
    fun call(receiver: Any, name: String, vararg args: Any?): Any? = XposedHelpers.callMethod(receiver, name, *args)
    fun static(loader: ClassLoader, className: String, name: String, vararg args: Any?): Any? =
        XposedHelpers.callStaticMethod(XposedHelpers.findClass(className, loader), name, *args)
    fun field(receiver: Any, name: String): Any? = XposedHelpers.getObjectField(receiver, name)
    fun long(receiver: Any, name: String): Long = XposedHelpers.getLongField(receiver, name)
    fun int(receiver: Any, name: String): Int = XposedHelpers.getIntField(receiver, name)
    fun string(receiver: Any, name: String): String? = field(receiver, name) as? String
    fun patchFree(loader: ClassLoader, name: String, vararg ids: Int): Boolean = runCatching {
        val type = XposedHelpers.findClass(name, loader)
        val redirect = XposedHelpers.getStaticObjectField(type, "\$redirector_") ?: return true
        ids.all { call(redirect, "hasPatch", it.toShort()) == false }
    }.getOrDefault(false)

    fun proxy(loader: ClassLoader, interfaceName: String, handler: (String, Array<out Any?>) -> Any?): Any {
        val type = XposedHelpers.findClass(interfaceName, loader)
        check(type.isInterface)
        return Proxy.newProxyInstance(loader, arrayOf(type)) { self, method, args ->
            when {
                method.name == "equals" && method.parameterTypes.size == 1 -> self === args?.get(0)
                method.name == "hashCode" && method.parameterTypes.isEmpty() -> System.identityHashCode(self)
                method.name == "toString" && method.parameterTypes.isEmpty() -> "HyperPods QQ callback"
                else -> handler(method.name, args ?: emptyArray())
            }
        }
    }
}
