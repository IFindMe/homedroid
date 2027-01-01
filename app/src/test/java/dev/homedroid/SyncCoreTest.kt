package dev.homedroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The robustness rules of cluster sync (docs/design/sync.md), tested directly: epoch fencing,
 * order-free registry convergence, conflict detection and the takeover/take-back plans.
 */
class SyncCoreTest {
    private fun rec(module: String, owner: String, epoch: Long, by: String = owner, at: Long = 0L) =
        SyncCore.Record(module, owner, epoch, by, at)

    // ---- merge / fencing -------------------------------------------------------------------------

    @Test fun higherEpochAlwaysWins() {
        val old = rec("vaultwarden", "phoneA", 3)
        val newer = rec("vaultwarden", "phoneB", 4)
        assertEquals(newer, SyncCore.merge(old, newer))
        assertEquals(newer, SyncCore.merge(newer, old)) // order-free
    }

    @Test fun equalEpochTieBreaksOnTheGreaterOwner() {
        val a = rec("m", "phoneA", 5)
        val b = rec("m", "phoneB", 5)
        assertEquals(b, SyncCore.merge(a, b))
        assertEquals(b, SyncCore.merge(b, a)) // the same winner on every phone, whichever arrives first
        val z = rec("m", "phoneZ", 5)
        assertEquals(z, SyncCore.merge(b, z))
    }

    @Test fun sameOwnerAndEpochKeepsTheNewerStamp() {
        val older = rec("m", "phoneA", 5, at = 100)
        val newer = rec("m", "phoneA", 5, at = 200)
        assertEquals(newer, SyncCore.merge(older, newer))
        assertEquals(newer, SyncCore.merge(newer, older))
    }

    @Test fun mergeHandlesNulls() {
        val r = rec("m", "phoneA", 1)
        assertEquals(r, SyncCore.merge(null, r))
        assertEquals(r, SyncCore.merge(r, null))
        assertNull(SyncCore.merge(null, null))
    }

    @Test fun registriesConvergeInAnyMergeOrder() {
        // Three phones each hold a partial view; however the records are merged, every phone ends
        // up with the same registry (the fencing winner), which is what makes the system robust.
        val a1 = rec("m1", "phoneA", 1)
        val b2 = rec("m2", "phoneB", 2)
        val c3 = rec("m3", "phoneC", 3)
        val a4 = rec("m1", "phoneA", 4) // phoneA takes m1 over again later
        val views = listOf(
            SyncCore.Registry(mapOf("m1" to a1, "m2" to b2)),
            SyncCore.Registry(mapOf("m2" to b2, "m3" to c3)),
            SyncCore.Registry(mapOf("m1" to a4, "m3" to c3)),
        )
        var merged = views[0]
        for (v in views.drop(1)) merged = SyncCore.mergeRegistries(merged, v)
        assertEquals(4L, merged.epoch("m1"))
        assertEquals("phoneA", merged.owner("m1"))
        assertEquals("phoneB", merged.owner("m2"))
        assertEquals("phoneC", merged.owner("m3"))
        // A stale record never resurrects: merging the old view back in changes nothing.
        val withStale = SyncCore.mergeRegistries(merged, SyncCore.Registry(mapOf("m1" to a1)))
        assertEquals(merged, withStale)
    }

    @Test fun claimMovesOwnershipAtTheNextEpochAndIsDeterministic() {
        val current = rec("m", "phoneA", 7)
        val c1 = SyncCore.claim("m", "phoneB", current, now = 12345L)
        assertEquals("phoneB", c1.owner)
        assertEquals(8L, c1.epoch)
        assertEquals("phoneB", c1.updatedBy)
        assertEquals(12345L, c1.updatedAt)
        assertEquals(c1, SyncCore.claim("m", "phoneB", current, now = 12345L)) // same inputs, same record
        // First claim ever: epoch 1.
        assertEquals(1L, SyncCore.claim("m", "phoneC", null, now = 0L).epoch)
    }

