package dev.homedroid

/**
 * Pure logic of the Wi-Fi repeater: the group's name and passphrase, the Wi-Fi QR code, and the
 * retry/cleanup steps of hosting the group. Free of Android so it can be tested; [WifiRepeater] uses it.
 */
object RepeaterCore {
    /** What Android's Wi-Fi Direct group owner uses unless the phone's maker changed it. */
    const val DEFAULT_ADDRESS = "192.168.49.1"
    const val DEFAULT_NAME = "DIRECT-hd-Homedroid"
    const val MAX_NAME_BYTES = 32
    /** Every group name [networkName] builds starts with this, so a group carrying it is one Homedroid made. */
    const val OWN_PREFIX = "DIRECT-hd-"
    const val CLEANUP_ATTEMPTS = 2
    const val RETRY_FIRST_SEC = 3L
    const val RETRY_MAX_SEC = 60L

    /** Whether a Wi-Fi Direct group is Homedroid's: it has our name prefix, or the name the user configured. */
    fun isOurGroup(groupName: String?, configuredName: String? = null): Boolean {
        val n = groupName?.trim().orEmpty()
        if (n.isEmpty()) return false
        val c = configuredName?.trim().orEmpty()
        return n.startsWith(OWN_PREFIX) || (c.isNotEmpty() && n == c)
    }

    enum class Cleanup { NOTHING, LEAVE, REMOVE, GIVE_UP }

    /**
     * What teardown does next, given what the framework reports. [attempt] counts removals already tried:
     * a group that is ours is removed and checked again, up to [CLEANUP_ATTEMPTS] times; others are left alone.
     */
    fun cleanupStep(hasGroup: Boolean, ours: Boolean, attempt: Int): Cleanup = when {
        !hasGroup -> Cleanup.NOTHING
        !ours -> Cleanup.LEAVE
        attempt < CLEANUP_ATTEMPTS -> Cleanup.REMOVE
        else -> Cleanup.GIVE_UP
    }

    /** The wait before the next try after a failure: doubles from 3 s up to 60 s. */
    fun nextBackoff(current: Long): Long = (current * 2).coerceIn(RETRY_FIRST_SEC, RETRY_MAX_SEC)

    /** Whether a scheduled retry may still create a group: only for the run that scheduled it, and only while the switch is on. */
    fun shouldRetry(running: Boolean, enabled: Boolean, scheduledGen: Int, currentGen: Int) =
        running && enabled && scheduledGen == currentGen

    // --- the Wi-Fi group ---------------------------------------------------------------------------------

    /**
     * A valid Wi-Fi Direct group name. Android requires "DIRECT-xy-" in front, where xy are two letters or
     * digits; what the user typed becomes the rest. Empty gives the default.
     */
    fun networkName(raw: String): String {
        val given = raw.trim()
        if (Regex("DIRECT-[A-Za-z0-9]{2}-.{1,21}").matches(given) && given.toByteArray().size <= MAX_NAME_BYTES && given.all { it.code in 32..126 }) return given
        val tail = given.removePrefix("DIRECT-").filter { it.code in 32..126 }.trim()
            .replace(Regex("^[A-Za-z0-9]{2}-(?=.)"), "")
        val clean = tail.ifEmpty { "Homedroid" }.take(MAX_NAME_BYTES - "DIRECT-hd-".length).trim().ifEmpty { "Homedroid" }
        return "DIRECT-hd-$clean"
    }

    /** WPA2 passphrases are 8 to 63 printable ASCII characters. */
    fun validPassphrase(p: String) = p.length in 8..63 && p.all { it.code in 32..126 }

    fun newPassphrase(rnd: java.util.Random = java.security.SecureRandom()): String {
        val alphabet = "abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        return (1..12).map { alphabet[rnd.nextInt(alphabet.length)] }.chunked(4).joinToString("-") { it.joinToString("") }
    }

    /** WifiP2pConfig's operating band constants: 0 automatic, 1 2.4 GHz, 2 5 GHz; null for anything else. */
    fun bandCode(s: String): Int? = when (s.trim().lowercase()) {
        "", "auto" -> 0
        "2.4", "2.4ghz", "2g", "2" -> 1
        "5", "5ghz", "5g" -> 2
        else -> null
    }

    fun bandName(code: Int) = when (code) { 1 -> "2.4"; 2 -> "5"; else -> "auto" }

    /** Escapes the characters that are special in a Wi-Fi QR payload (\ ; , : and "). */
    fun escapeWifi(s: String) = buildString { for (c in s) { if (c in "\\;,:\"") append('\\'); append(c) } }

    /** What phones scan to join the network: WIFI:T:WPA;S:name;P:passphrase;; */
    fun wifiQr(ssid: String, passphrase: String) = "WIFI:T:WPA;S:${escapeWifi(ssid)};P:${escapeWifi(passphrase)};;"
}
