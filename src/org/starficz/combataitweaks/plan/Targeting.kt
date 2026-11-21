package org.starficz.combataitweaks.plan

// Pure: no game API. The sim CAT ships' target rules (docs/v3-design.md §14 "Net value and target rules").

import kotlin.math.hypot
import kotlin.math.max
import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.sim.*

/**
 * How a CAT ship picks the enemy it flies at and fires on in a sim (docs/v3-design.md §14): the sim re-applies the rule
 * at every retarget step ([RETARGET_STEPS]). A portfolio of rules per ship, after Churchill & Buro's Portfolio Greedy
 * Search for RTS combat: [Search] tests one change at a time and keeps it only when the cluster's net value gains.
 */
enum class TargetRule(val code: String) {
    /** The closest live enemy (centre distance minus its radius): v3's behaviour before 2026-11-19, the default. */
    CLOSEST("c"),
    /** Within reach ([Tuning.ruleReach]), the most exposed: overloaded or venting, high flux, low hull ([TargetScene.vulnerability]). */
    VULNERABLE("v"),
    /** Within reach, the quickest kill: least effective HP over this ship's damage rate, plus travel ([TargetScene.killTime]). */
    QUICK_KILL("q"),
    /** Within reach, the cluster's shared quickest kill: effective HP over every CAT ship's damage rate that reaches it. */
    FOCUS("f"),
    /**
     * Within a few seconds' closing ([TargetScene.safeReach]), the target whose surroundings are least dangerous: the
     * quickest kill, its time scaled up by the other enemies' dps that could reach the ship at its engagement range from
     * it ([TargetScene.danger], [TargetScene.safety]). Only the safe retarget test gives it ([Search.verify], for a
     * ship the plan has retreating; not one of [Search.ruleMoves]); the user, 2026-11-20.
     */
    SAFE("s"),
}


/** One CAT ship as the overkill diversion's candidate test sees it ([divertCandidates]). */
class DivertShip(val id: String, val x: Float, val y: Float, val reach: Float,
                 /** It flies at the target (the plan's t = 0 pick). */
                 val assigned: Boolean)

/**
 * The overkill diversion's candidates (the user, 2026-11-20; docs/v3-design.md §14 "Overkill diversion") on a target at
 * ([tx], [ty]) of radius [tRadius] that dies anyway: the [ships] assigned to it and not yet in weapon reach of it (edge
 * distance over their reach) with an ally ahead on their approach, one that is assigned to it or already in reach of
 * it, nearer the target and within [Tuning.divertCone] degrees of the line from the target to the ship (the cone's
 * apex at the target, so it is the ship's own side of the target). Furthest first. A ship with no ally ahead is
 * flanking or cutting the target off, and keeps it.
 */
