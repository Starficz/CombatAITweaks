package org.starficz.combataitweaks.plan

// Pure: no game API (docs/v3-design.md §7.3, the event margin).

import org.starficz.combataitweaks.sim.model.DT
import org.starficz.combataitweaks.sim.model.Delivery
import org.starficz.combataitweaks.sim.weapons.FireDiscipline
import org.starficz.combataitweaks.sim.model.FireMode
import org.starficz.combataitweaks.sim.model.ShieldKind
import org.starficz.combataitweaks.sim.model.SimDefense
import org.starficz.combataitweaks.sim.model.SimWeapon
import org.starficz.combataitweaks.sim.model.Snapshot
import org.starficz.combataitweaks.sim.VanillaSim
import org.starficz.combataitweaks.sim.shortestRotation
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import org.starficz.combataitweaks.config.JudgeTuning
import org.starficz.combataitweaks.config.Tuning
/**
 * The event margin (docs/v3-design.md §7.3): how close to its flux cap a shielded CAT ship can get before one
 * discrete event, mistimed by up to [Tuning.marginWindow] seconds, overloads it. A single sim times bursts and salvos by timers
 * that restart at each snapshot, so near the cap "overload or not" flips between snapshots 0.1 s apart (n42, seed 6
 * Hammerhead: flux 0.85-0.90 in three sims, safe in two, dead in one, by its own guns' timing). Trouble is therefore
 * reaching maxFlux - M(t), with M(t) in this ship's shield flux (capped at `maxFlux *` [JudgeTuning.marginMaxFrac]):
 * - its own fire for [Tuning.marginWindow] at the rate vanilla allows near the cap: the weapons cheap enough to always fire (their
 *   sustained flux fits in half the net dissipation, cheapest first, as the autofire discipline) plus the largest
 *   single group of same-type flux weapons (the one group the attack module fires by hand above the threshold);
 * - plus the largest single enemy event at t: among active (not overloaded or venting) enemies whose AI targets this ship at t,
 *   whose weapons are not disabled, can reach it within [Tuning.marginWindow] (range + its radius + what they close at top speed),
 *   and (unless `noAim`) whose firing arc can bear within [Tuning.marginWindow] of turning: one enemy's steady weapon flux for
 *   [Tuning.marginWindow] plus the largest single missile group's surprise burst excess, faded linearly over
 *   [JudgeTuning.marginMissileFade] s past [Tuning.marginWindow] based on launcher time-to-impact. The largest enemy and largest
 *   missile group, not the sum: one volley landing at the wrong moment, not everyone at once.
 *
 * Built once per snapshot; [margin] is read per step.
 */
class Margin(private val snap: Snapshot) {
    companion object {
        /** Steps between margin refreshes (0.25 s): enemies move little in between. */
        const val EVERY = 5
    }

    private val inputs = snap.fullInputs()
    private val ships = snap.ships.associateBy { it.id }
    private val ownFlux = HashMap<String, Float>()

    /**
     * This ship's own fire for [Tuning.marginWindow] near the cap: the always-fire weapons (cheapest first within half the net
     * dissipation) plus the largest group of the remaining same-type flux weapons (the attack module's manual group).
     */
    fun ownEvent(id: String): Float = ownFlux.getOrPut(id) {
        val sh = inputs.shooterById[id] ?: return@getOrPut 0f
        val upkeep = inputs.defenses[id]?.upkeep ?: 0f
        var budget = max(0f, sh.dissipation - upkeep) * 0.5f
        val costs = sh.weapons.filter { it.fluxCost > 0f && it.missile == null }.map { it to FireDiscipline.perSecond(it) }
            .sortedBy { it.second }
        var always = 0f
        val rest = ArrayList<Pair<SimWeapon, Float>>()
        for ((w, c) in costs) if (c <= budget) { always += c; budget -= c } else rest += w to c
        val group = rest.groupBy { (w, _) -> "${w.mode}/${w.kind}/${w.damage}/${w.range}" }.values
            .maxOfOrNull { g -> g.sumOf { it.second.toDouble() }.toFloat() } ?: 0f
        (always + group) * Tuning.marginWindow
    }

    /** Shield flux per point of [w]'s damage on [def]. */
    private fun shieldFluxPer(w: SimWeapon, def: SimDefense): Float {
        val delivery = when {
            w.missile != null || w.mode == FireMode.GUIDED_MISSILE -> Delivery.MISSILE
            w.mode == FireMode.BEAM || w.mode == FireMode.BURST_BEAM -> Delivery.BEAM
            else -> Delivery.PROJECTILE
        }
        return def.shieldKindMult[w.kind.ordinal] * def.shieldDeliveryMult[delivery.ordinal] *
            inputs.rules.shieldMult[w.kind.ordinal] * def.shieldDamageTakenMult * def.fluxPerDamage
    }