    @Test fun autoClaimNeverStealsFromAnotherPhone() {
        val reg = SyncCore.Registry(mapOf("m" to rec("m", "phoneA", 3)))
        // Unclaimed: anyone enabling it claims it.
        assertTrue(SyncCore.autoClaimAllowed("free", "phoneB", reg))
        // Already mine: re-enabling keeps the claim.
        assertTrue(SyncCore.autoClaimAllowed("m", "phoneA", reg))
        // Someone else's: enabling it here is blocked; moving it is a takeover.
        assertFalse(SyncCore.autoClaimAllowed("m", "phoneB", reg))
    }

    // ---- ownership filter --------------------------------------------------------------------------

    @Test fun noRegistryMeansThePhoneOwnsEverything() {
        val excluded = SyncCore.ownedElsewhere("phoneA", SyncCore.Registry())
        assertTrue(excluded.isEmpty()) // a single-phone cluster is untouched by the rule
    }

    @Test fun modulesOwnedByAnotherPhoneAreExcluded() {
        val reg = SyncCore.Registry(mapOf(
            "vaultwarden" to rec("vaultwarden", "phoneB", 2),
            "jellyfin" to rec("jellyfin", "phoneA", 1),
        ))
        val excluded = SyncCore.ownedElsewhere("phoneA", reg)
        assertEquals(setOf("vaultwarden"), excluded)
    }

    @Test fun aDepartingPhoneReleasesItsRecords() {
        val reg = SyncCore.Registry(mapOf(
            "vaultwarden" to rec("vaultwarden", "phoneGone", 4),
            "jellyfin" to rec("jellyfin", "phoneA", 1),
        ))
        val released = SyncCore.releasedBy(reg, "phoneGone")
        assertNull(released.record("vaultwarden")) // unclaimed: the enabled phones will conflict-resolve it
        assertEquals("phoneA", released.owner("jellyfin")) // everybody else's ownership survives
    }

    // ---- conflicts ---------------------------------------------------------------------------------

    @Test fun twoPhonesWithTheSameModuleConflictUntilResolved() {
        val members = listOf(SyncCore.MemberView("phoneB", setOf("vaultwarden", "jellyfin")))
        val conflicts = SyncCore.conflicts("phoneA", setOf("vaultwarden", "mosquitto"), members, SyncCore.Registry())
        assertEquals(setOf("vaultwarden"), conflicts) // jellyfin only on B, mosquitto only on A
    }

    @Test fun aRegistryOwnerAmongTheEnabledPhonesIsNoConflict() {
        val members = listOf(SyncCore.MemberView("phoneB", setOf("vaultwarden")))
        val reg = SyncCore.Registry(mapOf("vaultwarden" to rec("vaultwarden", "phoneB", 1)))
        assertTrue(SyncCore.conflicts("phoneA", setOf("vaultwarden"), members, reg).isEmpty())
    }

    @Test fun anOwnerOutsideTheEnabledSetIsAConflict() {
        // The registry gives the module to a phone that does not have it enabled: the two enabled
        // phones still disagree with the registry, so the user must resolve it.
        val members = listOf(SyncCore.MemberView("phoneB", setOf("vaultwarden")))
        val reg = SyncCore.Registry(mapOf("vaultwarden" to rec("vaultwarden", "phoneC", 1)))
        assertEquals(setOf("vaultwarden"), SyncCore.conflicts("phoneA", setOf("vaultwarden"), members, reg))
    }

    @Test fun conflictResolutionIsAClaim() {
        val resolved = SyncCore.claim("vaultwarden", "phoneB", null, now = 1L)
        assertEquals("phoneB", resolved.owner)
        assertEquals(1L, resolved.epoch)
    }

    @Test fun blankMemberIdsAreIgnored() {
        val members = listOf(SyncCore.MemberView("", setOf("vaultwarden")))
        assertTrue(SyncCore.conflicts("phoneA", setOf("vaultwarden"), members, SyncCore.Registry()).isEmpty())
    }

