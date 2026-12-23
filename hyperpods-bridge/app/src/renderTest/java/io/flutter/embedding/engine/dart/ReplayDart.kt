package io.flutter.embedding.engine.dart

import io.flutter.plugin.common.BinaryMessenger
import java.util.ArrayDeque

/** Kept apart from Robolectric's main queue so the test can stop after runtime claim. */
class PlatformTaskQueue {
    private val pending = ArrayDeque<Runnable>()
    var dispatches = 0
        private set
    val size get() = pending.size
    fun dispatch(task: Runnable) { dispatches++; pending.addLast(task) }
    fun drainOne() { pending.removeFirst().run() }
    fun drainAll() { while (pending.isNotEmpty()) drainOne() }
}

class DartMessenger(@JvmField val platformTaskQueue: PlatformTaskQueue) : BinaryMessenger

class DartExecutor(private val binaryMessenger: BinaryMessenger) {
    fun getBinaryMessenger(): BinaryMessenger = binaryMessenger
    class DefaultBinaryMessenger(@JvmField val messenger: DartMessenger) : BinaryMessenger
}