fun divertCandidates(tx: Float, ty: Float, tRadius: Float, ships: List<DivertShip>): List<String> {
    fun dist(s: DivertShip) = hypot(tx - s.x, ty - s.y)
    fun inRange(s: DivertShip) = dist(s) - tRadius <= s.reach
    val cosCone = kotlin.math.cos(Math.toRadians(Tuning.divertCone.toDouble())).toFloat()
    val out = ArrayList<Pair<String, Float>>()
    for (s in ships) {
        if (!s.assigned || inRange(s)) continue
        val ds = dist(s)
        if (ds < 1f) continue
        // the cone's apex at the target: an ally near the target is "ahead" only on this ship's side of it, so a ship
        // closing from another side (a flanker) isn't diverted by an ally hugging the target elsewhere
        val ux = (s.x - tx) / ds; val uy = (s.y - ty) / ds
        val ahead = ships.any { a ->
            if (a === s || !(a.assigned || inRange(a))) return@any false
            val da = dist(a)
            da < ds && (da < 1f || ((a.x - tx) * ux + (a.y - ty) * uy) / da >= cosCone)
        }
        if (ahead) out += s.id to ds
    }
    return out.sortedByDescending { it.second }.map { it.first }
}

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
    /** Main DPS gun engagement range (su; 0 when unarmed / PD-only) and combat-ship flag (false for pure carriers / civilians). */
    val engage = FloatArray(n)
    val combat = BooleanArray(n) { true }
    /** CAT ships flown by the rules: their dps counts toward [TargetRule.FOCUS]'s shared score. */
    val cat = BooleanArray(n)
    /** [TargetRule.FOCUS]'s shared score per enemy ([prepare]); +inf when no CAT ship reaches it. */
    val focus = FloatArray(n)

    /** Edge distance from [s]'s centre to [e]'s edge. */
    fun gap(s: Int, e: Int): Float = hypot(x[e] - x[s], y[e] - y[s]) - radius[e]

    fun hostile(s: Int, e: Int): Boolean = alive[e] && owner[e] != owner[s] && owner[e] in 0..1

    /** [e] within [s]'s weapon reach + [Tuning.ruleReach]. */
    fun inReach(s: Int, e: Int): Boolean = gap(s, e) <= reach[s] + Tuning.ruleReach

    /**
     * [TargetRule.VULNERABLE]'s score of [e] for [s] (higher: better): [Tuning.vulnDown] when down, [Tuning.vulnFlux] x flux level
     * when shielded (closer to an overload; a shieldless ship's flux doesn't expose it), [Tuning.vulnHull] x hull missing,
     * minus the gap over the rule's reach (0..1: nearer wins among equals).
     */
    fun vulnerability(s: Int, e: Int): Float =
        (if (down[e]) Tuning.vulnDown else 0f) + (if (shielded[e]) Tuning.vulnFlux * flux[e] else 0f) + Tuning.vulnHull * (1f - hullLevel[e]) -
            max(0f, gap(s, e)) / (reach[s] + Tuning.ruleReach)

    /**
     * [TargetRule.QUICK_KILL]'s time for [s] to kill [e] (lower: better): its effective HP over [s]'s dps (no overkill:
     * the smallest job first), plus the time to close from the gap to its reach at top speed (floor 50 su/s).
     */
    fun killTime(s: Int, e: Int): Float =
        effHp[e] / max(1f, dps[s]) + max(0f, gap(s, e) - reach[s]) / max(50f, speed[s])

    /**
     * [TargetRule.SAFE]'s reach: [s] gets [e] within its weapon reach after [time] s of closing at its top
     * speed (floor 50 su/s).
     */
    fun safeReach(s: Int, e: Int, time: Float = Tuning.safeReachTime): Boolean =
        gap(s, e) - reach[s] <= max(50f, speed[s]) * time

    /**
     * Whether [a] can actively flank [c]: a combat ship (not a pure carrier / civilian; battlecarriers included) with
     * weapons, within [Tuning.safeFlankRange] x its main DPS engagement range (edge-to-edge, ignoring fighter wings
     * and long-range missile launchers).
     */
    fun flankReach(a: Int, c: Int): Boolean =
        combat[a] && engage[a] > 0f && gap(a, c) - radius[a] <= engage[a] * Tuning.safeFlankRange

    /**
     * How unflanked enemy [c] is for [s] (0..1): 1 when no other live ally is within [flankReach] of [c] (or only on the
     * same bearing from [c] as [s], 0 deg), fading continuously with the widest angle at [c] to such an ally down to 0
     * at 180 deg (an ally on the opposite side of [c]).
     */
    fun unflanked(s: Int, c: Int): Float {
        if (c < 0) return 1f
        val tx = x[c]; val ty = y[c]
        val ds = hypot(x[s] - tx, y[s] - ty)
        if (ds < 1f) return 1f
        val ux = (x[s] - tx) / ds; val uy = (y[s] - ty) / ds
        var minCos = 1f
        for (a in 0 until n) {
            if (a == s || !alive[a] || owner[a] != owner[s] || !flankReach(a, c)) continue
            val da = hypot(x[a] - tx, y[a] - ty)
            if (da < 1f) continue
            val cos = (((x[a] - tx) * ux + (y[a] - ty) * uy) / da).coerceIn(-1f, 1f)
            if (cos < minCos) minCos = cos
        }
        return 1f - (kotlin.math.acos(minCos.toDouble()) / Math.PI).toFloat()
    }

    /**
     * [TargetRule.SAFE]'s closing-time cap (seconds) for [s]: [Tuning.safeReachTime] plus [Tuning.safeUnflankedTime] x
     * [unflanked] on [s]'s [current] target (or its closest live enemy when [current] isn't one).
     */
    fun safeReachTime(s: Int, current: Int, skip: Int = -1): Float {
        var c = if (current >= 0 && current != skip && hostile(s, current)) current else -1
        if (c < 0) {
            var bestG = Float.MAX_VALUE
            for (e in 0 until n) if (e != skip && hostile(s, e)) {
                val g = gap(s, e)
                if (g < bestG) { bestG = g; c = e }
            }
        }
        return Tuning.safeReachTime + if (c >= 0) Tuning.safeUnflankedTime * unflanked(s, c) else 0f
    }

    /**
     * [TargetRule.SAFE]'s danger of [e] for [s]: the summed dps of the other live enemies whose weapons could reach [s]
     * standing at its engagement range from [e] (on the line from [e] to [s], [e]'s radius + [s]'s reach from [e]'s
     * centre; where [s] is now when it is nearer): full when they reach it there, fading to none at
     * [Tuning.safeReachTime] s of closing (their top speed, floor 50 su/s).
     */
    fun danger(s: Int, e: Int): Float {
        val dx = x[s] - x[e]; val dy = y[s] - y[e]
        val d = hypot(dx, dy)
        val stand = radius[e] + reach[s]
        val px = if (d <= stand || d < 1f) x[s] else x[e] + dx / d * stand
        val py = if (d <= stand || d < 1f) y[s] else y[e] + dy / d * stand
        var sum = 0f
        for (o in 0 until n) {
            if (o == e || !hostile(s, o)) continue
            val g = hypot(x[o] - px, y[o] - py) - radius[s] - reach[o]
            val close = max(50f, speed[o]) * Tuning.safeReachTime
            if (g >= close) continue
            sum += dps[o] * if (g <= 0f || close <= 0f) 1f else 1f - g / close
        }
        return sum
    }

    /**
     * [TargetRule.SAFE]'s cost of [e] for [s] (lower: better): its kill time ([killTime]) x (1 + [Tuning.safeDanger] x
     * [danger] over [s]'s own dps): the quickest kill among quiet targets, a crowded one counting as a longer job.
     */
    fun safety(s: Int, e: Int): Float = killTime(s, e) * (1f + Tuning.safeDanger * danger(s, e) / max(1f, dps[s]))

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
     * [s]'s pick under [rule] among the enemies in its reach, never [skip] (the overkill diversion's doomed target) ([current]: its target so far, -1 none, favoured a little);
     * -1 when [rule] is [TargetRule.CLOSEST] or no enemy is in reach (the caller then takes the closest). Ties: the nearer.
     */
    fun pick(rule: TargetRule, s: Int, current: Int, skip: Int = -1): Int {
        if (rule == TargetRule.CLOSEST) return -1
        val safeTime = if (rule == TargetRule.SAFE) safeReachTime(s, current, skip) else 0f
        val safeMax = Tuning.safeReachTime + Tuning.safeUnflankedTime
        var best = -1
        var bestScore = 0f
        var bestGap = 0f
        for (e in 0 until n) {
            val ok = if (rule == TargetRule.SAFE) safeReach(s, e, if (e == current) max(safeTime, safeMax) else safeTime) else inReach(s, e)
            if (e == skip || !hostile(s, e) || !ok) continue
            val g = gap(s, e)
            // a higher-is-better score for every rule
            val score = when (rule) {
                TargetRule.VULNERABLE -> vulnerability(s, e) + if (e == current) Tuning.vulnStick else 0f
                TargetRule.QUICK_KILL -> -killTime(s, e) * (if (e == current) Tuning.timeStick else 1f)
                TargetRule.SAFE -> -safety(s, e) * (if (e == current) Tuning.timeStick else 1f)
                else -> -focus[e] * (if (e == current) Tuning.timeStick else 1f)
            }
            if (best < 0 || score > bestScore || (score == bestScore && g < bestGap)) { best = e; bestScore = score; bestGap = g }
        }
        return best
    }

    companion object {
        /**
         * Damage it takes to kill a ship now: [hull] + [armorLeft] + (shield up and not [down]) the damage its shield
         * can still take before it overloads (free flux over flux per damage, as [org.starficz.combataitweaks.sim.model.SimDefense.shieldHp]).
         */
        fun effectiveHp(hull: Float, armorLeft: Float, shielded: Boolean, down: Boolean, freeFlux: Float,
                        fluxPerDamage: Float): Float =
            hull + max(0f, armorLeft) + if (shielded && !down) max(0f, freeFlux) / max(0.01f, fluxPerDamage) else 0f
    }
}
