package dev.homedroid

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * Hotspot routing (root): routes the Hotspot's clients through the phone (forwarding,
 * NAT, policy routing, DNS). The commands and the parsing of
 * `ip rule` / `ip route` are in [RootHotspotRoutingCore]. The group's interface name is dynamic, so
 * [Hotspot] calls [Root.refresh] when the group comes up or goes down, and apply waits (and does
 * nothing) while there is no group.
 */
object RootHotspotRouting : RootFeature {
    override val id = "hotspot-routing"

    /** What is in force on the phone, or null while nothing is. */
    @Volatile private var applied: RootHotspotRoutingCore.Plan? = null
    @Volatile private var shown: JSONObject = RootHotspotRoutingCore.statusJson("waiting", null)

    /** Exists while this feature is the one that switched IPv4 forwarding on, so revert only turns off what it turned on. */
    private fun marker(ctx: Context) = File(ctx.filesDir, "root-hotspot-forwarding").path

    /**
     * Whether another feature needs the forwarding switch: wg-easy's run script turns
     * [RootHotspotRoutingCore.FORWARD_FILE] on at startup (neither wg-quick nor wg-easy does it),
     * so while wg-easy can run a revert must not switch it off — its clients would silently lose
     * routing. wg-easy only runs with the chroot root feature ([AppDef.requiresChroot]): with the
     * feature off it stays stopped and nothing needs forwarding, so a revert may clear it (and
     * wg-easy's own run script turns it back on whenever it does start). The marker stays, so a
     * later revert (once wg-easy is gone) still turns off what this feature switched on.
     */
    private fun forwardingKept(ctx: Context) =
        File(ctx.filesDir, "apps/wgeasy").exists() && !Config(ctx).isDisabled("wgeasy") &&
            Config(ctx).rootFeatureEnabled(RootChroot.id)

    override fun apply(ctx: Context, shell: RootShell, settings: JSONObject): RootCore.Outcome {
        val group = Hotspot.get(ctx).groupInterface()
        if (group == null) {
            // No group (the hotspot is off, starting or has failed): nothing to route. Clean up if a group went away.
            if (applied != null) { val r = shell.run(RootHotspotRoutingCore.revertScript(marker(ctx), forwardingKept(ctx)), RootCore.COMMAND_TIMEOUT_MS); if (r.ok) applied = null }
            shown = RootHotspotRoutingCore.statusJson("waiting", null)
            return RootCore.Outcome.OK
        }
        val (iface, address) = group
        val probeRun = shell.run(RootHotspotRoutingCore.probeScript(), RootCore.COMMAND_TIMEOUT_MS)
        if (!probeRun.ok) return RootCore.Outcome.of(probeRun.code, probeRun.output)
        val probe = RootHotspotRoutingCore.parseProbe(probeRun.output)
        val up = RootHotspotRoutingCore.upstream(probe.routes, probe.rules, iface, Config(ctx).hotspotShareVpn)
        if (up == null) {
            shown = RootHotspotRoutingCore.statusJson("no_upstream", null)
            return RootCore.Outcome.failed("The phone has no network to route through (is its Wi-Fi connected?)")
        }
        val adguard = java.io.File(ctx.filesDir, "apps/adguard").exists() && !Config(ctx).isDisabled("adguard")
        val pihole = java.io.File(ctx.filesDir, "apps/pihole").exists() && !Config(ctx).isDisabled("pihole")
        // Pi-hole binds the real port 53 only under the chroot root feature — the same decision the
        // daemon launcher makes (Alpine rootfs, no System V IPC, feature active); under proot it is
        // on 1053 like AdGuard.
        val piholeOn53 = pihole && Alpine(ctx, Paths(ctx)).installed && RootChroot.wants(ctx, "pihole", true, false)
        val dns = RootHotspotRoutingCore.dnsTarget(adguard, pihole, piholeOn53, address, up, probe.dns)
        val plan = RootHotspotRoutingCore.plan(iface, address, up, dns)
            ?: return RootCore.Outcome.failed("The Wi-Fi network has an unexpected address: $address")
        if (plan == applied && probe.rulesInPlace && probe.forwarding == true) {
            shown = RootHotspotRoutingCore.statusJson("routing", plan)
            return RootCore.Outcome.OK
        }
        val r = shell.run(RootHotspotRoutingCore.applyScript(plan, marker(ctx)), RootCore.COMMAND_TIMEOUT_MS)
        if (!r.ok) { applied = null; return RootCore.Outcome.of(r.code, r.output) }
        applied = plan
        shown = RootHotspotRoutingCore.statusJson("routing", plan)
        return RootCore.Outcome.OK
    }

    override fun revert(ctx: Context, shell: RootShell, settings: JSONObject): RootCore.Outcome {
        val r = shell.run(RootHotspotRoutingCore.revertScript(marker(ctx), forwardingKept(ctx)), RootCore.COMMAND_TIMEOUT_MS)
        applied = null
        shown = RootHotspotRoutingCore.statusJson("waiting", null)
        return if (r.ok) RootCore.Outcome.OK else RootCore.Outcome.of(r.code, r.output)
    }

    override fun status(ctx: Context, settings: JSONObject): JSONObject = JSONObject(shown.toString())
}
