package dev.homedroid

/**
 * GPU load for the Vitals tile, decided free of Android so it can be unit tested.
 *
 * Android publishes no API for system-wide GPU load, so [Metrics] reads the few sysfs files the
 * SoC vendors expose (Adreno's kgsl class, Mali and generic devfreq nodes) and asks this object
 * what they mean: a busy percentage in 0..100, or null when the phone publishes nothing usable.
 */
object GpuCore {
    /** File names that hold a GPU busy percentage on the vendors that publish one, best first. */
    val BUSY_FILES = listOf("gpu_busy_percentage", "busy_percentage", "utilization")

    /** Directory whose name must contain one of these for its busy files to count. */
    val GPU_DIR_MARKS = listOf("gpu", "mali")

    /** Roots whose busy files sit directly inside them (Adreno publishes them at the class root). */
    val DIRECT_ROOTS = listOf("/sys/class/kgsl/kgsl")

    /** Roots to scan one level of subdirectories of, keeping only [GPU_DIR_MARKS] names (devfreq, Mali). */
    val SCAN_ROOTS = listOf("/sys/class/devfreq", "/sys/devices/platform/soc")

    /**
     * The first [contents] that parse as a GPU busy percentage, in priority order. A value outside
     * 0..100 or anything unparsable is skipped, so one broken node cannot hide a good one.
     */
    fun busy(contents: List<String?>): Double? = contents.asSequence().mapNotNull { parse(it) }.firstOrNull()

    /** A sysfs percentage: a finite number in 0..100 rounded to one decimal; null otherwise. */
    fun parse(text: String?): Double? {
        val v = text?.trim()?.toDoubleOrNull() ?: return null
        return if (!v.isFinite() || v < 0 || v > 100) null else Math.round(v * 10) / 10.0
    }
}