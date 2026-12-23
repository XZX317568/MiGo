package me.hyperpods.bridge.service

import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import me.hyperpods.bridge.backend.AirPodsBackend
import me.hyperpods.bridge.backend.ControlSnapshotOrder
import me.hyperpods.bridge.backend.ControlUiSnapshot
import org.junit.Assert.*
import org.junit.Test

class ServiceStateCaptureTest {
    @Test fun delayedCaptureCannotAcquireANewerVersionThanAnAlreadyConsumedReading() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        fun snapshot(strength: Int) = ControlUiSnapshot(17, 123, "AA:BB:CC:DD:EE:FF", true, 0,
            mapOf("status" to "ready"), intValues = mapOf("strength_value" to strength))
        fun backend(read: () -> ControlUiSnapshot) = Proxy.newProxyInstance(AirPodsBackend::class.java.classLoader,
            arrayOf(AirPodsBackend::class.java)) { _, method, _ ->
            check(method.name == "uiSnapshot"); read()
        } as AirPodsBackend
        val capture = ServiceStateCapture { ServiceModeState() }
        val delayed = AtomicReference<ServiceStateCapture.Frame>()
        val failure = AtomicReference<Throwable>()
        val worker = Thread {
            try { delayed.set(capture.capture(backend {
                entered.countDown(); check(release.await(5, TimeUnit.SECONDS)); snapshot(25)
            })) } catch (t: Throwable) { failure.set(t) }
        }
        worker.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val newer = capture.capture(backend { snapshot(75) })
            val order = ControlSnapshotOrder()
            assertTrue(order.accept(newer.ui.version))
            release.countDown(); worker.join(5_000)
            assertFalse(worker.isAlive)
            assertNull(failure.get())
            assertFalse(order.accept(delayed.get().ui.version))
            assertEquals(newer.device.version, newer.ui.version)
            assertEquals(75, newer.ui.intValues["strength_value"])
            val replacement = ServiceStateCapture { ServiceModeState() }
                .capture(backend { snapshot(50) })
            assertFalse(order.accept(replacement.ui.version))
            order.clear()
            assertTrue(order.accept(replacement.ui.version))
            assertFalse(order.accept(null))
        } finally { release.countDown(); worker.join(5_000) }
    }
}
