package org.starficz.combataitweaks.sim.v3

// Pure: no game API. The sim CAT ships' target rules (docs/v3-design.md §14 "Net value and target rules").

import kotlin.math.hypot
import kotlin.math.max

/**
 * How a CAT ship picks the enemy it flies at and fires on in a sim (docs/v3-design.md §14): the sim re-applies the rule
 * at every retarget step ([RETARGET_STEPS]). A portfolio of rules per ship, after Churchill & Buro's Portfolio Greedy
 * Search for RTS combat: [Search] tests one change at a time and keeps it only when the cluster's net value gains.
 */
enum class TargetRule(val code: String) {
    /** The closest live enemy (centre distance minus its radius): v3's behaviour before 2026-11-19, the default. */
    CLOSEST("c"),
    /** Within reach ([RULE_REACH_MARGIN]), the most exposed: overloaded or venting, high flux, low hull ([TargetScene.vulnerability]). */
    VULNERABLE("v"),
    /** Within reach, the quickest kill: least effective HP over this ship's damage rate, plus travel ([TargetScene.killTime]). */
    QUICK_KILL("q"),
    /** Within reach, the cluster's shared quickest kill: effective HP over every CAT ship's damage rate that reaches it. */
    FOCUS("f"),
}

/**
 * The rules' reach: an enemy counts when its edge is within the ship's weapon reach + this (su). 500 su is a few
 * seconds' closing for most hulls at combat speed: a target the ship can be shooting soon, not one across the map
 * (beyond it the rule falls back to [TargetRule.CLOSEST]).
 */
const val RULE_REACH_MARGIN = 500f
/** [TargetRule.VULNERABLE]'s weights: down (overloaded or venting), shield flux level, hull missing (0..1 each). */
const val VULN_DOWN = 3f
const val VULN_FLUX = 2f
const val VULN_HULL = 2f
/** [TargetRule.VULNERABLE]: added for the current target, so a ship doesn't flip between two near-equal targets. */
const val VULN_STICK = 0.5f
/** The time rules ([TargetRule.QUICK_KILL], [TargetRule.FOCUS]): the current target's time is scaled by this (stickiness). */
const val TIME_STICK = 0.8f

/**
 * The ships as the target rules see them at one retarget step, filled by the sim ([org.starficz.combataitweaks.sim.VanillaSim]'s
 * CatSteering) and read by [pick]. Arrays by the sim's agent index; reused across steps.
 */
class TargetScene(val n: Int) {
    val x = FloatArray(n); val y = FloatArray(n); val radius = FloatArray(n)
    val owner = IntArray(n)
    val alive = BooleanArray(n)
    /** Overloaded or venting now. */
    val down = BooleanArray(n)
    val shielded = BooleanArray(n)
    /** Flux level (0..1) and hull level (0..1). */
    val flux = FloatArray(n); val hullLevel = FloatArray(n)
    /** Damage it takes to kill it now: hull + armor left + what its shield can still take when up ([effectiveHp]). */
    val effHp = FloatArray(n)
    /** As a shooter: weapon reach (su), sustained dps of its non-PD weapons, top speed. */
    val reach = FloatArray(n); val dps = FloatArray(n); val speed = FloatArray(n)
    /** CAT ships flown by the rules: their dps counts toward [TargetRule.FOCUS]'s shared score. */
    val cat = BooleanArray(n)
    /** [TargetRule.FOCUS]'s shared score per enemy ([prepare]); +inf when no CAT ship reaches it. */
    val focus = FloatArray(n)

    /** Edge distance from [s]'s centre to [e]'s edge. */
    fun gap(s: Int, e: Int): Float = hypot(x[e] - x[s], y[e] - y[s]) - radius[e]

    fun hostile(s: Int, e: Int): Boolean = alive[e] && owner[e] != owner[s] && owner[e] in 0..1

    /** [e] within [s]'s weapon reach + [RULE_REACH_MARGIN]. */
    fun inReach(s: Int, e: Int): Boolean = gap(s, e) <= reach[s] + RULE_REACH_MARGIN

    /**
     * [TargetRule.VULNERABLE]'s score of [e] for [s] (higher: better): [VULN_DOWN] when down, [VULN_FLUX] x flux level
     * when shielded (closer to an overload; a shieldless ship's flux doesn't expose it), [VULN_HULL] x hull missing,
     * minus the gap over the rule's reach (0..1: nearer wins among equals).
     */
    fun vulnerability(s: Int, e: Int): Float =
        (if (down[e]) VULN_DOWN else 0f) + (if (shielded[e]) VULN_FLUX * flux[e] else 0f) + VULN_HULL * (1f - hullLevel[e]) -
            max(0f, gap(s, e)) / (reach[s] + RULE_REACH_MARGIN)

    /**
     * [TargetRule.QUICK_KILL]'s time for [s] to kill [e] (lower: better): its effective HP over [s]'s dps (no overkill:
     * the smallest job first), plus the time to close from the gap to its reach at top speed (floor 50 su/s).
     */
    fun killTime(s: Int, e: Int): Float =
        effHp[e] / max(1f, dps[s]) + max(0f, gap(s, e) - reach[s]) / max(50f, speed[s])

    /**
     * [TargetRule.FOCUS]'s shared score, once per retarget step: per enemy, its effective HP over the summed dps of
     * every CAT ship ([cat]) that reaches it. Every CAT ship reads the same numbers, so ships whose reach overlaps
     * converge on one target: focus fire only pays when several ships do it.
     */
    fun prepare() {
        for (e in 0 until n) {
            focus[e] = Float.POSITIVE_INFINITY
            if (!alive[e] || owner[e] !in 0..1) continue
            var sum = 0f
            for (s in 0 until n) if (cat[s] && alive[s] && owner[s] != owner[e] && inReach(s, e)) sum += max(1f, dps[s])
            if (sum > 0f) focus[e] = effHp[e] / sum
        }
    }

    /**
     * [s]'s pick under [rule] among the enemies in its reach ([current]: its target so far, -1 none, favoured a little);
     * -1 when [rule] is [TargetRule.CLOSEST] or no enemy is in reach (the caller then takes the closest). Ties: the nearer.
     */
    fun pick(rule: TargetRule, s: Int, current: Int): Int {
        if (rule == TargetRule.CLOSEST) return -1
        var best = -1
        var bestScore = 0f
        var bestGap = 0f
        for (e in 0 until n) {
            if (!hostile(s, e) || !inReach(s, e)) continue
            val g = gap(s, e)
            // a higher-is-better score for every rule
            val score = when (rule) {
                TargetRule.VULNERABLE -> vulnerability(s, e) + if (e == current) VULN_STICK else 0f
                TargetRule.QUICK_KILL -> -killTime(s, e) * (if (e == current) TIME_STICK else 1f)
                else -> -focus[e] * (if (e == current) TIME_STICK else 1f)
            }
            if (best < 0 || score > bestScore || (score == bestScore && g < bestGap)) { best = e; bestScore = score; bestGap = g }
        }
        return best
    }

    companion object {
        /**
         * Damage it takes to kill a ship now: [hull] + [armorLeft] + (shield up and not [down]) the damage its shield
         * can still take before it overloads (free flux over flux per damage, as [org.starficz.combataitweaks.sim.SimDefense.shieldHp]).
         */
        fun effectiveHp(hull: Float, armorLeft: Float, shielded: Boolean, down: Boolean, freeFlux: Float,
                        fluxPerDamage: Float): Float =
            hull + max(0f, armorLeft) + if (shielded && !down) max(0f, freeFlux) / max(0.01f, fluxPerDamage) else 0f
    }
}
