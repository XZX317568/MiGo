package me.hyperpods.bridge.head.comms

import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Connects process loading and the final native/Java startup contract to the host. */
internal fun modernWechatHost(runtime: NativeCommsRuntime, account: NativeWechatAccount,
    loader: ClassLoader, identity: ModernWechatInstallIdentity): ModernWechatHost {
    // Allow the idle startup thread to exit after 30s once terminal or unrequested.
    val executor = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "HyperPods-ModernStartup").apply { isDaemon = true }
    }.apply {
        setKeepAliveTime(30L, TimeUnit.SECONDS)
        allowCoreThreadTimeOut(true)
    }
    return ModernWechatHost(runtime,
        { delay, task -> executor.schedule(task, delay, TimeUnit.MILLISECONDS); Unit },
        { ModernWechatLibrary.process.loadCaptured() },
        { observer ->
            val adapter = ModernWechatAdapter(runtime, account, loader, stateObserver = observer)
            val startup = adapter.startup(loader, identity)
            object : ModernWechatStartupLoop.Session {
                override fun attempt() = startup.attempt()
                override val pending get() = startup.localReason == "native_images_pending"
                override fun close() = startup.close()
            }
        })
}
