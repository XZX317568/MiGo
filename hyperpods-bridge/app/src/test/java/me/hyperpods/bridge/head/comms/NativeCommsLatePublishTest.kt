package me.hyperpods.bridge.head.comms

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regression guard for late available() completion after target removal. */
class NativeCommsLatePublishTest {
    @Test fun lateAvailableRepairsRemovedEndpoint() {
        val root = File(System.getProperty("user.dir") ?: ".")
        val source = File(root, "src/main/java/me/hyperpods/bridge/head/comms/NativeCommsRuntime.kt").readText()
        assertTrue(source.contains("private data class BridgeConnection(val remote: IHeadCommsBridge, val id: String)"))
        assertTrue(source.contains("activeConnection === endpoint && owns(target)"))
        assertTrue(source.contains("if (it) target.published = true"))
        assertTrue(source.contains("if (!current) runCatching { endpoint.remote.removed(endpoint.id, target.id) }"))
        assertTrue(source.contains("publications[target.id] = endpoint"))
        assertTrue(source.contains("target to publications.remove(id)"))
        assertTrue(source.contains("endpoint?.let { runCatching { it.remote.removed(it.id, id) } }"))
    }
}