    // ---- takeover / take-back -----------------------------------------------------------------------

    @Test fun takeoverWithAReachableOwnerHandsOffFirst() {
        val steps = SyncCore.takeoverSteps("vaultwarden", oldOwner = "phoneA", self = "phoneB", oldOwnerReachable = true, nextEpoch = 9)
        assertEquals(listOf(
            SyncCore.Step.Handoff("vaultwarden"),
            SyncCore.Step.MakeReadWrite("vaultwarden"),
            SyncCore.Step.Claim("vaultwarden", 9),
            SyncCore.Step.StartModule("vaultwarden"),
            SyncCore.Step.FlipReplicasToReadOnly("vaultwarden"),
        ), steps)
    }

    @Test fun takeoverWithAnUnreachableOwnerSkipsTheHandoff() {
        val steps = SyncCore.takeoverSteps("vaultwarden", oldOwner = "phoneA", self = "phoneB", oldOwnerReachable = false, nextEpoch = 9)
        assertFalse(steps.any { it is SyncCore.Step.Handoff })
        assertEquals(SyncCore.Step.MakeReadWrite("vaultwarden"), steps.first())
    }

    @Test fun takeoverNeverHandsOffToSelf() {
        val steps = SyncCore.takeoverSteps("m", oldOwner = "phoneA", self = "phoneA", oldOwnerReachable = true, nextEpoch = 2)
        assertFalse(steps.any { it is SyncCore.Step.Handoff })
    }

    @Test fun takebackWaitsForConvergenceBeforeClaiming() {
        val steps = SyncCore.takebackSteps("vaultwarden", nextEpoch = 11)
        assertEquals(listOf(
            SyncCore.Step.Handoff("vaultwarden"),
            SyncCore.Step.WaitForConvergence("vaultwarden"),
            SyncCore.Step.MakeReadWrite("vaultwarden"),
            SyncCore.Step.Claim("vaultwarden", 11),
            SyncCore.Step.StartModule("vaultwarden"),
            SyncCore.Step.FlipReplicasToReadOnly("vaultwarden"),
        ), steps)
    }

    @Test fun takebackIsRefusedUnlessConvergedAndOwnerReachable() {
        assertTrue(SyncCore.takebackAllowed(converged = true, currentOwnerReachable = true))
        assertFalse(SyncCore.takebackAllowed(converged = false, currentOwnerReachable = true))
        assertFalse(SyncCore.takebackAllowed(converged = true, currentOwnerReachable = false))
        assertFalse(SyncCore.takebackAllowed(converged = false, currentOwnerReachable = false))
    }

    // ---- registry persistence ------------------------------------------------------------------------

    @Test fun registryJsonRoundTrips() {
        val reg = SyncCore.Registry(mapOf(
            "vaultwarden" to rec("vaultwarden", "phoneB", 3, by = "phoneB", at = 99L),
            "jellyfin" to rec("jellyfin", "phoneA", 1),
        ))
        val loaded = SyncCore.Registry.fromJson(reg.toJson().toString())
        assertEquals(reg, loaded)
    }

    @Test fun malformedRegistryFilesLoadAsEmptyOrPartialNeverThrow() {
        assertEquals(SyncCore.Registry(), SyncCore.Registry.fromJson(null))
        assertEquals(SyncCore.Registry(), SyncCore.Registry.fromJson(""))
        assertEquals(SyncCore.Registry(), SyncCore.Registry.fromJson("not json at all"))
        assertEquals(SyncCore.Registry(), SyncCore.Registry.fromJson("{}"))
        // One malformed record among good ones: the good one survives, the bad one is skipped.
        val mixed = """{"version":1,"records":{
            "good":{"module":"good","owner":"phoneA","epoch":1,"updatedBy":"phoneA","updatedAt":2},
            "bad":{"module":"bad","owner":42},
            "worse":"nonsense"}}"""
        val loaded = SyncCore.Registry.fromJson(mixed)
        assertEquals(1, loaded.records.size)
        assertNotNull(loaded.record("good"))
        assertNull(loaded.record("bad"))
    }

