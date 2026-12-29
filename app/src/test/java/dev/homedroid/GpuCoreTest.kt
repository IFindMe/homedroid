package dev.homedroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** GpuCore decides what a sysfs GPU counter means; the sysfs walk itself is thin Android glue. */
class GpuCoreTest {
    @Test
    fun parseReadsAPercentageAndRoundsToOneDecimal() {
        assertEquals(23.4, GpuCore.parse("23.4"))
        assertEquals(23.4, GpuCore.parse(" 23.44\n"))
        assertEquals(0.0, GpuCore.parse("0"))
        assertEquals(100.0, GpuCore.parse("100"))
    }

    @Test
    fun parseRefusesEverythingElse() {
        assertNull(GpuCore.parse(null))
        assertNull(GpuCore.parse(""))
        assertNull(GpuCore.parse("busy"))
        assertNull(GpuCore.parse("-1"))
        assertNull(GpuCore.parse("100.5"))
        assertNull(GpuCore.parse("NaN"))
        assertNull(GpuCore.parse("Infinity"))
    }

    @Test
    fun busyTakesTheFirstValidCandidateAndSkipsBrokenNodes() {
        assertNull(GpuCore.busy(emptyList()))
        assertNull(GpuCore.busy(listOf(null, "", "412")))
        // A broken first node (Adreno publishes one, Mali another) must not hide the good one.
        assertEquals(57.0, GpuCore.busy(listOf(null, "not a number", "57", "12")))
        assertEquals(12.0, GpuCore.busy(listOf("12")))
    }

    @Test
    fun theVendorFileNamesCoverThePublishedNodes() {
        assertEquals(listOf("gpu_busy_percentage", "busy_percentage", "utilization"), GpuCore.BUSY_FILES)
        assertEquals(listOf("gpu", "mali"), GpuCore.GPU_DIR_MARKS)
    }
}