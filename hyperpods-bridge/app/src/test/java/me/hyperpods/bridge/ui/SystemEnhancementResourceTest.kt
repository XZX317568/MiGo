package me.hyperpods.bridge.ui

import org.junit.Assert.assertTrue
import org.junit.Test

class SystemEnhancementResourceTest {
    @Test fun everySystemEnhancementHasIconAndTileColor() {
        val group = SystemEnhancementCatalog.groups.single {
            it.category == SystemEnhancementCatalog.Category.SYSTEM_ENHANCEMENTS
        }
        for (item in group.items) {
            assertTrue(SystemEnhancementCatalog.iconRes(item) != 0)
            assertTrue(SystemEnhancementCatalog.tileColor(item) != 0)
        }
    }
}
