package org.starficz.combataitweaks.sim

// Unit tests for the system AIs' target (vv-systems4, 2026-11-24): vanilla hands every ShipSystemAIScript, the vent
// module and the shield AI BasicShipAI.target, which may be an enemy fighter or drone (BasicShipAI.java:353, 402-433).

import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.vanilla.sysTgt
import org.starficz.combataitweaks.sim.vanilla.sysTgtOf
import org.starficz.combataitweaks.sim.vanilla.systemTarget

private fun tDef(id: String, own: Int, hc: HullClass, r: Float) = SimDefense(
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

/** A vanilla destroyer "D" (owner 1) at the origin, an enemy destroyer "E" 3,000 east, an enemy fighter "W" 800 north. */
private fun targetScene(): VanillaSim {
    val d = ship("D", owner = 1, hull = HullClass.DESTROYER, radius = 50f, maxSpeed = 0f, accel = 0f, decel = 0f)
    val e = ship("E", owner = 0, x = 3000f, hull = HullClass.DESTROYER, radius = 80f, maxSpeed = 0f, accel = 0f, decel = 0f)
    val w = SimShip("W", 0, HullClass.FIGHTER, 15f, 0f, 800f, 0f, 0f, 180f, 0f, 0f, 0f, 0f, 60f, 30f, 1f, 0f,
        0f, 0f, false, null, 600f, 600f, 0f, null, null, "E", 0f, null, 0f, 0f, 0f, sightRadius = 3000f)
    fun vi(bays: List<BayInfo>) = VanillaInfo(personality = "steady", recklessMode = false, weapons = emptyList(), threatRange = 900f,
        projectileSpeed = 800f, automated = false, flags = emptyList(), strength = 10f, bays = bays)
    val bay = BayInfo("FIGHTER", 1, listOf("W"), 10f, 1f, -1f, 0, 6000f, 1000f)
    val snap = Snapshot(
        time = 100f, ships = listOf(d, e, w), params = SimParams(1),
        targetingRadius = emptyMap(), ownTargetRadius = emptyMap(),
        inputs = DamageInputs(listOf(SimShooter("W", 0, 0f, 0f, 1000f, 100f, 1f, 0f, FloatArray(6) { 1f }, emptyList())),
            emptyList(), emptyList(),
            mapOf("D" to tDef("D", 1, HullClass.DESTROYER, 50f), "E" to tDef("E", 0, HullClass.DESTROYER, 80f)), DamageRules()),
        cat = emptySet(), vanilla = mapOf("D" to vi(emptyList()), "E" to vi(listOf(bay))), mapHalfW = 9000f, mapHalfH = 9000f,
    )
    return VanillaSim(snap).also { it.run() }
}

internal fun systemTargetTests() {
    val sim = targetScene()
    val d = sim.agents.first { it.id == "D" }
    val ei = sim.agents.indexOfFirst { it.id == "E" }
    val fk = sim.fighterList.indexOfFirst { it.id == "W" }
    check(fk >= 0, "system target: the scene has its fighter")
    // a ship target: itself
    d.target = ei; d.ftgt = -1
    check(with(sim) { systemTarget(d, d.target, 0f) } == ei, "system target: a ship target is the system AI's")
    check(with(sim) { sysTgtOf(d) }?.agent === sim.agents[ei], "system target: the view of a ship target")
    // a fighter maneuver target: the system AIs get the fighter (BasicShipAI.target), coded -2 - its index
    d.target = -1; d.ftgt = fk
    val code = with(sim) { systemTarget(d, d.target, 0f) }
    check(code == -2 - fk, "system target: a fighter maneuver target is the system AI's") { "got $code" }
    val t = with(sim) { sysTgt(d, code) }
    check(t != null && t.isFighter && t.id == "W" && t.ship.hullClass == HullClass.FIGHTER, "system target: the fighter's view")
    check(with(sim) { sysTgtOf(d) }?.isFighter == true, "system target: sysTgtOf reads the fighter")
    // a dead fighter: none
    sim.fighterList[fk].dead = true
    check(with(sim) { systemTarget(d, d.target, 0f) } == -1, "system target: a dead fighter is no target")
    check(with(sim) { sysTgtOf(d) } == null, "system target: sysTgtOf skips a dead fighter")
    sim.fighterList[fk].dead = false
    // no target at all
    d.ftgt = -1
    check(with(sim) { systemTarget(d, -1, 0f) } == -1 && with(sim) { sysTgtOf(d) } == null, "system target: none")
}
