package me.hyperpods.bridge.head.voice

import java.lang.ref.WeakReference

/** Exact weak ownership survives cancellation without retaining an engine or its request. */
internal class NativeVoicePrivateObjects {
    private val keys = ArrayList<WeakReference<Any>>()

    @Synchronized fun add(value: Any) {
        keys.removeAll { it.get() == null }
        if (keys.none { it.get() === value }) keys += WeakReference(value)
    }

    @Synchronized fun contains(value: Any?): Boolean {
        keys.removeAll { it.get() == null }
        return value != null && keys.any { it.get() === value }
    }
}

/** Each receiver replaces the scope, including ordinary reentrant receivers. Never inheritable. */
internal class NativeVoicePrivacyScope {
    private val local = ThreadLocal<Boolean>()
    fun active() = local.get() == true
    fun enter(owned: Boolean): Boolean = active().also { local.set(owned) }
    fun leave(previous: Boolean) { if (previous) local.set(true) else local.remove() }
}
