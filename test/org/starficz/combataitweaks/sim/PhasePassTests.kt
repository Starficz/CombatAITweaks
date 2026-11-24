package org.starficz.combataitweaks.sim

// Unit test (2026-11-24, vv-motion): a phased ship takes no hits. Shots and missiles pass through it (the stepper
// drops them in Defense.applyHit), so none count as raw on it or as the shooter's landed. Before this, the sim popped
// them as landed: Grendel 1.76x and Harbinger 2.59x raw taken vs the trace on vv-capture8.

import org.starficz.combataitweaks.sim.model.*
import kotlin.math.abs
import org.starficz.combataitweaks.sim.vanilla.backingOffFlag
import org.starficz.combataitweaks.sim.vanilla.hardLeadCounts
import org.starficz.combataitweaks.sim.vanilla.phaseBackOffThreshold

internal fun phasePassTests() {
    backingOffFlagTests()
    attackRunStrafeTests()
    phasePassHitTests()
}

/** The strafe on a phase attack run (StrafeTargetManeuverV2.java:828-838, 927-932). */
private fun attackRunStrafeTests() {
    check(abs(phaseBackOffThreshold(0.4f, true, false, false) - 0.5f) < 1e-5f, "attack run: a phase ship's threshold +0.1")
    check(abs(phaseBackOffThreshold(0.4f, true, false, true) - 0.75f) < 1e-5f, "attack run: +0.25 on the run")
    check(abs(phaseBackOffThreshold(0.4f, true, true, true) - 0.8f) < 1e-5f, "attack run: capped at 0.8")
    check(abs(phaseBackOffThreshold(0.4f, false, false, false) - 0.4f) < 1e-5f, "attack run: no raise off the run")
    check(hardLeadCounts(false, 0.3f), "attack run: off the run the hard-flux lead counts")
    check(!hardLeadCounts(true, 0.3f), "attack run: on the run, not under half hard flux")
    check(hardLeadCounts(true, 0.6f), "attack run: on the run, above half hard flux")
}

/** The strafe's BACKING_OFF flag (StrafeTargetManeuverV2.java:1032-1041). */
private fun backingOffFlagTests() {
    check(backingOffFlag(true, false, false), "backing off: a back-off sets it")
    check(backingOffFlag(false, true, false), "backing off: a flux disadvantage alone sets it")
    check(!backingOffFlag(true, true, true), "backing off: never while it engages anyway (safe-vent hold, phase ship)")
    check(!backingOffFlag(false, false, false), "backing off: neither, not set")
}

private fun phasePassHitTests() {
    fun defOf(id: String, own: Int) = SimDefense(
        shipId = id, hullClass = HullClass.CRUISER, isDrone = false, collisionRadius = 50f, hitRadius = 60f, timeMult = 1f,
        shield = ShieldKind.NONE, shieldArc = 0f, shieldOffset = 0f, shieldOn = false, shieldActiveArc = 0f,
        unfoldTime = 0f, upkeep = 0f, fluxPerDamage = 1f, shieldDamageTakenMult = 1f,
        shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
        flux = 0f, hardFlux = 0f, maxFlux = 5000f, dissipation = 200f, hardFluxDissipationFraction = 0f,
        ventRate = 500f, isVenting = false, overloadLeft = 0f, overloadTimeMod = Bonus.NONE,
        kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
        armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = 5000f, maxHull = 5000f,
        modules = emptyList(), owner = own, system = null,
    )
    val rocket = MissileInfo(
        maxSpeed = 400f, acceleration = 1000f, maxTurnRate = 0f, turnAcceleration = 0f, launchSpeed = 100f,
        maxFlightTime = 4f, flameoutTime = 1f, fadeTime = 0.5f, armingTime = 0f, noCollisionWhileFading = false,
        reduceDamageWhileFading = false, hitpoints = 0f, aiType = "ROCKET",
    )
    // a rocket just short of E, flying into it; E phased (a cloak with no upkeep) or without a cloak
    fun raw(phased: Boolean?): Float {
        val cloak = phased?.let { PhaseInfo(fluxPerSecond = 0f, fluxPerUse = 0f, cooldown = 30f, cooldownLeft = 0f, phasedNow = it) }
        val vi = VanillaInfo(personality = "steady", recklessMode = false, weapons = emptyList(), threatRange = 1500f,
            projectileSpeed = 300f, automated = false, flags = emptyList(), phase = cloak)
        val snap = Snapshot(
            time = 0f, ships = listOf(ship("P", 0, x = -3000f), ship("E", 1, y = 300f, facing = 270f, hull = HullClass.CRUISER)),
            params = SimParams(20), targetingRadius = emptyMap(), ownTargetRadius = emptyMap(),
            inputs = DamageInputs(emptyList(), emptyList(),
                listOf(InFlightMissile(0f, 200f, 0f, 400f, 90f, 0f, 0, 300f, 0f, DamageKind.HIGH_EXPLOSIVE, false, rocket, 0.5f, null,
                    sourceId = "P")),
                mapOf("P" to defOf("P", 0), "E" to defOf("E", 1))),
            cat = emptySet(), vanilla = mapOf("E" to vi),
        )
        return VanillaSim(snap).run()["E"]?.rawAll?.last() ?: 0f
    }
    val open = raw(null); val cloaked = raw(true)
    check(open > 250f, "phase pass: a ship without a cloak takes the rocket") { "$open" }
    check(cloaked == 0f, "phase pass: a phased ship takes no raw (the rocket passes through)") { "$cloaked" }
}
