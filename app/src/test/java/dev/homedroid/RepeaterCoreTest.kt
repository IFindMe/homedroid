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

class RepeaterCoreTest {
    private fun ip(s: String) = InetAddress.getByName(s)

    @Test fun networkNamesGetTheDirectPrefix() {
        assertEquals("DIRECT-hd-Homedroid", RepeaterCore.networkName(""))
        assertEquals("DIRECT-hd-Kitchen", RepeaterCore.networkName("Kitchen"))
        assertEquals("DIRECT-xy-Kitchen", RepeaterCore.networkName("DIRECT-xy-Kitchen"))
        assertEquals("DIRECT-hd-Kitchen", RepeaterCore.networkName("DIRECT-Kitchen"))
        assertTrue(RepeaterCore.networkName("x".repeat(100)).toByteArray().size <= 32)
        assertTrue(RepeaterCore.networkName("Küche ☕").all { it.code in 32..126 })
        assertEquals("DIRECT-hd-Homedroid", RepeaterCore.networkName("DIRECT-"))
    }

    @Test fun passphrasesAreWpa2Sized() {
        assertTrue(RepeaterCore.validPassphrase("12345678"))
        assertFalse(RepeaterCore.validPassphrase("1234567"))
        assertFalse(RepeaterCore.validPassphrase("x".repeat(64)))
        assertFalse(RepeaterCore.validPassphrase("tab\tinside"))
        assertFalse(RepeaterCore.validPassphrase("ünïcode-pass"))
        repeat(20) { assertTrue(RepeaterCore.validPassphrase(RepeaterCore.newPassphrase())) }
    }

    @Test fun bandsMapToAndroidsConstants() {
        assertEquals(0, RepeaterCore.bandCode("auto"))
        assertEquals(0, RepeaterCore.bandCode(""))
        assertEquals(1, RepeaterCore.bandCode("2.4"))
        assertEquals(2, RepeaterCore.bandCode("5"))
        assertNull(RepeaterCore.bandCode("6"))
        assertEquals("5", RepeaterCore.bandName(2))
    }

    @Test fun wifiQrEscapesSpecialCharacters() {
        assertEquals("WIFI:T:WPA;S:DIRECT-hd-Home;P:abcd-1234;;", RepeaterCore.wifiQr("DIRECT-hd-Home", "abcd-1234"))
        assertEquals("WIFI:T:WPA;S:a\\;b\\,c\\:d\\\\e\\\"f;P:p\\;w;;", RepeaterCore.wifiQr("a;b,c:d\\e\"f", "p;w"))
    }

    @Test fun ourGroupIsRecognisedByPrefixOrConfiguredName() {
        assertTrue(RepeaterCore.isOurGroup("DIRECT-hd-Home Control"))
        assertTrue(RepeaterCore.isOurGroup(RepeaterCore.networkName("Home Control")))
        assertTrue(RepeaterCore.isOurGroup("DIRECT-ab-Mine", "DIRECT-ab-Mine"))
        assertFalse(RepeaterCore.isOurGroup("DIRECT-ab-Mine"))
        assertFalse(RepeaterCore.isOurGroup("DIRECT-xy-Printer", "DIRECT-hd-Other-not-this"))
        assertFalse(RepeaterCore.isOurGroup(null)); assertFalse(RepeaterCore.isOurGroup("  ")); assertFalse(RepeaterCore.isOurGroup("", ""))
    }

    @Test fun cleanupRemovesOurGroupAndRetriesOnce() {
        assertEquals(RepeaterCore.Cleanup.NOTHING, RepeaterCore.cleanupStep(false, false, 0))
        assertEquals(RepeaterCore.Cleanup.LEAVE, RepeaterCore.cleanupStep(true, false, 0))
        assertEquals(RepeaterCore.Cleanup.REMOVE, RepeaterCore.cleanupStep(true, true, 0))
        assertEquals(RepeaterCore.Cleanup.REMOVE, RepeaterCore.cleanupStep(true, true, 1))
        assertEquals(RepeaterCore.Cleanup.GIVE_UP, RepeaterCore.cleanupStep(true, true, RepeaterCore.CLEANUP_ATTEMPTS))
        // Once it is gone the loop ends, however many attempts it took.
        assertEquals(RepeaterCore.Cleanup.NOTHING, RepeaterCore.cleanupStep(false, true, 1))
    }

    @Test fun backoffDoublesAndCaps() {
        var d = RepeaterCore.RETRY_FIRST_SEC
        val seen = mutableListOf<Long>()
        repeat(7) { d = RepeaterCore.nextBackoff(d); seen += d }
        assertEquals(listOf(6L, 12L, 24L, 48L, 60L, 60L, 60L), seen)
        assertEquals(3L, RepeaterCore.nextBackoff(0))
    }

    @Test fun retryOnlyForTheCurrentRunWhileOn() {
        assertTrue(RepeaterCore.shouldRetry(true, true, 4, 4))
        assertFalse(RepeaterCore.shouldRetry(true, true, 3, 4))   // the user restarted or switched off since
        assertFalse(RepeaterCore.shouldRetry(false, true, 4, 4))  // switched off
        assertFalse(RepeaterCore.shouldRetry(true, false, 4, 4))  // setting turned off
    }
}
