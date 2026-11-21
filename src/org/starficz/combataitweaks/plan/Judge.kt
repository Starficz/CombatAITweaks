package org.starficz.combataitweaks.plan

// Pure: no game API (docs/v3-design.md §5, §7.3).

import org.starficz.combataitweaks.sim.model.DT
import org.starficz.combataitweaks.sim.model.NEVER
import org.starficz.combataitweaks.sim.model.ShieldKind
import org.starficz.combataitweaks.sim.model.SimShip
import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.sim.VanillaSim
import kotlin.math.max
import kotlin.math.min
import org.starficz.combataitweaks.sim.*
/** Reads one sim run for the planner: each CAT ship's trouble, and where its next sim vent can go. */
object Judge {

    /**
     * When [id] gets into trouble in [r] (seconds from the snapshot; -1: none), counting only until its sim vent
     * starts (after that it's known safe for the near term, docs/v3-design.md §7.3).
     * - shielded: 0 when already overloaded; else its first overload, or (with [margin]) the first time its flux comes within one discrete event of
     *   the cap ([Margin]), whichever is first;
     * - shieldless: the first time the raw damage that landed on it exceeds the raw damage it landed on enemy ships
     *   (shields included: pressure counts) x [tradeRatio] + [tradeSlack] x its worth. Every delivery, beams too.
     *   (n37: crediting only enemy armor/hull lost gave ships firing into shields no credit, so they turned back at
     *   once and flipped ~25 times a ship-minute.)
     */
    fun trouble(id: String, r: Map<String, VanillaSim.Result>, tradeRatio: Float, tradeSlack: Float,
                margin: Margin? = null): Float = withDeath(id, r, troubleCore(id, r, tradeRatio, tradeSlack, margin))

    /**
     * [trouble] or [ventTrouble] with a death in the sim counted as trouble too: the earlier
     * of [t] (-1: none) and the ship's death within the horizon. Before 2026-11-19 only an overload, the flux margin
     * or the shieldless trade rule counted, so a retreat try in which the ship died without overloading validated as
     * safe: 74 % of the clean search sims behind flown-branch death-sized scores had no trouble (agents/cluster t1b).
     * The final unsaveable check re-runs this on the plan's own sim, so a death seen only in search sims (other ships
     * off their published plan) doesn't pin a ship to "can't be saved".
     */
    private fun withDeath(id: String, r: Map<String, VanillaSim.Result>, t: Float): Float {
        val d = deathTime(id, r)
        return when { d < 0f -> t; t < 0f -> d; else -> min(t, d) }
    }

    /** Seconds from the snapshot at which [id] dies in [r] (hull gone, as [ownCost] reads it); -1: alive throughout. */
    fun deathTime(id: String, r: Map<String, VanillaSim.Result>): Float {
        val me = r[id] ?: return -1f
        val o = me.outcome ?: return -1f
        val def = me.defense ?: return -1f
        val dead = def.hull - 1f
        for (i in 0 until o.steps) if (o.hullLost[i] >= dead) return (i + 1) * DT
        return -1f
    }

    private fun troubleCore(id: String, r: Map<String, VanillaSim.Result>, tradeRatio: Float, tradeSlack: Float,
                            margin: Margin? = null): Float {
        val me = r[id] ?: return -1f
        val o = me.outcome ?: return -1f
        val def = me.defense ?: return -1f
        val steps = o.steps
        val end = if (o.ventStart >= 0f && ventSafe(id, r, Tuning.ventArmor, 1f)) o.ventStart else steps * DT
        val vf = if (def.isVenting) {
            val ventUntil = if (o.initVentEnd >= 0f) o.initVentEnd + def.unfoldTime else steps * DT
            ventFire(me, o, 0f, min(ventUntil, end))
        } else -1f
        val main = if (def.shield != ShieldKind.NONE) {
            // already overloaded at the snapshot: in trouble now (the sim only records new overloads; n43 seed 5
            // Eagle read trouble-free while overloaded and advanced). Every try fails, so the ship retreats until the
            // overload ends and a later snapshot re-tests it.
            if (def.overloadLeft > 0f) 0f
            else {
                val ovl = if (o.overloadStart >= 0f && o.overloadStart < end) o.overloadStart else -1f
                // the event margin: within one mistimed volley of the cap counts as trouble ([Margin])
                val near = margin?.troubleTime(id, r, end) ?: -1f
                when { ovl < 0f -> near; near < 0f -> ovl; else -> min(ovl, near) }
            }
        } else tradeTrouble(me, def.worth, steps, end, tradeRatio, tradeSlack)
        return when { vf < 0f -> main; main < 0f -> vf; else -> min(vf, main) }
    }

