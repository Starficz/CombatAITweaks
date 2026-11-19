package org.starficz.combataitweaks.sim.v3

// Pure: no game API (the frame AI feeds it; the unit tests check it).

import org.starficz.combataitweaks.sim.Tuning


/**
 * The frame's flux trip ([Tuning.v3FluxTrip], docs/v3-design.md §14 "Flux trip"): the real flux level sampled every
 * [STEP] s, and the last few plans' predicted flux paths (Orders.fluxPath (v3/plan/Planner.kt)). It
 * trips when the real rise over the last [Tuning.v3FluxTripWindow] s beats the rise the plan current at the window's
 * start predicted (that plan at most [MAX_STALE] s older than the window's start) by more than
 * [Tuning.v3FluxTripExcess], at [Tuning.v3FluxTripFloor] flux or more; then the shield stays down
 * [Tuning.v3FluxTripDrop] s, and no new trip for [Tuning.v3FluxTripRearm] s after. Pure (no game API): unit-tested.
 */
class FluxTrip(
    /** Seconds between a predicted path's points (Orders.INCOMING_BIN). */
    private val bin: Float,
) {
    private val times = FloatArray(SAMPLES)
    private val levels = FloatArray(SAMPLES)
    private var n = 0
    private var head = 0
    private var lastAt = -99f
    private val planTimes = FloatArray(PLANS)
    private val paths = arrayOfNulls<FloatArray>(PLANS)
    private var plans = 0
    private var planHead = 0
    private var trippedAt = -99f

    /** Records the flux [level] at game time [now] (at most every [STEP] s). */
    fun sample(now: Float, level: Float) {
        if (now - lastAt < STEP) return
        lastAt = now
        times[head] = now; levels[head] = level
        head = (head + 1) % SAMPLES
        if (n < SAMPLES) n++
    }

    /**
     * Records a plan's predicted flux [path] from its snapshot at [snapTime]; the planner republishes after every sim of
     * a snapshot, so a later path for the same snapshot replaces the earlier one.
     */
    fun plan(snapTime: Float, path: FloatArray) {
        val last = (planHead + PLANS - 1) % PLANS
        if (plans > 0 && planTimes[last] == snapTime) { paths[last] = path; return }
        planTimes[planHead] = snapTime; paths[planHead] = path
        planHead = (planHead + 1) % PLANS
        if (plans < PLANS) plans++
    }

    /** The real flux level at or just before [t] (null: no sample that old). */
    fun levelAt(t: Float): Float? {
        var best: Float? = null; var bestT = -Float.MAX_VALUE
        for (k in 0 until n) if (times[k] <= t && times[k] > bestT) { bestT = times[k]; best = levels[k] }
        return best
    }

    /** Whether the real rise from [now] − window to [now], at [level] now, trips (see the class). */
    fun trips(now: Float, level: Float): Boolean {
        if (Tuning.v3FluxTrip < 0.5f || level < Tuning.v3FluxTripFloor) return false
        val t0 = now - Tuning.v3FluxTripWindow
        val real0 = levelAt(t0) ?: return false
        // the newest plan from at or before the window's start, not too stale
        var path: FloatArray? = null; var snap = -Float.MAX_VALUE
        for (k in 0 until plans) {
            val st = planTimes[k]
            if (st <= t0 && st > snap && t0 - st <= MAX_STALE) { snap = st; path = paths[k] }
        }
        path ?: return false
        val predicted = at(path, now - snap) - at(path, t0 - snap)
        return level - real0 - predicted > Tuning.v3FluxTripExcess
    }

    /** Whether the shield is to be down now: a trip in force, or a new one (when re-armed). */
    fun down(now: Float, level: Float): Boolean {
        val since = now - trippedAt
        if (since < Tuning.v3FluxTripDrop) return true
        if (since < Tuning.v3FluxTripDrop + Tuning.v3FluxTripRearm) return false
        if (!trips(now, level)) return false
        trippedAt = now
        return true
    }

    private fun at(path: FloatArray, dt: Float): Float {
        val x = (dt / bin).coerceIn(0f, (path.size - 1).toFloat())
        val i = x.toInt().coerceAtMost(path.size - 2).coerceAtLeast(0)
        if (path.size < 2) return path[0]
        val f = x - i
        return path[i] * (1f - f) + path[i + 1] * f
    }

    companion object {
        const val STEP = 0.1f
        const val SAMPLES = 50
        const val PLANS = 32
        /** A plan older than this at the window's start isn't the forecast for it (the measurement skipped those). */
        const val MAX_STALE = 1f
    }
}
