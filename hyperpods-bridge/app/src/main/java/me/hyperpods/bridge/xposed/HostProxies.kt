package me.hyperpods.bridge.xposed

import java.lang.reflect.Method

/**
 * 我们挂到宿主上的 `java.lang.reflect.Proxy` 监听器（Preference 点击 / 变更、Dialog 关闭）
 * 的 `Object` 三件套。
 *
 * 为什么需要：动态代理把 `hashCode` / `equals` / `toString` 也转给 InvocationHandler。
 * 原来的 handler 对不认识的方法一律返回 null —— 而 `hashCode()` 返回 int、`equals()` 返回
 * boolean，null 拆箱就是 NullPointerException，抛在**宿主**的调用栈上（宿主把监听器放进
 * HashSet、拿去比较、或者打印时）。这里按对象身份给出标准语义。
 *
 * 用法（handler 第一行）：
 * ```
 * HostProxies.objectMethod(self, method, args).let { if (it !== HostProxies.UNHANDLED) return@newProxyInstance it }
 * ```
 */
internal object HostProxies {
    /** 不是 Object 的方法，交给调用方自己处理。 */
    val UNHANDLED = Any()

    fun objectMethod(proxy: Any, method: Method, args: Array<out Any?>?): Any? {
        if (method.declaringClass != Any::class.java) return UNHANDLED
        return when (method.name) {
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === args?.getOrNull(0)
            "toString" -> "HyperPodsProxy@" + Integer.toHexString(System.identityHashCode(proxy))
            else -> UNHANDLED
        }
    }
}
