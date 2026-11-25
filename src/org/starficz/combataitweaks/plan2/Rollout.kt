package org.starficz.combataitweaks.plan2

// Pure: no game API. v4's rollout continuation (docs/v4-design.md §6.1): after the first decision window, each CAT ship
// in the sim follows a cheap stand-in for what v4 would choose later. The stand-in is a learned model, multinomial
// logistic regression fitted offline (tools/v4/fit_rollout.py) on v4's own and its reference search's decisions.

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.min
import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.plan.RolloutChoice
import org.starficz.combataitweaks.plan.RolloutState

/** The stand-in's inputs, the same in the sim (inference) and in the training dump (tools/v4/fit_rollout.py). */
object RolloutFeatures {
    /** A ship's own features, in vector order. */
    val BASE = listOf("flux", "hard", "hull", "armor", "ovl", "vent", "shield", "canVent", "inRate", "threat", "support",
        "hasTgt", "gap", "closing", "tFlux", "tHull", "tDown", "sysReady", "sHold", "sBack", "since")
    /** A target candidate's features (the conditional logit), in vector order. */
    val CAND = listOf("gap", "flux", "hull", "down", "cur", "near", "danger")

    private fun b(x: Boolean) = if (x) 1.0 else 0.0
    private fun log1p(x: Float) = ln(1.0 + maxOf(0f, x))

    /** [s]'s own features, with [stance] (0 / 1 / 2) and [since] (seconds) as the stance it holds now. */
    fun base(s: RolloutState, stance: Int = s.stance, since: Float = s.since): DoubleArray = doubleArrayOf(
        s.flux.toDouble(), s.hardFlux.toDouble(), s.hull.toDouble(), s.armor.toDouble(), b(s.overloaded), b(s.venting),
        b(s.shield), b(s.canVent), log1p(s.inRate * 10f), log1p(s.threat), log1p(s.support), b(s.hasTarget),
        min(s.gap, 3f).toDouble(), s.closing.toDouble().coerceIn(-2.0, 2.0), s.tgtFlux.toDouble(), s.tgtHull.toDouble(),
        b(s.tgtDown), b(s.sysReady), b(stance == 1), b(stance == 2), min(since, 10f) / 10.0)

    /** Candidate [c] of [s]. */
    fun cand(s: RolloutState, c: Int): DoubleArray = doubleArrayOf(min(s.cGap[c], 3f).toDouble(), s.cFlux[c].toDouble(),
        s.cHull[c].toDouble(), b(s.cDown[c]), b(s.cCur[c]), b(s.cNear[c]), log1p(s.cDanger[c]))
}

/**
 * The learned stand-in (multinomial logistic regression): standardized features, a softmax over stances and over flux
 * uses, a logistic for system use, a conditional logit over target candidates. Deterministic: the most likely choice,
 * so the K shared salts stay paired. Options a ship lacks are masked (bleed without a shield or hard flux, a vent it
 * can't take, a system that isn't ready).
 */
class RolloutModel(
    val mean: DoubleArray, val std: DoubleArray,
    val stanceW: Array<DoubleArray>, val stanceB: DoubleArray,
    val fluxW: Array<DoubleArray>, val fluxB: DoubleArray,
    val sysW: DoubleArray, val sysB: Double,
    val cMean: DoubleArray, val cStd: DoubleArray, val candW: DoubleArray,
    val name: String = "",
) {
    private fun z(x: DoubleArray, m: DoubleArray, s: DoubleArray) = DoubleArray(x.size) { (x[it] - m[it]) / s[it] }
    private fun dot(w: DoubleArray, x: DoubleArray): Double { var t = 0.0; for (i in w.indices) t += w[i] * x[i]; return t }

    /** The class with the highest logit among those [allowed]. */
    private fun argmax(w: Array<DoubleArray>, b: DoubleArray, x: DoubleArray, allowed: (Int) -> Boolean): Int {
        var best = 0; var bestV = Double.NEGATIVE_INFINITY
        for (c in w.indices) if (allowed(c)) { val v = dot(w[c], x) + b[c]; if (v > bestV) { bestV = v; best = c } }
        return best
    }

    fun decide(s: RolloutState, out: RolloutChoice) {
        val x = z(RolloutFeatures.base(s), mean, std)
        out.stance = argmax(stanceW, stanceB, x) { it != 1 || s.hasTarget }
        val free = !s.overloaded && !s.venting
        out.flux = argmax(fluxW, fluxB, x) { when (it) {
            1 -> free && s.shield && s.hardFlux >= Tuning.bleedBranchFlux
            2 -> free && s.canVent && s.flux >= Tuning.ventBranchFlux
            else -> true
        } }
        out.sys = s.sysReady && dot(sysW, x) + sysB > 0.0
        var best = -1; var bestV = Double.NEGATIVE_INFINITY
        for (c in 0 until s.nCands) {
            val v = dot(candW, z(RolloutFeatures.cand(s, c), cMean, cStd))
            if (v > bestV) { bestV = v; best = c }
        }
        out.target = best
    }
}

