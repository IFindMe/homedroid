package dev.homedroid

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Cluster sync (docs/design/sync.md): the ownership registry's on-disk state, the user's sync
 * selection and propagation between phones. The rules — fencing, merges, claims, release — are
 * pure in [SyncCore]; this is the thin Android seam around them, per the repo's testable-core rule.
 */
object Sync {
    private val stores = ConcurrentHashMap<Context, RegistryStore>()
    private val deviceStores = ConcurrentHashMap<Context, DeviceStore>()
    private val propagatePool by lazy {
        Executors.newCachedThreadPool { r -> Thread(r, "sync-propagate").apply { isDaemon = true } }
    }

    fun store(ctx: Context): RegistryStore = stores.getOrPut(ctx.applicationContext) {
        RegistryStore(File(ctx.filesDir, "sync-registry.json"))
    }

    /**
     * Cluster phone id → that phone's Syncthing engine device id, exchanged with every registry
     * push (the engines connect to each other at static addresses, so these ids are all discovery
     * ever needs to be).
     */
    fun devices(ctx: Context): DeviceStore = deviceStores.getOrPut(ctx.applicationContext) {
        DeviceStore(File(ctx.filesDir, "sync-devices.json"))
    }

    /** The local engine's REST client, or null before its first start (no API key yet). */
    fun rest(ctx: Context): SyncRest? = SyncEngine(Paths(ctx)).apiKey()?.let { SyncRest(it) }

    /** This phone's cluster id, or "" when the cluster has not started (then it owns everything locally). */
    fun selfId(): String = Cluster.instance?.state?.id.orEmpty()

    /**
     * Modules this phone must not start because the registry gives another phone ownership:
     * module id → owner phone id. Empty when the cluster has not started (a standalone phone
     * owns everything) — enforcement reads the local registry file, so it works from the first
     * reconcile after a boot, with no cluster connection needed.
     */
    fun ownedElsewhere(ctx: Context): Map<String, String> {
        val self = selfId()
        if (self.isEmpty()) return emptyMap()
        return store(ctx).get().records.values
            .filter { it.owner.isNotEmpty() && it.owner != self }
            .associate { it.module to it.owner }
    }

    /** A member's name for its id, for log lines; the id itself when the member is unknown. */
    fun ownerName(ownerId: String): String =
        Cluster.instance?.state?.peers()?.firstOrNull { it.id == ownerId }?.name ?: ownerId

    /**
     * Claims [module] for this phone when enabling it may claim it ([SyncCore.autoClaimAllowed]):
     * unclaimed or already mine. Never steals — moving a module another phone owns is a takeover.
     * Propagates the new registry so the other phones enforce it too.
     */
    fun autoClaim(ctx: Context, module: String) {
        val self = selfId()
        if (self.isEmpty()) return
        val store = store(ctx)
        if (!SyncCore.autoClaimAllowed(module, self, store.get())) return
        if (store.get().owner(module) == self) return // already mine: nothing to do, no epoch churn
        store.claim(module, self, System.currentTimeMillis())
        propagate(ctx)
    }

    /** The modules the user selected for cluster sync (the dashboard's Sync page selection). */
    fun selected(ctx: Context): Set<String> = selectedIds(Config(ctx).syncModules)

    fun setSelected(ctx: Context, moduleIds: Collection<String>) {
        Config(ctx).syncModules = JSONArray(moduleIds.toList()).toString()
    }

    /** Lenient parse of the stored selection; anything malformed is ignored, never fatal. */
    fun selectedIds(json: String): Set<String> = runCatching {
        val a = JSONArray(json)
        buildSet { for (i in 0 until a.length()) a.optString(i).takeIf { it.isNotEmpty() }?.let(::add) }
    }.getOrDefault(emptySet())

    /**
     * Pushes the local registry to every member and merges what comes back (best effort, like
     * [Cluster.announceMembers]): a phone that is unreachable keeps its copy and converges when
     * it next hears from the cluster — pairing, a member change or the Sync page opening.
     * The exchange also carries both engines' device ids, so folder sharing never waits for a
     * separate hello.
     */
    fun propagate(ctx: Context) {
        val cluster = Cluster.instance ?: return
        val store = store(ctx)
        val body = JSONObject()
            .put("registry", store.get().toJson())
            .put("deviceId", rest(ctx)?.myId().orEmpty())
        for (p in cluster.state.peers()) {
            propagatePool.execute {
                runCatching {
                    val (status, reply) = cluster.peerJson(p, "POST", "/cluster/sync/registry", body)
                    if (status == 200) {
                        reply.optString("deviceId").takeIf { it.isNotEmpty() }?.let { devices(ctx).set(p.id, it) }
                        val incoming = SyncCore.Registry.fromJson(reply.optString("registry", "{}"))
                        if (store.applyRemote(incoming) != null) onRegistryChanged?.invoke(ctx)
                    }
                }
            }
        }
    }

    /** Called after the registry changed from a peer's push or a local claim, so enforcement can reconcile. */
    @Volatile var onRegistryChanged: ((Context) -> Unit)? = null

    /** The engine device ids of all members except this phone (the folder sharing list). */
    private fun remoteDeviceIds(ctx: Context): List<String> {
        val self = selfId()
        return Cluster.instance?.state?.peers().orEmpty()
            .filter { it.id != self }
            .mapNotNull { devices(ctx).get()[it.id] }
    }

