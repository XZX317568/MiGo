package me.hyperpods.bridge.xposed

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** The 75 pre-snapshot signatures were copied once from frozen refnative1. */
class UiSnapshotAidlContractTest {
    @Test fun snapshotIsAppendedAndAllOldTransactionsKeepTheirSignaturesAndNumbers() {
        var dir: File? = File(System.getProperty("user.dir"))
        while (dir != null && !File(dir, "src/main/aidl").isDirectory) dir = dir.parentFile
        val file = File(requireNotNull(dir), "src/main/aidl/me/hyperpods/bridge/IAirPodsControl.aidl")
        val raw = file.readText()
        val aidl = raw.replace(Regex("/\\*.*?\\*/|//[^\\n]*", RegexOption.DOT_MATCHES_ALL), "")
        val signatures = Regex("(?:oneway\\s+)?\\w+(?:\\[\\])?\\s+\\w+\\([^;]*?\\)\\s*;")
            .findAll(aidl).map { it.value.replace(Regex("\\s+"), " ").trim() }.toList()
        val old = javaClass.getResourceAsStream("/ui-snapshot-baseline-aidl.txt")!!.bufferedReader().readLines()
        assertEquals(75, old.size)
        val original77 = old + listOf("Bundle getUiSnapshot();",
            "int returnAudio(String address, long sessionId, long occupancyGeneration);")
        assertEquals(original77, signatures.take(77))
        assertEquals(listOf("int requestConnectDevice(String address);",
            "Bundle getHeadGestureState();",
            "int configureHeadGestures(in Bundle settings);",
            "int prepareHeadGestures();",
            "int setHeadGestureTrial(String token, boolean enabled);",
            "int openHeadGestureScopeManager();"), signatures.drop(77))
        assertTrue(raw.contains("import android.os.Bundle;"))
        assertEquals(android.os.IBinder.FIRST_CALL_TRANSACTION + old.size, NativeUiSnapshotTransaction.CODE)
    }
}
