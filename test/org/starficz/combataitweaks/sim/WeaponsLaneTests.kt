package org.starficz.combataitweaks.sim

// Unit tests for the weapons lane's missile rules (2026-11-24, vv-capture8):
// - MissileTwoStageSecondUnguidedAI (Squall, Atropos): a captured one past its aiming flies a fixed heading;
// - SquallOnFireEffect: +150 base damage on the Squall's shield hits, carried by the Hit (reset when pooled) and counted in
//   the trace's raw when the shield is up.

import org.starficz.combataitweaks.sim.damage.SourceMods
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

    // the Squall's shield bonus: in the trace's raw only on a shield hit, and a pooled hit starts without it
    val h = Hit(0f, 100f, 100f, 0f, DamageKind.KINETIC, Delivery.MISSILE, false, false, 0f, 0f, "S")
    h.shieldBonus = 150f
    near(SourceMods.traceRaw(h, null, HullClass.DESTROYER, null, 0f, 0f, 50f, shieldUp = true), 250f, 1e-3f,
        "squall: shield hit counts base + 150")
    near(SourceMods.traceRaw(h, null, HullClass.DESTROYER, null, 0f, 0f, 50f, shieldUp = false), 100f, 1e-3f,
        "squall: hull hit counts the base")
    val s = Scratch()
    val p = s.hit(0f, 100f, 100f, 0f, DamageKind.KINETIC, Delivery.MISSILE, false, false, 0f, 0f, "S")
    p.shieldBonus = 150f
    s.reset()
    val q = s.hit(0f, 100f, 100f, 0f, DamageKind.KINETIC, Delivery.MISSILE, false, false, 0f, 0f, "S")
    near(q.shieldBonus, 0f, 1e-6f, "squall: a reused pooled hit has no bonus")
}