    /**
     * The vent-now branch's trouble ([Search]): [id] vented at t = 0 in [r], judged on what follows the vent (plus
     * any incoming fire landing while venting or unfolding its shield afterward).
     * - shielded: incoming fire during `[ventStart, ventEnd + unfoldTime]`, else its first overload or (with [margin])
     *   first margin event from the vent's end plus the shield's raise time to the horizon's end. A vent that never
     *   started (a system held it) is judged as [trouble].
     * - shieldless: incoming fire during the vent, or the trade rule over the whole horizon (the vent costs it its fire).
     */
    fun ventTrouble(id: String, r: Map<String, VanillaSim.Result>, tradeRatio: Float, tradeSlack: Float,
                    margin: Margin? = null): Float = withDeath(id, r, ventTroubleCore(id, r, tradeRatio, tradeSlack, margin))

    private fun ventTroubleCore(id: String, r: Map<String, VanillaSim.Result>, tradeRatio: Float, tradeSlack: Float,
                                margin: Margin? = null): Float {
        val me = r[id] ?: return -1f
        val o = me.outcome ?: return -1f
        val def = me.defense ?: return -1f
        val horizon = o.steps * DT
        if (o.ventStart < 0f) {
            return if (def.shield == ShieldKind.NONE) tradeTrouble(me, def.worth, o.steps, horizon, tradeRatio, tradeSlack)
            else trouble(id, r, tradeRatio, tradeSlack, margin)
        }
        val ventUntil = if (o.ventEnd >= 0f) o.ventEnd + def.unfoldTime else horizon
        val vf = ventFire(me, o, o.ventStart, ventUntil)
        val main = if (def.shield == ShieldKind.NONE) {
            tradeTrouble(me, def.worth, o.steps, horizon, tradeRatio, tradeSlack)
        } else if (o.ventEnd < 0f || ventUntil >= horizon) {
            -1f
        } else {
            val ovl = if (o.overloadStart >= ventUntil) o.overloadStart else -1f
            val near = margin?.troubleTime(id, r, horizon, ventUntil) ?: -1f
            when { ovl < 0f -> near; near < 0f -> ovl; else -> min(ovl, near) }
        }
        return when { vf < 0f -> main; main < 0f -> vf; else -> min(vf, main) }
    }

    /** First step time in `[from, to]` where incoming raw damage ([VanillaSim.Result.rawAll]) lands; -1 if none. */
    private fun ventFire(me: VanillaSim.Result, o: org.starficz.combataitweaks.sim.damage.DefenseOutcome,
                         from: Float, to: Float): Float {
        val raw = me.rawAll ?: return -1f
        if (raw.isEmpty()) return -1f
        val i0 = max(0, (from / DT).toInt())
        val before = if (i0 > 0) raw[min(i0 - 1, raw.size - 1)] else 0f
        val limit = min(o.steps * DT, to)
        for (i in i0 until min(o.steps, raw.size)) {
            val t = (i + 1) * DT
            if (t > limit) break
            if (raw[i] > before) return t
        }
        return -1f
    }

    /**
     * Shieldless trouble: the first time before [end] the raw damage that landed on [me] exceeds what it landed on
     * enemy ships x [tradeRatio] + [tradeSlack] x [worth]; -1: none.
     */
    private fun tradeTrouble(me: VanillaSim.Result, worth: Float, steps: Int, end: Float, tradeRatio: Float,
                             tradeSlack: Float): Float {
        val taken = me.rawAll ?: return -1f
        val dealtPerStep = me.dealtAll
        val slack = tradeSlack * worth
        var dealt = 0f
        for (i in 0 until min(steps, taken.size)) {
            val t = (i + 1) * DT
            if (t >= end) break
            if (dealtPerStep != null) dealt += dealtPerStep[i]
            if (taken[i] > tradeRatio * dealt + slack) return t
        }
        return -1f
    }

    /**
     * What [id] has dealt by each step: its share (by raw damage landed) of each enemy's armor and hull lost, plus
     * that enemy's whole worth once it dies.
     */
    fun dealt(id: String, r: Map<String, VanillaSim.Result>, steps: Int): FloatArray {
        val out = FloatArray(steps)
        val owner = r[id]?.owner ?: return out
        for (e in r.values) {
            if (e.owner == owner) continue
            val o = e.outcome ?: continue
            val d = e.defense ?: continue
            val total = e.rawBy.values.sum()
            val mine = e.rawBy[id] ?: 0f
            if (total <= 0f || mine <= 0f) continue
            val c = mine / total
            val dead = d.hull - 1f
            for (i in 0 until min(steps, o.steps)) {
                out[i] += c * (o.armorLost[i] + o.hullLost[i] + if (o.hullLost[i] >= dead) d.worth else 0f)
            }
        }
        return out
    }

