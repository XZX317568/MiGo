package me.hyperpods.bridge.xposed

internal class SuccessfulRegistration<K> {
    private val installed = mutableSetOf<K>()

    @Synchronized
    fun install(key: K, register: () -> Unit) {
        if (key in installed) return
        register()
        installed.add(key)
    }
}
