package dev.homedroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** SwapCore decides what /proc/meminfo swap lines mean; the file read itself is thin Android glue. */
class SwapCoreTest {
    @Test
    fun usageReadsTheMeminfoLinesIntoBytes() {
        val u = SwapCore.usage("MemTotal:       7963584 kB\nSwapTotal:      3012064 kB\nSwapFree:       2575328 kB\n")!!
        assertEquals(3012064L * 1024, u.totalBytes)
        assertEquals((3012064 - 2575328) * 1024, u.usedBytes)
    }

    @Test
    fun usageFindsTheLinesWhereverTheySit() {
        // The keys do not have to be adjacent, and extra spacing/units are fine.
        val u = SwapCore.usage("SwapFree:  100 kB\nMemAvailable: 5 kB\nSwapTotal: 400 kB\n")!!
        assertEquals(400 * 1024, u.totalBytes)
        assertEquals(300 * 1024, u.usedBytes)
    }

    @Test
    fun usageRefusesMissingBrokenAndInvertedCounters() {
        assertNull(SwapCore.usage(null))
        assertNull(SwapCore.usage("MemTotal: 100 kB\n")) // no swap lines at all
        assertNull(SwapCore.usage("SwapTotal: 0 kB\nSwapFree: 0 kB\n")) // no swap configured
        assertNull(SwapCore.usage("SwapTotal: 400 kB\n")) // free missing
        assertNull(SwapCore.usage("SwapTotal: abc kB\nSwapFree: 1 kB\n")) // unparsable
        assertNull(SwapCore.usage("SwapTotal: 400 kB\nSwapFree: 900 kB\n")) // inverted
        assertNull(SwapCore.usage("SwapTotal: -1 kB\nSwapFree: 0 kB\n"))
    }

    @Test
    fun fullSwapIsZeroUsedNotMissing() {
        val u = SwapCore.usage("SwapTotal: 512 kB\nSwapFree: 0 kB\n")!!
        assertEquals(512 * 1024, u.totalBytes)
        assertEquals(512 * 1024, u.usedBytes)
    }
}