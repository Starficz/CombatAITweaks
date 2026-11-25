package org.starficz.combataitweaks.capture

import com.fs.starfarer.api.combat.MissileAPI
import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.combat.ai.missile.FlareJammerAI
import org.starficz.combataitweaks.ReflectionUtils
import org.starficz.combataitweaks.ReflectionUtils.getFieldsMatching
import org.starficz.combataitweaks.sim.model.InFlightFlare

/**
 * The flares in flight at a snapshot ([InFlightFlare]; MissileAPI.isFlare). Everything but the FLARE_JAMMER state is
 * public API. A fighter flare's AI is FlareJammerAI (RC7 combat/ai/missile/FlareJammerAI.java; its class name isn't
 * obfuscated, its fields are read by shape in declaration order, :17-23): exactly 3 instance floats, [0] `r` (its
 * roll in [0, 1): the side it turns to, :76-79), [1] `range`, [2] `chance`; and exactly one field typed by a ShipAPI
 * class (`target`, picked once in the constructor, :36-42: the nearest hostile ship within 1,000 of its source).
 * A class that doesn't match turns the jammer read off, logged once: its flares then carry jammer = true with no
 * target and roll -1. Cost per flare: ~14 public calls, plus two cached field reads for a jammer. Main thread only.
 */
internal object FlareCapture {
    private class Shape(val roll: ReflectionUtils.ReflectedField, val target: ReflectionUtils.ReflectedField)

    private var shape: Shape? = null
    private var broken = false
    private val FLOAT = Float::class.javaPrimitiveType

    private fun instanceOnly(fs: List<ReflectionUtils.ReflectedField>) = fs.filter { f -> runCatching { f.get(null) }.isFailure }

    private fun shapeOf(c: Class<*>): Shape? {
        val all = instanceOnly(c.getFieldsMatching())
        val floats = all.filter { it.type == FLOAT }
        val ships = all.filter { ShipAPI::class.java.isAssignableFrom(it.type) }
        if (floats.size != 3 || ships.size != 1) return null
        return Shape(floats[0], ships[0])
    }

    private fun switchOff(why: String) {
        broken = true
        com.fs.starfarer.api.Global.getLogger(FlareCapture::class.java).warn("CAT: flare jammer capture off: $why")
    }

    /** The jammer's (target ship id, roll); (null, -1): no target, unread, or the read is off. */
    private fun jammerState(ai: Any): Pair<String?, Float> {
        if (broken) return null to -1f
        return runCatching {
            val s = shape ?: shapeOf(ai.javaClass)?.also { shape = it }
                ?: run { switchOff("${ai.javaClass.name}'s fields don't match the shape"); return null to -1f }
            val r = s.roll.get(ai) as Float
            if (r < 0f || r > 1f) { switchOff("roll $r outside 0-1"); return null to -1f }
            (s.target.get(ai) as ShipAPI?)?.id to r
        }.getOrElse { switchOff(it.toString()); null to -1f }
    }

    fun of(m: MissileAPI): InFlightFlare? {
        if (!m.isFlare || m.isExpired) return null
        val ai = m.unwrappedMissileAI ?: m.missileAI
        // FLARE_JAMMER flares get FlareJammerAI (loading/specs/_c130.java:137, RC7); a script's own AI: not a jammer
        val jammer = ai is FlareJammerAI
        val (targetId, roll) = if (jammer) jammerState(ai!!) else null to -1f
        val spec = m.spec
        return InFlightFlare(
            x = m.location.x, y = m.location.y, vx = m.velocity.x, vy = m.velocity.y, owner = m.owner,
            specId = m.projectileSpecId ?: "", weaponId = m.weapon?.spec?.weaponId ?: "",
            hitpoints = m.hitpoints, maxHitpoints = m.maxHitpoints, radius = m.collisionRadius,
            flightTime = m.flightTime, maxFlightTime = m.maxFlightTime,
            sinceFizzle = if (m.isFizzling) m.timeSinceFizzling else 0f,
            flameout = spec?.flameoutTime ?: 1f,
            maxSpeed = m.maxSpeed, accel = m.acceleration,
            sourceId = m.source?.id ?: "",
            jammer = jammer, targetId = targetId, roll = roll,
        )
    }
}
