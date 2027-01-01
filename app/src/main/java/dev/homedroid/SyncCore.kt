package dev.homedroid

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Pure logic for cluster sync (docs/design/sync.md): the ownership registry with epoch fencing,
 * role and conflict computation, and the takeover/take-back step plans. Zero Android imports, so
 * [SyncCoreTest] exercises the robustness rules directly — every phone applies the same merge
 * rules to the same records and converges on one winner without coordination.
 */
object SyncCore {
    /** Bumped when the on-disk registry format changes; older files are migrated, never dropped. */
    const val REGISTRY_VERSION = 1

    /**
     * Who owns a module. [epoch] only ever grows for a module and that is the fencing: a record
     * with a lower epoch can never supersede a higher one, so a resurrected old owner cannot
     * overwrite the phone that took over while it was gone. [updatedAt] is informational only —
     * wall clocks differ between phones and never decide a merge.
     */
    data class Record(
        val module: String,
        val owner: String,
        val epoch: Long,
        val updatedBy: String,
        val updatedAt: Long,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("module", module).put("owner", owner).put("epoch", epoch)
            .put("updatedBy", updatedBy).put("updatedAt", updatedAt)

        companion object {
            /** null for anything malformed (wrong types, missing fields) — callers skip it. */
            fun fromJson(o: JSONObject?): Record? {
                if (o == null) return null
                return runCatching {
                    Record(
                        module = o.getString("module"),
                        owner = o.getString("owner"),
                        epoch = o.getLong("epoch"),
                        updatedBy = o.getString("updatedBy"),
                        updatedAt = o.getLong("updatedAt"),
                    )
                }.getOrNull()
            }
        }
    }

    /** The registry as one phone sees it: module id → record. Absent means "nobody claimed it yet". */
    data class Registry(val records: Map<String, Record> = emptyMap()) {
        fun record(module: String): Record? = records[module]
        fun owner(module: String): String? = records[module]?.owner
        fun epoch(module: String): Long = records[module]?.epoch ?: 0L

        fun with(record: Record): Registry = Registry(records + (record.module to record))

        fun toJson(): JSONObject = JSONObject()
            .put("version", REGISTRY_VERSION)
            .put("records", JSONObject().apply {
                for ((m, r) in records) put(m, r.toJson())
            })

        companion object {
            /**
             * Lenient: malformed JSON or individual records are skipped, a valid file always loads.
             * An unknown (newer) version still loads what it can — records keep their meaning.
             */
            fun fromJson(text: String?): Registry {
                if (text.isNullOrBlank()) return Registry()
                return runCatching {
                    val root = JSONObject(text)
                    val records = root.optJSONObject("records") ?: JSONObject()
                    val out = mutableMapOf<String, Record>()
                    val names = JSONArray()
                    records.keys().forEach { names.put(it) }
                    for (i in 0 until names.length()) {
                        val m = names.getString(i)
                        Record.fromJson(records.optJSONObject(m))?.let { out[m] = it }
                    }
                    Registry(out)
                }.getOrDefault(Registry())
            }
        }
    }

    /**
     * The merge rule every phone applies to the same pair of records: the higher epoch owns; on
     * equal epochs the lexicographically greater owner (the phone id, deterministic on every
     * phone) wins; identical owner and epoch keeps the newer stamp. Losing records are
     * superseded whole — there is no field-level merging to disagree about.
     */
    fun merge(a: Record?, b: Record?): Record? = when {
        a == null -> b
        b == null -> a
        a.epoch != b.epoch -> if (a.epoch > b.epoch) a else b
        a.owner != b.owner -> if (a.owner > b.owner) a else b
        else -> if (a.updatedAt >= b.updatedAt) a else b
    }

    /** Merging two whole registries record by record; commutative and associative (order-free convergence). */
    fun mergeRegistries(local: Registry, incoming: Registry): Registry {
        val out = local.records.toMutableMap()
        for ((m, inc) in incoming.records) out[m] = merge(out[m], inc) ?: inc
        return Registry(out)
    }

