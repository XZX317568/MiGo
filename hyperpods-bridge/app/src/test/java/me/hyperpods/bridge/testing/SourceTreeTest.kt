package me.hyperpods.bridge.testing

import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

class SourceTreeTest {

    @Test
    fun everyUnitMemberExistsAndIsNonEmpty() {
        for (unit in SourceUnit.values()) {
            for (p in unit.paths) {
                val f = File(SourceTree.moduleRoot, "src/main/java/me/hyperpods/bridge/$p")
                assertTrue("$p missing", f.isFile)
                assertTrue("$p empty", f.length() > 0)
            }
        }
    }

    @Test
    fun unitsContainTheirAnchorDeclarations() {
        assertTrue(SourceTree.unit(SourceUnit.PROTOCOL_SESSION).contains("class ProtocolSession"))
        assertTrue(SourceTree.unit(SourceUnit.MAIN_ACTIVITY).contains("class MainActivity"))
        assertTrue(SourceTree.unit(SourceUnit.SETTINGS_INJECTOR).contains("object SettingsInjector"))
    }

    @Test
    fun readOfAMissingFileThrowsAssertionError() {
        try {
            SourceTree.read("no/such/File.kt")
            fail("missing file must throw AssertionError")
        } catch (e: AssertionError) {
            // expected
        }
    }

    @Test
    fun moduleRootContainsTheManifest() {
        assertTrue(File(SourceTree.moduleRoot, "src/main/AndroidManifest.xml").isFile)
    }
}