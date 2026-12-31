package dev.homedroid

import org.json.JSONArray
import org.json.JSONObject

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
     * The option overrides the coordinator applies through `PUT /rest/config/options`, which
     * merges, so untouched options survive: dedicated listen and discovery ports (the user's
     * Syncthing module keeps the defaults) and nothing that contacts the outside world — no global
     * discovery, no relays, no upgrade checks, no browser. Cluster peers are reached at the
     * addresses the cluster already knows, so discovery is a fallback, never a requirement.
     * Note v2's field is `listenAddresses` (a list), not v1's `listenAddress` string.
     */
    fun optionOverrides(): JSONObject = JSONObject()
        .put("listenAddresses", JSONArray().put("tcp://0.0.0.0:$LISTEN_PORT"))
        .put("localAnnouncePort", DISCOVERY_PORT)
        .put("localAnnounceMCAddr", "[ff12::8384]:$DISCOVERY_PORT")
        .put("globalAnnounceEnabled", false)
        .put("relaysEnabled", false)
        .put("autoUpgradeIntervalH", 0)
        .put("startBrowser", false)

    /** The engine's REST API key from its config.xml; null before the first start or when absent. */
    fun apiKeyFromConfig(xml: String): String? =
        Regex("<apikey>([^<]+)</apikey>").find(xml)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }

    /** Replica trash window (staggered versioning): 30 to 60 days of file versions are kept. */
    const val VERSIONING_KEEP = "30-60"

    /**
     * The folder role as Syncthing v2's `type` (v2 dropped the old read-only flag): the owner
     * sends and receives; a replica only receives — it never writes back to the owner, and local
     * edits on a replica are overwritten by the owner's version, which the UI says plainly.
     */
    fun folderType(owner: Boolean): String = if (owner) "sendreceive" else "receiveonly"

    /** Replica trash configuration: corrupted or deleted files stay recoverable, never silently lost. */
    fun versioningJson(): JSONObject = JSONObject()
        .put("type", "staggered")
        .put("params", JSONObject().put("keep", VERSIONING_KEEP))

    /**
     * The folder configuration for `PUT /rest/config/folders/<id>`: one folder id per module
     * (the appdata path is the same absolute path on every phone), shared with [devices] — the
     * remote engines' device ids. Replicas get versioning; the owner keeps its full disk for data.
     */
    fun folderJson(
        module: String,
        moduleName: String,
        path: String,
        owner: Boolean,
        devices: List<String>,
    ): JSONObject {
        val shared = JSONArray()
        for (d in devices) shared.put(JSONObject().put("deviceID", d))
        val o = JSONObject()
            .put("id", SyncCore.folderId(module))
            .put("label", SyncCore.folderLabel(moduleName))
            .put("path", path)
            .put("type", folderType(owner))
            .put("devices", shared)
        if (!owner) o.put("versioning", versioningJson())
        return o
    }

    /** The device configuration for `PUT /rest/config/devices/<id>`: static addresses, discovery is off. */
    fun deviceJson(deviceId: String, name: String, addresses: List<String>): JSONObject {
        val addrs = JSONArray()
        for (a in addresses) addrs.put(a)
        return JSONObject().put("deviceID", deviceId).put("name", name).put("addresses", addrs)
    }

    /** The TCP address other phones reach an engine's sync port at (discovery and relays are off). */
    fun listenAddress(host: String) = "tcp://$host:$LISTEN_PORT"
}
