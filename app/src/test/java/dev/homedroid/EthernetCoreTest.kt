package dev.homedroid

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EthernetCoreTest {
    // ---- credential validation ---------------------------------------------------------------

    @Test fun usersAndPassesArePrintableAndSecretSafe() {
        assertTrue(EthernetCore.validUser("me@isp.example"))
        assertTrue(EthernetCore.validUser("p@ss\$w0rd`x;y|z#!")) // quoted by RootCore.quote, safe in the secrets file
        assertTrue(EthernetCore.validUser("a".repeat(253)))
        assertFalse(EthernetCore.validUser(""))
        assertFalse(EthernetCore.validUser("a".repeat(254)))
        for (bad in listOf("has space", "ha\ts", "quo\"te", "back\\slash", "new\nline", "ctrl\u0000")) {
            assertFalse("accepted $bad", EthernetCore.validUser(bad))
        }
        assertTrue(EthernetCore.validPass(""))
        assertTrue(EthernetCore.validPass("p@ss\$w0rd`x;y|z#!"))
        assertFalse(EthernetCore.validPass("pass word"))
        assertFalse(EthernetCore.validPass("quo\"te"))
        assertFalse(EthernetCore.validPass("a".repeat(254)))
    }

    @Test fun secretsFilesHoldOneQuotedEntry() {
        assertEquals("\"me@isp\" * \"s3cret\" *", EthernetCore.chapSecrets("me@isp", "s3cret"))
        assertEquals("* \"me@isp\" \"s3cret\" *", EthernetCore.papSecrets("me@isp", "s3cret"))
    }

    // ---- ip parsing ----------------------------------------------------------------------------

    @Test fun addrLinesYieldInterfaceAndCidr() {
        val line = "2: eth0    inet 192.168.1.31/24 brd 192.168.1.255 scope global dynamic eth0\\       valid_lft 86121sec preferred_lft 86121sec"
        assertEquals("eth0" to "192.168.1.31/24", EthernetCore.parseAddr(line))
        // Parsing stays generic; the status builder is what skips lo.
        assertEquals("lo" to "127.0.0.1/8", EthernetCore.parseAddr("1: lo    inet 127.0.0.1/8 scope host lo\\       valid_lft forever"))
        assertNull(EthernetCore.parseAddr("garbage"))
        assertNull(EthernetCore.parseAddr("2: eth0    inet notanaddress"))
    }

    @Test fun linkLinesCarryUpAndCarrierFlags() {
        val out = """
            1: lo: <LOOPBACK,UP,LOWER_UP> mtu 65536 qdisc nostate
            2: eth0: <NO-CARRIER,BROADCAST,MULTICAST,UP> mtu 1500 qdisc pfifo_fast state DOWN
            3: wlan0: <BROADCAST,MULTICAST,UP,LOWER_UP> mtu 1500 state UP
            4: eth1: <BROADCAST,MULTICAST> mtu 1500 state DOWN
        """.trimIndent()
        val links = EthernetCore.parseLinks(out)
        assertEquals(listOf("lo", "eth0", "wlan0", "eth1"), links.map { it.first })
        assertEquals(true to true, links[0].second)
        assertEquals(true to false, links[1].second) // admin up, no cable
        assertEquals(false to false, links[3].second)
    }

    @Test fun onlyWiredInterfacesWithCarrierCount() {
        val links = EthernetCore.parseLinks(
            """
            1: lo: <LOOPBACK,UP,LOWER_UP>
            2: eth0: <NO-CARRIER,BROADCAST,MULTICAST,UP>
            3: wlan0: <BROADCAST,MULTICAST,UP,LOWER_UP>
            4: eth1: <BROADCAST,MULTICAST,UP,LOWER_UP>
            """.trimIndent(),
        )
        assertEquals(listOf("eth1"), EthernetCore.wiredIfaces(links))
        assertTrue(EthernetCore.wiredIfaces(emptyList()).isEmpty())
    }

    @Test fun addressOfPicksTheInterfaceAddress() {
        val addrs = listOf("eth0" to "192.168.1.31/24", "wlan0" to "10.0.0.2/24")
        assertEquals("192.168.1.31/24", EthernetCore.addressOf(addrs, "eth0"))
        assertNull(EthernetCore.addressOf(addrs, "ppp0"))
    }

    // ---- prereq and session parsing ---------------------------------------------------------------

    @Test fun prereqOutputIsParsedIntoFlags() {
        val prereq = EthernetCore.parsePrereq(
            """
            @@pppd
            yes
            @@plugin
            /data/alpine/usr/lib/pppd/2.5.1/rp-pppoe.so
            @@devppp
            no
            """.trimIndent(),
        )
        assertTrue(prereq.pppd)
        assertEquals("/data/alpine/usr/lib/pppd/2.5.1/rp-pppoe.so", prereq.plugin)
        assertFalse(prereq.devPpp)
        assertTrue(prereq.ready)
    }

    @Test fun missingEngineIsNotReady() {
        val prereq = EthernetCore.parsePrereq("@@pppd\nno\n@@plugin\n\n@@devppp\nyes\n")
        assertFalse(prereq.pppd)
        assertNull(prereq.plugin)
        assertFalse(prereq.ready)
        val empty = EthernetCore.parsePrereq("")
        assertFalse(empty.ready)
    }

    @Test fun sessionOutputReportsPpp0AndTheDefaultRoute() {
        val session = EthernetCore.parseSession(
            """
            @@ppp0
            5: ppp0    inet 100.64.12.34/32 peer 100.64.12.35/32 scope global ppp0
            @@route
            default dev ppp0 scope global
            @@proc
            yes
            """.trimIndent(),
        )
        assertTrue(session.up)
        assertEquals("100.64.12.34/32", session.address)
        assertEquals("ppp0", session.defaultIface)
        assertTrue(session.running)
    }

    @Test fun noSessionMeansNothingUp() {
        val session = EthernetCore.parseSession("@@ppp0\n\n@@route\ndefault via 192.168.1.1 dev eth0\n@@proc\n")
        assertFalse(session.up)
        assertNull(session.address)
        assertNull(session.defaultIface)
        assertFalse(session.running)
        val empty = EthernetCore.parseSession("")
        assertFalse(empty.up)
    }

    // ---- scripts -----------------------------------------------------------------------------------

    @Test fun connectScriptWritesSecretsAndStartsPppdDetached() {
        val script = EthernetCore.connectScript("eth0", "me@isp", "s3cret", "/data/alpine", "/usr/lib/pppd/2.5.1/rp-pppoe.so")
        assertTrue(script.contains("'/data/alpine'/etc/ppp/chap-secrets"))
        assertTrue(script.contains("\"me@isp\" * \"s3cret\" *"))
        assertTrue(script.contains("* \"me@isp\" \"s3cret\" *"))
        assertTrue(script.contains("chroot '/data/alpine' /usr/sbin/pppd plugin '/usr/lib/pppd/2.5.1/rp-pppoe.so'"))
        assertTrue(script.contains("persist maxfail 0"))
        assertTrue(script.contains("mtu 1492"))
        assertTrue(script.contains("mknod"))
        assertTrue(script.contains("TCPMSS --clamp-mss-to-pmtu"))
        assertTrue(script.trimEnd().endsWith("&") || script.contains(">/dev/null 2>&1 &"))
    }

    @Test fun connectScriptRejectsBadArguments() {
        val bad = listOf(
            arrayOf("eth0", "has space", "p", "/r", "/p"),
            arrayOf("eth;0", "u", "p", "/r", "/p"),
            arrayOf("eth0", "u", "p\nq", "/r", "/p"),
        )
        for (args in bad) {
            try {
                EthernetCore.connectScript(args[0], args[1], args[2], args[3], args[4])
                throw AssertionError("accepted ${args[0]}/${args[1]}/${args[2]}")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test fun disconnectScriptStopsPppdAndRemovesSecrets() {
        val script = EthernetCore.disconnectScript("/data/alpine")
        assertTrue(script.contains("pkill -x pppd"))
        assertTrue(script.contains("rm -f '/data/alpine'/etc/ppp/chap-secrets '/data/alpine'/etc/ppp/pap-secrets"))
        assertTrue(script.contains("TCPMSS"))
    }

    // ---- status json --------------------------------------------------------------------------------

    @Test fun statusJsonListsInterfacesAndTheDefault() {
        val links = listOf(
            "lo" to (true to true),
            "eth0" to (true to true),
            "wlan0" to (false to false),
        )
        val json = EthernetCore.statusJson(links, listOf("eth0" to "192.168.1.31/24"), RootHotspotRoutingCore.Upstream("eth0", "main", "192.168.1.1"), null)
        val ifaces = json.getJSONArray("interfaces")
        assertEquals(2, ifaces.length()) // lo is skipped
        assertEquals("eth0", ifaces.getJSONObject(0).getString("name"))
        assertEquals("192.168.1.31/24", ifaces.getJSONObject(0).getString("address"))
        assertTrue(ifaces.getJSONObject(0).getBoolean("default"))
        assertFalse(ifaces.getJSONObject(1).has("address"))
        assertEquals("eth0", json.getJSONObject("default").getString("iface"))
        assertEquals(JSONObject.NULL, json.get("pppoe"))
    }

    @Test fun statusJsonWithoutDefaultOrPppoe() {
        val json = EthernetCore.statusJson(emptyList(), emptyList(), null, null)
        assertEquals(0, json.getJSONArray("interfaces").length())
        assertEquals(JSONObject.NULL, json.get("default"))
    }
}