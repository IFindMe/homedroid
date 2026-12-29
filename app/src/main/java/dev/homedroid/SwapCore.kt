package dev.homedroid

/**
 * Swap usage for the Vitals tile, decided free of Android so it can be unit tested.
 *
 * Android publishes no swap API, but the kernel does: /proc/meminfo carries SwapTotal and
 * SwapFree in kB (zram on most phones). [Device] reads that file and asks this object what the
 * lines mean: used/total bytes, or null when the phone has no swap or hides the counters.
 */
object SwapCore {
    /** Swap sizes in bytes, or null when there is no usable swap to report. */
    data class Usage(val usedBytes: Long, val totalBytes: Long)

    /**
     * The (SwapTotal, SwapFree) pair from [meminfo] lines, in bytes, or null when either is
     * missing, unparsable, zero or inverted (free larger than total is treated as no swap).
     */
    fun usage(text: String?): Usage? {
        var total = -1L
        var free = -1L
        text?.lineSequence()?.forEach { line ->
            val key = line.substringBefore(':', "")
            val kb = line.substringAfter(':', "").trim().removeSuffix("kB").trim().toLongOrNull() ?: return@forEach
            when (key.trim()) {
                "SwapTotal" -> total = kb
                "SwapFree" -> free = kb
            }
        }
        if (total <= 0 || free < 0 || free > total) return null
        return Usage((total - free) * 1024, total * 1024)
    }
}