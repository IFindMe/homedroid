package dev.homedroid

/**
 * The Tailscale DNS bridge: the patched tailscaled maps connections that reach the phone's
 * Tailscale address on one port to another port on localhost (TS_LOCAL_PORT_MAP, see
 * native/patches/tailscale-local-port-map.patch). DNS clients on the tailnet use port 53, but a
 * module under proot can't bind it, so the bridge usually points at 1053, where AdGuard Home (or
 * Pi-hole under proot) listens. Pi-hole under the chroot root feature binds the real 53, so no
 * map is needed there: without one, port 53 reaches 127.0.0.1:53 unchanged. Pure logic: no
 * Android imports, no I/O.
 */
object TailscaleDnsCore {
    /** The usual bridge: tailnet port 53 to 127.0.0.1:1053, where AdGuard Home (or Pi-hole under proot) listens. */
    const val DEFAULT_MAP = "53=1053"

    /**
     * [adguard] and [pihole] say whether the module is installed and enabled, [piholeOn53] whether
     * Pi-hole runs under the chroot root feature (the real 53). Null means "no map": port 53
     * reaches 127.0.0.1:53 unchanged, which is what Pi-hole-on-chroot needs. With no DNS module
     * the default map is kept, so installing AdGuard later needs no Tailscale change.
     */
    fun portMap(adguard: Boolean, pihole: Boolean, piholeOn53: Boolean): String? = when {
        pihole && piholeOn53 && !adguard -> null
        else -> DEFAULT_MAP
    }
}