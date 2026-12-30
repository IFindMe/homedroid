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
    private val propagatePool by lazy {
        Executors.newCachedThreadPool { r -> Thread(r, "sync-propagate").apply { isDaemon = true } }
    }

    fun store(ctx: Context): RegistryStore = stores.getOrPut(ctx.applicationContext) {
        RegistryStore(File(ctx.filesDir, "sync-registry.json"))
    }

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
     */
    fun propagate(ctx: Context) {
        val cluster = Cluster.instance ?: return
        val store = store(ctx)
        val body = JSONObject().put("registry", store.get().toJson())
        for (p in cluster.state.peers()) {
            propagatePool.execute {
                runCatching {
                    val (status, reply) = cluster.peerJson(p, "POST", "/cluster/sync/registry", body)
                    if (status == 200) {
                        val incoming = SyncCore.Registry.fromJson(reply.optString("registry", "{}"))
                        if (store.applyRemote(incoming) != null) onRegistryChanged?.invoke(ctx)
                    }
                }
            }
        }
    }

    /** Called after the registry changed from a peer's push or a local claim, so enforcement can reconcile. */
    @Volatile var onRegistryChanged: ((Context) -> Unit)? = null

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
}
