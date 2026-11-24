package org.starficz.combataitweaks.sim

// Unit tests for the weapons lane's missile rules (2026-11-24, vv-capture8):
// - MissileTwoStageSecondUnguidedAI (Squall, Atropos): a captured one past its aiming flies a fixed heading.

import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.weapons.fliesStraight
import org.starficz.combataitweaks.sim.weapons.twoStageLocked

internal fun weaponsLaneTests() {
    fun info(ai: String, bonus: Float = 0f) = MissileInfo(maxSpeed = 500f, acceleration = 500f, maxTurnRate = 120f,
        turnAcceleration = 240f, launchSpeed = 50f, maxFlightTime = 5f, flameoutTime = 0f, fadeTime = 0.5f, armingTime = 0f,
        noCollisionWhileFading = false, reduceDamageWhileFading = false, aiType = ai, shieldBonus = bonus)
    fun msl(ai: String, flight: Float, target: String?) = InFlightMissile(0f, 0f, 0f, 0f, 0f, 0f, 0, 100f, 0f,
        DamageKind.KINETIC, false, info(ai), flight, target)
    // MissileTwoStageSecondUnguidedAI.seekTarget holds the flight time at 0 while it aims: one that flew longer is locked
    check(msl("MISSILE_TWO_STAGE_SECOND_UNGUIDED", 1f, "T").twoStageLocked(), "two-stage: past its aiming -> locked")
    check(!msl("MISSILE_TWO_STAGE_SECOND_UNGUIDED", 0f, "T").twoStageLocked(), "two-stage: still aiming -> guided")
    check(!msl("MISSILE", 1f, "T").twoStageLocked(), "two-stage: a MissileAI missile never locks")
    check(msl("MISSILE_TWO_STAGE_SECOND_UNGUIDED", 1f, "T").fliesStraight(), "two-stage: locked flies straight")
    check(msl("ROCKET", 1f, null).fliesStraight(), "no target: flies straight")
    check(!msl("MISSILE", 1f, "T").fliesStraight(), "guided with a target: homes")
}
