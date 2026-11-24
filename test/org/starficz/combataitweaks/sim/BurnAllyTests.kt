package org.starficz.combataitweaks.sim

// Unit tests for the burn drive's allied-crossing veto (vv-systems5, 2026-11-24): vanilla's A.java:745-785 (RC7)
// blocks a burn when an ally of its size or bigger within 1,000 faces across its path (now, 1 s and 2 s ahead).

import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.systems.*
import org.starficz.combataitweaks.sim.vanilla.burnAllyCrossing

private fun bDef(id: String, own: Int, hc: HullClass, r: Float) = SimDefense(
    shipId = id, hullClass = hc, isDrone = false, collisionRadius = r, hitRadius = r, timeMult = 1f,
    shield = ShieldKind.NONE, shieldArc = 0f, shieldOffset = 0f, shieldOn = false, shieldActiveArc = 0f,
    unfoldTime = 0f, upkeep = 0f, fluxPerDamage = 1f, shieldDamageTakenMult = 1f,
    shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
    flux = 0f, hardFlux = 0f, maxFlux = 5000f, dissipation = 200f, hardFluxDissipationFraction = 0f,
    ventRate = 500f, isVenting = false, overloadLeft = 0f, overloadTimeMod = Bonus.NONE,
    kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
    armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = 6000f, maxHull = 6000f,
    modules = emptyList(), owner = own, system = null,
)

/** "D" (owner 1, destroyer) at the origin facing east; an allied ship "A" of [hc] at ([ax], [ay]) facing [af]. */
private fun allyScene(ax: Float, ay: Float, af: Float, hc: HullClass = HullClass.DESTROYER): VanillaSim {
    val d = ship("D", owner = 1, hull = HullClass.DESTROYER, radius = 50f, maxSpeed = 0f, accel = 0f, decel = 0f, turnAccel = 0f, maxTurn = 0f)
    val al = ship("A", owner = 1, x = ax, y = ay, facing = af, hull = hc, radius = 50f, maxSpeed = 0f, accel = 0f, decel = 0f,
        turnAccel = 0f, maxTurn = 0f)
    val snap = Snapshot(
        time = 100f, ships = listOf(d, al), params = SimParams(1),
        targetingRadius = emptyMap(), ownTargetRadius = emptyMap(),
        inputs = DamageInputs(emptyList(), emptyList(), emptyList(),
            mapOf("D" to bDef("D", 1, HullClass.DESTROYER, 50f), "A" to bDef("A", 1, hc, 50f)), DamageRules()),
        cat = emptySet(), vanilla = emptyMap(), mapHalfW = 9000f, mapHalfH = 9000f,
    )
    return VanillaSim(snap)
}

private fun crossing(sim: VanillaSim): Boolean {
    val d = sim.agents.first { it.id == "D" }
    d.body.facing = 0f
    val run = MobilityRun(SystemInfo(0f, 7f, 11f, 0f, 100f, id = "burndrive", inTime = 2f, activeDur = 5f, outTime = 1f,
        cooldownDur = 10f, toggle = true), MobilityKind.BURN, 0f)
    return with(sim) { burnAllyCrossing(d, run) }
}

internal fun burnAllyTests() {
    // an ally up and to the left, facing south across the path 1 s ahead: blocked
    check(crossing(allyScene(300f, 400f, -90f)), "burn ally: an ally facing across the dash path blocks it")
    // the same ally facing away (north): the facings' offsets sum past 180 - gap / 50
    check(!crossing(allyScene(300f, 400f, 90f)), "burn ally: an ally facing away doesn't block")
    // beyond 1,000 edge to edge
    check(!crossing(allyScene(300f, 1400f, -90f)), "burn ally: an ally over 1,000 away doesn't block")
    // a smaller ally (frigate) doesn't count
    check(!crossing(allyScene(300f, 400f, -90f, HullClass.FRIGATE)), "burn ally: a smaller ally doesn't block")
}
