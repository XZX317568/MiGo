package me.hyperpods.bridge.xposed

import org.junit.Assert.*
import org.junit.Test

class NativePreferenceBindingTest {
    private fun binding(events: MutableList<String>, fail: String? = null) = NativePreferenceBinding(
        adapter = { events.add("adapter:$it"); if (fail == "adapter:$it") error(fail) },
        screen = { events.add("screen:$it"); if (fail == "screen:$it") error(fail) },
        paddingObserver = { events.add("observer:$it"); if (fail == "observer:$it") error(fail) },
        removeView = { events.add("remove") }
    )

    @Test fun bindAndCloseFollowHostOrderAndAreIdempotent() {
        val events = arrayListOf<String>()
        val binding = binding(events)
        binding.bind()
        binding.bind()
        binding.close()
        binding.close()
        assertEquals(listOf("adapter:true", "screen:true", "observer:true", "observer:false",
            "adapter:false", "screen:false", "remove"), events)
        assertTrue(runCatching { binding.bind() }.isFailure)
    }

    @Test fun partiallyAttachedScreenIsDetachedAfterAdapterFailure() {
        val events = arrayListOf<String>()
        assertTrue(runCatching { binding(events, "screen:true").bind() }.isFailure)
        assertEquals(listOf("adapter:true", "screen:true", "adapter:false", "screen:false", "remove"), events)
    }

    @Test fun partiallyRegisteredObserverIsRemovedOnBindFailure() {
        val events = arrayListOf<String>()
        assertTrue(runCatching { binding(events, "observer:true").bind() }.isFailure)
        assertEquals(listOf("adapter:true", "screen:true", "observer:true", "observer:false",
            "adapter:false", "screen:false", "remove"), events)
    }

    @Test fun adapterFailureStillUnbindsAttemptedAdapterAndRemovesView() {
        val events = arrayListOf<String>()
        assertTrue(runCatching { binding(events, "adapter:true").bind() }.isFailure)
        assertEquals(listOf("adapter:true", "adapter:false", "remove"), events)
    }

    @Test fun cleanupFailureDoesNotSkipScreenOrViewRelease() {
        val events = arrayListOf<String>()
        val binding = binding(events, "observer:false")
        binding.bind()
        assertTrue(runCatching { binding.close() }.isFailure)
        assertEquals(listOf("observer:false", "adapter:false", "screen:false", "remove"), events.takeLast(4))
        binding.close()
        assertEquals(7, events.size)
    }

    @Test fun closingUnboundSurfaceOnlyRemovesView() {
        val events = arrayListOf<String>()
        binding(events).close()
        assertEquals(listOf("remove"), events)
    }
}
