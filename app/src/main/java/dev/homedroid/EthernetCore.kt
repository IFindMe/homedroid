package dev.homedroid

import org.json.JSONArray
import org.json.JSONObject

/**
 * Ethernet page (status + PPPoE login over a USB Ethernet adapter): pure parsing of the
 * `ip` command output and building of the root scripts for [Ethernet]. Nothing here
 * touches Android or runs a command, so every rule is unit-tested in EthernetCoreTest.
 *
 * PPPoE cannot run through the public Android API (it needs raw Ethernet frames), so the
 * session is established by `pppd` with the rp-pppoe plugin from the Alpine rootfs, run as
 * root through the shared root shell. The phone's own traffic then follows ppp0's default
 * route, and Hotspot routing shares it with the hotspot's clients (ppp ranks above eth there).
 */
object EthernetCore {
    private val IFACE = Regex("[a-z0-9]{1,15}")

    /**
     * Credentials go onto a command line and into ppp's secrets files. The script quotes them with
     * [RootCore.quote], so printable ASCII is safe — except the double quote and backslash, which
     * would break the secrets file format, and everything outside 0x21..0x7E (space, newlines,
     * control characters), which would break the script line.
     */
    private fun credOk(s: String) = s.all { it.code in 0x21..0x7E && it != '"' && it != '\\' }

    fun validIface(name: String) = IFACE.matches(name)
    fun validUser(u: String) = u.length in 1..253 && credOk(u)
    /** An empty PPPoE password exists in the wild; anything else must be printable and secret-file safe. */
    fun validPass(p: String) = p.length <= 253 && (p.isEmpty() || credOk(p))

    // ---- ip output ----------------------------------------------------------------------------

    /** One `ip -o -4 addr show` line: interface and its IPv4 CIDR. */
    fun parseAddr(line: String): Pair<String, String>? {
        val t = line.trim().split(Regex("\\s+"))
        // "2: eth0    inet 192.168.1.5/24 brd ..." — the name is the token after "index:".
        val at = t.indexOf("inet")
        if (at < 1 || t.getOrNull(at + 1)?.contains('/') != true) return null
        val name = t[1].removeSuffix(":")
        return if (validIface(name)) name to t[at + 1] else null
    }

    /** `ip -o link show` names with their UP and LOWER_UP flags: name to (up, carrier). */
    fun parseLinks(output: String): List<Pair<String, Pair<Boolean, Boolean>>> = output.lines().mapNotNull { line ->
        val m = Regex("""^\d+:\s+([a-z0-9]{1,15})(:\d+)?:\s+<([^>]*)>""").find(line.trim()) ?: return@mapNotNull null
        val flags = m.groupValues[3].split(",").toSet()
        m.groupValues[1] to (flags.contains("UP") to flags.contains("LOWER_UP"))
    }

    /** Wired interfaces (eth0, enp1s0-style names) that have carrier, in `ip` order; the first one is the adapter to use. */
    fun wiredIfaces(links: List<Pair<String, Pair<Boolean, Boolean>>>): List<String> =
        links.filter { (name, flags) -> Regex("(eth|en)\\d+").matches(name) && flags.second }.map { it.first }

    /** The first IPv4 address of [iface], or null. [addrs] holds parseAddr pairs. */
    fun addressOf(addrs: List<Pair<String, String>>, iface: String): String? = addrs.firstOrNull { it.first == iface }?.second

    // ---- ppp secrets files ---------------------------------------------------------------------

    /** ppp's chap-secrets entry: `"user" * "pass" *` (both already validated). */
    fun chapSecrets(user: String, pass: String) = "\"$user\" * \"$pass\" *"

    /** ppp's pap-secrets entry: `* "user" "pass" *`. */
    fun papSecrets(user: String, pass: String) = "* \"$user\" \"$pass\" *"

    // ---- root scripts ---------------------------------------------------------------------------

    private fun q(rootfs: String) = RootCore.quote(rootfs)

    /** Reports whether the phone can run PPPoE at all: pppd, the rp-pppoe plugin and /dev/ppp. */
    fun prereqScript(rootfs: String): String {
        val r = q(rootfs)
        return "echo @@pppd; test -x $r/usr/sbin/pppd && echo yes || echo no\n" +
            "echo @@plugin; find $r/usr/lib/pppd -name rp-pppoe.so -type f 2>/dev/null | head -1\n" +
            "echo @@devppp; test -e /dev/ppp && echo yes || echo no"
    }

    class Prereq(val pppd: Boolean, val plugin: String?, val devPpp: Boolean) {
        val ready get() = pppd && !plugin.isNullOrEmpty()
    }

