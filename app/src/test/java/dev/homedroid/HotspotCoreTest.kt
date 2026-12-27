package dev.homedroid

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

class HotspotCoreTest {
    private fun ip(s: String) = InetAddress.getByName(s)

    @Test fun networkNamesGetTheDirectPrefix() {
        assertEquals("DIRECT-hd-Homedroid", HotspotCore.networkName(""))
        assertEquals("DIRECT-hd-Kitchen", HotspotCore.networkName("Kitchen"))
        assertEquals("DIRECT-xy-Kitchen", HotspotCore.networkName("DIRECT-xy-Kitchen"))
        assertEquals("DIRECT-hd-Kitchen", HotspotCore.networkName("DIRECT-Kitchen"))
        assertTrue(HotspotCore.networkName("x".repeat(100)).toByteArray().size <= 32)
        assertTrue(HotspotCore.networkName("Küche ☕").all { it.code in 32..126 })
        assertEquals("DIRECT-hd-Homedroid", HotspotCore.networkName("DIRECT-"))
    }

    @Test fun passphrasesAreWpa2Sized() {
        assertTrue(HotspotCore.validPassphrase("12345678"))
        assertFalse(HotspotCore.validPassphrase("1234567"))
        assertFalse(HotspotCore.validPassphrase("x".repeat(64)))
        assertFalse(HotspotCore.validPassphrase("tab\tinside"))
        assertFalse(HotspotCore.validPassphrase("ünïcode-pass"))
        repeat(20) { assertTrue(HotspotCore.validPassphrase(HotspotCore.newPassphrase())) }
    }

    @Test fun bandsMapToAndroidsConstants() {
        assertEquals(0, HotspotCore.bandCode("auto"))
        assertEquals(0, HotspotCore.bandCode(""))
        assertEquals(1, HotspotCore.bandCode("2.4"))
        assertEquals(2, HotspotCore.bandCode("5"))
        assertNull(HotspotCore.bandCode("6"))
        assertEquals("5", HotspotCore.bandName(2))
    }

    @Test fun wifiQrEscapesSpecialCharacters() {
        assertEquals("WIFI:T:WPA;S:DIRECT-hd-Home;P:abcd-1234;;", HotspotCore.wifiQr("DIRECT-hd-Home", "abcd-1234"))
        assertEquals("WIFI:T:WPA;S:a\\;b\\,c\\:d\\\\e\\\"f;P:p\\;w;;", HotspotCore.wifiQr("a;b,c:d\\e\"f", "p;w"))
    }

    @Test fun ourGroupIsRecognisedByPrefixOrConfiguredName() {
        assertTrue(HotspotCore.isOurGroup("DIRECT-hd-Home Control"))
        assertTrue(HotspotCore.isOurGroup(HotspotCore.networkName("Home Control")))
        assertTrue(HotspotCore.isOurGroup("DIRECT-ab-Mine", "DIRECT-ab-Mine"))
        assertFalse(HotspotCore.isOurGroup("DIRECT-ab-Mine"))
        assertFalse(HotspotCore.isOurGroup("DIRECT-xy-Printer", "DIRECT-hd-Other-not-this"))
        assertFalse(HotspotCore.isOurGroup(null)); assertFalse(HotspotCore.isOurGroup("  ")); assertFalse(HotspotCore.isOurGroup("", ""))
    }

    @Test fun cleanupRemovesOurGroupAndRetriesOnce() {
        assertEquals(HotspotCore.Cleanup.NOTHING, HotspotCore.cleanupStep(false, false, 0))
        assertEquals(HotspotCore.Cleanup.LEAVE, HotspotCore.cleanupStep(true, false, 0))
        assertEquals(HotspotCore.Cleanup.REMOVE, HotspotCore.cleanupStep(true, true, 0))
        assertEquals(HotspotCore.Cleanup.REMOVE, HotspotCore.cleanupStep(true, true, 1))
        assertEquals(HotspotCore.Cleanup.GIVE_UP, HotspotCore.cleanupStep(true, true, HotspotCore.CLEANUP_ATTEMPTS))
        // Once it is gone the loop ends, however many attempts it took.
        assertEquals(HotspotCore.Cleanup.NOTHING, HotspotCore.cleanupStep(false, true, 1))
    }

    @Test fun backoffDoublesAndCaps() {
        var d = HotspotCore.RETRY_FIRST_SEC
        val seen = mutableListOf<Long>()
        repeat(7) { d = HotspotCore.nextBackoff(d); seen += d }
        assertEquals(listOf(6L, 12L, 24L, 48L, 60L, 60L, 60L), seen)
        assertEquals(3L, HotspotCore.nextBackoff(0))
    }

    @Test fun retryOnlyForTheCurrentRunWhileOn() {
        assertTrue(HotspotCore.shouldRetry(true, true, 4, 4))
        assertFalse(HotspotCore.shouldRetry(true, true, 3, 4))   // the user restarted or switched off since
        assertFalse(HotspotCore.shouldRetry(false, true, 4, 4))  // switched off
        assertFalse(HotspotCore.shouldRetry(true, false, 4, 4))  // setting turned off
    }
}
