package org.starficz.combataitweaks.sim

// v4's rollout continuation inside the sim (docs/v4-design.md §6.1; plan2.RolloutPolicy): the state a CAT ship's
// decision reads at a decision point, filled from the sim's agents. Additive: runs only for a CatPolicy with intents.

import kotlin.math.hypot
import kotlin.math.max
import org.starficz.combataitweaks.plan.RETARGET_STEPS
import org.starficz.combataitweaks.plan.ROLLOUT_CANDS
import org.starficz.combataitweaks.plan.RolloutState
import org.starficz.combataitweaks.sim.model.DT
import org.starficz.combataitweaks.sim.model.ShieldKind

/** Rollout decision points of raw kept per ship: the raw window is (ROLL_HIST - 1) decision intervals (1.5 s). */
internal const val ROLL_HIST = 4

/** Sustained dps of every agent's non-PD weapons (constant over a run). */
internal fun VanillaSim.agentDps(): FloatArray = FloatArray(agents.size) { k ->
    agents[k].shooter?.weapons?.filter { !it.pd }?.sumOf { it.sustainedDps.toDouble() }?.toFloat() ?: 0f
}

/** Edge gap from [a]'s centre to [e]'s edge. */
private fun VanillaSim.gapTo(a: VanillaSim.Agent, e: VanillaSim.Agent): Float =
    hypot(e.body.x - a.body.x, e.body.y - a.body.y) - e.ship.collisionRadius

/**
 * Fills [s] for CAT ship [a] at [time]: its own state, the raw landing on it over the last 1.5 s
 * ([rawAt]: its cumulative raw at the window's start, sim time [rawFrom]; before t = 0 the snapshot's recent damage
 * a second), the threat on it and the support on its [target], and up to [ROLLOUT_CANDS] target candidates (its
 * target first, then the nearest live enemy ships).
 */
internal fun VanillaSim.fillRollout(a: VanillaSim.Agent, time: Float, target: Int, stance: Int, since: Float,
                                    rawAt: Float, rawFrom: Float, dps: FloatArray, s: RolloutState) {
    val d = a.def
    val st = a.stepper
    s.time = time
    s.flux = a.flux(); s.hardFlux = a.hard()
    val maxHull = max(1f, d?.maxHull ?: 1f)
    s.hull = (st?.hull ?: d?.hull ?: maxHull) / maxHull
    val rating = d?.armor?.rating ?: 0f
    s.armor = if (rating > 0f) max(0f, 1f - (st?.armorLostMax ?: 0f) / rating) else 1f
    s.overloaded = a.overloadLeft() > 0f; s.venting = a.venting()
    s.shield = d != null && d.shield != ShieldKind.NONE; s.canVent = d?.canVent == true
    val w = (ROLL_HIST - 1) * RETARGET_STEPS * DT
    val before = max(0f, w - (time - rawFrom))
    s.inRate = ((a.rawAllSum - rawAt) + before * max(0f, d?.recentDamage ?: 0f) / 10f) / w / maxHull
    val own = dps[a.index] + 1f
    var threat = 0f; var support = 0f
    for (e in agents) {
        if (!alive(e) || e === a) continue
        if (e.owner != a.owner && e.owner in 0..1) {
            if (gapTo(e, a) - e.ship.collisionRadius <= e.ship.gunReach) threat += dps[e.index]
        } else if (e.owner == a.owner && target >= 0 && gapTo(e, agents[target]) - e.ship.collisionRadius <= e.ship.gunReach) support += dps[e.index]
    }
    s.threat = threat / own; s.support = support / own
    s.hasTarget = target >= 0 && alive(agents[target])
    if (s.hasTarget) {
        val t = agents[target]
        s.gap = (gapTo(a, t) - a.ship.collisionRadius) / max(100f, a.ship.gunReach)
        val dx = t.body.x - a.body.x; val dy = t.body.y - a.body.y
        val dist = max(1f, hypot(dx, dy))
        s.closing = -((t.body.vx - a.body.vx) * dx + (t.body.vy - a.body.vy) * dy) / dist / max(50f, a.lim.maxSpeed)
        s.tgtFlux = t.flux(); s.tgtHull = (t.stepper?.hull ?: t.def?.hull ?: 1f) / max(1f, t.def?.maxHull ?: 1f); s.tgtDown = t.down()
    } else { s.gap = 0f; s.closing = 0f; s.tgtFlux = 0f; s.tgtHull = 1f; s.tgtDown = false }
    s.sysReady = a.mob?.let { it.ready() && !it.on } ?: false
    s.stance = stance; s.since = since
    fillCands(a, target, dps, s)
}

/** [s]'s target candidates: [target] first, then the nearest live enemy ships, [ROLLOUT_CANDS] at most. */
private fun VanillaSim.fillCands(a: VanillaSim.Agent, target: Int, dps: FloatArray, s: RolloutState) {
    s.nCands = 0
    val pick = IntArray(ROLLOUT_CANDS) { -1 }
    var n = 0
    if (target >= 0 && alive(agents[target])) pick[n++] = target
    // the nearest others by insertion (ROLLOUT_CANDS is small)
    val gaps = FloatArray(ROLLOUT_CANDS) { Float.MAX_VALUE }
    var nearest = -1; var nearG = Float.MAX_VALUE
    for (e in agents) {
        if (!alive(e) || e.owner == a.owner || e.owner !in 0..1) continue
        val g = gapTo(a, e)
        if (g < nearG) { nearG = g; nearest = e.index }
        if (e.index == target) continue
        var j = n
        while (j < ROLLOUT_CANDS && pick[j] >= 0 && gaps[j] <= g) j++
        if (j >= ROLLOUT_CANDS) continue
        for (m in ROLLOUT_CANDS - 1 downTo j + 1) { pick[m] = pick[m - 1]; gaps[m] = gaps[m - 1] }
        pick[j] = e.index; gaps[j] = g
    }
    val reach = max(100f, a.ship.gunReach)
    val own = dps[a.index] + 1f
    for (c in pick) {
        if (c < 0) break
        val e = agents[c]
        val k = s.nCands++
        s.cIdx[k] = c; s.cGap[k] = (gapTo(a, e) - a.ship.collisionRadius) / reach; s.cFlux[k] = e.flux()
        s.cHull[k] = (e.stepper?.hull ?: e.def?.hull ?: 1f) / max(1f, e.def?.maxHull ?: 1f); s.cDown[k] = e.down()
        s.cCur[k] = c == target; s.cNear[k] = c == nearest
        var danger = 0f
        for (o in agents) if (o !== e && alive(o) && o.owner == e.owner && gapTo(o, e) - o.ship.collisionRadius <= o.ship.gunReach + reach) danger += dps[o.index]
        s.cDanger[k] = danger / own
    }
}
