package me.hyperpods.bridge.service

import org.junit.Assert.*
import org.junit.Test

class UiSurfaceOwnersTest {
    @Test fun oneDeadOwnerDoesNotClearAnotherVisibleOwner() {
        val owners = UiSurfaceOwners()
        val first = Any()
        val second = Any()
        owners.register(first, 1000)
        owners.register(second, 1000)
        assertTrue(owners.setVisible(first, 1000, true))
        assertTrue(owners.setVisible(second, 1000, true))
        owners.remove(first)
        assertTrue(owners.isVisible())
        owners.remove(second)
        assertFalse(owners.isVisible())
    }

    @Test fun aDeadOwnerClearsLegacyVisibilityForItsUid() {
        val owners = UiSurfaceOwners()
        val callback = Any()
        owners.register(callback, 1000)
        assertTrue(owners.setLegacyVisible(1000, true))
        assertTrue(owners.isVisible())
        owners.remove(callback)
        assertFalse(owners.isVisible())
    }

    @Test fun anUnregisteredLegacyCallerCannotCreatePermanentVisibility() {
        val owners = UiSurfaceOwners()
        assertFalse(owners.setLegacyVisible(1000, true))
        assertFalse(owners.isVisible())
    }

    @Test fun wrongUidCannotToggleOrClearAnotherOwner() {
        val owners = UiSurfaceOwners()
        val callback = Any()
        owners.register(callback, 1000)
        assertFalse(owners.setVisible(callback, 1001, true))
        assertFalse(owners.isVisible())
        assertFalse(owners.remove(Any()))
        assertTrue(owners.setVisible(callback, 1000, true))
        assertTrue(owners.isVisible())
    }

    @Test fun repeatedRegistrationDoesNotDuplicateVisibility() {
        val owners = UiSurfaceOwners()
        val callback = Any()
        owners.register(callback, 1000)
        owners.register(callback, 1000)
        assertTrue(owners.setVisible(callback, 1000, true))
        owners.remove(callback)
        assertFalse(owners.isVisible())
    }
}