    @Test fun aNewerVersionStillLoadsWhatItCan() {
        val reg = SyncCore.Registry(mapOf("m" to rec("m", "phoneA", 2)))
        val text = reg.toJson().put("version", SyncCore.REGISTRY_VERSION + 1).toString()
        assertEquals(reg, SyncCore.Registry.fromJson(text))
    }

    // ---- engine lifecycle ----------------------------------------------------------------------------

    @Test fun theEngineRunsOnlyWhileSomethingSyncs() {
        assertFalse(SyncCore.engineDesired(0))
        assertTrue(SyncCore.engineDesired(1))
        assertTrue(SyncCore.engineDesired(5))
    }

    @Test fun folderNamingIsStable() {
        assertEquals("homedroid-vaultwarden", SyncCore.folderId("vaultwarden"))
        assertEquals("Homedroid sync: Vaultwarden", SyncCore.folderLabel("Vaultwarden"))
    }

    // ---- data sizes ----------------------------------------------------------------------------

    @Test fun dirSizeSumsFilesAtEveryDepthAndNeverFails() {
        val dir = java.nio.file.Files.createTempDirectory("syncsize").toFile()
        try {
            // A directory that does not exist (or is empty) is zero, never an error.
            assertEquals(0L, SyncCore.dirSize(java.io.File(dir, "missing")))
            assertEquals(0L, SyncCore.dirSize(dir))
            java.io.File(dir, "a.txt").writeText("12345")
            val sub = java.io.File(dir, "sub").apply { mkdirs() }
            java.io.File(sub, "b.bin").writeText("1234567")
            assertEquals(12L, SyncCore.dirSize(dir)) // 5 + 7 across the two levels
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun serviceRoleNamesWhereEachModuleRuns() {
        // An unpaired phone is never aware of anything.
        assertEquals(SyncCore.ServiceRole.NONE, SyncCore.serviceRole("", true, false, "other"))
        // A conflict outranks everything: it is about the one-instance rule, not the selection.
        assertEquals(
            SyncCore.ServiceRole.CONFLICT,
            SyncCore.serviceRole("self", false, true, "other"),
        )
        // The owner sees itself as owner only while it selects the module for sync.
        assertEquals(SyncCore.ServiceRole.OWNER, SyncCore.serviceRole("self", true, false, "self"))
        assertEquals(SyncCore.ServiceRole.NONE, SyncCore.serviceRole("self", false, false, "self"))
        assertEquals(SyncCore.ServiceRole.NONE, SyncCore.serviceRole("self", false, false, null))
        // Another phone owns it: a selected phone is a standby replica, an unselected one is remote.
        assertEquals(SyncCore.ServiceRole.REPLICA, SyncCore.serviceRole("self", true, false, "other"))
        assertEquals(SyncCore.ServiceRole.REMOTE, SyncCore.serviceRole("self", false, false, "other"))
        // Pointing a foreign-owned module at local data (standby=false) means this phone runs it
        // standalone on its own data — there is no cluster role, not a misleading "Standby".
        assertEquals(SyncCore.ServiceRole.NONE, SyncCore.serviceRole("self", true, false, "other", standby = false))
        assertEquals(SyncCore.ServiceRole.NONE, SyncCore.serviceRole("self", false, false, "other", standby = false))
        // standby only matters for a foreign owner; the phone's own modules are unaffected.
        assertEquals(SyncCore.ServiceRole.OWNER, SyncCore.serviceRole("self", true, false, "self", standby = false))
    }

    @Test fun sharedSectionRoutesEachModuleToExactlyOneSection() {
        // Nobody owns it yet: shared-out, so sharing it claims it here.
        assertEquals(SyncCore.SharedSection.OUT, SyncCore.sharedSection(null, "self"))
        // This phone owns it: shared-out.
        assertEquals(SyncCore.SharedSection.OUT, SyncCore.sharedSection("self", "self"))
        // Another phone owns it: shared-in, even when this phone replicates it.
        assertEquals(SyncCore.SharedSection.IN, SyncCore.sharedSection("other", "self"))
        // An unpaired phone (empty self) sees foreign ownership only when there is a registry owner.
        assertEquals(SyncCore.SharedSection.OUT, SyncCore.sharedSection("", "self"))
    }

    @Test fun sharingAndOfflineSwitchesAreIndependentPerSection() {
        // Shared out: the sharing switch is the selection; available-offline never applies.
        assertTrue(SyncCore.sharingSwitch(null, "self", true))
        assertFalse(SyncCore.sharingSwitch("self", "self", false))
        assertFalse(SyncCore.availableOfflineSwitch(null, "self", true, null))
        assertFalse(SyncCore.availableOfflineSwitch("self", "self", true, "self"))
        // Shared in: available-offline needs selection AND the source pointing at the owner.
        assertTrue(SyncCore.availableOfflineSwitch("other", "self", true, "other"))
        assertFalse(SyncCore.availableOfflineSwitch("other", "self", false, "other")) // not selected
        assertFalse(SyncCore.availableOfflineSwitch("other", "self", true, null)) // local data
        assertFalse(SyncCore.availableOfflineSwitch("other", "self", true, "third")) // stale source
        assertFalse(SyncCore.sharingSwitch("other", "self", true)) // shared-in is never shared-out
    }

    @Test fun sharedInMissingListsForeignOwnedModulesThisPhoneLacks() {
        fun record(module: String, owner: String) =
            SyncCore.Record(module, owner, epoch = 1, updatedBy = owner, updatedAt = 0)
        val registry = SyncCore.Registry(mapOf(
            "wgeasy" to record("wgeasy", "other"),   // shared from another phone, not installed here
            "jellyfin" to record("jellyfin", "self"), // owned here — shared out, never a missing row
            "adguard" to record("adguard", "other"),  // foreign-owned but installed here — normal row
            "gone" to record("gone", "other"),        // no longer in the catalog — not a row
        ))
        val catalog = listOf("wgeasy", "jellyfin", "adguard", "frigate") // "gone" left the catalog
        // Catalog order is kept; only foreign-owned, not-installed, in-catalog modules qualify.
        assertEquals(
            listOf("wgeasy"),
            SyncCore.sharedInMissing(registry, "self", catalog, installedIds = setOf("jellyfin", "adguard")),
        )
        // An unpaired phone (empty self) sees no foreign ownership, so nothing is missing.
        assertEquals(emptyList<String>(), SyncCore.sharedInMissing(registry, "", catalog, emptySet()))
        // With nothing installed here, every foreign-owned catalog module is a missing row.
        assertEquals(listOf("wgeasy", "adguard"), SyncCore.sharedInMissing(registry, "self", catalog, emptySet()))
    }

    @Test fun replicaChipGreysOnlyKnownMissingMembers() {
        // Known view without the module: grey it — the honest reason no data travels there.
        assertTrue(SyncCore.replicaMissing(presentKnown = true, present = false))
        // Known view with the module, and an unknown view (member has not answered): plain chip.
        assertFalse(SyncCore.replicaMissing(presentKnown = true, present = true))
        assertFalse(SyncCore.replicaMissing(presentKnown = false, present = false))
    }

    // ---- failover: run the shared copy when the owner is gone --------------------------------------

    @Test fun failoverRunsOnlyWithTheOptionOn() {
        // The owner is gone, but the user never picked the shared-data option: stay stopped.
        assertFalse(SyncCore.failoverRun(optedIn = false, now = 100_000, lastBeat = 0, baseline = 0, ownerRunsIt = false))
        assertFalse(SyncCore.failoverRun(optedIn = false, now = 100_000, lastBeat = 0, baseline = 0, ownerRunsIt = true))
    }

    @Test fun failoverRunsWhenTheOwnerIsGoneOrNotRunningTheModule() {
        // A recent beat with the module in it: the owner serves it — stay stopped.
        assertFalse(SyncCore.failoverRun(optedIn = true, now = 10_000, lastBeat = 8_000, baseline = 0, ownerRunsIt = true))
        // The owner is online but stopped the module there: run here on the copy.
        assertTrue(SyncCore.failoverRun(optedIn = true, now = 10_000, lastBeat = 8_000, baseline = 0, ownerRunsIt = false))
        // No beat for longer than the gone window: the owner is gone — run here.
        assertTrue(SyncCore.failoverRun(optedIn = true, now = SyncCore.BEAT_GONE_MS + 1, lastBeat = 0, baseline = 0, ownerRunsIt = true))
        // Exactly at the window boundary is still "here": one millisecond more is gone.
        assertFalse(SyncCore.failoverRun(optedIn = true, now = SyncCore.BEAT_GONE_MS, lastBeat = 0, baseline = 0, ownerRunsIt = true))
        assertTrue(SyncCore.failoverRun(optedIn = true, now = SyncCore.BEAT_GONE_MS + 1, lastBeat = 0, baseline = 0, ownerRunsIt = true))
    }

    @Test fun aNeverBeatenOwnerIsMeasuredFromTheClusterBoot() {
        // Fresh boot, owner never beaten (its beats have not arrived yet): stay stopped even
        // though the last known running set is empty — failing over here would run twice.
        assertFalse(SyncCore.failoverRun(optedIn = true, now = 5_000, lastBeat = 0, baseline = 0, ownerRunsIt = false))
        // The same phone long after its boot: a silent owner is gone.
        assertTrue(SyncCore.failoverRun(optedIn = true, now = SyncCore.BEAT_GONE_MS + 1, lastBeat = 0, baseline = 0, ownerRunsIt = false))
        // The later of beat and baseline wins: a beat older than the boot still measures from the boot.
        assertFalse(SyncCore.failoverRun(optedIn = true, now = 20_000, lastBeat = 1_000, baseline = 15_000, ownerRunsIt = true))
    }

    @Test fun heartbeatCarriesTheRunningSetAndToleratesGarbage() {
        val beat = SyncCore.heartbeatJson(listOf("jellyfin", "mosquitto"))
        assertEquals(setOf("jellyfin", "mosquitto"), SyncCore.parseHeartbeat(beat))
        // An empty set is a valid beat (the owner is up but runs none of them); malformed bodies
        // parse as empty — never as a crash, and an empty set fails modules over, which is safe.
        assertEquals(setOf<String>(), SyncCore.parseHeartbeat(SyncCore.heartbeatJson(emptyList())))
        assertEquals(setOf<String>(), SyncCore.parseHeartbeat(null))
        assertEquals(setOf<String>(), SyncCore.parseHeartbeat(org.json.JSONObject().put("running", "not-an-array")))
        // Null and empty entries are skipped; the real ids survive.
        assertEquals(setOf("a", "b"), SyncCore.parseHeartbeat(org.json.JSONObject("""{"running": ["a", "", null, "b"]}""")))
    }

    @Test fun ownerRunsLooksTheModuleUpInThatOwnersBeat() {
        val beats = mapOf("phoneB" to setOf("jellyfin", "mosquitto"))
        // The module in the owner's beat — and not the owner's own id (the lookup is per module).
        assertTrue(SyncCore.ownerRunsIt(beats, "phoneB", "jellyfin"))
        assertFalse(SyncCore.ownerRunsIt(beats, "phoneB", "vaultwarden"))
        assertFalse(SyncCore.ownerRunsIt(beats, "phoneB", "phoneB"))
        // An owner without a beat, or an empty beat, runs nothing.
        assertFalse(SyncCore.ownerRunsIt(beats, "phoneC", "jellyfin"))
        assertFalse(SyncCore.ownerRunsIt(mapOf("phoneB" to emptySet()), "phoneB", "jellyfin"))
        assertFalse(SyncCore.ownerRunsIt(emptyMap(), "phoneB", "jellyfin"))
    }
}
