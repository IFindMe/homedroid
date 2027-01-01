package dev.homedroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class DirectLinksCoreTest {
    // The nav's data-tab values in dashboard.html.
    private val navTabs = setOf(
        "dashboard", "services", "mail", "files",
         "hotspot", "ethernet", "tailscale", "pihole", "wgeasy", "connections",
        "cluster", "desktop", "export-import", "shared-data", "terminal", "root", "settings",
    )

    @Test fun everyDashboardMenuHasAPath() {
        assertEquals(navTabs, DirectLinksCore.TABS)
    }

    @Test fun pathsMapBackToTheirMenu() {
        for (tab in navTabs) assertEquals(tab, DirectLinksCore.tabForPath("/$tab"))
        assertEquals("files", DirectLinksCore.tabForPath("/files"))
        assertEquals("dashboard", DirectLinksCore.tabForPath("/dashboard"))
    }

    @Test fun oneTrailingSlashIsTolerated() {
        for (tab in navTabs) assertEquals(tab, DirectLinksCore.tabForPath("/$tab/"))
        assertNull(DirectLinksCore.tabForPath("/terminal//"))
        assertNull(DirectLinksCore.tabForPath("//terminal"))
    }

    @Test fun otherPathsOpenNothing() {
        for (path in listOf("", "/", "//", "/index.html", "/dashboard.html", "/nope", "/share",
            "/API", "/TERMINAL", "/terminal%20", "/api/status", "/desktop/v1/session")) {
            assertNull(path, DirectLinksCore.tabForPath(path))
        }
    }
}
