package me.hyperpods.bridge.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemEnhancementCatalogTest {
    @Test fun catalogContainsCoreAndEnhancementGroups() {
        assertEquals(2, SystemEnhancementCatalog.groups.size)
        assertTrue(SystemEnhancementCatalog.coreItemKeys.isNotEmpty())
        assertEquals(
            listOf("system_bluetooth", "system_securitycenter", "system_hub", "system_island", "system_multidevice"),
            SystemEnhancementCatalog.enhancementItemKeys
        )
    }
}
