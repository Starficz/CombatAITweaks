package org.starficz.combataitweaks.sim.vanilla

// Pure. Vanilla's ship-statistics history (obf combat/entities/super.java), for the vanilla sim.

/**
 * The last [cap] samples (value, duration). Over a window of [window] seconds back from the newest (the sample that
 * crosses the window included): [mean] = sum of values / sum of durations; [slope] = the least-squares slope of the
 * values against their start times (vanilla's Utils regression).
 */
class StatHistory(private val cap: Int) {
    private val v = FloatArray(cap)
    private val d = FloatArray(cap)
    private var n = 0
    private var head = 0
    val size get() = n

    fun add(value: Float, duration: Float) {
        v[head] = value; d[head] = duration
        head = (head + 1) % cap
        if (n < cap) n++
        cached = 0
    }

    /**
     * The last few [mean] / [slope] results since the newest [add] (keyed window, -(window + 1) for slope), so the sim's
     * per-step reads (the strafe's sticky-retreat test, three per ship per step) don't re-walk the ring between its ~1 s
     * samples. Same values: the inputs are unchanged until the next [add].
     */
    private val cacheKey = FloatArray(CACHE)
    private val cacheVal = FloatArray(CACHE)
    private var cached = 0

    private inline fun memo(key: Float, compute: () -> Float): Float {
        for (k in 0 until cached) if (cacheKey[k] == key) return cacheVal[k]
        val r = compute()
        if (cached < CACHE) { cacheKey[cached] = key; cacheVal[cached] = r; cached++ }
        return r
    }

    /** Index of the k-th newest sample (0 = newest). */
    private fun idx(k: Int) = ((head - 1 - k) % cap + cap) % cap

    /** How many samples the window [window] takes (newest back until the durations pass it). */
    private fun count(window: Float): Int {
        var sum = 0f; var c = 0
        while (c < n) { sum += d[idx(c)]; c++; if (sum > window) break }
        return c
    }

    fun mean(window: Float): Float = memo(window + 0f) { meanOf(window) }

    fun slope(window: Float): Float = memo(-(window + 1f)) { slopeOf(window) }

    private fun meanOf(window: Float): Float {
        val c = count(window)
        var sv = 0f; var sd = 0f
        for (k in 0 until c) { sv += v[idx(k)]; sd += d[idx(k)] }
        return if (sd > 0f) sv / sd else 0f
    }

    private fun slopeOf(window: Float): Float {
        val c = count(window)
        if (c < 2) return 0f
        var x = 0f; var sx = 0f; var sy = 0f; var sxx = 0f; var sxy = 0f
        for (k in c - 1 downTo 0) {
            val i = idx(k)
            sx += x; sy += v[i]; sxx += x * x; sxy += x * v[i]
            x += d[i]
        }
        val den = c * sxx - sx * sx
        return if (den == 0f) 0f else (c * sxy - sx * sy) / den
    }

    private companion object {
        const val CACHE = 4
    }
}
