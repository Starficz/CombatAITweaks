package org.starficz.combataitweaks.capture

import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.combat.ai.BasicShipAI
import com.fs.starfarer.combat.ai.collisions.CollisionAnalysisModule
import org.lwjgl.util.vector.Vector2f
import org.starficz.combataitweaks.ReflectionUtils
import org.starficz.combataitweaks.ReflectionUtils.getFieldsMatching
import org.starficz.combataitweaks.sim.model.CaptureMath
import org.starficz.combataitweaks.sim.model.CollisionAvoidState

/**
 * Vanilla's collision avoidance between frames ([CollisionAvoidState]; RC7). BasicShipAI's `flockingAI` (a real field
 * name, BasicShipAI.java:60; its class combat/ai/movement/super.java is obfuscated) holds exactly one
 * CollisionAnalysisModule (super.java:17; the class name isn't obfuscated, its fields are). Its instance fields are
 * found by shape in declaration order (CollisionAnalysisModule.java:30-60): exactly 12 floats, 8 booleans and 2
 * Vector2f, plus one field typed by an interface the ship implements (the pushing body, `Ó00000`):
 * - floats: [0] `ø00000` (max speed / mean acceleration, at most 5; the hold is a quarter of it), [4] `super.super`
 *   (time since the course flag was set), [5] `Óo0000` (since the body flag), [6] `if.super` (since the missile flag);
 * - booleans: [0] `Òo0000` (course), [3] `ôo0000` (no closing missile at the last check), [4] `private` (body),
 *   [5] `Öo0000` (missile);
 * - vectors: [0] `OO0000` (toward the missile), [1] `õ00000` (toward the body).
 * A module that doesn't match (or a hold outside 0-5) turns the capture off, logged once: snapshots then carry no
 * collision state. Cost per ship and snapshot: one public call and ~12 cached field reads. Main thread only.
 */
internal object CollisionCapture {
    private class Shape(
        val floats: List<ReflectionUtils.ReflectedField>,
        val bools: List<ReflectionUtils.ReflectedField>,
        val vectors: List<ReflectionUtils.ReflectedField>,
        val entity: ReflectionUtils.ReflectedField,
    )

    private var flockField: ReflectionUtils.ReflectedField? = null
    private var moduleField: ReflectionUtils.ReflectedField? = null
    private var shape: Shape? = null
    private var broken = false

    private val FLOAT = Float::class.javaPrimitiveType
    private val BOOL = Boolean::class.javaPrimitiveType

    private fun switchOff(why: String) {
        broken = true
        com.fs.starfarer.api.Global.getLogger(CollisionCapture::class.java).warn("CAT: collision avoidance capture off: $why")
    }

    private fun instanceOnly(fs: List<ReflectionUtils.ReflectedField>) = fs.filter { f -> runCatching { f.get(null) }.isFailure }

    private fun shapeOf(c: Class<*>, shipClass: Class<*>): Shape? {
        val all = instanceOnly(c.getFieldsMatching())
        val floats = all.filter { it.type == FLOAT }
        val bools = all.filter { it.type == BOOL }
        val vectors = all.filter { it.type == Vector2f::class.java }
        val entity = all.filter { it.type.isInterface && it.type.isAssignableFrom(shipClass) }
        if (floats.size != 12 || bools.size != 8 || vectors.size != 2 || entity.size != 1) return null
        return Shape(floats, bools, vectors, entity[0])
    }

    /** BasicShipAI's avoidingCollision (public isAvoidingCollision, BasicShipAI.java:493); false: not vanilla's AI. */
    fun avoiding(ship: ShipAPI): Boolean =
        runCatching { (ship.shipAI as? BasicShipAI)?.isAvoidingCollision }.getOrNull() == true

    private fun module(ai: BasicShipAI): Any? {
        val ff = flockField ?: BasicShipAI::class.java.getFieldsMatching(name = "flockingAI").single().also { flockField = it }
        val flock = ff.get(ai) ?: return null
        val mf = moduleField ?: flock.javaClass.getFieldsMatching(type = CollisionAnalysisModule::class.java).single().also { moduleField = it }
        return mf.get(flock)
    }

    /** [ship]'s collision avoidance state now, times in engine seconds by [timeMult]; null: not vanilla's AI, or the capture is off. */
    fun of(ship: ShipAPI, timeMult: Float): CollisionAvoidState? {
        if (broken) return null
        val ai = ship.shipAI as? BasicShipAI ?: return null
        return runCatching {
            val m = module(ai) ?: return null
            val s = shape ?: shapeOf(m.javaClass, ship.javaClass)?.also { shape = it }
                ?: run { switchOff("${m.javaClass.name}'s fields don't match the shape"); return null }
            fun fl(k: Int) = s.floats[k].get(m) as Float
            fun b(k: Int) = s.bools[k].get(m) as Boolean
            fun v(k: Int) = s.vectors[k].get(m) as Vector2f?
            val hold = fl(0)
            if (!CaptureMath.collisionHoldPlausible(hold)) { switchOff("hold base $hold isn't in (0, 5]"); return null }
            val tm = if (timeMult > 0f) timeMult else 1f
            val missileDir = v(0)
            val bodyDir = v(1)
            CollisionAvoidState(
                window = CaptureMath.collisionWindow(hold, tm),
                course = b(0), courseAge = fl(4) / tm,
                body = b(4), bodyAge = fl(5) / tm,
                bodyDirX = bodyDir?.x ?: Float.NaN, bodyDirY = bodyDir?.y ?: Float.NaN,
                bodyId = (s.entity.get(m) as? ShipAPI)?.id,
                missile = b(5), missileAge = fl(6) / tm,
                missileDirX = missileDir?.x ?: Float.NaN, missileDirY = missileDir?.y ?: Float.NaN,
                missileClear = b(3),
            )
        }.getOrElse { switchOff(it.toString()); null }
    }
}
