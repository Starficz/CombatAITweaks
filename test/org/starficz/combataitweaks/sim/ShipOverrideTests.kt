package org.starficz.combataitweaks.sim

// Unit tests for the learned controller's seam in the sim (ShipOverride.kt, docs/v4-design.md §8.1): the movement
// channel's thrust relative to the bearing to the target, hold, the shield channel, and LEAVE changing nothing.

import org.starficz.combataitweaks.sim.model.*

private fun oDef(id: String, own: Int) = SimDefense(
    shipId = id, hullClass = HullClass.DESTROYER, isDrone = false, collisionRadius = 50f, hitRadius = 50f, timeMult = 1f,
    shield = ShieldKind.OMNI, shieldArc = 180f, shieldOffset = 0f, shieldOn = false, shieldActiveArc = 0f,
    unfoldTime = 0.5f, upkeep = 0f, fluxPerDamage = 1f, shieldDamageTakenMult = 1f,
    shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
    flux = 0f, hardFlux = 0f, maxFlux = 5000f, dissipation = 200f, hardFluxDissipationFraction = 0f,
    ventRate = 500f, isVenting = false, overloadLeft = 0f, overloadTimeMod = Bonus.NONE,
    kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
    armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = 6000f, maxHull = 6000f,
    modules = emptyList(), owner = own, system = null,
)

/** "A" at the origin facing east, still; its target "T" [tx] su to the north. */
private fun overrideScene(): Pair<VanillaSim, VanillaSim.Agent> {
    val ships = listOf(ship("A", owner = 0, hull = HullClass.DESTROYER, radius = 50f),
        ship("T", owner = 1, y = 2000f, hull = HullClass.DESTROYER, radius = 50f))
    val snap = Snapshot(
        time = 100f, ships = ships, params = SimParams(1),
        targetingRadius = emptyMap(), ownTargetRadius = emptyMap(),
        inputs = DamageInputs(emptyList(), emptyList(), emptyList(), ships.associate { it.id to oDef(it.id, it.owner) }, DamageRules()),
        cat = emptySet(), vanilla = emptyMap(), mapHalfW = 9000f, mapHalfH = 9000f,
    )
    val sim = VanillaSim(snap)
    val a = sim.agents.first { it.id == "A" }
    a.target = sim.agents.first { it.id == "T" }.index
    return sim to a
}

private fun cmdFor(move: Int): VanillaSim.Cmd {
    val (sim, a) = overrideScene()
    val ov = ShipOverride("A").also { it.index = a.index; it.nextAt = 99f; it.move = move }
    sim.shipOverride = ov
    val cmd = VanillaSim.Cmd().also { it.fwd = true }
    sim.overrideMove(a, cmd, 0f)
    return cmd
}

internal fun shipOverrideTests() {
    // the target is north and the ship faces east: toward it is a left strafe, away a right one, 90° ccw is backwards
    cmdFor(0).let { check(it.left && !it.right && !it.fwd, "override: move 0 strafes toward the target on the left") }
    cmdFor(4).let { check(it.right && !it.left, "override: move 4 strafes away from the target") }
    cmdFor(2).let { check(it.back && !it.fwd, "override: move 2 (90° ccw of the bearing: west) thrusts backwards") }
    cmdFor(ShipOverride.HOLD).let { check(it.decel && !it.fwd && !it.left && !it.right && !it.back, "override: hold brakes") }
    cmdFor(ShipOverride.LEAVE).let { check(it.fwd && !it.decel, "override: LEAVE keeps the maneuver's thrust") }
    // the shield channel raises and drops it; LEAVE leaves it
    val (sim, a) = overrideScene()
    val ov = ShipOverride("A").also { it.index = a.index }
    sim.shipOverride = ov
    a.stepper!!.shieldDown = true
    ov.shield = 1; sim.overrideShield(a)
    check(!a.stepper!!.shieldDown, "override: shield 1 raises it")
    ov.shield = 0; sim.overrideShield(a)
    check(a.stepper!!.shieldDown, "override: shield 0 drops it")
    ov.shield = ShipOverride.LEAVE; a.stepper!!.shieldDown = false; sim.overrideShield(a)
    check(!a.stepper!!.shieldDown, "override: LEAVE leaves the shield to the mimic")
    check(sim.overrideOwnsVent(a) == false, "override: LEAVE leaves venting to the mimic")
    ov.vent = 0
    check(sim.overrideOwnsVent(a), "override: a vent command owns venting")
}
