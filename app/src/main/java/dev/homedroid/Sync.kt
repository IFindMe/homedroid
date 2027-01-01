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

    /**
     * The dataset [module] uses on this phone: the id of the phone whose read-only copy this phone
     * holds, or null for this phone's own local data. The Shared data page's "Available offline"
     * switch stores the choice; unset means local data — a module installed on two phones runs on
     * each phone's own data until one of them opts into holding the other's copy.
     */
    fun sourceOf(ctx: Context, module: String): String? =
        Config(ctx).syncSourceStored(module)?.ifEmpty { null }

    /**
     * Modules this phone holds as a read-only standby copy of another phone's data: owned elsewhere
     * AND pointed at that owner through the Shared data page's "Available offline" switch (opt-in).
     * This is what keeps the module stopped here while the owner is up; switching available-offline
     * off takes a module out of this set and it runs on its own data instead.
     */
    fun standby(ctx: Context): Map<String, String> {
        val owned = ownedElsewhere(ctx)
        if (owned.isEmpty()) return emptyMap()
        return owned.filter { (module, owner) -> sourceOf(ctx, module) == owner }
    }

    // --- failover: run the shared copy when the owner is gone ---------------------------------

    /**
     * The owner phone id a foreign-owned module fails over to (the storage dialog's "Shared data
     * from <phone>" option), or null when the option is off. While on, the module runs here on the
     * synced copy as soon as the owner is gone or not running it, and stops again when the owner
     * runs it — the one-instance rule without a takeover: registry ownership never changes.
     */
    fun sharedRunOwner(ctx: Context, module: String): String? =
        Config(ctx).sharedRunStored(module)?.ifEmpty { null }

    private val beats = ConcurrentHashMap<String, Long>() // member id → last heartbeat wall clock
    private val ownerRunning = ConcurrentHashMap<String, Set<String>>() // member id → modules it runs
    private val startedAt = System.currentTimeMillis()

    /**
     * The failover set right now: opted-in, installed-and-enabled modules another phone owns whose
     * owner is gone (no recent beat — [SyncCore.BEAT_GONE_MS]) or online but not running them.
     * Local reads only; [Services.enabled] and [applyFolders] both consult it.
     */
    fun failoverDesired(ctx: Context): Set<String> {
        val owned = ownedElsewhere(ctx)
        if (owned.isEmpty()) return emptySet()
        val apps = Apps(ctx, Paths(ctx))
        val cfg = Config(ctx)
        val now = System.currentTimeMillis()
        return buildSet {
            for ((module, owner) in owned) {
                val app = apps.catalog.firstOrNull { it.id == module } ?: continue
                if (!apps.isInstalled(app) || cfg.isDisabled(module)) continue
                val beat = beats[owner] ?: 0L
                if (SyncCore.failoverRun(sharedRunOwner(ctx, module) != null, now, beat, startedAt, SyncCore.ownerRunsIt(ownerRunning, owner, module))) add(module)
            }
        }
    }

    /** What changed in the failover set since the last evaluation — modules that started/stopped. */
    data class FailoverChange(val started: Set<String>, val stopped: Set<String>)

    @Volatile private var lastFailover: Set<String> = emptySet()

    @Synchronized
    fun checkFailover(ctx: Context): FailoverChange {
        val after = failoverDesired(ctx)
        val before = lastFailover
        lastFailover = after
        return FailoverChange(after - before, before - after)
    }

    /**
     * Re-evaluates the failover set and applies what changed: a log line with the reason, the
     * engine folders re-pointed (read-only ↔ read-write) and a reconcile so the daemons start or
     * stop on the shared copy. Called from the heartbeat tick (the owner's beat may have expired),
     * when a beat arrives (the owner is back) and after the storage dialog changes an option.
     */
    fun applyFailover(ctx: Context) {
        val (started, stopped) = checkFailover(ctx)
        if (started.isEmpty() && stopped.isEmpty()) return
        val apps = Apps(ctx, Paths(ctx))
        val names = apps.catalog.associate { it.id to it.name }
        val owned = ownedElsewhere(ctx)
        for (id in started) {
            Jobs.line("${names[id] ?: id} is not running on ${ownerName(owned[id].orEmpty())} — starting it here on the shared copy; it stops again when that phone runs it.")
        }
        for (id in stopped) {
            val owner = owned[id]
            if (owner != null && SyncCore.ownerRunsIt(ownerRunning, owner, id)) {
                Jobs.line("${ownerName(owner)} is running ${names[id] ?: id} again — stopping it here; the shared copy goes back to read-only.")
            } else {
                Jobs.line("${names[id] ?: id} no longer fails over here — it stays stopped unless its owner is gone or not running it.")
            }
        }
        applyFolders(ctx)
        ServerService.reconcile(ctx)
    }

    /** Records a member's heartbeat: when it last arrived and which modules it runs. */
    fun onHeartbeat(fromId: String, running: Set<String>) {
        beats[fromId] = System.currentTimeMillis()
        ownerRunning[fromId] = running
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
     * The exchange also carries both engines' device ids, the installed+enabled sets and the
     * installed (present) sets, so folder sharing, conflict detection and the Shared data page's
     * replica chips converge here too.
     */
    fun propagate(ctx: Context) {
        val cluster = Cluster.instance ?: return
        val store = store(ctx)
        val body = JSONObject()
            .put("registry", store.get().toJson())
            .put("deviceId", rest(ctx)?.myId().orEmpty())
            .put("installed", JSONArray(installedEnabled(ctx).toList()))
            .put("present", JSONArray(installedIds(ctx).toList()))
        for (p in cluster.state.peers()) {
            propagatePool.execute {
                runCatching {
                    val (status, reply) = cluster.peerJson(p, "POST", "/cluster/sync/registry", body)
                    if (status == 200) {
                        val devChanged = reply.optString("deviceId").takeIf { it.isNotEmpty() }
                            ?.let { devices(ctx).set(p.id, it) } == true
                        noteMemberInstalled(p.id, idArray(reply.optJSONArray("installed")))
                        reply.optJSONArray("present")?.let { noteMemberPresent(p.id, idArray(it)) }
                        val incoming = SyncCore.Registry.fromJson(reply.optString("registry", "{}"))
                        // A new device id or a registry change both re-apply the folders.
                        if (devChanged || store.applyRemote(incoming) != null) onRegistryChanged?.invoke(ctx)
                    }
                }
            }
        }
    }

    /** Called after the registry changed from a peer's push or a local claim, so enforcement can reconcile. */
    @Volatile var onRegistryChanged: ((Context) -> Unit)? = null

    // The Shared data page's replica chips need to know what each member has installed; that set
    // rides the registry exchange (pairing, member changes, propagation). After both phones
    // restart no exchange may have happened yet, so a Shared data load probes once (throttled)
    // until every member's view is known — async and best-effort, like propagate itself. The
    // current render keeps the plain chip for unknown views; the next load shows the truth.
    @Volatile private var lastPresentProbe = 0L

    fun ensureMemberViews(ctx: Context) {
        val peers = Cluster.instance?.state?.peers().orEmpty()
        if (peers.isEmpty() || peers.all { memberPresent.containsKey(it.id) }) return
        val now = System.currentTimeMillis()
        if (now - lastPresentProbe < PRESENT_PROBE_MS) return
        lastPresentProbe = now
        propagate(ctx)
    }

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
        // First make the engine's own config right: dedicated ports and zero telemetry. The options
        // endpoint merges, so a partial PUT is enough; it is idempotent and Syncthing persists it
        // and re-binds the listen port live.
        rest.putOptions(SyncEngineCore.optionOverrides())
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
        // A module another phone owns that the user pointed at local data is not replicated here:
        // it runs on this phone's own data, like a standalone install. Giving its dataDir a
        // sendreceive folder would two-way merge with the owner's folder of the same id and
        // overwrite the owner's data, so such modules get no engine folder at all.
        val replicated = selected.filter { m ->
            val owner = registry.owner(m)
            owner == null || owner == self || sourceOf(ctx, m) != null
        }
        // A folder is read-write while this phone runs the module on it: as its owner, or as a
        // failover replica whose owner is gone (SyncCore.failoverRun). Everything else stays
        // receive-only, so a standby copy can never push into the owner's data.
        val failover = failoverDesired(ctx)
        for (m in replicated) {
            // The dataset role follows what the user picked in the storage dialog: the stored
            // standby source, or the registry owner when there is none (Sync.sourceOf).
            val owner = sourceOf(ctx, m)
            val isOwner = self.isEmpty() || owner == null || owner == self || m in failover
            // A replica's folder is its read-only copy in appdata/cluster-<owner-id>/; the owner's
            // own data stays at appdata/<id>. Roles change never move data between the two.
            val dir = when {
                owner == null || owner == self || self.isEmpty() -> apps.dataDir(m)
                else -> apps.clusterDir(owner, apps.catalog.first { it.id == m })
            }
            // The engine errors out ("folder path missing") on a scan of a folder that does not
            // exist, and Syncthing never creates one itself — make sure it is there first.
            if (!dir.isDirectory) dir.mkdirs()
            rest.put(
                "/rest/config/folders/${SyncCore.folderId(m)}",
                SyncEngineCore.folderJson(m, names[m] ?: m, dir.path, isOwner, remote),
            )
        }
        val keep = replicated.map { SyncCore.folderId(it) }.toSet()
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
                // The folder a phone syncs is the dataset it holds: its own data while it owns the
                // module, its read-only copy in appdata/cluster-<owner-id>/ while it does not.
                val dir = when (val src = sourceOf(ctx, module)) {
                    null -> apps.dataDir(module)
                    else -> apps.clusterDir(src, apps.catalog.first { it.id == module })
                }
                if (!dir.isDirectory) dir.mkdirs()
                rest.put(
                    "/rest/config/folders/${SyncCore.folderId(module)}",
                    SyncEngineCore.folderJson(
                        module, names[module] ?: module, dir.path,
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

    // --- coordinator: exchange, jobs, status ----------------------------------------------

    /**
     * What each member last reported it has installed+enabled, from the registry exchanges;
     * drives conflict detection (a module enabled on two phones the registry does not assign is
     * a conflict for the user to resolve, never resolved by magic).
     */
    @Volatile private var memberInstalled: Map<String, Set<String>> = emptyMap()

    fun noteMemberInstalled(phoneId: String, ids: Collection<String>) {
        memberInstalled = memberInstalled + (phoneId to ids.toSet())
    }

    // What each member has installed at all (enabled or not) — the Shared data page's replica
    // chips use it to say "not installed" about a phone that cannot receive the module's data,
    // instead of claiming a completion that never arrives. Separate from [memberInstalled]
    // (installed+enabled, which drives conflict detection) on purpose.
    @Volatile private var memberPresent: Map<String, Set<String>> = emptyMap()

    fun noteMemberPresent(phoneId: String, ids: Collection<String>) {
        memberPresent = memberPresent + (phoneId to ids.toSet())
    }

    /** This phone's installed+enabled module ids — what [SyncCore.conflicts] sees for it. */
    fun installedEnabled(ctx: Context): Set<String> {
        val cfg = Config(ctx)
        return Apps(ctx, Paths(ctx)).installed().filterNot { cfg.isDisabled(it.id) }.map { it.id }.toSet()
    }

    /** This phone's installed module ids (enabled or not) — what members report as their "present" set. */
    fun installedIds(ctx: Context): Set<String> = Apps(ctx, Paths(ctx)).installed().map { it.id }.toSet()

    /** Parses a JSON array of module ids; anything malformed is dropped, never fatal. */
    fun idArray(a: JSONArray?): Set<String> = buildSet {
        if (a == null) return@buildSet
        for (i in 0 until a.length()) a.optString(i).takeIf { it.isNotEmpty() }?.let(::add)
    }

    /** The engine's state for the Sync page: running, starting, stopped (was run, nothing selected) or off. */
    fun engineState(ctx: Context): String {
        if (rest(ctx)?.status() != null) return "running"
        return when {
            SyncCore.engineDesired(selected(ctx).size) -> "starting"
            SyncEngine(Paths(ctx)).started() -> "stopped"
            else -> "off"
        }
    }

    /** Whether a member's cluster API answers at all (its phone is on and paired). A short timeout:
     *  an unreachable phone must not stall a takeover, it just means "no graceful handoff". */
    private fun probe(phoneId: String): Boolean {
        val cluster = Cluster.instance ?: return false
        val p = cluster.state.peers().firstOrNull { it.id == phoneId } ?: return false
        return runCatching { cluster.peerJson(p, "GET", "/cluster/hello", readTimeoutMs = PROBE_TIMEOUT_MS).first == 200 }.getOrDefault(false)
    }

    /** Sends one sync command to a member; true when it applied there. */
    fun sendSyncCommand(phoneId: String, module: String, cmd: String): Boolean {
        val cluster = Cluster.instance ?: return false
        val p = cluster.state.peers().firstOrNull { it.id == phoneId } ?: return false
        return runCatching {
            cluster.peerJson(p, "POST", "/cluster/sync/command",
                JSONObject().put("cmd", cmd).put("module", module)).first == 200
        }.getOrDefault(false)
    }

    /**
     * The Sync page's selection toggle: claims the module when enabling ([autoClaim] never
     * steals), updates the selection, restarts the engine as the selection requires, propagates
     * and applies the folders. Runs on the job queue (the engine may need a moment to come up).
     */
    /**
     * Turns this phone's replication of [module] on or off — the Shared data page's switches.
     * [source] optionally moves the dataset choice in the same call: the owner's phone id for
     * "Available offline" (hold a synced read-only copy of the owner's data) or "" for local
     * data. Switching available-offline off returns a foreign-owned module to local data — the
     * standby gate lifts and any copy already on disk just stops updating, never gets deleted.
     */
    fun setEnabled(ctx: Context, module: String, enabled: Boolean, source: String? = null): String? {
        val paths = Paths(ctx)
        val apps = Apps(ctx, paths)
        val app = apps.catalog.firstOrNull { it.id == module } ?: return "no such module"
        if (enabled && !apps.isInstalled(app)) return "$module is not installed on this phone"
        val foreignOwner = ownedElsewhere(ctx)[module]
        if (!source.isNullOrEmpty() && source != foreignOwner) {
            return "Only the phone that owns ${app.name} in the cluster can be its standby source"
        }
        val current = selected(ctx).toMutableSet()
        var src = source
        if (enabled) {
            current += module
            autoClaim(ctx, module)
        } else {
            current -= module
            if (foreignOwner != null) src = "" // back to local data: the gate lifts, the copy goes stale in place
        }
        if (src != null && Config(ctx).syncSourceStored(module) != src) {
            Config(ctx).setSyncSource(module, src)
        }
        setSelected(ctx, current)
        ServerService.reconcile(ctx) // the engine starts with the first selection and stops with the last
        val rest = waitEngine(ctx, ENGINE_WAIT_MS)
        if (rest == null) {
            // Still spread the selection/claim so enforcement on the other phones sees it, even though
            // this phone's engine id is not ready to share yet; the next registry change fills it in.
            propagate(ctx)
            Jobs.line("The sync engine is still starting — the folders will be applied on the next registry change.")
            return null
        }
        applyFolders(ctx)
        // Propagate once the engine is up so this phone's device id travels with the registry; the
        // owner needs it to list this replica and the replica needs the owner's id to connect.
        propagate(ctx)
        return null
    }

    private fun waitEngine(ctx: Context, timeoutMs: Long): SyncRest? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val r = rest(ctx)
            if (r?.status() != null) return r
            Thread.sleep(500)
        }
        return null
    }

    /**
     * Resolves a pairing/upgrade conflict: the user picked which phone keeps the module. That
     * is a claim (epoch++), which merges everywhere; the loser's enforcement stops it on the
     * next reconcile. No module is stopped by magic before the pick.
     */
    fun resolveConflict(ctx: Context, module: String, keeper: String): String? {
        val self = selfId()
        if (self.isEmpty()) return "pair phones in Cluster first"
        if (keeper.isEmpty()) return "choose which phone keeps the module"
        if (keeper != self && keeper !in memberInstalled.keys) return "that phone is not a cluster member"
        store(ctx).claim(module, keeper, System.currentTimeMillis())
        propagate(ctx)
        ServerService.reconcile(ctx)
        return null
    }

    /**
     * Manual takeover (docs/design/sync.md §6): hand off gracefully when the old owner answers,
     * then flip, claim, start and re-point the replicas. The epoch claim is what fences the old
     * owner when it returns. Runs on the job queue; returns an error message or null.
     */
    fun takeover(ctx: Context, module: String): String? {
        val self = selfId()
        if (self.isEmpty()) return "pair phones in Cluster first"
        val paths = Paths(ctx)
        val apps = Apps(ctx, paths)
        val app = apps.catalog.firstOrNull { it.id == module } ?: return "no such module"
        if (!apps.isInstalled(app)) return "$module is not installed on this phone"
        val registry = store(ctx).get()
        val oldOwner = registry.owner(module)
        if (oldOwner == self) return "this phone already owns $module"
        val reachable = oldOwner != null && oldOwner != self && probe(oldOwner)
        val steps = SyncCore.takeoverSteps(module, oldOwner, self, reachable, registry.epoch(module) + 1)
        for (step in steps) {
            when (step) {
                is SyncCore.Step.Handoff -> {
                    Jobs.step("Asking ${ownerName(oldOwner!!)} to stop $module")
                    sendSyncCommand(oldOwner!!, module, "release")
                }
                is SyncCore.Step.MakeReadWrite -> {
                    Jobs.step("Making this phone's copy read-write")
                    if (!flipLocal(ctx, step.module, owner = true))
                        return "The sync engine is not running here, so ownership did not move. " +
                            "Open Sync once it is up (it starts with the first synced module), or restart the server."
                }
                is SyncCore.Step.Claim -> {
                    Jobs.step("Claiming ownership")
                    store(ctx).claim(step.module, self, System.currentTimeMillis())
                    propagate(ctx)
                }
                is SyncCore.Step.StartModule -> {
                    Jobs.step("Starting $module here")
                    Config(ctx).setDisabled(step.module, false)
                    ServerService.reconcile(ctx)
                }
                is SyncCore.Step.FlipReplicasToReadOnly -> {
                    Jobs.step("Turning the other phones' copies read-only")
                    for (p in Cluster.instance?.state?.peers().orEmpty()) {
                        if (p.id != self) sendSyncCommand(p.id, step.module, "make-read-only")
                    }
                }
                is SyncCore.Step.WaitForConvergence -> Unit // takeovers never wait; only take-backs do
            }
        }
        return null
    }

    /**
     * Take-back: the current owner stops first, this phone's replica must hold every write of
     * the owner (Syncthing convergence) before ownership moves, then the usual flip-claim-start.
     * Refused while the owner is unreachable or the replica has not caught up — the safe default.
     */
    fun takeback(ctx: Context, module: String): String? {
        val self = selfId()
        if (self.isEmpty()) return "pair phones in Cluster first"
        val registry = store(ctx).get()
        val currentOwner = registry.owner(module)
        if (currentOwner == null || currentOwner == self) return "this phone already owns $module"
        val converged = folderConverged(ctx, module)
        val reachable = probe(currentOwner)
        if (!SyncCore.takebackAllowed(converged, reachable)) {
            return if (!reachable)
                "${ownerName(currentOwner)} is unreachable — a take-back needs it to stop its module first."
            else
                "This phone's copy has not caught up with ${ownerName(currentOwner)} yet — try again once it has."
        }
        val steps = SyncCore.takebackSteps(module, registry.epoch(module) + 1)
        for (step in steps) {
            when (step) {
                is SyncCore.Step.Handoff -> {
                    Jobs.step("Asking ${ownerName(currentOwner)} to stop $module")
                    sendSyncCommand(currentOwner, module, "release")
                }
                is SyncCore.Step.WaitForConvergence -> {
                    Jobs.step("Waiting for this phone's copy to converge")
                    if (!waitConverged(ctx, step.module, CONVERGENCE_TIMEOUT_MS))
                        return "The copies did not converge in time — ownership did not move."
                }
                is SyncCore.Step.MakeReadWrite -> {
                    Jobs.step("Making this phone's copy read-write")
                    if (!flipLocal(ctx, step.module, owner = true))
                        return "The sync engine is not running here, so ownership did not move. " +
                            "Open Sync once it is up (it starts with the first synced module), or restart the server."
                }
                is SyncCore.Step.Claim -> {
                    Jobs.step("Claiming ownership")
                    store(ctx).claim(step.module, self, System.currentTimeMillis())
                    propagate(ctx)
                }
                is SyncCore.Step.StartModule -> {
                    Jobs.step("Starting $module here")
                    Config(ctx).setDisabled(step.module, false)
                    ServerService.reconcile(ctx)
                }
                is SyncCore.Step.FlipReplicasToReadOnly -> {
                    Jobs.step("Turning the other phones' copies read-only")
                    for (p in Cluster.instance?.state?.peers().orEmpty()) {
                        if (p.id != self) sendSyncCommand(p.id, step.module, "make-read-only")
                    }
                }
            }
        }
        return null
    }

    /**
     * Flips this phone's folder of [module] to the owner's (read-write) or replica's (read-only)
     * shape, waiting briefly for the engine to come up. False when the engine does not answer —
     * a takeover or take-back must then stop before it claims, never move ownership over a
     * folder it could not prepare.
     */
    private fun flipLocal(ctx: Context, module: String, owner: Boolean): Boolean {
        if (waitEngine(ctx, ENGINE_WAIT_MS) == null) return false
        return applyCommand(ctx, if (owner) "make-read-write" else "make-read-only", module)
    }

    /**
     * Whether this phone's replica of [module] holds everything: Syncthing reports the folder
     * idle with nothing left to pull. An empty or unknown global set never counts as converged —
     * a folder that never synced must not pass the take-back gate.
     */
    private fun folderConverged(ctx: Context, module: String): Boolean {
        val st = rest(ctx)?.folderStatus(SyncCore.folderId(module)) ?: return false
        return st.optString("state") == "idle" && st.optLong("needBytes") == 0L && st.optLong("globalBytes") > 0L
    }

    private fun waitConverged(ctx: Context, module: String, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (folderConverged(ctx, module)) return true
            Thread.sleep(2000)
        }
        return folderConverged(ctx, module)
    }

    // --- module data sizes (cached; the Sync page shows them before seeding) ---------------

    private val sizeCache = ConcurrentHashMap<String, Long>()
    private val sizeTimes = ConcurrentHashMap<String, Long>()

    @Volatile private var sizesBusy = false

    fun sizes(ctx: Context): Map<String, Long> = HashMap(sizeCache)

    /**
     * Refreshes the cached data sizes of installed modules in the background when they are older
     * than [SIZE_TTL_MS]: walking a big appdata folder must never stall the Sync page's GET.
     */
    fun refreshSizesAsync(ctx: Context) {
        if (sizesBusy) return
        val apps = Apps(ctx, Paths(ctx))
        val now = System.currentTimeMillis()
        val stale = apps.installed().filter { now - (sizeTimes[it.id] ?: 0) > SIZE_TTL_MS }
        if (stale.isEmpty()) return
        sizesBusy = true
        propagatePool.execute {
            try {
                // A standby module's meaningful size is its read-only copy, not its dormant local data.
                val standby = standby(ctx)
                for (app in stale) {
                    val owner = standby[app.id]
                    sizeCache[app.id] = SyncCore.dirSize(
                        if (owner == null) apps.dataDir(app.id) else apps.clusterDir(owner, app),
                    )
                    sizeTimes[app.id] = System.currentTimeMillis()
                }
            } finally {
                sizesBusy = false
            }
        }
    }

    // --- cluster awareness for the rest of the dashboard -------------------------------------

    /** The conflict set for this phone (the one-instance rule), from the local registry and member views. */
    fun conflicts(ctx: Context): Set<String> = SyncCore.conflicts(
        selfId(), installedEnabled(ctx),
        Cluster.instance?.state?.peers().orEmpty().map { SyncCore.MemberView(it.id, memberInstalled[it.id].orEmpty()) },
        store(ctx).get(),
    )

    /**
     * The Service Manager's per-module sync awareness for /api/modules: the role plus the owner's
     * name when another phone owns the module. Local reads only (registry file, config, in-memory
     * member views) - that endpoint is polled every 5 s and relayed to peers, so nothing here
     * touches the engine, the network or proot. Modules with [SyncCore.ServiceRole.NONE] are
     * omitted; the dashboard only renders what is present.
     */
    fun serviceSync(ctx: Context): Map<String, JSONObject> {
        val self = selfId()
        if (self.isEmpty()) return emptyMap()
        val selected = selected(ctx)
        val registry = store(ctx).get()
        val conflicted = conflicts(ctx)
        val out = mutableMapOf<String, JSONObject>()
        for (m in registry.records.keys + selected) {
            // Standby = this phone actually holds the owner's read-only copy (the radio points at
            // the owner). A foreign-owned module the user pointed at local data is standalone here.
            val owner = registry.owner(m)
            val standby = owner != null && owner != self && sourceOf(ctx, m) == owner
            val role = SyncCore.serviceRole(self, m in selected, m in conflicted, owner, standby)
            if (role == SyncCore.ServiceRole.NONE) continue
            val o = JSONObject().put("role", role.name.lowercase())
            if (role == SyncCore.ServiceRole.REPLICA || role == SyncCore.ServiceRole.REMOTE) {
                o.put("owner", ownerName(registry.owner(m).orEmpty()))
                o.put("ownerId", registry.owner(m).orEmpty())
            }
            // The dataset this phone runs on: the phone id it stands by on, or null for its own
            // local data (the storage dialog's radio). Local reads only, like everything else here.
            o.put("source", sourceOf(ctx, m))
            out[m] = o
        }
        return out
    }

    // --- the Sync page's status payload -----------------------------------------------------

    /**
     * Everything the Sync page renders in one response: the engine's state, the cluster members,
     * and one entry per installed module with its role, size, replicas' freshness and seeding
     * progress. Read-only and fast — size walking happens in [refreshSizesAsync], never here.
     */
    fun syncStatus(ctx: Context): JSONObject {
        val paths = Paths(ctx)
        val apps = Apps(ctx, paths)
        val cluster = Cluster.instance
        val self = selfId()
        val registry = store(ctx).get()
        val selected = selected(ctx)
        val peers = cluster?.state?.peers().orEmpty()
        refreshSizesAsync(ctx)
        ensureMemberViews(ctx) // best-effort: fills the replica chips' member views over the next load
        val sizes = sizes(ctx)
        val conflicts = conflicts(ctx)
        val engine = rest(ctx)
        val modules = JSONArray()
        for (app in apps.installed()) {
            val owner = registry.owner(app.id)
            val isOwner = self.isEmpty() || owner == null || owner == self
            val syncEnabled = app.id in selected
            // Standby = this phone holds the owner's read-only copy (the radio points at the owner).
            val standby = owner != null && owner != self && sourceOf(ctx, app.id) == owner
            // A conflict surfaces even when nobody selected the module: it is about the
            // one-instance rule (running on two phones), and the Sync page is where it gets resolved.
            val role = when {
                app.id in conflicts -> "conflict"
                !syncEnabled -> "none"
                isOwner -> "owner"
                // A foreign-owned module the user pointed at local data is not replicated here:
                // it runs standalone on this phone's own data, so it has no replica role.
                !standby -> "none"
                else -> "replica"
            }
            val source = sourceOf(ctx, app.id)
            val m = JSONObject()
                .put("id", app.id)
                .put("name", app.name)
                .put("size", sizes[app.id] ?: JSONObject.NULL)
                .put("syncEnabled", syncEnabled)
                .put("role", role)
                .put("installed", true)
                // Shared data page: ownerId routes the module to Shared out (this phone or nobody
                // owns it) or Shared in (another phone does); the two switches are the row state.
                .put("ownerId", owner ?: JSONObject.NULL)
                .put("ownerName", if (owner != null && owner != self) ownerName(owner) else JSONObject.NULL)
                .put("sharing", SyncCore.sharingSwitch(owner, self, syncEnabled))
                .put("availableOffline", SyncCore.availableOfflineSwitch(owner, self, syncEnabled, source))
                // The dataset this phone runs on: the owner phone id it holds a copy of, or null
                // for its own local data (Sync.sourceOf holds the rule).
                .put("source", source ?: JSONObject.NULL)
            if (role == "owner") {
                val reps = JSONArray()
                for (p in peers) {
                    val eid = devices(ctx).get()[p.id] ?: continue // its engine has not answered yet
                    // A member known not to have the module gets a greyed "not installed" chip:
                    // that is the honest reason no data travels to it, instead of a completion
                    // figure that never arrives. An unknown member view keeps the plain chip.
                    val present = memberPresent[p.id]
                    val missing = SyncCore.replicaMissing(present != null, present?.contains(app.id) == true)
                    reps.put(JSONObject()
                        .put("phone", p.name)
                        .put("completion", if (missing) JSONObject.NULL else engine?.completion(SyncCore.folderId(app.id), eid) ?: JSONObject.NULL)
                        .put("installed", !missing))
                }
                m.put("replicas", reps)
            }
            if (role == "replica") {
                val fs = engine?.folderStatus(SyncCore.folderId(app.id))
                val global = fs?.optLong("globalBytes") ?: 0
                val local = fs?.optLong("localBytes") ?: 0
                m.put("seeding", if (global > 0 && local < global)
                    JSONObject().put("pct", (local * 100 / global).toInt()) else JSONObject.NULL)
            }
            modules.put(m)
        }
        // Shared in even when this phone lacks the module: a share must never be invisible here.
        // The row shows greyed out with the owner and a "not installed" reason; installing the
        // module here (or copying it over from the Cluster page) is what makes its data receivable.
        val installedHere = apps.installed().map { it.id }.toSet()
        for (id in SyncCore.sharedInMissing(registry, self, apps.catalog.map { it.id }, installedHere)) {
            val app = apps.catalog.first { it.id == id }
            val owner = registry.owner(id)!!
            modules.put(JSONObject()
                .put("id", id)
                .put("name", app.name)
                .put("size", JSONObject.NULL)
                .put("syncEnabled", false)
                .put("role", "none")
                .put("installed", false)
                .put("ownerId", owner)
                .put("ownerName", ownerName(owner))
                .put("sharing", false)
                .put("availableOffline", false)
                .put("source", JSONObject.NULL))
        }
        val members = JSONArray()
        for (p in peers) members.put(JSONObject().put("id", p.id).put("name", p.name))
        return JSONObject()
            .put("engine", JSONObject()
                .put("state", engineState(ctx))
                .put("version", rest(ctx)?.version() ?: JSONObject.NULL))
            .put("cluster", JSONObject()
                .put("paired", peers.isNotEmpty())
                .put("self", self)
                .put("members", members))
            .put("modules", modules)
    }

    private const val ENGINE_WAIT_MS = 10_000L
    private const val CONVERGENCE_TIMEOUT_MS = 120_000L
    private const val PRESENT_PROBE_MS = 30_000L
    private const val SIZE_TTL_MS = 60_000L
    private const val PROBE_TIMEOUT_MS = 5_000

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

        /** Stores [phoneId]'s engine device id; true when it is new or changed (folders must re-apply). */
        @Synchronized fun set(phoneId: String, engineDeviceId: String): Boolean {
            if (current[phoneId] == engineDeviceId) return false
            current = current + (phoneId to engineDeviceId)
            save()
            return true
        }

        @Synchronized private fun save() {
            val o = JSONObject()
            for ((k, v) in current) o.put(k, v)
            writeDurably(file, o.toString().toByteArray())
        }
    }
}