    /**
     * A claim: ownership moves to [claimer] at the next epoch. Deterministic — the clock is a
     * parameter, so the same inputs always produce the same record.
     */
    fun claim(module: String, claimer: String, current: Record?, now: Long): Record =
        Record(module, claimer, (current?.epoch ?: 0L) + 1L, claimer, now)

    /**
     * Whether enabling a module may claim it automatically: only when nobody owns it yet, or this
     * phone already does. Enabling never steals from another phone — moving a module that another
     * phone owns is a takeover, an explicit act with its own steps ([takeoverSteps]).
     */
    fun autoClaimAllowed(module: String, self: String, registry: Registry): Boolean {
        val owner = registry.owner(module) ?: return true
        return owner == self
    }

    /**
     * Modules this phone must not start: the registry gives another phone ownership. An absent
     * record means nobody claimed it — the phone keeps it (a single-phone cluster is unaffected,
     * and a fresh cluster member starts owning what it installs until a claim says otherwise).
     */
    fun ownedElsewhere(self: String, registry: Registry): Set<String> =
        registry.records.values.filter { it.owner != self }.map { it.module }.toSet()

    /**
     * Releases every record owned by [departed] (a phone that left or was removed from the
     * cluster). Its modules become unclaimed — the phones that have them enabled then surface a
     * conflict for the user to resolve, instead of a module owned by a phone that is gone.
     */
    fun releasedBy(registry: Registry, departed: String): Registry =
        Registry(registry.records.filterValues { it.owner != departed })

    /** The Sync page's per-module role. */
    enum class Role { OWNER, REPLICA, CONFLICT, UNSYNCED }

    /** The Service Manager's per-module view of where the module runs in the cluster. */
    enum class ServiceRole { OWNER, REPLICA, REMOTE, CONFLICT, NONE }

    /**
     * The Service Manager's sync awareness, per phone. The Sync page answers "what should this
     * phone do with this module"; the Service Manager answers "why does this card look the way it
     * does", so it also names modules another phone owns even when this phone has not selected
     * them ([REMOTE]) - a stopped card there means standby, not broken. An unpaired phone
     * (empty [self]) is never aware of anything.
     *
     * [standby] is whether this phone actually holds the owner's read-only copy (the storage
     * dialog's data-source radio points at the owner). When the user pointed a foreign-owned
     * module at its own local data the phone does not stand by on it - it runs standalone on its
     * own data - so there is no cluster role to show ([NONE]), not a misleading "Standby".
     */
    fun serviceRole(
        self: String,
        syncEnabled: Boolean,
        conflict: Boolean,
        registryOwner: String?,
        standby: Boolean = true,
    ): ServiceRole = when {
        self.isEmpty() -> ServiceRole.NONE
        conflict -> ServiceRole.CONFLICT
        registryOwner != null && registryOwner != self ->
            if (!standby) ServiceRole.NONE
            else if (syncEnabled) ServiceRole.REPLICA else ServiceRole.REMOTE
        syncEnabled -> ServiceRole.OWNER
        else -> ServiceRole.NONE
    }

    // --- failover: run the shared copy when the owner is gone ---------------------------------

    /** How often an owner phone beats with the modules it runs (ServerService's scheduler). */
    const val BEAT_INTERVAL_MS = 10_000L

    /**
     * How long without a beat before the owner counts as gone: a couple of missed beats, so a
     * single dropped packet never fails a module over. A never-beaten owner is measured from
     * [baseline] (this phone's cluster boot), so a fresh boot does not instantly run everything.
     */
    const val BEAT_GONE_MS = 25_000L

    /**
     * Whether this phone should run a shared-in module on the owner's copy right now. The user
     * opts in per module (the storage dialog's "Shared data from <phone>" option); after that the
     * module runs here as soon as the owner is gone — no recent beat — or an online beat does not
     * include it (the user stopped it there). A never-beaten owner ([lastBeat] <= 0) only counts
     * as gone once [BEAT_GONE_MS] passed the [baseline] (this phone's cluster boot), so a fresh
     * boot never fails a module over before its first beats arrive. It stops again the moment the
     * owner runs it, so the copy never runs twice and registry ownership never changes.
     */
    fun failoverRun(optedIn: Boolean, now: Long, lastBeat: Long, baseline: Long, ownerRunsIt: Boolean): Boolean {
        if (!optedIn) return false
        if (now - maxOf(lastBeat, baseline) > BEAT_GONE_MS) return true // no recent beat: gone
        return lastBeat > 0 && !ownerRunsIt // online, and the module is not running there
    }