    /**
     * The first time at or after [from] (seconds from the run's snapshot) where [id] could vent with no incoming fire
     * in [r]: raw damage over [t, t + vent length + raise time] at most [Tuning.quietRaw], and, while any of its weapons is in
     * range of an enemy ship, a vent longer than [Tuning.minVentInRange]. [NEVER] when there is none within the run.
     * [ships] gives weapon reach and radii.
     */
    fun ventGap(id: String, r: Map<String, VanillaSim.Result>, ships: Map<String, SimShip>, from: Float): Float {
        val me = r[id] ?: return NEVER
        val o = me.outcome ?: return NEVER
        val def = me.defense ?: return NEVER
        // every delivery: beams count as incoming fire too
        val raw = me.rawAll ?: return NEVER
        val ship = ships[id] ?: return NEVER
        val steps = o.steps
        val first = max(0, (from / DT).toInt())
        val rate = max(1f, def.ventRate)
        var sawFlux = false
        for (i in first until steps) {
            val t = i * DT
            val inInit = def.isVenting && (o.initVentEnd < 0f || t < o.initVentEnd)
            val inSched = o.ventStart >= 0f && t > o.ventStart && (o.ventEnd < 0f || t < o.ventEnd)
            if (inInit || inSched) continue
            val flux = o.flux[i]
            if (flux < Tuning.noFlux * def.maxFlux) {
                if (sawFlux) return t
                continue
            }
            sawFlux = true
            val length = flux / rate
            if (tooShort(length) && inRange(me, ship, r, ships, i)) continue
            if (quiet(windowRaw(raw, i, length + def.unfoldTime))) return t
        }
        return NEVER
    }

    /**
     * Raw landing in a vent window of [window] s (the vent's length + the shield's raise time) starting at step [i] of
     * the cumulative per-step [raw] (as [VanillaSim.Result.rawAll]): step [i] through the step after its end, clipped
     * to the run's last step.
     */
    fun windowRaw(raw: FloatArray, i: Int, window: Float): Float {
        val endStep = min(raw.size - 1, i + (window / DT).toInt() + 1)
        val before = if (i > 0) raw[i - 1] else 0f
        return raw[endStep] - before
    }

    /** The vent test's quiet window ([ventGap]): at most [Tuning.quietRaw] raw lands in it (stray hits). */
    fun quiet(windowRaw: Float): Boolean = windowRaw <= Tuning.quietRaw

    /** A vent this short ([Tuning.minVentInRange]) isn't taken while any weapon of the ship reaches an enemy ship ([ventGap]). */
    fun tooShort(length: Float): Boolean = length <= Tuning.minVentInRange

    /**
     * Armor + hull [id] has lost by the end of the horizon in [r] (the greedy vent's measure, [Search]): hull lost plus the worst
     * regional armor drop (armor-rating units, as [ventSafe] reads it). Not simmed: infinite.
     */
    fun lostAtEnd(id: String, r: Map<String, VanillaSim.Result>): Float {
        val o = r[id]?.outcome ?: return Float.MAX_VALUE
        return o.armorLost[o.steps - 1] + o.hullLost[o.steps - 1]
    }

    /** What [id] has dealt by the horizon's end in [r] ([dealt]'s last step); 0 when not simmed. */
    fun dealtAtEnd(id: String, r: Map<String, VanillaSim.Result>): Float {
        val steps = r[id]?.outcome?.steps ?: return 0f
        return if (steps <= 0) 0f else dealt(id, r, steps)[steps - 1]
    }

    /**
     * The cost of losing [lost] hull from [hull] of [maxHull] (docs/v3-design.md §14 "Net value and target rules"): each
     * point at [cost] x (1 + [ramp] x the hull level missing at that point), integrated, so the last of a ship's hull
     * costs (1 + ramp) x the first: hull is a buffer, and a buffer running out is worth more.
     */
    fun hullCost(lost: Float, hull: Float, maxHull: Float, cost: Float, ramp: Float): Float {
        val m = max(1f, maxHull)
        val l = lost.coerceIn(0f, max(0f, hull))
        val miss0 = 1f - hull / m
        val miss1 = 1f - (hull - l) / m
        return cost * (l + ramp * m * (miss1 * miss1 - miss0 * miss0) / 2f)
    }

