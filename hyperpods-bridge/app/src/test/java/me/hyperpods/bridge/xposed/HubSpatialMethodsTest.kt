package me.hyperpods.bridge.xposed

import org.junit.Assert.*
import org.junit.Test

class HubSpatialMethodsTest {
    class Overloads {
        var appliedMode = -1
        fun setMode(value: Int) { appliedMode = value }
        fun setMode(value: String) { error("Wrong ROM overload: $value") }
        fun available(value: String) = value.isNotEmpty()
        fun available(value: Any) = true
    }

    @Test fun reflectionMatchesActualParameterTypesIncludingPrimitiveSetters() {
        val renderer = Overloads()
        HubSpatialMethods.invoke(renderer, "setMode", 1)
        assertEquals(1, renderer.appliedMode)
    }

    @Test fun missingAndAmbiguousMethodsHaveAControlledReflectionFailure() {
        val renderer = Overloads()
        for ((name, args) in listOf("missing" to emptyArray<Any?>(), "available" to arrayOf<Any?>("device"))) {
            val failure = runCatching { HubSpatialMethods.invoke(renderer, name, *args) }.exceptionOrNull()
            assertTrue("$name must fail through the engine's reflection boundary: $failure", failure is NoSuchMethodException)
        }
        assertEquals(-1, renderer.appliedMode)
    }
}