/**
 * v4's in-rollout re-decision (C, [org.starficz.combataitweaks.config.V4Tuning.v4ReDecide]): linear predictions, on a
 * ship's standardized [RolloutFeatures.base] at a decision point, of the fleet value gained by switching its stance
 * there: [gainBack] (a pressing or holding ship backs off now) and [gainPress] (a backing ship presses again). Fitted
 * offline (scratchpad v4-debug fit_switch.py) on paired sims: the same intents and salt, with and without the switch
 * at that point. A cheap stand-in for a look-ahead from the decision point (the sim's state can't be forked).
 */
class SwitchModel(val mean: DoubleArray, val std: DoubleArray, val backW: DoubleArray, val backB: Double,
                  val pressW: DoubleArray, val pressB: Double, val name: String = "") {
    private fun lin(w: DoubleArray, b: Double, s: RolloutState): Double {
        val x = RolloutFeatures.base(s)
        var t = b
        for (i in w.indices) t += w[i] * (x[i] - mean[i]) / std[i]
        return t
    }
    fun gainBack(s: RolloutState): Double = lin(backW, backB, s)
    fun gainPress(s: RolloutState): Double = lin(pressW, pressB, s)

    /** The stance [out] takes at a re-decision point of [s] (0 / 1 / 2, as RolloutChoice), [margin]: the least gain. */
    fun redecide(s: RolloutState, out: RolloutChoice, margin: Float) {
        if (s.stance != 2) { if (gainBack(s) > margin) out.stance = 2 }
        else if (gainPress(s) > margin) out.stance = 0
    }
}

/**
 * What one sim's rollout saw (the replay's training dump and the consistency check): each CAT ship's state at t = 0,
 * and its stance at the [marks] (seconds). One per sim: not shared between threads.
 */
class RolloutLog(val marks: FloatArray = floatArrayOf(2f, 4f), val atTime: Float = -1f) {
    val first = HashMap<String, RolloutState>()
    val stanceAt = HashMap<String, IntArray>()
    /** Each CAT ship's state at the decision point [atTime] (none when negative). */
    val at = HashMap<String, RolloutState>()
    fun see(id: String, s: RolloutState) {
        if (s.time <= 0f) first[id] = copy(s)
        if (atTime >= 0f && kotlin.math.abs(s.time - atTime) < 0.01f) at[id] = copy(s)
        for ((j, m) in marks.withIndex()) if (kotlin.math.abs(s.time - m) < 0.01f)
            stanceAt.getOrPut(id) { IntArray(marks.size) { -1 } }[j] = s.stance
    }

    companion object {
        fun copy(s: RolloutState): RolloutState = RolloutState().also { c ->
            c.time = s.time; c.flux = s.flux; c.hardFlux = s.hardFlux; c.hull = s.hull; c.armor = s.armor
            c.overloaded = s.overloaded; c.venting = s.venting; c.shield = s.shield; c.canVent = s.canVent; c.inRate = s.inRate
            c.threat = s.threat; c.support = s.support; c.gap = s.gap; c.closing = s.closing; c.tgtFlux = s.tgtFlux
            c.tgtHull = s.tgtHull; c.tgtDown = s.tgtDown; c.hasTarget = s.hasTarget; c.sysReady = s.sysReady
            c.stance = s.stance; c.since = s.since; c.nCands = s.nCands
            s.cIdx.copyInto(c.cIdx); s.cGap.copyInto(c.cGap); s.cFlux.copyInto(c.cFlux); s.cHull.copyInto(c.cHull)
            s.cDown.copyInto(c.cDown); s.cCur.copyInto(c.cCur); s.cNear.copyInto(c.cNear); s.cDanger.copyInto(c.cDanger)
        }
    }
}
