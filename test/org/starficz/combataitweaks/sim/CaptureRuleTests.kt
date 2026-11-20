package org.starficz.combataitweaks.sim

// Unit tests for the pure rules the capture reads vanilla's state through: the collision classes' friendly fire.

import org.starficz.combataitweaks.sim.weapons.CollisionRules
import org.starficz.combataitweaks.sim.weapons.TurretRate

internal fun captureRuleTests() {
    collisionRuleTests()
    turretRateTests()
}

private fun turretRateTests() {
    // a turret: its rate while cycling, 5x idle capped at 360
    near(TurretRate.steady(30f, false, false, false), 30f, 1e-4f, "turret rate: a turret cycles at its rate")
    near(TurretRate.idle(30f, false, false, false), 150f, 1e-4f, "turret rate: an idle turret turns 5x")
    near(TurretRate.idle(100f, false, false, false), 360f, 1e-4f, "turret rate: the idle boost caps at 360")
    near(TurretRate.idle(400f, false, false, false), 360f, 1e-4f, "turret rate: the cap holds even under the base rate")
    near(TurretRate.idle(30f, false, false, true), 30f, 1e-4f, "turret rate: NO_TURN_RATE_BOOST_WHEN_IDLE: no idle boost")
    // a hardpoint: a quarter, idle or not
    near(TurretRate.steady(40f, false, true, false), 10f, 1e-4f, "turret rate: a hardpoint turns at a quarter")
    near(TurretRate.idle(40f, false, true, false), 10f, 1e-4f, "turret rate: a hardpoint gets no idle boost")
    // a locked missile hardpoint doesn't turn
    near(TurretRate.steady(40f, true, true, false), 0f, 1e-4f, "turret rate: a missile hardpoint doesn't turn")
    near(TurretRate.idle(40f, true, true, false), 0f, 1e-4f, "turret rate: a missile hardpoint doesn't turn idle")
    // the rate now: idle unless cycling; older snapshots (idle 0): one rate
    near(TurretRate.now(30f, 150f, false), 150f, 1e-4f, "turret rate: not cycling, the idle rate")
    near(TurretRate.now(30f, 150f, true), 30f, 1e-4f, "turret rate: cycling, the steady rate")
    near(TurretRate.now(150f, 0f, false), 150f, 1e-4f, "turret rate: older snapshots keep their one rate")
}

private fun collisionRuleTests() {
    // the autofire hold (P.java:494-502): every class but the six it leaves out
    for (c in listOf("PROJECTILE_FF", "MISSILE_FF", "RAY", "HITS_SHIPS_AND_ASTEROIDS", "HITS_SHIPS_ONLY_FF"))
        check(CollisionRules.holdsForAllies(c), "collision: the friendly-fire hold applies to $c")
    for (c in listOf("RAY_FIGHTER", "PROJECTILE_FIGHTER", "MISSILE_NO_FF", "PROJECTILE_NO_FF", "HITS_SHIPS_ONLY_NO_FF", "NONE"))
        check(!CollisionRules.holdsForAllies(c), "collision: the friendly-fire hold leaves out $c")
    check(CollisionRules.holdsForAllies(null), "collision: an unknown class holds (as older snapshots)")
    // the collision table's any-owner rows with SHIP: beams and torpedoes hit allies, NO_FF and fighter shots don't
    for (c in listOf("PROJECTILE_FF", "MISSILE_FF", "RAY", "HITS_SHIPS_AND_ASTEROIDS", "HITS_SHIPS_ONLY_FF"))
        check(CollisionRules.hitsAllies(c), "collision: $c hits allies")
    for (c in listOf("RAY_FIGHTER", "PROJECTILE_FIGHTER", "MISSILE_NO_FF", "PROJECTILE_NO_FF", "HITS_SHIPS_ONLY_NO_FF", "NONE"))
        check(!CollisionRules.hitsAllies(c), "collision: $c passes through allies")
    check(!CollisionRules.hitsAllies(null), "collision: an unknown class doesn't hit allies")
}
