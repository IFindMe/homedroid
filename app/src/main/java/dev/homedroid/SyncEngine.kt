package dev.homedroid

import java.io.File

/**
 * The hidden Syncthing instance of cluster sync (docs/design/sync.md): its own bundled binary
 * (libsyncthing.so, the headless build — the engine is orchestrated over its REST API, the web
 * GUI is not part of it), its own config/data directory and its own ports, so it never collides
 * with the user's Syncthing module. It runs like tailscaled: a plain daemon under the Supervisor,
 * started while at least one module is selected for sync and stopped when none is.
 */
class SyncEngine(private val p: Paths) {
    val dir = File(p.root, "sync-engine")
    private val configFile = File(dir, "config.xml")

    /** The daemon spec; [Supervisor] starts, stops and restarts it like any other daemon. */
    fun spec(): Spec {
        dir.mkdirs()
        return Spec("sync-engine", SyncEngineCore.command(p.exe("syncthing"), dir.path))
    }

    /** The engine's REST API key for the coordinator, or null before its first start. */
    fun apiKey(): String? = runCatching { SyncEngineCore.apiKeyFromConfig(configFile.readText()) }.getOrNull()

    /** Whether the engine has started at least once (its config exists). */
    fun started(): Boolean = configFile.exists()
}