    /** An owner's heartbeat: the modules it currently runs. Older peers send nothing at all. */
    fun heartbeatJson(running: Collection<String>): JSONObject =
        JSONObject().put("running", JSONArray(running.toList()))

    /** Whether [owner]'s last beat lists [module] among the modules it runs. */
    fun ownerRunsIt(ownerRunning: Map<String, Set<String>>, owner: String, module: String): Boolean =
        module in ownerRunning[owner].orEmpty()

    /** The running set of a heartbeat body; empty for a malformed one (never fails a module over). */
    fun parseHeartbeat(body: JSONObject?): Set<String> {
        val a = body?.optJSONArray("running") ?: return emptySet()
        return buildSet { for (i in 0 until a.length()) a.optString(i).takeIf { it.isNotEmpty() }?.let(::add) }
    }

    /**
     * Which section of the Shared data page a module belongs to: [OUT] when this phone owns it —
     * or nobody does yet, so sharing it claims it — and [IN] when another phone owns it. A module
     * appears in exactly one section: one owner, the other phones get it as shared-in.
     */
    enum class SharedSection { OUT, IN }

    fun sharedSection(registryOwner: String?, self: String): SharedSection =
        if (!registryOwner.isNullOrEmpty() && registryOwner != self) SharedSection.IN else SharedSection.OUT

    /**
     * The Shared data page's two switches. [sharing] (a shared-out module) is whether this phone
     * replicates the module to the cluster; [availableOffline] (a shared-in module) is whether this
     * phone holds a synced read-only copy of the owner's data — the module itself keeps running
     * only on the owner until the standby copy is allowed to take over.
     */
    fun sharingSwitch(registryOwner: String?, self: String, syncEnabled: Boolean): Boolean =
        syncEnabled && sharedSection(registryOwner, self) == SharedSection.OUT

    fun availableOfflineSwitch(
        registryOwner: String?,
        self: String,
        syncEnabled: Boolean,
        source: String?,
    ): Boolean = sharedSection(registryOwner, self) == SharedSection.IN &&
        syncEnabled && !registryOwner.isNullOrEmpty() && source == registryOwner

    /**
     * Modules the Shared in section shows even though this phone does not have them installed:
     * catalog modules ([candidates], in catalog order) the registry gives to another phone. A
     * share must never be invisible on the receiving phone — the row appears greyed out with the
     * reason, instead of the page silently showing nothing.
     */
    fun sharedInMissing(registry: Registry, self: String, candidates: List<String>, installedIds: Set<String>): List<String> =
        candidates.filter { m ->
            // As Sync.syncStatus's isOwner: a phone without an id yet owns everything it can,
            // so foreign ownership only counts once this phone has one.
            val owner = registry.owner(m)
            self.isNotEmpty() && owner != null && owner != self && m !in installedIds
        }

    /**
     * The owner's replica chip for one member: grey it ("not installed") when the member's cluster
     * view is known and lacks the module — the honest reason no data travels to that phone. An
     * unknown view (a member that has not answered yet) keeps the plain chip, never a false claim.
     */
    fun replicaMissing(presentKnown: Boolean, present: Boolean): Boolean = presentKnown && !present

    /** A cluster phone as far as sync cares: the modules it has installed and enabled. */
    data class MemberView(val id: String, val installedEnabled: Set<String>)