    private fun enemyDown(e: VanillaSim.Result, t: Float): Boolean {
        val ed = e.defense
        val eo = e.outcome
        if (ed != null && ed.overloadLeft > t) return true
        if (eo != null && eo.overloadStart >= 0f && t >= eo.overloadStart && t < eo.overloadStart + eo.overloadDuration) return true
        if (ed != null && ed.isVenting && (eo == null || eo.initVentEnd < 0f || t < eo.initVentEnd)) return true
        if (eo != null && eo.ventStart >= 0f && t >= eo.ventStart && (eo.ventEnd < 0f || t < eo.ventEnd)) return true
        return false
    }

    /**
     * M at step [i] of [r] for CAT ship [id] (flux units, capped at `maxFlux *` [JudgeTuning.marginMaxFrac]), or 0 for
     * a shieldless ship: [ownEvent] + the largest single enemy event that can reach it.
     */
    fun margin(id: String, r: Map<String, VanillaSim.Result>, i: Int): Float {
        val me = r[id] ?: return 0f
        val def = me.defense ?: return 0f
        if (def.shield == ShieldKind.NONE) return 0f
        val ship = ships[id] ?: return 0f
        val x = me.timeline.x[i]; val y = me.timeline.y[i]
        val t = (i + 1) * DT
        val win = Tuning.marginWindow
        val fade = JudgeTuning.marginMissileFade
        var worst = 0f
        for ((eid, e) in r) {
            if (e.owner == me.owner || e.owner !in 0..1) continue
            val es = ships[eid] ?: continue
            if (es.isFighter) continue
            val eo = e.outcome
            val ed = e.defense
            if (eo != null && ed != null && eo.hullLost[min(i, eo.steps - 1)] >= ed.hull - 1f) continue
            // only enemies going after this ship (their AI's target at this step) and able to fire
            if (e.targets?.getOrNull(i) != id) continue
            if (enemyDown(e, t)) continue
            val sh = inputs.shooterById[eid] ?: continue
            val ex = e.timeline.x[i]; val ey = e.timeline.y[i]
            val dx = ex - x; val dy = ey - y
            val d = kotlin.math.sqrt(dx * dx + dy * dy)
            val bearing = Math.toDegrees(atan2((y - ey).toDouble(), (x - ex).toDouble())).toFloat()
            val eFacing = e.timeline.facing[i]
            val closing = es.maxSpeed * win
            val turnMargin = es.maxTurnRate * win
            val edgeGap = max(0f, d - ship.collisionRadius - es.collisionRadius)
            val sizeMult = sh.damageVsSize.getOrElse(ship.hullClass.ordinal) { 1f }
            var steady = 0f
            var maxBurst = 0f
            var grpBurst: FloatArray? = null
            for (w in sh.weapons) {
                if (w.disabledFor > t) continue
                if (d > w.range + ship.collisionRadius + closing) continue
                if (!w.noAim && abs(shortestRotation(eFacing + w.slotAngle, bearing)) > w.arc * 0.5f + turnMargin) continue
                val per = shieldFluxPer(w, def) * sizeMult
                val mi = w.missile
                if (mi != null) {
                    if (w.ammo <= 0) continue
                    val sust = w.sustainedDps * win * per
                    steady += sust
                    val mSpeed = max(1f, max(mi.maxSpeed, mi.launchSpeed))
                    val dem = mi.dem
                    val tti = if (dem != null) max(0f, edgeGap - dem.triggerDistance) / mSpeed + dem.targetingTime else edgeGap / mSpeed
                    val wBurst = when {
                        tti <= win -> 1f
                        fade <= 0f -> 0f
                        else -> ((win + fade - tti) / fade).coerceIn(0f, 1f)
                    }
                    if (wBurst > 0f) {
                        val burst = w.damage * min(w.ammo, max(1, w.burstSize)) * per
                        val excess = wBurst * max(0f, burst - sust)
                        if (excess > 0f) {
                            val arr = grpBurst ?: FloatArray(16).also { grpBurst = it }
                            val g = if (w.group in 0..14) w.group else 15
                            arr[g] += excess
                            if (arr[g] > maxBurst) maxBurst = arr[g]
                        }
                    }
                } else {
                    steady += w.sustainedDps * win * per
                }
            }
            worst = max(worst, steady + maxBurst)
        }
        return min(ownEvent(id) + worst, me.maxFlux * JudgeTuning.marginMaxFrac)
    }

    /** The first time (s) [id]'s flux reaches its cap minus the margin, from [from] until [end]; -1: never. */
    fun troubleTime(id: String, r: Map<String, VanillaSim.Result>, end: Float, from: Float = 0f): Float {
        val me = r[id] ?: return -1f
        val o = me.outcome ?: return -1f
        val cap = me.maxFlux
        var m = 0f
        val first = (from / DT).toInt().coerceIn(0, o.steps)
        for (i in first until o.steps) {
            val t = (i + 1) * DT
            if (t >= end) break
            if (i == first || i % EVERY == 0) m = margin(id, r, i)
            if (o.flux[i] >= cap - m) return t
        }
        return -1f
    }
}
