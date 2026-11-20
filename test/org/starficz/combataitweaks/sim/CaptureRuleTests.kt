package org.starficz.combataitweaks.sim

// Unit tests for the pure rules the capture reads vanilla's state through: the collision classes' friendly fire.

import org.starficz.combataitweaks.sim.weapons.CollisionRules

internal fun captureRuleTests() {
    collisionRuleTests()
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
