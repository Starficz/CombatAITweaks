package org.starficz.combataitweaks.sim

// Unit tests for the strafe's back-off direction flags (vv-motion6, 2026-11-24): vanilla's crowd block
// (StrafeTargetManeuverV2.java:418-452, RC7) sets while.new (back away) / öo0000 (press on) when crowded; they steer the
// escape wish (20 deg further back / 30 deg less) and the heading the strafe reports to the jets AI.

import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.vanilla.crowded
import org.starficz.combataitweaks.sim.vanilla.tgtOf

private fun cDef(id: String, own: Int) = SimDefense(
    shipId = id, hullClass = HullClass.DESTROYER, isDrone = false, collisionRadius = 50f, hitRadius = 50f, timeMult = 1f,
    shield = ShieldKind.NONE, shieldArc = 0f, shieldOffset = 0f, shieldOn = false, shieldActiveArc = 0f,
    unfoldTime = 0f, upkeep = 0f, fluxPerDamage = 1f, shieldDamageTakenMult = 1f,
    shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
    flux = 0f, hardFlux = 0f, maxFlux = 5000f, dissipation = 200f, hardFluxDissipationFraction = 0f,
    ventRate = 500f, isVenting = false, overloadLeft = 0f, overloadTimeMod = Bonus.NONE,
    kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
    armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = 6000f, maxHull = 6000f,
    modules = emptyList(), owner = own, system = null,
)

/** "A" (owner 0, destroyer) at the origin facing east, range 800, targeting "T" at ([tx], 0); more enemies at [others]. */
private fun crowdScene(tx: Float, vararg others: Pair<Float, Float>): Pair<VanillaSim, VanillaSim.Agent> {
    val ships = mutableListOf(
        ship("A", owner = 0, hull = HullClass.DESTROYER, radius = 50f),
        ship("T", owner = 1, x = tx, hull = HullClass.DESTROYER, radius = 50f),
    )
    others.forEachIndexed { i, (x, y) -> ships += ship("E$i", owner = 1, x = x, y = y, hull = HullClass.DESTROYER, radius = 50f) }
    val snap = Snapshot(
        time = 100f, ships = ships, params = SimParams(1),
        targetingRadius = emptyMap(), ownTargetRadius = emptyMap(),
        inputs = DamageInputs(emptyList(), emptyList(), emptyList(), ships.associate { it.id to cDef(it.id, it.owner) }, DamageRules()),
        cat = emptySet(), vanilla = emptyMap(), mapHalfW = 9000f, mapHalfH = 9000f,
    )
    val sim = VanillaSim(snap)
    val a = sim.agents.first { it.id == "A" }
    a.target = sim.agents.first { it.id == "T" }.index
    a.range = 800f
    return sim to a
}

private fun crowd(sim: VanillaSim, a: VanillaSim.Agent): Boolean = with(sim) { crowded(a, tgtOf(a)!!) }

internal fun backDirTests() {
    // two enemies ahead: crowded, back away
    crowdScene(1000f, 1100f to 300f).let { (sim, a) ->
        check(crowd(sim, a) && a.backDir && !a.pressDir, "back-off dir: two enemies ahead back the ship away")
    }
    // the target beyond the hold, one enemy behind: crowded, press on
    crowdScene(1500f, -800f to 0f).let { (sim, a) ->
        check(crowd(sim, a) && !a.backDir && a.pressDir, "back-off dir: beyond the hold with one enemy behind it presses on")
    }
    // one ahead, two behind: crowded, neither flag
    crowdScene(1000f, -800f to 100f, -800f to -100f).let { (sim, a) ->
        check(crowd(sim, a) && !a.backDir && !a.pressDir, "back-off dir: one enemy ahead and two behind sets neither")
    }
    // the target alone: not crowded, the flags kept as they were
    crowdScene(1000f).let { (sim, a) ->
        a.backDir = true
        check(!crowd(sim, a) && a.backDir, "back-off dir: not crowded keeps the flags")
    }
}
