package org.starficz.combataitweaks.capture

import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.combat.ai.BasicShipAI
import org.starficz.combataitweaks.ReflectionUtils
import org.starficz.combataitweaks.ReflectionUtils.getFieldsMatching

/**
 * Vanilla's attack-module lockouts: a group that finished a volley stays out of the attack module's choice for 3-6 s
 * (AttackAIModule.java:63, :197-204, :404-406, :424-435, RC7: a private list of (weapon group index, seconds left),
 * counted down each frame). No API reads it: the list is found by type (the module's only List field; its entries
 * hold one int and one float). CAT's ship AI subclasses BasicShipAI, so CAT ships have one as vanilla ships do.
 *
 * Without it the sim started every snapshot with every group free, and its first selection at once: every
 * snapshot opened with a missile volley (first second 1.42x real fire, capitals 2.1x; 87 % of it missiles).
 * Main thread only.
 */
internal object AttackLocks {
    /** Weapon groups a ship can have (the attack module scans indices 0-6, AAM.java:570). */
    const val GROUPS = 7

    private var listField: ReflectionUtils.ReflectedField? = null
    private var groupField: ReflectionUtils.ReflectedField? = null
    private var leftField: ReflectionUtils.ReflectedField? = null
    /** The fields weren't found (another game version): stop trying. */
    private var broken = false

    /**
     * Seconds left on each weapon group's lockout (by the index in the ship's weapon groups, [GROUPS] long, 0: free),
     * in engine time by [timeMult] (the ship's without its phase cloak's: baseTimeMult); empty when the ship's AI isn't
     * vanilla's (other mods' AIs, no AI).
     */
    fun of(ship: ShipAPI, timeMult: Float): FloatArray {
        if (broken) return FloatArray(0)
        val ai = ship.shipAI as? BasicShipAI ?: return FloatArray(0)
        return runCatching {
            val module: Any = ai.attackAI ?: return FloatArray(0)
            val lf = listField ?: module.javaClass.getFieldsMatching(fieldAssignableTo = java.util.List::class.java)
                .single().also { listField = it }
            val list = lf.get(module) as? List<*> ?: return FloatArray(0)
            val out = FloatArray(GROUPS)
            for (e in list) {
                if (e == null) continue
                val gf = groupField ?: e.javaClass.getFieldsMatching(type = Int::class.javaPrimitiveType).single().also { groupField = it }
                val tf = leftField ?: e.javaClass.getFieldsMatching(type = Float::class.javaPrimitiveType).single().also { leftField = it }
                val g = gf.get(e) as Int
                val left = (tf.get(e) as Float) / timeMult
                if (g in 0 until GROUPS && left > out[g]) out[g] = left
            }
            out
        }.getOrElse { broken = true; FloatArray(0) }
    }
}
