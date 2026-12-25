package dev.homedroid

/**
 * Direct links: every dashboard menu also answers on its own path, so one page can be bookmarked
 * (`http://<phone>:8800/ai`). The page is the same single-page dashboard, which reads the same list
 * from the nav and shows only that menu.
 *
 * `mcp` is left out on purpose: `/mcp` is the MCP endpoint for AI clients (see `Dashboard.handle`),
 * so it can never be a dashboard page.
 */
object DirectLinksCore {
    /** The menu ids reachable as a path, mirroring the nav's `data-tab` values in dashboard.html. */
    val TABS = setOf(
        "dashboard", "modules", "deploys", "mail", "files", "databases", "documents",
         "ddns", "firewall", "port-forwarding", "repeater",
        "cluster", "desktop", "backups", "terminal", "root", "settings",
    )

    /** The menu a path opens: "/dashboard" and "/dashboard/" both give "dashboard"; anything else is null. */
    fun tabForPath(path: String): String? = path.removePrefix("/").removeSuffix("/").takeIf { it in TABS }
}
