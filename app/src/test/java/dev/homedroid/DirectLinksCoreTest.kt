package dev.homedroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class DirectLinksCoreTest {
    // The nav's data-tab values in dashboard.html.
    private val navTabs = setOf(
        "overview", "modules", "deploys", "mail", "files", "databases", "documents",
        "domains", "request-logs", "ddns", "firewall", "port-forwarding", "repeater",
        "cluster", "desktop", "backups", "ssh", "root", "settings",
    )

    @Test fun everyDashboardMenuHasAPath() {
        assertEquals(navTabs, DirectLinksCore.TABS)
    }

    @Test fun pathsMapBackToTheirMenu() {
        for (tab in navTabs) assertEquals(tab, DirectLinksCore.tabForPath("/$tab"))
        assertEquals("files", DirectLinksCore.tabForPath("/files"))
        assertEquals("request-logs", DirectLinksCore.tabForPath("/request-logs"))
        assertEquals("overview", DirectLinksCore.tabForPath("/overview"))
    }

    @Test fun oneTrailingSlashIsTolerated() {
        for (tab in navTabs) assertEquals(tab, DirectLinksCore.tabForPath("/$tab/"))
        assertNull(DirectLinksCore.tabForPath("/ssh//"))
        assertNull(DirectLinksCore.tabForPath("//ssh"))
    }

    @Test fun otherPathsOpenNothing() {
        for (path in listOf("", "/", "//", "/index.html", "/dashboard.html", "/nope", "/share",
            "/API", "/SSH", "/ssh%20", "/api/status", "/desktop/v1/session", "/hooks/deploy")) {
            assertNull(path, DirectLinksCore.tabForPath(path))
        }
    }
}
