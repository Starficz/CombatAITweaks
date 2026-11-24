package org.starficz.combataitweaks.capture

import com.fs.starfarer.api.combat.WeaponAPI
import com.fs.starfarer.api.loading.ProjectileWeaponSpecAPI
import org.starficz.combataitweaks.ReflectionUtils
import org.starficz.combataitweaks.ReflectionUtils.getFieldsMatching

/**
 * A projectile weapon's barrel mode and next barrel, neither in the API ([org.starficz.combataitweaks.sim.model.SimWeapon.barrelMode]):
 * - the mode: the projectile weapon spec's public getBarrelModeString (loading/specs/while.java:60-62, RC7; the enum's
 *   name as the .wpn's barrelMode, Enum.valueOf in loading/D.java:286-290), invoked by name;
 * - the barrel: vanilla's projectile weapon (combat/entities/ship/A/O0oO.java, RC7) keeps it in its only int field
 *   (`void.String$interface`, :103, stepped in :300-337), found by that shape per weapon class (superclasses included).
 * A spec without the method turns the mode off, logged once; a weapon class without exactly one instance int field
 * reads no barrel (logged once per class). Never throws. Main thread only.
 */
internal object BarrelCapture {
    private var modeBroken = false
    private val barrelFields = HashMap<Class<*>, ReflectionUtils.ReflectedField?>()
    private val INT = Int::class.javaPrimitiveType

    private fun warn(msg: String) = com.fs.starfarer.api.Global.getLogger(BarrelCapture::class.java).warn("CAT: $msg")

    /** The spec's barrel mode name; "" unknown (not a projectile weapon, or the read is off). */
    fun mode(w: WeaponAPI): String {
        if (modeBroken) return ""
        val spec = w.spec as? ProjectileWeaponSpecAPI ?: return ""
        return runCatching { ReflectionUtils.invoke(spec, "getBarrelModeString") as? String ?: "" }
            .getOrElse { modeBroken = true; warn("barrel mode capture off: ${spec.javaClass.name}: $it"); "" }
    }

    /** The barrel its next shot leaves from; -1 unknown. */
    fun index(w: WeaponAPI): Int {
        if (w.spec !is ProjectileWeaponSpecAPI) return -1
        return runCatching {
            val c = w.javaClass
            val f = if (barrelFields.containsKey(c)) barrelFields[c] else {
                val ints = c.getFieldsMatching(type = INT, searchSuperclass = true).filter { f -> runCatching { f.get(null) }.isFailure }
                ints.singleOrNull().also {
                    barrelFields[c] = it
                    if (it == null) warn("barrel index capture off for ${c.name}: ${ints.size} instance int fields, not 1")
                }
            }
            f?.get(w) as? Int ?: -1
        }.getOrElse { -1 }
    }
}
