package dev.homedroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TailscaleDnsCoreTest {
    @Test fun portMapFollowsTheDnsModule() {
        // No DNS module, AdGuard, or Pi-hole under proot: bridge the tailnet's 53 to 1053.
        assertEquals("53=1053", TailscaleDnsCore.portMap(false, false, false))
        assertEquals("53=1053", TailscaleDnsCore.portMap(true, false, false))
        assertEquals("53=1053", TailscaleDnsCore.portMap(false, true, false))
        // Pi-hole under the chroot root feature listens on the real 53: no map at all.
        assertNull(TailscaleDnsCore.portMap(false, true, true))
        // AdGuard on 1053 and Pi-hole-on-chroot on 53 can coexist; the bridge follows AdGuard.
        assertEquals("53=1053", TailscaleDnsCore.portMap(true, true, true))
        // piholeOn53 without pihole is meaningless (the caller filters disabled modules out).
        assertEquals("53=1053", TailscaleDnsCore.portMap(false, false, true))
    }
}