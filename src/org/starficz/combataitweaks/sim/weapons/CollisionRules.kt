package org.starficz.combataitweaks.sim.weapons

/**
 * What a weapon's shots can do to allied ships, from its projectile collision class (the `CollisionClass` name; the
 * capture reads it per weapon from WeaponAPI.getProjectileCollisionClass(): the projectile spec's class, or its
 * collisionClassByFighter on a fighter, ship/A/J.java:1202-1217, RC4).
 */
object CollisionRules {
    /**
     * The classes vanilla's friendly-fire hold leaves out (translation of obfuscated code: the autofire AI's line of
     * fire, combat.ai.P.java:494-502, and the attack module's group pass, AttackAIModule.java:847-853, RC4). The
     * attack module's per-weapon vote (AttackAIModule.java:1628-1634) leaves out only the first four: it holds for
     * HITS_SHIPS_ONLY_NO_FF (the Terminator drone's missile) and NONE (shock repeater, rift weapons) too; the sim keeps
     * one flag, the autofire's.
     */
    private val NO_FRIENDLY_FIRE_HOLD = setOf(
        "RAY_FIGHTER", "PROJECTILE_FIGHTER", "MISSILE_NO_FF", "PROJECTILE_NO_FF", "HITS_SHIPS_ONLY_NO_FF", "NONE",
    )

    /**
     * The classes whose row with SHIP in the collision table hits ships of any owner (translation of obfuscated
     * code: combat.E.A.java:38-83, RC4): beams (RAY) and torpedoes (HITS_SHIPS_AND_ASTEROIDS) included.
     */
    private val HITS_ALLIES = setOf("RAY", "PROJECTILE_FF", "MISSILE_FF", "HITS_SHIPS_AND_ASTEROIDS", "HITS_SHIPS_ONLY_FF")

    /** Vanilla's friendly-fire hold applies to a weapon of [collisionClass]; null (unknown): it does. */
    fun holdsForAllies(collisionClass: String?): Boolean = collisionClass == null || collisionClass !in NO_FRIENDLY_FIRE_HOLD

    /** A shot of [collisionClass] hits an allied ship it meets; null (unknown): it doesn't. */
    fun hitsAllies(collisionClass: String?): Boolean = collisionClass != null && collisionClass in HITS_ALLIES
}
