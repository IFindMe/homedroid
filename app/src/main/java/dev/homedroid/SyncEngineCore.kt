package dev.homedroid

/**
 * Pure logic of the hidden Syncthing engine (docs/design/sync.md): its command line, its ports
 * and the config it must run with. Zero Android imports, tested directly in [SyncEngineCoreTest].
 */
object SyncEngineCore {
    /** GUI/API port. The user's Syncthing module uses 8384, so the engine stays off it. */
    const val GUI_PORT = 8385

    /** Sync listen port: the user's Syncthing module uses 22000. */
    const val LISTEN_PORT = 22001

    /** Local-discovery port: the user's Syncthing module uses 21027. */
    const val DISCOVERY_PORT = 21028

    /**
     * The engine's command line, headless: no browser, no self-restart (the Supervisor owns
     * restarts), no upgrade checks, and its own GUI/API address on loopback. [exe] is the
     * bundled binary's path, [home] the config+data directory.
     */
    fun command(exe: String, home: String): List<String> = listOf(
        exe, "serve",
        "--home=$home",
        "--no-browser", "--no-restart", "--no-upgrade",
        "--gui-address=127.0.0.1:$GUI_PORT",
    )

    /**
     * The config overrides the coordinator applies through the engine's REST API after its first
     * start: dedicated listen and discovery ports (the user's Syncthing module keeps the defaults)
     * and nothing that contacts the outside world — no global discovery, no relays, no upgrade
     * checks, no browser. Cluster peers are reached at the addresses the cluster already knows,
     * so discovery is a fallback, never a requirement.
     */
    fun configOverrides(): Map<String, String> = mapOf(
        "listenAddress" to "tcp://0.0.0.0:$LISTEN_PORT",
        "localAnnouncePort" to DISCOVERY_PORT.toString(),
        "localAnnounceMCAddr" to "[ff12::8384]:$DISCOVERY_PORT",
        "globalAnnounceEnabled" to "false",
        "relaysEnabled" to "false",
        "autoUpgradeIntervalH" to "0",
        "startBrowser" to "false",
    )

    /** The engine's REST API key from its config.xml; null before the first start or when absent. */
    fun apiKeyFromConfig(xml: String): String? =
        Regex("<apikey>([^<]+)</apikey>").find(xml)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
}
