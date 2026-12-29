package dev.homedroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RootHotspotRoutingCoreTest {
    private fun fixture(name: String) = javaClass.classLoader!!.getResource("root-net/$name")!!.readText()
    private val routes get() = fixture("ip-route-show-table-all.txt")
    private val rules get() = fixture("ip-rule.txt")
    private val wlan = RootHotspotRoutingCore.Upstream("wlan0", "wlan0", "192.168.10.1")

    @Test fun findsTheWifiTableFromARealPhone() {
        // Captured on a Galaxy S9+ running Android 15 (Wi-Fi connected, no mobile data).
        val defaults = RootHotspotRoutingCore.defaultRoutes(routes)
        assertEquals(listOf("dummy0", "wlan0"), defaults.map { it.iface })
        assertEquals(wlan, RootHotspotRoutingCore.upstream(routes, rules, "p2p-wlan0-0"))
        assertEquals("wlan0", RootHotspotRoutingCore.tableFromRules(rules, "wlan0"))
        assertNull(RootHotspotRoutingCore.tableFromRules(rules, "rmnet0"))
    }

    @Test fun prefersWifiOverMobileDataAndSkipsTheGroup() {
        val r = """
            default dev rmnet1 table 1018 proto static scope link
            default via 10.9.8.1 dev tun0 table 1020 proto static
            default via 192.168.10.1 dev wlan0 table 1017 proto static
            default via 192.168.49.9 dev p2p-wlan0-0 table 1030 proto static
        """.trimIndent()
        assertEquals(RootHotspotRoutingCore.Upstream("wlan0", "1017", "192.168.10.1"), RootHotspotRoutingCore.upstream(r, "", "p2p-wlan0-0"))
        val mobile = "default dev rmnet1 table 1018 proto static scope link\ndefault dev dummy0 table dummy0 proto static scope link\n"
        assertEquals(RootHotspotRoutingCore.Upstream("rmnet1", "1018", null), RootHotspotRoutingCore.upstream(mobile, "", "p2p0"))
    }

    @Test fun pppoeWinsOverWifiAndEthernet() {
        // A ppp0 default route is a PPPoE login the user set up on purpose: it beats Wi-Fi and Ethernet.
        val r = """
            default via 192.168.10.1 dev wlan0 table 1017 proto static
            default dev eth0 table 1016 proto static scope link
            default dev ppp0 table 1015 proto static scope link
        """.trimIndent()
        assertEquals(RootHotspotRoutingCore.Upstream("ppp0", "1015", null), RootHotspotRoutingCore.upstream(r, "", "p2p-wlan0-0"))
        // Without the session, Wi-Fi still beats Ethernet as before.
        val noPpp = "default via 192.168.10.1 dev wlan0 table 1017 proto static\ndefault dev eth0 table 1016 proto static scope link\n"
        assertEquals(RootHotspotRoutingCore.Upstream("wlan0", "1017", "192.168.10.1"), RootHotspotRoutingCore.upstream(noPpp, "", "p2p0"))
    }

    @Test fun shareVpnPrefersTheVpnTunnelAndFallsBack() {
        val r = """
            default via 10.9.8.1 dev tun0 table 1020 proto static
            default via 192.168.10.1 dev wlan0 table 1017 proto static
        """.trimIndent()
        assertEquals(RootHotspotRoutingCore.Upstream("tun0", "1020", "10.9.8.1"), RootHotspotRoutingCore.upstream(r, "", "p2p0", shareVpn = true))
        // Without the flag the tunnel never counts.
        assertEquals(RootHotspotRoutingCore.Upstream("wlan0", "1017", "192.168.10.1"), RootHotspotRoutingCore.upstream(r, "", "p2p0"))
        // Share on but no VPN route: fall back to the normal upstream.
        assertEquals(RootHotspotRoutingCore.Upstream("wlan0", "1017", "192.168.10.1"), RootHotspotRoutingCore.upstream("default via 192.168.10.1 dev wlan0 table 1017 proto static\n", "", "p2p0", shareVpn = true))
        // A Tailscale exit-node route counts as a VPN upstream too.
        val ts = "default via 100.100.1.1 dev tailscale0 table 52 proto static\ndefault via 192.168.10.1 dev wlan0 table 1017 proto static\n"
        assertEquals(RootHotspotRoutingCore.Upstream("tailscale0", "52", "100.100.1.1"), RootHotspotRoutingCore.upstream(ts, "", "p2p0", shareVpn = true))
    }

    @Test fun noNetworkMeansNoUpstream() {
        assertNull(RootHotspotRoutingCore.upstream("default dev dummy0 table dummy0 proto static scope link\n", rules, "p2p0"))
        assertNull(RootHotspotRoutingCore.upstream("", "", "p2p0"))
        assertNull(RootHotspotRoutingCore.upstream("unreachable default dev lo proto kernel metric 4294967295 error -101\n", "", "p2p0"))
    }

    @Test fun mainTableFallsBackToTheRuleThenMain() {
        val r = "default via 192.168.1.1 dev wlan0 proto static\n"
        assertEquals("wlan0", RootHotspotRoutingCore.upstream(r, "17000:\tfrom all iif lo oif wlan0 lookup wlan0 \n", "p2p0")!!.table)
        assertEquals("main", RootHotspotRoutingCore.upstream(r, "", "p2p0")!!.table)
    }

    @Test fun dnsTargetOrder() {
        val dns = listOf("198.51.100.8")
        val t = { a: Boolean, p: Boolean, p53: Boolean, u: RootHotspotRoutingCore.Upstream, d: List<String> ->
            RootHotspotRoutingCore.dnsTarget(a, p, p53, "192.168.49.1", u, d)
        }
        // AdGuard, or Pi-hole under proot: on 1053, the clients' 53 is DNAT'd there.
        assertEquals(RootHotspotRoutingCore.Dns("192.168.49.1", 1053), t(true, false, false, wlan, dns))
        assertEquals(RootHotspotRoutingCore.Dns("192.168.49.1", 1053), t(false, true, false, wlan, dns))
        assertEquals("192.168.49.1:1053", t(true, false, false, wlan, emptyList())!!.target)
        // Pi-hole under the chroot root feature: the real 53, the group address as it is.
        assertEquals(RootHotspotRoutingCore.Dns("192.168.49.1", null), t(false, true, true, wlan, dns))
        // AdGuard wins when both run (Pi-hole-on-53 and AdGuard-on-1053 can coexist).
        assertEquals(RootHotspotRoutingCore.Dns("192.168.49.1", 1053), t(true, true, true, wlan, dns))
        // Without a DNS module: the router, then the phone's DNS properties.
        assertEquals("192.168.10.1", t(false, false, false, wlan, dns)!!.target)
        assertEquals("198.51.100.8", t(false, false, false, wlan.copy(gateway = null), dns)!!.target)
        assertNull(t(false, false, false, wlan.copy(gateway = null), emptyList()))
    }

    @Test fun probeOutputIsParsed() {
        val props = fixture("getprop-dns.txt").lines().filter { it.startsWith("[net.dns") }.joinToString("\n") { it.substringAfter(": [").removeSuffix("]") }
        val out = "@@rule\n${rules}@@route\n${routes}@@forward\n0\n@@dns\n$props\n\n@@check\nmissing\n@@end\n"
        val p = RootHotspotRoutingCore.parseProbe(out)
        assertEquals(false, p.forwarding); assertFalse(p.rulesInPlace)
        assertEquals(listOf("198.51.100.8", "198.51.100.4"), p.dns)
        assertEquals(wlan, RootHotspotRoutingCore.upstream(p.routes, p.rules, "p2p-wlan0-0"))
        assertTrue(RootHotspotRoutingCore.parseProbe("@@forward\n1\n@@check\nok\n@@end\n").let { it.forwarding == true && it.rulesInPlace })
        assertNull(RootHotspotRoutingCore.parseProbe("garbage").forwarding)
        assertTrue(RootHotspotRoutingCore.probeScript().contains("@@end"))
    }

    @Test fun planValidatesNames() {
        assertEquals("192.168.49.0/24", RootHotspotRoutingCore.subnetOf("192.168.49.1"))
        assertNull(RootHotspotRoutingCore.subnetOf("192.168.49.1; reboot"))
        assertNotNull(RootHotspotRoutingCore.plan("p2p-wlan0-0", "192.168.49.1", wlan, null))
        assertNull(RootHotspotRoutingCore.plan("p2p0; reboot", "192.168.49.1", wlan, null))
        assertNull(RootHotspotRoutingCore.plan("p2p0", "nope", wlan, null))
        assertNull(RootHotspotRoutingCore.plan("p2p0", "192.168.49.1", wlan.copy(iface = "wlan0 -j ACCEPT"), null))
    }

    private fun plan(dns: RootHotspotRoutingCore.Dns?) = RootHotspotRoutingCore.plan("p2p-wlan0-0", "192.168.49.1", wlan, dns)!!

    @Test fun applyScriptRoutesAndMasquerades() {
        val s = RootHotspotRoutingCore.applyScript(plan(RootHotspotRoutingCore.Dns("192.168.10.1", null)), "/data/user/0/dev.homedroid/files/flag")
        assertTrue(s.contains("echo 1 > /proc/sys/net/ipv4/ip_forward; rm -f '/data/user/0/dev.homedroid/files/flag'; ( set -C; : > '/data/user/0/dev.homedroid/files/flag' )"))
        assertTrue(s.contains("-A HD_RPT_POST -s 192.168.49.0/24 -o 'wlan0' -j MASQUERADE"))
        assertTrue(s.contains("-A HD_RPT_FWD -i 'p2p-wlan0-0' -o 'wlan0' -j ACCEPT"))
        assertTrue(s.contains("-A HD_RPT_FWD -i 'wlan0' -o 'p2p-wlan0-0' -m state --state ESTABLISHED,RELATED -j ACCEPT"))
        assertTrue(s.contains("-C FORWARD -j HD_RPT_FWD 2>/dev/null || iptables -w -I FORWARD 1 -j HD_RPT_FWD"))
        assertTrue(s.contains("ip rule add pref 12970 iif 'p2p-wlan0-0' lookup wlan0"))
        assertTrue(s.contains("ip rule add pref 12971 to 192.168.49.0/24 lookup main"))
        assertTrue(s.contains("-i 'p2p-wlan0-0' -d 192.168.49.1 -p udp --dport 53 -j DNAT --to-destination 192.168.10.1"))
        assertTrue(s.contains("-p tcp --dport 53 -j DNAT --to-destination 192.168.10.1"))
        // the home network is never blocked, and the router's DNS still works
        assertTrue(s.contains("-d 192.168.10.1 -p udp --dport 53 -j ACCEPT"))
        assertFalse(s.contains("-j DROP"))
        assertFalse(s.contains("tetherctrl"))
        // running it twice: chains are flushed and refilled, our rules are deleted before added
        assertTrue(s.contains("-F ")); assertTrue(s.contains("while ip rule del pref 12970"))
    }

    @Test fun applyScriptVariants() {
        val adguard = RootHotspotRoutingCore.applyScript(plan(RootHotspotRoutingCore.Dns("192.168.49.1", 1053)), "/m")
        assertTrue(adguard.contains("--to-destination 192.168.49.1:1053"))
        assertFalse(adguard.contains("-j DROP")); assertFalse(adguard.contains("--dport 1053 -j ACCEPT"))
        // Pi-hole under the chroot feature listens on the real 53: the DNAT keeps the clients'
        // port, and there is no extra ACCEPT — the target is the phone itself, delivered locally.
        val pihole53 = RootHotspotRoutingCore.applyScript(plan(RootHotspotRoutingCore.Dns("192.168.49.1", null)), "/m")
        assertTrue(pihole53.contains("--dport 53 -j DNAT --to-destination 192.168.49.1\n"))
        assertFalse(pihole53.contains("--dport 53 -j ACCEPT"))
        val none = RootHotspotRoutingCore.applyScript(plan(null), "/m")
        assertFalse(none.contains("DNAT"))
        // the home network is never blocked: no DROP rule in any variant
        assertFalse(none.contains("-j DROP")); assertFalse(adguard.contains("-j DROP"))
    }

    @Test fun revertScriptUndoesEverything() {
        val s = RootHotspotRoutingCore.revertScript("/m")
        for (c in listOf("HD_RPT_PRE", "HD_RPT_POST", "HD_RPT_FWD")) assertTrue(c, s.contains(c))
        assertTrue(s.contains("-X ")); assertTrue(s.contains("-D ")); assertTrue(s.contains("ip rule del pref 12970")); assertTrue(s.contains("ip rule del pref 12971"))
        // forwarding goes back to 0 only if our marker exists
        assertTrue(s.contains("if [ -e '/m' ]; then echo 0 > /proc/sys/net/ipv4/ip_forward; rm -f '/m'; fi"))
        assertTrue(s.trim().endsWith("exit 0"))
    }

    @Test fun revertScriptKeepsForwardingWhenAnotherFeatureNeedsIt() {
        // wg-easy's clients route through the same forwarding switch: the revert must not touch it,
        // and must not remove the marker either, so a later revert still turns off what we switched on.
        val s = RootHotspotRoutingCore.revertScript("/m", keepForwarding = true)
        for (c in listOf("HD_RPT_PRE", "HD_RPT_POST", "HD_RPT_FWD")) assertTrue(c, s.contains(c))
        assertTrue(s.contains("ip rule del pref 12970")); assertTrue(s.contains("ip rule del pref 12971"))
        assertFalse(s, s.contains("echo 0"))
        assertFalse(s, s.contains("/m"))
        assertTrue(s.trim().endsWith("exit 0"))
    }

    @Test fun statusJson() {
        assertEquals("waiting", RootHotspotRoutingCore.statusJson("waiting", null).getString("state"))
        val j = RootHotspotRoutingCore.statusJson("routing", plan(RootHotspotRoutingCore.Dns("192.168.10.1", null)))
        assertEquals("wlan0", j.getString("upstream")); assertEquals("p2p-wlan0-0", j.getString("group")); assertEquals("192.168.10.1", j.getString("dns"))
    }

    @Test fun markerNeverFollowsASymlinkPlantedByTheApp() {
        val dir = java.nio.file.Files.createTempDirectory("hd-marker").toFile()
        try {
            val victim = java.io.File(dir, "victim").apply { writeText("keep me") }
            val marker = java.io.File(dir, "marker")
            java.nio.file.Files.createSymbolicLink(marker.toPath(), victim.toPath())
            val p = ProcessBuilder("/bin/sh", "-c", RootHotspotRoutingCore.markerCreate(marker.path)).redirectErrorStream(true).start()
            p.inputStream.readBytes(); assertEquals(0, p.waitFor())
            assertEquals("keep me", victim.readText())
            assertFalse(java.nio.file.Files.isSymbolicLink(marker.toPath()))
            assertTrue(marker.isFile)
        } finally { dir.deleteRecursively() }
    }
}