    /**
     * Pairing/upgrade conflicts: a module installed+enabled on two or more phones that the
     * registry does not give to exactly one of them. Nothing is stopped by magic — the user picks
     * the keeper (which is a [claim]) and the loser's module stops after confirmation.
     */
    fun conflicts(
        self: String,
        selfInstalledEnabled: Set<String>,
        members: List<MemberView>,
        registry: Registry,
    ): Set<String> {
        val enabledBy = mutableMapOf<String, MutableSet<String>>()
        fun add(phone: String, set: Set<String>) {
            if (phone.isBlank()) return
            enabledBy.getOrPut(phone) { mutableSetOf() }.addAll(set)
        }
        add(self, selfInstalledEnabled)
        for (m in members) add(m.id, m.installedEnabled)
        return enabledBy.values.flatten().toSet().filter { m ->
            val with = enabledBy.filterValues { m in it }.keys
            with.size >= 2 && run {
                val owner = registry.owner(m)
                owner == null || owner !in with
            }
        }.toSet()
    }

    /** One step of a takeover or take-back; the coordinator executes the list in order. */
    sealed class Step {
        /** Ask the current owner to stop its module and release ownership (skipped when unreachable). */
        data class Handoff(val module: String) : Step()
        /** Wait until this phone's replica holds every write of the current owner (Syncthing convergence). */
        data class WaitForConvergence(val module: String) : Step()
        /** Flip this phone's folder to read-write so the module can run on it. */
        data class MakeReadWrite(val module: String) : Step()
        /** Claim ownership locally (epoch++) and push the registry to the members. */
        data class Claim(val module: String, val epoch: Long) : Step()
        /** Start the module here (a reconcile with the new ownership). */
        data class StartModule(val module: String) : Step()
        /** Tell the other members to make their folders read-only receivers of the new owner. */
        data class FlipReplicasToReadOnly(val module: String) : Step()
    }

    /**
     * Manual takeover (phase 1): hand off gracefully when the old owner answers, then flip,
     * claim, start and re-point the replicas. When the old owner is unreachable the handoff is
     * skipped — proceeding is the takeover; the epoch claim is what fences the old owner later.
     */
    fun takeoverSteps(
        module: String,
        oldOwner: String?,
        self: String,
        oldOwnerReachable: Boolean,
        nextEpoch: Long,
    ): List<Step> = buildList {
        if (oldOwner != null && oldOwner != self && oldOwnerReachable) add(Step.Handoff(module))
        add(Step.MakeReadWrite(module))
        add(Step.Claim(module, nextEpoch))
        add(Step.StartModule(module))
        add(Step.FlipReplicasToReadOnly(module))
    }

    /**
     * Take-back steps: the current owner stops and releases first, the candidate waits for
     * convergence, then flips its folder read-write, claims, starts and re-points the replicas.
     * Ownership never moves before the data has — and never over a folder this phone could not
     * prepare, which is why the flip comes before the claim (like a takeover's).
     */
    fun takebackSteps(module: String, nextEpoch: Long): List<Step> = buildList {
        add(Step.Handoff(module))
        add(Step.WaitForConvergence(module))
        add(Step.MakeReadWrite(module))
        add(Step.Claim(module, nextEpoch))
        add(Step.StartModule(module))
        add(Step.FlipReplicasToReadOnly(module))
    }

    /**
     * The take-back gate: it is allowed only when the candidate's replica has converged (every
     * write of the current owner has arrived) and the current owner is reachable (it must stop
     * its module before ownership moves). Refusing is the safe default.
     */
    fun takebackAllowed(converged: Boolean, currentOwnerReachable: Boolean): Boolean =
        converged && currentOwnerReachable

    /** The hidden Syncthing runs while at least one module is selected for sync, and stops when none is. */
    fun engineDesired(syncedModuleCount: Int): Boolean = syncedModuleCount > 0

    /** The Syncthing folder id of a module's data folder; the label is what the user sees in its UI. */
    fun folderId(module: String) = "homedroid-$module"
    fun folderLabel(moduleName: String) = "Homedroid sync: $moduleName"

    /** Total size of the files under [dir], in bytes; unreadable entries count as zero, never fail. */
    fun dirSize(dir: File): Long {
        var total = 0L
        fun walk(f: File) {
            for (x in f.listFiles() ?: return) if (x.isDirectory) walk(x) else total += x.length()
        }
        walk(dir)
        return total
    }
}
