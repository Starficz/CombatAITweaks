package org.starficz.combataitweaks.sim

// Pure: no game API, compiled into the unit tests.

import kotlin.math.max
import kotlin.math.min

/**
 * Shield-drop windows that keep a ship out of an overload (the user, 2026-11-17: "find the cheapest windows, taking
 * shield fold times into account, where we drain enough flux that we can survive").
 *
 * Input is the shield-on forecast for one ship, per sim step: its flux and the shield flux it has absorbed so far.
 * Over [BIN] s bins up to the forecast overload:
 * - dropping the shield in a bin saves the shield flux it would have absorbed there, plus the upkeep;
 * - and costs that flux back as raw damage on armor (absorbed flux / flux per damage);
 * - a window [a, b] counts as down until b + the shield's unfold time (it isn't fully back before then), for both.
 * The windows with the best saving per cost (each at least [minDown] s, not overlapping) are taken greedily until the
 * flux at the overload point is under the max with [MARGIN] to spare. Returns [a0, b0, a1, b1, ...] in seconds from the
 * forecast's start (shield down from a, raised at b), or null when the forecast has no overload or no windows would
 * prevent it.
 */
object ShieldWindows {
    const val BIN = 0.25f
    const val MARGIN = 0.05f

    fun find(
        flux: FloatArray, shieldFlux: FloatArray, overloadStart: Float, maxFlux: Float, upkeep: Float,
        fluxPerDamage: Float, unfoldTime: Float, minDown: Float = 0.5f,
        /** Windows already in force (a refinement pass): their bins aren't reused. */
        existing: FloatArray = FloatArray(0),
    ): FloatArray? {
        if (overloadStart < 0f || maxFlux <= 0f) return null
        val k = max(1, (BIN / DT).toInt())
        val steps = min(flux.size, shieldFlux.size)
        val tBin = min(steps / k, (overloadStart / BIN).toInt())
        if (tBin <= 0) return null
        val nb = tBin
        val save = FloatArray(nb)
        val cost = FloatArray(nb)
        val fpd = max(0.05f, fluxPerDamage)
        for (j in 0 until nb) {
            val end = min(steps - 1, (j + 1) * k - 1)
            val start = j * k - 1
            val absorbed = shieldFlux[end] - (if (start >= 0) shieldFlux[start] else 0f)
            save[j] = absorbed + upkeep * BIN
            cost[j] = absorbed / fpd
        }
        val taken = BooleanArray(nb)
        var i = 0
        while (i + 1 < existing.size) {
            val a = (existing[i] / BIN).toInt(); val b = ((existing[i + 1] + unfoldTime) / BIN).toInt()
            for (j in max(0, a)..min(nb - 1, b)) taken[j] = true
            i += 2
        }
        // flux to remove by the overload: the forecast's flux just before it plus what the overloading bin's hits put on
        // the shield (the overflow), down to the max less the margin
        val atOverload = flux[min(steps - 1, max(0, tBin * k - 1))]
        val oEnd = min(steps - 1, (tBin + 1) * k - 1)
        val overflow = shieldFlux[oEnd] - shieldFlux[min(steps - 1, max(0, tBin * k - 1))]
        val need = max(MARGIN * maxFlux, atOverload + overflow - (1f - MARGIN) * maxFlux)
        val unfoldBins = (unfoldTime / BIN).toInt() + 1
        val minBins = max(1, (minDown / BIN).toInt())
        val out = ArrayList<Float>()
        var removed = 0f
        while (removed < need) {
            var bestA = -1; var bestB = -1; var bestRatio = -1f; var bestSave = 0f
            for (a in 0 until nb) {
                if (taken[a]) continue
                var s = 0f; var c = 0f
                for (b in a until nb) {
                    if (taken[b]) break
                    s += save[b]; c += cost[b]
                    if (b - a + 1 < minBins) continue
                    // the fold: down until b + unfold, within the bins before the overload
                    var fs = s; var fc = c
                    for (u in 1..unfoldBins) {
                        val j = b + u
                        if (j >= nb || taken[j]) break
                        fs += save[j]; fc += cost[j]
                    }
                    val ratio = fs / (fc + 1f)
                    if (ratio > bestRatio) { bestRatio = ratio; bestA = a; bestB = b; bestSave = fs }
                }
            }
            if (bestA < 0 || bestSave <= 0f) return null
            for (j in bestA..min(nb - 1, bestB + unfoldBins)) taken[j] = true
            out += bestA * BIN; out += (bestB + 1) * BIN
            removed += bestSave
        }
        return (existing.toList() + out).toFloatArray()
    }

    /** Whether time [t] (seconds from the forecast's start) is inside one of [windows]. */
    fun down(windows: FloatArray, t: Float): Boolean {
        var i = 0
        while (i + 1 < windows.size) {
            if (t >= windows[i] && t < windows[i + 1]) return true
            i += 2
        }
        return false
    }
}