    /**
     * [id]'s own cost in [r] by the horizon's end (docs/v3-design.md §14 "Net value and target rules"): [armorCost] x
     * armor lost (worst region, armor-rating units, as [lostAtEnd]) + [hullCost] (rising by [hullRamp]) x hull lost +
     * [deathCost] x its worth when it dies within the horizon, + the part of an overload past the horizon's end
     * ([overloadCost]; [overload] false leaves it out: tests). Not simmed: infinite.
     */
    fun ownCost(id: String, r: Map<String, VanillaSim.Result>, armorCost: Float = Tuning.armorCost,
                hullCost: Float = Tuning.hullCost, hullRamp: Float = Tuning.hullRamp,
                deathCost: Float = Tuning.deathCost,
                overload: Boolean = true): Float {
        val me = r[id] ?: return Float.POSITIVE_INFINITY
        val o = me.outcome ?: return Float.POSITIVE_INFINITY
        val d = me.defense ?: return Float.POSITIVE_INFINITY
        val end = o.steps - 1
        val hl = o.hullLost[end]
        val dead = hl >= d.hull - 1f
        return armorCost * o.armorLost[end] + hullCost(hl, d.hull, d.maxHull, hullCost, hullRamp) +
            (if (dead) deathCost * d.worth else 0f) +
            if (overload && !dead) overloadCost(id, r, armorCost, hullCost, hullRamp) else 0f
    }

    /**
     * The cost of the part of [id]'s first overload in [r] past the horizon's end (docs/v3-design.md §14 "Overloads in
     * the net score"): the sim sees an overload's first seconds (the shield down, the guns silent), not the rest, so
     * before this holding into an overload scored as cheap as not overloading (n64's 44 CAT overloads, 7 s on average, up
     * to 15, agents/ovl64; at the planner's decisions 2-8 s ahead only 45 % of the overloaded seconds were inside
     * the 10 s horizon, n63 + n64, agents/ovlfix calib2.py). For the tail's seconds T (overload start + duration - the
     * horizon; 0 when it ends inside):
     * - exposure: T x [exposure] x the raw damage a second landing on it in the [Tuning.overloadLookback] s before the
     *   overload (all deliveries), [hullShare] of it hull at [hullCost] (rising by [hullRamp], from the hull left at the
     *   horizon's end) and the rest armor at [armorCost];
     * - lost fire: T x [fire] x what it dealt a second over the horizon's seconds it wasn't overloaded.
     * No death cost for the tail: the estimate is one number a second (real tails ranged 0-5,100 where it said ~1,000),
     * and a death penalty on it would make one noisy forecast dominate the score (hull runs out at most).
     * The overload's seconds inside the horizon aren't charged: the sim already took their hits and their silent guns.
     * 0 when it doesn't overload, or the overload ends inside the horizon.
     */
    fun overloadCost(id: String, r: Map<String, VanillaSim.Result>, armorCost: Float = Tuning.armorCost,
                     hullCost: Float = Tuning.hullCost, hullRamp: Float = Tuning.hullRamp,
                     exposure: Float = Tuning.overloadExposure, hullShare: Float = Tuning.overloadHullShare,
                     fire: Float = Tuning.overloadFire): Float {
        val tail = overloadTail(id, r)
        if (tail <= 0f) return 0f
        val me = r[id]!!; val o = me.outcome!!; val d = me.defense!!
        val horizon = o.steps * DT
        val lost = tail * exposure * rawRateBefore(me, o.overloadStart)
        val share = hullShare.coerceIn(0f, 1f)
        val hullLeft = max(0f, d.hull - o.hullLost[o.steps - 1])
        val cost = armorCost * lost * (1f - share) + hullCost(lost * share, hullLeft, d.maxHull, hullCost, hullRamp)
        val inside = min(horizon, o.overloadStart + o.overloadDuration) - o.overloadStart
        val active = horizon - inside
        val dealtRate = if (fire > 0f && active >= 1f) dealtAtEnd(id, r) / active else 0f
        return cost + fire * tail * max(0f, dealtRate)
    }

    /** Seconds of [id]'s first overload in [r] past the horizon's end (0: none, or it ends inside). */
    fun overloadTail(id: String, r: Map<String, VanillaSim.Result>): Float {
        val o = r[id]?.outcome ?: return 0f
        if (r[id]?.defense == null || o.overloadStart < 0f) return 0f
        return max(0f, o.overloadStart + o.overloadDuration - o.steps * DT)
    }

