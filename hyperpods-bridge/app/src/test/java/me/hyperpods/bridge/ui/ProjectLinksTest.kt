package me.hyperpods.bridge.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProjectLinksTest {
    @Test fun noNavigationForMissingOrMalformedSlug() {
        listOf("", " ", "owner", "a/b/releases", "a/..", "a/b?q", "https://github.com/a/b", "a/b#x")
            .forEach { assertNull(it, ProjectLinks.forRepository(it)) }
    }

    @Test fun destinationsAreDerivedFromOneRepository() {
        val links = requireNotNull(ProjectLinks.forRepository("test-owner/test.repo"))
        assertEquals("https://github.com/test-owner/test.repo", links.home)
        assertEquals("${links.home}/releases", links.releases)
        assertEquals("${links.home}/issues", links.issues)
    }

    @Test fun officialListDoesNotDependOnWhetherAReleaseExists() {
        val links = requireNotNull(ProjectLinks.official)
        assertEquals("https://github.com/XZX317568/MiGo", links.home)
        assertEquals("https://github.com/XZX317568/MiGo/releases", links.releases)
        assertEquals("https://api.github.com/repos/XZX317568/MiGo/releases", links.releasesApi)
    }
}
