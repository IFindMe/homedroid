package dev.homedroid

/**
 * Address literals and blocks for the parts of Homedroid that reason about who is calling:
 * Direct Share's origin scoping, the Desktop links and the loopback trust rule. Pure Kotlin,
 * no Android, so it stays JVM-testable.
 */

/** An address block; [addr] is 4 bytes for IPv4 and 16 for IPv6, with the host bits cleared. */
class Cidr(val addr: ByteArray, val prefix: Int) {
    fun contains(ip: ByteArray): Boolean {
        if (ip.size != addr.size) return false
        for (bit in 0 until prefix) {
            val mask = 0x80 ushr (bit % 8)
            if (ip[bit / 8].toInt() and mask != addr[bit / 8].toInt() and mask) return false
        }
        return true
    }

    override fun toString() = NetAddresses.format(addr) + if (prefix == addr.size * 8) "" else "/$prefix"
}

object NetAddresses {
    private val LOOPBACK = listOf(parseCidr("127.0.0.0/8")!!, parseCidr("::1")!!)

    /** An IPv4 or IPv6 literal (zone and brackets allowed); IPv4-mapped IPv6 comes back as IPv4. */
    fun parseIp(raw: String): ByteArray? {
        val s = raw.trim().removePrefix("[").substringBefore(']').substringBefore('%')
        if (':' !in s) return parseV4(s)
        val v6 = parseV6(s) ?: return null
        val mapped = (0 until 10).all { v6[it] == 0.toByte() } && v6[10] == 0xff.toByte() && v6[11] == 0xff.toByte()
        return if (mapped) v6.copyOfRange(12, 16) else v6
    }

    private fun parseV4(s: String): ByteArray? {
        val parts = s.split('.')
        if (parts.size != 4) return null
        return ByteArray(4) { i ->
            val p = parts[i]
            // Leading zeros are ambiguous (some tools read them as octal), so refuse them.
            if (!Regex("0|[1-9][0-9]{0,2}").matches(p) || p.toInt() > 255) return null
            p.toInt().toByte()
        }
    }

    private fun parseV6(s: String): ByteArray? {
        val halves = s.split("::")
        if (halves.size > 2) return null
        // Each side is a list of 16-bit groups; an IPv4 tail counts as two.
        fun groups(part: String, last: Boolean): List<Int>? {
            if (part.isEmpty()) return emptyList()
            val items = part.split(':')
            return items.flatMapIndexed { i, g ->
                if (last && i == items.lastIndex && '.' in g) {
                    val v4 = parseV4(g) ?: return null
                    listOf((v4[0].toInt() and 0xff) shl 8 or (v4[1].toInt() and 0xff), (v4[2].toInt() and 0xff) shl 8 or (v4[3].toInt() and 0xff))
                } else {
                    if (!Regex("[0-9a-fA-F]{1,4}").matches(g)) return null
                    listOf(g.toInt(16))
                }
            }
        }
        val head = groups(halves[0], halves.size == 1) ?: return null
        val tail = if (halves.size == 2) groups(halves[1], true) ?: return null else emptyList()
        val all = if (halves.size == 2) {
            if (head.size + tail.size > 7) return null
            head + List(8 - head.size - tail.size) { 0 } + tail
        } else head
        if (all.size != 8) return null
        return ByteArray(16) { i -> (all[i / 2] shr (if (i % 2 == 0) 8 else 0)).toByte() }
    }

    /** "10.0.0.0/8", "2001:db8::/32" or a single address; host bits are cleared. */
    fun parseCidr(raw: String): Cidr? {
        val s = raw.trim()
        val ip = parseIp(s.substringBefore('/')) ?: return null
        val bits = ip.size * 8
        var prefix = bits
        if ('/' in s) {
            val p = s.substringAfter('/')
            if (!Regex("[0-9]{1,3}").matches(p)) return null
            prefix = p.toInt()
            // "::ffff:10.0.0.0/104" was parsed as IPv4, so its prefix shrinks by the 96 mapped bits.
            if (ip.size == 4 && ':' in s.substringBefore('/')) prefix -= 96
            if (prefix !in 0..bits) return null
        }
        val masked = ip.copyOf()
        for (bit in prefix until bits) masked[bit / 8] = (masked[bit / 8].toInt() and (0x80 ushr (bit % 8)).inv()).toByte()
        return Cidr(masked, prefix)
    }

    /** Dotted IPv4, or IPv6 with the longest run of zero groups shortened to "::". */
    fun format(ip: ByteArray): String {
        if (ip.size == 4) return ip.joinToString(".") { (it.toInt() and 0xff).toString() }
        val g = (0 until 8).map { (ip[it * 2].toInt() and 0xff) shl 8 or (ip[it * 2 + 1].toInt() and 0xff) }
        var best = -1; var bestLen = 1
        var i = 0
        while (i < 8) {
            if (g[i] != 0) { i++; continue }
            val start = i
            while (i < 8 && g[i] == 0) i++
            if (i - start > bestLen) { best = start; bestLen = i - start }
        }
        if (best < 0) return g.joinToString(":") { it.toString(16) }
        return g.subList(0, best).joinToString(":") { it.toString(16) } + "::" +
            g.subList(best + bestLen, 8).joinToString(":") { it.toString(16) }
    }

    fun loopback(ip: ByteArray) = LOOPBACK.any { it.contains(ip) }

    val PUBLIC_IP_SOURCES = listOf("https://api.ipify.org", "https://ipv4.icanhazip.com", "https://checkip.amazonaws.com")
    val PUBLIC_IP6_SOURCES = listOf("https://api6.ipify.org", "https://ipv6.icanhazip.com")

    private val PRIVATE = listOf("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "100.64.0.0/10", "169.254.0.0/16", "0.0.0.0/8", "fc00::/7", "fe80::/10", "::/128")
        .map { parseCidr(it)!! }

    fun private(ip: ByteArray) = PRIVATE.any { it.contains(ip) }

    /** A public address from a "what's my IP" service: the first line, IPv4 or IPv6 as asked. */
    fun publicIp(text: String, v6: Boolean): String? {
        val ip = parseIp(text.trim().lineSequence().firstOrNull().orEmpty()) ?: return null
        if (ip.size != (if (v6) 16 else 4) || loopback(ip) || private(ip)) return null
        return format(ip)
    }
}