    /**
     * Raw damage a second (all deliveries) landing on [me] over the [Tuning.overloadLookback] s before [at] (seconds from the
     * snapshot); with under [Tuning.overloadMinLookback] s of run before it, over the first [Tuning.overloadMinLookback] s.
     */
    private fun rawRateBefore(me: VanillaSim.Result, at: Float): Float {
        val raw = me.rawAll ?: return 0f
        if (raw.isEmpty()) return 0f
        val to = max(at, Tuning.overloadMinLookback)
        val from = max(0f, to - Tuning.overloadLookback)
        val i1 = ((to / DT).toInt() - 1).coerceIn(0, raw.size - 1)
        val i0 = (from / DT).toInt() - 1
        val r0 = if (i0 >= 0) raw[min(i0, raw.size - 1)] else 0f
        return max(0f, raw[i1] - r0) / max(DT, to - from)
    }

    /**
     * [id]'s net value in [r] (docs/v3-design.md §14): what it dealt by the horizon's end ([dealt]) less its own cost
     * ([ownCost]). Higher is better; not simmed: -infinity.
     */
    fun net(id: String, r: Map<String, VanillaSim.Result>): Float = dealtAtEnd(id, r) - ownCost(id, r)

    /**
     * [id]'s flux trade in [r] (docs/v3-design.md §14 "Flux trade tie-break"): the flux its hits put on enemy shields
     * over the horizon ([VanillaSim.Result.shieldFluxDealt]) less its own flux gained (flux at the horizon's end less
     * at the snapshot, at least 0: shedding flux by a vent or dissipation earns nothing; the user, 2026-11-20, after
     * counting it doubled the vents and bleeds that won ties with holding). Higher is better: the
     * secondary metric that breaks near-ties in net value ([fluxTie]). 0 when not simmed.
     */
    fun fluxTrade(id: String, r: Map<String, VanillaSim.Result>): Float {
        val me = r[id] ?: return 0f
        val o = me.outcome ?: return 0f
        val d = me.defense ?: return 0f
        if (o.steps <= 0) return 0f
        return me.shieldFluxDealt - maxOf(0f, o.flux[o.steps - 1] - d.flux)
    }

    /** The size of [id]'s numbers in [r], dealt + own cost: the base of the net score's noise margins ([netMargin]). */
    fun netScale(id: String, r: Map<String, VanillaSim.Result>): Float {
        val c = ownCost(id, r)
        return dealtAtEnd(id, r) + if (c.isFinite()) c else 0f
    }

    /**
     * The real vent's test (docs/v3-design.md §7.2): [id] vented at t = 0 in [r]; safe when it lost at most
     * [armorShare] of its armor rating and [hullLost] hull from the vent's start until it ended plus the shield's
     * raise time. False when it didn't vent.
     */
    fun ventSafe(id: String, r: Map<String, VanillaSim.Result>, armorShare: Float, hullLost: Float): Boolean {
        val me = r[id] ?: return false
        val o = me.outcome ?: return false
        val def = me.defense ?: return false
        if (o.ventStart < 0f) return false
        val end = (if (o.ventEnd >= 0f) o.ventEnd else o.steps * DT) + def.unfoldTime
        val from = o.at(o.ventStart)
        val to = o.at(min(end, o.steps * DT))
        val hullBefore = if (from > 0) o.hullLost[from - 1] else 0f
        val armorBefore = if (from > 0) o.armorLost[from - 1] else 0f
        val armorLimit = armorShare * (def.armor?.rating ?: 0f)
        return o.hullLost[to] - hullBefore <= hullLost && o.armorLost[to] - armorBefore <= armorLimit
    }

    /** Whether any of the ship's weapons reaches a live enemy ship at step [i]. */
    private fun inRange(me: VanillaSim.Result, ship: SimShip, r: Map<String, VanillaSim.Result>,
                        ships: Map<String, SimShip>, i: Int): Boolean {
        val x = me.timeline.x[i]; val y = me.timeline.y[i]
        for ((eid, e) in r) {
            if (e.owner == me.owner || e.owner !in 0..1) continue
            val es = ships[eid] ?: continue
            if (es.isFighter) continue
            val eo = e.outcome
            if (eo != null && e.defense != null && eo.hullLost[min(i, eo.steps - 1)] >= e.defense.hull - 1f) continue
            val reach = ship.weaponReach + es.collisionRadius
            val dx = e.timeline.x[i] - x; val dy = e.timeline.y[i] - y
            if (dx * dx + dy * dy <= reach * reach) return true
        }
        return false
    }
}