    fun parsePrereq(output: String): Prereq {
        val sections = HashMap<String, MutableList<String>>()
        var current: String? = null
        for (line in output.lines()) {
            val head = Regex("^@@(\\w+)$").find(line.trim())
            if (head != null) { current = head.groupValues[1]; sections[current] = mutableListOf(); continue }
            current?.let { sections[it]?.add(line) }
        }
        return Prereq(
            pppd = sections["pppd"]?.firstOrNull()?.trim() == "yes",
            plugin = sections["plugin"]?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() },
            devPpp = sections["devppp"]?.firstOrNull()?.trim() == "yes",
        )
    }

    /**
     * Writes the secrets files, makes /dev/ppp where the kernel allows it, starts pppd detached
     * with `persist` (it reconnects by itself when the link drops) and reports the first ppp0
     * address. [plugin] is the rp-pppoe plugin's path inside the chroot (from [parsePrereq]).
     * The MSS clamp keeps hotspot clients' TCP working over the 1492-byte PPPoE MTU.
     */
    fun connectScript(iface: String, user: String, pass: String, rootfs: String, plugin: String): String {
        require(validIface(iface) && validUser(user) && validPass(pass)) { "bad PPPoE arguments" }
        val r = q(rootfs)
        val p = RootCore.quote(plugin)
        return "mkdir -p $r/etc/ppp $r/dev\n" +
            "umask 077\n" +
            "printf '%s\\n' ${RootCore.quote(chapSecrets(user, pass))} > $r/etc/ppp/chap-secrets\n" +
            "printf '%s\\n' ${RootCore.quote(papSecrets(user, pass))} > $r/etc/ppp/pap-secrets\n" +
            "umask 022\n" +
            "test -e /dev/ppp || mknod /dev/ppp c 108 0 2>/dev/null || true\n" +
            "test -e $r/dev/ppp || mknod $r/dev/ppp c 108 0 2>/dev/null || true\n" +
            "chroot $r /usr/sbin/pppd plugin $p ${q(iface)} user ${RootCore.quote(user)} link-name homedroid " +
            "persist maxfail 0 lcp-echo-interval 20 lcp-echo-failure 4 mtu 1492 mru 1492 defaultroute " +
            ">/dev/null 2>&1 &\n" +
            "sleep 4\n" +
            "ip -o -4 addr show dev ppp0 2>/dev/null | head -1\n" +
            "iptables -t mangle -A FORWARD -p tcp --tcp-flags SYN,RST SYN -j TCPMSS --clamp-mss-to-pmtu 2>/dev/null || true\n" +
            "ip -o -4 addr show dev ppp0 >/dev/null 2>&1 && ip route del default dev ${q(iface)} 2>/dev/null || true"
    }

    /** Stops pppd and removes the secrets and the MSS clamp. Leaving /dev/ppp alone is harmless. */
    fun disconnectScript(rootfs: String): String {
        val r = q(rootfs)
        return "pkill -x pppd 2>/dev/null || true\n" +
            "rm -f $r/etc/ppp/chap-secrets $r/etc/ppp/pap-secrets\n" +
            "iptables -t mangle -D FORWARD -p tcp --tcp-flags SYN,RST SYN -j TCPMSS --clamp-mss-to-pmtu 2>/dev/null || true"
    }

    /** Current PPPoE session: ppp0's address, the default route and whether pppd is running. */
    fun sessionScript(): String =
        "echo @@ppp0; ip -o -4 addr show dev ppp0 2>/dev/null\n" +
            "echo @@route; ip -4 route show default 2>/dev/null | head -3\n" +
            "echo @@proc; for d in /proc/[0-9]*; do test \"\$(cat \$d/comm 2>/dev/null)\" = pppd && echo yes && break; done"

    class Session(val up: Boolean, val address: String?, val defaultIface: String?, val running: Boolean)

    fun parseSession(output: String): Session {
        val sections = HashMap<String, MutableList<String>>()
        var current: String? = null
        for (line in output.lines()) {
            val head = Regex("^@@(\\w+)$").find(line.trim())
            if (head != null) { current = head.groupValues[1]; sections[current] = mutableListOf(); continue }
            current?.let { sections[it]?.add(line) }
        }
        val address = sections["ppp0"]?.asSequence()?.mapNotNull(::parseAddr)?.firstOrNull { it.first == "ppp0" }?.second
        val route = sections["route"]?.firstOrNull()
        val defaultIface = if (route != null && RootHotspotRoutingCore.defaultRoutes(route).any { it.iface == "ppp0" }) "ppp0" else null
        return Session(up = address != null, address = address, defaultIface = defaultIface, running = sections["proc"]?.any { it.trim() == "yes" } == true)
    }

    // ---- status json ------------------------------------------------------------------------------

    /** The GET /api/ethernet payload. [links]/[addrs]/[default] come from the plain `ip` probe;
     * the PPPoE part is only filled in when root is granted ([pppoe] stays null otherwise). */
    fun statusJson(
        links: List<Pair<String, Pair<Boolean, Boolean>>>,
        addrs: List<Pair<String, String>>,
        default: RootHotspotRoutingCore.Upstream?,
        pppoe: JSONObject?,
    ): JSONObject {
        val ifaces = JSONArray()
        for ((name, flags) in links) {
            if (name == "lo") continue
            val obj = JSONObject().put("name", name).put("up", flags.first).put("carrier", flags.second)
            val addr = addrs.firstOrNull { it.first == name }?.second
            if (addr != null) obj.put("address", addr)
            if (default?.iface == name) obj.put("default", true)
            ifaces.put(obj)
        }
        return JSONObject()
            .put("interfaces", ifaces)
            .put("default", default?.let { JSONObject().put("iface", it.iface).put("gateway", it.gateway ?: JSONObject.NULL) } ?: JSONObject.NULL)
            .put("pppoe", pppoe ?: JSONObject.NULL)
    }
}