    /**
     * Brings the local engine in line with the desired state (docs/design/sync.md §6): a device
     * config for every member whose engine id is known, a folder for every selected module
     * (owner: send-receive, shared with all members; replica: receive-only with trash
     * versioning), and folders for deselected modules removed — their data stays on disk, only
     * the replication stops. Does nothing while the engine is not up yet; the next registry
     * change or Sync page load applies it.
     */
    fun applyFolders(ctx: Context) {
        val rest = rest(ctx) ?: return
        val paths = Paths(ctx)
        val apps = Apps(ctx, paths)
        val self = selfId()
        val names = apps.catalog.associate { it.id to it.name }
        val registry = store(ctx).get()
        val remote = remoteDeviceIds(ctx)
        for (p in Cluster.instance?.state?.peers().orEmpty()) {
            val eid = devices(ctx).get()[p.id] ?: continue // its engine has not answered yet
            rest.put(
                "/rest/config/devices/$eid",
                SyncEngineCore.deviceJson(eid, p.name, listOf(SyncEngineCore.listenAddress(p.address))),
            )
        }
        val selected = selected(ctx)
        for (m in selected) {
            val owner = registry.owner(m)
            // No record means nobody claimed it: this phone is the owner (a standalone phone
            // owns everything, and claims happen when a module is enabled).
            val isOwner = self.isEmpty() || owner == null || owner == self
            rest.put(
                "/rest/config/folders/${SyncCore.folderId(m)}",
                SyncEngineCore.folderJson(m, names[m] ?: m, apps.dataDir(m).path, isOwner, remote),
            )
        }
        val keep = selected.map { SyncCore.folderId(it) }.toSet()
        val existing = rest.getArray("/rest/config/folders") ?: JSONArray()
        for (i in 0 until existing.length()) {
            val id = existing.optJSONObject(i)?.optString("id").orEmpty()
            if (id.startsWith("homedroid-") && id !in keep) rest.delete("/rest/config/folders/$id")
        }
    }

    /**
     * Applies one sync command a peer's coordinator sent (docs/design/sync.md §5): the caller
     * drives the takeover/take-back sequence; this phone only does its local part. Returns
     * whether the command applied — false for unknown commands or a stopped engine.
     */
    fun applyCommand(ctx: Context, cmd: String, module: String): Boolean {
        val paths = Paths(ctx)
        val apps = Apps(ctx, paths)
        val names = apps.catalog.associate { it.id to it.name }
        return when (cmd) {
            "make-read-write", "make-read-only" -> {
                val rest = rest(ctx) ?: return false
                rest.put(
                    "/rest/config/folders/${SyncCore.folderId(module)}",
                    SyncEngineCore.folderJson(
                        module, names[module] ?: module, apps.dataDir(module).path,
                        cmd == "make-read-write", remoteDeviceIds(ctx),
                    ),
                )
            }
            // The owner stops its module here; ownership moves with the takeover's claim (epoch++),
            // which merges everywhere — no record surgery, so a phone that missed this command
            // still converges on the claim instead of on a gap.
            "release" -> {
                Config(ctx).setDisabled(module, true)
                ServerService.reconcile(ctx)
                true
            }
            "start-module" -> {
                Config(ctx).setDisabled(module, false)
                ServerService.reconcile(ctx)
                true
            }
            else -> false
        }
    }

    /**
     * The registry file: [SyncCore.Registry] persisted through [writeDurably] (temp file + fsync +
     * atomic rename, so losing power leaves the old or the new contents, never an empty file).
     * File-based rather than Context-based so the JVM tests exercise it directly.
     */
    class RegistryStore(private val file: File) {
        @Volatile private var current = load()

        private fun load(): SyncCore.Registry =
            runCatching { SyncCore.Registry.fromJson(file.readText()) }.getOrDefault(SyncCore.Registry())

        fun get(): SyncCore.Registry = current

        /** Merges a peer's view into the local one; returns the merged registry, or null when nothing changed. */
        @Synchronized fun applyRemote(incoming: SyncCore.Registry): SyncCore.Registry? {
            val merged = SyncCore.mergeRegistries(current, incoming)
            if (merged == current) return null
            current = merged
            save()
            return merged
        }

        /** Moves ownership of [module] to [claimer] at the next epoch; returns the new registry. */
        @Synchronized fun claim(module: String, claimer: String, now: Long): SyncCore.Registry {
            val record = SyncCore.claim(module, claimer, current.record(module), now)
            current = current.with(record)
            save()
            return current
        }

        /** Drops the records of a phone that left the cluster; returns the new registry, or null when nothing changed. */
        @Synchronized fun release(departed: String): SyncCore.Registry? {
            val released = SyncCore.releasedBy(current, departed)
            if (released == current) return null
            current = released
            save()
            return released
        }

        /** This phone left the cluster and owns everything again: forget every claim. */
        @Synchronized fun reset() {
            current = SyncCore.Registry()
            save()
        }

        @Synchronized private fun save() {
            writeDurably(file, current.toJson().toString().toByteArray())
        }
    }

    /**
     * The engine device-id exchange, persisted like [RegistryStore]: which Syncthing device id
     * belongs to which cluster phone. Corrupt or missing contents simply mean "not exchanged
     * yet" — [Sync.applyFolders] skips those members until the next registry exchange fills them in.
     */
    class DeviceStore(private val file: File) {
        @Volatile private var current = load()

        private fun load(): Map<String, String> = runCatching {
            val o = JSONObject(file.readText())
            buildMap {
                for (key in o.keys()) o.optString(key).takeIf { it.isNotEmpty() }?.let { put(key, it) }
            }
        }.getOrDefault(emptyMap())

        fun get(): Map<String, String> = current

        @Synchronized fun set(phoneId: String, engineDeviceId: String) {
            if (current[phoneId] == engineDeviceId) return
            current = current + (phoneId to engineDeviceId)
            save()
        }

        @Synchronized private fun save() {
            val o = JSONObject()
            for ((k, v) in current) o.put(k, v)
            writeDurably(file, o.toString().toByteArray())
        }
    }
}
