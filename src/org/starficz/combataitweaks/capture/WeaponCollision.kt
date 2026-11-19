package org.starficz.combataitweaks.capture

import com.fs.starfarer.api.combat.CollisionClass
import com.fs.starfarer.api.combat.DamagingProjectileAPI
import org.starficz.combataitweaks.sim.model.*

/**
 * Whether a weapon's shots can hit allied ships, learned per weapon id from its live projectiles and missiles (their
 * collision class; the weapon spec doesn't expose it through the API). Vanilla's friendly-fire hold applies only to
 * shots that can hit friends (docs/vanilla-ai/gunnery.md §6: not `*_NO_FF`, not fighter-only, not NONE), missiles
 * included: n54b seed 4, the sim's CAT atlas fired a 30-missile frag salvo through an ally the real one held fire for
 * (agents/vanillahull54).
 */
object WeaponCollision {
    private val learned = HashMap<String, Boolean>()
    private val FRIENDLY_FIRE = setOf(CollisionClass.PROJECTILE_FF, CollisionClass.MISSILE_FF)

    /** True when [weaponId]'s shots hit allies, false when they pass through them, null when none was seen yet. */
    @Synchronized
    fun canHitFriends(weaponId: String): Boolean? = learned[weaponId]

    @Synchronized
    fun learn(p: DamagingProjectileAPI) {
        val id = p.weapon?.id ?: return
        if (id in learned) return
        learned[id] = p.collisionClass in FRIENDLY_FIRE
    }
}
